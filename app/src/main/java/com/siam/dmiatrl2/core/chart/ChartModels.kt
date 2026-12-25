package com.siam.dmiatrl2.core.chart

import kotlinx.serialization.Serializable

/**
 * Supported historical chart timeframes (Binance Futures compatible).
 */
@Serializable
enum class ChartTimeframe(val apiValue: String, val label: String, val durationMs: Long) {
    M1("1m", "1m", 60_000L),
    M5("5m", "5m", 300_000L),
    M15("15m", "15m", 900_000L),
    M30("30m", "30m", 1_800_000L),
    H1("1h", "1h", 3_600_000L),
    H4("4h", "4h", 14_400_000L),
    D1("1d", "1D", 86_400_000L)
}

/**
 * Raw historical or forming OHLCV candle retrieved by `core.chart`.
 * Missing candle intervals are represented as gaps, NEVER interpolated.
 */
@Serializable
data class OhlcvCandle(
    val openTimeMs: Long,
    val closeTimeMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val isClosed: Boolean,
    /** Raw taker buy base asset volume from Binance `/fapi/v1/klines` index 9 (null if absent). */
    val takerBuyBaseVolume: Double? = null
) {
    fun isValid(): Boolean =
        openTimeMs > 0L &&
            closeTimeMs >= openTimeMs &&
            open.isFinite() && open > 0.0 &&
            high.isFinite() && high >= low &&
            low.isFinite() && low > 0.0 &&
            close.isFinite() && close > 0.0 &&
            volume.isFinite() && volume >= 0.0
}

@Serializable
data class MarketSymbol(
    val symbol: String,
    val baseAsset: String,
    val quoteAsset: String = "USDT",
    val contractType: String = "PERPETUAL",
    val pricePrecision: Int = 2,
    val tickSize: Double = 0.01
) {
    companion object {
        const val DEFAULT_SYMBOL = "BTCUSDT"
        val SEED_SYMBOLS = listOf(
            MarketSymbol("BTCUSDT", "BTC", pricePrecision = 1, tickSize = 0.1),
            MarketSymbol("ETHUSDT", "ETH", pricePrecision = 2, tickSize = 0.01),
            MarketSymbol("SOLUSDT", "SOL", pricePrecision = 3, tickSize = 0.001),
            MarketSymbol("BNBUSDT", "BNB", pricePrecision = 2, tickSize = 0.01),
            MarketSymbol("XRPUSDT", "XRP", pricePrecision = 4, tickSize = 0.0001)
        )
    }
}

data class CandleGap(
    val afterOpenTimeMs: Long,
    val beforeOpenTimeMs: Long,
    val missingBars: Int
)

/**
 * Pure-Kotlin chronological merger keeping closed candles strictly separate from the forming bar.
 * Never fabricates or interpolates missing intervals — detects and reports them as [CandleGap]s.
 */
object CandleWindowMerger {
    const val CLOSE_SAFETY_BUFFER_MS = 2_000L
    private const val GAP_TOLERANCE_MS = 1_000L

    fun merge(
        existing: List<OhlcvCandle>,
        incoming: List<OhlcvCandle>,
        timeframe: ChartTimeframe
    ): MergedCandleWindow {
        val byOpen = sortedMapOf<Long, OhlcvCandle>()
        for (c in existing) {
            if (c.isValid()) byOpen[c.openTimeMs] = c
        }
        for (c in incoming) {
            if (!c.isValid()) continue
            val prev = byOpen[c.openTimeMs]
            // Never downgrade a confirmed closed bar back to forming
            if (prev != null && prev.isClosed && !c.isClosed) continue
            byOpen[c.openTimeMs] = c
        }

        val all = byOpen.values.toList()
        val closed = ArrayList<OhlcvCandle>(all.size)
        var forming: OhlcvCandle? = null
        for (c in all) {
            if (c.isClosed) {
                closed.add(c)
            } else {
                forming = c
            }
        }
        // Only treat forming bar as active if strictly newer than the latest closed candle
        if (forming != null && closed.isNotEmpty() && forming.openTimeMs <= closed.last().openTimeMs) {
            forming = null
        }

        val gaps = ArrayList<CandleGap>()
        for (i in 1 until all.size) {
            val prev = all[i - 1]
            val cur = all[i]
            val diff = cur.openTimeMs - prev.openTimeMs
            if (diff > timeframe.durationMs + GAP_TOLERANCE_MS) {
                val missing = ((diff / timeframe.durationMs) - 1L).toInt().coerceAtLeast(1)
                gaps.add(CandleGap(prev.openTimeMs, cur.openTimeMs, missing))
            }
        }
        return MergedCandleWindow(
            closedCandles = closed,
            formingCandle = forming,
            gaps = gaps
        )
    }

    fun buildCandleSelection(
        symbol: String,
        timeframe: ChartTimeframe,
        candle: OhlcvCandle
    ): ChartSelection.CandleSelection = ChartSelection.CandleSelection(
        symbol = symbol,
        timeframe = timeframe,
        openTimeMs = candle.openTimeMs,
        closeTimeMs = candle.closeTimeMs,
        open = candle.open,
        high = candle.high,
        low = candle.low,
        close = candle.close,
        volume = candle.volume,
        isClosed = candle.isClosed
    )

    fun buildRangeSelection(
        symbol: String,
        timeframe: ChartTimeframe,
        candles: List<OhlcvCandle>,
        firstOpenTimeMs: Long,
        secondOpenTimeMs: Long,
        firstPrice: Double,
        secondPrice: Double
    ): ChartSelection.RangeSelection {
        val lo = minOf(firstOpenTimeMs, secondOpenTimeMs)
        val hi = maxOf(firstOpenTimeMs, secondOpenTimeMs)
        val inRange = candles.filter { it.openTimeMs in lo..hi }.sortedBy { it.openTimeMs }
        var gapCount = 0
        for (i in 1 until inRange.size) {
            if (inRange[i].openTimeMs - inRange[i - 1].openTimeMs > timeframe.durationMs + GAP_TOLERANCE_MS) {
                gapCount++
            }
        }
        return ChartSelection.RangeSelection(
            symbol = symbol,
            timeframe = timeframe,
            startTimestampMs = lo,
            endTimestampMs = hi,
            startPrice = if (firstOpenTimeMs <= secondOpenTimeMs) firstPrice else secondPrice,
            endPrice = if (firstOpenTimeMs <= secondOpenTimeMs) secondPrice else firstPrice,
            barCount = inRange.size,
            gapCount = gapCount
        )
    }
}

data class MergedCandleWindow(
    val closedCandles: List<OhlcvCandle> = emptyList(),
    val formingCandle: OhlcvCandle? = null,
    val gaps: List<CandleGap> = emptyList()
) {
    fun allAscending(): List<OhlcvCandle> =
        if (formingCandle != null) closedCandles + formingCandle else closedCandles
}

/**
 * Canonical chart selection contract.
 *
 * CRITICAL INVARIANT:
 * [PriceLevelSelection] is a horizontal price anchor — it is NOT a telemetry snapshot
 * and must never be captured or misrepresented as one.
 */
@Serializable
sealed interface ChartSelection {
    val symbol: String
    val timeframe: ChartTimeframe

    @Serializable
    data class CandleSelection(
        override val symbol: String,
        override val timeframe: ChartTimeframe,
        val openTimeMs: Long,
        val closeTimeMs: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double,
        val volume: Double,
        val isClosed: Boolean
    ) : ChartSelection

    @Serializable
    data class PriceLevelSelection(
        override val symbol: String,
        override val timeframe: ChartTimeframe,
        val price: Double,
        val selectedAtMs: Long,
        val contextTimestampMs: Long? = null
    ) : ChartSelection

    @Serializable
    data class RangeSelection(
        override val symbol: String,
        override val timeframe: ChartTimeframe,
        val startTimestampMs: Long,
        val endTimestampMs: Long,
        val startPrice: Double,
        val endPrice: Double,
        val barCount: Int,
        val gapCount: Int = 0
    ) : ChartSelection
}
