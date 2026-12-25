package com.siam.dmiatrl2.core.chart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CrosshairAndChartMathTest {

    private fun bar(
        openTimeMs: Long,
        open: Double = 100.0,
        high: Double = 110.0,
        low: Double = 95.0,
        close: Double = 105.0,
        volume: Double = 200.0,
        isClosed: Boolean = true,
        takerBuyBaseVolume: Double? = null
    ) = OhlcvCandle(
        openTimeMs = openTimeMs,
        closeTimeMs = openTimeMs + 59_999L,
        open = open,
        high = high,
        low = low,
        close = close,
        volume = volume,
        isClosed = isClosed,
        takerBuyBaseVolume = takerBuyBaseVolume
    )

    @Test
    fun resolveCandleIndex_staysPinnedAcrossPrependAndLiveAppend() {
        val t0 = 1_735_200_000_000L
        val step = 60_000L
        val initial = (0 until 5).map { bar(t0 + it * step, close = 100.0 + it) }
        val pinnedTs = initial[2].openTimeMs

        assertEquals(2, ChartCrosshairMath.resolveCandleIndex(initial, pinnedTs))

        // Simulate loadOlderHistory() prepending 3 earlier bars
        val prepended = (1..3).map { bar(t0 - it * step) }.reversed()
        val afterPrepend = prepended + initial
        assertEquals(5, ChartCrosshairMath.resolveCandleIndex(afterPrepend, pinnedTs))
        assertEquals(pinnedTs, afterPrepend[5].openTimeMs)

        // Simulate live WebSocket appending a new forming bar at the right tail
        val afterAppend = afterPrepend + bar(t0 + 5 * step, isClosed = false)
        assertEquals(5, ChartCrosshairMath.resolveCandleIndex(afterAppend, pinnedTs))

        // Missing timestamp returns null cleanly
        assertNull(ChartCrosshairMath.resolveCandleIndex(afterAppend, t0 + 99 * step))
        assertNull(ChartCrosshairMath.resolveCandleIndex(afterAppend, null))
        assertNull(ChartCrosshairMath.resolveCandleIndex(emptyList(), pinnedTs))
    }

    @Test
    fun clearButtonVisibility_showsInPureBrowseModeWhenCrosshairActive() {
        assertFalse(ChartCrosshairMath.shouldShowClearButton(hasSelection = false, hasPendingRange = false, hasCrosshair = false))
        assertTrue(ChartCrosshairMath.shouldShowClearButton(hasSelection = false, hasPendingRange = false, hasCrosshair = true))
        assertTrue(ChartCrosshairMath.shouldShowClearButton(hasSelection = true, hasPendingRange = false, hasCrosshair = false))
        assertTrue(ChartCrosshairMath.shouldShowClearButton(hasSelection = false, hasPendingRange = true, hasCrosshair = false))
    }

    @Test
    fun mapTouchToCandleIndex_ignoresAxesAndFarEmptySpace() {
        val plotW = 300f
        val usableH = 500f
        val barW = 10f
        // Rightmost bar (idx=9) is at x = 300 - 2*10 = 280; empty right space covers x > 285
        assertNull(
            ChartCrosshairMath.mapTouchToCandleIndex(
                touchX = 310f, touchY = 100f, plotW = plotW, usableH = usableH,
                barWidthPx = barW, scrollRightOffsetBars = 2f, candleCount = 10
            )
        )
        assertNull(
            ChartCrosshairMath.mapTouchToCandleIndex(
                touchX = 200f, touchY = 510f, plotW = plotW, usableH = usableH,
                barWidthPx = barW, scrollRightOffsetBars = 2f, candleCount = 10
            )
        )
        // Far right of latest candle (> 0.5 bar past idx=9 -> x > 285)
        assertNull(
            ChartCrosshairMath.mapTouchToCandleIndex(
                touchX = 295f, touchY = 100f, plotW = plotW, usableH = usableH,
                barWidthPx = barW, scrollRightOffsetBars = 2f, candleCount = 10
            )
        )
        // Within half-bar margin of latest candle (x = 284 -> rawIdx = 9.4)
        assertEquals(
            9,
            ChartCrosshairMath.mapTouchToCandleIndex(
                touchX = 284f, touchY = 100f, plotW = plotW, usableH = usableH,
                barWidthPx = barW, scrollRightOffsetBars = 2f, candleCount = 10
            )
        )
        // Center of candle idx=5 -> x = 300 - (11 - 5)*10 = 240
        assertEquals(
            5,
            ChartCrosshairMath.mapTouchToCandleIndex(
                touchX = 240f, touchY = 420f, plotW = plotW, usableH = usableH,
                barWidthPx = barW, scrollRightOffsetBars = 2f, candleCount = 10
            )
        )
    }

    @Test
    fun resolveCrosshairPrice_supportsFreeMagnetAndSubPaneCloseSnap() {
        val c = bar(1_000L, open = 100.0, high = 120.0, low = 90.0, close = 110.0)
        // Free-floating Y at midpoint (touchY=50 of 0..100, range 80..130) -> 105.0
        val free = ChartCrosshairMath.resolveCrosshairPrice(
            touchY = 50f, mainTop = 0f, mainH = 100f,
            minP = 80.0, maxP = 130.0, candle = c, magnetEnabled = false
        )
        assertNotNull(free)
        assertEquals(105.0, free!!, 1e-6)

        // Magnet enabled near high (120.0): touchY=22 -> free=119.0 -> snaps to 120.0
        val magnet = ChartCrosshairMath.resolveCrosshairPrice(
            touchY = 22f, mainTop = 0f, mainH = 100f,
            minP = 80.0, maxP = 130.0, candle = c, magnetEnabled = true
        )
        assertEquals(120.0, magnet!!, 1e-6)

        // Inside sub-pane (touchY=180 > mainH=100) -> always snaps to candle close (110.0)
        val subPane = ChartCrosshairMath.resolveCrosshairPrice(
            touchY = 180f, mainTop = 0f, mainH = 100f,
            minP = 80.0, maxP = 130.0, candle = c, magnetEnabled = false
        )
        assertEquals(110.0, subPane!!, 1e-6)
    }

    @Test
    fun computeRangeVisibleBounds_cullsOffScreenSameSideRanges() {
        val t0 = 1_735_200_000_000L
        val step = 60_000L
        val candles = (0 until 10).map { bar(t0 + it * step) }

        // Both endpoints off-screen left (< 0f) -> null (no stuck sliver at 0f)
        assertNull(
            ChartCrosshairMath.computeRangeVisibleBounds(
                candles = candles, startTimestampMs = t0 + 1 * step, endTimestampMs = t0 + 3 * step,
                plotW = 300f, xForIndex = { i -> -100f + i * 10f }
            )
        )
        // Both endpoints off-screen right (> plotW) -> null (no stuck sliver at plotW)
        assertNull(
            ChartCrosshairMath.computeRangeVisibleBounds(
                candles = candles, startTimestampMs = t0 + 6 * step, endTimestampMs = t0 + 8 * step,
                plotW = 300f, xForIndex = { i -> 260f + i * 10f }
            )
        )
        // Spanning viewport -> clamped cleanly to 0f..plotW
        assertEquals(
            0f to 300f,
            ChartCrosshairMath.computeRangeVisibleBounds(
                candles = candles, startTimestampMs = t0, endTimestampMs = t0 + 9 * step,
                plotW = 300f, xForIndex = { i -> -50f + i * 60f }
            )
        )
    }

    @Test
    fun computeBarMetrics_preservesMissingTakerBuyHonesty() {
        val missing = bar(1_000L, open = 100.0, close = 102.0, volume = 500.0, takerBuyBaseVolume = null)
        val mMissing = ChartCrosshairMath.computeBarMetrics(missing)
        assertEquals(2.0, mMissing.changePct!!, 1e-6)
        assertNull(mMissing.takerBuyPct)
        assertNull(mMissing.netDelta)

        val present = bar(1_000L, open = 100.0, close = 98.0, volume = 400.0, takerBuyBaseVolume = 150.0)
        val mPresent = ChartCrosshairMath.computeBarMetrics(present)
        assertEquals(-2.0, mPresent.changePct!!, 1e-6)
        assertEquals(37.5, mPresent.takerBuyPct!!, 1e-6)
        assertEquals(-100.0, mPresent.netDelta!!, 1e-6)

        assertEquals("1.5K", ChartCrosshairMath.formatVolumeCompact(1_500.0))
        assertEquals("2.40M", ChartCrosshairMath.formatVolumeCompact(2_400_000.0))
    }
}
