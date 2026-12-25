package com.siam.dmiatrl2.ui.chart

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.siam.dmiatrl2.core.chart.ChartSelection
import com.siam.dmiatrl2.core.chart.OhlcvCandle
import com.siam.dmiatrl2.core.chart.indicators.RavvBarOutput
import com.siam.dmiatrl2.core.chart.indicators.RavvCandleColor
import com.siam.dmiatrl2.core.chart.indicators.RavvLabelKind
import com.siam.dmiatrl2.core.chart.indicators.RavvSeriesResult
import com.siam.dmiatrl2.core.chart.indicators.RawIntensitySeriesResult
import com.siam.dmiatrl2.core.chart.indicators.RawIntensitySettings
import com.siam.dmiatrl2.core.chart.indicators.TsiSeriesResult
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
    val Vwap = Color(0xFFFFFFFF)
    val U1 = Color(0xB3FFAA00)
    val U2 = Color(0xE6FF5500)
    val U3 = Color(0xFFFF0000)
    val L1 = Color(0xB300FFAA)
    val L2 = Color(0xE600E6FF)
    val L3 = Color(0xFF0055FF)
    val CloudUp = Color(0x22FF0000)
    val CloudLo = Color(0x220055FF)
    val Crosshair = Color(0xFF64748B)
    val Selection = Color(0xFF38BDF8)
    val RangeFill = Color(0x2238BDF8)
    val PendingAmber = Color(0xFFF59E0B)
    val RitSma = Color(0xFF38BDF8)
    val RitRise = Color(0xFF16C784)
    val RitFall = Color(0xFFEA3943)
    val TsiStrong = Color(0xFF16C784)
    val TsiMod = Color(0xFFB2FF59)
    val TsiNeut = Color(0xFFFFEB3B)
    val TsiDead = Color(0xFFEA3943)
}

/**
 * Pure Jetpack Compose DPR-scaled multi-pane Canvas trading chart.
 * Supports smooth horizontal pan, pinch-to-zoom, left-edge load-more pagination,
 * crosshair readout, CANDLE/PRICE_LEVEL/RANGE selection, and independent RAVV/TSI/RIT overlays.
 */
@Composable
fun TradingChartCanvas(
    candles: List<OhlcvCandle>,
    pricePrecision: Int,
    toolMode: ChartToolMode,
    crosshairIndex: Int?,
    selection: ChartSelection?,
    pendingRangeStart: Pair<Long, Double>?,
    ravvSeries: RavvSeriesResult?,
    tsiSeries: TsiSeriesResult?,
    ritSeries: RawIntensitySeriesResult?,
    showRavv: Boolean,
    showTsi: Boolean,
    showRit: Boolean,
    onCandleTap: (Int) -> Unit,
    onPriceLevelTap: (Double, Int?) -> Unit,
    onCrosshairChanged: (Int?) -> Unit,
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
    var barWidthPx by remember { mutableFloatStateOf(with(density) { 7.dp.toPx() }) }
    var scrollRightOffsetBars by remember { mutableFloatStateOf(2f) } // bars of right padding

    LaunchedEffect(returnToLatestToken) {
        if (returnToLatestToken > 0) {
            scrollRightOffsetBars = 2f
            onScrolledAwayChanged(false)
        }
    }

    // Reset right edge slightly when switching to a brand new smaller series
    LaunchedEffect(candles.size) {
        if (candles.isNotEmpty() && -scrollRightOffsetBars > candles.size) {
            scrollRightOffsetBars = 2f
            onScrolledAwayChanged(false)
        }
    }

    val curCandles by rememberUpdatedState(candles)
    val curToolMode by rememberUpdatedState(toolMode)
    val curOnCandleTap by rememberUpdatedState(onCandleTap)
    val curOnPriceTap by rememberUpdatedState(onPriceLevelTap)
    val curOnCrosshair by rememberUpdatedState(onCrosshairChanged)
    val curOnOlder by rememberUpdatedState(onRequestOlderHistory)
    val lastPriceRange = remember { floatArrayOf(0f, 1f, 100f) } // minP, maxP, mainHeight

    val axisStyle = remember {
        TextStyle(color = ChartColors.AxisText, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
    }
    val labelStyle = remember {
        TextStyle(color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold)
    }
    val timeFmt = remember {
        SimpleDateFormat("MM-dd HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    if (curCandles.isEmpty()) return@detectTransformGestures
                    val oldBw = barWidthPx
                    val newBw = (oldBw * zoom).coerceIn(4f, 64f)
                    barWidthPx = newBw
                    val deltaBars = pan.x / newBw
                    // Dragging right (pan.x > 0) pulls older candles from the left,
                    // moving the latest bar past plotW (negative scrollRightOffsetBars).
                    val minOffset = -(curCandles.size - 5).coerceAtLeast(2).toFloat()
                    scrollRightOffsetBars = (scrollRightOffsetBars - deltaBars).coerceIn(minOffset, 20f)
                    onScrolledAwayChanged(scrollRightOffsetBars < -2.5f)

                    val plotW = (size.width - priceAxisW).coerceAtLeast(10f)
                    val visibleCount = (plotW / newBw).toInt()
                    val firstIdx = (curCandles.size - 1 + scrollRightOffsetBars).toInt() - visibleCount
                    if (firstIdx <= 12) {
                        curOnOlder()
                    }
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { pos ->
                    val list = curCandles
                    if (list.isEmpty()) return@detectTapGestures
                    val plotW = (size.width - priceAxisW).coerceAtLeast(10f)
                    if (pos.x > plotW) return@detectTapGestures
                    val endIdxFloat = list.size - 1 + scrollRightOffsetBars
                    val tappedIdx = kotlin.math.round(endIdxFloat - ((plotW - pos.x) / barWidthPx))
                        .toInt()
                        .coerceIn(0, list.lastIndex)
                    val mainH = lastPriceRange[2]
                    val minP = lastPriceRange[0].toDouble()
                    val maxP = lastPriceRange[1].toDouble()
                    if (curToolMode == ChartToolMode.PRICE_LEVEL && pos.y in 0f..mainH && maxP > minP) {
                        val price = maxP - ((pos.y / mainH) * (maxP - minP))
                        curOnPriceTap(price, tappedIdx)
                    } else if (curToolMode == ChartToolMode.BROWSE) {
                        curOnCrosshair(tappedIdx)
                    } else {
                        curOnCandleTap(tappedIdx)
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
        lastPriceRange[0] = minP.toFloat()
        lastPriceRange[1] = maxP.toFloat()
        lastPriceRange[2] = mainH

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

        // Clip ALL main-pane drawings (RAVV clouds/bands/labels, candles, range, price line) strictly inside main pane!
        clipRect(left = 0f, top = mainTop, right = plotW, bottom = mainTop + mainH) {
            // Range selection shaded box
            if (selection is ChartSelection.RangeSelection) {
                val sIdx = candles.indexOfFirst { it.openTimeMs >= selection.startTimestampMs }
                val eIdx = candles.indexOfLast { it.openTimeMs <= selection.endTimestampMs }
                if (sIdx >= 0 && eIdx >= sIdx) {
                    val x1 = xForIndex(sIdx).coerceIn(0f, plotW)
                    val x2 = xForIndex(eIdx).coerceIn(0f, plotW)
                    drawRect(ChartColors.RangeFill, Offset(x1, mainTop), Size((x2 - x1).coerceAtLeast(2f), mainH))
                    drawLine(ChartColors.Selection, Offset(x1, mainTop), Offset(x1, mainH), strokeWidth = 2f)
                    drawLine(ChartColors.Selection, Offset(x2, mainTop), Offset(x2, mainH), strokeWidth = 2f)
                }
            }
            if (pendingRangeStart != null) {
                val pIdx = candles.indexOfFirst { it.openTimeMs == pendingRangeStart.first }
                if (pIdx >= 0) {
                    val x = xForIndex(pIdx)
                    drawLine(
                        ChartColors.PendingAmber,
                        Offset(x, mainTop),
                        Offset(x, mainH),
                        strokeWidth = 2f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))
                    )
                }
            }

            // RAVV V1.2 clouds & lines (gap-safe: breaks on nulls and gap flags)
            if (showRavv && ravvSeries != null && ravvSeries.bars.size == candles.size) {
                drawRavvOverlay(ravvSeries.bars, firstVisibleIdx, lastVisibleIdx, ::xForIndex, ::yForPrice, textMeasurer, labelStyle)
            }

            // Candlesticks
            val bodyW = (barWidthPx * 0.68f).coerceAtLeast(2f)
            for (i in firstVisibleIdx..lastVisibleIdx) {
                val c = candles[i]
                val x = xForIndex(i)
                val isBull = c.close >= c.open
                val ravvColor = if (showRavv && ravvSeries != null && i < ravvSeries.bars.size) {
                    ravvSeries.bars[i].candleColor
                } else null
                val col = when (ravvColor) {
                    RavvCandleColor.HIGH_ADX_CYAN -> ChartColors.Cyan
                    RavvCandleColor.LOW_ADX_GRAY -> ChartColors.GrayLowAdx
                    null -> if (isBull) ChartColors.Bull else ChartColors.Bear
                }

                // Wick
                drawLine(col, Offset(x, yForPrice(c.high)), Offset(x, yForPrice(c.low)), strokeWidth = 1.5f)
                // Body
                val yTop = min(yForPrice(c.open), yForPrice(c.close))
                val yBot = max(yForPrice(c.open), yForPrice(c.close))
                drawRect(col, Offset(x - bodyW / 2f, yTop), Size(bodyW, max(2f, yBot - yTop)))

                // Highlight forming candle subtly
                if (!c.isClosed) {
                    drawLine(
                        ChartColors.Selection.copy(alpha = 0.7f),
                        Offset(0f, yForPrice(c.close)),
                        Offset(plotW, yForPrice(c.close)),
                        strokeWidth = 1f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f))
                    )
                }

                // Highlight selected candle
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

        // Volume histogram sub-pane (clipped strictly to volTop..volTop+volH)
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
                strokeWidth = 1.5f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f))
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

        // TSI Sub-pane (independent, clipped strictly)
        if (showTsi) {
            val tsiH = usableH * subFrac
            clipRect(left = 0f, top = curSubTop, right = totalW, bottom = curSubTop + tsiH) {
                drawTsiPane(tsiSeries, firstVisibleIdx, lastVisibleIdx, curSubTop, tsiH, plotW, ::xForIndex, textMeasurer, axisStyle)
            }
            curSubTop += tsiH
        }

        // RIT (VALT Style) Sub-pane (independent, clipped strictly)
        if (showRit) {
            val ritH = usableH * subFrac
            clipRect(left = 0f, top = curSubTop, right = totalW, bottom = curSubTop + ritH) {
                drawRitPane(ritSeries, firstVisibleIdx, lastVisibleIdx, curSubTop, ritH, plotW, ::xForIndex, textMeasurer, axisStyle)
            }
        }

        // Crosshair vertical line
        if (crosshairIndex != null && crosshairIndex in candles.indices) {
            val cx = xForIndex(crosshairIndex)
            drawLine(
                ChartColors.Crosshair,
                Offset(cx, 0f),
                Offset(cx, usableH),
                strokeWidth = 1f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 5f))
            )
        }

        // Time axis labels
        drawLine(ChartColors.Divider, Offset(0f, usableH), Offset(totalW, usableH), strokeWidth = 1f)
        val stride = max(1, (visibleBars / 4f).toInt())
        var idx = firstVisibleIdx
        while (idx <= lastVisibleIdx) {
            val x = xForIndex(idx)
            if (x in 24f..(plotW - 40f)) {
                val lbl = timeFmt.format(Date(candles[idx].openTimeMs))
                val res = textMeasurer.measure(lbl, axisStyle)
                drawText(res, topLeft = Offset(x - res.size.width / 2f, usableH + 4f))
            }
            idx += stride
        }
    }
}

private fun DrawScope.drawRavvOverlay(
    bars: List<RavvBarOutput>,
    start: Int,
    end: Int,
    xForIndex: (Int) -> Float,
    yForPrice: (Double) -> Float,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    labelStyle: TextStyle
) {
    // Cloud fill between upper1..upper3 and lower1..lower3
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
            drawPath(p, ChartColors.CloudUp)
        }
        if (!b.hasGapBreakBefore && a.lower1 != null && a.lower3 != null && b.lower1 != null && b.lower3 != null) {
            val p = Path().apply {
                moveTo(xForIndex(i), yForPrice(a.lower1))
                lineTo(xForIndex(i + 1), yForPrice(b.lower1))
                lineTo(xForIndex(i + 1), yForPrice(b.lower3))
                lineTo(xForIndex(i), yForPrice(a.lower3))
                close()
            }
            drawPath(p, ChartColors.CloudLo)
        }
        i++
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

    plotLine(ChartColors.Vwap, 2.2f) { it.vwap }
    plotLine(ChartColors.U1, 1.2f) { it.upper1 }
    plotLine(ChartColors.U2, 1.4f) { it.upper2 }
    plotLine(ChartColors.U3, 1.4f) { it.upper3 }
    plotLine(ChartColors.L1, 1.2f) { it.lower1 }
    plotLine(ChartColors.L2, 1.4f) { it.lower2 }
    plotLine(ChartColors.L3, 1.4f) { it.lower3 }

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

private fun DrawScope.drawTsiPane(
    series: TsiSeriesResult?,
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
    for (lvl in listOf(40.0, 60.0, 80.0)) {
        val y = yForTsi(lvl)
        drawLine(ChartColors.Grid, Offset(0f, y), Offset(plotW, y), strokeWidth = 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f)))
        drawText(textMeasurer.measure(lvl.toInt().toString(), axisStyle), topLeft = Offset(plotW + 4f, y - 6f))
    }

    var idx = max(start, 0)
    val safeEnd = min(end, series.bars.lastIndex)
    while (idx < safeEnd) {
        val a = series.bars[idx]
        val b = series.bars[idx + 1]
        if (!b.hasGapBreakBefore && a.tsi != null && b.tsi != null) {
            val col = when {
                b.tsi >= 80.0 -> ChartColors.TsiStrong
                b.tsi >= 60.0 -> ChartColors.TsiMod
                b.tsi >= 40.0 -> ChartColors.TsiNeut
                else -> ChartColors.TsiDead
            }
            drawLine(col, Offset(xForIndex(idx), yForTsi(a.tsi)), Offset(xForIndex(idx + 1), yForTsi(b.tsi)), strokeWidth = 2.2f)
        }
        idx++
    }
}

private fun DrawScope.drawRitPane(
    series: RawIntensitySeriesResult?,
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

    val floorY = yForRit(series.settings.minIntensityFloor)
    drawLine(ChartColors.PendingAmber.copy(alpha = 0.5f), Offset(0f, floorY), Offset(plotW, floorY), strokeWidth = 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f)))
    drawText(textMeasurer.measure(String.format(Locale.US, "%.1f%%", maxV), axisStyle), topLeft = Offset(plotW + 4f, top + 12f))

    val smaPath = Path()
    var started = false
    for (i in max(start, 0)..safeEnd) {
        val b = series.bars[i]
        val x = xForIndex(i)
        b.rawMovePct?.let { rm ->
            val col = if (b.isRising) ChartColors.RitRise else ChartColors.RitFall
            drawLine(col.copy(alpha = 0.75f), Offset(x, yForRit(0.0) - 4f), Offset(x, yForRit(rm)), strokeWidth = 2.4f)
            if (b.isSpike) drawCircle(ChartColors.Cyan, radius = 3.5f, center = Offset(x, yForRit(rm)))
        }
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
    drawPath(smaPath, ChartColors.RitSma, style = Stroke(width = 1.6f))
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
