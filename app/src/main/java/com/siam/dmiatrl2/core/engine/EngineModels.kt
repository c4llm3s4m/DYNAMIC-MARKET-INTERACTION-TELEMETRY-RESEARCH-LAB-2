package com.siam.dmiatrl2.core.engine

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import kotlinx.serialization.Serializable
import java.util.Locale
import kotlin.math.abs

/**
 * Pure-Kotlin V5 engine models ported verbatim from PerpRadarScanner (read-only oracle).
 * ZERO Android/UI imports, ZERO PaperBot logic.
 */

data class EngineKline(
    val openTimeMs: Long,
    val closeTimeMs: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
    val takerBuyBaseVolume: Double = 0.0
) {
    val takerSellBaseVolume: Double get() = (volume - takerBuyBaseVolume).coerceAtLeast(0.0)
    val volumeDelta: Double get() = takerBuyBaseVolume - takerSellBaseVolume
}

data class EngineOiPoint(
    val timestampMs: Long,
    val oiContracts: Double,
    val oiNotionalUsd: Double = 0.0
)

data class EngineRatioPoint(
    val timestampMs: Long,
    val longAccount: Double,
    val shortAccount: Double,
    val longShortRatio: Double
) {
    val effectiveLong: Double get() = longAccount
    val effectiveShort: Double get() = shortAccount
    val ratioDouble: Double get() = if (longShortRatio > 0.0) longShortRatio else if (shortAccount > 0.0) longAccount / shortAccount else 1.0
}

data class EnginePremiumIndex(
    val symbol: String,
    val markPrice: Double,
    val indexPrice: Double,
    val lastFundingRate: Double,
    val nextFundingTimeMs: Long = 0L,
    val timestampMs: Long = 0L
)

data class EngineTicker24h(
    val symbol: String,
    val priceChangePct: Double,
    val quoteVolume24h: Double,
    val lastPrice: Double = 0.0,
    val closeTimeMs: Long = 0L
)

@Serializable
data class PersistedHysteresisEntry(
    val symbol: String,
    val timeframe: String,
    val confirmedStage: String,
    val confirmedBearSubStage: String,
    val pendingStage: String? = null,
    val pendingBearSubStage: String? = null,
    val pendingCount: Int = 0
)

@Serializable
data class PersistedEngineState(
    val hysteresis: List<PersistedHysteresisEntry> = emptyList(),
    val oiStreaks: Map<String, Int> = emptyMap(),
    val lastEvaluatedBarClose: Map<String, Long> = emptyMap(),
    val lastRuleBarClose: Map<String, Long> = emptyMap(),
    val cooldownRemaining: Map<String, Int> = emptyMap(),
    val recordingConfigJson: String? = null,
    val savedAtMs: Long = 0L
)

enum class ValtMoveMode { BODY_ONLY, FULL_CANDLE }

data class ValtVolatilityState(
    val moveMode: ValtMoveMode = ValtMoveMode.FULL_CANDLE,
    val valtPeriod: Int = 20,
    val targetVolPct: Double = 1.5,
    val highIntensityPct: Double = 4.0,
    val rawIntensityYardstick: Double = 0.0,
    val volScaleFactor: Double = 1.0,
    val latestRawMovePct: Double = 0.0,
    val intensityRatio: Double = 0.0,
    val isDeadMarket: Boolean = false,
    val isHighIntensity: Boolean = false
) {
    companion object {
        fun activeDefault(mode: ValtMoveMode = ValtMoveMode.FULL_CANDLE) = ValtVolatilityState(
            moveMode = mode, volScaleFactor = 1.0, isDeadMarket = false, isHighIntensity = false
        )
    }
}

enum class BearSubStage(val label: String) {
    NONE(""),
    EARLY_BEAR("EARLY BEAR"),
    ESTABLISHED_BEAR("ESTABLISHED BEAR")
}

enum class WarningFlag {
    DEAD_MARKET,
    LOW_TRADEABILITY,
    LONG_TRAP,
    SQUEEZE_RISK,
    LEVERAGED_STANDOFF
}

data class GateCheckItem(val label: String, val passed: Boolean, val detail: String)

data class CleanGateChecklist(
    val isClean: Boolean = false,
    val gate1Passed: Boolean = false,
    val gate2Passed: Boolean = false,
    val gate3Passed: Boolean = false,
    val gates: List<GateCheckItem> = emptyList()
)

data class Card3SmpeState(
    val longAccountPct: Double = 0.5,
    val shortAccountPct: Double = 0.5,
    val totalNotionalOI: Double = 0.0,
    val longCapital: Double = 0.0,
    val shortCapital: Double = 0.0,
    val capitalRatio: Double = 1.0,
    val netInventory: Double = 0.0,
    val longCapitalDeltaPct: Double = 0.0,
    val shortCapitalDeltaPct: Double = 0.0,
    val inventoryMomentum: Double = 0.0,
    val positioningSpread: Double = 0.0,
    val smpePriceDeltaPct: Double = 0.0,
    val dominanceLabel: String = "BALANCED",
    val dominanceColorHex: Long = 0xFF9CA3AF,
    val regimeLabel: String = "NEUTRAL",
    val regimeColorHex: Long = 0xFF9CA3AF
)

data class ExitClassificationState(
    val isApplicable: Boolean = false,
    val classification: String = "",
    val confidencePct: Int = 0,
    val violenceScore: Int = 0,
    val priceSeverity: Int = 0,
    val oiSeverity: Int = 0,
    val effortSeverity: Int = 0,
    val deltaSeverity: Int = 0,
    val leverageBonus: Int = 0,
    val smpeMitigation: Int = 0
)

data class Card6OiFlowRegimeState(
    val activeRegime: String = "NEUTRAL",
    val activeRegimeColorHex: Long = 0xFF9CA3AF,
    val strengthLevel: String = "LOW",
    val priceDelta: Double = 0.0,
    val priceDeltaPct: Double = 0.0,
    val oiDelta: Double = 0.0,
    val oiDeltaPercent: Double = 0.0,
    val cvdDelta: Double = 0.0,
    val cvdConfirmation: String = "NEUTRAL",
    val passesFilter: Boolean = false,
    val anchorAgeMs: Long = 0L,
    val oiDelta20Pct: Double = 0.0,
    val priceDelta20Pct: Double = 0.0,
    val oiRegime20: String = "BALANCED OI TRAJECTORY",
    val oiRegime20ColorHex: Long = 0xFF9CA3AF,
    val oiPercentile50: Double = 50.0,
    val fundingRatePct: Double = 0.0,
    val markIndexBasisPct: Double = 0.0,
    val leverageScore: Int = 0,
    val leverageEnvironment: String = "LOW",
    val exitClassification: ExitClassificationState = ExitClassificationState()
)

data class WyckoffDebugState(
    val buyVol: Double = 0.0,
    val sellVol: Double = 0.0,
    val totalVol: Double = 0.0,
    val avg20Vol: Double = 0.0,
    val effortRatio: Double = 1.0,
    val flowEfficiency: Double = 0.0,
    val flowEffLabel: String = "NORMAL_AUCTION",
    val directionalEfficiency: Double = 0.0,
    val effSlope: Double = 0.0,
    val volSlope: Double = 0.0,
    val persistenceCount: Int = 1,
    val currentRegimeAgeBars: Int = 1
)

data class Card7OrderFlowRegimeState(
    val activeRegime: String = "BALANCED FLOW",
    val activeRegimeColorHex: Long = 0xFF9CA3AF,
    val netDelta: Double = 0.0,
    val deltaPct: Double = 0.0,
    val buySharePct: Double = 50.0,
    val sellSharePct: Double = 50.0,
    val priceDeltaPct: Double = 0.0,
    val effortVsResult: String = "NORMAL EFFORT / AUCTION",
    val momentumLabel: String = "STABLE →",
    val directionalEfficiencyBias: String = "NEUTRAL",
    val persistenceLabel: String = "INITIAL (1w)",
    val convictionBullPct: Int = 50,
    val debugState: WyckoffDebugState = WyckoffDebugState()
)

data class Card8Breakdown(
    val smpeRegimePts: Int = 0, val smpeDomPts: Int = 0, val cvdTrendPts: Int = 0, val whalePosPts: Int = 0,
    val rawStructuralScore: Int = 50, val counterFlowBars: Int = 0, val decayPts: Int = 0,
    val structuralDirectionScore: Int = 50, val flowRegimePts: Int = 0, val flowEffPts: Int = 0,
    val dirEffBiasPts: Int = 0, val persistencePts: Int = 0, val momentumPts: Int = 0,
    val rawFlowScore: Int = 50, val flowDevPts: Int = 0, val oiRegimePts: Int = 0,
    val rawTacticalScore: Int = 50, val capDeltaPts: Int = 0, val oi20RegimePts: Int = 0,
    val whaleAlignPts: Int = 0, val inventoryScore: Int = 50, val longCapitalDeltaPct: Double = 0.0,
    val shortCapitalDeltaPct: Double = 0.0, val fundingMagPts: Int = 0, val basisAlignPts: Int = 0,
    val skewAlignPts: Int = 0, val oiDivergencePts: Int = 0, val crowdingRiskScore: Int = 0,
    val crowdingSide: String = "LONG", val fundingRatePct: Double = 0.0, val markIndexBasisPct: Double = 0.0,
    val globalLsRatio: Double = 1.0, val leverageScore: Int = 0, val directionalEdge: Double = 0.0,
    val isAlignedWithCrowding: Boolean = false, val crowdingDeduction: Double = 0.0,
    val structuralFloor: Int = 0, val tradeabilityScore: Int = 0, val tradeabilityTier: String = "DO NOT TOUCH"
)

data class MarketStateSummary(val headline: String = "", val expectedBehavior: String = "")

data class Card8FlowConsensusState(
    val invVsFlowLabel: String = "ALIGNED / BALANCED",
    val invVsFlowBias: String = "NEUTRAL",
    val isLeveragedStandoff: Boolean = false,
    val rawStructuralScore: Int = 50,
    val structuralDirectionScore: Int = 50,
    val structuralDirectionLabel: String = "BALANCED",
    val flowScore: Int = 50,
    val flowLabel: String = "NEUTRAL FLOW",
    val rawTacticalScore: Int = 50,
    val tacticalDirectionScore: Int = 50,
    val tacticalDirectionLabel: String = "BALANCED",
    val inventoryScore: Int = 50,
    val inventoryLabel: String = "BALANCED",
    val crowdingSide: String = "LONG",
    val crowdingRiskScore: Int = 0,
    val crowdingRiskLabel: String = "LOW",
    val tradeabilityScore: Int = 0,
    val tradeabilityTier: String = "DO NOT TOUCH",
    val campaignStage: String = "RANGEBOUND / ROTATION",
    val intentState: String = "NEUTRAL AUCTION",
    val intentColorHex: Long = 0xFF9CA3AF,
    val intentDescription: String = "",
    val consensusState: String = "NEUTRAL",
    val consensusColorHex: Long = 0xFF9CA3AF,
    val totalConfidence: Int = 0,
    val confidenceLabel: String = "LOW",
    val tradeConviction: String = "LOW",
    val marketStateSummary: MarketStateSummary = MarketStateSummary(),
    val narrative: String = "",
    val breakdown: Card8Breakdown = Card8Breakdown()
)

data class FlowSnapshot(val timestampMs: Long, val price: Double, val openInterest: Double, val cumulativeVolumeDelta: Double)
data class SmartMoneySnapshot(val timestampMs: Long, val longPositionPct: Double, val shortPositionPct: Double, val price: Double, val totalNotionalOI: Double)
data class OrderFlowSnapshot(val timestampMs: Long, val deltaPct: Double, val priceDeltaPct: Double, val regimeStr: String, val effortRatio: Double, val flowEfficiency: Double, val directionalEfficiency: Double)
data class StageHysteresisState(val confirmedStage: String, val confirmedBearSubStage: BearSubStage, val pendingStage: String?, val pendingBearSubStage: BearSubStage?, val pendingCount: Int)
data class StageTransitionEvent(val id: Long, val timestampMs: Long, val symbol: String, val timeframe: String, val fromStage: String, val toStage: String, val tradeabilityScore: Int, val tradeabilityTier: String, val price: Double)

data class LocalEvaluationInput(
    val symbol: String,
    val timeframe: String,
    val livePrice: Double,
    val klines: List<EngineKline>,
    val openInterestHist: List<EngineOiPoint> = emptyList(),
    val topTraderPosition: List<EngineRatioPoint> = emptyList(),
    val globalLongShort: List<EngineRatioPoint> = emptyList(),
    val premiumIndex: EnginePremiumIndex? = null,
    val liveOpenInterest: Double? = null,
    val priceChange24hPct: Double = 0.0,
    val quoteVolume24h: Double = 0.0,
    val moveMode: ValtMoveMode = ValtMoveMode.FULL_CANDLE,
    val targetVolPct: Double? = null,
    val nowMs: Long = System.currentTimeMillis()
)

data class LocalEvaluationResult(
    val symbol: String,
    val timeframe: String,
    val card3: Card3SmpeState,
    val card6: Card6OiFlowRegimeState,
    val card7: Card7OrderFlowRegimeState,
    val card8: Card8FlowConsensusState,
    val valtState: ValtVolatilityState,
    val confirmedStage: String,
    val confirmedBearSubStage: BearSubStage,
    val warningFlags: List<WarningFlag>,
    val isChoppy: Boolean,
    val cleanBull: CleanGateChecklist,
    val cleanBear: CleanGateChecklist,
    val isAPlusLong: Boolean,
    val isAPlusShort: Boolean,
    val isNearEarlyBull: Boolean,
    val oiDeltaStreakScans: Int,
    val updatedAtMs: Long
)

/**
 * Bounded per-(symbol, timeframe) in-memory history buffer for the ported V5 engines.
 * Mirrors PerpRadarScanner's `SymbolSession` buffers + `oiDeltaStreakScans` without Android imports.
 */
class EngineSessionBuffer(
    val symbol: String,
    val maxFlowSnapshots: Int = 200,
    val maxSmpeSnapshots: Int = 120,
    val maxTfSnapshots: Int = 60,
    val maxVolHistory: Int = 20
) {
    private val flowSnapshots = ArrayDeque<FlowSnapshot>()
    private val smpeSnapshots = ArrayDeque<SmartMoneySnapshot>()
    private val volumeHistory = ArrayDeque<Double>()
    private val tfWindowSnapshots = HashMap<String, ArrayDeque<OrderFlowSnapshot>>()
    private val dirEffHistories = HashMap<String, ArrayDeque<Double>>()
    private val lastProcessedTfClose = HashMap<String, Long>()
    private val oiStreaks = HashMap<String, Int>()
    private var lastCvd = 0.0

    fun getSnapshots(): List<FlowSnapshot> = flowSnapshots.toList()
    fun hasValidOpenInterestSnapshots(): Boolean = flowSnapshots.any { it.openInterest > 0.0 }
    fun appendFlowSnapshot(snap: FlowSnapshot) {
        if (flowSnapshots.size >= maxFlowSnapshots) flowSnapshots.removeFirst()
        flowSnapshots.addLast(snap)
    }
    fun setCvdBaseline(cvd: Double) { lastCvd = cvd }
    fun computeNextLiveCvd(latestDelta: Double): Double = lastCvd + latestDelta

    fun getSmartMoneySnapshots(): List<SmartMoneySnapshot> = smpeSnapshots.toList()
    fun appendSmartMoneySnapshot(snap: SmartMoneySnapshot) {
        val last = smpeSnapshots.lastOrNull()
        if (last != null &&
            last.longPositionPct == snap.longPositionPct &&
            last.shortPositionPct == snap.shortPositionPct &&
            abs(snap.timestampMs - last.timestampMs) < 60_000L
        ) return
        if (smpeSnapshots.size >= maxSmpeSnapshots) smpeSnapshots.removeFirst()
        smpeSnapshots.addLast(snap)
    }

    fun getVolumeHistory(): List<Double> = volumeHistory.toList()
    fun seedVolumeHistoryIfNeeded(closedCandles: List<EngineKline>) {
        if (volumeHistory.isNotEmpty() || closedCandles.isEmpty()) return
        for (c in closedCandles.takeLast(maxVolHistory)) {
            if (volumeHistory.size >= maxVolHistory) volumeHistory.removeFirst()
            volumeHistory.addLast(c.volume)
        }
    }

    private fun tfKey(tf: String) = tf.trim().lowercase(Locale.US)
    fun getLastProcessedTfCloseTime(tf: String): Long = lastProcessedTfClose[tfKey(tf)] ?: 0L
    fun getTfWindowSnapshots(tf: String): List<OrderFlowSnapshot> = tfWindowSnapshots[tfKey(tf)]?.toList().orEmpty()
    fun getDirEffHistory(tf: String): List<Double> = dirEffHistories[tfKey(tf)]?.toList().orEmpty()

    fun appendTfWindowSnapshot(tf: String, snapshot: OrderFlowSnapshot, dirEff: Double) {
        val k = tfKey(tf)
        val q = tfWindowSnapshots.getOrPut(k) { ArrayDeque() }
        if (q.size >= maxTfSnapshots) q.removeFirst()
        q.addLast(snapshot)
        val dq = dirEffHistories.getOrPut(k) { ArrayDeque() }
        if (dq.size >= maxTfSnapshots) dq.removeFirst()
        dq.addLast(dirEff)
        lastProcessedTfClose[k] = maxOf(lastProcessedTfClose[k] ?: 0L, snapshot.timestampMs)
    }

    /** Updates signed consecutive scan streak for `oiDeltaPercent`. Zero/non-finite resets to 0. */
    fun updateOiDeltaStreak(tf: String, oiDeltaPercent: Double): Int {
        val k = tfKey(tf)
        if (!oiDeltaPercent.isFinite() || oiDeltaPercent == 0.0) {
            oiStreaks[k] = 0
            return 0
        }
        val prev = oiStreaks[k] ?: 0
        val next = if (oiDeltaPercent > 0.0) {
            if (prev > 0) prev + 1 else 1
        } else {
            if (prev < 0) prev - 1 else -1
        }
        oiStreaks[k] = next
        return next
    }

    fun exportOiStreaks(): Map<String, Int> = oiStreaks.toMap()

    fun restoreOiStreaks(streaks: Map<String, Int>) {
        oiStreaks.clear()
        for ((tf, v) in streaks) oiStreaks[tfKey(tf)] = v
    }
}

fun timeframeDurationMs(timeframe: String): Long {
    val norm = timeframe.trim().lowercase(Locale.US)
    return ChartTimeframe.entries.firstOrNull { it.apiValue == norm }?.durationMs ?: 300_000L
}

/** Bounded cache of per-symbol [EngineSessionBuffer]s preventing unbounded RAM growth. */
class TelemetryHistoryBuffer(private val maxSymbols: Int = 60) {
    private val map = LinkedHashMap<String, EngineSessionBuffer>(16, 0.75f, true)

    @Synchronized
    fun getOrCreate(symbol: String): EngineSessionBuffer {
        val key = symbol.trim().uppercase(Locale.US)
        map[key]?.let { return it }
        if (map.size >= maxSymbols) {
            val eldest = map.keys.firstOrNull()
            if (eldest != null) map.remove(eldest)
        }
        return EngineSessionBuffer(key).also { map[key] = it }
    }

    /** Exports `"SYMBOL|tf" -> streak` map for lightweight SQLite persistence across restarts. */
    @Synchronized
    fun exportOiStreaks(): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for ((sym, buf) in map) {
            for ((tf, streak) in buf.exportOiStreaks()) {
                if (streak != 0) out["$sym|$tf"] = streak
            }
        }
        return out
    }

    @Synchronized
    fun restoreOiStreaks(persisted: Map<String, Int>) {
        val grouped = HashMap<String, MutableMap<String, Int>>()
        for ((key, streak) in persisted) {
            val sep = key.indexOf('|')
            if (sep <= 0 || sep >= key.length - 1) continue
            val sym = key.substring(0, sep).trim().uppercase(Locale.US)
            val tf = key.substring(sep + 1).trim().lowercase(Locale.US)
            grouped.getOrPut(sym) { HashMap() }[tf] = streak
        }
        for ((sym, streaks) in grouped) {
            getOrCreate(sym).restoreOiStreaks(streaks)
        }
    }

    @Synchronized
    fun clear() = map.clear()
}
