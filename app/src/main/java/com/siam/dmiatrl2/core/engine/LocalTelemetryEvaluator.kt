package com.siam.dmiatrl2.core.engine

import com.siam.dmiatrl2.core.chart.OhlcvCandle
import com.siam.dmiatrl2.core.chart.OiSample
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot

/**
 * Orchestrates the ported pure-Kotlin V5 engine pipeline and adapts results into
 * DMIATRL2's canonical [TelemetrySnapshot] tagged [ObservationProvenance.DMIATRL2_LOCAL_ENGINE].
 *
 * Strict invariants:
 * - Zero Android/UI imports, zero PaperBot logic.
 * - Non-finite values (`NaN`, `Infinity`) are omitted and recorded in `missingFields`
 *   — NEVER coerced to `0.0`.
 * - Missing optional inputs (`openInterestHist`, `topTraderPosition`, `premiumIndex`,
 *   `takerBuyBaseVolume`) are surfaced explicitly in `missingFields` so parity checks
 *   and Rule Studio drafts remain scientifically honest.
 */
object LocalTelemetryEvaluator {

    const val LOCAL_SCHEMA_VERSION = "dmiatrl2_local_v5"
    const val METHODOLOGY_TAG_FULL_CANDLE = "V5_LOCAL_FULL_CANDLE"
    const val METHODOLOGY_TAG_BODY_ONLY = "V5_LOCAL_BODY_ONLY"

    fun evaluate(
        input: LocalEvaluationInput,
        historyBuffer: TelemetryHistoryBuffer = TelemetryHistoryBuffer(),
        hysteresisTracker: StageHysteresisTracker = StageHysteresisTracker()
    ): LocalEvaluationResult {
        val buffer = historyBuffer.getOrCreate(input.symbol)
        val smpe = SmpeEngine.evaluate(input, buffer)
        val orderFlow = OrderFlowWyckoffEngine.evaluate(input, buffer)
        val oiFlow = OiFlowRegimeEngine.evaluate(input, buffer, smpe, orderFlow)
        val targetVol = input.targetVolPct ?: ValtEngine.defaultSpecForTimeframe(input.timeframe).minTargetVolPct
        val valt = ValtEngine.evaluateKlines(
            klines = input.klines,
            timeframe = input.timeframe,
            targetVolPct = targetVol,
            moveMode = input.moveMode
        )
        val card8 = FlowConsensusEngine.evaluate(input, buffer, smpe, oiFlow, orderFlow)
        val (hystState, _) = hysteresisTracker.update(
            symbol = input.symbol,
            tf = input.timeframe,
            rawStage = card8.campaignStage,
            crowd = card8.crowdingRiskScore,
            trade = card8.tradeabilityScore,
            tier = card8.tradeabilityTier,
            price = input.livePrice,
            nowMs = input.nowMs
        )
        val warnings = ScannerEvaluator.computeWarningFlags(
            card6 = oiFlow,
            card7 = orderFlow,
            card8 = card8,
            stageOverride = hystState.confirmedStage,
            valt = valt
        )
        val isChoppy = card8.tradeabilityTier == "CHOPPY"
        val cleanBull = ScannerEvaluator.evaluateCleanEarlyBull(
            hystState.confirmedStage, oiFlow, orderFlow, card8, warnings, valt
        )
        val cleanBear = ScannerEvaluator.evaluateCleanEarlyBear(
            hystState.confirmedStage, hystState.confirmedBearSubStage, oiFlow, orderFlow, card8, warnings, valt
        )
        val aPlusLong = ScannerEvaluator.evaluateAPlusLong(
            hystState.confirmedStage, oiFlow, orderFlow, card8, warnings, valt
        )
        val aPlusShort = ScannerEvaluator.evaluateAPlusShort(
            hystState.confirmedStage, hystState.confirmedBearSubStage, oiFlow, orderFlow, card8, warnings, valt
        )
        val nearEarlyBull = ScannerEvaluator.isNearEarlyBull(hystState.confirmedStage, card8, warnings)
        val streak = buffer.updateOiDeltaStreak(input.timeframe, oiFlow.oiDeltaPercent)

        return LocalEvaluationResult(
            symbol = input.symbol.trim().uppercase(),
            timeframe = input.timeframe.trim(),
            card3 = smpe,
            card6 = oiFlow,
            card7 = orderFlow,
            card8 = card8,
            valtState = valt,
            confirmedStage = hystState.confirmedStage,
            confirmedBearSubStage = hystState.confirmedBearSubStage,
            warningFlags = warnings,
            isChoppy = isChoppy,
            cleanBull = cleanBull,
            cleanBear = cleanBear,
            isAPlusLong = aPlusLong,
            isAPlusShort = aPlusShort,
            isNearEarlyBull = nearEarlyBull,
            oiDeltaStreakScans = streak,
            updatedAtMs = input.nowMs
        )
    }

    /**
     * Converts a [LocalEvaluationResult] into a canonical [TelemetrySnapshot] using the
     * exact same `TelemetryFieldCatalog` IDs emitted by PerpRadarScanner `/snapshot`.
     *
     * Any `extraNumericOverrides` containing `NaN`/`Infinity` are rejected cleanly and
     * appended to `missingFields`.
     */
    fun toTelemetrySnapshot(
        result: LocalEvaluationResult,
        input: LocalEvaluationInput,
        hasTakerBuyVolume: Boolean = true,
        extraNumericOverrides: Map<String, Double> = emptyMap()
    ): TelemetrySnapshot {
        val nums = LinkedHashMap<String, Double>()
        val missing = ArrayList<String>()

        fun putNum(id: String, value: Double?) {
            if (value != null && value.isFinite()) {
                nums[id] = value
            } else {
                missing.add(id)
            }
        }

        val hasOi = input.openInterestHist.isNotEmpty() || (input.liveOpenInterest ?: 0.0) > 0.0
        val hasSmpe = input.topTraderPosition.isNotEmpty()
        val hasPremium = input.premiumIndex != null
        val closedKlines = if (input.klines.size > 1) input.klines.dropLast(1) else emptyList()
        val activeKline = input.klines.lastOrNull()
        val lastClosed = closedKlines.lastOrNull()

        putNum("LIVE_PRICE", input.livePrice.takeIf { it > 0.0 })
        putNum("STRUCT", result.card8.structuralDirectionScore.toDouble())
        putNum("TACT", result.card8.tacticalDirectionScore.toDouble())
        putNum("INV", result.card8.inventoryScore.toDouble())
        putNum("CROWD", result.card8.crowdingRiskScore.toDouble())
        putNum("TRADE", result.card8.tradeabilityScore.toDouble())

        if (hasOi) {
            putNum("OI_DELTA_PCT", result.card6.oiDeltaPercent)
            putNum("OI_20B_PCT", result.card6.oiDelta20Pct)
            putNum("OI_DELTA_STREAK_SCANS", result.oiDeltaStreakScans.toDouble())
        } else {
            missing.add("OI_DELTA_PCT")
            missing.add("OI_20B_PCT")
            missing.add("OI_DELTA_STREAK_SCANS")
        }

        if (hasSmpe) {
            putNum("SMPE_RATIO", result.card3.capitalRatio)
        } else {
            missing.add("SMPE_RATIO")
        }

        if (hasTakerBuyVolume) {
            putNum("DELTA_PCT", result.card7.deltaPct)
            putNum("BUY_SHARE_PCT", TelemetryDerivedMetrics.buySharePct(result.card7.deltaPct))
            putNum("SELL_SHARE_PCT", TelemetryDerivedMetrics.sellSharePct(result.card7.deltaPct))
            putNum("CLOSED_DELTA_PCT", TelemetryDerivedMetrics.closedDeltaPct(input.klines, input.nowMs))
        } else {
            missing.add("DELTA_PCT")
            missing.add("BUY_SHARE_PCT")
            missing.add("SELL_SHARE_PCT")
            missing.add("CLOSED_DELTA_PCT")
        }

        putNum("EFFORT_RATIO", result.card7.debugState.effortRatio)
        val tfDuration = timeframeDurationMs(input.timeframe)
        if (activeKline != null) {
            val elapsed = TelemetryDerivedMetrics.barElapsedRatio(
                activeKline.openTimeMs,
                activeKline.closeTimeMs,
                input.nowMs,
                tfDuration
            )
            putNum("BAR_ELAPSED_RATIO", elapsed)
            putNum("EFFORT_PACE", TelemetryDerivedMetrics.effortPace(result.card7.debugState.effortRatio, elapsed))
        } else {
            missing.add("BAR_ELAPSED_RATIO")
            missing.add("EFFORT_PACE")
        }
        putNum("CLOSED_EFFORT_RATIO", TelemetryDerivedMetrics.closedEffortRatio(input.klines, input.nowMs))
        putNum("MAX_CLOSED_EFFORT_RATIO_20", TelemetryDerivedMetrics.maxClosedEffortRatio20(input.klines, input.nowMs))

        putNum("VOL_SCALE", result.valtState.volScaleFactor)
        putNum("RAW_INTENSITY", result.valtState.rawIntensityYardstick)
        putNum("LATEST_MOVE_PCT", result.valtState.latestRawMovePct)
        putNum("CHANGE_24H_PCT", input.priceChange24hPct)
        putNum("QUOTE_VOL_24H", input.quoteVolume24h)

        putNum("SR_RANGE_POS_50", TelemetryDerivedMetrics.srRangePos(input.klines, 50, input.nowMs))
        putNum("SR_RANGE_POS_20", TelemetryDerivedMetrics.srRangePos(input.klines, 20, input.nowMs))
        putNum("SR_DIST_TO_LOW_20_PCT", TelemetryDerivedMetrics.srDistToLowPct(input.klines, 20, input.nowMs))

        val ret1 = if (closedKlines.size >= 2) {
            val prev = closedKlines[closedKlines.size - 2].close
            val cur = closedKlines.last().close
            if (prev > 0.0) ((cur - prev) / prev) * 100.0 else Double.NaN
        } else {
            Double.NaN
        }
        putNum("RET_1_PCT", ret1)

        if (closedKlines.size >= 20) {
            val w20 = closedKlines.takeLast(20)
            val hi = w20.maxOf { it.high }
            val lo = w20.minOf { it.low }
            val rw = if (lo > 0.0) ((hi - lo) / lo) * 100.0 else Double.NaN
            putNum("RANGE_WIDTH_20_PCT", rw)
        } else {
            missing.add("RANGE_WIDTH_20_PCT")
        }

        if (hasPremium) {
            putNum("MARK_INDEX_BASIS", result.card6.markIndexBasisPct)
            putNum("FUNDING_RATE", result.card6.fundingRatePct)
        } else {
            missing.add("MARK_INDEX_BASIS")
            missing.add("FUNDING_RATE")
        }

        // Strict sanitization pass for any caller-supplied numeric overrides
        for ((k, v) in extraNumericOverrides) {
            if (v.isFinite()) {
                nums[k] = v
                missing.remove(k)
            } else {
                nums.remove(k)
                if (k !in missing) missing.add(k)
            }
        }

        val enums = linkedMapOf(
            "CONFIRMED_STAGE" to result.confirmedStage,
            "BEAR_SUB_STAGE" to result.confirmedBearSubStage.name,
            "OI_REGIME" to result.card6.activeRegime,
            "OI_20B_REGIME" to result.card6.oiRegime20,
            "FLOW_REGIME" to result.card7.activeRegime,
            "CONSENSUS" to result.card8.consensusState,
            "INTENT" to result.card8.intentState,
            "TRADEABILITY_TIER" to result.card8.tradeabilityTier
        )
        if (result.card6.exitClassification.isApplicable && result.card6.exitClassification.classification.isNotBlank()) {
            enums["EXIT_CLASSIFICATION"] = result.card6.exitClassification.classification
        }
        if (result.card3.regimeLabel.isNotBlank()) {
            enums["SMPE_REGIME"] = result.card3.regimeLabel
        }
        if (result.card3.dominanceLabel.isNotBlank()) {
            enums["SMPE_DOMINANCE"] = result.card3.dominanceLabel
        }

        val squeezeRisk = WarningFlag.SQUEEZE_RISK in result.warningFlags
        val bools = linkedMapOf(
            "IS_CLEAN_BULL" to result.cleanBull.isClean,
            "IS_CLEAN_BEAR" to result.cleanBear.isClean,
            "IS_A_PLUS_LONG" to result.isAPlusLong,
            "IS_A_PLUS_SHORT" to result.isAPlusShort,
            "IS_NEAR_EARLY_BULL" to result.isNearEarlyBull,
            "IS_CHOPPY" to result.isChoppy,
            "IS_DEAD_MARKET" to result.valtState.isDeadMarket,
            "LONG_TRAP" to (WarningFlag.LONG_TRAP in result.warningFlags),
            "SHORT_TRAP" to (result.card7.activeRegime == "SHORT TRAP" || result.card8.consensusState == "SHORT TRAP"),
            "LEVERAGED_STANDOFF" to result.card8.isLeveragedStandoff,
            "IS_LEVERAGED_STANDOFF" to result.card8.isLeveragedStandoff,
            "SQUEEZE_RISK" to squeezeRisk,
            "HAS_SQUEEZE_RISK" to squeezeRisk
        )

        val refOpen = lastClosed?.openTimeMs ?: activeKline?.openTimeMs ?: 0L
        val refClose = lastClosed?.closeTimeMs ?: activeKline?.closeTimeMs ?: 0L
        val lag = if (refClose > 0L) TelemetrySnapshot.computeCaptureLagMs(input.nowMs, refClose) else 0L
        val availability = when {
            nums.isEmpty() -> TelemetryAvailability.NO_DATA
            missing.isNotEmpty() || lastClosed == null -> TelemetryAvailability.PARTIAL
            else -> TelemetryAvailability.AVAILABLE
        }

        return TelemetrySnapshot(
            observationId = "local-${result.symbol}-${result.timeframe}-${refClose.takeIf { it > 0L } ?: input.nowMs}",
            symbol = result.symbol,
            timeframe = result.timeframe,
            barOpenTimeMs = refOpen,
            barCloseTimeMs = refClose,
            capturedAtMs = input.nowMs,
            captureLagMs = lag,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = availability,
            schemaVersion = LOCAL_SCHEMA_VERSION,
            methodologyTag = if (input.moveMode == ValtMoveMode.FULL_CANDLE) {
                METHODOLOGY_TAG_FULL_CANDLE
            } else {
                METHODOLOGY_TAG_BODY_ONLY
            },
            sourceEntry = "core.engine",
            numericValues = nums,
            enumValues = enums,
            booleanValues = bools,
            missingFields = missing
        )
    }

    /** Convenience adapter converting chart `OhlcvCandle`s to `EngineKline`s without fabricating taker volume. */
    fun toEngineKlines(candles: List<OhlcvCandle>): Pair<List<EngineKline>, Boolean> {
        val hasTaker = candles.any { it.takerBuyBaseVolume != null && it.takerBuyBaseVolume.isFinite() }
        val klines = candles.map { c ->
            EngineKline(
                openTimeMs = c.openTimeMs,
                closeTimeMs = c.closeTimeMs,
                open = c.open,
                high = c.high,
                low = c.low,
                close = c.close,
                volume = c.volume,
                takerBuyBaseVolume = c.takerBuyBaseVolume?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            )
        }
        return klines to hasTaker
    }

    fun toEngineOiPoints(samples: List<OiSample>): List<EngineOiPoint> =
        samples.map { s ->
            EngineOiPoint(
                timestampMs = s.timestampMs,
                oiContracts = s.openInterestContracts,
                oiNotionalUsd = s.openInterestValueUsd
            )
        }
}

data class CaptureResolution(
    val provenance: ObservationProvenance,
    val matchedSnapshot: TelemetrySnapshot?
)

/**
 * Strict timestamp-matching contract for Chart **Capture Now**.
 * Never substitutes a live `DMIATRL2_LOCAL_ENGINE` snapshot for an older historical candle
 * and never clamps timeframe (`"1m"` != `"5m"`).
 */
object LocalCaptureMatcher {
    const val TIMESTAMP_TOLERANCE_MS = 1_000L

    private val MATCHABLE_PROVENANCES = setOf(
        ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
        ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED,
        ObservationProvenance.SCANNER_IMPORTED_ARCHIVE
    )

    fun matchesChartCandle(
        snapshot: TelemetrySnapshot,
        targetSymbol: String,
        targetTimeframe: String,
        candleOpenTimeMs: Long,
        candleCloseTimeMs: Long,
        isCandleClosed: Boolean
    ): Boolean {
        if (snapshot.provenance !in MATCHABLE_PROVENANCES) return false
        if (!snapshot.symbol.equals(targetSymbol.trim(), ignoreCase = true)) return false
        if (!snapshot.timeframe.equals(targetTimeframe.trim(), ignoreCase = true)) return false
        return if (isCandleClosed) {
            snapshot.barOpenTimeMs > 0L &&
                snapshot.barCloseTimeMs > 0L &&
                kotlin.math.abs(snapshot.barOpenTimeMs - candleOpenTimeMs) <= TIMESTAMP_TOLERANCE_MS &&
                kotlin.math.abs(snapshot.barCloseTimeMs - candleCloseTimeMs) <= TIMESTAMP_TOLERANCE_MS
        } else {
            // For forming candle, match only when the snapshot's open/active window matches the selected bar
            snapshot.barOpenTimeMs > 0L &&
                kotlin.math.abs(snapshot.barOpenTimeMs - candleOpenTimeMs) <= TIMESTAMP_TOLERANCE_MS
        }
    }

    fun resolveCapture(
        candidates: List<TelemetrySnapshot>,
        targetSymbol: String,
        targetTimeframe: String,
        candleOpenTimeMs: Long,
        candleCloseTimeMs: Long,
        isCandleClosed: Boolean
    ): CaptureResolution {
        val matched = candidates.firstOrNull { snap ->
            matchesChartCandle(snap, targetSymbol, targetTimeframe, candleOpenTimeMs, candleCloseTimeMs, isCandleClosed)
        }
        return if (matched != null) {
            CaptureResolution(matched.provenance, matched)
        } else {
            CaptureResolution(ObservationProvenance.DMIATRL2_CHART_ONLY, null)
        }
    }
}

