package com.siam.dmiatrl2.core.chart

import kotlinx.serialization.Serializable

/**
 * Explicit availability status for real Binance Open Interest history aligned to TSI.
 */
@Serializable
enum class OiAvailabilityStatus(val label: String) {
    AVAILABLE("OI Available"),
    PARTIAL("Partial OI"),
    CADENCE_MISMATCH("OI cadence mismatch (1m < 5m)"),
    LOADING("Loading OI…"),
    UNAVAILABLE("OI unavailable"),
    OFFLINE("Offline — cached OI")
}

@Serializable
data class OiSample(
    val symbol: String,
    val periodApi: String,
    val timestampMs: Long,
    val openInterestContracts: Double,
    val openInterestValueUsd: Double = 0.0,
    val isLiveSnapshot: Boolean = false
) {
    fun isValid(): Boolean =
        timestampMs > 0L &&
            openInterestContracts.isFinite() &&
            openInterestContracts > 0.0

    companion object {
        const val BOUNDARY_MATCH_TOLERANCE_MS = 2_000L
        const val LIVE_FRESHNESS_MAX_AGE_MS = 120_000L
        const val MAX_PAGE_LIMIT = 500
        const val RETENTION_WINDOW_MS = 30L * 86_400_000L

        fun retentionCutoffMs(nowMs: Long = System.currentTimeMillis()): Long =
            nowMs - RETENTION_WINDOW_MS

        /**
         * Native Binance `/futures/data/openInterestHist` period support.
         * Returns `null` for `1m` so TSI research-safe mode honestly reports `CADENCE_MISMATCH`.
         */
        fun supportedBinancePeriod(timeframe: ChartTimeframe): String? = when (timeframe) {
            ChartTimeframe.M1 -> null
            ChartTimeframe.M5 -> "5m"
            ChartTimeframe.M15 -> "15m"
            ChartTimeframe.M30 -> "30m"
            ChartTimeframe.H1 -> "1h"
            ChartTimeframe.H4 -> "4h"
            ChartTimeframe.D1 -> "1d"
        }

        /**
         * Clamps `"1m" -> "5m"` strictly for Binance `/futures/data/` HTTP requests
         * (Binance rejects `period=1m` with HTTP 400). Never used to fabricate `1m` OI alignment.
         */
        fun clampedBinancePeriod(timeframe: ChartTimeframe): String =
            supportedBinancePeriod(timeframe) ?: "5m"
    }
}

data class OiCoverageState(
    val symbol: String = MarketSymbol.DEFAULT_SYMBOL,
    val timeframe: ChartTimeframe = ChartTimeframe.M15,
    val status: OiAvailabilityStatus = OiAvailabilityStatus.LOADING,
    val samples: List<OiSample> = emptyList(),
    val liveSample: OiSample? = null,
    val predates30dRetention: Boolean = false,
    val message: String? = null
) {
    fun toAlignedMap(): Map<Long, OiSample> {
        val out = LinkedHashMap<Long, OiSample>(samples.size)
        for (s in samples) {
            if (s.isValid()) out[s.timestampMs] = s
        }
        return out
    }
}
