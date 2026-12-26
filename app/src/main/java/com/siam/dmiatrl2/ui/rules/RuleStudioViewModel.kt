package com.siam.dmiatrl2.ui.rules

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.siam.dmiatrl2.core.chart.BinanceFuturesClient
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.SqliteChartStore
import com.siam.dmiatrl2.core.market.MarketUniverseSnapshot
import com.siam.dmiatrl2.core.market.ScanScopeMode
import com.siam.dmiatrl2.core.engine.PersistedEngineState
import com.siam.dmiatrl2.core.engine.StageHysteresisTracker
import com.siam.dmiatrl2.core.engine.TelemetryHistoryBuffer
import com.siam.dmiatrl2.core.harvester.AllowedExportType
import com.siam.dmiatrl2.core.harvester.BoundedRecordingConfig
import com.siam.dmiatrl2.core.harvester.HarvestAppendResult
import com.siam.dmiatrl2.core.harvester.LocalMarketScheduler
import com.siam.dmiatrl2.core.harvester.LocalMlHarvestStore
import com.siam.dmiatrl2.core.harvester.LocalRuleEventRecorder
import com.siam.dmiatrl2.core.harvester.RecordedObservationEvent
import com.siam.dmiatrl2.core.harvester.ResearchFilterState
import com.siam.dmiatrl2.core.harvester.RestrictedExporter
import com.siam.dmiatrl2.core.harvester.SchedulerState
import com.siam.dmiatrl2.core.harvester.SqliteResearchStore
import com.siam.dmiatrl2.core.harvester.StoragePolicyGuard
import com.siam.dmiatrl2.core.harvester.StorageUsageSummary
import com.siam.dmiatrl2.core.harvester.TrackedOutcome
import com.siam.dmiatrl2.core.harvester.TrajectoryPoint
import java.io.File
import com.siam.dmiatrl2.core.rules.AuthoringPath
import com.siam.dmiatrl2.core.rules.ConditionOp
import com.siam.dmiatrl2.core.rules.EvaluationSource
import com.siam.dmiatrl2.core.rules.FieldValueType
import com.siam.dmiatrl2.core.rules.ResearchRule
import com.siam.dmiatrl2.core.rules.RuleCondition
import com.siam.dmiatrl2.core.rules.RuleConditionGroup
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.rules.RuleEvaluationRunReport
import com.siam.dmiatrl2.core.rules.RuleEvaluationRunner
import com.siam.dmiatrl2.core.rules.RuleJsonCodec
import com.siam.dmiatrl2.core.rules.RuleLogicOp
import com.siam.dmiatrl2.core.rules.RuleValidator
import com.siam.dmiatrl2.core.rules.TelemetryFieldCatalog
import com.siam.dmiatrl2.core.rules.TelemetryToRuleBuilder
import com.siam.dmiatrl2.core.telemetry.StreamingMlHarvestImporter
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

enum class StudioTab(val label: String) {
    RULES("Rules"),
    EVENTS("Events"),
    OUTCOMES("Outcomes"),
    ML_HARVEST("ML Harvest")
}

enum class RuleEditorMode(val label: String) {
    LIST("List"),
    JSON_EDITOR("JSON"),
    VISUAL_BUILDER("Visual"),
    TELEMETRY_DRAFT("From Telemetry")
}

data class RuleStudioUiState(
    val activeTab: StudioTab = StudioTab.RULES,
    val editorMode: RuleEditorMode = RuleEditorMode.LIST,
    val rules: List<ResearchRule> = emptyList(),
    val events: List<RecordedObservationEvent> = emptyList(),
    val outcomes: List<TrackedOutcome> = emptyList(),
    val liveSnapshots: List<TelemetrySnapshot> = emptyList(),
    val importedSnapshots: List<TelemetrySnapshot> = emptyList(),
    val totalSnapshotCount: Int = 0,
    val draftRule: ResearchRule = ResearchRule(
        id = "rule-${UUID.randomUUID().toString().take(8)}",
        name = "New Research Rule",
        enabled = false,
        direction = RuleDirection.NEUTRAL,
        groups = listOf(RuleConditionGroup(id = "grp-1", logic = RuleLogicOp.AND))
    ),
    val jsonDraftText: String = "",
    val validationErrors: List<String> = emptyList(),
    val rawConditionErrors: Map<String, String> = emptyMap(),
    val selectedTrajectoryEvent: RecordedObservationEvent? = null,
    val lastEvaluationReport: RuleEvaluationRunReport? = null,
    val eventsFilter: ResearchFilterState = ResearchFilterState(),
    val outcomesFilter: ResearchFilterState = ResearchFilterState(),
    val scheduler: SchedulerState = SchedulerState(),
    val recordingConfig: BoundedRecordingConfig = BoundedRecordingConfig(),
    val storageSummary: StorageUsageSummary = StorageUsageSummary(),
    val isBusy: Boolean = false,
    val notice: String? = null,
    val allowedExportTypes: List<AllowedExportType> = RestrictedExporter.allowedTypes
)

class RuleStudioViewModel(application: Application) : AndroidViewModel(application) {
    private val researchStore = SqliteResearchStore(application)
    private val chartStore = SqliteChartStore(application)
    private val importer = StreamingMlHarvestImporter()
    private val recordingConfig = BoundedRecordingConfig()
    private val binanceApi = BinanceFuturesClient()
    private val historyBuffer = TelemetryHistoryBuffer()
    private val hysteresisTracker = StageHysteresisTracker()
    private val eventRecorder = LocalRuleEventRecorder(recordingConfig)
    private val mlHarvestStore = LocalMlHarvestStore(
        archiveDir = File(application.filesDir, "ml_harvest_archives"),
        config = recordingConfig
    )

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

    init {
        viewModelScope.launch {
            scheduler.state.collect { schState ->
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
            var restoredConfig = _uiState.value.recordingConfig
            researchStore.loadEngineState()?.let { persisted ->
                hysteresisTracker.restoreStates(persisted.hysteresis)
                historyBuffer.restoreOiStreaks(persisted.oiStreaks)
                eventRecorder.restoreState(
                    barCloseByKey = persisted.lastEvaluatedBarClose,
                    cooldownByKey = persisted.cooldownRemaining,
                    existingEventIds = events.map { it.eventId }
                )
                persisted.recordingConfigJson?.let { rawCfg ->
                    runCatching {
                        kotlinx.serialization.json.Json.decodeFromString(BoundedRecordingConfig.serializer(), rawCfg)
                    }.getOrNull()?.let { cfg ->
                        restoredConfig = cfg
                        eventRecorder.updateConfig(cfg)
                    }
                }
            } ?: run {
                eventRecorder.restoreState(emptyMap(), emptyMap(), events.map { it.eventId })
            }
            val changedOutcomes = eventRecorder.restorePendingOutcomes(outcomes, nowMs)
            if (changedOutcomes.isNotEmpty()) {
                researchStore.upsertOutcomes(changedOutcomes)
            }
            val refreshedOutcomes = if (changedOutcomes.isNotEmpty()) researchStore.loadOutcomes() else outcomes
            val cachedUniverse = chartStore.loadMarketUniverse("USDT")
            if (cachedUniverse != null && cachedUniverse.symbols.isNotEmpty()) {
                scheduler.updateUniverse(
                    symbols = cachedUniverse.symbols,
                    quoteVolume24hBySymbol = cachedUniverse.quoteVolume24hBySymbol,
                    fetchedAtMs = cachedUniverse.fetchedAtMs
                )
            }
            val storage = withContext(Dispatchers.IO) {
                mlHarvestStore.storageSummary(researchStore.dbSizeBytes())
            }
            _uiState.update {
                it.copy(
                    rules = rules,
                    events = events,
                    outcomes = refreshedOutcomes,
                    importedSnapshots = snaps,
                    totalSnapshotCount = totalSnaps,
                    recordingConfig = restoredConfig,
                    storageSummary = storage,
                    notice = when {
                        recoveredCount > 0 -> "Marked $recoveredCount interrupted trajectory session(s); resumed ${eventRecorder.activeOutcomeCount()} pending outcome(s)."
                        changedOutcomes.isNotEmpty() -> "Updated ${changedOutcomes.size} pending outcome(s) with gap/recovery status."
                        else -> it.notice
                    }
                )
            }
        }
    }

    fun startScheduler() = scheduler.start()
    fun pauseScheduler() = scheduler.pause()
    fun cancelScan() = scheduler.cancelScan()
    fun scanOnce() = scheduler.scanOnce()
    fun toggleSchedulerTimeframe(tf: ChartTimeframe) = scheduler.toggleTimeframe(tf)
    fun setScanScopeMode(mode: ScanScopeMode) = scheduler.setScopeMode(mode)
    fun setTopNCount(n: Int) = scheduler.setTopNCount(n)
    fun setWatchlistFromCsv(raw: String) {
        val list = raw.split(',', ' ', '\n', '\t')
        scheduler.setWatchlist(list)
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

    /** Looks up an exact persisted snapshot (live, archive, or reconstructed) from SQLite. */
    suspend fun findPersistedSnapshotForBar(
        symbol: String,
        tf: ChartTimeframe,
        barCloseMs: Long
    ): TelemetrySnapshot? = researchStore.findSnapshotForBar(symbol, tf.apiValue, barCloseMs)

    private suspend fun handleLocalSnapshot(snapshot: TelemetrySnapshot, deferUiReload: Boolean) {
        val enabledRules = _uiState.value.rules.filter { it.enabled }
        val step = eventRecorder.onSnapshot(snapshot, enabledRules)
        val skippedEv = if (step.updatedEvents.isNotEmpty()) {
            researchStore.upsertEvents(step.updatedEvents)
        } else 0
        val skippedOut = if (step.updatedOutcomes.isNotEmpty()) {
            researchStore.upsertOutcomes(step.updatedOutcomes)
        } else 0
        if (step.newlyTriggeredCount > 0) {
            persistEngineState()
        }
        // Persist compact snapshot (CONFLICT_IGNORE keeps original capturedAtMs/provenance)
        // + deduplicated daily UTC archive with minFreeSpaceMb guard
        researchStore.upsertSnapshot(snapshot)
        val appendRes = withContext(Dispatchers.IO) { mlHarvestStore.appendSnapshot(snapshot) }
        val totalConflicts = step.conflictsSkippedCount + skippedEv + skippedOut

        if (deferUiReload && step.updatedEvents.isEmpty() && step.updatedOutcomes.isEmpty() &&
            appendRes !is HarvestAppendResult.BlockedLowSpace && totalConflicts == 0
        ) {
            return
        }

        val storage = withContext(Dispatchers.IO) { mlHarvestStore.storageSummary(researchStore.dbSizeBytes()) }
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
                storageSummary = storage,
                notice = when {
                    appendRes is HarvestAppendResult.BlockedLowSpace ->
                        "Harvest write blocked: ${appendRes.freeMb} MB free (< ${appendRes.requiredMb} MB min)."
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
        persistEngineState()
        val events = researchStore.loadEvents(limit = 500)
        val outcomes = mergeOutcomes(researchStore.loadOutcomes(limit = 500), _uiState.value.outcomes)
        val snaps = researchStore.loadSnapshots()
        val totalSnaps = researchStore.countSnapshots()
        val storage = withContext(Dispatchers.IO) { mlHarvestStore.storageSummary(researchStore.dbSizeBytes()) }
        _uiState.update {
            it.copy(
                events = events,
                outcomes = outcomes,
                importedSnapshots = snaps,
                totalSnapshotCount = totalSnaps,
                storageSummary = storage
            )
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
            val cutoff = StoragePolicyGuard.retentionCutoffMs(now, recordingConfig)
            val deletedFiles = withContext(Dispatchers.IO) { mlHarvestStore.pruneExpiredArchives(now) }
            val deletedRows = researchStore.pruneOlderThan(cutoff)
            val events = researchStore.loadEvents()
            val outcomes = researchStore.loadOutcomes()
            val snaps = researchStore.loadSnapshots()
            val totalSnaps = researchStore.countSnapshots()
            val storage = withContext(Dispatchers.IO) { mlHarvestStore.storageSummary(researchStore.dbSizeBytes()) }
            _uiState.update {
                it.copy(
                    isBusy = false,
                    events = events,
                    outcomes = outcomes,
                    importedSnapshots = snaps,
                    totalSnapshotCount = totalSnaps,
                    storageSummary = storage,
                    notice = "Pruned $deletedFiles archive(s) & $deletedRows DB row(s) older than ${recordingConfig.retentionDays}d."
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
                        jsonDraftText = RuleJsonCodec.encode(state.draftRule),
                        validationErrors = emptyList()
                    )
                }
                state.editorMode == RuleEditorMode.JSON_EDITOR && mode != RuleEditorMode.JSON_EDITOR && state.jsonDraftText.isNotBlank() -> {
                    val decoded = RuleJsonCodec.decode(state.jsonDraftText)
                    if (decoded.isSuccess) {
                        state.copy(
                            editorMode = mode,
                            draftRule = decoded.getOrThrow(),
                            validationErrors = emptyList(),
                            rawConditionErrors = emptyMap()
                        )
                    } else {
                        state.copy(
                            validationErrors = listOf("Fix JSON syntax before switching back: ${decoded.exceptionOrNull()?.message}")
                        )
                    }
                }
                else -> state.copy(editorMode = mode, validationErrors = emptyList())
            }
        }
    }

    fun openForContext(symbol: String, tf: ChartTimeframe) {
        _uiState.update {
            it.copy(
                activeTab = StudioTab.RULES,
                draftRule = it.draftRule.copy(symbolScope = null, timeframeScope = tf),
                notice = "Context set to ${tf.label} · Symbol Scope: All Symbols (chart was $symbol)"
            )
        }
    }

    fun startNewJsonRule() {
        val fresh = ResearchRule(
            id = "rule-${UUID.randomUUID().toString().take(8)}",
            name = "Manual JSON Rule",
            enabled = false,
            direction = RuleDirection.NEUTRAL,
            authoringPath = AuthoringPath.JSON_EDITOR,
            groups = listOf(
                RuleConditionGroup(
                    id = "grp-1",
                    logic = RuleLogicOp.AND,
                    conditions = listOf(
                        RuleCondition(
                            fieldId = "STRUCT",
                            fieldType = FieldValueType.NUMBER,
                            op = ConditionOp.GTE,
                            numericValue = 60.0
                        )
                    )
                )
            )
        )
        _uiState.update {
            it.copy(
                activeTab = StudioTab.RULES,
                editorMode = RuleEditorMode.JSON_EDITOR,
                draftRule = fresh,
                jsonDraftText = RuleJsonCodec.encode(fresh),
                validationErrors = emptyList()
            )
        }
    }

    fun startNewVisualRule() {
        val fresh = ResearchRule(
            id = "rule-${UUID.randomUUID().toString().take(8)}",
            name = "Visual Research Rule",
            enabled = false,
            direction = RuleDirection.NEUTRAL,
            authoringPath = AuthoringPath.VISUAL_BUILDER,
            groups = listOf(RuleConditionGroup(id = "grp-1", logic = RuleLogicOp.AND))
        )
        _uiState.update {
            it.copy(
                activeTab = StudioTab.RULES,
                editorMode = RuleEditorMode.VISUAL_BUILDER,
                draftRule = fresh,
                validationErrors = emptyList()
            )
        }
    }

    fun editExistingRule(rule: ResearchRule, asJson: Boolean = false) {
        _uiState.update {
            it.copy(
                activeTab = StudioTab.RULES,
                editorMode = if (asJson) RuleEditorMode.JSON_EDITOR else RuleEditorMode.VISUAL_BUILDER,
                draftRule = rule,
                jsonDraftText = RuleJsonCodec.encode(rule),
                validationErrors = emptyList()
            )
        }
    }

    /** Method 3: Seed from a TelemetrySnapshot — always DISABLED by default. */
    fun seedMethod3FromSnapshot(snapshot: TelemetrySnapshot) {
        val draft = TelemetryToRuleBuilder.buildDraftFromSnapshot(snapshot, direction = RuleDirection.NEUTRAL)
        _uiState.update {
            it.copy(
                activeTab = StudioTab.RULES,
                editorMode = RuleEditorMode.TELEMETRY_DRAFT,
                draftRule = draft,
                jsonDraftText = RuleJsonCodec.encode(draft),
                validationErrors = emptyList(),
                notice = "Loaded ${draft.groups.sumOf { g -> g.conditions.size }} compatible fields from ${snapshot.symbol} ${snapshot.timeframe} (${snapshot.provenance.label})."
            )
        }
    }

    /** Method 3: Seed from an exact TrajectoryPoint (PRE/TRIGGER/POST) — always DISABLED by default. */
    fun seedMethod3FromTrajectoryPoint(event: RecordedObservationEvent, point: TrajectoryPoint) {
        val draft = TelemetryToRuleBuilder.buildDraftFromTrajectoryPoint(
            point = point,
            symbol = event.symbol,
            timeframe = event.timeframe,
            eventId = event.eventId,
            direction = RuleDirection.NEUTRAL
        )
        _uiState.update {
            it.copy(
                selectedTrajectoryEvent = null,
                activeTab = StudioTab.RULES,
                editorMode = RuleEditorMode.TELEMETRY_DRAFT,
                draftRule = draft,
                jsonDraftText = RuleJsonCodec.encode(draft),
                validationErrors = emptyList(),
                notice = "Loaded ${draft.groups.sumOf { g -> g.conditions.size }} fields from ${event.symbol} step ${draft.provenance?.relativeStepLabel}."
            )
        }
    }

    fun updateJsonText(text: String) {
        _uiState.update { it.copy(jsonDraftText = text, validationErrors = emptyList()) }
    }

    fun updateDraftRule(transform: (ResearchRule) -> ResearchRule) {
        _uiState.update { state ->
            val updated = transform(state.draftRule)
            state.copy(draftRule = updated, validationErrors = emptyList())
        }
    }

    fun toggleGroupConditions(groupId: String, enabled: Boolean) {
        updateDraftRule { rule ->
            rule.copy(groups = rule.groups.map { g ->
                if (g.id == groupId) g.copy(conditions = g.conditions.map { it.copy(enabled = enabled) }) else g
            })
        }
    }

    fun removeGroup(groupId: String) {
        updateDraftRule { rule -> rule.copy(groups = rule.groups.filterNot { it.id == groupId }) }
    }

    /** One-tap helper clearing low-information defaults (`bool == false` or `NONE`/`NEUTRAL` enums). */
    fun pruneQuietDefaultConditions() {
        var pruned = 0
        _uiState.update { state ->
            val updated = state.draftRule.copy(
                groups = state.draftRule.groups.map { g ->
                    g.copy(conditions = g.conditions.map { c ->
                        if (c.enabled && TelemetryFieldCatalog.isQuietDefaultCondition(c)) {
                            pruned++
                            c.copy(enabled = false)
                        } else c
                    })
                }
            )
            state.copy(
                draftRule = updated,
                validationErrors = emptyList(),
                notice = if (pruned > 0) "Unchecked $pruned quiet default flag(s) (false / NONE / NEUTRAL)."
                else "No active quiet default flags to uncheck."
            )
        }
    }

    fun toggleCondition(groupId: String, conditionId: String) {
        updateDraftRule { rule ->
            rule.copy(groups = rule.groups.map { g ->
                if (g.id == groupId) {
                    g.copy(conditions = g.conditions.map { c ->
                        if (c.id == conditionId) c.copy(enabled = !c.enabled) else c
                    })
                } else g
            })
        }
    }

    fun addGroup(logic: RuleLogicOp = RuleLogicOp.AND) {
        updateDraftRule { rule ->
            val nextIdx = rule.groups.size + 1
            var newId = "grp-$nextIdx"
            val existingIds = rule.groups.map { it.id }.toSet()
            var suffix = nextIdx
            while (newId in existingIds) {
                suffix++
                newId = "grp-$suffix"
            }
            rule.copy(groups = rule.groups + RuleConditionGroup(id = newId, logic = logic))
        }
    }

    fun setGroupLogic(groupId: String, logic: RuleLogicOp) {
        updateDraftRule { rule ->
            rule.copy(groups = rule.groups.map { g ->
                if (g.id == groupId) g.copy(logic = logic) else g
            })
        }
    }

    fun updateCondition(groupId: String, conditionId: String, transform: (RuleCondition) -> RuleCondition) {
        updateDraftRule { rule ->
            rule.copy(groups = rule.groups.map { g ->
                if (g.id == groupId) {
                    g.copy(conditions = g.conditions.map { c ->
                        if (c.id == conditionId) transform(c) else c
                    })
                } else g
            })
        }
    }

    fun setConditionRawError(conditionId: String, error: String?) {
        _uiState.update { state ->
            val next = if (error == null) state.rawConditionErrors - conditionId
            else state.rawConditionErrors + (conditionId to error)
            state.copy(rawConditionErrors = next)
        }
    }

    fun removeCondition(groupId: String, conditionId: String) {
        _uiState.update { state ->
            state.copy(
                draftRule = state.draftRule.copy(groups = state.draftRule.groups.map { g ->
                    if (g.id == groupId) g.copy(conditions = g.conditions.filterNot { it.id == conditionId }) else g
                }),
                rawConditionErrors = state.rawConditionErrors - conditionId,
                validationErrors = emptyList()
            )
        }
    }

    fun addConditionFromCatalog(fieldId: String, targetGroupId: String? = null) {
        val spec = TelemetryFieldCatalog.find(fieldId) ?: return
        val newCond = when (spec.type) {
            FieldValueType.NUMBER -> RuleCondition(
                fieldId = spec.id,
                fieldType = FieldValueType.NUMBER,
                op = ConditionOp.GTE,
                numericValue = ((spec.minHint + spec.maxHint) / 2.0)
            )
            FieldValueType.ENUM -> RuleCondition(
                fieldId = spec.id,
                fieldType = FieldValueType.ENUM,
                op = ConditionOp.EQ,
                enumValue = spec.enumOptions.firstOrNull() ?: "NEUTRAL"
            )
            FieldValueType.BOOLEAN -> RuleCondition(
                fieldId = spec.id,
                fieldType = FieldValueType.BOOLEAN,
                op = ConditionOp.EQ,
                booleanValue = true
            )
        }
        updateDraftRule { rule ->
            val targetId = targetGroupId?.takeIf { id -> rule.groups.any { it.id == id } }
                ?: rule.groups.firstOrNull()?.id
            if (targetId == null) {
                rule.copy(groups = listOf(RuleConditionGroup(id = "grp-1", conditions = listOf(newCond))))
            } else {
                rule.copy(groups = rule.groups.map { g ->
                    if (g.id == targetId) g.copy(conditions = g.conditions + newCond) else g
                })
            }
        }
    }

    fun saveFromJsonEditor() {
        val state = _uiState.value
        val raw = state.jsonDraftText
        val decoded = RuleJsonCodec.decode(raw).getOrElse { err ->
            _uiState.update { it.copy(validationErrors = listOf("JSON parse error: ${err.message}")) }
            return
        }
        val existing = state.rules.firstOrNull { it.id == decoded.id }
        val preservedPath = resolveAuthoringPathOnSave(
            decoded = decoded,
            currentDraft = state.draftRule,
            existingRule = existing
        )
        saveRuleInternal(decoded.copy(authoringPath = preservedPath))
    }

    fun saveCurrentDraft(forceDisabled: Boolean = false) {
        val state = _uiState.value
        val activeRawErrors = state.rawConditionErrors.filterKeys { cid ->
            state.draftRule.groups.any { g -> g.conditions.any { it.id == cid && it.enabled } }
        }
        if (activeRawErrors.isNotEmpty()) {
            _uiState.update { it.copy(validationErrors = activeRawErrors.values.toList()) }
            return
        }
        val existing = state.rules.firstOrNull { it.id == state.draftRule.id }
        val preservedPath = existing?.authoringPath ?: state.draftRule.authoringPath
        val toSave = state.draftRule.copy(
            enabled = if (forceDisabled) false else state.draftRule.enabled,
            authoringPath = preservedPath
        )
        saveRuleInternal(toSave)
    }

    private fun saveRuleInternal(rule: ResearchRule) {
        val validation = RuleValidator.validate(rule)
        if (!validation.isValid) {
            _uiState.update { it.copy(validationErrors = validation.errors) }
            return
        }
        viewModelScope.launch {
            val saved = researchStore.saveRule(rule)
            val all = researchStore.loadRules()
            _uiState.update {
                it.copy(
                    rules = all,
                    editorMode = RuleEditorMode.LIST,
                    validationErrors = emptyList(),
                    notice = "Saved '${saved.name}' rev.${saved.revision} (${if (saved.enabled) "ENABLED" else "DISABLED"}, ${saved.direction.label})."
                )
            }
        }
    }

    fun toggleRuleEnabled(rule: ResearchRule) {
        viewModelScope.launch {
            researchStore.setRuleEnabled(rule.id, !rule.enabled)
            val all = researchStore.loadRules()
            _uiState.update { it.copy(rules = all) }
        }
    }

    fun duplicateRule(rule: ResearchRule) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val copy = rule.copy(
                id = "rule-${UUID.randomUUID().toString().take(8)}",
                name = if (rule.name.endsWith(" (Copy)")) rule.name else "${rule.name} (Copy)",
                revision = 1,
                enabled = false, // Duplicates always start disabled until reviewed
                createdAtMs = now,
                updatedAtMs = now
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
        viewModelScope.launch { persistEngineState() }
    }

    fun deleteRule(rule: ResearchRule) {
        viewModelScope.launch {
            researchStore.deleteRule(rule.id)
            _uiState.update { it.copy(rules = researchStore.loadRules(), notice = "Deleted '${rule.name}'.") }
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

    fun runEvaluation(rule: ResearchRule, source: EvaluationSource) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val state = _uiState.value
            val snaps = when (source) {
                EvaluationSource.LIVE_SNAPSHOTS -> state.liveSnapshots
                EvaluationSource.PERSISTED_HARVEST -> researchStore.loadAllSnapshotsForReplay(
                    symbol = rule.symbolScope,
                    timeframe = rule.timeframeScope?.apiValue
                )
            }
            val report = withContext(Dispatchers.Default) {
                RuleEvaluationRunner.evaluateSnapshots(rule, snaps, source)
            }
            _uiState.update {
                it.copy(
                    isBusy = false,
                    lastEvaluationReport = report,
                    notice = "Evaluated '${rule.name}' on ${report.totalRowsScanned} row(s): ${report.matches.size} match(es), ${report.suppressedByCooldown} cooldown, ${report.skippedDueToMissingFields} missing."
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
            // Fall back to matching live or imported snapshot by symbol/timeframe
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

    fun importHarvestArchiveUri(uri: Uri, sourceName: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, notice = "Importing $sourceName…") }
            val summary = withContext(Dispatchers.IO) {
                val stream = getApplication<Application>().contentResolver.openInputStream(uri)
                    ?: return@withContext null
                stream.use { s ->
                    importer.importStream(s, sourceName) { snap ->
                        researchStore.upsertSnapshot(snap)
                    }
                }
            }
            val snaps = researchStore.loadSnapshots()
            val totalSnaps = researchStore.countSnapshots()
            _uiState.update {
                it.copy(
                    isBusy = false,
                    importedSnapshots = snaps,
                    totalSnapshotCount = totalSnaps,
                    notice = when {
                        summary == null -> "Unable to open selected file."
                        summary.error != null -> "Import failed: ${summary.error}"
                        else -> "Imported ${summary.rowsImported} rows from ${summary.entriesProcessed} CSV(s), schema v${summary.schemaVersion ?: "?"}."
                    }
                )
            }
        }
    }

    /** Restricted export writer — ONLY TRAJECTORY_EXPORT or ML_HARVEST_EXPORT. */
    fun exportToUri(type: AllowedExportType, uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val count = withContext(Dispatchers.IO) {
                val os = getApplication<Application>().contentResolver.openOutputStream(uri)
                    ?: return@withContext -1
                os.use { out ->
                    when (type) {
                        AllowedExportType.TRAJECTORY_EXPORT -> RestrictedExporter.exportTrajectoriesCsv(_uiState.value.events, out, _uiState.value.outcomes)
                        AllowedExportType.ML_HARVEST_EXPORT -> RestrictedExporter.exportMlHarvestSnapshotsStreaming(out) { emit ->
                            researchStore.streamAllSnapshots(consumer = emit)
                        }
                    }
                }
            }
            _uiState.update {
                it.copy(
                    isBusy = false,
                    notice = if (count >= 0) "${type.label}: exported $count row(s)." else "${type.label}: failed to open output stream."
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
 * another editor tab (e.g., editing a Method 3 `TELEMETRY_SELECTION` draft in JSON Editor
 * or Visual Builder), while honoring the declared path on newly created rules.
 */
internal fun resolveAuthoringPathOnSave(
    decoded: ResearchRule,
    currentDraft: ResearchRule,
    existingRule: ResearchRule?
): AuthoringPath {
    if (existingRule != null && existingRule.id == decoded.id) {
        return existingRule.authoringPath
    }
    if (currentDraft.id == decoded.id) {
        return currentDraft.authoringPath
    }
    return decoded.authoringPath
}
