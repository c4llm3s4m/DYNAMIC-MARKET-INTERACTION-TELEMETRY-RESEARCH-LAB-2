package com.siam.dmiatrl2.ui.rules

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.harvester.AllowedExportType
import com.siam.dmiatrl2.core.harvester.OutcomeStatus
import com.siam.dmiatrl2.core.harvester.ResearchFilterState
import com.siam.dmiatrl2.core.harvester.ResearchListFilters
import com.siam.dmiatrl2.core.rules.ConditionOp
import com.siam.dmiatrl2.core.rules.EvaluationSource
import com.siam.dmiatrl2.core.rules.FieldValueType
import com.siam.dmiatrl2.core.rules.ResearchRule
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.rules.RuleEvaluationRunReport
import com.siam.dmiatrl2.core.rules.RuleLogicOp
import com.siam.dmiatrl2.core.rules.RuleMatchMode
import com.siam.dmiatrl2.core.rules.TelemetryCategory
import com.siam.dmiatrl2.core.rules.TelemetryFieldCatalog
import com.siam.dmiatrl2.core.harvester.LocalMlHarvestStore
import com.siam.dmiatrl2.core.market.MarketUniverseSelector
import com.siam.dmiatrl2.core.market.ScanScopeMode
import java.util.Locale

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
 * Scanner-equivalent **Rule Studio & Telemetry Harvester** full-screen sheet.
 * Tabs: Rules, Events, Outcomes, ML Harvest (NO PaperBot tab/execution).
 * Exports strictly restricted to TRAJECTORY_EXPORT and ML_HARVEST_EXPORT.
 */
@Composable
fun RuleStudioSheet(
    viewModel: RuleStudioViewModel,
    onDismiss: () -> Unit,
    onJumpToChartMatch: (symbol: String, timeframe: ChartTimeframe, barOpenTimeMs: Long?) -> Unit = { _, _, _ -> }
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "harvest.csv"
            viewModel.importHarvestArchiveUri(uri, name)
        }
    }
    val trajExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) viewModel.exportToUri(AllowedExportType.TRAJECTORY_EXPORT, uri)
    }
    val harvestExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) viewModel.exportToUri(AllowedExportType.ML_HARVEST_EXPORT, uri)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(BgDark)
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars)
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(PanelDark)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Rule Studio & Harvester", color = TextPri, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    val hc = when {
                        state.scheduler.isScanningNow -> WarnAmber
                        state.scheduler.isRunning -> BullGreen
                        state.scheduler.latestSnapshots.isNotEmpty() -> AccentCyan
                        else -> TextSec
                    }
                    Text(
                        "Local: ${state.scheduler.statusNote} · ${state.scheduler.effectiveSymbols().size} sym · ${state.scheduler.timeframes.size} TF",
                        color = hc, fontSize = 10.sp, maxLines = 1
                    )
                }
                IconButton(onClick = { viewModel.scanOnce() }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Scan Once", tint = AccentCyan)
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "Close Studio", tint = TextSec)
                }
            }

            // Tab Strip (NO PaperBot)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(PanelDark)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                StudioTab.entries.forEach { tab ->
                    val sel = state.activeTab == tab
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (sel) AccentCyan.copy(alpha = 0.2f) else BgDark,
                        border = BorderStroke(1.dp, if (sel) AccentCyan else BorderDark),
                        modifier = Modifier.clickable { viewModel.selectTab(tab) }
                    ) {
                        Text(
                            tab.label,
                            color = if (sel) AccentCyan else TextSec,
                            fontSize = 11.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
            }

            if (state.isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp), color = AccentCyan, trackColor = BorderDark)
            }
            state.notice?.let { msg ->
                Text(msg, color = AccentCyan, fontSize = 10.sp, modifier = Modifier.fillMaxWidth().background(PanelDark).padding(horizontal = 12.dp, vertical = 4.dp))
            }
            HorizontalDivider(color = BorderDark)

            // Tab body
            when (state.activeTab) {
                StudioTab.RULES -> RulesTabContent(state, viewModel)
                StudioTab.EVENTS -> EventsTabContent(state, viewModel)
                StudioTab.OUTCOMES -> OutcomesTabContent(state, viewModel)
                StudioTab.ML_HARVEST -> MlHarvestTabContent(
                    state = state,
                    viewModel = viewModel,
                    onPickImport = { importLauncher.launch(arrayOf("text/csv", "text/comma-separated-values", "application/zip", "*/*")) },
                    onExportTrajectories = { trajExportLauncher.launch("dmiatrl2_trajectories.csv") },
                    onExportHarvest = { harvestExportLauncher.launch("dmiatrl2_ml_harvest.csv") }
                )
            }
        }
    }

    state.selectedTrajectoryEvent?.let { ev ->
        TrajectoryTableDialog(
            event = ev,
            onCreateRuleFromRow = { pt -> viewModel.seedMethod3FromTrajectoryPoint(ev, pt) },
            onDismiss = { viewModel.dismissTrajectory() }
        )
    }

    state.lastEvaluationReport?.let { report ->
        EvaluationReportDialog(
            report = report,
            onSeedMethod3 = { snap ->
                viewModel.dismissEvaluationReport()
                viewModel.seedMethod3FromSnapshot(snap)
            },
            onJumpToChart = { sym, tfStr, barOpenMs ->
                val tf = ChartTimeframe.entries.firstOrNull { it.apiValue.equals(tfStr, ignoreCase = true) }
                    ?: ChartTimeframe.M15
                viewModel.dismissEvaluationReport()
                onJumpToChartMatch(sym, tf, barOpenMs.takeIf { it > 0L })
            },
            onDismiss = { viewModel.dismissEvaluationReport() }
        )
    }
}

@Composable
private fun RulesTabContent(state: RuleStudioUiState, viewModel: RuleStudioViewModel) {
    var watchlistInput by remember(state.scheduler.watchlist) {
        mutableStateOf(state.scheduler.watchlist.joinToString(", "))
    }
    Column(modifier = Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Local multi-timeframe scheduler control bar (foreground-scoped, manual Start/Pause/Scan Once)
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = PanelDark,
            border = BorderStroke(1.dp, if (state.scheduler.isRunning) BullGreen else BorderDark),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "Local Scanner",
                        color = if (state.scheduler.isRunning) BullGreen else AccentCyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        state.scheduler.statusNote,
                        color = TextSec,
                        fontSize = 9.sp,
                        maxLines = 1
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = {
                            if (state.scheduler.isRunning) viewModel.pauseScheduler()
                            else {
                                if (state.scheduler.scopeMode == ScanScopeMode.CUSTOM_WATCHLIST) {
                                    viewModel.setWatchlistFromCsv(watchlistInput)
                                }
                                viewModel.startScheduler()
                            }
                        }
                    ) {
                        Text(if (state.scheduler.isRunning) "Pause" else "Start", fontSize = 11.sp)
                    }
                    if (state.scheduler.isScanningNow) {
                        OutlinedButton(onClick = { viewModel.cancelScan() }) {
                            Text("Cancel", fontSize = 11.sp, color = BearRed)
                        }
                    } else {
                        OutlinedButton(onClick = {
                            if (state.scheduler.scopeMode == ScanScopeMode.CUSTOM_WATCHLIST) {
                                viewModel.setWatchlistFromCsv(watchlistInput)
                            }
                            viewModel.scanOnce()
                        }) {
                            Text("Scan Once", fontSize = 11.sp, color = BullGreen)
                        }
                    }
                    listOf(ChartTimeframe.M1, ChartTimeframe.M5, ChartTimeframe.M15, ChartTimeframe.H1).forEach { tf ->
                        val active = tf in state.scheduler.timeframes
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = if (active) AccentCyan.copy(alpha = 0.2f) else BgDark,
                            border = BorderStroke(1.dp, if (active) AccentCyan else BorderDark),
                            modifier = Modifier.clickable { viewModel.toggleSchedulerTimeframe(tf) }
                        ) {
                            Text(
                                tf.label,
                                color = if (active) AccentCyan else TextSec,
                                fontSize = 10.sp,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
                // Progress bar during multi-symbol sweeps
                if (state.scheduler.isScanningNow && state.scheduler.totalInCycle > 0) {
                    val frac = (state.scheduler.scannedInCycle.toFloat() / state.scheduler.totalInCycle.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { frac },
                        modifier = Modifier.fillMaxWidth().height(3.dp),
                        color = BullGreen,
                        trackColor = BorderDark
                    )
                }
                // Scan Scope selector (Custom unlimited / Top-N by 24h vol / Active Universe)
                val uniCount = state.scheduler.universeSymbols.size
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Scope:", color = TextSec, fontSize = 9.5.sp)
                    ScanScopeMode.entries.forEach { mode ->
                        val sel = state.scheduler.scopeMode == mode
                        val label = when (mode) {
                            ScanScopeMode.CUSTOM_WATCHLIST -> "Custom (${state.scheduler.watchlist.size})"
                            ScanScopeMode.TOP_BY_VOLUME -> "Top ${state.scheduler.topNCount}"
                            ScanScopeMode.FULL_UNIVERSE -> if (uniCount > 0) "Universe ($uniCount)" else "Universe"
                        }
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = if (sel) BullGreen.copy(alpha = 0.2f) else BgDark,
                            border = BorderStroke(1.dp, if (sel) BullGreen else BorderDark),
                            modifier = Modifier.clickable { viewModel.setScanScopeMode(mode) }
                        ) {
                            Text(
                                label,
                                color = if (sel) BullGreen else TextSec,
                                fontSize = 9.5.sp,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = BgDark,
                        border = BorderStroke(1.dp, AccentCyan.copy(alpha = 0.6f)),
                        modifier = Modifier.clickable(enabled = !state.scheduler.isRefreshingUniverse) {
                            viewModel.refreshUniverse()
                        }
                    ) {
                        Text(
                            if (state.scheduler.isRefreshingUniverse) "Refreshing…" else "↻ Universe",
                            color = if (state.scheduler.isRefreshingUniverse) WarnAmber else AccentCyan,
                            fontSize = 9.5.sp,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                }
                when (state.scheduler.scopeMode) {
                    ScanScopeMode.CUSTOM_WATCHLIST -> {
                        OutlinedTextField(
                            value = watchlistInput,
                            onValueChange = { watchlistInput = it },
                            label = { Text("Watchlist (comma-separated, unlimited)", fontSize = 10.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    ScanScopeMode.TOP_BY_VOLUME -> {
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Top N:", color = TextSec, fontSize = 9.5.sp)
                            MarketUniverseSelector.TOP_N_PRESETS.forEach { n ->
                                val sel = state.scheduler.topNCount == n
                                Surface(
                                    shape = RoundedCornerShape(5.dp),
                                    color = if (sel) AccentCyan.copy(alpha = 0.2f) else BgDark,
                                    border = BorderStroke(1.dp, if (sel) AccentCyan else BorderDark),
                                    modifier = Modifier.clickable { viewModel.setTopNCount(n) }
                                ) {
                                    Text(
                                        "$n",
                                        color = if (sel) AccentCyan else TextSec,
                                        fontSize = 9.5.sp,
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                }
                            }
                            if (uniCount == 0) {
                                Text("Tap ↻ Universe first", color = WarnAmber, fontSize = 9.sp)
                            }
                        }
                    }
                    ScanScopeMode.FULL_UNIVERSE -> {
                        Text(
                            if (uniCount > 0) "Sweeps all $uniCount active USDT-M perpetuals via rate limiter (soft 1800, pause 2000, Retry-After on 429/418)."
                            else "No discovered universe cached yet — tap ↻ Universe.",
                            color = if (uniCount > 0) TextSec else WarnAmber,
                            fontSize = 9.sp
                        )
                    }
                }
                RecordingConfigEditorRow(
                    config = state.recordingConfig,
                    onApply = viewModel::updateRecordingConfig
                )
                if (state.scheduler.latestSnapshots.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        state.scheduler.latestSnapshots.take(8).forEach { snap ->
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = BgDark,
                                border = BorderStroke(1.dp, BullGreen.copy(alpha = 0.5f)),
                                modifier = Modifier.clickable { viewModel.seedMethod3FromSnapshot(snap) }
                            ) {
                                Text(
                                    "${snap.symbol.removeSuffix("USDT")} ${snap.timeframe} · S${snap.numericValues["STRUCT"]?.toInt() ?: "-"} T${snap.numericValues["TACT"]?.toInt() ?: "-"}",
                                    color = BullGreen,
                                    fontSize = 9.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Authoring mode buttons
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedButton(onClick = { viewModel.setEditorMode(RuleEditorMode.LIST) }) {
                Text("Saved (${state.rules.size})", fontSize = 11.sp, color = if (state.editorMode == RuleEditorMode.LIST) AccentCyan else TextSec)
            }
            OutlinedButton(onClick = {
                if (state.editorMode == RuleEditorMode.LIST) viewModel.startNewJsonRule()
                else viewModel.setEditorMode(RuleEditorMode.JSON_EDITOR)
            }) {
                Text("JSON Editor", fontSize = 11.sp, color = AccentCyan)
            }
            OutlinedButton(onClick = {
                if (state.editorMode == RuleEditorMode.LIST) viewModel.startNewVisualRule()
                else viewModel.setEditorMode(RuleEditorMode.VISUAL_BUILDER)
            }) {
                Text("Visual Builder", fontSize = 11.sp, color = BullGreen)
            }
            OutlinedButton(onClick = { viewModel.setEditorMode(RuleEditorMode.TELEMETRY_DRAFT) }) {
                Text("From Telemetry", fontSize = 11.sp, color = WarnAmber)
            }
        }

        if (state.validationErrors.isNotEmpty()) {
            Surface(shape = RoundedCornerShape(6.dp), color = BearRed.copy(alpha = 0.14f), border = BorderStroke(1.dp, BearRed)) {
                Column(modifier = Modifier.padding(8.dp)) {
                    state.validationErrors.forEach { err ->
                        Text("• $err", color = BearRed, fontSize = 10.sp)
                    }
                }
            }
        }

        when (state.editorMode) {
            RuleEditorMode.LIST -> {
                if (state.rules.isEmpty()) {
                    Text(
                        "No saved rules yet. Use JSON Editor, Visual Builder, or Telemetry-Based Creation (saves DISABLED by default).",
                        color = TextSec, fontSize = 12.sp, modifier = Modifier.padding(vertical = 12.dp)
                    )
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(state.rules, key = { it.id }) { r ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = PanelDark,
                                border = BorderStroke(1.dp, BorderDark),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(r.name, color = TextPri, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                        DirectionBadge(r.direction)
                                        Switch(checked = r.enabled, onCheckedChange = { viewModel.toggleRuleEnabled(r) })
                                    }
                                    val modeLbl = if (r.matchMode == RuleMatchMode.SIMILARITY) "SIM>=${r.minMatchPct}%" else "EXACT"
                                    Text(
                                        "rev.${r.revision} · $modeLbl · ${r.authoringPath.label} · TF=${r.timeframeScope?.label ?: "ANY"} · ${r.groups.sumOf { it.conditions.count { c -> c.enabled } }} conds" +
                                            (r.provenance?.relativeStepLabel?.let { " · from $it" } ?: ""),
                                        color = TextSec, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        TextButton(onClick = { viewModel.runEvaluation(r, EvaluationSource.LIVE_SNAPSHOTS) }) { Text("Run Local", fontSize = 10.sp, color = BullGreen) }
                                        TextButton(onClick = { viewModel.runEvaluation(r, EvaluationSource.PERSISTED_HARVEST) }) { Text("Replay Harvest", fontSize = 10.sp, color = WarnAmber) }
                                        TextButton(onClick = { viewModel.editExistingRule(r, asJson = false) }) { Text("Edit Visual", fontSize = 10.sp, color = AccentCyan) }
                                        TextButton(onClick = { viewModel.editExistingRule(r, asJson = true) }) { Text("Edit JSON", fontSize = 10.sp, color = TextPri) }
                                        TextButton(onClick = { viewModel.duplicateRule(r) }) { Text("Duplicate", fontSize = 10.sp, color = BullGreen) }
                                        IconButton(onClick = { viewModel.deleteRule(r) }) {
                                            Icon(Icons.Default.Delete, contentDescription = "Delete", tint = BearRed)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            RuleEditorMode.JSON_EDITOR -> {
                Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Method 1: Manual JSON Editor (canonical ResearchRule)", color = AccentCyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = state.jsonDraftText,
                        onValueChange = viewModel::updateJsonText,
                        modifier = Modifier.fillMaxWidth().height(340.dp),
                        textStyle = androidx.compose.ui.text.TextStyle(color = TextPri, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                    )
                    Button(onClick = { viewModel.saveFromJsonEditor() }) { Text("Validate & Save Rule") }
                }
            }

            RuleEditorMode.VISUAL_BUILDER -> {
                VisualBuilderBody(state, viewModel)
            }

            RuleEditorMode.TELEMETRY_DRAFT -> {
                TelemetryMethod3Body(state, viewModel)
            }
        }
    }
}

@Composable
private fun VisualBuilderBody(state: RuleStudioUiState, viewModel: RuleStudioViewModel) {
    val draft = state.draftRule
    var showAddFieldForGroup by remember { mutableStateOf<String?>(null) }
    var cooldownText by remember(draft.id) { mutableStateOf(draft.cooldownScans.toString()) }
    var horizonText by remember(draft.id) { mutableStateOf(draft.trackOutcomeMinutes.toString()) }

    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Method 2: Visual Builder", color = BullGreen, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = if (draft.enabled) BullGreen.copy(alpha = 0.16f) else BorderDark,
                border = BorderStroke(1.dp, if (draft.enabled) BullGreen else TextSec.copy(alpha = 0.4f))
            ) {
                Text(
                    if (draft.enabled) "ENABLED" else "DISABLED",
                    color = if (draft.enabled) BullGreen else TextSec,
                    fontSize = 9.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
        OutlinedTextField(
            value = draft.name,
            onValueChange = { name -> viewModel.updateDraftRule { it.copy(name = name) } },
            label = { Text("Rule Name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        DirectionAndScopeRow(draft.direction, draft.timeframeScope, draft.rootLogic,
            onDirection = { d -> viewModel.updateDraftRule { it.copy(direction = d) } },
            onTimeframe = { tf -> viewModel.updateDraftRule { it.copy(timeframeScope = tf) } },
            onLogic = { l -> viewModel.updateDraftRule { it.copy(rootLogic = l) } }
        )
        SymbolScopeToggleRow(
            symbolScope = draft.symbolScope,
            sourceSymbol = draft.provenance?.symbol,
            onChange = { next -> viewModel.updateDraftRule { it.copy(symbolScope = next) } }
        )
        MatchModeSelectorRow(
            matchMode = draft.matchMode,
            minMatchPct = draft.minMatchPct,
            onMode = { mode -> viewModel.updateDraftRule { it.copy(matchMode = mode) } },
            onMinPct = { pct -> viewModel.updateDraftRule { it.copy(minMatchPct = pct) } }
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = cooldownText,
                onValueChange = { raw ->
                    cooldownText = raw
                    raw.toIntOrNull()?.let { v -> viewModel.updateDraftRule { r -> r.copy(cooldownScans = v) } }
                },
                label = { Text("Cooldown", fontSize = 9.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = horizonText,
                onValueChange = { raw ->
                    horizonText = raw
                    raw.toIntOrNull()?.let { v -> viewModel.updateDraftRule { r -> r.copy(trackOutcomeMinutes = v) } }
                },
                label = { Text("Horizon (m)", fontSize = 9.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Switch(checked = draft.enabled, onCheckedChange = { en -> viewModel.updateDraftRule { it.copy(enabled = en) } })
        }

        // Groups with explicit AND/OR combinators
        draft.groups.forEachIndexed { idx, grp ->
            if (idx > 0) {
                Text("── ${draft.rootLogic.name} ──", color = WarnAmber, fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.CenterHorizontally))
            }
            Surface(shape = RoundedCornerShape(8.dp), color = PanelDark, border = BorderStroke(1.dp, BorderDark), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Group ${idx + 1}", color = AccentCyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        RuleLogicOp.entries.forEach { logic ->
                            val sel = grp.logic == logic
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = if (sel) WarnAmber.copy(alpha = 0.22f) else BgDark,
                                border = BorderStroke(1.dp, if (sel) WarnAmber else BorderDark),
                                modifier = Modifier.clickable { viewModel.setGroupLogic(grp.id, logic) }
                            ) {
                                Text(logic.name, color = if (sel) WarnAmber else TextSec, fontSize = 9.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                            }
                        }
                        if (draft.groups.size > 1) {
                            IconButton(onClick = { viewModel.removeGroup(grp.id) }) {
                                Icon(Icons.Default.Delete, contentDescription = "Remove group", tint = BearRed)
                            }
                        }
                    }

                    grp.conditions.forEach { c ->
                        InlineConditionEditor(
                            condition = c,
                            rawError = state.rawConditionErrors[c.id],
                            onToggleEnabled = { viewModel.toggleCondition(grp.id, c.id) },
                            onUpdate = { transform -> viewModel.updateCondition(grp.id, c.id, transform) },
                            onRawError = { err -> viewModel.setConditionRawError(c.id, err) },
                            onRemove = { viewModel.removeCondition(grp.id, c.id) }
                        )
                    }

                    OutlinedButton(onClick = { showAddFieldForGroup = grp.id }) {
                        Text("+ Add Condition", fontSize = 10.sp, color = AccentCyan)
                    }
                    DropdownMenu(expanded = showAddFieldForGroup == grp.id, onDismissRequest = { showAddFieldForGroup = null }) {
                        TelemetryFieldCatalog.ALL.forEach { spec ->
                            DropdownMenuItem(
                                text = { Text("${spec.category.label} · ${spec.label}", fontSize = 11.sp) },
                                onClick = {
                                    showAddFieldForGroup = null
                                    viewModel.addConditionFromCatalog(spec.id, targetGroupId = grp.id)
                                }
                            )
                        }
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { viewModel.addGroup(RuleLogicOp.AND) }) { Text("+ AND Group", fontSize = 10.sp, color = AccentCyan) }
            OutlinedButton(onClick = { viewModel.addGroup(RuleLogicOp.OR) }) { Text("+ OR Group", fontSize = 10.sp, color = WarnAmber) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { viewModel.saveCurrentDraft() }) { Text("Save ResearchRule") }
            OutlinedButton(onClick = { viewModel.setEditorMode(RuleEditorMode.JSON_EDITOR) }) { Text("Inspect JSON", fontSize = 11.sp) }
        }
    }
}

@Composable
private fun TelemetryMethod3Body(state: RuleStudioUiState, viewModel: RuleStudioViewModel) {
    val draft = state.draftRule
    var query by remember { mutableStateOf("") }
    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Method 3: Telemetry-Based Creation (ALWAYS saves DISABLED)", color = WarnAmber, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        if (draft.groups.all { it.conditions.isEmpty() }) {
            Text("Pick an observation to auto-load all compatible telemetry fields grouped by category:", color = TextSec, fontSize = 11.sp)
            val sources = (state.liveSnapshots + state.importedSnapshots).take(12)
            if (sources.isEmpty()) {
                Text("No local V5 or imported ML Harvest rows yet. Tap Scan Once in Rules or import a CSV/ZIP in ML Harvest.", color = TextSec, fontSize = 11.sp)
            } else {
                sources.forEach { snap ->
                    Surface(
                        shape = RoundedCornerShape(6.dp), color = PanelDark, border = BorderStroke(1.dp, BorderDark),
                        modifier = Modifier.fillMaxWidth().clickable { viewModel.seedMethod3FromSnapshot(snap) }
                    ) {
                        Text(
                            "${snap.symbol} ${snap.timeframe} · ${snap.numericValues.size} nums · ${snap.provenance.label}",
                            color = TextPri, fontSize = 11.sp, modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        } else {
            OutlinedTextField(
                value = draft.name,
                onValueChange = { name -> viewModel.updateDraftRule { it.copy(name = name) } },
                label = { Text("Draft Rule Name") }, singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            DirectionAndScopeRow(draft.direction, draft.timeframeScope, draft.rootLogic,
                onDirection = { d -> viewModel.updateDraftRule { it.copy(direction = d) } },
                onTimeframe = { tf -> viewModel.updateDraftRule { it.copy(timeframeScope = tf) } },
                onLogic = { l -> viewModel.updateDraftRule { it.copy(rootLogic = l) } }
            )
            SymbolScopeToggleRow(
                symbolScope = draft.symbolScope,
                sourceSymbol = draft.provenance?.symbol,
                onChange = { next -> viewModel.updateDraftRule { it.copy(symbolScope = next) } }
            )
            MatchModeSelectorRow(
                matchMode = draft.matchMode,
                minMatchPct = draft.minMatchPct,
                onMode = { mode -> viewModel.updateDraftRule { it.copy(matchMode = mode) } },
                onMinPct = { pct -> viewModel.updateDraftRule { it.copy(minMatchPct = pct) } }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = query, onValueChange = { query = it },
                    label = { Text("Filter fields (keeps selections)") }, singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = { viewModel.pruneQuietDefaultConditions() }) {
                    Text("Prune Quiet", fontSize = 10.sp, color = WarnAmber)
                }
            }
            val totalSelected = draft.groups.sumOf { g -> g.conditions.count { it.enabled } }
            val scopeNote = if (draft.symbolScope.isNullOrBlank()) "All Symbols (cross-symbol)" else "Only ${draft.symbolScope}"
            val modeNote = if (draft.matchMode == RuleMatchMode.SIMILARITY) "SIM >= ${draft.minMatchPct}%" else "EXACT"
            Text(
                "Selected: $totalSelected · $modeNote · Scope: $scopeNote · Provenance: ${draft.provenance?.source?.label ?: "?"}${draft.provenance?.symbol?.let { " ($it)" } ?: ""}${draft.provenance?.relativeStepLabel?.let { " [$it]" } ?: ""}",
                color = AccentCyan,
                fontSize = 10.sp
            )
            Text(
                "Note: LIVE_PRICE, QUOTE_VOL_24H & BUY/SELL_SHARE_PCT start unchecked for cross-symbol testing. Numeric bands use unit-aware BETWEEN ranges.",
                color = WarnAmber,
                fontSize = 9.sp
            )

            val q = query.trim().lowercase(Locale.US)
            draft.groups.forEach { grp ->
                val rawCat = grp.id.removePrefix("grp-").replace('_', ' ').uppercase(Locale.US)
                val catLabel = if (rawCat.all { it.isDigit() }) "GROUP $rawCat" else rawCat
                val visible = grp.conditions.filter { c ->
                    if (q.isEmpty()) true else {
                        val lbl = TelemetryFieldCatalog.find(c.fieldId)?.label?.lowercase(Locale.US).orEmpty()
                        c.fieldId.lowercase(Locale.US).contains(q) || lbl.contains(q)
                    }
                }
                if (visible.isNotEmpty()) {
                    Surface(shape = RoundedCornerShape(8.dp), color = PanelDark, border = BorderStroke(1.dp, BorderDark), modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(catLabel, color = AccentCyan, fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                TextButton(onClick = { viewModel.toggleGroupConditions(grp.id, true) }) { Text("All", fontSize = 9.sp) }
                                TextButton(onClick = { viewModel.toggleGroupConditions(grp.id, false) }) { Text("None", fontSize = 9.sp) }
                                TextButton(onClick = { viewModel.removeGroup(grp.id) }) { Text("Remove Group", fontSize = 9.sp, color = BearRed) }
                            }
                            visible.forEach { c ->
                                InlineConditionEditor(
                                    condition = c,
                                    rawError = state.rawConditionErrors[c.id],
                                    onToggleEnabled = { viewModel.toggleCondition(grp.id, c.id) },
                                    onUpdate = { transform -> viewModel.updateCondition(grp.id, c.id, transform) },
                                    onRawError = { err -> viewModel.setConditionRawError(c.id, err) },
                                    onRemove = { viewModel.removeCondition(grp.id, c.id) },
                                    compactWhenDisabled = true
                                )
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { viewModel.saveCurrentDraft(forceDisabled = true) }) { Text("Save Disabled Draft") }
                OutlinedButton(onClick = { viewModel.setEditorMode(RuleEditorMode.JSON_EDITOR) }) { Text("Inspect JSON", fontSize = 11.sp) }
            }
        }
    }
}

@Composable
private fun EventsTabContent(state: RuleStudioUiState, viewModel: RuleStudioViewModel) {
    val filtered = remember(state.events, state.eventsFilter) {
        ResearchListFilters.filterEvents(state.events, state.eventsFilter)
    }
    Column(modifier = Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${filtered.size}/${state.events.size} event(s)", color = TextSec, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        }
        CompactFilterBar(
            filter = state.eventsFilter,
            onUpdate = viewModel::updateEventsFilter
        )
        if (filtered.isEmpty()) {
            Text(
                if (state.events.isEmpty()) "No local events or trajectories recorded yet. Enable a rule and run Scan Once or Start."
                else "No events match current filter.",
                color = TextSec, fontSize = 12.sp
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(filtered, key = { it.eventId }) { ev ->
                    Surface(
                        shape = RoundedCornerShape(8.dp), color = PanelDark, border = BorderStroke(1.dp, BorderDark),
                        modifier = Modifier.fillMaxWidth().clickable { viewModel.openTrajectory(ev) }
                    ) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("${ev.symbol} · ${ev.timeframe.label}", color = TextPri, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                ev.direction?.let { DirectionBadge(it) }
                                Text(ev.recordingStatus.label, color = WarnAmber, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                            }
                            Text(
                                "${ev.ruleName ?: "Observation"} · ${ev.points.size} pts · ${ev.provenance.label}",
                                color = TextSec, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                            )
                            Text("Tap to open wide selectable t-N..t0..t+N trajectory sheet", color = AccentCyan, fontSize = 9.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OutcomesTabContent(state: RuleStudioUiState, viewModel: RuleStudioViewModel) {
    val filtered = remember(state.outcomes, state.outcomesFilter) {
        ResearchListFilters.filterOutcomes(state.outcomes, state.outcomesFilter)
    }
    Column(modifier = Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CompactFilterBar(
            filter = state.outcomesFilter,
            onUpdate = viewModel::updateOutcomesFilter
        )
        Text("${filtered.size}/${state.outcomes.size} outcome(s)", color = TextSec, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        if (filtered.isEmpty()) {
            Text(
                if (state.outcomes.isEmpty()) "No outcomes tracked yet. Trigger an enabled local rule via Scan Once or Start."
                else "No outcomes match current filter.",
                color = TextSec, fontSize = 12.sp
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(filtered, key = { it.outcomeId }) { o ->
                    val linkedTraj = remember(o.outcomeId, state.events) { viewModel.findTrajectoryForOutcome(o) }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = PanelDark,
                        border = BorderStroke(1.dp, BorderDark),
                        modifier = Modifier.fillMaxWidth().clickable {
                            if (linkedTraj != null) viewModel.openTrajectory(linkedTraj)
                            else viewModel.seedMethod3FromOutcome(o)
                        }
                    ) {
                        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("${o.symbol} ${o.timeframe.label}", color = TextPri, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                DirectionBadge(o.direction)
                                Text(o.status.label, color = if (o.status == OutcomeStatus.RESOLVED) BullGreen else WarnAmber, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                            }
                            if (!o.ruleName.isNullOrBlank()) {
                                Text(o.ruleName, color = TextSec, fontSize = 10.sp)
                            }
                            val retText = if (o.direction == RuleDirection.NEUTRAL) {
                                "Raw move: ${o.rawReturnPct?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—"} (neutral — no win/loss)"
                            } else {
                                "Dir return: ${o.directionalReturnPct?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—"} (raw ${o.rawReturnPct?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—"})"
                            }
                            Text("Entry ${o.entryPrice} → ${o.exitPrice ?: o.currentPrice} · $retText", color = TextSec, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                            val mfeStr = o.mfePct?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—"
                            val maeStr = o.maePct?.let { String.format(Locale.US, "%+.2f%%", it) } ?: "—"
                            val tMfeStr = o.minutesToMfe?.let { String.format(Locale.US, "%.0fm", it) } ?: "—"
                            val tMaeStr = o.minutesToMae?.let { String.format(Locale.US, "%.0fm", it) } ?: "—"
                            Text("MFE $mfeStr ($tMfeStr) · MAE $maeStr ($tMaeStr)", color = AccentCyan, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                            if (o.missingFields.isNotEmpty()) {
                                Text("Missing: ${o.missingFields.joinToString(", ")}", color = WarnAmber, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                            }
                            if (!o.incompleteReason.isNullOrBlank()) {
                                Text("Incomplete: ${o.incompleteReason}", color = BearRed, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                            } else if (o.gapDetected && !o.coverageNote.isNullOrBlank()) {
                                Text("Gap: ${o.coverageNote}", color = WarnAmber, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
                            }
                            val provLabel = linkedTraj?.provenance?.label
                                ?: if (o.outcomeId.startsWith("out-local-")) "Local Engine" else "Imported Archive"
                            Text(
                                "$provLabel · " + if (linkedTraj != null) "Tap to open trajectory (${linkedTraj.points.size} pts)" else "Tap to seed Method 3",
                                color = if (linkedTraj != null) BullGreen else TextSec, fontSize = 9.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactFilterBar(
    filter: ResearchFilterState,
    onUpdate: ((ResearchFilterState) -> ResearchFilterState) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        OutlinedTextField(
            value = filter.symbolQuery,
            onValueChange = { q -> onUpdate { it.copy(symbolQuery = q) } },
            label = { Text("Filter symbol or rule", fontSize = 10.sp) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RuleDirection.entries.forEach { d ->
                val sel = filter.direction == d
                Surface(
                    shape = RoundedCornerShape(5.dp),
                    color = if (sel) AccentCyan.copy(alpha = 0.2f) else BgDark,
                    border = BorderStroke(1.dp, if (sel) AccentCyan else BorderDark),
                    modifier = Modifier.clickable { onUpdate { it.copy(direction = if (sel) null else d) } }
                ) {
                    Text(d.label, color = if (sel) AccentCyan else TextSec, fontSize = 9.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp))
                }
            }
            ChartTimeframe.entries.forEach { tf ->
                val sel = filter.timeframe == tf
                Surface(
                    shape = RoundedCornerShape(5.dp),
                    color = if (sel) BullGreen.copy(alpha = 0.2f) else BgDark,
                    border = BorderStroke(1.dp, if (sel) BullGreen else BorderDark),
                    modifier = Modifier.clickable { onUpdate { it.copy(timeframe = if (sel) null else tf) } }
                ) {
                    Text(tf.label, color = if (sel) BullGreen else TextSec, fontSize = 9.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp))
                }
            }
            if (filter.isActive) {
                TextButton(onClick = { onUpdate { ResearchFilterState() } }) {
                    Text("Clear", fontSize = 9.sp, color = BearRed)
                }
            }
        }
    }
}

@Composable
private fun EvaluationReportDialog(
    report: RuleEvaluationRunReport,
    onSeedMethod3: (com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot) -> Unit,
    onJumpToChart: (symbol: String, timeframe: String, barOpenTimeMs: Long) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(BgDark)
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().background(PanelDark).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Evaluation Report: ${report.ruleName}", color = TextPri, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    val repMode = if (report.matchMode == RuleMatchMode.SIMILARITY) "SIM>=${report.minMatchPct}%" else "EXACT"
                    Text("rev.${report.ruleRevision} · $repMode · ${report.source.label} · ${report.ruleDirection.label} · Scope: ${report.symbolScopeLabel}", color = AccentCyan, fontSize = 10.sp)
                }
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "Close report", tint = TextSec) }
            }
            HorizontalDivider(color = BorderDark)
            Column(modifier = Modifier.weight(1f).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(shape = RoundedCornerShape(8.dp), color = PanelDark, border = BorderStroke(1.dp, BorderDark), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Rows scanned: ${report.totalRowsScanned} · Matches: ${report.matches.size}", color = TextPri, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "Symbols: ${report.symbolsMatched} matched / ${report.symbolsScanned} scanned (${report.symbolsSkippedMissing} missing)",
                            color = AccentCyan,
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Text("Cooldown suppressed: ${report.suppressedByCooldown} · Missing-field skips: ${report.skippedDueToMissingFields}", color = WarnAmber, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        if (report.matchesBySymbol.isNotEmpty()) {
                            Text("Tap a symbol chip to jump to its matching bar:", color = TextSec, fontSize = 9.sp)
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                report.matchesBySymbol.entries.forEach { (sym, count) ->
                                    val firstMatch = report.matches.firstOrNull { it.snapshot.symbol == sym }
                                    Surface(
                                        shape = RoundedCornerShape(5.dp),
                                        color = BullGreen.copy(alpha = 0.16f),
                                        border = BorderStroke(1.dp, BullGreen.copy(alpha = 0.6f)),
                                        modifier = Modifier.clickable {
                                            if (firstMatch != null) {
                                                onJumpToChart(
                                                    firstMatch.snapshot.symbol,
                                                    firstMatch.snapshot.timeframe,
                                                    firstMatch.snapshot.barOpenTimeMs
                                                )
                                            }
                                        }
                                    ) {
                                        Text(
                                            "$sym=$count ↗",
                                            color = BullGreen,
                                            fontSize = 9.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }
                        }
                        if (report.matchesByTimeframe.isNotEmpty()) {
                            Text("By TF: ${report.matchesByTimeframe.entries.joinToString { "${it.key}=${it.value}" }}", color = AccentCyan, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        }
                        if (report.missingFieldCounts.isNotEmpty()) {
                            Text("Missing fields: ${report.missingFieldCounts.entries.take(8).joinToString { "${it.key}(${it.value})" }}", color = BearRed, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
                if (report.matches.isEmpty()) {
                    Text("No matching observations found in ${report.source.label}.", color = TextSec, fontSize = 12.sp)
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(report.matches, key = { it.snapshot.observationId }) { m ->
                            Surface(
                                shape = RoundedCornerShape(8.dp), color = PanelDark, border = BorderStroke(1.dp, BorderDark),
                                modifier = Modifier.fillMaxWidth().clickable {
                                    onJumpToChart(m.snapshot.symbol, m.snapshot.timeframe, m.snapshot.barOpenTimeMs)
                                }
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text("${m.snapshot.symbol} · ${m.snapshot.timeframe}", color = TextPri, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                            val pctStr = String.format(Locale.US, "%.1f%%", m.matchPct)
                                            Text("${m.matchedConditions}/${m.evaluatedConditions} ($pctStr) · ${m.snapshot.provenance.label}", color = TextSec, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                                        }
                                        OutlinedButton(onClick = {
                                            onJumpToChart(m.snapshot.symbol, m.snapshot.timeframe, m.snapshot.barOpenTimeMs)
                                        }) {
                                            Text("Chart", fontSize = 10.sp, color = BullGreen)
                                        }
                                        OutlinedButton(onClick = { onSeedMethod3(m.snapshot) }) {
                                            Text("Draft", fontSize = 10.sp, color = AccentCyan)
                                        }
                                    }
                                    if (m.failedConditions.isNotEmpty()) {
                                        Text(
                                            "Failed: ${m.failedConditions.take(4).joinToString("; ")}${if (m.failedConditions.size > 4) "…" else ""}",
                                            color = WarnAmber, fontSize = 8.5.sp, fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MlHarvestTabContent(
    state: RuleStudioUiState,
    viewModel: RuleStudioViewModel,
    onPickImport: () -> Unit,
    onExportTrajectories: () -> Unit,
    onExportHarvest: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize().padding(10.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(shape = RoundedCornerShape(8.dp), color = PanelDark, border = BorderStroke(1.dp, BorderDark), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Standalone ML Harvest Archive", color = AccentCyan, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Local schema: ${LocalMlHarvestStore.ARCHIVE_SCHEMA_TAG} (explicit schemaVersion, provenance & missingFields)",
                    color = TextPri, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                )
                Text(
                    "Offline .csv/.zip import validates headers by name and tags SCANNER_IMPORTED_ARCHIVE.",
                    color = TextSec, fontSize = 10.sp
                )
                Text("Local & imported snapshots in DB: ${state.totalSnapshotCount}", color = BullGreen, fontSize = 11.sp)
            }
        }

        val st = state.storageSummary
        Surface(shape = RoundedCornerShape(8.dp), color = PanelDark, border = BorderStroke(1.dp, if (st.writeBlockedByLowSpace) BearRed else BorderDark), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Local Storage & Retention", color = if (st.writeBlockedByLowSpace) BearRed else BullGreen, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Daily archives: ${st.archiveFileCount} file(s) (${st.archiveTotalBytes / 1024} KB) · Research DB: ${st.sqliteDbBytes / 1024} KB",
                    color = TextPri, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                )
                Text(
                    "Free space: ${st.freeSpaceMb} MB (guard min ${st.minFreeSpaceMb} MB) · Retention: ${st.retentionDays}d" +
                        (st.oldestUtcDate?.let { " · Oldest: $it" } ?: ""),
                    color = if (st.writeBlockedByLowSpace) BearRed else TextSec,
                    fontSize = 10.sp, fontFamily = FontFamily.Monospace
                )
                if (st.writeBlockedByLowSpace) {
                    Text("Low free space — new ML Harvest writes are paused until space is freed.", color = BearRed, fontSize = 10.sp)
                }
                OutlinedButton(onClick = { viewModel.pruneOldData() }) {
                    Text("Prune Old Data (>${st.retentionDays}d)", fontSize = 11.sp, color = WarnAmber)
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onPickImport) { Text("Import CSV / ZIP", fontSize = 11.sp) }
        }

        HorizontalDivider(color = BorderDark)
        Text("Permitted Exports (STRICTLY RESTRICTED)", color = WarnAmber, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Text("Only Trajectory Export and ML Harvest Export are allowed in DMIATRL2.", color = TextSec, fontSize = 10.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onExportTrajectories) {
                Text(AllowedExportType.TRAJECTORY_EXPORT.label, fontSize = 11.sp, color = AccentCyan)
            }
            OutlinedButton(onClick = onExportHarvest) {
                Text(AllowedExportType.ML_HARVEST_EXPORT.label, fontSize = 11.sp, color = BullGreen)
            }
        }
    }
}

@Composable
private fun DirectionBadge(direction: RuleDirection) {
    val col = when (direction) {
        RuleDirection.BULLISH -> BullGreen
        RuleDirection.BEARISH -> BearRed
        RuleDirection.NEUTRAL -> TextSec
    }
    Surface(shape = RoundedCornerShape(4.dp), color = col.copy(alpha = 0.16f), border = BorderStroke(1.dp, col.copy(alpha = 0.5f))) {
        Text(direction.label, color = col, fontSize = 9.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp))
    }
}

@Composable
private fun DirectionAndScopeRow(
    direction: RuleDirection,
    tf: ChartTimeframe?,
    logic: RuleLogicOp,
    onDirection: (RuleDirection) -> Unit,
    onTimeframe: (ChartTimeframe?) -> Unit,
    onLogic: (RuleLogicOp) -> Unit
) {
    Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        RuleDirection.entries.forEach { d ->
            val sel = direction == d
            Surface(
                shape = RoundedCornerShape(5.dp),
                color = if (sel) AccentCyan.copy(alpha = 0.2f) else BgDark,
                border = BorderStroke(1.dp, if (sel) AccentCyan else BorderDark),
                modifier = Modifier.clickable { onDirection(d) }
            ) {
                Text(d.label, color = if (sel) AccentCyan else TextSec, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
        Spacer(modifier = Modifier.padding(2.dp))
        RuleLogicOp.entries.forEach { l ->
            val sel = logic == l
            Surface(
                shape = RoundedCornerShape(5.dp),
                color = if (sel) WarnAmber.copy(alpha = 0.2f) else BgDark,
                border = BorderStroke(1.dp, if (sel) WarnAmber else BorderDark),
                modifier = Modifier.clickable { onLogic(l) }
            ) {
                Text(l.name, color = if (sel) WarnAmber else TextSec, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
        ChartTimeframe.entries.forEach { candidate ->
            val sel = tf == candidate
            Surface(
                shape = RoundedCornerShape(5.dp),
                color = if (sel) BullGreen.copy(alpha = 0.2f) else BgDark,
                border = BorderStroke(1.dp, if (sel) BullGreen else BorderDark),
                modifier = Modifier.clickable { onTimeframe(if (sel) null else candidate) }
            ) {
                Text(candidate.label, color = if (sel) BullGreen else TextSec, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp))
            }
        }
    }
}

@Composable
private fun RecordingConfigEditorRow(
    config: com.siam.dmiatrl2.core.harvester.BoundedRecordingConfig,
    onApply: (pre: Int, post: Int, intervalSec: Int) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    var preText by remember(config.preTriggerPoints) { mutableStateOf(config.preTriggerPoints.toString()) }
    var postText by remember(config.postTriggerPoints) { mutableStateOf(config.postTriggerPoints.toString()) }
    var intText by remember(config.samplingIntervalMs) { mutableStateOf((config.samplingIntervalMs / 1_000L).toString()) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                "Recording Config: PRE=${config.preTriggerPoints} · POST=${config.postTriggerPoints} · Δt=${config.samplingIntervalMs / 1_000L}s",
                color = TextSec,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f)
            )
            Text(
                if (expanded) "Hide" else "Edit",
                color = AccentCyan,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        if (expanded) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = preText,
                    onValueChange = { preText = it.filter { ch -> ch.isDigit() } },
                    label = { Text("PRE", fontSize = 9.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = postText,
                    onValueChange = { postText = it.filter { ch -> ch.isDigit() } },
                    label = { Text("POST", fontSize = 9.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = intText,
                    onValueChange = { intText = it.filter { ch -> ch.isDigit() } },
                    label = { Text("Sec", fontSize = 9.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = {
                    val pre = preText.toIntOrNull() ?: config.preTriggerPoints
                    val post = postText.toIntOrNull() ?: config.postTriggerPoints
                    val sec = intText.toIntOrNull() ?: (config.samplingIntervalMs / 1_000L).toInt()
                    onApply(pre, post, sec)
                    expanded = false
                }) {
                    Text("Apply", fontSize = 10.sp, color = BullGreen)
                }
            }
        }
    }
}

@Composable
private fun SymbolScopeToggleRow(
    symbolScope: String?,
    sourceSymbol: String?,
    onChange: (String?) -> Unit
) {
    val allSelected = symbolScope.isNullOrBlank()
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Symbol Scope:", color = TextSec, fontSize = 9.5.sp)
        Surface(
            shape = RoundedCornerShape(5.dp),
            color = if (allSelected) BullGreen.copy(alpha = 0.2f) else BgDark,
            border = BorderStroke(1.dp, if (allSelected) BullGreen else BorderDark),
            modifier = Modifier.clickable { onChange(null) }
        ) {
            Text(
                "All Symbols",
                color = if (allSelected) BullGreen else TextSec,
                fontSize = 9.5.sp,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
            )
        }
        val candidate = sourceSymbol?.takeIf { it.isNotBlank() } ?: symbolScope?.takeIf { it.isNotBlank() }
        if (candidate != null) {
            val isRestricted = symbolScope.equals(candidate, ignoreCase = true)
            Surface(
                shape = RoundedCornerShape(5.dp),
                color = if (isRestricted) WarnAmber.copy(alpha = 0.2f) else BgDark,
                border = BorderStroke(1.dp, if (isRestricted) WarnAmber else BorderDark),
                modifier = Modifier.clickable { onChange(candidate.uppercase(Locale.US)) }
            ) {
                Text(
                    "Only ${candidate.uppercase(Locale.US)}",
                    color = if (isRestricted) WarnAmber else TextSec,
                    fontSize = 9.5.sp,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                )
            }
        }
    }
}

@Composable
private fun MatchModeSelectorRow(
    matchMode: RuleMatchMode,
    minMatchPct: Int,
    onMode: (RuleMatchMode) -> Unit,
    onMinPct: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Match:", color = TextSec, fontSize = 9.5.sp)
        RuleMatchMode.entries.forEach { mode ->
            val sel = matchMode == mode
            val col = if (mode == RuleMatchMode.SIMILARITY) WarnAmber else AccentCyan
            Surface(
                shape = RoundedCornerShape(5.dp),
                color = if (sel) col.copy(alpha = 0.2f) else BgDark,
                border = BorderStroke(1.dp, if (sel) col else BorderDark),
                modifier = Modifier.clickable { onMode(mode) }
            ) {
                Text(
                    mode.label,
                    color = if (sel) col else TextSec,
                    fontSize = 9.5.sp,
                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                )
            }
        }
        if (matchMode == RuleMatchMode.SIMILARITY) {
            ResearchRule.SIMILARITY_PCT_PRESETS.forEach { pct ->
                val sel = minMatchPct == pct
                Surface(
                    shape = RoundedCornerShape(5.dp),
                    color = if (sel) BullGreen.copy(alpha = 0.2f) else BgDark,
                    border = BorderStroke(1.dp, if (sel) BullGreen else BorderDark),
                    modifier = Modifier.clickable { onMinPct(pct) }
                ) {
                    Text(
                        "≥$pct%",
                        color = if (sel) BullGreen else TextSec,
                        fontSize = 9.5.sp,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                    )
                }
            }
        }
    }
}
