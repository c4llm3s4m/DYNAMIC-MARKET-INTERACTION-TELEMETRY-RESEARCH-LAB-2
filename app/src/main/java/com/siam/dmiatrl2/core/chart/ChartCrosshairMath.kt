package com.siam.dmiatrl2.core.chart

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class BarReadoutMetrics(
    val changePct: Double?,
    val takerBuyPct: Double?,
    val netDelta: Double?
)

/**
 * Pure-Kotlin coordinate, snapping, culling, and bar-metric helpers for the trading chart
 * crosshair and range highlight. Zero Android imports for deterministic JVM unit testing.
 */
object ChartCrosshairMath {
    const val EMPTY_RIGHT_SNAP_MARGIN_BARS = 0.5f

    /**
     * Resolves a timestamp-anchored crosshair to its current index in an ascending candle list.
     * Uses binary search so prepending older history or appending live bars never drifts.
     */
    fun resolveCandleIndex(candles: List<OhlcvCandle>, openTimeMs: Long?): Int? {
        if (openTimeMs == null || candles.isEmpty()) return null
        var lo = 0
        var hi = candles.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val ts = candles[mid].openTimeMs
            when {
                ts < openTimeMs -> lo = mid + 1
                ts > openTimeMs -> hi = mid - 1
                else -> return mid
            }
        }
        return null
    }

    /**
     * Maps pointer `(touchX, touchY)` to a candle index inside the active plot area.
     * - Returns `null` inside the right price axis (`touchX > plotW`) or bottom time axis (`touchY > usableH`).
     * - Returns `null` in empty space beyond [EMPTY_RIGHT_SNAP_MARGIN_BARS] past the latest/oldest bar.
     */
    fun mapTouchToCandleIndex(
        touchX: Float,
        touchY: Float,
        plotW: Float,
        usableH: Float,
        barWidthPx: Float,
        scrollRightOffsetBars: Float,
        candleCount: Int,
        emptyMarginBars: Float = EMPTY_RIGHT_SNAP_MARGIN_BARS
    ): Int? {
        if (candleCount <= 0 || plotW <= 0f || usableH <= 0f || barWidthPx <= 0f) return null
        if (touchX < 0f || touchX > plotW || touchY < 0f || touchY > usableH) return null

        val rightSlot = (candleCount - 1) + scrollRightOffsetBars
        val rawIdx = rightSlot - ((plotW - touchX) / barWidthPx)
        val maxIdx = candleCount - 1
        if (rawIdx > maxIdx + emptyMarginBars || rawIdx < -emptyMarginBars) return null
        return rawIdx.roundToInt().coerceIn(0, maxIdx)
    }

    /**
     * Computes crosshair Y price:
     * - Outside the main price pane (Volume / RAVV / TSI / RIT sub-panes): snaps to candle close.
     * - Inside the main price pane: free-floating Y price by default, or nearest OHLC when [magnetEnabled].
     */
    fun resolveCrosshairPrice(
        touchY: Float,
        mainTop: Float,
        mainH: Float,
        minP: Double,
        maxP: Double,
        candle: OhlcvCandle?,
        magnetEnabled: Boolean
    ): Double? {
        if (maxP <= minP || mainH <= 0f) return candle?.close?.takeIf { it.isFinite() && it > 0.0 }
        val inMainPane = touchY in mainTop..(mainTop + mainH)
        if (!inMainPane) {
            return candle?.close?.takeIf { it.isFinite() && it > 0.0 }
        }
        val freePrice = maxP - (((touchY - mainTop) / mainH).toDouble() * (maxP - minP))
        if (!freePrice.isFinite() || freePrice <= 0.0) return candle?.close?.takeIf { it.isFinite() && it > 0.0 }
        if (!magnetEnabled || candle == null) return freePrice

        val candidates = doubleArrayOf(candle.open, candle.high, candle.low, candle.close)
        var best = freePrice
        var bestDist = Double.MAX_VALUE
        for (c in candidates) {
            if (!c.isFinite() || c <= 0.0) continue
            val d = abs(c - freePrice)
            if (d < bestDist) {
                bestDist = d
                best = c
            }
        }
        return best
    }

    /**
     * Computes clipped screen X bounds for a `RangeSelection`, returning `null` when both endpoints
     * lie off-screen on the same side (prevents drawing a stuck 2px vertical sliver at 0f or plotW).
     */
    fun computeRangeVisibleBounds(
        candles: List<OhlcvCandle>,
        startTimestampMs: Long,
        endTimestampMs: Long,
        plotW: Float,
        xForIndex: (Int) -> Float
    ): Pair<Float, Float>? {
        if (candles.isEmpty() || plotW <= 0f) return null
        val sIdx = candles.indexOfFirst { it.openTimeMs >= startTimestampMs }
        val eIdx = candles.indexOfLast { it.openTimeMs <= endTimestampMs }
        if (sIdx < 0 || eIdx < sIdx) return null
        val rawX1 = xForIndex(sIdx)
        val rawX2 = xForIndex(eIdx)
        if (max(rawX1, rawX2) < 0f || min(rawX1, rawX2) > plotW) return null
        return rawX1.coerceIn(0f, plotW) to rawX2.coerceIn(0f, plotW)
    }

    fun computeBarMetrics(candle: OhlcvCandle): BarReadoutMetrics {
        val changePct = if (candle.open.isFinite() && candle.open > 0.0 && candle.close.isFinite()) {
            ((candle.close - candle.open) / candle.open) * 100.0
        } else null
        val tb = candle.takerBuyBaseVolume?.takeIf { it.isFinite() && it >= 0.0 }
        val takerBuyPct = if (tb != null && candle.volume.isFinite() && candle.volume > 0.0) {
            ((tb / candle.volume) * 100.0).coerceIn(0.0, 100.0)
        } else null
        val netDelta = if (tb != null && candle.volume.isFinite() && candle.volume >= 0.0) {
            (2.0 * tb) - candle.volume
        } else null
        return BarReadoutMetrics(changePct = changePct, takerBuyPct = takerBuyPct, netDelta = netDelta)
    }

    fun shouldShowClearButton(
        hasSelection: Boolean,
        hasPendingRange: Boolean,
        hasCrosshair: Boolean
    ): Boolean = hasSelection || hasPendingRange || hasCrosshair

    fun formatVolumeCompact(volume: Double): String {
        if (!volume.isFinite()) return "--"
        val a = abs(volume)
        return when {
            a >= 1_000_000_000.0 -> String.format(Locale.US, "%.2fB", volume / 1_000_000_000.0)
            a >= 1_000_000.0 -> String.format(Locale.US, "%.2fM", volume / 1_000_000.0)
            a >= 1_000.0 -> String.format(Locale.US, "%.1fK", volume / 1_000.0)
            a >= 10.0 -> String.format(Locale.US, "%.1f", volume)
            else -> String.format(Locale.US, "%.2f", volume)
        }
    }
}
