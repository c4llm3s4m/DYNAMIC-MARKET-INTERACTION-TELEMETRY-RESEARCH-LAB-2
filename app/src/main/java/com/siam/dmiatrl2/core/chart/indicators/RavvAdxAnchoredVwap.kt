/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Reference port of "RAVV: ADX-Anchored VWAP Matrix V1.2" (Pine Script v6).
 */
package com.siam.dmiatrl2.core.chart.indicators

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.IndicatorDescriptor
import com.siam.dmiatrl2.core.chart.IndicatorOutput
import com.siam.dmiatrl2.core.chart.IndicatorPlacement
import com.siam.dmiatrl2.core.chart.IndicatorPoint
import com.siam.dmiatrl2.core.chart.IndicatorPort
import com.siam.dmiatrl2.core.chart.OhlcvCandle
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

@Serializable
enum class RavvPriceSource(val label: String) {
    HLC3("HLC3"),
    CLOSE("Close"),
    OPEN("Open"),
    HIGH("High"),
    LOW("Low"),
    HL2("HL2"),
    OHLC4("OHLC4"),
    HLCC4("HLCC4");

    fun extract(candle: OhlcvCandle): Double = when (this) {
        HLC3 -> (candle.high + candle.low + candle.close) / 3.0
        CLOSE -> candle.close
        OPEN -> candle.open
        HIGH -> candle.high
        LOW -> candle.low
        HL2 -> (candle.high + candle.low) / 2.0
        OHLC4 -> (candle.open + candle.high + candle.low + candle.close) / 4.0
        HLCC4 -> (candle.high + candle.low + candle.close + candle.close) / 4.0
    }
}

@Serializable
data class RavvSettings(
    val enabled: Boolean = true,
    val adxLen: Int = DEFAULT_ADX_LEN,
    val adxThreshold: Int = DEFAULT_ADX_THRESHOLD,
    val showLabels: Boolean = DEFAULT_SHOW_LABELS,
    val priceSource: RavvPriceSource = RavvPriceSource.HLC3,
    val mult1: Double = DEFAULT_MULT_1,
    val mult2: Double = DEFAULT_MULT_2,
    val mult3: Double = DEFAULT_MULT_3,
    val showBands: Boolean = DEFAULT_SHOW_BANDS,
    val showClouds: Boolean = DEFAULT_SHOW_CLOUDS,
    val showCandleColors: Boolean = DEFAULT_SHOW_CANDLE_COLORS,
    val vwapColorHex: String = DEFAULT_VWAP_COLOR_HEX,
    val u1ColorHex: String = DEFAULT_U1_COLOR_HEX,
    val u2ColorHex: String = DEFAULT_U2_COLOR_HEX,
    val u3ColorHex: String = DEFAULT_U3_COLOR_HEX,
    val l1ColorHex: String = DEFAULT_L1_COLOR_HEX,
    val l2ColorHex: String = DEFAULT_L2_COLOR_HEX,
    val l3ColorHex: String = DEFAULT_L3_COLOR_HEX
) {
    fun validated(): RavvSettings = copy(
        adxLen = adxLen.coerceIn(MIN_ADX_LEN, MAX_ADX_LEN),
        adxThreshold = adxThreshold.coerceIn(MIN_ADX_THRESHOLD, MAX_ADX_THRESHOLD),
        mult1 = if (mult1.isFinite() && mult1 > 0.0) mult1.coerceAtMost(MAX_MULT) else DEFAULT_MULT_1,
        mult2 = if (mult2.isFinite() && mult2 > 0.0) mult2.coerceAtMost(MAX_MULT) else DEFAULT_MULT_2,
        mult3 = if (mult3.isFinite() && mult3 > 0.0) mult3.coerceAtMost(MAX_MULT) else DEFAULT_MULT_3,
        vwapColorHex = sanitizeColorHex(vwapColorHex, DEFAULT_VWAP_COLOR_HEX),
        u1ColorHex = sanitizeColorHex(u1ColorHex, DEFAULT_U1_COLOR_HEX),
        u2ColorHex = sanitizeColorHex(u2ColorHex, DEFAULT_U2_COLOR_HEX),
        u3ColorHex = sanitizeColorHex(u3ColorHex, DEFAULT_U3_COLOR_HEX),
        l1ColorHex = sanitizeColorHex(l1ColorHex, DEFAULT_L1_COLOR_HEX),
        l2ColorHex = sanitizeColorHex(l2ColorHex, DEFAULT_L2_COLOR_HEX),
        l3ColorHex = sanitizeColorHex(l3ColorHex, DEFAULT_L3_COLOR_HEX)
    )

    companion object {
        const val DEFAULT_ADX_LEN = 14
        const val DEFAULT_ADX_THRESHOLD = 25
        const val DEFAULT_SHOW_LABELS = true
        const val DEFAULT_MULT_1 = 1.0
        const val DEFAULT_MULT_2 = 1.618
        const val DEFAULT_MULT_3 = 2.618
        const val DEFAULT_SHOW_BANDS = true
        const val DEFAULT_SHOW_CLOUDS = true
        const val DEFAULT_SHOW_CANDLE_COLORS = true
        const val DEFAULT_VWAP_COLOR_HEX = "#FFFFFF"
        const val DEFAULT_U1_COLOR_HEX = "#B3FFAA00"
        const val DEFAULT_U2_COLOR_HEX = "#E6FF5500"
        const val DEFAULT_U3_COLOR_HEX = "#FFFF0000"
        const val DEFAULT_L1_COLOR_HEX = "#B300FFAA"
        const val DEFAULT_L2_COLOR_HEX = "#E600E6FF"
        const val DEFAULT_L3_COLOR_HEX = "#FF0055FF"
        const val MIN_ADX_LEN = 1
        const val MAX_ADX_LEN = 100
        const val MIN_ADX_THRESHOLD = 1
        const val MAX_ADX_THRESHOLD = 99
        const val MAX_MULT = 20.0
        const val ADX_HIGH_COLOR_THRESHOLD = 40.0
        const val ADX_LOW_COLOR_THRESHOLD = 20.0
    }
}

enum class RavvLabelKind { TREND_START, TREND_END }

enum class RavvCandleColor { HIGH_ADX_CYAN, LOW_ADX_GRAY }

data class RavvBarOutput(
    val openTimeMs: Long,
    val high: Double,
    val isClosed: Boolean,
    val plusDi: Double?,
    val minusDi: Double?,
    val adx: Double?,
    val trendActive: Boolean,
    val newAnchor: Boolean,
    val label: RavvLabelKind?,
    val candleColor: RavvCandleColor?,
    val vwap: Double?,
    val deviation: Double?,
    val upper1: Double?,
    val upper2: Double?,
    val upper3: Double?,
    val lower1: Double?,
    val lower2: Double?,
    val lower3: Double?,
    val hasGapBreakBefore: Boolean = false
)

data class RavvSeriesResult(
    val symbol: String,
    val timeframe: ChartTimeframe,
    val settings: RavvSettings,
    val bars: List<RavvBarOutput>,
    val finalizedCount: Int,
    val finalizedState: RavvEngineState?
) {
    val activeAnchorCount: Int get() = bars.count { it.newAnchor }
}

/**
 * Exact Pine Script v6 `ta.rma(source, length)` state machine.
 */
data class WilderRmaState(
    val length: Int,
    val count: Int = 0,
    val seedSum: Double = 0.0,
    val value: Double = Double.NaN
) {
    fun step(input: Double): Pair<WilderRmaState, Double> {
        if (!input.isFinite()) return this to Double.NaN
        return if (count < length) {
            val nextCount = count + 1
            val nextSum = seedSum + input
            if (nextCount == length) {
                val seeded = nextSum / length.toDouble()
                WilderRmaState(length, nextCount, nextSum, seeded) to seeded
            } else {
                WilderRmaState(length, nextCount, nextSum, Double.NaN) to Double.NaN
            }
        } else {
            val alpha = 1.0 / length.toDouble()
            val next = alpha * input + (1.0 - alpha) * value
            WilderRmaState(length, count, seedSum, next) to next
        }
    }
}

data class RavvEngineState(
    val lastOpenTimeMs: Long = 0L,
    val prevHigh: Double = Double.NaN,
    val prevLow: Double = Double.NaN,
    val prevClose: Double = Double.NaN,
    val trRma: WilderRmaState,
    val plusDmRma: WilderRmaState,
    val minusDmRma: WilderRmaState,
    val adxRma: WilderRmaState,
    val lastValidPlusDi: Double = Double.NaN,
    val lastValidMinusDi: Double = Double.NaN,
    val prevAdx: Double = Double.NaN,
    val hasActiveAnchor: Boolean = false,
    val vwapSumSrc: Double = Double.NaN,
    val vwapSumVol: Double = Double.NaN,
    val vwapSumSrcSrc: Double = Double.NaN
) {
    companion object {
        fun initial(adxLen: Int): RavvEngineState {
            val safeLen = adxLen.coerceAtLeast(1)
            return RavvEngineState(
                trRma = WilderRmaState(safeLen),
                plusDmRma = WilderRmaState(safeLen),
                minusDmRma = WilderRmaState(safeLen),
                adxRma = WilderRmaState(safeLen)
            )
        }
    }
}

/**
 * Authoritative deterministic Kotlin port of "RAVV: ADX-Anchored VWAP Matrix V1.2".
 * Strictly decoupled from Scanner telemetry and rule evaluation.
 */
class RavvAdxAnchoredVwap(
    private val settings: RavvSettings = RavvSettings()
) : IndicatorPort {

    override val descriptor: IndicatorDescriptor = INDICATOR_DESCRIPTOR

    override fun compute(
        symbol: String,
        timeframe: ChartTimeframe,
        candles: List<OhlcvCandle>
    ): IndicatorOutput {
        val result = computeSeries(symbol, timeframe, candles, settings)
        val series = linkedMapOf(
            KEY_VWAP to result.bars.map { IndicatorPoint(it.openTimeMs, it.vwap, KEY_VWAP) },
            KEY_UPPER_1 to result.bars.map { IndicatorPoint(it.openTimeMs, it.upper1, KEY_UPPER_1) },
            KEY_UPPER_2 to result.bars.map { IndicatorPoint(it.openTimeMs, it.upper2, KEY_UPPER_2) },
            KEY_UPPER_3 to result.bars.map { IndicatorPoint(it.openTimeMs, it.upper3, KEY_UPPER_3) },
            KEY_LOWER_1 to result.bars.map { IndicatorPoint(it.openTimeMs, it.lower1, KEY_LOWER_1) },
            KEY_LOWER_2 to result.bars.map { IndicatorPoint(it.openTimeMs, it.lower2, KEY_LOWER_2) },
            KEY_LOWER_3 to result.bars.map { IndicatorPoint(it.openTimeMs, it.lower3, KEY_LOWER_3) },
            KEY_ADX to result.bars.map { IndicatorPoint(it.openTimeMs, it.adx, KEY_ADX) }
        )
        return IndicatorOutput(
            indicatorId = INDICATOR_ID,
            placement = IndicatorPlacement.PRICE_OVERLAY,
            seriesPoints = series,
            isAvailable = result.bars.any { it.adx != null }
        )
    }

    companion object {
        const val INDICATOR_ID = "ravv_adx_vwap_v1_2"
        const val KEY_VWAP = "vwap"
        const val KEY_UPPER_1 = "upper1"
        const val KEY_UPPER_2 = "upper2"
        const val KEY_UPPER_3 = "upper3"
        const val KEY_LOWER_1 = "lower1"
        const val KEY_LOWER_2 = "lower2"
        const val KEY_LOWER_3 = "lower3"
        const val KEY_ADX = "adx"
        private const val GAP_TOLERANCE_MS = 1_000L

        val INDICATOR_DESCRIPTOR = IndicatorDescriptor(
            id = INDICATOR_ID,
            displayName = "RAVV: ADX-Anchored VWAP Matrix V1.2",
            shortName = "RAVV V1.2",
            placement = IndicatorPlacement.PRICE_OVERLAY,
            sourceReference = "RAVV ADX-Anchored VWAP Matrix V1.2 (Pine v6)"
        )

        fun computeSeries(
            symbol: String,
            timeframe: ChartTimeframe,
            candles: List<OhlcvCandle>,
            rawSettings: RavvSettings = RavvSettings()
        ): RavvSeriesResult {
            val s = rawSettings.validated()
            if (candles.isEmpty()) {
                return RavvSeriesResult(symbol, timeframe, s, emptyList(), 0, null)
            }
            var state = RavvEngineState.initial(s.adxLen)
            val outputs = ArrayList<RavvBarOutput>(candles.size)
            var finalizedState: RavvEngineState? = null
            var finalizedCount = 0
            for (candle in candles) {
                val (nextState, barOut) = stepBar(state, candle, timeframe, s)
                outputs.add(barOut)
                state = nextState
                if (candle.isClosed) {
                    finalizedState = nextState
                    finalizedCount++
                }
            }
            return RavvSeriesResult(symbol, timeframe, s, outputs, finalizedCount, finalizedState)
        }

        fun computeProvisionalFormingBar(
            finalizedState: RavvEngineState,
            formingCandle: OhlcvCandle,
            timeframe: ChartTimeframe,
            rawSettings: RavvSettings
        ): RavvBarOutput = stepBar(finalizedState, formingCandle, timeframe, rawSettings.validated()).second

        fun stepBar(
            previous: RavvEngineState,
            candle: OhlcvCandle,
            timeframe: ChartTimeframe,
            settings: RavvSettings
        ): Pair<RavvEngineState, RavvBarOutput> {
            val hasGap = previous.lastOpenTimeMs > 0L &&
                (candle.openTimeMs - previous.lastOpenTimeMs) > (timeframe.durationMs + GAP_TOLERANCE_MS)
            val base = if (hasGap) RavvEngineState.initial(settings.adxLen) else previous

            if (!candle.isValid()) {
                val invalidated = base.copy(
                    lastOpenTimeMs = candle.openTimeMs,
                    hasActiveAnchor = false,
                    vwapSumSrc = Double.NaN,
                    vwapSumVol = Double.NaN,
                    vwapSumSrcSrc = Double.NaN
                )
                return invalidated to emptyBarOutput(candle, hasGap)
            }

            val hasPrevBar = base.prevClose.isFinite() && base.prevHigh.isFinite() && base.prevLow.isFinite()
            val tr: Double
            val plusDm: Double
            val minusDm: Double
            if (!hasPrevBar) {
                tr = Double.NaN
                plusDm = Double.NaN
                minusDm = Double.NaN
            } else {
                val hl = candle.high - candle.low
                val hc = abs(candle.high - base.prevClose)
                val lc = abs(candle.low - base.prevClose)
                tr = max(hl, max(hc, lc))
                val up = candle.high - base.prevHigh
                val down = -(candle.low - base.prevLow)
                plusDm = if (up > down && up > 0.0) up else 0.0
                minusDm = if (down > up && down > 0.0) down else 0.0
            }

            val (nextTrRma, trur) = base.trRma.step(tr)
            val (nextPlusDmRma, rmaPlus) = base.plusDmRma.step(plusDm)
            val (nextMinusDmRma, rmaMinus) = base.minusDmRma.step(minusDm)

            val rawPlusDi = if (trur.isFinite() && trur > 0.0 && rmaPlus.isFinite()) 100.0 * rmaPlus / trur else Double.NaN
            val rawMinusDi = if (trur.isFinite() && trur > 0.0 && rmaMinus.isFinite()) 100.0 * rmaMinus / trur else Double.NaN
            val plusDi = if (rawPlusDi.isFinite()) rawPlusDi else base.lastValidPlusDi
            val minusDi = if (rawMinusDi.isFinite()) rawMinusDi else base.lastValidMinusDi

            val dxInput = if (plusDi.isFinite() && minusDi.isFinite()) {
                val sum = plusDi + minusDi
                abs(plusDi - minusDi) / (if (sum == 0.0) 1.0 else sum)
            } else {
                Double.NaN
            }

            val (nextAdxRma, adxRatioRma) = base.adxRma.step(dxInput)
            val adxValue = if (adxRatioRma.isFinite()) 100.0 * adxRatioRma else Double.NaN
            val hasAdx = adxValue.isFinite()
            val hasPrevAdx = base.prevAdx.isFinite()
            val threshold = settings.adxThreshold.toDouble()

            val trendActive = hasAdx && adxValue >= threshold
            val newAnchor = hasPrevAdx && hasAdx && base.prevAdx <= threshold && adxValue > threshold
            val trendEnd = hasPrevAdx && hasAdx && base.prevAdx >= threshold && adxValue < threshold

            val src = settings.priceSource.extract(candle)
            val vol = candle.volume
            val srcValid = src.isFinite() && vol.isFinite() && vol >= 0.0

            val nextHasAnchor: Boolean
            val nextSumSrc: Double
            val nextSumVol: Double
            val nextSumSrcSrc: Double
            when {
                newAnchor -> {
                    nextHasAnchor = true
                    if (srcValid) {
                        nextSumSrc = src * vol
                        nextSumVol = vol
                        nextSumSrcSrc = vol * src * src
                    } else {
                        nextSumSrc = Double.NaN
                        nextSumVol = Double.NaN
                        nextSumSrcSrc = Double.NaN
                    }
                }
                trendActive && base.hasActiveAnchor -> {
                    nextHasAnchor = true
                    if (srcValid && base.vwapSumVol.isFinite() && base.vwapSumSrc.isFinite() && base.vwapSumSrcSrc.isFinite()) {
                        nextSumSrc = base.vwapSumSrc + (src * vol)
                        nextSumVol = base.vwapSumVol + vol
                        nextSumSrcSrc = base.vwapSumSrcSrc + (vol * src * src)
                    } else {
                        nextSumSrc = base.vwapSumSrc
                        nextSumVol = base.vwapSumVol
                        nextSumSrcSrc = base.vwapSumSrcSrc
                    }
                }
                else -> {
                    nextHasAnchor = false
                    nextSumSrc = Double.NaN
                    nextSumVol = Double.NaN
                    nextSumSrcSrc = Double.NaN
                }
            }

            val vwap = if (trendActive && nextHasAnchor && nextSumVol.isFinite() && nextSumVol > 0.0 && nextSumSrc.isFinite()) {
                nextSumSrc / nextSumVol
            } else {
                Double.NaN
            }
            val dev = if (vwap.isFinite() && nextSumSrcSrc.isFinite()) {
                sqrt(max(0.0, (nextSumSrcSrc / nextSumVol) - (vwap * vwap)))
            } else {
                Double.NaN
            }

            val candleColor = when {
                !hasAdx -> null
                adxValue > RavvSettings.ADX_HIGH_COLOR_THRESHOLD -> RavvCandleColor.HIGH_ADX_CYAN
                adxValue < RavvSettings.ADX_LOW_COLOR_THRESHOLD -> RavvCandleColor.LOW_ADX_GRAY
                else -> null
            }
            val label = when {
                !settings.showLabels -> null
                newAnchor -> RavvLabelKind.TREND_START
                trendEnd -> RavvLabelKind.TREND_END
                else -> null
            }

            val nextState = RavvEngineState(
                lastOpenTimeMs = candle.openTimeMs,
                prevHigh = candle.high,
                prevLow = candle.low,
                prevClose = candle.close,
                trRma = nextTrRma,
                plusDmRma = nextPlusDmRma,
                minusDmRma = nextMinusDmRma,
                adxRma = nextAdxRma,
                lastValidPlusDi = plusDi,
                lastValidMinusDi = minusDi,
                prevAdx = adxValue,
                hasActiveAnchor = nextHasAnchor,
                vwapSumSrc = nextSumSrc,
                vwapSumVol = nextSumVol,
                vwapSumSrcSrc = nextSumSrcSrc
            )
            val barOut = RavvBarOutput(
                openTimeMs = candle.openTimeMs,
                high = candle.high,
                isClosed = candle.isClosed,
                plusDi = plusDi.takeIf { it.isFinite() },
                minusDi = minusDi.takeIf { it.isFinite() },
                adx = adxValue.takeIf { it.isFinite() },
                trendActive = trendActive && nextHasAnchor,
                newAnchor = newAnchor,
                label = label,
                candleColor = candleColor,
                vwap = vwap.takeIf { it.isFinite() },
                deviation = dev.takeIf { it.isFinite() },
                upper1 = finiteOrNull(vwap, dev, settings.mult1, +1.0),
                upper2 = finiteOrNull(vwap, dev, settings.mult2, +1.0),
                upper3 = finiteOrNull(vwap, dev, settings.mult3, +1.0),
                lower1 = finiteOrNull(vwap, dev, settings.mult1, -1.0),
                lower2 = finiteOrNull(vwap, dev, settings.mult2, -1.0),
                lower3 = finiteOrNull(vwap, dev, settings.mult3, -1.0),
                hasGapBreakBefore = hasGap
            )
            return nextState to barOut
        }

        private fun finiteOrNull(vwap: Double, dev: Double, mult: Double, sign: Double): Double? {
            if (!vwap.isFinite() || !dev.isFinite()) return null
            val v = vwap + (sign * dev * mult)
            return if (v.isFinite()) v else null
        }

        private fun emptyBarOutput(candle: OhlcvCandle, hasGap: Boolean) = RavvBarOutput(
            openTimeMs = candle.openTimeMs,
            high = candle.high,
            isClosed = candle.isClosed,
            plusDi = null,
            minusDi = null,
            adx = null,
            trendActive = false,
            newAnchor = false,
            label = null,
            candleColor = null,
            vwap = null,
            deviation = null,
            upper1 = null,
            upper2 = null,
            upper3 = null,
            lower1 = null,
            lower2 = null,
            lower3 = null,
            hasGapBreakBefore = hasGap
        )
    }
}
