package com.siam.dmiatrl2.core.harvester

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.siam.dmiatrl2.core.rules.ResearchRule
import com.siam.dmiatrl2.core.rules.RuleJsonCodec
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * WAL SQLite store for DMIATRL2 canonical rules, immutable rule revisions,
 * recorded observation events/trajectories, outcomes, and imported ML Harvest snapshots.
 */
class SqliteResearchStore(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS research_rules (
                id TEXT PRIMARY KEY,
                revision INTEGER NOT NULL,
                enabled INTEGER NOT NULL,
                direction TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                rule_json TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS rule_revisions (
                rule_id TEXT NOT NULL,
                revision INTEGER NOT NULL,
                saved_at_ms INTEGER NOT NULL,
                rule_json TEXT NOT NULL,
                PRIMARY KEY (rule_id, revision)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS observation_events (
                event_id TEXT PRIMARY KEY,
                symbol TEXT NOT NULL,
                timeframe TEXT NOT NULL,
                trigger_ts_ms INTEGER NOT NULL,
                provenance TEXT NOT NULL,
                event_json TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS imported_snapshots (
                observation_id TEXT PRIMARY KEY,
                symbol TEXT NOT NULL,
                timeframe TEXT NOT NULL,
                bar_close_ms INTEGER NOT NULL,
                provenance TEXT NOT NULL,
                snapshot_json TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = onCreate(db)

    suspend fun saveRule(rule: ResearchRule): ResearchRule = withContext(Dispatchers.IO) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        var nextRev = rule.revision
        db.rawQuery("SELECT MAX(revision) FROM rule_revisions WHERE rule_id = ?", arrayOf(rule.id)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) {
                nextRev = c.getInt(0) + 1
            }
        }
        val persisted = rule.copy(
            revision = nextRev,
            createdAtMs = if (rule.createdAtMs > 0L) rule.createdAtMs else now,
            updatedAtMs = now
        )
        val encoded = RuleJsonCodec.encode(persisted)
        db.beginTransaction()
        try {
            db.insertWithOnConflict(
                "research_rules", null,
                ContentValues().apply {
                    put("id", persisted.id)
                    put("revision", persisted.revision)
                    put("enabled", if (persisted.enabled) 1 else 0)
                    put("direction", persisted.direction.name)
                    put("updated_at_ms", persisted.updatedAtMs)
                    put("rule_json", encoded)
                },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.insertWithOnConflict(
                "rule_revisions", null,
                ContentValues().apply {
                    put("rule_id", persisted.id)
                    put("revision", persisted.revision)
                    put("saved_at_ms", now)
                    put("rule_json", encoded)
                },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        persisted
    }

    suspend fun loadRules(): List<ResearchRule> = withContext(Dispatchers.IO) {
        val out = ArrayList<ResearchRule>()
        readableDatabase.rawQuery("SELECT rule_json FROM research_rules ORDER BY updated_at_ms DESC", null).use { c ->
            while (c.moveToNext()) {
                RuleJsonCodec.decode(c.getString(0)).getOrNull()?.let(out::add)
            }
        }
        out
    }

    suspend fun deleteRule(id: String) = withContext(Dispatchers.IO) {
        writableDatabase.delete("research_rules", "id = ?", arrayOf(id))
    }

    suspend fun upsertEvents(events: List<RecordedObservationEvent>) = withContext(Dispatchers.IO) {
        if (events.isEmpty()) return@withContext
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (ev in events) {
                db.insertWithOnConflict(
                    "observation_events", null,
                    ContentValues().apply {
                        put("event_id", ev.eventId)
                        put("symbol", ev.symbol)
                        put("timeframe", ev.timeframe.apiValue)
                        put("trigger_ts_ms", ev.triggerTimestampMs)
                        put("provenance", ev.provenance.name)
                        put("event_json", json.encodeToString(RecordedObservationEvent.serializer(), ev))
                    },
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun loadEvents(limit: Int = 100): List<RecordedObservationEvent> = withContext(Dispatchers.IO) {
        val out = ArrayList<RecordedObservationEvent>()
        readableDatabase.rawQuery(
            "SELECT event_json FROM observation_events ORDER BY trigger_ts_ms DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 500).toString())
        ).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    json.decodeFromString(RecordedObservationEvent.serializer(), c.getString(0))
                }.getOrNull()?.let(out::add)
            }
        }
        out
    }

    suspend fun upsertSnapshot(snapshot: TelemetrySnapshot) = withContext(Dispatchers.IO) {
        writableDatabase.insertWithOnConflict(
            "imported_snapshots", null,
            ContentValues().apply {
                put("observation_id", snapshot.observationId)
                put("symbol", snapshot.symbol)
                put("timeframe", snapshot.timeframe)
                put("bar_close_ms", snapshot.barCloseTimeMs)
                put("provenance", snapshot.provenance.name)
                put("snapshot_json", json.encodeToString(TelemetrySnapshot.serializer(), snapshot))
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    suspend fun loadSnapshots(limit: Int = 200): List<TelemetrySnapshot> = withContext(Dispatchers.IO) {
        val out = ArrayList<TelemetrySnapshot>()
        readableDatabase.rawQuery(
            "SELECT snapshot_json FROM imported_snapshots ORDER BY bar_close_ms DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 1000).toString())
        ).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    json.decodeFromString(TelemetrySnapshot.serializer(), c.getString(0))
                }.getOrNull()?.let(out::add)
            }
        }
        out
    }

    companion object {
        const val DB_NAME = "dmiatrl2_research.db"
        const val DB_VERSION = 1
    }
}
