package com.siam.dmiatrl2.core.chart

import kotlinx.serialization.Serializable

@Serializable
enum class IndicatorPlacement {
    PRICE_OVERLAY,
    SEPARATE_PANEL
}

@Serializable
data class IndicatorDescriptor(
    val id: String,
    val displayName: String,
    val shortName: String,
    val placement: IndicatorPlacement,
    val sourceReference: String = ""
)

@Serializable
data class IndicatorPoint(
    val openTimeMs: Long,
    val value: Double?,
    val seriesKey: String = "main"
)

data class IndicatorOutput(
    val indicatorId: String,
    val placement: IndicatorPlacement,
    val seriesPoints: Map<String, List<IndicatorPoint>> = emptyMap(),
    val isAvailable: Boolean = false
)

/**
 * Pure contract for independent chart indicator ports (RAVV V1.2, TSI, Raw Intensity Tracker).
 * Reference source implementations remain read-only inside old DMIATRL until ported in Part 1+.
 * Indicators NEVER fabricate or replace PerpRadarScanner telemetry.
 */
interface IndicatorPort {
    val descriptor: IndicatorDescriptor
    fun compute(
        symbol: String,
        timeframe: ChartTimeframe,
        candles: List<OhlcvCandle>
    ): IndicatorOutput
}
