package com.siam.dmiatrl2.ui.rules

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.harvester.AllowedExportType
import com.siam.dmiatrl2.core.harvester.RecordedObservationEvent
import com.siam.dmiatrl2.core.harvester.RestrictedExporter
import com.siam.dmiatrl2.core.harvester.ScannerHarvesterMapper
import com.siam.dmiatrl2.core.harvester.SqliteResearchStore
import com.siam.dmiatrl2.core.harvester.TrackedOutcome
import com.siam.dmiatrl2.core.harvester.TrajectoryPoint
import com.siam.dmiatrl2.core.rules.AuthoringPath
import com.siam.dmiatrl2.core.rules.ConditionOp
import com.siam.dmiatrl2.core.rules.FieldValueType
import com.siam.dmiatrl2.core.rules.ResearchRule
import com.siam.dmiatrl2.core.rules.RuleCondition
import com.siam.dmiatrl2.core.rules.RuleConditionGroup
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.rules.RuleJsonCodec
import com.siam.dmiatrl2.core.rules.RuleLogicOp
import com.siam.dmiatrl2.core.rules.RuleValidator
import com.siam.dmiatrl2.core.rules.TelemetryFieldCatalog
import com.siam.dmiatrl2.core.rules.TelemetryToRuleBuilder
import com.siam.dmiatrl2.core.telemetry.AndroidScannerTelemetryClient
import com.siam.dmiatrl2.core.telemetry.IpcReadResult
import com.siam.dmiatrl2.core.telemetry.ProviderHealthState
import com.siam.dmiatrl2.core.telemetry.ProviderHealthStatus
import com.siam.dmiatrl2.core.telemetry.StreamingMlHarvestImporter
import com.siam.dmiatrl2.core.telemetry.TelemetryHealthDto
import com.siam.dmiatrl2.core.telemetry.TelemetryQuery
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
    val ipcHealth: ProviderHealthStatus = ProviderHealthStatus(ProviderHealthState.NO_DATA, 0L, detail = "Not checked"),
    val healthDto: TelemetryHealthDto? = null,
    val rules: List<ResearchRule> = emptyList(),
    val events: List<RecordedObservationEvent> = emptyList(),
    val outcomes: List<TrackedOutcome> = emptyList(),
    val liveSnapshots: List<TelemetrySnapshot> = emptyList(),
    val importedSnapshots: List<TelemetrySnapshot> = emptyList(),
    val draftRule: ResearchRule = ResearchRule(
        id = "rule-${UUID.randomUUID().toString().take(8)}",
        name = "New Research Rule",
        enabled = false,
        direction = RuleDirection.NEUTRAL,
        groups = listOf(RuleConditionGroup(id = "grp-1", logic = RuleLogicOp.AND))
    ),
    val jsonDraftText: String = "",
    val validationErrors: List<String> = emptyList(),
    val selectedTrajectoryEvent: RecordedObservationEvent? = null,
    val isBusy: Boolean = false,
    val notice: String? = null,
    val allowedExportTypes: List<AllowedExportType> = RestrictedExporter.allowedTypes
)

class RuleStudioViewModel(application: Application) : AndroidViewModel(application) {
    private val ipcClient = AndroidScannerTelemetryClient(application)
    private val researchStore = SqliteResearchStore(application)
    private val importer = StreamingMlHarvestImporter()

    private val _uiState = MutableStateFlow(RuleStudioUiState())
    val uiState: StateFlow<RuleStudioUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val rules = researchStore.loadRules()
            val events = researchStore.loadEvents()
            val snaps = researchStore.loadSnapshots()
            _uiState.update { it.copy(rules = rules, events = events, importedSnapshots = snaps) }
        }
    }

    fun selectTab(tab: StudioTab) {
        _uiState.update { it.copy(activeTab = tab, notice = null) }
    }

    fun setEditorMode(mode: RuleEditorMode) {
        _uiState.update { state ->
            val jsonText = if (mode == RuleEditorMode.JSON_EDITOR) RuleJsonCodec.encode(state.draftRule) else state.jsonDraftText
            state.copy(editorMode = mode, jsonDraftText = jsonText, validationErrors = emptyList())
        }
    }

    fun openForContext(symbol: String, tf: ChartTimeframe) {
        _uiState.update {
            it.copy(
                activeTab = StudioTab.RULES,
                draftRule = it.draftRule.copy(symbolScope = symbol, timeframeScope = tf),
                notice = "Context set to $symbol ${tf.label}"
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

    fun removeCondition(groupId: String, conditionId: String) {
        updateDraftRule { rule ->
            rule.copy(groups = rule.groups.map { g ->
                if (g.id == groupId) g.copy(conditions = g.conditions.filterNot { it.id == conditionId }) else g
            })
        }
    }

    fun addConditionFromCatalog(fieldId: String) {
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
            val targetGroup = rule.groups.firstOrNull()
            if (targetGroup == null) {
                rule.copy(groups = listOf(RuleConditionGroup(id = "grp-1", conditions = listOf(newCond))))
            } else {
                rule.copy(groups = rule.groups.mapIndexed { idx, g ->
                    if (idx == 0) g.copy(conditions = g.conditions + newCond) else g
                })
            }
        }
    }

    fun saveFromJsonEditor() {
        val raw = _uiState.value.jsonDraftText
        val decoded = RuleJsonCodec.decode(raw).getOrElse { err ->
            _uiState.update { it.copy(validationErrors = listOf("JSON parse error: ${err.message}")) }
            return
        }
        saveRuleInternal(decoded.copy(authoringPath = AuthoringPath.JSON_EDITOR))
    }

    fun saveCurrentDraft(forceDisabled: Boolean = false) {
        val draft = _uiState.value.draftRule
        val toSave = if (forceDisabled) draft.copy(enabled = false) else draft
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
            researchStore.saveRule(rule.copy(enabled = !rule.enabled))
            val all = researchStore.loadRules()
            _uiState.update { it.copy(rules = all) }
        }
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

    fun refreshIpcOverview() {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val hRes = ipcClient.fetchHealth()
            val healthStatus = when (hRes) {
                is IpcReadResult.Success -> hRes.health
                is IpcReadResult.Unavailable -> hRes.health
            }
            val healthDto = (hRes as? IpcReadResult.Success)?.data
            val snapRes = ipcClient.fetchSnapshot(TelemetryQuery(limit = 40))
            val liveSnaps = (snapRes as? IpcReadResult.Success)?.data?.rows?.map {
                it.toTelemetrySnapshot(headerFingerprint = healthDto?.mlHarvestHeaderFingerprint)
            }.orEmpty()
            val evRes = ipcClient.fetchEvents(TelemetryQuery(limit = 50))
            val mappedEvents = (evRes as? IpcReadResult.Success)?.data?.events?.map {
                ScannerHarvesterMapper.mapEventDto(it)
            }.orEmpty()
            if (mappedEvents.isNotEmpty()) {
                researchStore.upsertEvents(mappedEvents)
            }
            val outRes = ipcClient.fetchOutcomesCsv(TelemetryQuery(limit = 100))
            val outcomes = (outRes as? IpcReadResult.Success)?.data?.let {
                ScannerHarvesterMapper.parseOutcomesCsv(it)
            }.orEmpty()

            val persistedEvents = researchStore.loadEvents()
            _uiState.update {
                it.copy(
                    ipcHealth = healthStatus,
                    healthDto = healthDto,
                    liveSnapshots = liveSnaps,
                    events = persistedEvents,
                    outcomes = outcomes,
                    isBusy = false
                )
            }
        }
    }

    fun syncTrajectoriesFromIpc() {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, notice = "Streaming /trajectories…") }
            val res = ipcClient.openTrajectoriesStream(TelemetryQuery(limit = 30))
            when (res) {
                is IpcReadResult.Unavailable -> _uiState.update {
                    it.copy(isBusy = false, notice = "/trajectories unavailable: ${res.health.detail}")
                }
                is IpcReadResult.Success -> {
                    val parsed = withContext(Dispatchers.IO) {
                        res.data.use { ScannerHarvesterMapper.parseTrajectoriesStream(it, maxEvents = 30) }
                    }
                    if (parsed.isNotEmpty()) researchStore.upsertEvents(parsed)
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            events = researchStore.loadEvents(),
                            notice = "Imported ${parsed.size} trajectory window(s) from Scanner IPC."
                        )
                    }
                }
            }
        }
    }

    fun syncMlHarvestFromIpc() {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, notice = "Streaming /ml_harvest…") }
            val res = ipcClient.openMlHarvestStream(TelemetryQuery(limit = 200))
            when (res) {
                is IpcReadResult.Unavailable -> _uiState.update {
                    it.copy(isBusy = false, notice = "/ml_harvest unavailable: ${res.health.detail}")
                }
                is IpcReadResult.Success -> {
                    val collected = ArrayList<TelemetrySnapshot>()
                    val summary = withContext(Dispatchers.IO) {
                        res.data.use { stream ->
                            importer.importStream(stream, "ipc_ml_harvest.csv") { snap ->
                                researchStore.upsertSnapshot(snap)
                                collected.add(snap)
                            }
                        }
                    }
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            importedSnapshots = researchStore.loadSnapshots(),
                            notice = summary.error ?: "Streamed ${summary.rowsImported} ML Harvest v${summary.schemaVersion ?: 4} row(s) (skipped=${summary.rowsSkipped})."
                        )
                    }
                }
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
            _uiState.update {
                it.copy(
                    isBusy = false,
                    importedSnapshots = researchStore.loadSnapshots(),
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
                        AllowedExportType.TRAJECTORY_EXPORT -> RestrictedExporter.exportTrajectoriesCsv(_uiState.value.events, out)
                        AllowedExportType.ML_HARVEST_EXPORT -> RestrictedExporter.exportMlHarvestSnapshotsCsv(_uiState.value.importedSnapshots, out)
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
        researchStore.close()
        super.onCleared()
    }
}
