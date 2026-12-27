/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * © c4ll_m3_s4m — Deterministic Kotlin port of "TSI" (Pine Script v6).
 */
package com.siam.dmiatrl2.core.chart.indicators

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.IndicatorDescriptor
import com.siam.dmiatrl2.core.chart.IndicatorOutput
import com.siam.dmiatrl2.core.chart.IndicatorPlacement
import com.siam.dmiatrl2.core.chart.IndicatorPoint
import com.siam.dmiatrl2.core.chart.IndicatorPort
import com.siam.dmiatrl2.core.chart.OhlcvCandle
import com.siam.dmiatrl2.core.chart.OiAvailabilityStatus
import com.siam.dmiatrl2.core.chart.OiSample
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Serializable
enum class TsiVolSource(val label: String) {
    BODY_ONLY("Body Only"),
    FULL_CANDLE("Full Candle");

    fun rawMovePct(candle: OhlcvCandle): Double {
        if (!candle.close.isFinite() || candle.close <= 0.0) return Double.NaN
        return when (this) {
            BODY_ONLY -> (abs(candle.close - candle.open) / candle.close) * 100.0
            FULL_CANDLE -> ((candle.high - candle.low) / candle.close) * 100.0
        }
    }
}

@Serializable
enum class TsiCalculationMode(val label: String) {
    RESEARCH_SAFE("Research-Safe (Real OI)"),
    PINE_COMPAT("Pine Compat (Price Fallback)")
}

@Serializable
data class TsiSettings(
    val enabled: Boolean = true,
    val targetVolPct: Double = DEFAULT_TARGET_VOL_PCT,
    val volSource: TsiVolSource = TsiVolSource.BODY_ONLY,
    val valtPeriod: Int = DEFAULT_VALT_PERIOD,
    val adxLen: Int = DEFAULT_ADX_LEN,
    val adxThreshold: Double = DEFAULT_ADX_THRESHOLD,
    val zoneAtrMult: Double = DEFAULT_ZONE_ATR_MULT,
    val oiLookback: Int = DEFAULT_OI_LOOKBACK,
    val mode: TsiCalculationMode = TsiCalculationMode.RESEARCH_SAFE,
    val showThresholds: Boolean = DEFAULT_SHOW_THRESHOLDS,
    val strongColorHex: String = DEFAULT_STRONG_COLOR_HEX,
    val modColorHex: String = DEFAULT_MOD_COLOR_HEX,
    val neutColorHex: String = DEFAULT_NEUT_COLOR_HEX,
    val deadColorHex: String = DEFAULT_DEAD_COLOR_HEX
) {
    fun validated(): TsiSettings = copy(
        targetVolPct = if (targetVolPct.isFinite() && targetVolPct > 0.0) {
            targetVolPct.coerceIn(MIN_TARGET_VOL_PCT, MAX_TARGET_VOL_PCT)
        } else DEFAULT_TARGET_VOL_PCT,
        valtPeriod = valtPeriod.coerceIn(MIN_PERIOD, MAX_PERIOD),
        adxLen = adxLen.coerceIn(MIN_PERIOD, MAX_ADX_LEN),
        adxThreshold = if (adxThreshold.isFinite()) adxThreshold.coerceIn(1.0, 99.0) else DEFAULT_ADX_THRESHOLD,
        zoneAtrMult = if (zoneAtrMult.isFinite() && zoneAtrMult > 0.0) zoneAtrMult.coerceIn(0.05, 20.0) else DEFAULT_ZONE_ATR_MULT,
        oiLookback = oiLookback.coerceIn(MIN_PERIOD, MAX_PERIOD),
        strongColorHex = sanitizeColorHex(strongColorHex, DEFAULT_STRONG_COLOR_HEX),
        modColorHex = sanitizeColorHex(modColorHex, DEFAULT_MOD_COLOR_HEX),
        neutColorHex = sanitizeColorHex(neutColorHex, DEFAULT_NEUT_COLOR_HEX),
        deadColorHex = sanitizeColorHex(deadColorHex, DEFAULT_DEAD_COLOR_HEX)
    )

    companion object {
        const val DEFAULT_TARGET_VOL_PCT = 1.4
        const val DEFAULT_VALT_PERIOD = 20
        const val DEFAULT_ADX_LEN = 14
        const val DEFAULT_ADX_THRESHOLD = 20.0
        const val DEFAULT_ZONE_ATR_MULT = 1.5
        const val DEFAULT_OI_LOOKBACK = 20
        const val DEFAULT_SHOW_THRESHOLDS = true
        const val DEFAULT_STRONG_COLOR_HEX = "#16C784"
        const val DEFAULT_MOD_COLOR_HEX = "#B2FF59"
        const val DEFAULT_NEUT_COLOR_HEX = "#FFEB3B"
        const val DEFAULT_DEAD_COLOR_HEX = "#EA3943"
        const val MIN_TARGET_VOL_PCT = 0.05
        const val MAX_TARGET_VOL_PCT = 100.0
        const val MIN_PERIOD = 1
        const val MAX_PERIOD = 200
        const val MAX_ADX_LEN = 100
    }
}

enum class TsiStatusTier(val label: String) {
    STRONG_EXPANSION("STRONG EXPANSION"),
    MODERATE("MODERATE"),
    NEUTRAL_CHURN("NEUTRAL / CHURN"),
    DEAD_EXHAUSTION("DEAD / EXHAUSTION"),
    UNAVAILABLE("UNAVAILABLE");

    companion object {
        fun fromValue(tsi: Double?): TsiStatusTier = when {
            tsi == null || !tsi.isFinite() -> UNAVAILABLE
            tsi >= 80.0 -> STRONG_EXPANSION
            tsi >= 60.0 -> MODERATE
            tsi >= 40.0 -> NEUTRAL_CHURN
            else -> DEAD_EXHAUSTION
        }
    }
}

data class TsiBarOutput(
    val openTimeMs: Long,
    val isClosed: Boolean,
    val rawMovePct: Double?,
    val rawIntensityYardstick: Double?,
    val volScaleFactor: Double?,
    val intensityScore: Double?,
    val adx: Double?,
    val atr14: Double?,
    val vwapBaseline: Double?,
    val vwapUpper: Double?,
    val vwapScore: Double?,
    val alignedOiContracts: Double?,
    val oiSourceTimestampMs: Long?,
    val oiDelta: Double?,
    val upperScore: Double?,
    val retentionScore: Double?,
    val tsiRaw: Double?,
    val tsi: Double?,
    val status: TsiStatusTier,
    val usedPriceFallback: Boolean = false,
    val hasGapBreakBefore: Boolean = false
)

data class TsiSeriesResult(
    val symbol: String,
    val timeframe: ChartTimeframe,
    val settings: TsiSettings,
    val oiStatus: OiAvailabilityStatus,
    val oiCoverageBars: Int,
    val totalBars: Int,
    val bars: List<TsiBarOutput>,
    val finalizedState: TsiEngineState?,
    val oiStatusMessage: String? = null,
    val predates30dRetention: Boolean = false
) {
    val latestBar: TsiBarOutput? get() = bars.lastOrNull()
}

/**
 * Immutable rolling SMA window matching Pine Script `ta.sma(source, length)`.
 */
data class RollingSmaState(
    val length: Int,
    val values: List<Double> = emptyList(),
    val sum: Double = 0.0
) {
    fun step(input: Double): Pair<RollingSmaState, Double> {
        if (!input.isFinite() || length <= 0) {
            return RollingSmaState(length) to Double.NaN
        }
        val nextValues = if (values.size >= length) values.subList(1, values.size) + input else values + input
        val nextSum = if (values.size >= length) sum - values.first() + input else sum + input
        val sma = if (nextValues.size == length) nextValues.sum() / length.toDouble() else Double.NaN
        return RollingSmaState(length, nextValues, nextSum) to sma
    }
}

data class TsiEngineState(
    val lastOpenTimeMs: Long = 0L,
    val prevHigh: Double = Double.NaN,
    val prevLow: Double = Double.NaN,
    val prevClose: Double = Double.NaN,
    val rawMoveSma: RollingSmaState,
    val dmiTrRma: WilderRmaState,
    val plusDmRma: WilderRmaState,
    val minusDmRma: WilderRmaState,
    val adxRma: WilderRmaState,
    val lastValidPlusDi: Double = Double.NaN,
    val lastValidMinusDi: Double = Double.NaN,
    val prevAdx: Double = Double.NaN,
    val atr14Rma: WilderRmaState,
    val vwapSumSrcVol: Double = 0.0,
    val vwapSumVol: Double = 0.0,
    val vwapInitialized: Boolean = false,
    val prevOiInput: Double = Double.NaN,
    val upperBarSma: RollingSmaState,
    val lowerBarSma: RollingSmaState
) {
    companion object {
        const val ATR_PERIOD = 14

        fun initial(settings: TsiSettings): TsiEngineState {
            val adxLen = settings.adxLen.coerceAtLeast(1)
            return TsiEngineState(
                rawMoveSma = RollingSmaState(settings.valtPeriod.coerceAtLeast(1)),
                dmiTrRma = WilderRmaState(adxLen),
                plusDmRma = WilderRmaState(adxLen),
                minusDmRma = WilderRmaState(adxLen),
                adxRma = WilderRmaState(adxLen),
                atr14Rma = WilderRmaState(ATR_PERIOD),
                upperBarSma = RollingSmaState(settings.oiLookback.coerceAtLeast(1)),
                lowerBarSma = RollingSmaState(settings.oiLookback.coerceAtLeast(1))
            )
        }
    }
}

/**
 * Authoritative deterministic Kotlin port of "TSI" (Pine Script v6, MPL 2.0 © c4ll_m3_s4m).
 * RESEARCH_SAFE (default) never fabricates missing OI or substitutes price.
 */
class TsiIndicator(
    private val settings: TsiSettings = TsiSettings(),
    private val oiByOpenTimeMs: Map<Long, OiSample> = emptyMap(),
    private val liveOiSample: OiSample? = null,
    private val oiStatus: OiAvailabilityStatus = OiAvailabilityStatus.UNAVAILABLE,
    private val oiMessage: String? = null
) : IndicatorPort {

    override val descriptor: IndicatorDescriptor = INDICATOR_DESCRIPTOR

    override fun compute(
        symbol: String,
        timeframe: ChartTimeframe,
        candles: List<OhlcvCandle>
    ): IndicatorOutput {
        val result = computeSeries(symbol, timeframe, candles, settings, oiByOpenTimeMs, liveOiSample, oiStatus, oiMessage)
        return IndicatorOutput(
            indicatorId = INDICATOR_ID,
            placement = IndicatorPlacement.SEPARATE_PANEL,
            seriesPoints = linkedMapOf(
                KEY_TSI to result.bars.map { IndicatorPoint(it.openTimeMs, it.tsi, KEY_TSI) },
                KEY_RAW_MOVE_PCT to result.bars.map { IndicatorPoint(it.openTimeMs, it.rawMovePct, KEY_RAW_MOVE_PCT) },
                KEY_RAW_YARDSTICK to result.bars.map { IndicatorPoint(it.openTimeMs, it.rawIntensityYardstick, KEY_RAW_YARDSTICK) }
            ),
            isAvailable = result.bars.any { it.tsi != null }
        )
    }

    companion object {
        const val INDICATOR_ID = "tsi_v1"
        const val KEY_TSI = "tsi"
        const val KEY_RAW_MOVE_PCT = "rawMovePct"
        const val KEY_RAW_YARDSTICK = "rawIntensityYardstick"
        private const val GAP_TOLERANCE_MS = 1_000L

        val INDICATOR_DESCRIPTOR = IndicatorDescriptor(
            id = INDICATOR_ID,
            displayName = "TSI (Trend Strength Index)",
            shortName = "TSI",
            placement = IndicatorPlacement.SEPARATE_PANEL,
            sourceReference = "TSI (Pine v6, MPL 2.0 © c4ll_m3_s4m)"
        )

        fun resolveAlignedOi(
            candle: OhlcvCandle,
            oiByOpenTimeMs: Map<Long, OiSample>,
            liveOiSample: OiSample?,
            nowMs: Long = System.currentTimeMillis()
        ): OiSample? {
            if (!candle.isClosed && liveOiSample != null && liveOiSample.isValid()) {
                if (abs(nowMs - liveOiSample.timestampMs) <= OiSample.LIVE_FRESHNESS_MAX_AGE_MS) {
                    return liveOiSample
                }
            }
            oiByOpenTimeMs[candle.openTimeMs]?.takeIf { it.isValid() }?.let { return it }
            val tol = OiSample.BOUNDARY_MATCH_TOLERANCE_MS
            for ((ts, sample) in oiByOpenTimeMs) {
                if (abs(ts - candle.openTimeMs) <= tol && sample.isValid()) return sample
            }
            return null
        }

        fun computeSeries(
            symbol: String,
            timeframe: ChartTimeframe,
            candles: List<OhlcvCandle>,
            rawSettings: TsiSettings,
            oiByOpenTimeMs: Map<Long, OiSample>,
            liveOiSample: OiSample? = null,
            oiStatus: OiAvailabilityStatus = OiAvailabilityStatus.UNAVAILABLE,
            oiMessage: String? = null,
            nowMs: Long = System.currentTimeMillis()
        ): TsiSeriesResult {
            val s = rawSettings.validated()
            if (candles.isEmpty()) {
                return TsiSeriesResult(symbol, timeframe, s, oiStatus, 0, 0, emptyList(), null, oiMessage)
            }
            var state = TsiEngineState.initial(s)
            val outputs = ArrayList<TsiBarOutput>(candles.size)
            var finalizedState: TsiEngineState? = null
            var oiCoverageBars = 0
            val cadenceMismatch = OiSample.supportedBinancePeriod(timeframe) == null &&
                s.mode == TsiCalculationMode.RESEARCH_SAFE
            val predatesRetention = s.mode == TsiCalculationMode.RESEARCH_SAFE &&
                !cadenceMismatch &&
                candles.first().openTimeMs < OiSample.retentionCutoffMs(nowMs)

            for (candle in candles) {
                val alignedOi = if (cadenceMismatch) null else resolveAlignedOi(candle, oiByOpenTimeMs, liveOiSample, nowMs)
                if (alignedOi != null) oiCoverageBars++
                val (nextState, barOut) = stepBar(state, candle, timeframe, s, alignedOi)
                outputs.add(barOut)
                state = nextState
                if (candle.isClosed) finalizedState = nextState
            }

            val derivedOiStatus = when {
                s.mode == TsiCalculationMode.PINE_COMPAT -> oiStatus
                cadenceMismatch -> OiAvailabilityStatus.CADENCE_MISMATCH
                oiCoverageBars == 0 -> if (oiStatus == OiAvailabilityStatus.LOADING || oiStatus == OiAvailabilityStatus.OFFLINE) oiStatus else OiAvailabilityStatus.UNAVAILABLE
                oiCoverageBars < candles.size -> OiAvailabilityStatus.PARTIAL
                else -> OiAvailabilityStatus.AVAILABLE
            }
            val derivedMessage = when {
                cadenceMismatch -> "${timeframe.label} unsupported by Binance openInterestHist (min 5m)"
                predatesRetention -> {
                    val base = oiMessage?.takeIf { it.isNotBlank() } ?: "Binance openInterestHist (~30d retention)"
                    if (base.contains("30d", ignoreCase = true) && base.contains("predates", ignoreCase = true)) base else "$base · predates 30d retention"
                }
                else -> oiMessage
            }
            return TsiSeriesResult(symbol, timeframe, s, derivedOiStatus, oiCoverageBars, candles.size, outputs, finalizedState, derivedMessage, predatesRetention)
        }

        fun stepBar(
            previous: TsiEngineState,
            candle: OhlcvCandle,
            timeframe: ChartTimeframe,
            settings: TsiSettings,
            alignedOi: OiSample?
        ): Pair<TsiEngineState, TsiBarOutput> {
            val hasGap = previous.lastOpenTimeMs > 0L &&
                (candle.openTimeMs - previous.lastOpenTimeMs) > (timeframe.durationMs + GAP_TOLERANCE_MS)
            val base = if (hasGap) TsiEngineState.initial(settings) else previous

            if (!candle.isValid()) {
                return base.copy(lastOpenTimeMs = candle.openTimeMs) to unavailableBar(candle, hasGap)
            }

            val rawMovePct = settings.volSource.rawMovePct(candle)
            val (nextRawMoveSma, rawIntensityYardstick) = base.rawMoveSma.step(rawMovePct)
            val volScaleFactor = if (rawIntensityYardstick.isFinite() && settings.targetVolPct > 0.0) {
                min(rawIntensityYardstick / settings.targetVolPct, 1.0)
            } else Double.NaN
            val intensityScore = if (rawIntensityYardstick.isFinite() && rawMovePct.isFinite()) {
                val ratio = if (rawIntensityYardstick > 0.0) rawMovePct / rawIntensityYardstick else 0.0
                min(ratio * 50.0, 100.0)
            } else Double.NaN

            val hasPrevBar = base.prevClose.isFinite() && base.prevHigh.isFinite() && base.prevLow.isFinite()
            val dmiTr: Double
            val atrTr: Double
            val plusDm: Double
            val minusDm: Double
            if (!hasPrevBar) {
                dmiTr = Double.NaN
                atrTr = candle.high - candle.low
                plusDm = Double.NaN
                minusDm = Double.NaN
            } else {
                val trVal = max(candle.high - candle.low, max(abs(candle.high - base.prevClose), abs(candle.low - base.prevClose)))
                dmiTr = trVal
                atrTr = trVal
                val up = candle.high - base.prevHigh
                val down = -(candle.low - base.prevLow)
                plusDm = if (up > down && up > 0.0) up else 0.0
                minusDm = if (down > up && down > 0.0) down else 0.0
            }

            val (nextDmiTrRma, trur) = base.dmiTrRma.step(dmiTr)
            val (nextPlusRma, rmaPlus) = base.plusDmRma.step(plusDm)
            val (nextMinusRma, rmaMinus) = base.minusDmRma.step(minusDm)

            val rawPlusDi = if (trur.isFinite() && trur > 0.0 && rmaPlus.isFinite()) 100.0 * rmaPlus / trur else Double.NaN
            val rawMinusDi = if (trur.isFinite() && trur > 0.0 && rmaMinus.isFinite()) 100.0 * rmaMinus / trur else Double.NaN
            val plusDi = if (rawPlusDi.isFinite()) rawPlusDi else base.lastValidPlusDi
            val minusDi = if (rawMinusDi.isFinite()) rawMinusDi else base.lastValidMinusDi

            val dxInput = if (plusDi.isFinite() && minusDi.isFinite()) {
                val sum = plusDi + minusDi
                abs(plusDi - minusDi) / (if (sum == 0.0) 1.0 else sum)
            } else Double.NaN
            val (nextAdxRma, adxRatioRma) = base.adxRma.step(dxInput)
            val adx = if (adxRatioRma.isFinite()) 100.0 * adxRatioRma else Double.NaN
            val adxAnchorTrigger = base.prevAdx.isFinite() && adx.isFinite() &&
                base.prevAdx <= settings.adxThreshold && adx > settings.adxThreshold
            val (nextAtrRma, atr14) = base.atr14Rma.step(atrTr)

            val hlc3 = (candle.high + candle.low + candle.close) / 3.0
            val nextVwapSumSrcVol: Double
            val nextVwapSumVol: Double
            if (adxAnchorTrigger || !base.vwapInitialized) {
                nextVwapSumSrcVol = hlc3 * candle.volume
                nextVwapSumVol = candle.volume
            } else {
                nextVwapSumSrcVol = base.vwapSumSrcVol + (hlc3 * candle.volume)
                nextVwapSumVol = base.vwapSumVol + candle.volume
            }
            val vwapBaseline = if (nextVwapSumVol > 0.0 && nextVwapSumSrcVol.isFinite()) nextVwapSumSrcVol / nextVwapSumVol else Double.NaN
            val vwapUpper = if (vwapBaseline.isFinite() && atr14.isFinite()) vwapBaseline + (atr14 * settings.zoneAtrMult) else Double.NaN
            val vwapScore = if (vwapBaseline.isFinite() && vwapUpper.isFinite()) {
                when {
                    candle.close > vwapUpper -> 100.0
                    candle.close > vwapBaseline -> 75.0
                    else -> 0.0
                }
            } else Double.NaN

            val hasRealOi = alignedOi != null && alignedOi.isValid()
            val usedFallback: Boolean
            val currentOiInput: Double
            if (hasRealOi) {
                currentOiInput = alignedOi.openInterestContracts
                usedFallback = false
            } else if (settings.mode == TsiCalculationMode.PINE_COMPAT) {
                currentOiInput = candle.close
                usedFallback = true
            } else {
                currentOiInput = Double.NaN
                usedFallback = false
            }

            val oiDelta = if (currentOiInput.isFinite() && base.prevOiInput.isFinite()) currentOiInput - base.prevOiInput else Double.NaN
            val upperBar = if (oiDelta.isFinite()) if (oiDelta > 0.0) oiDelta else 0.0 else Double.NaN
            val lowerBar = if (oiDelta.isFinite()) if (oiDelta < 0.0) abs(oiDelta) else 0.0 else Double.NaN
            val (nextUpperSma, upperMa) = base.upperBarSma.step(upperBar)
            val (nextLowerSma, lowerMa) = base.lowerBarSma.step(lowerBar)

            val upperScore = if (upperMa.isFinite() && upperBar.isFinite()) {
                if (upperMa > 0.0) min((upperBar / upperMa) * 50.0, 100.0) else 0.0
            } else Double.NaN
            val retentionScore = if (upperMa.isFinite() && lowerMa.isFinite()) {
                val total = (upperMa * settings.oiLookback) + (lowerMa * settings.oiLookback)
                if (total > 0.0) 100.0 - min(((lowerMa * settings.oiLookback) / total) * 100.0, 100.0) else 50.0
            } else Double.NaN

            val canComputeTsi = vwapScore.isFinite() && upperScore.isFinite() && retentionScore.isFinite() &&
                intensityScore.isFinite() && volScaleFactor.isFinite()
            val tsiRaw = if (canComputeTsi) {
                (vwapScore * 0.30) + (upperScore * 0.30) + (retentionScore * 0.20) + (intensityScore * 0.20)
            } else Double.NaN
            val tsi = if (tsiRaw.isFinite() && volScaleFactor.isFinite()) tsiRaw * volScaleFactor else Double.NaN

            val nextState = TsiEngineState(
                lastOpenTimeMs = candle.openTimeMs,
                prevHigh = candle.high,
                prevLow = candle.low,
                prevClose = candle.close,
                rawMoveSma = nextRawMoveSma,
                dmiTrRma = nextDmiTrRma,
                plusDmRma = nextPlusRma,
                minusDmRma = nextMinusRma,
                adxRma = nextAdxRma,
                lastValidPlusDi = plusDi,
                lastValidMinusDi = minusDi,
                prevAdx = adx,
                atr14Rma = nextAtrRma,
                vwapSumSrcVol = nextVwapSumSrcVol,
                vwapSumVol = nextVwapSumVol,
                vwapInitialized = true,
                prevOiInput = currentOiInput,
                upperBarSma = nextUpperSma,
                lowerBarSma = nextLowerSma
            )
            return nextState to TsiBarOutput(
                openTimeMs = candle.openTimeMs,
                isClosed = candle.isClosed,
                rawMovePct = rawMovePct.takeIf { it.isFinite() },
                rawIntensityYardstick = rawIntensityYardstick.takeIf { it.isFinite() },
                volScaleFactor = volScaleFactor.takeIf { it.isFinite() },
                intensityScore = intensityScore.takeIf { it.isFinite() },
                adx = adx.takeIf { it.isFinite() },
                atr14 = atr14.takeIf { it.isFinite() },
                vwapBaseline = vwapBaseline.takeIf { it.isFinite() },
                vwapUpper = vwapUpper.takeIf { it.isFinite() },
                vwapScore = vwapScore.takeIf { it.isFinite() },
                alignedOiContracts = alignedOi?.openInterestContracts?.takeIf { hasRealOi },
                oiSourceTimestampMs = alignedOi?.timestampMs?.takeIf { hasRealOi },
                oiDelta = oiDelta.takeIf { it.isFinite() },
                upperScore = upperScore.takeIf { it.isFinite() },
                retentionScore = retentionScore.takeIf { it.isFinite() },
                tsiRaw = tsiRaw.takeIf { it.isFinite() },
                tsi = tsi.takeIf { it.isFinite() },
                status = TsiStatusTier.fromValue(tsi.takeIf { it.isFinite() }),
                usedPriceFallback = usedFallback,
                hasGapBreakBefore = hasGap
            )
        }

        private fun unavailableBar(candle: OhlcvCandle, hasGap: Boolean) = TsiBarOutput(
            openTimeMs = candle.openTimeMs,
            isClosed = candle.isClosed,
            rawMovePct = null,
            rawIntensityYardstick = null,
            volScaleFactor = null,
            intensityScore = null,
            adx = null,
            atr14 = null,
            vwapBaseline = null,
            vwapUpper = null,
            vwapScore = null,
            alignedOiContracts = null,
            oiSourceTimestampMs = null,
            oiDelta = null,
            upperScore = null,
            retentionScore = null,
            tsiRaw = null,
            tsi = null,
            status = TsiStatusTier.UNAVAILABLE,
            hasGapBreakBefore = hasGap
        )
    }
}
