package com.siam.dmiatrl2.core.chart

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.siam.dmiatrl2.core.market.MarketUniverseSnapshot
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Chart-driven manual capture saved locally as `DMIATRL2_CHART_ONLY` until
 * PerpRadarScanner exposes live `/snapshot` IPC.
 */
@Serializable
data class ChartObservationRecord(
    val observationId: String,
    val symbol: String,
    val timeframe: ChartTimeframe,
    val barOpenTimeMs: Long,
    val barCloseTimeMs: Long,
    val capturedAtMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val isClosed: Boolean,
    val provenance: ObservationProvenance = ObservationProvenance.DMIATRL2_CHART_ONLY,
    val selectionType: String = "CANDLE"
)

/**
 * WAL-mode SQLite store for Part 1 OHLCV cache, OI history cache, and chart-only captures.
 * Strictly keyed by `(symbol, timeframe, open_time_ms)` with zero interpolation.
 */
class SqliteChartStore(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    private val json = Json { ignoreUnknownKeys = true }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_CANDLES (
                symbol TEXT NOT NULL,
                timeframe TEXT NOT NULL,
                open_time_ms INTEGER NOT NULL,
                close_time_ms INTEGER NOT NULL,
                open REAL NOT NULL,
                high REAL NOT NULL,
                low REAL NOT NULL,
                close REAL NOT NULL,
                volume REAL NOT NULL,
                is_closed INTEGER NOT NULL,
                taker_buy_base_volume REAL,
                PRIMARY KEY (symbol, timeframe, open_time_ms)
            ) WITHOUT ROWID
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_OI (
                symbol TEXT NOT NULL,
                period_api TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                oi_contracts REAL NOT NULL,
                oi_value_usd REAL NOT NULL,
                PRIMARY KEY (symbol, period_api, timestamp_ms)
            ) WITHOUT ROWID
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_CHART_OBS (
                observation_id TEXT NOT NULL PRIMARY KEY,
                symbol TEXT NOT NULL,
                timeframe TEXT NOT NULL,
                bar_open_ms INTEGER NOT NULL,
                captured_at_ms INTEGER NOT NULL,
                provenance TEXT NOT NULL,
                payload_json TEXT NOT NULL
            ) WITHOUT ROWID
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_UNIVERSE (
                quote_asset TEXT NOT NULL PRIMARY KEY,
                fetched_at_ms INTEGER NOT NULL,
                symbol_count INTEGER NOT NULL,
                payload_json TEXT NOT NULL
            ) WITHOUT ROWID
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
        if (oldVersion < 2) {
            ensureTakerBuyColumn(db)
        }
    }

    /** Safely adds nullable `taker_buy_base_volume` column to pre-v2 `candles` tables without dropping rows. */
    private fun ensureTakerBuyColumn(db: SQLiteDatabase) {
        var hasColumn = false
        db.rawQuery("PRAGMA table_info($TABLE_CANDLES)", null).use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == COL_TAKER_BUY_BASE_VOL) {
                    hasColumn = true
                    break
                }
            }
        }
        if (!hasColumn) {
            db.execSQL("ALTER TABLE $TABLE_CANDLES ADD COLUMN $COL_TAKER_BUY_BASE_VOL REAL")
        }
    }

    suspend fun upsertCandles(
        symbol: String,
        timeframe: ChartTimeframe,
        candles: List<OhlcvCandle>
    ) = withContext(Dispatchers.IO) {
        if (candles.isEmpty()) return@withContext
        val sym = symbol.trim().uppercase()
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement(
                """
                INSERT OR REPLACE INTO $TABLE_CANDLES (
                    symbol, timeframe, open_time_ms, close_time_ms,
                    open, high, low, close, volume, is_closed, $COL_TAKER_BUY_BASE_VOL
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            )
            for (c in candles) {
                if (!c.isValid()) continue
                stmt.clearBindings()
                stmt.bindString(1, sym)
                stmt.bindString(2, timeframe.apiValue)
                stmt.bindLong(3, c.openTimeMs)
                stmt.bindLong(4, c.closeTimeMs)
                stmt.bindDouble(5, c.open)
                stmt.bindDouble(6, c.high)
                stmt.bindDouble(7, c.low)
                stmt.bindDouble(8, c.close)
                stmt.bindDouble(9, c.volume)
                stmt.bindLong(10, if (c.isClosed) 1L else 0L)
                val takerBuy = c.takerBuyBaseVolume
                if (takerBuy != null && takerBuy.isFinite() && takerBuy >= 0.0) {
                    stmt.bindDouble(11, takerBuy)
                } else {
                    stmt.bindNull(11)
                }
                stmt.executeInsert()
            }
            stmt.close()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun loadLatestCandles(
        symbol: String,
        timeframe: ChartTimeframe,
        limit: Int = 500
    ): List<OhlcvCandle> = withContext(Dispatchers.IO) {
        val sym = symbol.trim().uppercase()
        val out = ArrayList<OhlcvCandle>()
        readableDatabase.rawQuery(
            """
            SELECT open_time_ms, close_time_ms, open, high, low, close, volume, is_closed, $COL_TAKER_BUY_BASE_VOL
            FROM $TABLE_CANDLES
            WHERE symbol = ? AND timeframe = ?
            ORDER BY open_time_ms DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(sym, timeframe.apiValue, limit.coerceIn(1, 2_000).toString())
        ).use { c ->
            while (c.moveToNext()) {
                val takerBuy = if (c.isNull(8)) null else c.getDouble(8).takeIf { it.isFinite() && it >= 0.0 }
                out.add(
                    OhlcvCandle(
                        openTimeMs = c.getLong(0),
                        closeTimeMs = c.getLong(1),
                        open = c.getDouble(2),
                        high = c.getDouble(3),
                        low = c.getDouble(4),
                        close = c.getDouble(5),
                        volume = c.getDouble(6),
                        isClosed = c.getLong(7) != 0L,
                        takerBuyBaseVolume = takerBuy
                    )
                )
            }
        }
        out.reverse()
        out
    }

    suspend fun upsertOiSamples(
        symbol: String,
        periodApi: String,
        samples: List<OiSample>
    ) = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) return@withContext
        val sym = symbol.trim().uppercase()
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement(
                "INSERT OR REPLACE INTO $TABLE_OI (symbol, period_api, timestamp_ms, oi_contracts, oi_value_usd) VALUES (?, ?, ?, ?, ?)"
            )
            for (s in samples) {
                if (!s.isValid()) continue
                stmt.clearBindings()
                stmt.bindString(1, sym)
                stmt.bindString(2, periodApi)
                stmt.bindLong(3, s.timestampMs)
                stmt.bindDouble(4, s.openInterestContracts)
                stmt.bindDouble(5, s.openInterestValueUsd)
                stmt.executeInsert()
            }
            stmt.close()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun loadOiSamples(
        symbol: String,
        periodApi: String,
        limit: Int = 1_500
    ): List<OiSample> = withContext(Dispatchers.IO) {
        val sym = symbol.trim().uppercase()
        val out = ArrayList<OiSample>()
        readableDatabase.rawQuery(
            """
            SELECT timestamp_ms, oi_contracts, oi_value_usd
            FROM $TABLE_OI
            WHERE symbol = ? AND period_api = ?
            ORDER BY timestamp_ms DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(sym, periodApi, limit.coerceIn(1, 2_000).toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    OiSample(
                        symbol = sym,
                        periodApi = periodApi,
                        timestampMs = c.getLong(0),
                        openInterestContracts = c.getDouble(1),
                        openInterestValueUsd = c.getDouble(2)
                    )
                )
            }
        }
        out.reverse()
        out
    }

    suspend fun insertChartObservation(record: ChartObservationRecord): Boolean =
        withContext(Dispatchers.IO) {
            val stmt = writableDatabase.compileStatement(
                """
                INSERT OR IGNORE INTO $TABLE_CHART_OBS (
                    observation_id, symbol, timeframe, bar_open_ms,
                    captured_at_ms, provenance, payload_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            )
            stmt.bindString(1, record.observationId)
            stmt.bindString(2, record.symbol)
            stmt.bindString(3, record.timeframe.apiValue)
            stmt.bindLong(4, record.barOpenTimeMs)
            stmt.bindLong(5, record.capturedAtMs)
            stmt.bindString(6, record.provenance.name)
            stmt.bindString(7, json.encodeToString(record))
            val id = stmt.executeInsert()
            stmt.close()
            id != -1L
        }

    suspend fun countChartObservations(): Int = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE_CHART_OBS", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    suspend fun loadChartObservations(limit: Int = 200): List<ChartObservationRecord> =
        withContext(Dispatchers.IO) {
            val out = ArrayList<ChartObservationRecord>()
            readableDatabase.rawQuery(
                "SELECT payload_json FROM $TABLE_CHART_OBS ORDER BY captured_at_ms DESC LIMIT ?",
                arrayOf(limit.coerceIn(1, 500).toString())
            ).use { c ->
                while (c.moveToNext()) {
                    runCatching {
                        json.decodeFromString(ChartObservationRecord.serializer(), c.getString(0))
                    }.getOrNull()?.let(out::add)
                }
            }
            out
        }

    suspend fun deleteChartObservation(observationId: String): Boolean =
        withContext(Dispatchers.IO) {
            writableDatabase.delete(
                TABLE_CHART_OBS,
                "observation_id = ?",
                arrayOf(observationId)
            ) > 0
        }

    suspend fun upsertMarketUniverse(snapshot: MarketUniverseSnapshot) = withContext(Dispatchers.IO) {
        if (snapshot.symbols.isEmpty()) return@withContext
        val quote = snapshot.quoteAsset.trim().uppercase().ifEmpty { "USDT" }
        val normalized = snapshot.copy(quoteAsset = quote)
        val stmt = writableDatabase.compileStatement(
            """
            INSERT OR REPLACE INTO $TABLE_UNIVERSE (
                quote_asset, fetched_at_ms, symbol_count, payload_json
            ) VALUES (?, ?, ?, ?)
            """.trimIndent()
        )
        stmt.bindString(1, quote)
        stmt.bindLong(2, normalized.fetchedAtMs)
        stmt.bindLong(3, normalized.symbols.size.toLong())
        stmt.bindString(4, json.encodeToString(MarketUniverseSnapshot.serializer(), normalized))
        stmt.executeInsert()
        stmt.close()
    }

    suspend fun loadMarketUniverse(quoteAsset: String = "USDT"): MarketUniverseSnapshot? =
        withContext(Dispatchers.IO) {
            val quote = quoteAsset.trim().uppercase().ifEmpty { "USDT" }
            readableDatabase.rawQuery(
                "SELECT payload_json FROM $TABLE_UNIVERSE WHERE quote_asset = ? LIMIT 1",
                arrayOf(quote)
            ).use { c ->
                if (c.moveToFirst()) {
                    runCatching {
                        json.decodeFromString(MarketUniverseSnapshot.serializer(), c.getString(0))
                    }.getOrNull()
                } else null
            }
        }

    companion object {
        const val DB_NAME = "dmiatrl2_chart.db"
        const val DB_VERSION = 3
        const val TABLE_CANDLES = "candles"
        const val COL_TAKER_BUY_BASE_VOL = "taker_buy_base_volume"
        private const val TABLE_OI = "oi_samples"
        private const val TABLE_CHART_OBS = "chart_observations"
        private const val TABLE_UNIVERSE = "market_universe"
    }
}
