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
    val isClosed: Boolean
)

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
