package com.siam.dmiatrl2.ui.chart

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CandlestickChart
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.HorizontalRule
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.siam.dmiatrl2.core.chart.BinanceKlineWsParser
import com.siam.dmiatrl2.core.chart.ChartCrosshairMath
import com.siam.dmiatrl2.core.chart.ChartSelection
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.LiveStreamState
import com.siam.dmiatrl2.core.chart.MarketSymbol
import com.siam.dmiatrl2.core.harvester.SchedulerState
import com.siam.dmiatrl2.core.market.MarketUniverseSelector
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import kotlinx.coroutines.delay
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private val BgDark = Color(0xFF0D1117)
private val PanelDark = Color(0xFF131922)
private val BorderDark = Color(0xFF212A36)
private val TextPri = Color(0xFFE6EDF3)
private val TextSec = Color(0xFF9BA6B2)
private val AccentCyan = Color(0xFF38BDF8)
private val BullGreen = Color(0xFF16C784)
private val BearRed = Color(0xFFEA3943)
private val WarnAmber = Color(0xFFF59E0B)

/**
 * Portrait-first, resizable Compose trading chart workspace for DMIATRL2 (Part 1).
 * Fully usable independently of Rule Studio (Part 2).
 */
@Composable
fun ChartScreen(
    viewModel: ChartViewModel,
    schedulerState: SchedulerState = SchedulerState(),
    onOpenRuleStudio: (seedSnapshot: TelemetrySnapshot?, seedSymbol: String?, seedTf: ChartTimeframe?) -> Unit = { _, _, _ -> }
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    var showSymbolDialog by remember { mutableStateOf(false) }
    var showIndicatorSettings by remember { mutableStateOf(false) }
    var isScrolledAway by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    DisposableEffect(lifecycleOwner, viewModel) {
        val obs = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onForegroundResume()
                Lifecycle.Event.ON_STOP -> viewModel.onBackgroundPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    // Cache ascending list so the 1s countdown tick never rebuilds it every frame
    val candles = remember(state.window) { state.window.allAscending() }
    val liveCandle = candles.lastOrNull()
    val trailingCloseMs = liveCandle?.takeIf { !it.isClosed }?.closeTimeMs
    val exchangeNowMs = nowMs + state.serverTimeOffsetMs
    val countdownText = trailingCloseMs?.let { BinanceKlineWsParser.formatCountdown(it - exchangeNowMs) }
    val crosshairIdx = remember(candles, state.crosshairOpenTimeMs) {
        ChartCrosshairMath.resolveCandleIndex(candles, state.crosshairOpenTimeMs)
    }
    val readoutIdx = crosshairIdx ?: candles.lastIndex.takeIf { it >= 0 }
    val readoutCandle = readoutIdx?.let { candles.getOrNull(it) }
    val readoutMetrics = remember(readoutCandle) {
        readoutCandle?.let { ChartCrosshairMath.computeBarMetrics(it) }
    }
    val readoutRavv = remember(state.ravvEnabled, state.ravvSeries, readoutCandle?.openTimeMs) {
        if (!state.ravvEnabled || readoutCandle == null) null
        else state.ravvSeries?.bars?.firstOrNull { it.openTimeMs == readoutCandle.openTimeMs }
    }
    val readoutTsi = remember(state.tsiEnabled, state.tsiSeries, readoutCandle?.openTimeMs) {
        if (!state.tsiEnabled || readoutCandle == null) null
        else state.tsiSeries?.bars?.firstOrNull { it.openTimeMs == readoutCandle.openTimeMs }
    }
    val readoutRit = remember(state.ritEnabled, state.ritSeries, readoutCandle?.openTimeMs) {
        if (!state.ritEnabled || readoutCandle == null) null
        else state.ritSeries?.bars?.firstOrNull { it.openTimeMs == readoutCandle.openTimeMs }
    }
    val utcFmt = remember {
        SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    }
    val utcCompactFmt = remember {
        SimpleDateFormat("MM-dd HH:mm'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        // 1. Compact Header (Symbol, Price, IPC Health Pill, Refresh)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(PanelDark)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = BgDark,
                border = BorderStroke(1.dp, BorderDark),
                modifier = Modifier.clickable { showSymbolDialog = true }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(state.symbol, color = TextPri, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Icon(Icons.Default.ArrowDropDown, contentDescription = "Select symbol", tint = TextSec, modifier = Modifier.size(18.dp))
                }
            }
            // Header ALWAYS displays the live trailing candle price (crosshair stays in the OHLCV strip below)
            liveCandle?.let { c ->
                val col = if (c.close >= c.open) BullGreen else BearRed
                Text(
                    text = formatPriceShort(c.close, state.activeMeta.pricePrecision),
                    color = col,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = AccentCyan.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, AccentCyan.copy(alpha = 0.45f)),
                modifier = Modifier.clickable {
                    // Do not leak a prior capture when opening Studio from the header
                    onOpenRuleStudio(null, state.symbol, state.timeframe)
                }
            ) {
                Text(
                    text = "Studio",
                    color = AccentCyan,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                )
            }
            val wsColor = when (state.liveStreamState) {
                LiveStreamState.LIVE -> BullGreen
                LiveStreamState.CONNECTING, LiveStreamState.RECONNECTING -> WarnAmber
                LiveStreamState.OFFLINE -> BearRed
                LiveStreamState.IDLE -> TextSec
            }
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = wsColor.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, wsColor.copy(alpha = 0.45f))
            ) {
                Text(
                    text = "● ${state.liveStreamState.label}",
                    color = wsColor,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                )
            }
            val localColor = when {
                schedulerState.isScanningNow -> WarnAmber
                schedulerState.isRunning || schedulerState.latestSnapshots.isNotEmpty() -> BullGreen
                else -> TextSec
            }
            val localLabel = when {
                schedulerState.isScanningNow -> "Local: Scan"
                schedulerState.isRunning -> "Local: ${schedulerState.latestSnapshots.size}"
                schedulerState.latestSnapshots.isNotEmpty() -> "Local: ${schedulerState.latestSnapshots.size}"
                else -> "Local: Idle"
            }
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = localColor.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, localColor.copy(alpha = 0.45f)),
                modifier = Modifier.clickable { viewModel.openTelemetryInspector() }
            ) {
                Text(
                    text = localLabel,
                    color = localColor,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                )
            }
            IconButton(onClick = { viewModel.refresh() }, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = TextSec, modifier = Modifier.size(18.dp))
            }
        }

        // 2. Timeframe & Indicator Toggle Strip (gear pinned right so it's never clipped)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(PanelDark)
                .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ChartTimeframe.entries.forEach { tf ->
                    CompactPill(
                        label = tf.label,
                        selected = state.timeframe == tf,
                        accent = AccentCyan,
                        onClick = { viewModel.selectTimeframe(tf) }
                    )
                }
                Text("|", color = BorderDark, fontSize = 12.sp)
                CompactPill("RAVV", state.ravvEnabled, BullGreen) { viewModel.toggleRavv() }
                CompactPill("TSI", state.tsiEnabled, WarnAmber) { viewModel.toggleTsi() }
                CompactPill("RIT", state.ritEnabled, AccentCyan) { viewModel.toggleRit() }
            }
            IconButton(
                onClick = { showIndicatorSettings = true },
                modifier = Modifier.size(30.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Indicator settings",
                    tint = TextSec,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        // 3. OHLCV + Indicator Crosshair Readout Strip (scrolls cleanly on narrow screens)
        if (readoutCandle != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(BgDark)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val p = state.activeMeta.pricePrecision
                val bull = readoutCandle.close >= readoutCandle.open
                val dirColor = if (bull) BullGreen else BearRed
                Text("O ${formatPriceShort(readoutCandle.open, p)}", color = TextSec, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                Text("H ${formatPriceShort(readoutCandle.high, p)}", color = TextSec, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                Text("L ${formatPriceShort(readoutCandle.low, p)}", color = TextSec, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                Text("C ${formatPriceShort(readoutCandle.close, p)}", color = dirColor, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                readoutMetrics?.changePct?.let { pct ->
                    Text(
                        text = String.format(Locale.US, "%+.2f%%", pct),
                        color = if (pct >= 0.0) BullGreen else BearRed,
                        fontSize = 9.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Text("V ${ChartCrosshairMath.formatVolumeCompact(readoutCandle.volume)}", color = TextSec, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                readoutMetrics?.takerBuyPct?.let { tbPct ->
                    val delta = readoutMetrics.netDelta
                    val deltaTxt = delta?.let { d ->
                        val sign = if (d >= 0.0) "+" else ""
                        " Δ$sign${ChartCrosshairMath.formatVolumeCompact(d)}"
                    } ?: ""
                    Text(
                        text = String.format(Locale.US, "TB %.0f%%", tbPct) + deltaTxt,
                        color = if ((delta ?: 0.0) >= 0.0) BullGreen else BearRed,
                        fontSize = 9.5.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
                if (readoutRavv != null && (readoutRavv.vwap != null || readoutRavv.adx != null)) {
                    val vwapTxt = readoutRavv.vwap?.let { "VWAP ${formatPriceShort(it, p)}" } ?: ""
                    val adxTxt = readoutRavv.adx?.let { String.format(Locale.US, "ADX %.0f", it) } ?: ""
                    val joined = listOf(vwapTxt, adxTxt).filter { it.isNotEmpty() }.joinToString(" ")
                    Text(joined, color = BullGreen, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                }
                readoutTsi?.tsi?.let { tsiVal ->
                    Text(String.format(Locale.US, "TSI %.0f", tsiVal), color = WarnAmber, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                }
                readoutRit?.rawMovePct?.let { ritVal ->
                    Text(String.format(Locale.US, "RIT %.2f%%", ritVal), color = AccentCyan, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                }
                Text(
                    text = if (readoutCandle.isClosed) "CLSD" else "OPEN",
                    color = if (readoutCandle.isClosed) TextSec else AccentCyan,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = utcCompactFmt.format(Date(readoutCandle.openTimeMs)),
                    color = if (crosshairIdx != null) TextPri else TextSec,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        if (state.isLoading || state.isLoadingOlder) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp), color = AccentCyan, trackColor = BorderDark)
        }
        state.errorMessage?.let { msg ->
            Text(msg, color = WarnAmber, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp))
        }

        // 4. Primary Interactive Compose Canvas Chart (maximum vertical space)
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            TradingChartCanvas(
                candles = candles,
                pricePrecision = state.activeMeta.pricePrecision,
                toolMode = state.toolMode,
                crosshairOpenTimeMs = state.crosshairOpenTimeMs,
                crosshairPrice = state.crosshairPrice,
                crosshairMagnetEnabled = state.crosshairMagnetEnabled,
                selection = state.selection,
                pendingRangeStart = state.pendingRangeStart,
                ravvSeries = state.ravvSeries,
                tsiSeries = state.tsiSeries,
                ritSeries = state.ritSeries,
                showRavv = state.ravvEnabled,
                showTsi = state.tsiEnabled,
                showRit = state.ritEnabled,
                ravvSettings = state.ravvSettings,
                tsiSettings = state.tsiSettings,
                ritSettings = state.ritSettings,
                onCandleTap = viewModel::onCandleTapped,
                onPriceLevelTap = viewModel::onPriceLevelTapped,
                onCrosshairChanged = viewModel::updateCrosshair,
                onRequestOlderHistory = viewModel::loadOlderHistory,
                returnToLatestToken = state.returnToLatestToken,
                countdownText = countdownText,
                onScrolledAwayChanged = { isScrolledAway = it }
            )
            if (isScrolledAway) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = PanelDark.copy(alpha = 0.92f),
                    border = BorderStroke(1.dp, AccentCyan),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 70.dp, bottom = 26.dp)
                        .clickable { viewModel.requestReturnToLatest() }
                ) {
                    Text(
                        text = "Latest →",
                        color = AccentCyan,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }

        HorizontalDivider(color = BorderDark)

        // 5. Selection Mode Toolbar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(PanelDark)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ChartToolMode.entries.forEach { mode ->
                val icon = when (mode) {
                    ChartToolMode.BROWSE -> Icons.Default.TouchApp
                    ChartToolMode.CANDLE -> Icons.Default.CandlestickChart
                    ChartToolMode.PRICE_LEVEL -> Icons.Default.HorizontalRule
                    ChartToolMode.RANGE -> Icons.Default.OpenInFull
                }
                val selected = state.toolMode == mode
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (selected) AccentCyan.copy(alpha = 0.18f) else BgDark,
                    border = BorderStroke(1.dp, if (selected) AccentCyan else BorderDark),
                    modifier = Modifier.clickable { viewModel.setToolMode(mode) }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(icon, contentDescription = mode.label, tint = if (selected) AccentCyan else TextSec, modifier = Modifier.size(14.dp))
                        Text(mode.label, color = if (selected) AccentCyan else TextSec, fontSize = 11.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            }
            if (state.toolMode == ChartToolMode.BROWSE) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (state.crosshairMagnetEnabled) WarnAmber.copy(alpha = 0.18f) else BgDark,
                    border = BorderStroke(1.dp, if (state.crosshairMagnetEnabled) WarnAmber else BorderDark),
                    modifier = Modifier.clickable { viewModel.toggleCrosshairMagnet() }
                ) {
                    Row(modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (state.crosshairMagnetEnabled) "Mag: OHLC" else "Mag: Free",
                            color = if (state.crosshairMagnetEnabled) WarnAmber else TextSec,
                            fontSize = 10.5.sp,
                            fontWeight = if (state.crosshairMagnetEnabled) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = BgDark,
                border = BorderStroke(1.dp, BorderDark),
                modifier = Modifier.clickable { viewModel.openSavedCaptures() }
            ) {
                Row(modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Captures (${state.capturedCount})", color = TextPri, fontSize = 11.sp)
                }
            }
            val showClear = ChartCrosshairMath.shouldShowClearButton(
                hasSelection = state.selection != null,
                hasPendingRange = state.pendingRangeStart != null,
                hasCrosshair = state.crosshairOpenTimeMs != null
            )
            if (showClear) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = BearRed.copy(alpha = 0.15f),
                    border = BorderStroke(1.dp, BearRed.copy(alpha = 0.45f)),
                    modifier = Modifier.clickable {
                        if (state.selection != null || state.pendingRangeStart != null) {
                            viewModel.clearSelection()
                        } else {
                            viewModel.clearCrosshair()
                        }
                    }
                ) {
                    Row(modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Close, contentDescription = "Clear selection", tint = BearRed, modifier = Modifier.size(14.dp))
                        Text("Clear", color = BearRed, fontSize = 11.sp)
                    }
                }
            }
        }

        // 6. Contextual Selection Action Sheet / Bar (Capture Now lives directly on the chart!)
        state.statusNotice?.let { notice ->
            Text(notice, color = AccentCyan, fontSize = 10.sp, modifier = Modifier.background(PanelDark).fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp))
        }
        val sel = state.selection
        if (sel != null) {
            Surface(color = PanelDark, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    val summary = when (sel) {
                        is ChartSelection.CandleSelection -> "CANDLE · ${sel.symbol} ${sel.timeframe.label} · ${if (sel.isClosed) "CLOSED" else "FORMING"} · ${utcFmt.format(Date(sel.openTimeMs))} · C=${formatPriceShort(sel.close, state.activeMeta.pricePrecision)}"
                        is ChartSelection.PriceLevelSelection -> "PRICE LINE · ${sel.symbol} ${sel.timeframe.label} · ${formatPriceShort(sel.price, state.activeMeta.pricePrecision)} (anchor only — NOT telemetry)"
                        is ChartSelection.RangeSelection -> "RANGE · ${sel.barCount} bars · gaps=${sel.gapCount} · ${utcFmt.format(Date(sel.startTimestampMs))} → ${utcFmt.format(Date(sel.endTimestampMs))}"
                    }
                    Text(summary, color = TextPri, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedButton(onClick = { viewModel.openTelemetryInspector() }) {
                            Text("Inspect Telemetry", fontSize = 11.sp, color = AccentCyan)
                        }
                        if (sel is ChartSelection.CandleSelection) {
                            OutlinedButton(onClick = { viewModel.captureSelectedObservation() }) {
                                Text("Capture Now", fontSize = 11.sp, color = BullGreen)
                            }
                            if (sel.isClosed && state.matchedLocalSnapshot == null) {
                                OutlinedButton(
                                    onClick = { viewModel.reconstructTelemetryForSelection() },
                                    enabled = !state.isReconstructingHistorical
                                ) {
                                    Text(
                                        if (state.isReconstructingHistorical) "Reconstructing…" else "Reconstruct Telemetry",
                                        fontSize = 11.sp,
                                        color = WarnAmber
                                    )
                                }
                            }
                        }
                        OutlinedButton(
                            enabled = !state.isReconstructingHistorical,
                            onClick = {
                                if (sel is ChartSelection.CandleSelection) {
                                    val seed = viewModel.resolveLocalSnapshotForSelection(
                                        com.siam.dmiatrl2.core.chart.OhlcvCandle(
                                            sel.openTimeMs, sel.closeTimeMs, sel.open, sel.high, sel.low, sel.close, sel.volume, sel.isClosed
                                        )
                                    )
                                    if (seed != null) {
                                        onOpenRuleStudio(seed, state.symbol, state.timeframe)
                                    } else if (sel.isClosed) {
                                        viewModel.reconstructTelemetryForSelection { reconstructed ->
                                            onOpenRuleStudio(reconstructed, state.symbol, state.timeframe)
                                        }
                                    } else {
                                        viewModel.notifyNoExactSnapshotForSelection()
                                    }
                                } else {
                                    viewModel.notifyNoExactSnapshotForSelection()
                                }
                            }
                        ) {
                            Text(
                                if (state.isReconstructingHistorical) "Loading…" else "Create Rule",
                                fontSize = 11.sp,
                                color = TextPri
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSymbolDialog) {
        SymbolPickerDialog(
            symbols = state.symbols,
            quoteVolume24hBySymbol = state.quoteVolume24hBySymbol,
            isRefreshing = state.isRefreshingUniverse,
            universeFetchedAtMs = state.universeFetchedAtMs,
            onRefresh = { viewModel.refreshUniverse() },
            onSelect = { sym ->
                showSymbolDialog = false
                viewModel.selectSymbol(sym)
            },
            onDismiss = { showSymbolDialog = false }
        )
    }

    if (showIndicatorSettings) {
        IndicatorSettingsSheet(
            ravvSettings = state.ravvSettings,
            tsiSettings = state.tsiSettings,
            ritSettings = state.ritSettings,
            onApplyAll = { ravv, tsi, rit ->
                viewModel.updateRavvSettings(ravv)
                viewModel.updateTsiSettings(tsi)
                viewModel.updateRawIntensitySettings(rit)
            },
            onResetKind = { kind -> viewModel.resetIndicatorSettings(kind) },
            onDismiss = { showIndicatorSettings = false }
        )
    }

    if (state.showTelemetryDialog) {
        val inspectedSnap = viewModel.resolveInspectedTelemetrySnapshot(state.selection, state.matchedLocalSnapshot)
        AlertDialog(
            containerColor = PanelDark,
            onDismissRequest = { viewModel.dismissTelemetryInspector() },
            title = { Text("Local Telemetry & Engine Status", color = TextPri, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "Standalone V5 Engine (DMIATRL2_LOCAL_ENGINE)",
                        color = BullGreen, fontSize = 12.sp, fontWeight = FontWeight.Bold
                    )
                    Text(
                        "Scheduler: ${schedulerState.statusNote} · Watchlist: ${schedulerState.watchlist.size} symbol(s)",
                        color = TextSec, fontSize = 10.sp
                    )
                    state.snapshotCheckNote?.let { note ->
                        Text(
                            text = note,
                            color = if (inspectedSnap != null) BullGreen else WarnAmber,
                            fontSize = 10.sp
                        )
                    }
                    if (state.isComputingLocal || state.isReconstructingHistorical) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = if (state.isReconstructingHistorical) WarnAmber else BullGreen)
                    }
                    if (inspectedSnap != null) {
                        val barTimeStr = if (inspectedSnap.barCloseTimeMs > 0L) {
                            utcCompactFmt.format(Date(inspectedSnap.barCloseTimeMs))
                        } else {
                            "timestamp unavailable"
                        }
                        Text(
                            "${inspectedSnap.provenance.label} · ${inspectedSnap.symbol} ${inspectedSnap.timeframe} · $barTimeStr",
                            color = if (inspectedSnap.provenance == ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED) WarnAmber else TextSec,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        LocalTelemetrySummaryTable(local = inspectedSnap)
                    } else {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = BgDark,
                            border = BorderStroke(1.dp, BorderDark),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    "Telemetry Unavailable (Chart-Only)",
                                    color = WarnAmber,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    "No exact matching telemetry snapshot is attached to this selection. Unrelated live/latest values are intentionally hidden.",
                                    color = TextSec,
                                    fontSize = 9.5.sp
                                )
                            }
                        }
                    }
                    HorizontalDivider(color = BorderDark)
                    Text("OI Status (TSI): ${state.oiCoverage.status.label}", color = WarnAmber, fontSize = 11.sp)
                    state.oiCoverage.message?.let { Text(it, color = TextSec, fontSize = 10.sp) }
                    Text("Local chart captures saved: ${state.capturedCount}", color = TextPri, fontSize = 11.sp)
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val curSel = state.selection
                    if (curSel is ChartSelection.CandleSelection && curSel.isClosed && inspectedSnap == null) {
                        TextButton(
                            enabled = !state.isReconstructingHistorical,
                            onClick = { viewModel.reconstructTelemetryForSelection() }
                        ) {
                            Text(if (state.isReconstructingHistorical) "Fetching…" else "Reconstruct", color = WarnAmber)
                        }
                    }
                    TextButton(onClick = { viewModel.computeLocalTelemetryForChart() }) {
                        Text("Re-run Local", color = TextPri)
                    }
                    TextButton(onClick = {
                        viewModel.dismissTelemetryInspector()
                        viewModel.openSavedCaptures()
                    }) { Text("Browse (${state.capturedCount})", color = BullGreen) }
                    TextButton(onClick = { viewModel.dismissTelemetryInspector() }) { Text("Close", color = AccentCyan) }
                }
            }
        )
    }

    if (state.showSavedCapturesDialog) {
        AlertDialog(
            containerColor = PanelDark,
            onDismissRequest = { viewModel.dismissSavedCaptures() },
            title = { Text("Saved Chart Captures (${state.savedObservations.size})", color = TextPri, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = {
                if (state.savedObservations.isEmpty()) {
                    Text("No saved chart observations yet. Select a candle and tap Capture Now.", color = TextSec, fontSize = 12.sp)
                } else {
                    LazyColumn(modifier = Modifier.height(300.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(state.savedObservations, key = { it.observationId }) { rec ->
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = BgDark,
                                border = BorderStroke(1.dp, BorderDark),
                                modifier = Modifier.fillMaxWidth().clickable { viewModel.reopenSavedObservation(rec) }
                            ) {
                                Row(modifier = Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            "${rec.symbol} · ${rec.timeframe.label} · ${if (rec.isClosed) "CLOSED" else "FORMING"}",
                                            color = TextPri, fontSize = 11.sp, fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            "C=${formatPriceShort(rec.close, state.activeMeta.pricePrecision)} · ${utcCompactFmt.format(Date(rec.barOpenTimeMs))} · ${rec.provenance.label}",
                                            color = if (rec.provenance == ObservationProvenance.SCANNER_IPC_LIVE) BullGreen else WarnAmber,
                                            fontSize = 9.5.sp, fontFamily = FontFamily.Monospace
                                        )
                                    }
                                    IconButton(onClick = { viewModel.deleteSavedObservation(rec.observationId) }, modifier = Modifier.size(28.dp)) {
                                        Icon(Icons.Default.Delete, contentDescription = "Delete capture", tint = BearRed, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissSavedCaptures() }) { Text("Close", color = AccentCyan) }
            }
        )
    }
}

@Composable
private fun CompactPill(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (selected) accent.copy(alpha = 0.2f) else BgDark,
        border = BorderStroke(1.dp, if (selected) accent else BorderDark),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            color = if (selected) accent else TextSec,
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun SymbolPickerDialog(
    symbols: List<MarketSymbol>,
    quoteVolume24hBySymbol: Map<String, Double>,
    isRefreshing: Boolean,
    universeFetchedAtMs: Long?,
    onRefresh: () -> Unit,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(symbols, query, quoteVolume24hBySymbol) {
        MarketUniverseSelector.filterForPicker(symbols, query, quoteVolume24hBySymbol)
    }
    AlertDialog(
        containerColor = PanelDark,
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Select Futures Symbol (${symbols.size})",
                        color = TextPri,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    val ageText = universeFetchedAtMs?.takeIf { it > 0L }?.let { ts ->
                        val mins = ((System.currentTimeMillis() - ts) / 60_000L).coerceAtLeast(0L)
                        if (mins < 60L) "Active USDT-M perps · updated ${mins}m ago"
                        else "Active USDT-M perps · updated ${mins / 60L}h ago"
                    } ?: "Seed list — tap Refresh for full universe"
                    Text(ageText, color = TextSec, fontSize = 9.5.sp)
                }
                IconButton(onClick = onRefresh, enabled = !isRefreshing) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = "Refresh universe",
                        tint = if (isRefreshing) WarnAmber else AccentCyan
                    )
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isRefreshing) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(2.dp),
                        color = AccentCyan,
                        trackColor = BorderDark
                    )
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search ${symbols.size} perps (e.g. BTC, DOGE, SUI)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Showing ${filtered.size} match(es)" +
                        if (quoteVolume24hBySymbol.isNotEmpty()) " · sorted by 24h vol" else "",
                    color = TextSec,
                    fontSize = 9.5.sp
                )
                LazyColumn(modifier = Modifier.height(300.dp)) {
                    items(filtered, key = { it.symbol }) { meta ->
                        val volLabel = MarketUniverseSelector.formatCompactUsdVolume(quoteVolume24hBySymbol[meta.symbol])
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(meta.symbol) }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = meta.symbol,
                                color = TextPri,
                                fontSize = 13.sp,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f)
                            )
                            if (volLabel != null) {
                                Text(
                                    text = volLabel,
                                    color = TextSec,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close", color = AccentCyan) }
        }
    )
}

@Composable
private fun LocalTelemetrySummaryTable(
    local: TelemetrySnapshot
) {
    fun fmtNum(v: Double?, dec: Int = 2): String = when {
        v == null || !v.isFinite() -> "—"
        dec == 0 -> "%.0f".format(Locale.US, v)
        else -> "%.${dec}f".format(Locale.US, v)
    }

    val numericRows = listOf(
        Triple("STRUCT", "STRUCT", 0),
        Triple("TACT", "TACT", 0),
        Triple("INV", "INV", 0),
        Triple("CROWD", "CROWD", 0),
        Triple("TRADE", "TRADE", 0),
        Triple("SMPE", "SMPE_RATIO", 2),
        Triple("OI Δ%", "OI_DELTA_PCT", 2),
        Triple("Delta%", "DELTA_PCT", 2),
        Triple("Effort", "EFFORT_RATIO", 2),
        Triple("VALT", "VOL_SCALE", 2),
        Triple("Basis%", "MARK_INDEX_BASIS", 3),
        Triple("Fund%", "FUNDING_RATE", 4)
    )
    val enumRows = listOf(
        "Stage" to "CONFIRMED_STAGE",
        "OI Reg" to "OI_REGIME",
        "Flow" to "FLOW_REGIME",
        "Intent" to "INTENT",
        "Tier" to "TRADEABILITY_TIER"
    )

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = BgDark,
        border = BorderStroke(1.dp, BorderDark),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(modifier = Modifier.fillMaxWidth()) {
                Text("Metric", color = TextSec, fontSize = 9.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1.1f))
                Text("Local V5", color = BullGreen, fontSize = 9.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1.5f))
            }
            HorizontalDivider(color = BorderDark)
            for ((label, key, dec) in numericRows) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(label, color = TextSec, fontSize = 9.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1.1f))
                    Text(fmtNum(local.numericValues[key], dec), color = TextPri, fontSize = 9.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1.5f))
                }
            }
            HorizontalDivider(color = BorderDark)
            for ((label, key) in enumRows) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    Text(label, color = TextSec, fontSize = 8.5.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(0.9f))
                    Text(local.enumValues[key] ?: "—", color = TextPri, fontSize = 8.5.sp, maxLines = 1, modifier = Modifier.weight(1.7f))
                }
            }
            if (local.missingFields.isNotEmpty()) {
                HorizontalDivider(color = BorderDark)
                Text(
                    "Missing (${local.missingFields.size}): ${local.missingFields.take(6).joinToString(", ")}${if (local.missingFields.size > 6) "…" else ""}",
                    color = WarnAmber,
                    fontSize = 8.5.sp
                )
            }
            Text(
                "Schema: ${local.schemaVersion} · ${local.methodologyTag}",
                color = TextSec,
                fontSize = 8.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}


