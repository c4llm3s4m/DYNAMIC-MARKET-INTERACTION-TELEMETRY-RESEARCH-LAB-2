/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * © c4ll_m3_s4m — Deterministic Kotlin port of "Raw Intensity Tracker (VALT Style)".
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

@Serializable
enum class RawIntensityVolSource(val label: String) {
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
data class RawIntensitySettings(
    val enabled: Boolean = true,
    val volSource: RawIntensityVolSource = RawIntensityVolSource.FULL_CANDLE,
    val valtPeriod: Int = DEFAULT_VALT_PERIOD,
    val minIntensityFloor: Double = DEFAULT_MIN_INTENSITY_FLOOR,
    val highIntensityTarget: Double = DEFAULT_HIGH_INTENSITY_TARGET,
    val spikeMultiplier: Double = DEFAULT_SPIKE_MULTIPLIER,
    val dropMultiplier: Double = DEFAULT_DROP_MULTIPLIER,
    val showMaLine: Boolean = DEFAULT_SHOW_MA_LINE,
    val showThresholds: Boolean = DEFAULT_SHOW_THRESHOLDS,
    val riseColorHex: String = DEFAULT_RISE_COLOR_HEX,
    val fallColorHex: String = DEFAULT_FALL_COLOR_HEX,
    val maColorHex: String = DEFAULT_MA_COLOR_HEX
) {
    fun validated(): RawIntensitySettings = copy(
        valtPeriod = valtPeriod.coerceIn(MIN_PERIOD, MAX_PERIOD),
        minIntensityFloor = if (minIntensityFloor.isFinite()) minIntensityFloor.coerceIn(0.0, MAX_PCT) else DEFAULT_MIN_INTENSITY_FLOOR,
        highIntensityTarget = if (highIntensityTarget.isFinite() && highIntensityTarget > 0.0) highIntensityTarget.coerceIn(MIN_POSITIVE_PCT, MAX_PCT) else DEFAULT_HIGH_INTENSITY_TARGET,
        spikeMultiplier = if (spikeMultiplier.isFinite() && spikeMultiplier > 0.0) spikeMultiplier.coerceIn(MIN_SPIKE_MULT, MAX_MULT) else DEFAULT_SPIKE_MULTIPLIER,
        dropMultiplier = if (dropMultiplier.isFinite()) dropMultiplier.coerceIn(0.0, MAX_DROP_MULT) else DEFAULT_DROP_MULTIPLIER,
        riseColorHex = sanitizeColorHex(riseColorHex, DEFAULT_RISE_COLOR_HEX),
        fallColorHex = sanitizeColorHex(fallColorHex, DEFAULT_FALL_COLOR_HEX),
        maColorHex = sanitizeColorHex(maColorHex, DEFAULT_MA_COLOR_HEX)
    )

    companion object {
        const val DEFAULT_VALT_PERIOD = 20
        const val DEFAULT_MIN_INTENSITY_FLOOR = 1.5
        const val DEFAULT_HIGH_INTENSITY_TARGET = 2.0
        const val DEFAULT_SPIKE_MULTIPLIER = 1.8
        const val DEFAULT_DROP_MULTIPLIER = 0.5
        const val DEFAULT_SHOW_MA_LINE = true
        const val DEFAULT_SHOW_THRESHOLDS = true
        const val DEFAULT_RISE_COLOR_HEX = "#16C784"
        const val DEFAULT_FALL_COLOR_HEX = "#EA3943"
        const val DEFAULT_MA_COLOR_HEX = "#38BDF8"
        const val MIN_PERIOD = 1
        const val MAX_PERIOD = 200
        const val MIN_POSITIVE_PCT = 0.05
        const val MAX_PCT = 100.0
        const val MIN_SPIKE_MULT = 0.1
        const val MAX_MULT = 20.0
        const val MAX_DROP_MULT = 10.0
    }
}

enum class RawIntensitySignal(val label: String) {
    SPIKE("SPIKE"),
    DROP("DROP"),
    BOTH("SPIKE / DROP"),
    NORMAL("NORMAL"),
    UNAVAILABLE("N/A")
}

data class RawIntensityBarOutput(
    val openTimeMs: Long,
    val isClosed: Boolean,
    val rawMovePct: Double?,
    val yardstickSma: Double?,
    val isRising: Boolean,
    val isSpike: Boolean,
    val isDrop: Boolean,
    val hasGapBreakBefore: Boolean = false
) {
    val signal: RawIntensitySignal
        get() = when {
            rawMovePct == null -> RawIntensitySignal.UNAVAILABLE
            isSpike && isDrop -> RawIntensitySignal.BOTH
            isSpike -> RawIntensitySignal.SPIKE
            isDrop -> RawIntensitySignal.DROP
            else -> RawIntensitySignal.NORMAL
        }
}

data class RawIntensitySeriesResult(
    val symbol: String,
    val timeframe: ChartTimeframe,
    val settings: RawIntensitySettings,
    val bars: List<RawIntensityBarOutput>,
    val finalizedState: RawIntensityEngineState?
) {
    val latestBar: RawIntensityBarOutput? get() = bars.lastOrNull()
}

data class RawIntensityEngineState(
    val lastOpenTimeMs: Long = 0L,
    val prevRawMovePct: Double = Double.NaN,
    val yardstickSma: RollingSmaState
) {
    companion object {
        fun initial(valtPeriod: Int): RawIntensityEngineState = RawIntensityEngineState(
            yardstickSma = RollingSmaState(valtPeriod.coerceAtLeast(1))
        )
    }
}

/**
 * Authoritative deterministic Kotlin port of "Raw Intensity Tracker (VALT Style)"
 * (Pine Script v6, MPL 2.0 © c4ll_m3_s4m).
 */
class RawIntensityIndicator(
    private val settings: RawIntensitySettings = RawIntensitySettings()
) : IndicatorPort {

    override val descriptor: IndicatorDescriptor = INDICATOR_DESCRIPTOR

    override fun compute(
        symbol: String,
        timeframe: ChartTimeframe,
        candles: List<OhlcvCandle>
    ): IndicatorOutput {
        val result = computeSeries(symbol, timeframe, candles, settings)
        return IndicatorOutput(
            indicatorId = INDICATOR_ID,
            placement = IndicatorPlacement.SEPARATE_PANEL,
            seriesPoints = linkedMapOf(
                KEY_RAW_MOVE_PCT to result.bars.map { IndicatorPoint(it.openTimeMs, it.rawMovePct, KEY_RAW_MOVE_PCT) },
                KEY_YARDSTICK_SMA to result.bars.map { IndicatorPoint(it.openTimeMs, it.yardstickSma, KEY_YARDSTICK_SMA) }
            ),
            isAvailable = result.bars.any { it.rawMovePct != null }
        )
    }

    companion object {
        const val INDICATOR_ID = "raw_intensity_valt_v1"
        const val KEY_RAW_MOVE_PCT = "rawMovePct"
        const val KEY_YARDSTICK_SMA = "yardstickSma"
        private const val GAP_TOLERANCE_MS = 1_000L

        val INDICATOR_DESCRIPTOR = IndicatorDescriptor(
            id = INDICATOR_ID,
            displayName = "Raw Intensity Tracker (VALT Style)",
            shortName = "RIT (VALT)",
            placement = IndicatorPlacement.SEPARATE_PANEL,
            sourceReference = "Raw Intensity Tracker VALT Style (Pine v6, MPL 2.0 © c4ll_m3_s4m)"
        )

        fun computeSeries(
            symbol: String,
            timeframe: ChartTimeframe,
            candles: List<OhlcvCandle>,
            rawSettings: RawIntensitySettings = RawIntensitySettings()
        ): RawIntensitySeriesResult {
            val s = rawSettings.validated()
            if (candles.isEmpty()) {
                return RawIntensitySeriesResult(symbol, timeframe, s, emptyList(), null)
            }
            var state = RawIntensityEngineState.initial(s.valtPeriod)
            val outputs = ArrayList<RawIntensityBarOutput>(candles.size)
            var finalizedState: RawIntensityEngineState? = null
            for (candle in candles) {
                val (nextState, barOut) = stepBar(state, candle, timeframe, s)
                outputs.add(barOut)
                state = nextState
                if (candle.isClosed) finalizedState = nextState
            }
            return RawIntensitySeriesResult(symbol, timeframe, s, outputs, finalizedState)
        }

        fun stepBar(
            previous: RawIntensityEngineState,
            candle: OhlcvCandle,
            timeframe: ChartTimeframe,
            settings: RawIntensitySettings
        ): Pair<RawIntensityEngineState, RawIntensityBarOutput> {
            val hasGap = previous.lastOpenTimeMs > 0L &&
                (candle.openTimeMs - previous.lastOpenTimeMs) > (timeframe.durationMs + GAP_TOLERANCE_MS)
            val base = if (hasGap) RawIntensityEngineState.initial(settings.valtPeriod) else previous

            if (!candle.isValid()) {
                val invalidated = base.copy(
                    lastOpenTimeMs = candle.openTimeMs,
                    prevRawMovePct = Double.NaN,
                    yardstickSma = RollingSmaState(settings.valtPeriod.coerceAtLeast(1))
                )
                return invalidated to RawIntensityBarOutput(candle.openTimeMs, candle.isClosed, null, null, false, false, false, hasGap)
            }

            val rawMovePct = settings.volSource.rawMovePct(candle)
            val (nextSma, yardstick) = base.yardstickSma.step(rawMovePct)
            val isRising = base.prevRawMovePct.isFinite() && rawMovePct.isFinite() && rawMovePct > base.prevRawMovePct
            val hasYardstick = yardstick.isFinite() && yardstick > 0.0
            val isSpike = rawMovePct.isFinite() && (
                rawMovePct >= settings.highIntensityTarget ||
                    (hasYardstick && rawMovePct >= yardstick * settings.spikeMultiplier)
                )
            val isDrop = rawMovePct.isFinite() && (
                rawMovePct < settings.minIntensityFloor ||
                    (hasYardstick && rawMovePct <= yardstick * settings.dropMultiplier)
                )
            val nextState = RawIntensityEngineState(candle.openTimeMs, rawMovePct, nextSma)
            return nextState to RawIntensityBarOutput(
                openTimeMs = candle.openTimeMs,
                isClosed = candle.isClosed,
                rawMovePct = rawMovePct.takeIf { it.isFinite() },
                yardstickSma = yardstick.takeIf { it.isFinite() },
                isRising = isRising,
                isSpike = isSpike,
                isDrop = isDrop,
                hasGapBreakBefore = hasGap
            )
        }
    }
}
