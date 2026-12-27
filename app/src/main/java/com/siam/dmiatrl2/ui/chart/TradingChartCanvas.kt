package com.siam.dmiatrl2.ui.chart

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.siam.dmiatrl2.core.chart.ChartCrosshairMath
import com.siam.dmiatrl2.core.chart.ChartSelection
import com.siam.dmiatrl2.core.chart.OhlcvCandle
import com.siam.dmiatrl2.core.chart.indicators.RavvBarOutput
import com.siam.dmiatrl2.core.chart.indicators.RavvCandleColor
import com.siam.dmiatrl2.core.chart.indicators.RavvLabelKind
import com.siam.dmiatrl2.core.chart.indicators.RavvSeriesResult
import com.siam.dmiatrl2.core.chart.indicators.RavvSettings
import com.siam.dmiatrl2.core.chart.indicators.RawIntensitySeriesResult
import com.siam.dmiatrl2.core.chart.indicators.RawIntensitySettings
import com.siam.dmiatrl2.core.chart.indicators.TsiSeriesResult
import com.siam.dmiatrl2.core.chart.indicators.TsiSettings
import com.siam.dmiatrl2.core.chart.indicators.parseColorHexToArgb
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

private object ChartColors {
    val Bg = Color(0xFF0D1117)
    val Grid = Color(0x1894A3B8)
    val AxisText = Color(0xFF9BA6B2)
    val Divider = Color(0xFF212A36)
    val Bull = Color(0xFF16C784)
    val Bear = Color(0xFFEA3943)
    val VolBull = Color(0x6616C784)
    val VolBear = Color(0x66EA3943)
    val Cyan = Color(0xFF00E6FF)
    val GrayLowAdx = Color(0x88787B86)
    val CrosshairLine = Color(0xCC94A3B8)
    val CrosshairPillBg = Color(0xFF334155)
    val CrosshairPillText = Color(0xFFFFFFFF)
    val Selection = Color(0xFF38BDF8)
    val RangeFill = Color(0x2238BDF8)
    val PendingAmber = Color(0xFFF59E0B)
}

private const val CROSSHAIR_LONG_PRESS_MS = 200L

/**
 * Pure Jetpack Compose DPR-scaled multi-pane Canvas trading chart.
 * Supports smooth horizontal pan, pinch-to-zoom, left-edge load-more pagination,
 * TradingView-style crosshair scrubbing (long-press + drag, tap toggle, axis pills,
 * free-Y / OHLC magnet), CANDLE/PRICE_LEVEL/RANGE selection, and independent
 * RAVV/TSI/RIT overlays.
 */
@Composable
fun TradingChartCanvas(
    candles: List<OhlcvCandle>,
    pricePrecision: Int,
    toolMode: ChartToolMode,
    crosshairOpenTimeMs: Long?,
    crosshairPrice: Double?,
    crosshairMagnetEnabled: Boolean,
    selection: ChartSelection?,
    pendingRangeStart: Pair<Long, Double>?,
    ravvSeries: RavvSeriesResult?,
    tsiSeries: TsiSeriesResult?,
    ritSeries: RawIntensitySeriesResult?,
    showRavv: Boolean,
    showTsi: Boolean,
    showRit: Boolean,
    ravvSettings: RavvSettings = RavvSettings(),
    tsiSettings: TsiSettings = TsiSettings(),
    ritSettings: RawIntensitySettings = RawIntensitySettings(),
    onCandleTap: (Int) -> Unit,
    onPriceLevelTap: (Double, Int?) -> Unit,
    onCrosshairChanged: (Long?, Double?) -> Unit,
    onRequestOlderHistory: () -> Unit,
    returnToLatestToken: Int = 0,
    countdownText: String? = null,
    onScrolledAwayChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val priceAxisW = with(density) { 64.dp.toPx() }
    val timeAxisH = with(density) { 20.dp.toPx() }
    val crosshairStrokePx = with(density) { 1.dp.toPx() }
    val crosshairDashPx = with(density) { 4.dp.toPx() }
    val crosshairEffect = remember(crosshairDashPx) {
        PathEffect.dashPathEffect(floatArrayOf(crosshairDashPx, crosshairDashPx))
    }
    val pillPadH = with(density) { 4.dp.toPx() }
    val pillPadV = with(density) { 2.dp.toPx() }
    val minBarPx = with(density) { 2.dp.toPx() }
    val maxBarPx = with(density) { 28.dp.toPx() }

    var barWidthPx by remember { mutableFloatStateOf(with(density) { 7.dp.toPx() }) }
    var scrollRightOffsetBars by remember { mutableFloatStateOf(2f) } // bars of right padding

    LaunchedEffect(returnToLatestToken) {
        if (returnToLatestToken > 0) {
            scrollRightOffsetBars = 2f
            onScrolledAwayChanged(false)
        }
    }

    // Clamp scroll offset safely when switching to a smaller series
    LaunchedEffect(candles.size) {
        if (candles.isNotEmpty() && -scrollRightOffsetBars > candles.size) {
            scrollRightOffsetBars = 2f
            onScrolledAwayChanged(false)
        }
    }

    val curCandles by rememberUpdatedState(candles)
    val curToolMode by rememberUpdatedState(toolMode)
    val curCrosshairTs by rememberUpdatedState(crosshairOpenTimeMs)
    val curMagnet by rememberUpdatedState(crosshairMagnetEnabled)
    val curOnCandleTap by rememberUpdatedState(onCandleTap)
    val curOnPriceTap by rememberUpdatedState(onPriceLevelTap)
    val curOnCrosshair by rememberUpdatedState(onCrosshairChanged)
    val curOnOlder by rememberUpdatedState(onRequestOlderHistory)
    val curOnScrolledAway by rememberUpdatedState(onScrolledAwayChanged)

    // Latest layout metrics shared cleanly with gesture handler: [minP, maxP, mainTop, mainH, usableH]
    val layoutMetrics = remember { doubleArrayOf(0.0, 1.0, 0.0, 100.0, 100.0) }

    val axisStyle = remember {
        TextStyle(color = ChartColors.AxisText, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
    }
    val labelStyle = remember {
        TextStyle(color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold)
    }
    val pillStyle = remember {
        TextStyle(
            color = ChartColors.CrosshairPillText,
            fontSize = 8.5.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace
        )
    }
    val timeFmt = remember {
        SimpleDateFormat("MM-dd HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    }
    val reusableDate = remember { Date() }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val listAtDown = curCandles
                    if (listAtDown.isEmpty()) return@awaitEachGesture

                    val touchSlop = viewConfiguration.touchSlop
                    val plotW = (size.width - priceAxisW).coerceAtLeast(10f)
                    val usableH = layoutMetrics[4].toFloat().coerceAtLeast(60f)
                    val mainTop = layoutMetrics[2].toFloat()
                    val mainH = layoutMetrics[3].toFloat().coerceAtLeast(10f)

                    fun emitCrosshairAt(pos: Offset) {
                        val list = curCandles
                        val idx = ChartCrosshairMath.mapTouchToCandleIndex(
                            touchX = pos.x,
                            touchY = pos.y,
                            plotW = plotW,
                            usableH = usableH,
                            barWidthPx = barWidthPx,
                            scrollRightOffsetBars = scrollRightOffsetBars,
                            candleCount = list.size
                        ) ?: return
                        val c = list[idx]
                        val price = ChartCrosshairMath.resolveCrosshairPrice(
                            touchY = pos.y,
                            mainTop = mainTop,
                            mainH = mainH,
                            minP = layoutMetrics[0],
                            maxP = layoutMetrics[1],
                            candle = c,
                            magnetEnabled = curMagnet
                        )
                        curOnCrosshair(c.openTimeMs, price)
                    }

                    // Helper: apply pan/zoom deltas from current event
                    fun handleTransform(panX: Float, zoom: Float) {
                        val list = curCandles
                        if (list.isEmpty()) return
                        val newBw = (barWidthPx * zoom).coerceIn(minBarPx, maxBarPx)
                        barWidthPx = newBw
                        val deltaBars = panX / newBw
                        val minOffset = -(list.size - 5).coerceAtLeast(2).toFloat()
                        scrollRightOffsetBars = (scrollRightOffsetBars - deltaBars).coerceIn(minOffset, 20f)
                        curOnScrolledAway(scrollRightOffsetBars < -2.5f)
                        val visibleCount = (plotW / newBw).toInt()
                        val firstIdx = (list.size - 1 + scrollRightOffsetBars).toInt() - visibleCount
                        if (firstIdx <= 12) curOnOlder()
                    }

                    var isScrubbing = false
                    var isTransforming = false
                    var lastPos = down.position

                    // Phase 1: wait up to 200ms for tap release, drag past slop, pinch, or long-press activation
                    val phase1Result = withTimeoutOrNull(CROSSHAIR_LONG_PRESS_MS) {
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) {
                                return@withTimeoutOrNull "TAP"
                            }
                            if (pressed.size >= 2) {
                                isTransforming = true
                                return@withTimeoutOrNull "TRANSFORM"
                            }
                            val change = pressed.first()
                            lastPos = change.position
                            val dist = (change.position - down.position).getDistance()
                            if (dist > touchSlop) {
                                isTransforming = true
                                val pan = event.calculatePan()
                                val zoom = event.calculateZoom()
                                handleTransform(pan.x, zoom)
                                if (change.positionChanged()) change.consume()
                                return@withTimeoutOrNull "TRANSFORM"
                            }
                        }
                    }

                    if (phase1Result == "TAP") {
                        // Single tap dispatch (ignores right price axis, bottom time axis, and far-right empty space)
                        val list = curCandles
                        val tappedIdx = ChartCrosshairMath.mapTouchToCandleIndex(
                            touchX = down.position.x,
                            touchY = down.position.y,
                            plotW = plotW,
                            usableH = usableH,
                            barWidthPx = barWidthPx,
                            scrollRightOffsetBars = scrollRightOffsetBars,
                            candleCount = list.size
                        )
                        val minP = layoutMetrics[0]
                        val maxP = layoutMetrics[1]
                        if (curToolMode == ChartToolMode.PRICE_LEVEL) {
                            if (down.position.x in 0f..plotW && down.position.y in mainTop..(mainTop + mainH) && maxP > minP) {
                                val price = maxP - (((down.position.y - mainTop) / mainH) * (maxP - minP))
                                curOnPriceTap(price, tappedIdx)
                            }
                        } else if (curToolMode == ChartToolMode.BROWSE) {
                            if (tappedIdx != null) {
                                val c = list[tappedIdx]
                                if (curCrosshairTs == c.openTimeMs) {
                                    // Tapping the same already-locked candle dismisses the crosshair cleanly
                                    curOnCrosshair(null, null)
                                } else {
                                    emitCrosshairAt(down.position)
                                }
                            }
                        } else if (tappedIdx != null) {
                            curOnCandleTap(tappedIdx)
                        }
                        return@awaitEachGesture
                    }

                    // Timeout expired while finger still held down inside plot -> activate crosshair scrub in BROWSE mode
                    if (phase1Result == null && curToolMode == ChartToolMode.BROWSE &&
                        down.position.x in 0f..plotW && down.position.y in 0f..usableH
                    ) {
                        isScrubbing = true
                        emitCrosshairAt(lastPos)
                    } else if (phase1Result == null) {
                        isTransforming = true
                    }

                    // Phase 2: continue scrubbing OR pan/zoom until all pointers lift
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break

                        if (isScrubbing) {
                            // If a second finger joins during scrub, smoothly switch to pinch-zoom
                            if (pressed.size >= 2) {
                                isScrubbing = false
                                isTransforming = true
                            } else {
                                val change = pressed.first()
                                lastPos = change.position
                                emitCrosshairAt(lastPos)
                                if (change.positionChanged()) change.consume()
                            }
                        }
                        if (isTransforming) {
                            val zoom = if (event.calculateCentroidSize(useCurrent = false) > 0f) {
                                event.calculateZoom()
                            } else 1f
                            val pan = event.calculatePan()
                            handleTransform(pan.x, zoom)
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    }
                }
            }
    ) {
        drawRect(ChartColors.Bg)
        if (candles.isEmpty()) {
            val res = textMeasurer.measure("Loading OHLCV candles…", axisStyle)
            drawText(res, topLeft = Offset((size.width - res.size.width) / 2f, size.height / 2f))
            return@Canvas
        }

        val totalW = size.width
        val totalH = size.height
        val plotW = (totalW - priceAxisW).coerceAtLeast(10f)
        val usableH = (totalH - timeAxisH).coerceAtLeast(60f)

        val extraPanes = (if (showTsi) 1 else 0) + (if (showRit) 1 else 0)
        val mainFrac = when (extraPanes) {
            0 -> 0.80f
            1 -> 0.62f
            else -> 0.48f
        }
        val volFrac = 0.14f
        val subFrac = if (extraPanes > 0) (1f - mainFrac - volFrac) / extraPanes else 0f

        val mainTop = 0f
        val mainH = usableH * mainFrac
        val volTop = mainTop + mainH
        val volH = usableH * volFrac
        var curSubTop = volTop + volH

        val rightSlot = candles.size - 1 + scrollRightOffsetBars
        val visibleBars = (plotW / barWidthPx).coerceAtLeast(1f)
        val firstVisibleIdx = max(0, floor(rightSlot - visibleBars).toInt() - 1)
        val lastVisibleIdx = min(candles.lastIndex, ceil(rightSlot).toInt() + 1)

        fun xForIndex(i: Int): Float = plotW - (rightSlot - i) * barWidthPx

        // Compute Y scale across visible candles & visible RAVV bands
        var minP = Double.MAX_VALUE
        var maxP = -Double.MAX_VALUE
        var maxVol = 0.0
        for (i in firstVisibleIdx..lastVisibleIdx) {
            val c = candles[i]
            if (c.low < minP) minP = c.low
            if (c.high > maxP) maxP = c.high
            if (c.volume > maxVol) maxVol = c.volume
            if (showRavv && ravvSeries != null && i < ravvSeries.bars.size) {
                val rb = ravvSeries.bars[i]
                rb.upper2?.let { if (it > maxP) maxP = it }
                rb.lower2?.let { if (it < minP) minP = it }
            }
        }
        if (minP == Double.MAX_VALUE || maxP <= minP) {
            minP = candles.last().low * 0.99
            maxP = candles.last().high * 1.01
        }
        val padP = (maxP - minP) * 0.08
        minP -= padP
        maxP += padP
        layoutMetrics[0] = minP
        layoutMetrics[1] = maxP
        layoutMetrics[2] = mainTop.toDouble()
        layoutMetrics[3] = mainH.toDouble()
        layoutMetrics[4] = usableH.toDouble()

        fun yForPrice(p: Double): Float = mainTop + (((maxP - p) / (maxP - minP)) * mainH).toFloat()

        // Main grid lines & right price labels
        for (step in 0..4) {
            val frac = step / 4.0
            val p = maxP - frac * (maxP - minP)
            val y = mainTop + (frac * mainH).toFloat()
            drawLine(ChartColors.Grid, Offset(0f, y), Offset(plotW, y), strokeWidth = 1f)
            val txt = formatPriceShort(p, pricePrecision)
            val res = textMeasurer.measure(txt, axisStyle)
            drawText(res, topLeft = Offset(plotW + 4f, (y - res.size.height / 2f).coerceIn(0f, mainH - res.size.height)))
        }

        // Clip ALL main-pane drawings strictly inside main pane
        clipRect(left = 0f, top = mainTop, right = plotW, bottom = mainTop + mainH) {
            // Range selection shaded box — culled cleanly when both endpoints fall off-screen on the same side
            if (selection is ChartSelection.RangeSelection) {
                val bounds = ChartCrosshairMath.computeRangeVisibleBounds(
                    candles = candles,
                    startTimestampMs = selection.startTimestampMs,
                    endTimestampMs = selection.endTimestampMs,
                    plotW = plotW,
                    xForIndex = ::xForIndex
                )
                if (bounds != null) {
                    val (x1, x2) = bounds
                    drawRect(ChartColors.RangeFill, Offset(x1, mainTop), Size((x2 - x1).coerceAtLeast(2f), mainH))
                    if (x1 > 0f) drawLine(ChartColors.Selection, Offset(x1, mainTop), Offset(x1, mainH), strokeWidth = 2f)
                    if (x2 < plotW) drawLine(ChartColors.Selection, Offset(x2, mainTop), Offset(x2, mainH), strokeWidth = 2f)
                }
            }
            if (pendingRangeStart != null) {
                val pIdx = ChartCrosshairMath.resolveCandleIndex(candles, pendingRangeStart.first)
                if (pIdx != null) {
                    val x = xForIndex(pIdx)
                    if (x in 0f..plotW) {
                        drawLine(
                            ChartColors.PendingAmber,
                            Offset(x, mainTop),
                            Offset(x, mainH),
                            strokeWidth = 2f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))
                        )
                    }
                }
            }

            // RAVV V1.2 clouds & lines
            if (showRavv && ravvSeries != null && ravvSeries.bars.isNotEmpty()) {
                val safeLast = minOf(lastVisibleIdx, ravvSeries.bars.lastIndex)
                if (safeLast >= firstVisibleIdx) {
                    drawRavvOverlay(ravvSeries.bars, firstVisibleIdx, safeLast, ravvSettings, ::xForIndex, ::yForPrice, textMeasurer, labelStyle)
                }
            }

            // Candlesticks
            val bodyW = (barWidthPx * 0.68f).coerceAtLeast(2f)
            for (i in firstVisibleIdx..lastVisibleIdx) {
                val c = candles[i]
                val x = xForIndex(i)
                val isBull = c.close >= c.open
                val ravvColor = if (showRavv && ravvSettings.showCandleColors && ravvSeries != null && i < ravvSeries.bars.size) {
                    ravvSeries.bars[i].candleColor
                } else null
                val col = when (ravvColor) {
                    RavvCandleColor.HIGH_ADX_CYAN -> ChartColors.Cyan
                    RavvCandleColor.LOW_ADX_GRAY -> ChartColors.GrayLowAdx
                    null -> if (isBull) ChartColors.Bull else ChartColors.Bear
                }
                drawLine(col, Offset(x, yForPrice(c.high)), Offset(x, yForPrice(c.low)), strokeWidth = 1.5f)
                val yTop = min(yForPrice(c.open), yForPrice(c.close))
                val yBot = max(yForPrice(c.open), yForPrice(c.close))
                drawRect(col, Offset(x - bodyW / 2f, yTop), Size(bodyW, max(2f, yBot - yTop)))

                if (selection is ChartSelection.CandleSelection && selection.openTimeMs == c.openTimeMs) {
                    drawRect(
                        color = ChartColors.Selection,
                        topLeft = Offset(x - barWidthPx / 2f, mainTop),
                        size = Size(barWidthPx, mainH),
                        style = Stroke(width = 2f)
                    )
                }
            }

            // Price Level Selection line (horizontal anchor — NOT telemetry)
            if (selection is ChartSelection.PriceLevelSelection && selection.price in minP..maxP) {
                val y = yForPrice(selection.price)
                drawLine(
                    ChartColors.Selection,
                    Offset(0f, y),
                    Offset(plotW, y),
                    strokeWidth = 2.5f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 6f))
                )
                val badge = textMeasurer.measure("LINE ${formatPriceShort(selection.price, pricePrecision)}", labelStyle)
                drawRect(ChartColors.Selection, Offset(6f, (y - badge.size.height - 4f).coerceAtLeast(2f)), Size(badge.size.width + 8f, badge.size.height + 4f))
                drawText(badge, topLeft = Offset(10f, (y - badge.size.height - 2f).coerceAtLeast(4f)))
            }
        }

        // Volume histogram sub-pane
        clipRect(left = 0f, top = volTop, right = plotW, bottom = volTop + volH) {
            val bodyW = (barWidthPx * 0.68f).coerceAtLeast(2f)
            for (i in firstVisibleIdx..lastVisibleIdx) {
                val c = candles[i]
                val x = xForIndex(i)
                val isBull = c.close >= c.open
                if (maxVol > 0.0) {
                    val vh = ((c.volume / maxVol) * (volH - 10f)).toFloat().coerceAtLeast(1f)
                    drawRect(
                        color = if (isBull) ChartColors.VolBull else ChartColors.VolBear,
                        topLeft = Offset(x - bodyW / 2f, volTop + volH - vh - 2f),
                        size = Size(bodyW, vh)
                    )
                }
            }
        }

        // Live Last-Price Horizontal Line + Right-Edge Price/Countdown Pill
        val trailing = candles.lastOrNull()
        if (trailing != null && trailing.close in minP..maxP) {
            val lpY = yForPrice(trailing.close).coerceIn(mainTop, mainTop + mainH)
            val lpColor = if (trailing.close >= trailing.open) ChartColors.Bull else ChartColors.Bear
            drawLine(
                color = lpColor.copy(alpha = 0.85f),
                start = Offset(0f, lpY),
                end = Offset(plotW, lpY),
                strokeWidth = crosshairStrokePx,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(crosshairDashPx * 1.3f, crosshairDashPx))
            )
            val priceRes = textMeasurer.measure(formatPriceShort(trailing.close, pricePrecision), labelStyle)
            val cdRes = countdownText?.takeIf { !trailing.isClosed && it.isNotBlank() }?.let {
                textMeasurer.measure(it, labelStyle)
            }
            val pillH = priceRes.size.height + (cdRes?.size?.height ?: 0) + 6f
            val pillTop = (lpY - pillH / 2f).coerceIn(mainTop, (mainTop + mainH - pillH).coerceAtLeast(mainTop))
            drawRect(
                color = lpColor,
                topLeft = Offset(plotW + 1f, pillTop),
                size = Size(priceAxisW - 2f, pillH)
            )
            drawText(priceRes, topLeft = Offset(plotW + 4f, pillTop + 3f))
            if (cdRes != null) {
                drawText(cdRes, topLeft = Offset(plotW + 4f, pillTop + 3f + priceRes.size.height))
            }
        }

        // Divider between main & volume
        drawLine(ChartColors.Divider, Offset(0f, volTop), Offset(totalW, volTop), strokeWidth = 1f)
        drawText(textMeasurer.measure("VOL", axisStyle), topLeft = Offset(6f, volTop + 2f))

        // TSI Sub-pane
        if (showTsi) {
            val tsiH = usableH * subFrac
            clipRect(left = 0f, top = curSubTop, right = totalW, bottom = curSubTop + tsiH) {
                drawTsiPane(tsiSeries, tsiSettings, firstVisibleIdx, lastVisibleIdx, curSubTop, tsiH, plotW, ::xForIndex, textMeasurer, axisStyle)
            }
            curSubTop += tsiH
        }

        // RIT (VALT Style) Sub-pane
        if (showRit) {
            val ritH = usableH * subFrac
            clipRect(left = 0f, top = curSubTop, right = totalW, bottom = curSubTop + ritH) {
                drawRitPane(ritSeries, ritSettings, firstVisibleIdx, lastVisibleIdx, curSubTop, ritH, plotW, ::xForIndex, textMeasurer, axisStyle)
            }
        }

        // Time axis baseline & labels (drawn BEFORE crosshair timestamp pill so pill sits crisply on top)
        drawLine(ChartColors.Divider, Offset(0f, usableH), Offset(totalW, usableH), strokeWidth = 1f)
        val stride = max(1, (visibleBars / 4f).toInt())
        var idx = firstVisibleIdx
        while (idx <= lastVisibleIdx) {
            val x = xForIndex(idx)
            if (x in 24f..(plotW - 40f)) {
                reusableDate.time = candles[idx].openTimeMs
                val lbl = timeFmt.format(reusableDate)
                val res = textMeasurer.measure(lbl, axisStyle)
                drawText(res, topLeft = Offset(x - res.size.width / 2f, usableH + 4f))
            }
            idx += stride
        }

        // Crosshair vertical & horizontal dashed lines + right-axis price pill + bottom-axis UTC pill
        val chIdx = ChartCrosshairMath.resolveCandleIndex(candles, crosshairOpenTimeMs)
        if (chIdx != null) {
            val cx = xForIndex(chIdx)
            val chCandle = candles[chIdx]
            val chP = crosshairPrice?.takeIf { it.isFinite() && it > 0.0 } ?: chCandle.close

            // Vertical line strictly clipped to 0f..plotW across all panes
            clipRect(left = 0f, top = 0f, right = plotW, bottom = usableH) {
                drawLine(
                    color = ChartColors.CrosshairLine,
                    start = Offset(cx, 0f),
                    end = Offset(cx, usableH),
                    strokeWidth = crosshairStrokePx,
                    pathEffect = crosshairEffect
                )
            }

            // Horizontal line strictly clipped to main price pane
            if (chP in minP..maxP) {
                val cy = yForPrice(chP)
                clipRect(left = 0f, top = mainTop, right = plotW, bottom = mainTop + mainH) {
                    drawLine(
                        color = ChartColors.CrosshairLine,
                        start = Offset(0f, cy),
                        end = Offset(plotW, cy),
                        strokeWidth = crosshairStrokePx,
                        pathEffect = crosshairEffect
                    )
                }
                // Right-axis price pill (distinct neutral slate bg, clamped inside main pane)
                val pRes = textMeasurer.measure(formatPriceShort(chP, pricePrecision), pillStyle)
                val pillH = pRes.size.height + pillPadV * 2f
                val pillTop = (cy - pillH / 2f).coerceIn(mainTop, (mainTop + mainH - pillH).coerceAtLeast(mainTop))
                drawRect(
                    color = ChartColors.CrosshairPillBg,
                    topLeft = Offset(plotW + 1f, pillTop),
                    size = Size(priceAxisW - 2f, pillH)
                )
                drawText(pRes, topLeft = Offset(plotW + pillPadH, pillTop + pillPadV))
            }

            // Bottom-axis UTC timestamp pill (shown only while vertical line is inside plotW)
            if (cx in 0f..plotW) {
                reusableDate.time = chCandle.openTimeMs
                val tRes = textMeasurer.measure(timeFmt.format(reusableDate), pillStyle)
                val tPillW = tRes.size.width + pillPadH * 2f
                val tPillH = tRes.size.height + pillPadV * 2f
                val tPillLeft = (cx - tPillW / 2f).coerceIn(0f, (plotW - tPillW).coerceAtLeast(0f))
                val tPillTop = (usableH + 1f).coerceAtMost((totalH - tPillH).coerceAtLeast(0f))
                drawRect(
                    color = ChartColors.CrosshairPillBg,
                    topLeft = Offset(tPillLeft, tPillTop),
                    size = Size(tPillW, tPillH)
                )
                drawText(tRes, topLeft = Offset(tPillLeft + pillPadH, tPillTop + pillPadV))
            }
        }
    }
}

private fun hexColor(hex: String, fallbackArgb: Long): Color =
    Color(parseColorHexToArgb(hex, fallbackArgb))

private fun DrawScope.drawRavvOverlay(
    bars: List<RavvBarOutput>,
    start: Int,
    end: Int,
    settings: RavvSettings,
    xForIndex: (Int) -> Float,
    yForPrice: (Double) -> Float,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    labelStyle: TextStyle
) {
    if (settings.showClouds) {
        val cloudUpColor = hexColor(settings.u3ColorHex, 0xFFFF0000L).copy(alpha = 0.13f)
        val cloudLoColor = hexColor(settings.l3ColorHex, 0xFF0055FFL).copy(alpha = 0.13f)
        var i = start
        while (i < end) {
            val a = bars[i]
            val b = bars[i + 1]
            if (!b.hasGapBreakBefore && a.upper1 != null && a.upper3 != null && b.upper1 != null && b.upper3 != null) {
                val p = Path().apply {
                    moveTo(xForIndex(i), yForPrice(a.upper1))
                    lineTo(xForIndex(i + 1), yForPrice(b.upper1))
                    lineTo(xForIndex(i + 1), yForPrice(b.upper3))
                    lineTo(xForIndex(i), yForPrice(a.upper3))
                    close()
                }
                drawPath(p, cloudUpColor)
            }
            if (!b.hasGapBreakBefore && a.lower1 != null && a.lower3 != null && b.lower1 != null && b.lower3 != null) {
                val p = Path().apply {
                    moveTo(xForIndex(i), yForPrice(a.lower1))
                    lineTo(xForIndex(i + 1), yForPrice(b.lower1))
                    lineTo(xForIndex(i + 1), yForPrice(b.lower3))
                    lineTo(xForIndex(i), yForPrice(a.lower3))
                    close()
                }
                drawPath(p, cloudLoColor)
            }
            i++
        }
    }

    fun plotLine(color: Color, stroke: Float, getter: (RavvBarOutput) -> Double?) {
        val path = Path()
        var started = false
        for (idx in start..end) {
            val b = bars[idx]
            val v = getter(b)
            if (v == null || b.hasGapBreakBefore) {
                started = false
                continue
            }
            val pt = Offset(xForIndex(idx), yForPrice(v))
            if (!started) {
                path.moveTo(pt.x, pt.y)
                started = true
            } else {
                path.lineTo(pt.x, pt.y)
            }
        }
        drawPath(path, color, style = Stroke(width = stroke))
    }

    plotLine(hexColor(settings.vwapColorHex, 0xFFFFFFFFL), 2.2f) { it.vwap }
    if (settings.showBands) {
        plotLine(hexColor(settings.u1ColorHex, 0xB3FFAA00L), 1.2f) { it.upper1 }
        plotLine(hexColor(settings.u2ColorHex, 0xE6FF5500L), 1.4f) { it.upper2 }
        plotLine(hexColor(settings.u3ColorHex, 0xFFFF0000L), 1.4f) { it.upper3 }
        plotLine(hexColor(settings.l1ColorHex, 0xB300FFAAL), 1.2f) { it.lower1 }
        plotLine(hexColor(settings.l2ColorHex, 0xE600E6FFL), 1.4f) { it.lower2 }
        plotLine(hexColor(settings.l3ColorHex, 0xFF0055FFL), 1.4f) { it.lower3 }
    }

    if (settings.showLabels) {
        for (idx in start..end) {
            val lbl = bars[idx].label ?: continue
            val tag = if (lbl == RavvLabelKind.TREND_START) "START" else "END"
            val bg = if (lbl == RavvLabelKind.TREND_START) ChartColors.Bull else ChartColors.Bear
            val res = textMeasurer.measure(tag, labelStyle)
            val x = xForIndex(idx) - res.size.width / 2f
            val y = (yForPrice(bars[idx].high) - res.size.height - 6f).coerceAtLeast(2f)
            drawRect(bg.copy(alpha = 0.85f), Offset(x - 3f, y - 2f), Size(res.size.width + 6f, res.size.height + 4f))
            drawText(res, topLeft = Offset(x, y))
        }
    }
}

private fun DrawScope.drawTsiPane(
    series: TsiSeriesResult?,
    settings: TsiSettings,
    start: Int,
    end: Int,
    top: Float,
    height: Float,
    plotW: Float,
    xForIndex: (Int) -> Float,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    axisStyle: TextStyle
) {
    drawLine(ChartColors.Divider, Offset(0f, top), Offset(size.width, top), strokeWidth = 1f)
    val label = if (series != null) "TSI · ${series.oiStatus.label}" else "TSI"
    drawText(textMeasurer.measure(label, axisStyle), topLeft = Offset(6f, top + 2f))
    if (series == null || series.bars.isEmpty()) return

    fun yForTsi(v: Double): Float = top + 14f + (((100.0 - v.coerceIn(0.0, 100.0)) / 100.0) * (height - 18f)).toFloat()
    if (settings.showThresholds) {
        for (lvl in listOf(40.0, 60.0, 80.0)) {
            val y = yForTsi(lvl)
            drawLine(ChartColors.Grid, Offset(0f, y), Offset(plotW, y), strokeWidth = 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f)))
            drawText(textMeasurer.measure(lvl.toInt().toString(), axisStyle), topLeft = Offset(plotW + 4f, y - 6f))
        }
    }

    val strongCol = hexColor(settings.strongColorHex, 0xFF16C784L)
    val modCol = hexColor(settings.modColorHex, 0xFFB2FF59L)
    val neutCol = hexColor(settings.neutColorHex, 0xFFFFEB3BL)
    val deadCol = hexColor(settings.deadColorHex, 0xFFEA3943L)

    var idx = max(start, 0)
    val safeEnd = min(end, series.bars.lastIndex)
    while (idx < safeEnd) {
        val a = series.bars[idx]
        val b = series.bars[idx + 1]
        if (!b.hasGapBreakBefore && a.tsi != null && b.tsi != null) {
            val col = when {
                b.tsi >= 80.0 -> strongCol
                b.tsi >= 60.0 -> modCol
                b.tsi >= 40.0 -> neutCol
                else -> deadCol
            }
            drawLine(col, Offset(xForIndex(idx), yForTsi(a.tsi)), Offset(xForIndex(idx + 1), yForTsi(b.tsi)), strokeWidth = 2.2f)
        }
        idx++
    }
}

private fun DrawScope.drawRitPane(
    series: RawIntensitySeriesResult?,
    settings: RawIntensitySettings,
    start: Int,
    end: Int,
    top: Float,
    height: Float,
    plotW: Float,
    xForIndex: (Int) -> Float,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    axisStyle: TextStyle
) {
    drawLine(ChartColors.Divider, Offset(0f, top), Offset(size.width, top), strokeWidth = 1f)
    drawText(textMeasurer.measure("RIT (VALT)", axisStyle), topLeft = Offset(6f, top + 2f))
    if (series == null || series.bars.isEmpty()) return

    var maxV = max(series.settings.highIntensityTarget, RawIntensitySettings.DEFAULT_HIGH_INTENSITY_TARGET) * 1.15
    val safeEnd = min(end, series.bars.lastIndex)
    for (i in max(start, 0)..safeEnd) {
        series.bars[i].rawMovePct?.let { if (it > maxV) maxV = it * 1.1 }
    }
    fun yForRit(v: Double): Float = top + 14f + (((maxV - v.coerceIn(0.0, maxV)) / maxV) * (height - 18f)).toFloat()

    if (settings.showThresholds) {
        val floorY = yForRit(series.settings.minIntensityFloor)
        drawLine(ChartColors.PendingAmber.copy(alpha = 0.5f), Offset(0f, floorY), Offset(plotW, floorY), strokeWidth = 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f)))
    }
    drawText(textMeasurer.measure(String.format(Locale.US, "%.1f%%", maxV), axisStyle), topLeft = Offset(plotW + 4f, top + 12f))

    val riseCol = hexColor(settings.riseColorHex, 0xFF16C784L)
    val fallCol = hexColor(settings.fallColorHex, 0xFFEA3943L)
    val maCol = hexColor(settings.maColorHex, 0xFF38BDF8L)

    val smaPath = Path()
    var started = false
    for (i in max(start, 0)..safeEnd) {
        val b = series.bars[i]
        val x = xForIndex(i)
        b.rawMovePct?.let { rm ->
            val col = if (b.isRising) riseCol else fallCol
            drawLine(col.copy(alpha = 0.75f), Offset(x, yForRit(0.0) - 4f), Offset(x, yForRit(rm)), strokeWidth = 2.4f)
            if (b.isSpike) drawCircle(ChartColors.Cyan, radius = 3.5f, center = Offset(x, yForRit(rm)))
        }
        if (settings.showMaLine) {
            val sma = b.yardstickSma
            if (sma == null || b.hasGapBreakBefore) {
                started = false
            } else {
                val pt = Offset(x, yForRit(sma))
                if (!started) {
                    smaPath.moveTo(pt.x, pt.y)
                    started = true
                } else {
                    smaPath.lineTo(pt.x, pt.y)
                }
            }
        }
    }
    if (settings.showMaLine) {
        drawPath(smaPath, maCol, style = Stroke(width = 1.6f))
    }
}

internal fun formatPriceShort(price: Double, precision: Int): String {
    if (!price.isFinite()) return "--"
    val p = when {
        abs(price) < 0.01 -> max(precision, 6)
        abs(price) < 1.0 -> max(precision, 4)
        else -> precision.coerceIn(1, 4)
    }
    return String.format(Locale.US, "%.${p}f", price)
}
