package com.siam.dmiatrl2.core.telemetry

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Shared JSON codec for PerpRadarScanner `TelemetryProvider` IPC payloads.
 * Strictly ignores unknown future fields while preserving nulls honestly.
 */
object ScannerIpcJson {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = false
    }
}

@Serializable
data class TelemetryQueryEchoDto(
    val symbol: String? = null,
    val timeframe: String? = null,
    val sinceMs: Long? = null,
    val limit: Int? = null
)

@Serializable
data class TelemetryHealthDto(
    val appVersion: String = "",
    val generatedAtMs: Long = 0L,
    val isScanning: Boolean = false,
    val lastScanCompletedAtMs: Long = 0L,
    val lastCompletedScanLagMs: Long? = null,
    val activeTimeframes: List<String> = emptyList(),
    val universeSymbolCount: Int = 0,
    val snapshotRowCount: Int = 0,
    val mlHarvestSchemaVersion: Int = 0,
    val mlHarvestHeaderFingerprint: String = "",
    val mlHarvestEnabled: Boolean = false,
    val mlHarvestActiveUtcDate: String = "",
    val wsState: String = "",
    val runtimeAvailable: Boolean = false
)

@Serializable
data class TelemetrySnapshotResponseDto(
    val generatedAtMs: Long = 0L,
    val schemaVersion: Int = 0,
    val query: TelemetryQueryEchoDto = TelemetryQueryEchoDto(),
    val count: Int = 0,
    val rows: List<TelemetrySnapshotRowDto> = emptyList()
)

/**
 * Exact 1-to-1 DTO mirror of `com.siam.perpradarscanner.telemetry.TelemetrySnapshotRowDto`.
 * Non-finite doubles are sanitized to `null` by PerpRadarScanner and remain nullable here.
 */
@Serializable
data class TelemetrySnapshotRowDto(
    val symbol: String,
    val timeframe: String,
    val barOpenTimeMs: Long? = null,
    val barCloseTimeMs: Long? = null,
    val activeBarOpenTimeMs: Long? = null,
    val activeBarCloseTimeMs: Long? = null,
    val capturedAtMs: Long = 0L,
    val captureLagMs: Long? = null,
    val ageMs: Long = 0L,
    val isStale: Boolean = true,
    val hasClosedBar: Boolean = false,
    val latestClosedIsLastCandle: Boolean = false,
    val klineCount: Int = 0,
    val isWarmupComplete: Boolean = false,
    val livePrice: Double? = null,
    val priceChange24hPct: Double? = null,
    val quoteVolume24h: Double? = null,
    val isPinned: Boolean = false,
    val confirmedStage: String = "",
    val bearSubStage: String = "",
    val pendingStage: String? = null,
    val pendingBearSubStage: String? = null,
    val pendingCount: Int = 0,
    val struct: Int = 0,
    val tact: Int = 0,
    val inv: Int = 0,
    val crowd: Int = 0,
    val trade: Int = 0,
    val oiDeltaPct: Double? = null,
    val oi20bPct: Double? = null,
    val oiRegime: String = "",
    val oi20bRegime: String = "",
    val smpeRatio: Double? = null,
    val smpeRegime: String = "",
    val smpeDominance: String = "",
    val deltaPct: Double? = null,
    val closedDeltaPct: Double? = null,
    val buySharePct: Double? = null,
    val sellSharePct: Double? = null,
    val effortRatio: Double? = null,
    val barElapsedRatio: Double? = null,
    val effortPace: Double? = null,
    val closedEffortRatio: Double? = null,
    val maxClosedEffortRatio20: Double? = null,
    val flowRegime: String = "",
    val consensus: String = "",
    val intent: String = "",
    val tradeabilityTier: String = "",
    val exitClassification: String = "",
    val volScale: Double? = null,
    val rawIntensity: Double? = null,
    val latestMovePct: Double? = null,
    val markIndexBasisPct: Double? = null,
    val fundingRatePct: Double? = null,
    val oiDeltaStreakScans: Int = 0,
    val srRangePos50: Double? = null,
    val srRangePos20: Double? = null,
    val srDistToLow20Pct: Double? = null,
    val closed5mSrRangePos50: Double? = null,
    val closed5mSrDistToLow20Pct: Double? = null,
    val rangeWidth20Pct: Double? = null,
    val ret1Pct: Double? = null,
    val closed5mOiDeltaPct: Double? = null,
    val closed5mOiDelta20Pct: Double? = null,
    val pazBlendAb: Double? = null,
    val isCleanBull: Boolean = false,
    val isCleanBear: Boolean = false,
    val isAPlusLong: Boolean = false,
    val isAPlusShort: Boolean = false,
    val isNearEarlyBull: Boolean = false,
    val isChoppy: Boolean = false,
    val isDeadMarket: Boolean = false,
    val longTrap: Boolean = false,
    val shortTrap: Boolean = false,
    val leveragedStandoff: Boolean = false,
    val isLeveragedStandoff: Boolean = false,
    val squeezeRisk: Boolean = false,
    val warningFlags: List<String> = emptyList()
) {
    /**
     * Converts this IPC snapshot row into a provenance-tagged [TelemetrySnapshot].
     * Missing/non-finite numeric values are recorded in `missingFields` and NEVER coerced to `0.0`.
     */
    fun toTelemetrySnapshot(
        schemaVersion: Int = ScannerIpcContract.ML_HARVEST_CSV_SCHEMA_VERSION,
        headerFingerprint: String? = null
    ): TelemetrySnapshot {
        val nums = LinkedHashMap<String, Double>()
        val missing = ArrayList<String>()

        fun putNum(id: String, v: Double?) {
            if (v != null && v.isFinite()) nums[id] = v else missing.add(id)
        }
        putNum("LIVE_PRICE", livePrice)
        putNum("STRUCT", struct.toDouble())
        putNum("TACT", tact.toDouble())
        putNum("INV", inv.toDouble())
        putNum("CROWD", crowd.toDouble())
        putNum("TRADE", trade.toDouble())
        putNum("OI_DELTA_PCT", oiDeltaPct)
        putNum("OI_20B_PCT", oi20bPct)
        putNum("SMPE_RATIO", smpeRatio)
        putNum("DELTA_PCT", deltaPct)
        putNum("CLOSED_DELTA_PCT", closedDeltaPct)
        putNum("BUY_SHARE_PCT", buySharePct)
        putNum("SELL_SHARE_PCT", sellSharePct)
        putNum("EFFORT_RATIO", effortRatio)
        putNum("BAR_ELAPSED_RATIO", barElapsedRatio)
        putNum("EFFORT_PACE", effortPace)
        putNum("CLOSED_EFFORT_RATIO", closedEffortRatio)
        putNum("MAX_CLOSED_EFFORT_RATIO_20", maxClosedEffortRatio20)
        putNum("VOL_SCALE", volScale)
        putNum("RAW_INTENSITY", rawIntensity)
        putNum("LATEST_MOVE_PCT", latestMovePct)
        putNum("CHANGE_24H_PCT", priceChange24hPct)
        putNum("QUOTE_VOL_24H", quoteVolume24h)
        putNum("SR_RANGE_POS_50", srRangePos50)
        putNum("SR_RANGE_POS_20", srRangePos20)
        putNum("SR_DIST_TO_LOW_20_PCT", srDistToLow20Pct)
        putNum("CLOSED_5M_SR_RANGE_POS_50", closed5mSrRangePos50)
        putNum("CLOSED_5M_SR_DIST_TO_LOW_20_PCT", closed5mSrDistToLow20Pct)
        putNum("RANGE_WIDTH_20_PCT", rangeWidth20Pct)
        putNum("RET_1_PCT", ret1Pct)
        putNum("CLOSED_5M_OI_DELTA_PCT", closed5mOiDeltaPct)
        putNum("CLOSED_5M_OI_20B_PCT", closed5mOiDelta20Pct)
        putNum("PAZ_BLEND_AB", pazBlendAb)
        putNum("OI_DELTA_STREAK_SCANS", oiDeltaStreakScans.toDouble())
        putNum("MARK_INDEX_BASIS", markIndexBasisPct)
        putNum("FUNDING_RATE", fundingRatePct)

        val enums = LinkedHashMap<String, String>()
        fun putEnum(id: String, v: String?) {
            if (!v.isNullOrBlank()) enums[id] = v else missing.add(id)
        }
        putEnum("CONFIRMED_STAGE", confirmedStage)
        putEnum("BEAR_SUB_STAGE", bearSubStage)
        putEnum("OI_REGIME", oiRegime)
        putEnum("OI_20B_REGIME", oi20bRegime)
        putEnum("FLOW_REGIME", flowRegime)
        putEnum("CONSENSUS", consensus)
        putEnum("INTENT", intent)
        putEnum("TRADEABILITY_TIER", tradeabilityTier)
        if (exitClassification.isNotBlank()) enums["EXIT_CLASSIFICATION"] = exitClassification
        if (smpeRegime.isNotBlank()) enums["SMPE_REGIME"] = smpeRegime
        if (smpeDominance.isNotBlank()) enums["SMPE_DOMINANCE"] = smpeDominance

        val bools = linkedMapOf(
            "IS_CLEAN_BULL" to isCleanBull,
            "IS_CLEAN_BEAR" to isCleanBear,
            "IS_A_PLUS_LONG" to isAPlusLong,
            "IS_A_PLUS_SHORT" to isAPlusShort,
            "IS_NEAR_EARLY_BULL" to isNearEarlyBull,
            "IS_CHOPPY" to isChoppy,
            "IS_DEAD_MARKET" to isDeadMarket,
            "LONG_TRAP" to longTrap,
            "SHORT_TRAP" to shortTrap,
            "LEVERAGED_STANDOFF" to leveragedStandoff,
            "IS_LEVERAGED_STANDOFF" to isLeveragedStandoff,
            "SQUEEZE_RISK" to squeezeRisk,
            "HAS_SQUEEZE_RISK" to squeezeRisk
        )

        val availability = when {
            nums.isEmpty() -> TelemetryAvailability.NO_DATA
            missing.isNotEmpty() || !hasClosedBar -> TelemetryAvailability.PARTIAL
            else -> TelemetryAvailability.AVAILABLE
        }
        val refOpen = barOpenTimeMs ?: activeBarOpenTimeMs ?: 0L
        val refClose = barCloseTimeMs ?: activeBarCloseTimeMs ?: 0L
        val lag = captureLagMs ?: if (refClose > 0L) TelemetrySnapshot.computeCaptureLagMs(capturedAtMs, refClose) else 0L

        return TelemetrySnapshot(
            observationId = "ipc-${symbol}-${timeframe}-${refClose.takeIf { it > 0L } ?: capturedAtMs}",
            symbol = symbol,
            timeframe = timeframe,
            barOpenTimeMs = refOpen,
            barCloseTimeMs = refClose,
            capturedAtMs = capturedAtMs,
            captureLagMs = lag,
            provenance = ObservationProvenance.SCANNER_IPC_LIVE,
            availability = availability,
            schemaVersion = "scanner_snapshot_v$schemaVersion",
            headerFingerprint = headerFingerprint,
            methodologyTag = if (isStale) "IPC_STALE" else "IPC_FRESH",
            sourceEntry = ScannerIpcContract.PATH_SNAPSHOT,
            numericValues = nums,
            enumValues = enums,
            booleanValues = bools,
            missingFields = missing
        )
    }

    /**
     * Checks whether this snapshot row genuinely corresponds to a selected chart candle.
     * Strict rule: must NOT be stale, timeframe must match strictly (case-insensitive),
     * symbol must match, and bar close time must match the selected candle's close time
     * (within 1s tolerance for exchange closeTime rounding). Never substitutes a live row
     * for an older historical candle.
     */
    fun matchesChartCandle(
        targetSymbol: String,
        targetTimeframe: String,
        candleOpenTimeMs: Long,
        candleCloseTimeMs: Long,
        isCandleClosed: Boolean
    ): Boolean {
        if (isStale) return false
        if (!symbol.equals(targetSymbol, ignoreCase = true)) return false
        if (!timeframe.equals(targetTimeframe, ignoreCase = true)) return false
        return if (isCandleClosed) {
            val closedClose = barCloseTimeMs ?: return false
            val closedOpen = barOpenTimeMs ?: return false
            kotlin.math.abs(closedOpen - candleOpenTimeMs) <= 1_000L &&
                kotlin.math.abs(closedClose - candleCloseTimeMs) <= 1_000L
        } else {
            val activeOpen = activeBarOpenTimeMs ?: return false
            kotlin.math.abs(activeOpen - candleOpenTimeMs) <= 1_000L
        }
    }
}

@Serializable
data class TelemetryEventsResponseDto(
    val generatedAtMs: Long = 0L,
    val query: TelemetryQueryEchoDto = TelemetryQueryEchoDto(),
    val count: Int = 0,
    val events: List<ScannerRecordedRuleEventDto> = emptyList()
)

@Serializable
data class ScannerRecordedScanPointDto(
    val timestampMs: Long = 0L,
    val livePrice: Double? = null,
    val struct: Int = 0,
    val tact: Int = 0,
    val inv: Int = 0,
    val crowd: Int = 0,
    val trade: Int = 0,
    val oiDeltaPct: Double? = null,
    val oi20bPct: Double? = null,
    val effortRatio: Double? = null,
    val volScale: Double? = null,
    val change24hPct: Double? = null,
    val confirmedStage: String = "",
    val oiRegime: String = "",
    val flowRegime: String = "",
    val bearSubStage: String = "",
    val pendingStage: String? = null,
    val pendingCount: Int = 0,
    val warningFlags: List<String> = emptyList(),
    val isChoppy: Boolean = false,
    val isDeadMarket: Boolean = false,
    val isHighIntensity: Boolean = false,
    val isCleanBull: Boolean = false,
    val isCleanBear: Boolean = false,
    val isAPlusLong: Boolean = false,
    val isAPlusShort: Boolean = false,
    val isNearEarlyBull: Boolean = false,
    val isLeveragedStandoff: Boolean = false,
    val smpeRatio: Double? = null,
    val smpeRegime: String = "",
    val smpeDominance: String = "",
    val longAccountPct: Double? = null,
    val shortAccountPct: Double? = null,
    val longCapitalDeltaPct: Double? = null,
    val shortCapitalDeltaPct: Double? = null,
    val deltaPct: Double? = null,
    val priceDeltaPct: Double? = null,
    val priceDelta20Pct: Double? = null,
    val oiRegime20: String = "",
    val oiPercentile50: Double? = null,
    val fundingRatePct: Double? = null,
    val markIndexBasisPct: Double? = null,
    val leverageScore: Int? = null,
    val globalLsRatio: Double? = null,
    val crowdingSide: String = "",
    val flowEfficiency: Double? = null,
    val directionalEfficiency: Double? = null,
    val effSlope: Double? = null,
    val volSlope: Double? = null,
    val persistenceCount: Int? = null,
    val currentRegimeAgeBars: Int? = null,
    val convictionBullPct: Int? = null,
    val consensusState: String = "",
    val intentState: String = "",
    val invVsFlowBias: String = "",
    val tradeabilityTier: String = "",
    val totalConfidence: Int? = null,
    val rawStruct: Int? = null,
    val rawTact: Int? = null,
    val flowScore: Int? = null,
    val rawIntensityYardstick: Double? = null,
    val latestRawMovePct: Double? = null,
    val intensityRatio: Double? = null,
    val quoteVolume24h: Double? = null,
    val activeCandleOpen: Double? = null,
    val exitClassification: String = "",
    val closedEffortRatio: Double? = null,
    val barElapsedRatio: Double? = null,
    val effortPace: Double? = null,
    val oiDeltaStreakScans: Int? = null,
    val closedDeltaPct: Double? = null,
    val buySharePct: Double? = null,
    val sellSharePct: Double? = null
)

@Serializable
data class ScannerMarketContextDto(
    val timeframe: String = "",
    val capturedAtMs: Long = 0L,
    val universeSize: Int = 0,
    val btcLivePrice: Double? = null,
    val btcConfirmedStage: String? = null,
    val btcFlowRegime: String? = null,
    val btcOiRegime: String? = null,
    val btcChange24hPct: Double? = null,
    val btcFundingRatePct: Double? = null
)

@Serializable
data class ScannerTrajectorySummaryDto(
    val scanCount: Int = 0,
    val windowDurationMs: Long = 0L,
    val priceChangeOverWindowPct: Double = 0.0,
    val structDelta: Int = 0,
    val tactDelta: Int = 0,
    val invDelta: Int = 0,
    val crowdDelta: Int = 0,
    val tradeDelta: Int = 0,
    val oiDeltaAccumPct: Double = 0.0
)

@Serializable
data class ScannerRecordedRuleEventDto(
    val id: String = UUID.randomUUID().toString(),
    val ruleId: String = "",
    val ruleName: String = "",
    val tag: String = "",
    val symbol: String = "",
    val timeframe: String = "",
    val triggeredAtMs: Long = 0L,
    val matchedConditionsSummary: List<String> = emptyList(),
    val historyPoints: List<ScannerRecordedScanPointDto> = emptyList(),
    val priorHistoryPoints: List<ScannerRecordedScanPointDto> = emptyList(),
    val postTriggerPoints: List<ScannerRecordedScanPointDto> = emptyList(),
    val marketContext: ScannerMarketContextDto? = null,
    val preTriggerSummary: ScannerTrajectorySummaryDto? = null,
    val triggerSource: String = "RECORD_ACTION",
    val maxPostTriggerScans: Int? = null,
    val requestedPreTriggerScans: Int? = null,
    val preHistoryTrimmed: Boolean = false,
    val postHistoryTrimmed: Boolean = false
)
