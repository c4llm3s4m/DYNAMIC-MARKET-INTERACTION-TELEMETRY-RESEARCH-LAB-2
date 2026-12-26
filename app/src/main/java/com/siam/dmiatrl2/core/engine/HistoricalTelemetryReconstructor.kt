package com.siam.dmiatrl2.core.engine

import com.siam.dmiatrl2.core.chart.BinanceFuturesClient
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.HistoricalFundingPoint
import com.siam.dmiatrl2.core.chart.OhlcvCandle
import com.siam.dmiatrl2.core.chart.OiSample
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import java.util.Locale
import kotlin.math.abs

/**
 * Raw historical window fetched strictly up to a target bar close time.
 * Null/empty collections represent unavailable endpoints (e.g., >30d retention or HTTP 400)
 * and must NEVER be coerced to `0.0`.
 */
data class HistoricalWindowData(
    val klines: List<OhlcvCandle> = emptyList(),
    val openInterestHist: List<OiSample> = emptyList(),
    val topTraderPosition: List<EngineRatioPoint> = emptyList(),
    val globalLongShort: List<EngineRatioPoint> = emptyList(),
    val fundingHistory: List<HistoricalFundingPoint> = emptyList(),
    val oiError: String? = null,
    val smpeError: String? = null,
    val globalLsError: String? = null,
    val fundingError: String? = null
)

interface HistoricalDataSource {
    suspend fun fetchWindow(
        symbol: String,
        timeframe: ChartTimeframe,
        startTimeMs: Long,
        endTimeMs: Long,
        klineLimit: Int
    ): HistoricalWindowData
}

/** Default Binance USD-M Futures historical data fetcher behind the shared [BinanceRateLimiter]. */
class BinanceHistoricalDataSource(
    private val api: BinanceFuturesClient
) : HistoricalDataSource {

    override suspend fun fetchWindow(
        symbol: String,
        timeframe: ChartTimeframe,
        startTimeMs: Long,
        endTimeMs: Long,
        klineLimit: Int
    ): HistoricalWindowData {
        val klines = api.fetchKlines(
            symbol = symbol,
            timeframe = timeframe,
            limit = klineLimit,
            endTimeMs = endTimeMs
        )
        var oiErr: String? = null
        val oi = runCatching {
            api.fetchOpenInterestHist(
                symbol = symbol,
                timeframe = timeframe,
                limit = klineLimit.coerceAtMost(OiSample.MAX_PAGE_LIMIT),
                startTimeMs = startTimeMs,
                endTimeMs = endTimeMs
            )
        }.onFailure { oiErr = it.message }.getOrDefault(emptyList())

        var smpeErr: String? = null
        val top = runCatching {
            api.fetchTopTraderPositionRatio(
                symbol = symbol,
                timeframe = timeframe,
                limit = 60,
                startTimeMs = startTimeMs,
                endTimeMs = endTimeMs
            )
        }.onFailure { smpeErr = it.message }.getOrDefault(emptyList())

        var glsErr: String? = null
        val gls = runCatching {
            api.fetchGlobalLongShortRatio(
                symbol = symbol,
                timeframe = timeframe,
                limit = 60,
                startTimeMs = startTimeMs,
                endTimeMs = endTimeMs
            )
        }.onFailure { glsErr = it.message }.getOrDefault(emptyList())

        var fundErr: String? = null
        val fundStart = (endTimeMs - FUNDING_LOOKBACK_MS).coerceAtLeast(0L)
        val funding = runCatching {
            api.fetchFundingRateHistory(
                symbol = symbol,
                limit = 10,
                startTimeMs = fundStart,
                endTimeMs = endTimeMs
            )
        }.onFailure { fundErr = it.message }.getOrDefault(emptyList())

        return HistoricalWindowData(
            klines = klines,
            openInterestHist = oi,
            topTraderPosition = top,
            globalLongShort = gls,
            fundingHistory = funding,
            oiError = oiErr,
            smpeError = smpeErr,
            globalLsError = glsErr,
            fundingError = fundErr
        )
    }

    companion object {
        private const val FUNDING_LOOKBACK_MS = 24L * 60L * 60L * 1_000L
    }
}

data class HistoricalReconstructionResult(
    val snapshot: TelemetrySnapshot,
    val statusNote: String,
    val clampedOiPeriod: String? = null,
    val retentionLimited: Boolean = false,
    val fromCache: Boolean = false
)

/**
 * Pure-Kotlin on-demand historical V5 telemetry reconstructor.
 *
 * Guarantees:
 * - Zero Android/UI imports and zero side effects on `LocalRuleEventRecorder` or `LocalMlHarvestStore`.
 * - Strict future-bar isolation: every input series is filtered to `<= targetBarCloseTimeMs`.
 * - Never substitutes live prices, live mark/index basis, or `0.0` for unavailable historical inputs.
 * - Explicitly tags snapshots [ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED] and surfaces
 *   missing/point-in-time-unavailable fields in `missingFields`.
 * - Caches reconstructed results in memory (LRU) keyed by `(symbol, timeframe, barOpenTimeMs)`.
 */
class HistoricalTelemetryReconstructor(
    private val dataSource: HistoricalDataSource,
    private val maxCacheEntries: Int = DEFAULT_CACHE_SIZE,
    private val klineLookbackLimit: Int = DEFAULT_KLINE_LOOKBACK
) {
    private val cache = object : LinkedHashMap<String, HistoricalReconstructionResult>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HistoricalReconstructionResult>?): Boolean =
            size > maxCacheEntries
    }

    @Synchronized
    fun getCached(symbol: String, timeframe: ChartTimeframe, targetBarOpenTimeMs: Long): HistoricalReconstructionResult? =
        cache[cacheKey(symbol, timeframe, targetBarOpenTimeMs)]?.copy(fromCache = true)

    @Synchronized
    fun clearCache() {
        cache.clear()
    }

    suspend fun reconstruct(
        symbol: String,
        timeframe: ChartTimeframe,
        targetBarOpenTimeMs: Long,
        targetBarCloseTimeMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ): HistoricalReconstructionResult {
        val cleanSym = symbol.trim().uppercase(Locale.US)
        val key = cacheKey(cleanSym, timeframe, targetBarOpenTimeMs)
        synchronized(this) {
            cache[key]?.let { return it.copy(fromCache = true) }
        }

        val lookbackStartMs = (targetBarCloseTimeMs - (timeframe.durationMs * klineLookbackLimit)).coerceAtLeast(0L)
        val raw = dataSource.fetchWindow(
            symbol = cleanSym,
            timeframe = timeframe,
            startTimeMs = lookbackStartMs,
            endTimeMs = targetBarCloseTimeMs,
            klineLimit = klineLookbackLimit
        )

        // Strict future-bar isolation across ALL input series
        val klines = raw.klines
            .filter { it.closeTimeMs <= targetBarCloseTimeMs && it.openTimeMs <= targetBarOpenTimeMs }
            .sortedBy { it.openTimeMs }
        val targetCandle = klines.lastOrNull {
            abs(it.openTimeMs - targetBarOpenTimeMs) <= TIMESTAMP_TOLERANCE_MS &&
                abs(it.closeTimeMs - targetBarCloseTimeMs) <= TIMESTAMP_TOLERANCE_MS
        } ?: throw IllegalStateException(
            "Historical kline not returned for $cleanSym ${timeframe.label} at open=$targetBarOpenTimeMs"
        )

        val oiHist = raw.openInterestHist
            .filter { it.timestampMs in 1..targetBarCloseTimeMs }
            .sortedBy { it.timestampMs }
        val topRatio = raw.topTraderPosition
            .filter { it.timestampMs in 1..targetBarCloseTimeMs }
            .sortedBy { it.timestampMs }
        val glsRatio = raw.globalLongShort
            .filter { it.timestampMs in 1..targetBarCloseTimeMs }
            .sortedBy { it.timestampMs }
        val lastFunding = raw.fundingHistory
            .filter { it.fundingTimeMs in 1..targetBarCloseTimeMs }
            .maxByOrNull { it.fundingTimeMs }

        val (engineKlines, hasTaker) = LocalTelemetryEvaluator.toEngineKlines(klines)
        val input = LocalEvaluationInput(
            symbol = cleanSym,
            timeframe = timeframe.apiValue,
            livePrice = targetCandle.close,
            klines = engineKlines,
            openInterestHist = LocalTelemetryEvaluator.toEngineOiPoints(oiHist),
            topTraderPosition = topRatio,
            globalLongShort = glsRatio,
            premiumIndex = null, // Live mark/index basis is unavailable historically
            liveOpenInterest = null, // Never substitute current live OI for a past bar
            priceChange24hPct = 0.0, // Stripped from snapshot & marked missing below
            quoteVolume24h = 0.0, // Stripped from snapshot & marked missing below
            moveMode = ValtMoveMode.FULL_CANDLE,
            nowMs = targetCandle.closeTimeMs // Keep timing math anchored to the target bar close
        )

        val evalResult = LocalTelemetryEvaluator.evaluate(
            input = input,
            historyBuffer = TelemetryHistoryBuffer(),
            hysteresisTracker = StageHysteresisTracker()
        )
        val baseSnap = LocalTelemetryEvaluator.toTelemetrySnapshot(
            result = evalResult,
            input = input,
            hasTakerBuyVolume = hasTaker
        )

        val nums = LinkedHashMap(baseSnap.numericValues)
        val missing = LinkedHashSet(baseSnap.missingFields)

        // Strip point-in-time live-only fields that cannot be reconstructed honestly from past REST data
        for (liveOnly in LIVE_ONLY_FIELDS) {
            nums.remove(liveOnly)
            missing.add(liveOnly)
        }
        if (oiHist.isEmpty()) {
            nums.remove("OI_DELTA_PCT")
            nums.remove("OI_20B_PCT")
            missing.add("OI_DELTA_PCT")
            missing.add("OI_20B_PCT")
        }
        if (topRatio.isEmpty()) {
            nums.remove("SMPE_RATIO")
            missing.add("SMPE_RATIO")
        }
        if (lastFunding != null && lastFunding.fundingRate.isFinite()) {
            nums["FUNDING_RATE"] = lastFunding.fundingRate * 100.0
            missing.remove("FUNDING_RATE")
        } else {
            nums.remove("FUNDING_RATE")
            missing.add("FUNDING_RATE")
        }

        val availability = when {
            nums.isEmpty() -> TelemetryAvailability.NO_DATA
            missing.isNotEmpty() -> TelemetryAvailability.PARTIAL
            else -> TelemetryAvailability.AVAILABLE
        }
        val clampedPeriod = if (OiSample.supportedBinancePeriod(timeframe) == null) {
            OiSample.clampedBinancePeriod(timeframe)
        } else null
        val retentionLimited = (nowMs - targetBarCloseTimeMs) > RETENTION_30D_MS &&
            (oiHist.isEmpty() || topRatio.isEmpty() || glsRatio.isEmpty())

        val snapshot = baseSnap.copy(
            observationId = "hist-$cleanSym-${timeframe.apiValue}-${targetCandle.closeTimeMs}",
            symbol = cleanSym,
            timeframe = timeframe.apiValue,
            barOpenTimeMs = targetCandle.openTimeMs,
            barCloseTimeMs = targetCandle.closeTimeMs,
            capturedAtMs = nowMs,
            captureLagMs = TelemetrySnapshot.computeCaptureLagMs(nowMs, targetCandle.closeTimeMs),
            provenance = ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED,
            availability = availability,
            methodologyTag = METHODOLOGY_TAG_HISTORICAL,
            sourceEntry = "core.engine.reconstructor",
            numericValues = nums,
            missingFields = missing.toList()
        )

        val notes = ArrayList<String>()
        notes.add("Reconstructed $cleanSym ${timeframe.label} strictly <= bar close (${missing.size} missing).")
        if (clampedPeriod != null) notes.add("OI/ratios clamped ${timeframe.label}→$clampedPeriod.")
        if (retentionLimited) notes.add("Bar exceeds ~30d Binance /futures/data/* retention.")
        if (!hasTaker) notes.add("Taker buy volume absent.")
        if (oiHist.isEmpty()) notes.add("OI history unavailable.")
        if (topRatio.isEmpty()) notes.add("SMPE ratio unavailable.")
        if (lastFunding == null) notes.add("Historical funding unavailable.")

        val finalResult = HistoricalReconstructionResult(
            snapshot = snapshot,
            statusNote = notes.joinToString(" "),
            clampedOiPeriod = clampedPeriod,
            retentionLimited = retentionLimited,
            fromCache = false
        )
        synchronized(this) {
            cache[key] = finalResult
        }
        return finalResult
    }

    private fun cacheKey(symbol: String, timeframe: ChartTimeframe, barOpenTimeMs: Long): String =
        "${symbol.trim().uppercase(Locale.US)}|${timeframe.apiValue}|$barOpenTimeMs"

    companion object {
        const val METHODOLOGY_TAG_HISTORICAL = "V5_HISTORICAL_RECONSTRUCTED"
        const val DEFAULT_CACHE_SIZE = 64
        const val DEFAULT_KLINE_LOOKBACK = 100
        private const val TIMESTAMP_TOLERANCE_MS = 1_000L
        private const val RETENTION_30D_MS = 29L * 24L * 60L * 60L * 1_000L

        /** Fields that depend on live real-time state and cannot be reconstructed honestly from past REST bars. */
        val LIVE_ONLY_FIELDS = listOf(
            "MARK_INDEX_BASIS",
            "OI_DELTA_STREAK_SCANS",
            "CHANGE_24H_PCT",
            "QUOTE_VOL_24H",
            "BAR_ELAPSED_RATIO",
            "EFFORT_PACE"
        )
    }
}
