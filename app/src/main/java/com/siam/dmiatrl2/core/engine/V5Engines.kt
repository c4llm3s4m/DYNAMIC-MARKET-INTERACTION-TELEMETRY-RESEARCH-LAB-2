package com.siam.dmiatrl2.core.engine

import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure-Kotlin V5 engine pipeline ported **verbatim** from PerpRadarScanner (read-only oracle).
 * Preserves exact case-sensitive enum strings and known Scanner quirks for 1-to-1 parity checks:
 * - Quirk 1: `FlowConsensusEngine` checks `oiRegime == "SHORT COVERING"` / `"LONG LIQUIDATIONS"`
 *   alongside `OiFlowRegimeEngine`'s emitted `"SHORT EXIT"` / `"LONG EXIT"`. Preserved verbatim.
 * - Quirk 2: `FlowConsensusEngine.intentState` compares `rawStructuralScore` / `rawTacticalScore`
 *   (pre-decay) for `PROFIT TAKING` / `SHORT COVERING`, while `campaignStage` uses post-decay scores.
 * - Quirk 3: `ValtEngine` clamps `volScaleFactor` flat to `[0.0, 1.0]` (`isDeadMarket = volScaleFactor < 1.0`).
 * - Runtime default parity: `ValtEngine` defaults to [ValtMoveMode.FULL_CANDLE] to match Scanner `/snapshot`.
 */

object SmpeEngine {
    fun evaluate(input: LocalEvaluationInput, buffer: EngineSessionBuffer): Card3SmpeState {
        val topPosList = input.topTraderPosition
        val topPos = topPosList.lastOrNull() ?: return Card3SmpeState()
        val oiHist = input.openInterestHist
        val latestOI = oiHist.lastOrNull()
        val currentPrice = input.livePrice.takeIf { it > 0.0 } ?: input.klines.lastOrNull()?.close ?: 0.0
        val longAccountPct = topPos.effectiveLong
        val shortAccountPct = topPos.effectiveShort
        val totalNotionalOI = if ((latestOI?.oiNotionalUsd ?: 0.0) > 0.0) latestOI!!.oiNotionalUsd else (latestOI?.oiContracts ?: 0.0) * currentPrice
        val longCapital = totalNotionalOI * longAccountPct
        val shortCapital = totalNotionalOI * shortAccountPct
        val capitalRatio = if (shortCapital > 0.0) longCapital / shortCapital else 0.0
        val netInventory = longCapital - shortCapital

        if (buffer.getSmartMoneySnapshots().isEmpty() && topPosList.isNotEmpty()) {
            for (tp in topPosList.sortedBy { it.timestampMs }) {
                val nearestOi = oiHist.minByOrNull { abs(it.timestampMs - tp.timestampMs) }
                val snapNotional = if ((nearestOi?.oiNotionalUsd ?: 0.0) > 0.0) nearestOi!!.oiNotionalUsd else (nearestOi?.oiContracts ?: 0.0) * currentPrice
                buffer.appendSmartMoneySnapshot(SmartMoneySnapshot(tp.timestampMs, tp.effectiveLong, tp.effectiveShort, currentPrice, snapNotional))
            }
        }

        val snapshots = buffer.getSmartMoneySnapshots()
        val baseline = snapshots.lastOrNull { it.longPositionPct != longAccountPct || it.shortPositionPct != shortAccountPct }
            ?: snapshots.firstOrNull()
            ?: SmartMoneySnapshot(input.nowMs, longAccountPct, shortAccountPct, currentPrice, totalNotionalOI)

        val baseLongCap = baseline.totalNotionalOI * baseline.longPositionPct
        val baseShortCap = baseline.totalNotionalOI * baseline.shortPositionPct
        val longCapDeltaPct = if (baseLongCap > 0.0) ((longCapital - baseLongCap) / baseLongCap) * 100.0 else 0.0
        val shortCapDeltaPct = if (baseShortCap > 0.0) ((shortCapital - baseShortCap) / baseShortCap) * 100.0 else 0.0
        val inventoryMomentum = longCapDeltaPct - shortCapDeltaPct
        val positioningSpread = (longAccountPct * 100.0) - (shortAccountPct * 100.0)
        val smpePriceDeltaPct = if (baseline.price > 0.0) ((currentPrice - baseline.price) / baseline.price) * 100.0 else 0.0

        val (domLabel, domColor) = when {
            capitalRatio < 0.70 -> "BEAR DOMINANCE" to 0xFFEF4444
            capitalRatio <= 1.30 -> "BALANCED" to 0xFF9CA3AF
            capitalRatio <= 3.00 -> "BULL DOMINANCE" to 0xFF10B981
            capitalRatio <= 5.00 -> "STRONG BULL DOMINANCE" to 0xFF00C853
            capitalRatio <= 10.00 -> "SPONSORED RALLY" to 0xFF22C55E
            else -> "EXTREME SPONSORSHIP" to 0xFF00E676
        }
        val (regLabel, regColor) = when {
            longCapDeltaPct >= 0.20 && shortCapDeltaPct <= -0.10 && smpePriceDeltaPct > 0.10 -> "SPONSORED_RALLY" to 0xFF10B981
            longCapDeltaPct >= 0.20 && smpePriceDeltaPct in -0.25..0.75 -> "ACCUMULATION" to 0xFF3B82F6
            longCapDeltaPct <= -0.60 && (shortCapDeltaPct >= 0.20 || smpePriceDeltaPct < -0.20) -> "ABANDONMENT" to 0xFFEF4444
            longCapDeltaPct <= -0.20 && smpePriceDeltaPct in -0.25..0.50 -> "DISTRIBUTION" to 0xFFF97316
            else -> "NEUTRAL" to 0xFF9CA3AF
        }

        buffer.appendSmartMoneySnapshot(SmartMoneySnapshot(input.nowMs, longAccountPct, shortAccountPct, currentPrice, totalNotionalOI))
        return Card3SmpeState(
            longAccountPct, shortAccountPct, totalNotionalOI, longCapital, shortCapital,
            capitalRatio, netInventory, longCapDeltaPct, shortCapDeltaPct,
            inventoryMomentum, positioningSpread, smpePriceDeltaPct, domLabel, domColor, regLabel, regColor
        )
    }
}

data class WyckoffThresholds(val absMax: Double, val vacMin: Double, val trigger: Double, val scaleFactor: Double)

object OrderFlowWyckoffEngine {
    private val bullRegimes = setOf("EXPANSIVE BUYING", "ASK ABSORPTION", "SHORT TRAP", "THIN-ASK DRIFT")
    private val bearRegimes = setOf("EXPANSIVE SELLING", "BID ABSORPTION", "LONG TRAP", "THIN-BID DROP")

    fun getThresholds(timeframe: String): WyckoffThresholds = when (timeframe.trim().lowercase(Locale.US)) {
        "1m" -> WyckoffThresholds(0.03, 0.20, 15.0, 1.0)
        "5m" -> WyckoffThresholds(0.07, 0.45, 14.0, 2.2)
        "15m" -> WyckoffThresholds(0.12, 0.75, 12.0, 3.8)
        "30m" -> WyckoffThresholds(0.17, 1.05, 11.0, 5.4)
        "1h" -> WyckoffThresholds(0.22, 1.50, 10.0, 7.5)
        "4h" -> WyckoffThresholds(0.45, 3.00, 8.5, 15.0)
        "1d" -> WyckoffThresholds(1.10, 7.00, 7.0, 36.0)
        else -> WyckoffThresholds(0.07, 0.45, 14.0, 2.2)
    }

    fun classifyRegime(deltaPct: Double, priceDeltaPct: Double, t: WyckoffThresholds): Pair<String, Long> = when {
        deltaPct >= t.trigger && priceDeltaPct <= -t.absMax -> "LONG TRAP" to 0xFFFF5252
        deltaPct <= -t.trigger && priceDeltaPct >= t.absMax -> "SHORT TRAP" to 0xFF00C853
        deltaPct >= t.trigger && priceDeltaPct <= t.absMax -> "ASK ABSORPTION" to 0xFFFF9100
        deltaPct <= -t.trigger && priceDeltaPct >= -t.absMax -> "BID ABSORPTION" to 0xFF00E5FF
        deltaPct >= t.trigger && priceDeltaPct > t.absMax -> "EXPANSIVE BUYING" to 0xFF00C853
        deltaPct <= -t.trigger && priceDeltaPct < -t.absMax -> "EXPANSIVE SELLING" to 0xFFFF5252
        abs(deltaPct) < t.trigger && priceDeltaPct >= t.vacMin -> "THIN-ASK DRIFT" to 0xFF66BB6A
        abs(deltaPct) < t.trigger && priceDeltaPct <= -t.vacMin -> "THIN-BID DROP" to 0xFFEF5350
        else -> "BALANCED FLOW" to 0xFF9CA3AF
    }

    fun evaluate(input: LocalEvaluationInput, buffer: EngineSessionBuffer): Card7OrderFlowRegimeState {
        val klines = input.klines
        val activeCandle = klines.lastOrNull() ?: return Card7OrderFlowRegimeState()
        val tf = input.timeframe
        val t = getThresholds(tf)
        val closed = if (klines.size > 1) klines.dropLast(1) else emptyList()
        buffer.seedVolumeHistoryIfNeeded(closed)
        val avgClosedVol = buffer.getVolumeHistory().takeIf { it.isNotEmpty() }?.average() ?: max(activeCandle.volume, 1.0)
        val lastProc = buffer.getLastProcessedTfCloseTime(tf)
        for (c in closed) {
            if (c.closeTimeMs > lastProc) {
                val cBuy = c.takerBuyBaseVolume
                val cSell = c.takerSellBaseVolume
                val cDeltaPct = TelemetryDerivedMetrics.boundedNetDeltaPct(cBuy, cSell)
                val cPriceDeltaPct = if (c.open > 0.0) ((c.close - c.open) / c.open) * 100.0 else 0.0
                val cFlowEff = (abs(cPriceDeltaPct) / t.scaleFactor) / max(abs(cDeltaPct), 1.0)
                val cSign = if (cBuy - cSell >= 0.0) 1.0 else -1.0
                val cDirEff = (cPriceDeltaPct * cSign) / (t.scaleFactor * max(abs(cDeltaPct), 1.0))
                val cEffRatio = if (avgClosedVol > 0.0) (cBuy + cSell) / avgClosedVol else 1.0
                val (cRegime, _) = classifyRegime(cDeltaPct, cPriceDeltaPct, t)
                buffer.appendTfWindowSnapshot(tf, OrderFlowSnapshot(c.closeTimeMs, cDeltaPct, cPriceDeltaPct, cRegime, cEffRatio, cFlowEff, cDirEff), cDirEff)
            }
        }

        val buyVol = activeCandle.takerBuyBaseVolume
        val sellVol = activeCandle.takerSellBaseVolume
        val lastPrice = if (input.livePrice > 0.0) input.livePrice else activeCandle.close
        val totalVol = buyVol + sellVol
        val netDelta = buyVol - sellVol
        val deltaPct = TelemetryDerivedMetrics.boundedNetDeltaPct(buyVol, sellVol)
        val buyShare = TelemetryDerivedMetrics.buySharePct(deltaPct)
        val sellShare = TelemetryDerivedMetrics.sellSharePct(deltaPct)
        val priceDeltaPct = if (activeCandle.open > 0.0) ((lastPrice - activeCandle.open) / activeCandle.open) * 100.0 else 0.0

        val volHist = buffer.getVolumeHistory()
        val avg20Vol = if (volHist.isNotEmpty()) volHist.average() else max(totalVol, 1.0)
        val effortRatio = if (avg20Vol > 0.0) totalVol / avg20Vol else 1.0
        val flowEff = (abs(priceDeltaPct) / t.scaleFactor) / max(abs(deltaPct), 1.0)
        val deltaSign = if (netDelta >= 0.0) 1.0 else -1.0
        val dirEff = (priceDeltaPct * deltaSign) / (t.scaleFactor * max(abs(deltaPct), 1.0))
        val (activeRegime, activeColor) = classifyRegime(deltaPct, priceDeltaPct, t)

        val flowEffLabel = when {
            flowEff < 0.02 -> "ABSORPTION"
            flowEff <= 0.06 -> "NORMAL_AUCTION"
            flowEff <= 0.12 -> "INITIATIVE_MOVE"
            else -> "LIQUIDITY_VACUUM"
        }
        val effortVsResult = when {
            effortRatio >= 1.3 && flowEffLabel in listOf("INITIATIVE_MOVE", "LIQUIDITY_VACUUM") -> "HIGH EFFORT / EXPANSIVE RESULT (Ratio: ${"%.2f".format(Locale.US, effortRatio)}x)"
            effortRatio >= 1.3 && flowEffLabel == "ABSORPTION" -> "HIGH EFFORT / ABSORPTION RESULT"
            else -> "NORMAL EFFORT / AUCTION"
        }

        val tfBuf = buffer.getTfWindowSnapshots(tf)
        val dirHist = buffer.getDirEffHistory(tf)
        val effSlope = if (dirHist.size >= 4) dirHist.last() - dirHist[dirHist.size - 4] else 0.0
        val volSlope = if (volHist.size >= 4) (volHist.last() - volHist[volHist.size - 4]) / max(volHist.average(), 1.0) else 0.0
        val persistenceCount = tfBuf.takeLast(6).count { it.regimeStr == activeRegime }.coerceAtLeast(1)
        val momentumLabel = when {
            persistenceCount >= 6 && effSlope < -0.005 -> "EXHAUSTING ⚠"
            effSlope > 0.005 || (effSlope >= -0.005 && volSlope > 0.10) -> "STRENGTHENING ↑"
            effSlope < -0.005 && volSlope <= 0.0 -> "WEAKENING ↓"
            else -> "STABLE →"
        }
        val dirEffBias = when {
            dirEff > 0.0 && netDelta >= 0.0 -> "BULLISH ALIGNED"
            dirEff > 0.0 && netDelta < 0.0 -> "BEARISH ALIGNED"
            dirEff < 0.0 -> "DIVERGENT / ABSORBED"
            else -> "NEUTRAL"
        }
        val isBull = activeRegime in bullRegimes
        val isBear = activeRegime in bearRegimes
        var trailing = 0
        if (isBull || isBear) {
            for (s in tfBuf.asReversed()) {
                if (if (isBull) s.regimeStr in bullRegimes else s.regimeStr in bearRegimes) trailing++ else break
            }
        }
        val ageBars = trailing.coerceAtLeast(1)
        val persistenceLabel = if (ageBars >= 4) "ESTABLISHED (${ageBars}w)" else "INITIAL (${ageBars}w)"

        var rawW = 0.0; var absW = 0.0; var neut = 0
        for (s in tfBuf.takeLast(20)) {
            val w = when (s.regimeStr) { "EXPANSIVE BUYING" -> 3.0; "THIN-ASK DRIFT" -> 1.0; "THIN-BID DROP" -> -1.0; "EXPANSIVE SELLING" -> -3.0; else -> 0.0 }
            if (w == 0.0) neut++ else { rawW += w; absW += abs(w) }
        }
        val convictionBullPct = (((rawW / (absW + 0.5 * neut).coerceAtLeast(1.0)) + 1.0) / 2.0 * 100.0).roundToInt().coerceIn(0, 100)

        return Card7OrderFlowRegimeState(
            activeRegime, activeColor, netDelta, deltaPct, buyShare, sellShare, priceDeltaPct,
            effortVsResult, momentumLabel, dirEffBias, persistenceLabel, convictionBullPct,
            WyckoffDebugState(buyVol, sellVol, totalVol, avg20Vol, effortRatio, flowEff, flowEffLabel, dirEff, effSlope, volSlope, persistenceCount, ageBars)
        )
    }
}

object OiFlowRegimeEngine {
    fun seedAndAppendLiveSnapshot(input: LocalEvaluationInput, buffer: EngineSessionBuffer) {
        val oiHist = input.openInterestHist
        val klines = input.klines
        if (!buffer.hasValidOpenInterestSnapshots() && oiHist.isNotEmpty() && klines.isNotEmpty()) {
            var runningCvd = 0.0
            for (oi in oiHist.sortedBy { it.timestampMs }) {
                val matchK = klines.minByOrNull { abs(it.closeTimeMs - oi.timestampMs) } ?: continue
                runningCvd += matchK.volumeDelta
                buffer.appendFlowSnapshot(FlowSnapshot(oi.timestampMs, matchK.close, oi.oiContracts, runningCvd))
            }
            buffer.setCvdBaseline(runningCvd)
        }
        val liveOi = input.liveOpenInterest
        if (liveOi != null && liveOi > 0.0 && input.livePrice > 0.0) {
            val delta = klines.lastOrNull()?.volumeDelta ?: 0.0
            buffer.appendFlowSnapshot(FlowSnapshot(input.nowMs, input.livePrice, liveOi, buffer.computeNextLiveCvd(delta)))
        }
    }

    fun evaluate(input: LocalEvaluationInput, buffer: EngineSessionBuffer, smpe: Card3SmpeState, of: Card7OrderFlowRegimeState): Card6OiFlowRegimeState {
        if (!buffer.hasValidOpenInterestSnapshots() && input.openInterestHist.isNotEmpty() && input.klines.isNotEmpty()) {
            seedAndAppendLiveSnapshot(input, buffer)
        }
        val valid = buffer.getSnapshots().filter { it.openInterest > 0.0 && it.price > 0.0 }
        if (valid.isEmpty()) return Card6OiFlowRegimeState()

        val windowMs = timeframeDurationMs(input.timeframe)
        val cur = valid.last()
        val anchor = valid.findLast { it.timestampMs <= input.nowMs - windowMs } ?: valid.first()
        val anchorAgeMs = input.nowMs - anchor.timestampMs
        val priceDelta = cur.price - anchor.price
        val priceDeltaPct = if (anchor.price > 0.0) (priceDelta / anchor.price) * 100.0 else 0.0
        val oiDelta = cur.openInterest - anchor.openInterest
        val oiDeltaPct = if (anchor.openInterest > 0.0) (oiDelta / anchor.openInterest) * 100.0 else 0.0
        val cvdDelta = cur.cumulativeVolumeDelta - anchor.cumulativeVolumeDelta
        val passesFilter = anchorAgeMs >= (windowMs / 2) && anchorAgeMs <= (windowMs * 2.5).toLong() && abs(priceDeltaPct) >= 0.15 && abs(oiDeltaPct) >= 0.25

        val (activeRegime, activeColor) = when {
            !passesFilter -> "NEUTRAL" to 0xFF9CA3AF
            oiDelta > 0.0 && priceDelta > 0.0 -> "NEW LONGS" to 0xFF10B981
            oiDelta > 0.0 && priceDelta < 0.0 -> "NEW SHORTS" to 0xFFEF4444
            oiDelta < 0.0 && priceDelta > 0.0 -> "SHORT EXIT" to 0xFF38BDF8
            oiDelta < 0.0 && priceDelta < 0.0 -> "LONG EXIT" to 0xFFF59E0B
            else -> "NEUTRAL" to 0xFF9CA3AF
        }
        val strengthLevel = when { !passesFilter -> "LOW"; abs(oiDeltaPct) >= 1.0 -> "HIGH"; else -> "MEDIUM" }
        val cvdConfirm = when {
            (activeRegime == "NEW LONGS" && cvdDelta > 0.0) || (activeRegime == "NEW SHORTS" && cvdDelta < 0.0) -> "CVD CONFIRMED"
            (activeRegime == "NEW LONGS" && cvdDelta < 0.0) || (activeRegime == "NEW SHORTS" && cvdDelta > 0.0) -> "DIVERGENCE"
            else -> "NEUTRAL"
        }

        val oiHist = input.openInterestHist
        val anchor20 = if (oiHist.size >= 20) oiHist[oiHist.size - 20] else oiHist.firstOrNull()
        val latestOi = oiHist.lastOrNull()
        val oiDelta20Pct = if (anchor20 != null && latestOi != null && anchor20.oiContracts > 0.0) ((latestOi.oiContracts - anchor20.oiContracts) / anchor20.oiContracts) * 100.0 else 0.0
        val klines = input.klines
        val a20K = if (klines.size >= 20) klines[klines.size - 20] else klines.firstOrNull()
        val lastK = klines.lastOrNull()
        val priceDelta20Pct = if (a20K != null && lastK != null && a20K.open > 0.0) ((lastK.close - a20K.open) / a20K.open) * 100.0 else 0.0

        val (oiRegime20, oi20Color) = when {
            priceDelta20Pct > 0.0 && oiDelta20Pct < -0.25 -> "SHORT COVERING RALLY" to 0xFFEAB308
            priceDelta20Pct > 0.0 && oiDelta20Pct > 0.25 -> "NEW LONG EXPANSION" to 0xFF10B981
            priceDelta20Pct < 0.0 && oiDelta20Pct > 0.25 -> "NEW SHORT EXPANSION" to 0xFFEF4444
            priceDelta20Pct < 0.0 && oiDelta20Pct < -0.25 -> "LONG LIQUIDATION CASCADE" to 0xFFF97316
            else -> "BALANCED OI TRAJECTORY" to 0xFF9CA3AF
        }

        val vals50 = oiHist.takeLast(50).map { it.oiContracts }
        val min50 = vals50.minOrNull() ?: 0.0; val max50 = vals50.maxOrNull() ?: 0.0
        val oiPct50 = if (max50 > min50) (((cur.openInterest - min50) / (max50 - min50)) * 100.0).coerceIn(0.0, 100.0) else 50.0
        val prem = input.premiumIndex
        val fundingRatePct = (prem?.lastFundingRate ?: 0.0) * 100.0
        val absF = abs(fundingRatePct)
        val fPts = when { absF >= 0.20 -> 45; absF >= 0.10 -> 35; absF >= 0.03 -> 25; absF > 0.01 -> 12; else -> 0 }
        val oiPts = when { oiPct50 >= 90.0 -> 35; oiPct50 >= 75.0 -> 25; oiPct50 >= 50.0 -> 15; else -> 5 }
        val mark = prem?.markPrice ?: 0.0; val idxP = prem?.indexPrice ?: 0.0
        val basisPct = if (idxP > 0.0) ((mark - idxP) / idxP) * 100.0 else 0.0
        val absB = abs(basisPct)
        val bPts = when { absB >= 0.30 -> 20; absB >= 0.15 -> 12; absB >= 0.05 -> 6; else -> 0 }
        val levScore = (fPts + oiPts + bPts).coerceIn(0, 100)
        val levEnv = when { levScore < 20 -> "LOW"; levScore < 40 -> "NORMAL"; levScore < 60 -> "ELEVATED"; levScore < 80 -> "CROWDED"; else -> "MANIA" }

        val exitClass = if (activeRegime == "LONG EXIT" || activeRegime == "SHORT EXIT") {
            val tfMult = maxOf(OrderFlowWyckoffEngine.getThresholds(input.timeframe).scaleFactor / 2.2, 0.75)
            val absP = abs(priceDeltaPct) / tfMult; val absO = abs(oiDeltaPct) / tfMult
            val lVol = lastK?.volume ?: 0.0
            val avg20 = of.debugState.avg20Vol.takeIf { it > 0.0 } ?: max(lVol, 1.0)
            val effR = if (avg20 > 0.0) lVol / avg20 else 1.0
            val dPct = if (lastK != null && lastK.volume > 0.0) (lastK.volumeDelta / lastK.volume) * 100.0 else 0.0
            val pSev = when { absP >= 4.5 -> 25; absP >= 2.0 -> 18; absP >= 0.8 -> 10; else -> 3 }
            val oSev = when { absO >= 5.0 -> 25; absO >= 2.5 -> 18; absO >= 1.2 -> 10; else -> 4 }
            val eSev = when { effR >= 3.0 -> 25; effR >= 1.8 -> 18; effR >= 1.3 -> 10; else -> 0 }
            val dSev = if (activeRegime == "LONG EXIT") { when { dPct <= -14.0 -> 15; abs(dPct) >= 7.0 -> 8; else -> 0 } } else { when { dPct >= 14.0 -> 15; abs(dPct) >= 7.0 -> 8; else -> 0 } }
            val lBon = when (levEnv) { "MANIA" -> 15; "CROWDED" -> 10; "ELEVATED" -> 5; else -> 0 }
            val sMit = if (activeRegime == "LONG EXIT") smpe.longCapitalDeltaPct.let { when { it > 0.05 -> -10; it >= -0.05 -> -5; it <= -0.25 -> 10; else -> 0 } }
            else smpe.shortCapitalDeltaPct.let { when { it > 0.05 -> -10; it >= -0.05 -> -5; it <= -0.25 -> 10; else -> 0 } }
            val vScore = (pSev + oSev + eSev + dSev + lBon + sMit).coerceIn(0, 100)
            val cls = when {
                absP >= 4.5 && absO >= 5.0 && effR >= 3.0 && levEnv in listOf("CROWDED", "MANIA") && vScore >= 80 -> "CAPITULATION"
                vScore >= 55 && effR >= 1.5 -> if (activeRegime == "LONG EXIT") "LIQUIDATION CASCADE" else "SHORT SQUEEZE"
                vScore >= 30 -> "DELEVERAGING"
                else -> "PROFIT TAKING"
            }
            val conf = when (cls) {
                "CAPITULATION" -> (80 + ((vScore - 80) * 0.8)).toInt().coerceIn(80, 98)
                "LIQUIDATION CASCADE", "SHORT SQUEEZE" -> (62 + ((vScore - 55) * 0.75)).toInt().coerceIn(60, 95)
                "DELEVERAGING" -> (86 - (abs(vScore - 42) * 1.8)).toInt().coerceIn(55, 90)
                else -> (92 - (vScore * 1.1)).toInt().coerceIn(58, 95)
            }
            ExitClassificationState(true, cls, conf, vScore, pSev, oSev, eSev, dSev, lBon, sMit)
        } else ExitClassificationState(false)

        return Card6OiFlowRegimeState(
            activeRegime, activeColor, strengthLevel, priceDelta, priceDeltaPct, oiDelta, oiDeltaPct,
            cvdDelta, cvdConfirm, passesFilter, anchorAgeMs, oiDelta20Pct, priceDelta20Pct,
            oiRegime20, oi20Color, oiPct50, fundingRatePct, basisPct, levScore, levEnv, exitClass
        )
    }
}

data class ValtTimeframeSpec(val minTargetVolPct: Double, val highIntensityPct: Double)

object ValtEngine {
    const val VALT_PERIOD = 20
    const val MIN_TARGET_VOL_PCT = 0.25
    const val MAX_TARGET_VOL_PCT = 100.0

    fun defaultSpecForTimeframe(timeframe: String): ValtTimeframeSpec = when (timeframe.trim().lowercase(Locale.US)) {
        "1m" -> ValtTimeframeSpec(1.0, 1.5)
        "5m" -> ValtTimeframeSpec(1.5, 4.0)
        "15m" -> ValtTimeframeSpec(4.0, 7.5)
        "30m" -> ValtTimeframeSpec(6.0, 10.5)
        "1h" -> ValtTimeframeSpec(8.5, 14.0)
        "4h" -> ValtTimeframeSpec(15.0, 25.0)
        "1d" -> ValtTimeframeSpec(30.0, 50.0)
        else -> ValtTimeframeSpec(1.5, 4.0)
    }

    fun rawMovePct(c: EngineKline, mode: ValtMoveMode = ValtMoveMode.FULL_CANDLE): Double {
        if (c.close <= 0.0) return 0.0
        return when (mode) {
            ValtMoveMode.BODY_ONLY -> (abs(c.close - c.open) / c.close) * 100.0
            ValtMoveMode.FULL_CANDLE -> ((c.high - c.low) / c.close) * 100.0
        }.coerceAtLeast(0.0)
    }

    fun evaluateKlines(
        klines: List<EngineKline>,
        timeframe: String = "5m",
        targetVolPct: Double = defaultSpecForTimeframe(timeframe).minTargetVolPct,
        moveMode: ValtMoveMode = ValtMoveMode.FULL_CANDLE
    ): ValtVolatilityState {
        val spec = defaultSpecForTimeframe(timeframe)
        val safeTarget = targetVolPct.coerceIn(MIN_TARGET_VOL_PCT, MAX_TARGET_VOL_PCT)
        if (klines.isEmpty()) {
            return ValtVolatilityState(moveMode, VALT_PERIOD, safeTarget, spec.highIntensityPct, 0.0, 0.0, 0.0, 0.0, true, false)
        }
        val closedK = if (klines.size < VALT_PERIOD) klines else klines.dropLast(1)
        val window = closedK.takeLast(VALT_PERIOD)
        val yardstick = if (window.isEmpty()) 0.0 else window.map { rawMovePct(it, moveMode) }.average()
        val scale = (yardstick / safeTarget).coerceIn(0.0, 1.0)
        val latestMove = rawMovePct(klines.last(), moveMode)
        val ratio = if (yardstick > 0.0) latestMove / yardstick else 0.0
        return ValtVolatilityState(moveMode, VALT_PERIOD, safeTarget, spec.highIntensityPct, yardstick, scale, latestMove, ratio, scale < 1.0, yardstick >= spec.highIntensityPct)
    }
}

object FlowConsensusEngine {
    private val bearCounter = setOf("EXPANSIVE SELLING", "BID ABSORPTION", "LONG TRAP", "THIN-BID DROP")
    private val bullCounter = setOf("EXPANSIVE BUYING", "ASK ABSORPTION", "SHORT TRAP", "THIN-ASK DRIFT")

    fun evaluate(input: LocalEvaluationInput, buffer: EngineSessionBuffer, smpe: Card3SmpeState, oi: Card6OiFlowRegimeState, of: Card7OrderFlowRegimeState): Card8FlowConsensusState {
        val flowBuying = of.deltaPct >= 3.0
        val flowSelling = of.deltaPct <= -3.0
        val invInc = smpe.longCapitalDeltaPct >= 0.15
        val invDec = smpe.longCapitalDeltaPct <= -0.15
        val isStandoff = smpe.longCapitalDeltaPct >= 0.50 && smpe.shortCapitalDeltaPct >= 0.50

        val (invFlowLbl, invFlowBias) = when {
            flowSelling && invInc -> "PROFIT TAKING INSIDE BULLISH CAMPAIGN" to "BULLISH"
            flowBuying && invDec -> "BUYING INTO DISTRIBUTION" to "BEARISH"
            flowBuying && invInc -> "CONFIRMED EXPANSION" to "STRONG BULLISH"
            flowSelling && invDec -> "CONFIRMED DISTRIBUTION" to "STRONG BEARISH"
            else -> "ALIGNED / BALANCED" to "NEUTRAL"
        }
        val smpeRegPts = when (smpe.regimeLabel) { "SPONSORED_RALLY" -> 25; "ACCUMULATION" -> 20; "DISTRIBUTION" -> -20; "ABANDONMENT" -> -25; else -> 0 }
        val smpeDomPts = when { smpe.capitalRatio > 5.0 -> 25; smpe.capitalRatio >= 3.0 -> 20; smpe.capitalRatio >= 1.5 -> 15; smpe.capitalRatio >= 1.0 -> 5; else -> -15 }
        val cvdPts = input.klines.takeLast(50).let { list ->
            val f = list.firstOrNull()?.volumeDelta ?: 0.0; val l = list.lastOrNull()?.volumeDelta ?: 0.0
            when { l > f -> 15; l < f -> -15; else -> 0 }
        }
        val whaleRatio = input.topTraderPosition.lastOrNull()?.ratioDouble ?: 1.0
        val whalePts = when { whaleRatio > 1.50 -> 15; whaleRatio >= 1.10 -> 10; whaleRatio >= 0.90 -> 0; else -> -15 }
        val rawStruct = 50 + smpeRegPts + smpeDomPts + cvdPts + whalePts

        val flowRegPts = when (of.activeRegime) { "EXPANSIVE BUYING" -> 25; "THIN-ASK DRIFT" -> 10; "THIN-BID DROP" -> -10; "EXPANSIVE SELLING" -> -25; else -> 0 }
        val isNetBuy = of.netDelta >= 0.0
        val fe = of.debugState.flowEfficiency
        val fePts = when { fe > 0.25 -> if (isNetBuy) 20 else -20; fe >= 0.12 -> if (isNetBuy) 10 else -10; fe >= 0.04 -> 0; else -> if (isNetBuy) -10 else 10 }
        val deBiasPts = when (of.directionalEfficiencyBias) { "BULLISH ALIGNED" -> 20; "BEARISH ALIGNED" -> -20; "DIVERGENT / ABSORBED" -> if (isNetBuy) -10 else 10; else -> 0 }
        val persPts = if (of.persistenceLabel.contains("ESTABLISHED")) (if (isNetBuy) 15 else -15) else 0
        val momPts = when {
            of.momentumLabel.contains("STRENGTHENING") -> if (isNetBuy) 10 else -10
            of.momentumLabel.contains("WEAKENING") || of.momentumLabel.contains("EXHAUSTING") -> if (isNetBuy) -10 else 10
            else -> 0
        }
        val rawFlow = (50 + flowRegPts + fePts + deBiasPts + persPts + momPts).coerceIn(0, 100)
        val flowLbl = when { rawFlow >= 65 -> "CONFIRMED BUYING"; rawFlow >= 55 -> "MILD BUYING"; rawFlow >= 45 -> "NEUTRAL FLOW"; rawFlow >= 36 -> "MILD SELLING"; else -> "CONFIRMED SELLING" }
        val flowDevPts = (((rawFlow - 50) / 50.0) * 30.0).roundToInt()
        val oiRegPts = when (oi.activeRegime) {
            "NEW LONGS" -> 15; "SHORT COVERING" -> 5; "LONG LIQUIDATIONS" -> -15; "NEW SHORTS" -> -15
            else -> when (oi.oiRegime20) { "NEW LONG EXPANSION" -> 15; "SHORT COVERING RALLY" -> 5; "LONG LIQUIDATION CASCADE" -> -15; "NEW SHORT EXPANSION" -> -15; else -> 0 }
        }
        val rawTact = (50 + flowDevPts + oiRegPts + momPts).coerceIn(0, 100)

        val closed5m = buffer.getTfWindowSnapshots("5m").ifEmpty { buffer.getTfWindowSnapshots(input.timeframe) }
        var counterBars = 0
        if (rawStruct > 55) for (s in closed5m.asReversed()) { if (s.regimeStr in bearCounter || s.deltaPct <= -3.0) counterBars++ else break }
        else if (rawStruct < 45) for (s in closed5m.asReversed()) { if (s.regimeStr in bullCounter || s.deltaPct >= 3.0) counterBars++ else break }
        val decayPts = (counterBars * 3).coerceAtMost(20)
        val struct = when {
            rawStruct > 55 && rawTact < 45 -> (rawStruct - decayPts).coerceIn(0, 100)
            rawStruct < 45 && rawTact > 55 -> (rawStruct + decayPts).coerceIn(0, 100)
            else -> rawStruct.coerceIn(0, 100)
        }

        val capSpread = smpe.longCapitalDeltaPct - smpe.shortCapitalDeltaPct
        val capDeltaPts = when { capSpread >= 0.15 -> 20; capSpread <= -0.15 -> -20; else -> ((capSpread / 0.15) * 20.0).roundToInt() }
        val oi20Pts = when (oi.oiRegime20) { "NEW LONG EXPANSION" -> 15; "SHORT COVERING RALLY" -> 5; "LONG LIQUIDATION CASCADE" -> -15; "NEW SHORT EXPANSION" -> -15; else -> 0 }
        val wAlignPts = when { whaleRatio > 1.50 -> 20; whaleRatio >= 1.15 -> 10; whaleRatio >= 0.85 -> 0; else -> -20 }
        val inv = (50 + capDeltaPts + oi20Pts + wAlignPts).coerceIn(0, 100)
        val invLbl = if (isStandoff) "LEVERAGED STANDOFF" else when { inv >= 65 -> "ACCUMULATION"; inv >= 55 -> "MILD ACCUMULATION"; inv >= 45 -> "BALANCED"; inv >= 36 -> "MILD DISTRIBUTION"; else -> "DISTRIBUTION" }

        val prem = input.premiumIndex
        val fundingRatePct = (prem?.lastFundingRate ?: 0.0) * 100.0
        val crowdSide = if (fundingRatePct >= 0.0) "LONG" else "SHORT"
        val absF = abs(fundingRatePct)
        val fMagPts = when { absF >= 0.20 -> 95; absF >= 0.10 -> 75; absF >= 0.05 -> 50; absF >= 0.03 -> 30; absF >= 0.01 -> 10; else -> 0 }
        val basisPct = if ((prem?.indexPrice ?: 0.0) > 0.0) ((prem!!.markPrice - prem.indexPrice) / prem.indexPrice) * 100.0 else 0.0
        val bAligned = (crowdSide == "LONG" && basisPct > 0.0) || (crowdSide == "SHORT" && basisPct < 0.0)
        val bPts = if (bAligned) abs(basisPct).let { when { it >= 0.80 -> 35; it >= 0.40 -> 20; it >= 0.20 -> 10; else -> 0 } } else 0
        val gLs = input.globalLongShort.lastOrNull()?.ratioDouble ?: 1.0
        val sPts = if ((crowdSide == "LONG" && gLs >= 1.5) || (crowdSide == "SHORT" && gLs <= 0.65)) 20 else 0
        val oiDivPts = if (oi.activeRegime in listOf("SHORT COVERING", "LONG LIQUIDATIONS", "SHORT EXIT", "LONG EXIT") || oi.leverageScore >= 60) 20 else 0
        val crowd = (fMagPts + bPts + sPts + oiDivPts).coerceIn(0, 100)
        val crowdLbl = when { crowd >= 75 -> "EXTREME"; crowd >= 60 -> "HIGH"; crowd >= 40 -> "ELEVATED"; else -> "LOW" }

        val dirEdge = ((abs(struct - 50) + abs(rawTact - 50) + abs(inv - 50)) / 3.0) * 2.0
        val alignedCrowd = (struct > 50 && crowdSide == "LONG") || (struct < 50 && crowdSide == "SHORT")
        val ded = if (alignedCrowd) 0.28 * crowd else 0.15 * crowd
        val floor = if (abs(struct - 50) >= 25) 6 else 0
        val trade = (dirEdge - ded + floor).roundToInt().coerceIn(0, 100)
        val tier = when (trade) { in 81..100 -> "PREMIUM"; in 61..80 -> "GOOD"; in 41..60 -> "CHOPPY"; in 21..40 -> "VERY POOR"; else -> "DO NOT TOUCH" }

        val stage = when {
            struct > 55 && rawTact >= 55 && crowd < 40 -> "EARLY BULL"
            struct > 65 && rawTact >= 50 && crowd in 40..60 -> "ESTABLISHED BULL"
            struct > 65 && rawTact >= 50 && crowd > 60 -> "LATE-STAGE BULL"
            struct > 65 && rawTact < 50 && crowd > 70 -> "BULL EXHAUSTION"
            struct in 45..65 && inv < 45 -> "DISTRIBUTION"
            struct < 45 && rawTact <= 45 && crowd < 60 -> "EARLY / ESTABLISHED BEAR"
            struct < 45 && crowd >= 60 -> "LATE-STAGE BEAR / SQUEEZE RISK"
            else -> "RANGEBOUND / ROTATION"
        }

        val ofR = of.activeRegime; val oiR = oi.activeRegime; val ec = oi.exitClassification
        val (initIntent, initColor) = when {
            (ofR in listOf("THIN-ASK DRIFT", "EXPANSIVE BUYING")) && (oiR == "SHORT COVERING" || (oiR == "SHORT EXIT" && ec.classification in listOf("SHORT SQUEEZE", "CAPITULATION") && ec.confidencePct >= 60)) -> "SHORT SQUEEZE" to 0xFF22C55E
            (ofR in listOf("THIN-BID DROP", "EXPANSIVE SELLING")) && (oiR == "LONG LIQUIDATIONS" || (oiR == "LONG EXIT" && ec.classification in listOf("LIQUIDATION CASCADE", "CAPITULATION") && ec.confidencePct >= 60)) -> "LONG LIQUIDATION" to 0xFFEF4444
            (ofR == "ASK ABSORPTION" && oiR == "NEW LONGS") || ofR == "LONG TRAP" -> "BULL TRAP FORMING" to 0xFFFF9100
            (ofR == "BID ABSORPTION" && oiR == "NEW SHORTS") || ofR == "SHORT TRAP" -> "BEAR TRAP FORMING" to 0xFF00E5FF
            ofR == "EXPANSIVE BUYING" && oiR == "NEW LONGS" -> "INITIATIVE BUYING" to 0xFF00C853
            ofR == "EXPANSIVE SELLING" && oiR == "NEW SHORTS" -> "INITIATIVE SHORTING" to 0xFFFF5252
            else -> "NEUTRAL AUCTION" to 0xFF9CA3AF
        }
        val (intent, intentColor) = when {
            isStandoff && of.debugState.effortRatio >= 1.10 -> "INVENTORY TRANSFER" to 0xFFEAB308
            rawStruct > 60 && rawTact < 45 && oi.oiDeltaPercent <= 0.10 -> "PROFIT TAKING" to 0xFF38BDF8
            rawStruct < 45 && rawTact > 55 && oi.oiDeltaPercent < -0.10 -> "SHORT COVERING" to 0xFF22C55E
            initIntent == "NEUTRAL AUCTION" || oiR == "NEUTRAL" -> when {
                ofR in listOf("EXPANSIVE BUYING", "THIN-ASK DRIFT") && of.deltaPct >= 3.0 -> "INITIATIVE BUYING (UNCONFIRMED)" to 0xFF66BB6A
                ofR in listOf("EXPANSIVE SELLING", "THIN-BID DROP") && of.deltaPct <= -3.0 -> "INITIATIVE SHORTING (UNCONFIRMED)" to 0xFFEF5350
                else -> initIntent to initColor
            }
            else -> initIntent to initColor
        }

        val isSmpeOverride = smpe.regimeLabel == "SPONSORED_RALLY" && oiR in listOf("NEW LONGS", "SHORT COVERING", "SHORT EXIT") && (ofR == "EXPANSIVE SELLING" || flowSelling) && abs(of.deltaPct) < 25.0
        val qLongExit = oiR == "LONG EXIT" && ec.isApplicable && ec.classification in listOf("LIQUIDATION CASCADE", "CAPITULATION") && ec.confidencePct >= 60
        val qShortExit = oiR == "SHORT EXIT" && ec.isApplicable && ec.classification in listOf("SHORT SQUEEZE", "CAPITULATION") && ec.confidencePct >= 60
        val (consensus, consColor) = when {
            isSmpeOverride -> "SMART MONEY DOMINANCE" to 0xFF10B981
            ofR == "LONG TRAP" -> "LONG TRAP" to 0xFFF97316
            ofR == "SHORT TRAP" -> "SHORT TRAP" to 0xFFF59E0B
            ofR == "BID ABSORPTION" && oiR == "NEW SHORTS" -> "BULLISH ABSORPTION TRAP" to 0xFF00C853
            ofR == "ASK ABSORPTION" && (oiR == "NEW LONGS" || smpe.regimeLabel == "DISTRIBUTION") -> "BEARISH DISTRIBUTION WALL" to 0xFFFF9100
            oiR == "NEW LONGS" && flowBuying -> "STRONG BULLISH CONTINUATION" to 0xFF10B981
            oiR == "NEW SHORTS" && flowSelling -> "STRONG BEARISH CONTINUATION" to 0xFFEF4444
            oiR == "NEW SHORTS" && flowBuying -> "SHORT TRAP" to 0xFFF59E0B
            oiR == "NEW LONGS" && flowSelling -> "LONG TRAP" to 0xFFF97316
            (oiR == "LONG LIQUIDATIONS" || qLongExit) && flowSelling -> "LONG LIQUIDATION CASCADE" to 0xFFEF4444
            (oiR == "LONG LIQUIDATIONS" || oiR == "LONG EXIT") && flowBuying -> "CAPITULATION REVERSAL" to 0xFFEAB308
            (oiR == "SHORT COVERING" || qShortExit) && flowBuying -> "SHORT SQUEEZE" to 0xFF22C55E
            oiR == "NEW LONGS" && ofR == "BALANCED FLOW" && of.priceDeltaPct < 0.0 -> "DISTRIBUTION" to 0xFFF97316
            oiR == "NEW SHORTS" && ofR == "BALANCED FLOW" && of.priceDeltaPct > 0.0 -> "ACCUMULATION" to 0xFF3B82F6
            else -> "NEUTRAL" to 0xFF9CA3AF
        }

        val totConf = ((abs(struct - 50) + abs(rawTact - 50) + abs(inv - 50)) * 1.25).toInt().coerceIn(0, 100)
        val confLbl = when { totConf >= 75 -> "HIGH"; totConf >= 45 -> "MEDIUM"; else -> "LOW" }
        val conv = when (tier) { "PREMIUM", "GOOD" -> "HIGH"; "CHOPPY" -> "MEDIUM"; else -> "LOW" }

        return Card8FlowConsensusState(
            invFlowLbl, invFlowBias, isStandoff, rawStruct, struct, dirLabel(struct), rawFlow, flowLbl, rawTact, rawTact, dirLabel(rawTact),
            inv, invLbl, crowdSide, crowd, crowdLbl, trade, tier, stage, intent, intentColor, "", consensus, consColor, totConf, confLbl, conv,
            MarketStateSummary("$stage • $consensus", ""), "$stage | Struct $struct, Tact $rawTact, Inv $inv, Crowd $crowd | Trade $trade ($tier).",
            Card8Breakdown(smpeRegPts, smpeDomPts, cvdPts, whalePts, rawStruct, counterBars, decayPts, struct, flowRegPts, fePts, deBiasPts, persPts, momPts, rawFlow, flowDevPts, oiRegPts, rawTact, capDeltaPts, oi20Pts, wAlignPts, inv, smpe.longCapitalDeltaPct, smpe.shortCapitalDeltaPct, fMagPts, bPts, sPts, oiDivPts, crowd, crowdSide, fundingRatePct, basisPct, gLs, oi.leverageScore, dirEdge, alignedCrowd, ded, floor, trade, tier)
        )
    }

    private fun dirLabel(s: Int): String = when { s > 70 -> "STRONG BULLISH"; s > 55 -> "BULLISH"; s >= 45 -> "BALANCED"; s >= 30 -> "BEARISH"; else -> "STRONG BEARISH" }
}

class StageHysteresisTracker {
    private val states = HashMap<Pair<String, String>, StageHysteresisState>()
    private val counter = AtomicLong(1L)

    @Synchronized fun clear() = states.clear()

    @Synchronized
    fun exportStates(): List<PersistedHysteresisEntry> = states.entries.map { (key, st) ->
        PersistedHysteresisEntry(
            symbol = key.first,
            timeframe = key.second,
            confirmedStage = st.confirmedStage,
            confirmedBearSubStage = st.confirmedBearSubStage.name,
            pendingStage = st.pendingStage,
            pendingBearSubStage = st.pendingBearSubStage?.name,
            pendingCount = st.pendingCount
        )
    }

    @Synchronized
    fun restoreStates(entries: List<PersistedHysteresisEntry>) {
        states.clear()
        for (e in entries) {
            val confirmedSub = runCatching { BearSubStage.valueOf(e.confirmedBearSubStage) }.getOrDefault(BearSubStage.NONE)
            val pendingSub = e.pendingBearSubStage?.let { runCatching { BearSubStage.valueOf(it) }.getOrNull() }
            states[e.symbol to e.timeframe] = StageHysteresisState(
                confirmedStage = e.confirmedStage,
                confirmedBearSubStage = confirmedSub,
                pendingStage = e.pendingStage,
                pendingBearSubStage = pendingSub,
                pendingCount = e.pendingCount
            )
        }
    }

    @Synchronized
    fun update(symbol: String, tf: String, rawStage: String, crowd: Int, trade: Int, tier: String, price: Double, nowMs: Long): Pair<StageHysteresisState, StageTransitionEvent?> {
        val key = symbol to tf
        val rawSub = if (rawStage == "EARLY / ESTABLISHED BEAR") (if (crowd < 40) BearSubStage.EARLY_BEAR else BearSubStage.ESTABLISHED_BEAR) else BearSubStage.NONE
        val cur = states[key] ?: return StageHysteresisState(rawStage, rawSub, null, null, 0).also { states[key] = it } to null
        if (rawStage == cur.confirmedStage && rawSub == cur.confirmedBearSubStage) {
            return cur.copy(pendingStage = null, pendingBearSubStage = null, pendingCount = 0).also { states[key] = it } to null
        }
        return if (rawStage == cur.pendingStage && rawSub == cur.pendingBearSubStage) {
            val next = cur.pendingCount + 1
            if (next >= 2) {
                val c = StageHysteresisState(rawStage, rawSub, null, null, 0).also { states[key] = it }
                c to StageTransitionEvent(counter.getAndIncrement(), nowMs, symbol, tf, cur.confirmedStage, rawStage, trade, tier, price)
            } else cur.copy(pendingCount = next).also { states[key] = it } to null
        } else cur.copy(pendingStage = rawStage, pendingBearSubStage = rawSub, pendingCount = 1).also { states[key] = it } to null
    }
}

object ScannerEvaluator {
    private val aPlusLongPathB = setOf("NEW LONGS", "NEUTRAL")
    private val aPlusShortPathB = setOf("NEW SHORTS", "NEUTRAL")
    private val aPlusLongFlow = setOf("THIN-ASK DRIFT", "EXPANSIVE BUYING", "SHORT TRAP")
    private val aPlusShortFlow = setOf("THIN-BID DROP", "EXPANSIVE SELLING", "LONG TRAP")

    fun computeWarningFlags(card6: Card6OiFlowRegimeState, card7: Card7OrderFlowRegimeState, card8: Card8FlowConsensusState, stageOverride: String = card8.campaignStage, valt: ValtVolatilityState = ValtVolatilityState.activeDefault()): List<WarningFlag> {
        val flags = ArrayList<WarningFlag>()
        if (valt.isDeadMarket) flags.add(WarningFlag.DEAD_MARKET)
        if (card8.tradeabilityScore <= 40) flags.add(WarningFlag.LOW_TRADEABILITY)
        if (card8.consensusState == "LONG TRAP" || card8.intentState == "BULL TRAP FORMING" || card7.activeRegime == "LONG TRAP" || (card6.activeRegime == "NEW LONGS" && card7.deltaPct <= -3.0)) flags.add(WarningFlag.LONG_TRAP)
        if (stageOverride == "LATE-STAGE BEAR / SQUEEZE RISK" || stageOverride == "LATE-STAGE BULL" || card8.consensusState in listOf("SHORT SQUEEZE", "CAPITULATION REVERSAL") || (card8.consensusState == "SHORT TRAP" && stageOverride != "EARLY BULL") || card8.intentState == "SHORT SQUEEZE" || (card6.exitClassification.isApplicable && card6.exitClassification.classification == "SHORT SQUEEZE")) flags.add(WarningFlag.SQUEEZE_RISK)
        if (card8.isLeveragedStandoff) flags.add(WarningFlag.LEVERAGED_STANDOFF)
        return flags
    }

    fun evaluateCleanEarlyBull(stage: String, c6: Card6OiFlowRegimeState, c7: Card7OrderFlowRegimeState, c8: Card8FlowConsensusState, flags: List<WarningFlag>, valt: ValtVolatilityState): CleanGateChecklist {
        val g1 = stage == "EARLY BULL"
        val g2 = (c6.activeRegime == "NEW LONGS" || c6.oiRegime20 == "NEW LONG EXPANSION") && c6.activeRegime != "SHORT EXIT" && c6.oiRegime20 != "SHORT COVERING RALLY" && c7.activeRegime in listOf("EXPANSIVE BUYING", "THIN-ASK DRIFT", "BID ABSORPTION", "SHORT TRAP") && c8.tradeabilityScore >= 61
        val g3 = !c8.isLeveragedStandoff && WarningFlag.LONG_TRAP !in flags && WarningFlag.SQUEEZE_RISK !in flags && c8.inventoryScore >= 50 && c8.invVsFlowBias !in listOf("BEARISH", "STRONG BEARISH") && !valt.isDeadMarket && valt.volScaleFactor >= 1.0
        return CleanGateChecklist(g1 && g2 && g3, g1, g2, g3)
    }

    fun evaluateCleanEarlyBear(stage: String, sub: BearSubStage, c6: Card6OiFlowRegimeState, c7: Card7OrderFlowRegimeState, c8: Card8FlowConsensusState, flags: List<WarningFlag>, valt: ValtVolatilityState): CleanGateChecklist {
        val g1 = stage == "EARLY / ESTABLISHED BEAR" && sub == BearSubStage.EARLY_BEAR
        val g2 = (c6.activeRegime == "NEW SHORTS" || c6.oiRegime20 == "NEW SHORT EXPANSION") && c6.activeRegime != "LONG EXIT" && c6.oiRegime20 != "LONG LIQUIDATION CASCADE" && c7.activeRegime in listOf("EXPANSIVE SELLING", "THIN-BID DROP", "ASK ABSORPTION", "LONG TRAP") && c8.tradeabilityScore >= 61
        val g3 = !c8.isLeveragedStandoff && WarningFlag.SQUEEZE_RISK !in flags && c8.consensusState != "SHORT TRAP" && c7.activeRegime != "SHORT TRAP" && c8.inventoryScore <= 50 && c8.invVsFlowBias !in listOf("BULLISH", "STRONG BULLISH") && !valt.isDeadMarket && valt.volScaleFactor >= 1.0
        return CleanGateChecklist(g1 && g2 && g3, g1, g2, g3)
    }

    fun isNearEarlyBull(stage: String, c8: Card8FlowConsensusState, flags: List<WarningFlag>): Boolean {
        if (stage == "EARLY BULL" || c8.crowdingRiskScore >= 45 || c8.tradeabilityScore < 41 || WarningFlag.LONG_TRAP in flags) return false
        return (c8.structuralDirectionScore in 50..55 && c8.tacticalDirectionScore >= 52) || (c8.structuralDirectionScore > 55 && c8.tacticalDirectionScore in 48..54) || (c8.structuralDirectionScore > 55 && c8.tacticalDirectionScore >= 55 && c8.crowdingRiskScore in 40..44)
    }

    fun evaluateAPlusLong(stage: String, c6: Card6OiFlowRegimeState, c7: Card7OrderFlowRegimeState, c8: Card8FlowConsensusState, flags: List<WarningFlag>, valt: ValtVolatilityState): Boolean {
        val oiOk = (c6.activeRegime == "NEW LONGS" && c6.oiDelta20Pct >= 1.0) || (c6.oiRegime20 == "NEW LONG EXPANSION" && c6.activeRegime in aPlusLongPathB && c6.oiDelta20Pct >= 2.0 && c8.inventoryScore >= 90 && c8.tradeabilityScore >= 90)
        return stage == "EARLY BULL" && c8.structuralDirectionScore >= 80 && c8.tacticalDirectionScore >= 70 && c8.inventoryScore >= 70 && c8.tradeabilityScore >= 70 && c8.crowdingRiskScore <= 35 && oiOk && c7.activeRegime in aPlusLongFlow && !valt.isDeadMarket && valt.volScaleFactor >= 1.0 && valt.rawIntensityYardstick >= 0.75 && !c8.isLeveragedStandoff && WarningFlag.LONG_TRAP !in flags && WarningFlag.SQUEEZE_RISK !in flags && valt.latestRawMovePct <= 2.0
    }

    fun evaluateAPlusShort(stage: String, sub: BearSubStage, c6: Card6OiFlowRegimeState, c7: Card7OrderFlowRegimeState, c8: Card8FlowConsensusState, flags: List<WarningFlag>, valt: ValtVolatilityState): Boolean {
        val oiOk = (c6.activeRegime == "NEW SHORTS" && c6.oiDelta20Pct >= 1.0) || (c6.oiRegime20 == "NEW SHORT EXPANSION" && c6.activeRegime in aPlusShortPathB && c6.oiDelta20Pct >= 2.0 && c8.inventoryScore <= 10 && c8.tradeabilityScore >= 90)
        return stage == "EARLY / ESTABLISHED BEAR" && sub == BearSubStage.EARLY_BEAR && c8.structuralDirectionScore <= 20 && c8.tacticalDirectionScore <= 30 && c8.inventoryScore <= 30 && c8.tradeabilityScore >= 70 && c8.crowdingRiskScore <= 35 && oiOk && c7.activeRegime in aPlusShortFlow && !valt.isDeadMarket && valt.volScaleFactor >= 1.0 && valt.rawIntensityYardstick >= 0.75 && !c8.isLeveragedStandoff && WarningFlag.SQUEEZE_RISK !in flags && c8.consensusState != "SHORT TRAP" && valt.latestRawMovePct <= 2.0
    }
}
