package com.siam.dmiatrl2.ui.rules

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.siam.dmiatrl2.core.chart.BinanceFuturesClient
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.SqliteChartStore
import com.siam.dmiatrl2.core.engine.PersistedEngineState
import com.siam.dmiatrl2.core.engine.StageHysteresisTracker
import com.siam.dmiatrl2.core.engine.TelemetryHistoryBuffer
import com.siam.dmiatrl2.core.harvester.AllowedExportType
import com.siam.dmiatrl2.core.harvester.BoundedRecordingConfig
import com.siam.dmiatrl2.core.harvester.LocalMarketScheduler
import com.siam.dmiatrl2.core.harvester.LocalRuleEventRecorder
import com.siam.dmiatrl2.core.harvester.OutcomeStatus
import com.siam.dmiatrl2.core.harvester.OverdueOutcomeResolver
import com.siam.dmiatrl2.core.harvester.PersistedScannerPreferences
import com.siam.dmiatrl2.core.harvester.RecordedObservationEvent
import com.siam.dmiatrl2.core.harvester.ResearchFilterState
import com.siam.dmiatrl2.core.harvester.ScannerParityExporter
import com.siam.dmiatrl2.core.harvester.ScannerPreferencesStore
import com.siam.dmiatrl2.core.harvester.SchedulerState
import com.siam.dmiatrl2.core.harvester.SqliteResearchStore
import com.siam.dmiatrl2.core.harvester.TrackedOutcome
import com.siam.dmiatrl2.core.harvester.TrajectoryPoint
import com.siam.dmiatrl2.core.market.MarketUniverseSnapshot
import com.siam.dmiatrl2.core.market.ScanScopeMode
import com.siam.dmiatrl2.core.rules.AuthoringPath
import com.siam.dmiatrl2.core.rules.BooleanCondition
import com.siam.dmiatrl2.core.rules.BooleanOp
import com.siam.dmiatrl2.core.rules.ConditionGroup
import com.siam.dmiatrl2.core.rules.EnumCondition
import com.siam.dmiatrl2.core.rules.EnumOp
import com.siam.dmiatrl2.core.rules.EvaluationSource
import com.siam.dmiatrl2.core.rules.FieldValueType
import com.siam.dmiatrl2.core.rules.LeanCaptureSession
import com.siam.dmiatrl2.core.rules.LeanRulePreset
import com.siam.dmiatrl2.core.rules.LeanTelemetryDraftBuilder
import com.siam.dmiatrl2.core.rules.NumericCondition
import com.siam.dmiatrl2.core.rules.NumericOp
import com.siam.dmiatrl2.core.rules.RecordEventAction
import com.siam.dmiatrl2.core.rules.ResearchRuleMetadata
import com.siam.dmiatrl2.core.rules.ResearchRuleRecord
import com.siam.dmiatrl2.core.rules.RuleAction
import com.siam.dmiatrl2.core.rules.RuleCondition
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.rules.RuleEvaluationRunReport
import com.siam.dmiatrl2.core.rules.RuleEvaluationRunner
import com.siam.dmiatrl2.core.rules.RuleJsonCodec
import com.siam.dmiatrl2.core.rules.RuleValidator
import com.siam.dmiatrl2.core.rules.SnapshotLookbackBuffer
import com.siam.dmiatrl2.core.rules.TagEventAction
import com.siam.dmiatrl2.core.rules.TelemetryCategory
import com.siam.dmiatrl2.core.rules.TelemetryFieldCatalog
import com.siam.dmiatrl2.core.rules.TelemetryRule
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.UUID

enum class StudioTab(val label: String) {
    RULES("Rules"),
    EVENTS("Events"),
    OUTCOMES("Outcomes")
}

enum class RuleEditorMode(val label: String) {
    LIST("List"),
    JSON_EDITOR("JSON"),
    VISUAL_BUILDER("Visual"),
    TELEMETRY_DRAFT("From Telemetry")
}

/** Which list inside `ConditionGroup` a condition belongs to. */
enum class ConditionSlot(val label: String) {
    ALL("ALL"),
    ANY("ANY")
}

data class RuleStudioUiState(
    val activeTab: StudioTab = StudioTab.RULES,
    val editorMode: RuleEditorMode = RuleEditorMode.LIST,
    val rules: List<ResearchRuleRecord> = emptyList(),
    val events: List<RecordedObservationEvent> = emptyList(),
    val outcomes: List<TrackedOutcome> = emptyList(),
    val liveSnapshots: List<TelemetrySnapshot> = emptyList(),
    val importedSnapshots: List<TelemetrySnapshot> = emptyList(),
    val totalSnapshotCount: Int = 0,
    val draftRecord: ResearchRuleRecord = ResearchRuleRecord(
        rule = TelemetryRule(
            id = "rule-${UUID.randomUUID().toString().take(8)}",
            name = "New Research Rule",
            enabled = false
        ),
        metadata = ResearchRuleMetadata(
            direction = RuleDirection.NEUTRAL,
            authoringPath = AuthoringPath.VISUAL_BUILDER,
            symbolScope = null
        )
    ),
    // Lean opt-in capture picker state (0 checked by default)
    val captureSession: LeanCaptureSession? = null,
    val checkedCandidateIds: Set<String> = emptySet(),
    val pickerSearch: String = "",
    val pickerCategoryFilter: TelemetryCategory? = null,
    val pickerDirection: RuleDirection = RuleDirection.NEUTRAL,
    val pickerDraftName: String = "",
    val jsonDraftText: String = "",
    val validationErrors: List<String> = emptyList(),
    val validationWarnings: List<String> = emptyList(),
    val rawConditionErrors: Map<String, String> = emptyMap(),
    val selectedTrajectoryEvent: RecordedObservationEvent? = null,
    val lastEvaluationReport: RuleEvaluationRunReport? = null,
    val eventsFilter: ResearchFilterState = ResearchFilterState(),
    val outcomesFilter: ResearchFilterState = ResearchFilterState(),
    val scheduler: SchedulerState = SchedulerState(),
    val recordingConfig: BoundedRecordingConfig = BoundedRecordingConfig(),
    val isBusy: Boolean = false,
    val notice: String? = null,
    val lastRecorderSummary: String? = null,
    val allowedExportTypes: List<AllowedExportType> = ScannerParityExporter.allowedTypes
)

class RuleStudioViewModel(application: Application) : AndroidViewModel(application) {
    private val researchStore = SqliteResearchStore(application)
    private val chartStore = SqliteChartStore(application)
    private val scannerPrefs = ScannerPreferencesStore.fromContext(application)
    private val initialPrefs = scannerPrefs.load()
    private val recordingConfig = initialPrefs.recordingConfig
    private val binanceApi = BinanceFuturesClient()
    private val historyBuffer = TelemetryHistoryBuffer()
    private val hysteresisTracker = StageHysteresisTracker()
    private val eventRecorder = LocalRuleEventRecorder(recordingConfig)
    private val overdueCatchUpMutex = Mutex()

    /** Optional hook so ChartViewModel stays synced when Rule Studio refreshes the universe. */
    var onUniverseRefreshed: ((MarketUniverseSnapshot) -> Unit)? = null

    private val scheduler = LocalMarketScheduler(
        scope = viewModelScope,
        api = binanceApi,
        historyBuffer = historyBuffer,
        hysteresisTracker = hysteresisTracker,
        onSnapshotProduced = ::handleLocalSnapshot,
        onCycleCompleted = { handleCycleCompleted() }
    )

    private val _uiState = MutableStateFlow(RuleStudioUiState())
    val uiState: StateFlow<RuleStudioUiState> = _uiState.asStateFlow()

    @Volatile private var wasScanning = false
    @Volatile private var cycleTriggered = 0
    @Volatile private var cycleAlreadyEvaluated = 0
    @Volatile private var cycleCooldown = 0
    @Volatile private var cycleMissingLookback = 0
    @Volatile private var cycleSessionCapSkipped = 0
    @Volatile private var cycleConflicts = 0

    init {
        scheduler.applyPreferences(initialPrefs)
        _uiState.update { it.copy(recordingConfig = initialPrefs.recordingConfig, scheduler = scheduler.state.value) }
        viewModelScope.launch {
            scheduler.state.collect { schState ->
                if (schState.isScanningNow && !wasScanning) {
                    resetCycleCounters()
                }
                wasScanning = schState.isScanningNow
                _uiState.update { st ->
                    val mergedLive = if (schState.latestSnapshots.isEmpty()) st.liveSnapshots
                    else (schState.latestSnapshots + st.liveSnapshots)
                        .distinctBy { "${it.symbol}|${it.timeframe}|${it.provenance.name}" }
                    st.copy(scheduler = schState, liveSnapshots = mergedLive)
                }
            }
        }
        viewModelScope.launch {
            val nowMs = System.currentTimeMillis()
            val recoveredCount = researchStore.recoverInterruptedSessions()
            val rules = researchStore.loadRules()
            val events = researchStore.loadEvents(limit = 500)
            val outcomes = researchStore.loadOutcomes(limit = 500)
            val snaps = researchStore.loadSnapshots()
            val totalSnaps = researchStore.countSnapshots()
            val recentForLookback = researchStore.loadRecentSnapshotsBySeries(
                maxPerSeries = SnapshotLookbackBuffer.DEFAULT_MAX_BARS_PER_SERIES
            )
            eventRecorder.hydrateLookbackBuffer(recentForLookback)
            var restoredConfig = _uiState.value.recordingConfig
            researchStore.loadEngineState()?.let { persisted ->
                hysteresisTracker.restoreStates(persisted.hysteresis)
                historyBuffer.restoreOiStreaks(persisted.oiStreaks)
                eventRecorder.restoreState(
                    barCloseByKey = persisted.lastEvaluatedBarClose,
                    cooldownByKey = persisted.cooldownRemaining,
                    existingEventIds = events.map { it.eventId },
                    ruleBarCloseByKey = persisted.lastRuleBarClose
                )
                persisted.recordingConfigJson?.let { rawCfg ->
                    if (!scannerPrefs.hasSavedConfig()) {
                        runCatching {
                            kotlinx.serialization.json.Json.decodeFromString(BoundedRecordingConfig.serializer(), rawCfg)
                        }.getOrNull()?.let { cfg ->
                            restoredConfig = cfg
                            eventRecorder.updateConfig(cfg)
                            scannerPrefs.save(initialPrefs.copy(recordingConfig = cfg))
                        }
                    }
                }
            } ?: run {
                eventRecorder.restoreState(emptyMap(), emptyMap(), events.map { it.eventId })
            }
            val changedOutcomes = eventRecorder.restorePendingOutcomes(outcomes, nowMs)
            if (changedOutcomes.isNotEmpty()) {
                researchStore.upsertOutcomes(changedOutcomes)
            }
            val refreshedOutcomes = if (changedOutcomes.isNotEmpty()) researchStore.loadOutcomes(limit = 500) else outcomes
            val cachedUniverse = chartStore.loadMarketUniverse("USDT")
            if (cachedUniverse != null && cachedUniverse.symbols.isNotEmpty()) {
                scheduler.updateUniverse(
                    symbols = cachedUniverse.symbols,
                    quoteVolume24hBySymbol = cachedUniverse.quoteVolume24hBySymbol,
                    fetchedAtMs = cachedUniverse.fetchedAtMs
                )
            }
            _uiState.update {
                it.copy(
                    rules = rules,
                    events = events,
                    outcomes = refreshedOutcomes,
                    importedSnapshots = snaps,
                    totalSnapshotCount = totalSnaps,
                    recordingConfig = restoredConfig,
                    notice = when {
                        recoveredCount > 0 -> "Marked $recoveredCount interrupted trajectory session(s); resumed ${eventRecorder.activeOutcomeCount()} pending outcome(s)."
                        changedOutcomes.isNotEmpty() -> "Updated ${changedOutcomes.size} pending outcome(s) with gap/recovery status."
                        else -> it.notice
                    }
                )
            }
            if (refreshedOutcomes.any { it.status == OutcomeStatus.PENDING && it.expiresAtMs <= nowMs }) {
                viewModelScope.launch { catchUpOverdueOutcomes(nowMs) }
            }
        }
    }

    private fun saveScannerPrefs() {
        val sch = scheduler.state.value
        val cfg = _uiState.value.recordingConfig
        scannerPrefs.save(
            PersistedScannerPreferences(
                scopeMode = sch.scopeMode.name,
                topN = sch.topNCount,
                customWatchlist = sch.watchlist,
                selectedTimeframes = sch.timeframes.map { it.apiValue },
                recordingConfig = cfg
            )
        )
    }

    fun startScheduler() = scheduler.start()
    fun pauseScheduler() = scheduler.pause()
    fun cancelScan() = scheduler.cancelScan()
    fun scanOnce() = scheduler.scanOnce()
    fun toggleSchedulerTimeframe(tf: ChartTimeframe) {
        scheduler.toggleTimeframe(tf)
        saveScannerPrefs()
    }
    fun setScanScopeMode(mode: ScanScopeMode) {
        scheduler.setScopeMode(mode)
        saveScannerPrefs()
    }
    fun setTopNCount(n: Int) {
        scheduler.setTopNCount(n)
        saveScannerPrefs()
    }
    fun setWatchlistFromCsv(raw: String) {
        scheduler.setWatchlist(raw.split(',', ' ', '\n', '\t'))
        saveScannerPrefs()
    }

    fun syncUniverseFromChart(snapshot: MarketUniverseSnapshot) {
        if (snapshot.symbols.isEmpty()) return
        scheduler.updateUniverse(
            symbols = snapshot.symbols,
            quoteVolume24hBySymbol = snapshot.quoteVolume24hBySymbol,
            fetchedAtMs = snapshot.fetchedAtMs
        )
    }

    fun refreshUniverse(quoteAsset: String = "USDT") {
        if (_uiState.value.scheduler.isRefreshingUniverse) return
        viewModelScope.launch {
            scheduler.setUniverseRefreshing(true)
            runCatching {
                val symbols = binanceApi.fetchActivePerpetuals(quoteAsset)
                val vols = runCatching { binanceApi.fetchAllTickers24h() }
                    .getOrDefault(emptyList())
                    .associate { it.symbol.uppercase() to it.quoteVolume24h }
                MarketUniverseSnapshot(
                    quoteAsset = quoteAsset.uppercase(),
                    symbols = symbols,
                    fetchedAtMs = System.currentTimeMillis(),
                    quoteVolume24hBySymbol = vols
                )
            }.onSuccess { snap ->
                chartStore.upsertMarketUniverse(snap)
                scheduler.updateUniverse(snap.symbols, snap.quoteVolume24hBySymbol, snap.fetchedAtMs)
                onUniverseRefreshed?.invoke(snap)
                _uiState.update { it.copy(notice = "Loaded ${snap.symbols.size} active ${snap.quoteAsset} perpetuals.") }
            }.onFailure { err ->
                scheduler.setUniverseRefreshing(false)
                _uiState.update { it.copy(notice = "Universe refresh failed: ${err.message}") }
            }
        }
    }

    fun latestLocalSnapshotFor(symbol: String, tf: ChartTimeframe): TelemetrySnapshot? =
        scheduler.latestSnapshotFor(symbol, tf)

    suspend fun findPersistedSnapshotForBar(
        symbol: String,
        tf: ChartTimeframe,
        barCloseMs: Long
    ): TelemetrySnapshot? = researchStore.findSnapshotForBar(symbol, tf.apiValue, barCloseMs)

    private fun resetCycleCounters() {
        cycleTriggered = 0
        cycleAlreadyEvaluated = 0
        cycleCooldown = 0
        cycleMissingLookback = 0
        cycleSessionCapSkipped = 0
        cycleConflicts = 0
    }

    private suspend fun handleLocalSnapshot(snapshot: TelemetrySnapshot, deferUiReload: Boolean) {
        val enabledRules = _uiState.value.rules.filter { it.enabled }
        val step = eventRecorder.onSnapshot(snapshot, enabledRules)
        val skippedEv = if (step.updatedEvents.isNotEmpty()) researchStore.upsertEvents(step.updatedEvents) else 0
        val skippedOut = if (step.updatedOutcomes.isNotEmpty()) researchStore.upsertOutcomes(step.updatedOutcomes) else 0
        if (step.newlyTriggeredCount > 0) {
            persistEngineState()
        }
        researchStore.upsertSnapshot(snapshot)
        val totalConflicts = step.conflictsSkippedCount + skippedEv + skippedOut
        cycleTriggered += step.newlyTriggeredCount
        cycleAlreadyEvaluated += step.alreadyEvaluatedCount
        cycleCooldown += step.cooldownSuppressedCount
        cycleMissingLookback += step.missingLookbackCount
        cycleSessionCapSkipped += step.sessionCapSkippedCount
        cycleConflicts += totalConflicts

        if (deferUiReload && step.updatedEvents.isEmpty() && step.updatedOutcomes.isEmpty() && totalConflicts == 0) {
            return
        }

        val events = if (step.updatedEvents.isNotEmpty() || !deferUiReload) researchStore.loadEvents() else _uiState.value.events
        val outcomes = if (step.updatedOutcomes.isNotEmpty() || !deferUiReload) {
            mergeOutcomes(researchStore.loadOutcomes(), _uiState.value.outcomes)
        } else _uiState.value.outcomes
        val snaps = if (!deferUiReload) researchStore.loadSnapshots() else _uiState.value.importedSnapshots
        val totalSnaps = researchStore.countSnapshots()
        _uiState.update {
            it.copy(
                events = events,
                outcomes = outcomes,
                importedSnapshots = snaps,
                totalSnapshotCount = totalSnaps,
                notice = when {
                    totalConflicts > 0 ->
                        "Skipped $totalConflicts duplicate/terminal record conflict(s) on ${snapshot.symbol} ${snapshot.timeframe}."
                    step.newlyTriggeredCount > 0 ->
                        "Local rule triggered ${step.newlyTriggeredCount} event(s) on ${snapshot.symbol} ${snapshot.timeframe}!"
                    else -> it.notice
                }
            )
        }
    }

    private suspend fun handleCycleCompleted() {
        val summary = formatRecorderCycleSummary(
            triggered = cycleTriggered,
            alreadyEvaluated = cycleAlreadyEvaluated,
            cooldown = cycleCooldown,
            missingLookback = cycleMissingLookback,
            sessionCapSkipped = cycleSessionCapSkipped,
            conflicts = cycleConflicts
        )
        resetCycleCounters()
        persistEngineState()
        val events = researchStore.loadEvents(limit = 500)
        val outcomes = mergeOutcomes(researchStore.loadOutcomes(limit = 500), _uiState.value.outcomes)
        val snaps = researchStore.loadSnapshots()
        val totalSnaps = researchStore.countSnapshots()
        _uiState.update {
            it.copy(
                events = events,
                outcomes = outcomes,
                importedSnapshots = snaps,
                totalSnapshotCount = totalSnaps,
                lastRecorderSummary = summary
            )
        }
        val nowMs = System.currentTimeMillis()
        if (outcomes.any { it.status == OutcomeStatus.PENDING && it.expiresAtMs <= nowMs }) {
            catchUpOverdueOutcomes(nowMs)
        }
    }

    /**
     * Resolves any overdue `PENDING` outcomes (`expiresAtMs <= nowMs`) using cached closed klines
     * or a targeted Binance `/fapi/v1/klines` fetch at the horizon, preserving honest unobserved-gap metadata.
     */
    private suspend fun catchUpOverdueOutcomes(nowMs: Long = System.currentTimeMillis()) {
        if (!overdueCatchUpMutex.tryLock()) return
        try {
            val allOutcomes = researchStore.loadOutcomes(limit = 500)
            val overdue = allOutcomes.filter {
                it.status == OutcomeStatus.PENDING &&
                    it.triggeredAtMs > 0L &&
                    it.expiresAtMs > it.triggeredAtMs &&
                    it.expiresAtMs <= nowMs
            }
            if (overdue.isEmpty()) return

            val resolvedList = ArrayList<TrackedOutcome>()
            val byMarket = overdue.groupBy { it.symbol.trim().uppercase() to it.timeframe }
            for ((market, group) in byMarket) {
                val (symbol, tf) = market
                val cached = runCatching {
                    chartStore.loadLatestCandles(symbol, tf, limit = 120)
                }.getOrDefault(emptyList())

                val stillUnresolved = ArrayList<TrackedOutcome>()
                for (o in group) {
                    val hit = OverdueOutcomeResolver.resolveIfOverdue(o, cached, nowMs)
                    if (hit != null) resolvedList.add(hit) else stillUnresolved.add(o)
                }

                for (o in stillUnresolved) {
                    val startMs = (o.expiresAtMs - tf.durationMs).coerceAtLeast(1L)
                    val fetched = runCatching {
                        binanceApi.rateLimiter.awaitPermitCancellable()
                        binanceApi.fetchKlines(
                            symbol = symbol,
                            timeframe = tf,
                            limit = 5,
                            startTimeMs = startMs
                        )
                    }.getOrDefault(emptyList())
                    val hit = OverdueOutcomeResolver.resolveIfOverdue(o, fetched, nowMs)
                    if (hit != null) resolvedList.add(hit)
                }
            }

            if (resolvedList.isNotEmpty()) {
                researchStore.upsertOutcomes(resolvedList)
                for (o in resolvedList) eventRecorder.markOutcomeResolved(o.outcomeId)
                val refreshed = researchStore.loadOutcomes(limit = 500)
                _uiState.update {
                    it.copy(
                        outcomes = refreshed,
                        notice = "Resolved ${resolvedList.size} overdue outcome(s) via closed klines (intermediate MFE/MAE unobserved)."
                    )
                }
            }
        } finally {
            overdueCatchUpMutex.unlock()
        }
    }

    private suspend fun persistEngineState() {
        val cfgJson = runCatching {
            kotlinx.serialization.json.Json.encodeToString(BoundedRecordingConfig.serializer(), _uiState.value.recordingConfig)
        }.getOrNull()
        val state = PersistedEngineState(
            hysteresis = hysteresisTracker.exportStates(),
            oiStreaks = historyBuffer.exportOiStreaks(),
            lastEvaluatedBarClose = eventRecorder.exportLastEvaluatedBarClose(),
            lastRuleBarClose = eventRecorder.exportLastRuleBarClose(),
            cooldownRemaining = eventRecorder.exportCooldownRemaining(),
            recordingConfigJson = cfgJson,
            savedAtMs = System.currentTimeMillis()
        )
        researchStore.saveEngineState(state)
    }

    private fun mergeOutcomes(primary: List<TrackedOutcome>, secondary: List<TrackedOutcome>): List<TrackedOutcome> {
        val byId = LinkedHashMap<String, TrackedOutcome>()
        for (o in primary) byId[o.outcomeId] = o
        for (o in secondary) if (o.outcomeId !in byId) byId[o.outcomeId] = o
        return byId.values.sortedByDescending { it.triggeredAtMs }
    }

    fun pruneOldData() {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val now = System.currentTimeMillis()
            val cutoff = now - recordingConfig.retentionDays.coerceAtLeast(1).toLong() * 86_400_000L
            val deletedRows = researchStore.pruneOlderThan(cutoff)
            val events = researchStore.loadEvents()
            val outcomes = researchStore.loadOutcomes()
            val snaps = researchStore.loadSnapshots()
            val totalSnaps = researchStore.countSnapshots()
            _uiState.update {
                it.copy(
                    isBusy = false,
                    events = events,
                    outcomes = outcomes,
                    importedSnapshots = snaps,
                    totalSnapshotCount = totalSnaps,
                    notice = "Pruned $deletedRows DB row(s) older than ${recordingConfig.retentionDays}d."
                )
            }
        }
    }

    fun selectTab(tab: StudioTab) {
        _uiState.update { it.copy(activeTab = tab, notice = null) }
    }

    fun setEditorMode(mode: RuleEditorMode) {
        _uiState.update { state ->
            when {
                mode == RuleEditorMode.JSON_EDITOR && state.editorMode != RuleEditorMode.JSON_EDITOR -> {
                    state.copy(
                        editorMode = mode,
                        jsonDraftText = RuleJsonCodec.encode(state.draftRecord.rule),
                        validationErrors = emptyList(),
                        validationWarnings = emptyList()
                    )
                }
                state.editorMode == RuleEditorMode.JSON_EDITOR && mode != RuleEditorMode.JSON_EDITOR && state.jsonDraftText.isNotBlank() -> {
                    val decoded = RuleJsonCodec.decode(state.jsonDraftText)
                    if (decoded.isSuccess) {
                        state.copy(
                            editorMode = mode,
                            draftRecord = state.draftRecord.copy(rule = decoded.getOrThrow()),
                            validationErrors = emptyList(),
                            validationWarnings = emptyList(),
                            rawConditionErrors = emptyMap()
                        )
                    } else {
                        state.copy(
                            validationErrors = listOf("Fix JSON before switching back: ${decoded.exceptionOrNull()?.message}")
                        )
                    }
                }
                else -> state.copy(editorMode = mode, validationErrors = emptyList())
            }
        }
    }

    fun openForContext(symbol: String, tf: ChartTimeframe) {
        _uiState.update { st ->
            st.copy(
                activeTab = StudioTab.RULES,
                draftRecord = st.draftRecord.copy(
                    rule = st.draftRecord.rule.copy(timeframeFilter = tf.apiValue),
                    metadata = st.draftRecord.metadata.copy(symbolScope = null)
                ),
                notice = "Context set to ${tf.label} · Symbol Scope: All Symbols (chart was $symbol)"
            )
        }
    }

    fun startNewJsonRule() {
        val freshRule = TelemetryRule(
            id = "rule-${UUID.randomUUID().toString().take(8)}",
            name = "Manual JSON Rule",
            enabled = false,
            timeframeFilter = null,
            cooldownScans = 3,
            conditions = ConditionGroup(
                all = listOf(NumericCondition(field = TelemetryFieldCatalog.numericField("STRUCT")!!, op = NumericOp.GTE, value = 60.0))
            )
        )
        val fresh = ResearchRuleRecord(
            rule = freshRule,
            metadata = ResearchRuleMetadata(
                direction = RuleDirection.NEUTRAL,
                authoringPath = AuthoringPath.JSON_EDITOR,
                symbolScope = null
            )
        )
        _uiState.update {
            it.copy(
                activeTab = StudioTab.RULES,
                editorMode = RuleEditorMode.JSON_EDITOR,
                draftRecord = fresh,
                captureSession = null,
                checkedCandidateIds = emptySet(),
                jsonDraftText = RuleJsonCodec.encode(freshRule),
                validationErrors = emptyList(),
                validationWarnings = emptyList(),
                rawConditionErrors = emptyMap()
            )
        }
    }

    fun startNewVisualRule() {
        val fresh = ResearchRuleRecord(
            rule = TelemetryRule(
                id = "rule-${UUID.randomUUID().toString().take(8)}",
                name = "Visual Research Rule",
                enabled = false,
                conditions = ConditionGroup()
            ),
            metadata = ResearchRuleMetadata(
                direction = RuleDirection.NEUTRAL,
                authoringPath = AuthoringPath.VISUAL_BUILDER,
                symbolScope = null
            )
        )
        _uiState.update {
            it.copy(
                activeTab = StudioTab.RULES,
                editorMode = RuleEditorMode.VISUAL_BUILDER,
                draftRecord = fresh,
                captureSession = null,
                checkedCandidateIds = emptySet(),
                jsonDraftText = RuleJsonCodec.encode(fresh.rule),
                validationErrors = emptyList(),
                validationWarnings = emptyList(),
                rawConditionErrors = emptyMap()
            )
        }
    }

    fun editExistingRule(record: ResearchRuleRecord, asJson: Boolean = false) {
        _uiState.update {
            it.copy(
                activeTab = StudioTab.RULES,
                editorMode = if (asJson) RuleEditorMode.JSON_EDITOR else RuleEditorMode.VISUAL_BUILDER,
                draftRecord = record,
                captureSession = null,
                checkedCandidateIds = emptySet(),
                jsonDraftText = RuleJsonCodec.encode(record.rule),
                validationErrors = emptyList(),
                validationWarnings = record.migrationWarnings,
                rawConditionErrors = emptyMap()
            )
        }
    }

    // -----------------------------------------------------------------------
    // Lean opt-in capture picker (Chart Candle Historical V5 & Trajectory Row)
    // -----------------------------------------------------------------------

    fun seedMethod3FromSnapshot(snapshot: TelemetrySnapshot) {
        val session = LeanTelemetryDraftBuilder.sessionFromSnapshot(snapshot)
        openLeanCapturePicker(session)
    }

    fun seedMethod3FromTrajectoryPoint(event: RecordedObservationEvent, point: TrajectoryPoint) {
        val session = LeanTelemetryDraftBuilder.sessionFromTrajectoryPoint(
            point = point,
            symbol = event.symbol,
            timeframe = event.timeframe,
            eventId = event.eventId
        )
        openLeanCapturePicker(session)
    }

    private fun openLeanCapturePicker(session: LeanCaptureSession) {
        // Strictly 0 checked conditions by default — user opts in or taps a lean preset.
        val emptyDraft = LeanTelemetryDraftBuilder.buildRuleRecord(
            session = session,
            checkedFieldIds = emptySet(),
            direction = RuleDirection.NEUTRAL
        )
        val availCount = session.candidates.count { it.available }
        _uiState.update {
            it.copy(
                activeTab = StudioTab.RULES,
                editorMode = RuleEditorMode.TELEMETRY_DRAFT,
                selectedTrajectoryEvent = null,
                captureSession = session,
                checkedCandidateIds = emptySet(),
                pickerSearch = "",
                pickerCategoryFilter = null,
                pickerDirection = RuleDirection.NEUTRAL,
                pickerDraftName = session.defaultName,
                draftRecord = emptyDraft,
                jsonDraftText = RuleJsonCodec.encode(emptyDraft.rule),
                validationErrors = emptyList(),
                validationWarnings = emptyList(),
                rawConditionErrors = emptyMap(),
                notice = "$availCount available field(s) from ${session.symbol} ${session.timeframe?.label ?: ""} (${session.provenance.label}) — 0 checked by default. Pick fields or tap a preset."
            )
        }
    }

    fun toggleCandidateChecked(fieldId: String) {
        _uiState.update { st ->
            val session = st.captureSession ?: return@update st
            val cand = session.candidates.firstOrNull { it.spec.id == fieldId }
            if (cand == null || !cand.available) return@update st
            val next = if (fieldId in st.checkedCandidateIds) st.checkedCandidateIds - fieldId else st.checkedCandidateIds + fieldId
            st.copy(checkedCandidateIds = next)
        }
    }

    fun applyLeanPreset(preset: LeanRulePreset) {
        _uiState.update { st ->
            val session = st.captureSession ?: return@update st
            val ids = LeanTelemetryDraftBuilder.presetFieldIds(preset, session)
            val built = LeanTelemetryDraftBuilder.buildRuleRecord(
                session = session,
                checkedFieldIds = ids,
                direction = st.pickerDirection,
                name = st.pickerDraftName.ifBlank { session.defaultName },
                ruleId = st.draftRecord.id
            )
            st.copy(
                checkedCandidateIds = ids,
                draftRecord = built,
                jsonDraftText = RuleJsonCodec.encode(built.rule),
                editorMode = RuleEditorMode.VISUAL_BUILDER,
                validationErrors = emptyList(),
                validationWarnings = emptyList(),
                rawConditionErrors = emptyMap(),
                notice = "Loaded '${preset.label}' preset (${ids.size} condition(s), DISABLED, All Symbols). Edit thresholds or switch to JSON."
            )
        }
    }

    fun clearPickerSelection() {
        _uiState.update { it.copy(checkedCandidateIds = emptySet()) }
    }

    fun updatePickerSearch(q: String) {
        _uiState.update { it.copy(pickerSearch = q) }
    }

    fun setPickerCategoryFilter(cat: TelemetryCategory?) {
        _uiState.update { it.copy(pickerCategoryFilter = if (it.pickerCategoryFilter == cat) null else cat) }
    }

    fun setPickerDirection(dir: RuleDirection) {
        _uiState.update { it.copy(pickerDirection = dir) }
    }

    fun setPickerDraftName(name: String) {
        _uiState.update { it.copy(pickerDraftName = name) }
    }

    /** Materializes checked picker fields into the shared Visual Builder (`TELEMETRY_SELECTION`). */
    fun buildDraftIntoVisualBuilder() {
        _uiState.update { st ->
            val session = st.captureSession ?: return@update st
            if (st.checkedCandidateIds.isEmpty()) {
                return@update st.copy(validationErrors = listOf("Check at least one available field or tap a preset (Core V5, OI + Flow, Stage + Traps)."))
            }
            val built = LeanTelemetryDraftBuilder.buildRuleRecord(
                session = session,
                checkedFieldIds = st.checkedCandidateIds,
                direction = st.pickerDirection,
                name = st.pickerDraftName.ifBlank { session.defaultName },
                ruleId = st.draftRecord.id
            )
            st.copy(
                draftRecord = built,
                jsonDraftText = RuleJsonCodec.encode(built.rule),
                editorMode = RuleEditorMode.VISUAL_BUILDER,
                validationErrors = emptyList(),
                validationWarnings = emptyList(),
                rawConditionErrors = emptyMap(),
                notice = "Built disabled draft with ${built.rule.conditions.all.size} condition(s) — provenance preserved (${session.provenance.label})."
            )
        }
    }

    // -----------------------------------------------------------------------
    // Shared Visual Builder & JSON Editor mutations
    // -----------------------------------------------------------------------

    fun updateJsonText(text: String) {
        _uiState.update { it.copy(jsonDraftText = text, validationErrors = emptyList()) }
    }

    fun updateDraftRule(transform: (TelemetryRule) -> TelemetryRule) {
        _uiState.update { st ->
            val nextRule = transform(st.draftRecord.rule)
            st.copy(
                draftRecord = st.draftRecord.copy(rule = nextRule),
                jsonDraftText = RuleJsonCodec.encode(nextRule),
                validationErrors = emptyList()
            )
        }
    }

    fun updateDraftMetadata(transform: (ResearchRuleMetadata) -> ResearchRuleMetadata) {
        _uiState.update { st ->
            st.copy(
                draftRecord = st.draftRecord.copy(metadata = transform(st.draftRecord.metadata)),
                validationErrors = emptyList()
            )
        }
    }

    fun addConditionFromCatalog(fieldId: String, slot: ConditionSlot) {
        val spec = TelemetryFieldCatalog.find(fieldId) ?: return
        val newCond: RuleCondition = when (spec.type) {
            FieldValueType.NUMBER -> {
                val f = TelemetryFieldCatalog.numericField(spec.id) ?: return
                val defaultVal = when (spec.id) {
                    "STRUCT", "TACT", "INV", "TRADE" -> 60.0
                    "CROWD" -> 50.0
                    "SMPE_RATIO" -> 1.2
                    "VOL_SCALE" -> 1.0
                    "EFFORT_RATIO", "EFFORT_PACE", "CLOSED_EFFORT_RATIO" -> 1.5
                    else -> ((spec.minHint + spec.maxHint) / 2.0).let { if (it.isFinite()) it else 0.0 }
                }
                NumericCondition(field = f, op = NumericOp.GTE, value = defaultVal, lookbackScans = 0)
            }
            FieldValueType.ENUM -> {
                val f = TelemetryFieldCatalog.enumField(spec.id) ?: return
                EnumCondition(field = f, op = EnumOp.EQ, value = spec.enumOptions.firstOrNull().orEmpty(), lookbackScans = 1)
            }
            FieldValueType.BOOLEAN -> {
                val f = TelemetryFieldCatalog.booleanField(spec.id) ?: return
                BooleanCondition(field = f, op = BooleanOp.IS, value = true, lookbackScans = 1)
            }
        }
        updateDraftRule { r ->
            val cg = r.conditions
            r.copy(
                conditions = when (slot) {
                    ConditionSlot.ALL -> cg.copy(all = cg.all + newCond)
                    ConditionSlot.ANY -> cg.copy(any = cg.any + newCond)
                }
            )
        }
    }

    fun updateCondition(slot: ConditionSlot, index: Int, transform: (RuleCondition) -> RuleCondition) {
        updateDraftRule { r ->
            val cg = r.conditions
            when (slot) {
                ConditionSlot.ALL -> if (index in cg.all.indices) {
                    r.copy(conditions = cg.copy(all = cg.all.toMutableList().also { it[index] = transform(it[index]) }))
                } else r
                ConditionSlot.ANY -> if (index in cg.any.indices) {
                    r.copy(conditions = cg.copy(any = cg.any.toMutableList().also { it[index] = transform(it[index]) }))
                } else r
            }
        }
    }

    fun removeCondition(slot: ConditionSlot, index: Int) {
        _uiState.update { st ->
            val cg = st.draftRecord.rule.conditions
            val nextCg = when (slot) {
                ConditionSlot.ALL -> if (index in cg.all.indices) cg.copy(all = cg.all.toMutableList().also { it.removeAt(index) }) else cg
                ConditionSlot.ANY -> if (index in cg.any.indices) cg.copy(any = cg.any.toMutableList().also { it.removeAt(index) }) else cg
            }
            val nextRule = st.draftRecord.rule.copy(conditions = nextCg)
            val errKey = "${slot.name}:$index"
            st.copy(
                draftRecord = st.draftRecord.copy(rule = nextRule),
                jsonDraftText = RuleJsonCodec.encode(nextRule),
                rawConditionErrors = st.rawConditionErrors - errKey,
                validationErrors = emptyList()
            )
        }
    }

    fun setConditionRawError(key: String, error: String?) {
        _uiState.update { st ->
            val next = if (error == null) st.rawConditionErrors - key else st.rawConditionErrors + (key to error)
            st.copy(rawConditionErrors = next)
        }
    }

    fun addAction(action: RuleAction) {
        updateDraftRule { r -> r.copy(actions = r.actions + action) }
    }

    fun updateAction(index: Int, transform: (RuleAction) -> RuleAction) {
        updateDraftRule { r ->
            if (index !in r.actions.indices) return@updateDraftRule r
            val next = r.actions.toMutableList().also { it[index] = transform(it[index]) }
            r.copy(actions = next)
        }
    }

    fun removeAction(index: Int) {
        updateDraftRule { r ->
            if (index !in r.actions.indices) return@updateDraftRule r
            r.copy(actions = r.actions.toMutableList().also { it.removeAt(index) })
        }
    }

    fun saveFromJsonEditor() {
        val state = _uiState.value
        val decoded = RuleJsonCodec.decode(state.jsonDraftText)
        if (decoded.isFailure) {
            _uiState.update {
                it.copy(validationErrors = listOf("Invalid rule JSON: ${decoded.exceptionOrNull()?.message}"))
            }
            return
        }
        val rule = decoded.getOrThrow()
        val existing = state.rules.firstOrNull { it.id == rule.id }
        val preservedPath = resolveAuthoringPathOnSave(
            fallbackPath = AuthoringPath.JSON_EDITOR,
            draftId = state.draftRecord.id,
            savedId = rule.id,
            draftPath = state.draftRecord.authoringPath,
            existingRule = existing
        )
        val record = state.draftRecord.copy(
            rule = rule,
            metadata = state.draftRecord.metadata.copy(
                authoringPath = preservedPath,
                migrationWarnings = emptyList()
            )
        )
        saveRecordInternal(record)
    }

    fun saveCurrentDraft(forceDisabled: Boolean = false) {
        val state = _uiState.value
        if (state.rawConditionErrors.isNotEmpty()) {
            _uiState.update {
                it.copy(validationErrors = state.rawConditionErrors.values.toList())
            }
            return
        }
        val rule = if (forceDisabled) state.draftRecord.rule.copy(enabled = false) else state.draftRecord.rule
        val record = state.draftRecord.copy(
            rule = rule,
            metadata = state.draftRecord.metadata.copy(migrationWarnings = emptyList())
        )
        saveRecordInternal(record)
    }

    private fun saveRecordInternal(record: ResearchRuleRecord) {
        val valRes = RuleValidator.validate(record.rule)
        if (!valRes.isValid) {
            _uiState.update { it.copy(validationErrors = valRes.errors, validationWarnings = valRes.warnings) }
            return
        }
        viewModelScope.launch {
            val saved = researchStore.saveRule(record)
            val all = researchStore.loadRules()
            _uiState.update {
                it.copy(
                    rules = all,
                    draftRecord = saved,
                    captureSession = null,
                    checkedCandidateIds = emptySet(),
                    jsonDraftText = RuleJsonCodec.encode(saved.rule),
                    editorMode = RuleEditorMode.LIST,
                    validationErrors = emptyList(),
                    validationWarnings = valRes.warnings,
                    rawConditionErrors = emptyMap(),
                    notice = "Saved '${saved.name}' rev.${saved.revision} (${if (saved.enabled) "ENABLED" else "DISABLED"}, ${saved.authoringPath.label})."
                )
            }
        }
    }

    fun toggleRuleEnabled(record: ResearchRuleRecord) {
        viewModelScope.launch {
            val nextEnabled = !record.enabled
            researchStore.setRuleEnabled(record.id, nextEnabled)
            _uiState.update {
                it.copy(
                    rules = researchStore.loadRules(),
                    notice = "'${record.name}' ${if (nextEnabled) "ENABLED" else "DISABLED"}."
                )
            }
        }
    }

    fun duplicateRule(record: ResearchRuleRecord) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val copy = ResearchRuleRecord(
                rule = record.rule.copy(
                    id = "rule-${UUID.randomUUID().toString().take(8)}",
                    name = "${record.name} (Copy)",
                    enabled = false
                ),
                metadata = record.metadata.copy(
                    revision = 1,
                    migrationWarnings = emptyList(),
                    createdAtMs = now,
                    updatedAtMs = now
                )
            )
            val saved = researchStore.saveRule(copy)
            val all = researchStore.loadRules()
            _uiState.update {
                it.copy(
                    rules = all,
                    notice = "Duplicated '${saved.name}' (DISABLED, rev.1)."
                )
            }
        }
    }

    fun updateRecordingConfig(preTriggerPoints: Int, postTriggerPoints: Int, samplingIntervalSec: Int) {
        val next = _uiState.value.recordingConfig.copy(
            preTriggerPoints = preTriggerPoints.coerceIn(0, 30),
            postTriggerPoints = postTriggerPoints.coerceIn(0, 30),
            samplingIntervalMs = (samplingIntervalSec.coerceAtLeast(0).toLong()) * 1_000L
        )
        eventRecorder.updateConfig(next)
        _uiState.update {
            it.copy(
                recordingConfig = next,
                notice = "Recording config saved: PRE=${next.preTriggerPoints}, POST=${next.postTriggerPoints}, interval=${next.samplingIntervalMs / 1_000L}s."
            )
        }
        saveScannerPrefs()
        viewModelScope.launch { persistEngineState() }
    }

    fun deleteRule(record: ResearchRuleRecord) {
        viewModelScope.launch {
            researchStore.deleteRule(record.id)
            _uiState.update { it.copy(rules = researchStore.loadRules(), notice = "Deleted '${record.name}'.") }
        }
    }

    fun openTrajectory(event: RecordedObservationEvent) {
        _uiState.update { it.copy(selectedTrajectoryEvent = event) }
    }

    fun dismissTrajectory() {
        _uiState.update { it.copy(selectedTrajectoryEvent = null) }
    }

    fun updateEventsFilter(transform: (ResearchFilterState) -> ResearchFilterState) {
        _uiState.update { it.copy(eventsFilter = transform(it.eventsFilter)) }
    }

    fun updateOutcomesFilter(transform: (ResearchFilterState) -> ResearchFilterState) {
        _uiState.update { it.copy(outcomesFilter = transform(it.outcomesFilter)) }
    }

    fun runEvaluation(record: ResearchRuleRecord, source: EvaluationSource) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val state = _uiState.value
            val snaps = when (source) {
                EvaluationSource.LIVE_SNAPSHOTS -> state.liveSnapshots
                EvaluationSource.PERSISTED_HARVEST -> researchStore.loadAllSnapshotsForReplay(
                    symbol = record.symbolScope,
                    timeframe = record.timeframeScope?.apiValue
                )
            }
            val report = withContext(Dispatchers.Default) {
                RuleEvaluationRunner.evaluateSnapshots(record, snaps, source)
            }
            _uiState.update {
                it.copy(
                    isBusy = false,
                    lastEvaluationReport = report,
                    notice = "Evaluated '${record.name}' on ${report.totalRowsScanned} row(s): ${report.matches.size} match(es), ${report.suppressedByCooldown} cooldown, ${report.skippedDueToMissingFields} missing."
                )
            }
        }
    }

    fun dismissEvaluationReport() {
        _uiState.update { it.copy(lastEvaluationReport = null) }
    }

    fun findTrajectoryForOutcome(outcome: TrackedOutcome): RecordedObservationEvent? {
        val events = _uiState.value.events
        return events.firstOrNull { it.eventId == outcome.eventId }
            ?: events.firstOrNull { it.eventId == "traj-${outcome.outcomeId}" }
            ?: events.firstOrNull {
                it.symbol.equals(outcome.symbol, ignoreCase = true) &&
                    it.timeframe == outcome.timeframe &&
                    outcome.triggeredAtMs > 0L &&
                    kotlin.math.abs(it.triggerTimestampMs - outcome.triggeredAtMs) <= 2_000L
            }
    }

    fun seedMethod3FromOutcome(outcome: TrackedOutcome) {
        val traj = findTrajectoryForOutcome(outcome)
        val triggerPt = traj?.points?.firstOrNull { it.stepOffset == 0 } ?: traj?.points?.firstOrNull()
        if (traj != null && triggerPt != null) {
            seedMethod3FromTrajectoryPoint(traj, triggerPt)
        } else {
            val state = _uiState.value
            val snap = (state.liveSnapshots + state.importedSnapshots).firstOrNull {
                it.symbol.equals(outcome.symbol, ignoreCase = true) &&
                    it.timeframe.equals(outcome.timeframe.apiValue, ignoreCase = true)
            }
            if (snap != null) {
                seedMethod3FromSnapshot(snap)
            } else {
                _uiState.update { it.copy(notice = "No local trajectory or snapshot available for ${outcome.symbol} ${outcome.timeframe.label} — run Scan Once or wait for local recording.") }
            }
        }
    }

    private var pendingSingleExport: Pair<TrackedOutcome?, RecordedObservationEvent?>? = null

    /**
     * Stages the outcome/event pair for the next [AllowedExportType.SINGLE_OUTCOME_TRAJECTORY_CSV]
     * SAF write and returns a sanitized suggested filename.
     */
    fun prepareSingleOutcomeExport(
        outcome: TrackedOutcome? = null,
        event: RecordedObservationEvent? = null
    ): String {
        val state = _uiState.value
        val resolvedOutcome = outcome ?: event?.let { ev ->
            state.outcomes.firstOrNull { it.eventId == ev.eventId }
                ?: state.outcomes.firstOrNull { "traj-${it.outcomeId}" == ev.eventId }
        }
        val resolvedEvent = event ?: resolvedOutcome?.let { findTrajectoryForOutcome(it) }
        pendingSingleExport = resolvedOutcome to resolvedEvent
        val sym = (resolvedOutcome?.symbol ?: resolvedEvent?.symbol ?: "trajectory")
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val tf = (resolvedOutcome?.timeframe?.apiValue ?: resolvedEvent?.timeframe?.apiValue ?: "tf")
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val idPart = (resolvedOutcome?.outcomeId ?: resolvedEvent?.eventId ?: "single")
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(28)
        return "dmiatrl2_${sym}_${tf}_${idPart}.csv"
    }

    /** Scanner-parity CSV export writer (33 / 140 / 147 cols). */
    fun exportToUri(type: AllowedExportType, uri: Uri) {
        val snapshotState = _uiState.value
        val stagedSingle = if (type == AllowedExportType.SINGLE_OUTCOME_TRAJECTORY_CSV) {
            pendingSingleExport.also { pendingSingleExport = null }
        } else {
            null
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val count = withContext(Dispatchers.IO) {
                if (type == AllowedExportType.SINGLE_OUTCOME_TRAJECTORY_CSV &&
                    (stagedSingle == null || (stagedSingle.first == null && stagedSingle.second == null))
                ) {
                    return@withContext -2
                }
                val os = getApplication<Application>().contentResolver.openOutputStream(uri)
                    ?: return@withContext -1
                os.use { out ->
                    when (type) {
                        AllowedExportType.OUTCOMES_SUMMARY_CSV -> ScannerParityExporter.exportOutcomesCsv(
                            outcomes = snapshotState.outcomes,
                            events = snapshotState.events,
                            output = out,
                            rules = snapshotState.rules
                        )
                        AllowedExportType.SINGLE_OUTCOME_TRAJECTORY_CSV -> ScannerParityExporter.exportSingleOutcomeCsv(
                            outcome = stagedSingle?.first,
                            event = stagedSingle?.second,
                            output = out,
                            rules = snapshotState.rules
                        )
                        AllowedExportType.BULK_TRAJECTORIES_CSV -> ScannerParityExporter.writeBulkTrajectoriesCsv(
                            outcomes = snapshotState.outcomes,
                            events = snapshotState.events,
                            output = out,
                            rules = snapshotState.rules
                        )
                    }
                }
            }
            val msg = when {
                count >= 0 -> "${type.label}: exported $count row(s)."
                count == -2 -> "${type.label}: no outcome or trajectory selected."
                else -> "${type.label}: failed to open output stream."
            }
            _uiState.update {
                it.copy(
                    isBusy = false,
                    notice = msg
                )
            }
        }
    }

    override fun onCleared() {
        scheduler.pause()
        chartStore.close()
        researchStore.close()
        super.onCleared()
    }
}

/**
 * Preserves the original [AuthoringPath] when saving an edited rule or draft through
 * another editor tab (e.g., editing a `TELEMETRY_SELECTION` draft in JSON Editor or
 * Visual Builder), while honoring [fallbackPath] for brand-new rules.
 */
internal fun resolveAuthoringPathOnSave(
    fallbackPath: AuthoringPath,
    draftId: String,
    savedId: String,
    draftPath: AuthoringPath,
    existingRule: ResearchRuleRecord?
): AuthoringPath {
    if (existingRule != null && existingRule.id == savedId) {
        return existingRule.authoringPath
    }
    if (draftId == savedId) {
        return draftPath
    }
    return fallbackPath
}

internal fun formatRecorderCycleSummary(
    triggered: Int,
    alreadyEvaluated: Int,
    cooldown: Int,
    missingLookback: Int,
    sessionCapSkipped: Int,
    conflicts: Int = 0
): String = buildString {
    append("triggered=$triggered · skip: wm=$alreadyEvaluated, cd=$cooldown, lb=$missingLookback, cap=$sessionCapSkipped")
    if (conflicts > 0) append(", dup=$conflicts")
}
