package com.siam.dmiatrl2.core.harvester

import android.content.Context
import com.siam.dmiatrl2.core.chart.BinanceFuturesClient
import com.siam.dmiatrl2.core.chart.CandleWindowMerger
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.SqliteChartStore
import com.siam.dmiatrl2.core.engine.BinanceHistoricalDataSource
import com.siam.dmiatrl2.core.engine.HistoricalTelemetryReconstructor
import com.siam.dmiatrl2.core.engine.PersistedEngineState
import com.siam.dmiatrl2.core.engine.StageHysteresisTracker
import com.siam.dmiatrl2.core.engine.TelemetryHistoryBuffer
import com.siam.dmiatrl2.core.market.MarketUniverseSnapshot
import com.siam.dmiatrl2.core.market.ScanScopeMode
import com.siam.dmiatrl2.core.rules.ResearchRuleRecord
import com.siam.dmiatrl2.core.rules.SnapshotLookbackBuffer
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import com.siam.dmiatrl2.ui.rules.formatRecorderCycleSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicBoolean

data class LocalScannerRuntimeState(
    val initialized: Boolean = false,
    val rules: List<ResearchRuleRecord> = emptyList(),
    val events: List<RecordedObservationEvent> = emptyList(),
    val outcomes: List<TrackedOutcome> = emptyList(),
    val liveSnapshots: List<TelemetrySnapshot> = emptyList(),
    val importedSnapshots: List<TelemetrySnapshot> = emptyList(),
    val totalSnapshotCount: Int = 0,
    val recordingConfig: BoundedRecordingConfig = BoundedRecordingConfig(),
    val scheduler: SchedulerState = SchedulerState(),
    val lastRecorderSummary: String? = null,
    val bgScan: BackgroundScanState = BackgroundScanState(),
    val runtimeNotice: String? = null
)

/**
 * Application-scoped owner for DMIATRL2's local market scanner, rule event recorder,
 * SQLite stores, and overdue outcome catch-up so active **Start** scans continue cleanly
 * inside [ScannerForegroundService] even when `MainActivity` leaves the foreground or closes.
 */
class LocalScannerRuntime(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val researchStore = SqliteResearchStore(appContext)
    val chartStore = SqliteChartStore(appContext)
    private val scannerPrefs = ScannerPreferencesStore.fromContext(appContext)
    private val initialPrefs = scannerPrefs.load()
    private val binanceApi = BinanceFuturesClient()
    private val historicalReconstructor = HistoricalTelemetryReconstructor(
        dataSource = BinanceHistoricalDataSource(binanceApi)
    )
    private val historyBuffer = TelemetryHistoryBuffer()
    private val hysteresisTracker = StageHysteresisTracker()
    private val eventRecorder = LocalRuleEventRecorder(initialPrefs.recordingConfig)
    private val overdueCatchUpMutex = Mutex()
    private val initStarted = AtomicBoolean(false)

    @Volatile private var wasScanning = false
    @Volatile private var cycleTriggered = 0
    @Volatile private var cycleAlreadyEvaluated = 0
    @Volatile private var cycleCooldown = 0
    @Volatile private var cycleMissingLookback = 0
    @Volatile private var cycleSessionCapSkipped = 0
    @Volatile private var cycleConflicts = 0
    @Volatile private var lastNotifyAtMs = 0L

    /** Optional hook so ChartViewModel stays synced when Rule Studio refreshes the universe. */
    var onUniverseRefreshed: ((MarketUniverseSnapshot) -> Unit)? = null

    private val scheduler = LocalMarketScheduler(
        scope = scope,
        api = binanceApi,
        historyBuffer = historyBuffer,
        hysteresisTracker = hysteresisTracker,
        onSnapshotProduced = ::handleLocalSnapshot,
        onCycleCompleted = { handleCycleCompleted() }
    )

    private val _state = MutableStateFlow(
        LocalScannerRuntimeState(recordingConfig = initialPrefs.recordingConfig)
    )
    val state: StateFlow<LocalScannerRuntimeState> = _state.asStateFlow()

    init {
        scheduler.applyPreferences(initialPrefs)
        _state.update { it.copy(scheduler = scheduler.state.value) }
        scope.launch {
            scheduler.state.collect { schState ->
                if (schState.isScanningNow && !wasScanning) {
                    resetCycleCounters()
                }
                wasScanning = schState.isScanningNow
                _state.update { st ->
                    val mergedLive = if (schState.latestSnapshots.isEmpty()) st.liveSnapshots
                    else (schState.latestSnapshots + st.liveSnapshots)
                        .distinctBy { "${it.symbol}|${it.timeframe}|${it.provenance.name}" }
                    st.copy(scheduler = schState, liveSnapshots = mergedLive)
                }
                maybeUpdateNotification(force = !schState.isScanningNow)
            }
        }
        initializeIfNeeded()
    }

    fun initializeIfNeeded() {
        if (!initStarted.compareAndSet(false, true)) return
        scope.launch {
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
            var restoredConfig = _state.value.recordingConfig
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
            _state.update {
                it.copy(
                    initialized = true,
                    rules = rules,
                    events = events,
                    outcomes = refreshedOutcomes,
                    importedSnapshots = snaps,
                    totalSnapshotCount = totalSnaps,
                    recordingConfig = restoredConfig,
                    runtimeNotice = when {
                        recoveredCount > 0 -> "Marked $recoveredCount interrupted trajectory session(s); resumed ${eventRecorder.activeOutcomeCount()} pending outcome(s)."
                        changedOutcomes.isNotEmpty() -> "Updated ${changedOutcomes.size} pending outcome(s) with gap/recovery status."
                        else -> it.runtimeNotice
                    }
                )
            }
            scope.launch {
                if (refreshedOutcomes.any { it.status == OutcomeStatus.PENDING && it.expiresAtMs <= nowMs }) {
                    catchUpOverdueOutcomes(nowMs)
                }
                backfillRecentIncompleteEvents(nowMs)
            }
        }
    }

    fun startBackgroundScan() {
        ScannerForegroundService.cancelTimeoutNotification(appContext)
        _state.update {
            it.copy(bgScan = it.bgScan.copy(pausedBySystemTimeout = false))
        }
        scheduler.start()
        val ok = ScannerForegroundService.start(appContext)
        if (!ok) {
            onServiceStartBlocked("Foreground service unavailable — scanning continues while app stays open.")
        }
    }

    fun pauseScan(fromUser: Boolean = true) {
        scheduler.pause()
        ScannerForegroundService.stop(appContext)
        _state.update {
            it.copy(
                bgScan = it.bgScan.copy(
                    isServiceRunning = false,
                    serviceStartedAtMs = 0L,
                    pausedBySystemTimeout = if (fromUser) false else it.bgScan.pausedBySystemTimeout
                )
            )
        }
        scope.launch { persistEngineState() }
    }

    fun cancelScan() {
        pauseScan(fromUser = true)
    }

    fun scanOnce() = scheduler.scanOnce()

    fun onServiceStarted() {
        val now = System.currentTimeMillis()
        _state.update {
            val startedAt = if (it.bgScan.serviceStartedAtMs > 0L) it.bgScan.serviceStartedAtMs else now
            it.copy(
                bgScan = it.bgScan.copy(
                    isServiceRunning = true,
                    pausedBySystemTimeout = false,
                    serviceStartedAtMs = startedAt
                )
            )
        }
        maybeUpdateNotification(force = true)
    }

    fun onServiceStopped() {
        _state.update {
            it.copy(
                bgScan = it.bgScan.copy(
                    isServiceRunning = false,
                    serviceStartedAtMs = 0L
                )
            )
        }
    }

    fun onServiceStartBlocked(message: String) {
        _state.update {
            it.copy(
                bgScan = it.bgScan.copy(isServiceRunning = false, serviceStartedAtMs = 0L),
                runtimeNotice = message
            )
        }
    }

    fun onServiceTimeout() {
        scheduler.pause()
        _state.update {
            it.copy(
                bgScan = BackgroundScanState(
                    isServiceRunning = false,
                    pausedBySystemTimeout = true,
                    serviceStartedAtMs = 0L
                ),
                runtimeNotice = "Android 6h dataSync limit paused background scanning. Tap Start to resume."
            )
        }
        scope.launch { persistEngineState() }
    }

    fun currentNotificationText(): String {
        val st = _state.value
        val sch = st.scheduler
        val scopeLabel = when (sch.scopeMode) {
            ScanScopeMode.CUSTOM_WATCHLIST -> "Custom(${sch.effectiveSymbols().size})"
            ScanScopeMode.TOP_BY_VOLUME -> "Top ${sch.topNCount}"
            ScanScopeMode.FULL_UNIVERSE -> "Univ(${sch.effectiveSymbols().size})"
        }
        return LocalScannerServicePolicy.formatOngoingNotificationText(
            scopeLabel = scopeLabel,
            timeframes = sch.timeframes.map { it.label },
            statusNote = sch.statusNote,
            lastRecorderSummary = st.lastRecorderSummary,
            elapsedMs = st.bgScan.elapsedMs(System.currentTimeMillis())
        )
    }

    private fun maybeUpdateNotification(force: Boolean) {
        val bg = _state.value.bgScan
        if (!bg.isServiceRunning) return
        val now = System.currentTimeMillis()
        if (!force && (now - lastNotifyAtMs) < 2_500L) return
        lastNotifyAtMs = now
        ScannerForegroundService.updateNotification(appContext, currentNotificationText())
    }

    private fun saveScannerPrefs() {
        val sch = scheduler.state.value
        val cfg = _state.value.recordingConfig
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

    fun toggleTimeframe(tf: ChartTimeframe) {
        scheduler.toggleTimeframe(tf)
        saveScannerPrefs()
        maybeUpdateNotification(force = true)
    }

    fun setScopeMode(mode: ScanScopeMode) {
        scheduler.setScopeMode(mode)
        saveScannerPrefs()
        maybeUpdateNotification(force = true)
    }

    fun setTopNCount(n: Int) {
        scheduler.setTopNCount(n)
        saveScannerPrefs()
        maybeUpdateNotification(force = true)
    }

    fun setWatchlistFromCsv(raw: String) {
        scheduler.setWatchlist(raw.split(',', ' ', '\n', '\t'))
        saveScannerPrefs()
        maybeUpdateNotification(force = true)
    }

    fun syncUniverse(snapshot: MarketUniverseSnapshot) {
        if (snapshot.symbols.isEmpty()) return
        scheduler.updateUniverse(
            symbols = snapshot.symbols,
            quoteVolume24hBySymbol = snapshot.quoteVolume24hBySymbol,
            fetchedAtMs = snapshot.fetchedAtMs
        )
    }

    fun refreshUniverse(quoteAsset: String = "USDT") {
        if (_state.value.scheduler.isRefreshingUniverse) return
        scope.launch {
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
                _state.update { it.copy(runtimeNotice = "Loaded ${snap.symbols.size} active ${snap.quoteAsset} perpetuals.") }
            }.onFailure { err ->
                scheduler.setUniverseRefreshing(false)
                _state.update { it.copy(runtimeNotice = "Universe refresh failed: ${err.message}") }
            }
        }
    }

    fun updateRecordingConfig(preTriggerPoints: Int, postTriggerPoints: Int, samplingIntervalSec: Int) {
        val next = _state.value.recordingConfig.copy(
            preTriggerPoints = preTriggerPoints.coerceIn(0, 30),
            postTriggerPoints = postTriggerPoints.coerceIn(0, 30),
            samplingIntervalMs = (samplingIntervalSec.coerceAtLeast(0).toLong()) * 1_000L
        )
        eventRecorder.updateConfig(next)
        _state.update {
            it.copy(
                recordingConfig = next,
                runtimeNotice = "Recording config saved: PRE=${next.preTriggerPoints}, POST=${next.postTriggerPoints}, interval=${next.samplingIntervalMs / 1_000L}s."
            )
        }
        saveScannerPrefs()
        scope.launch { persistEngineState() }
    }

    suspend fun saveRule(record: ResearchRuleRecord): ResearchRuleRecord {
        val saved = researchStore.saveRule(record)
        val all = researchStore.loadRules()
        _state.update { it.copy(rules = all) }
        return saved
    }

    suspend fun setRuleEnabled(ruleId: String, enabled: Boolean) {
        researchStore.setRuleEnabled(ruleId, enabled)
        val all = researchStore.loadRules()
        _state.update { it.copy(rules = all) }
    }

    suspend fun deleteRule(ruleId: String) {
        researchStore.deleteRule(ruleId)
        val all = researchStore.loadRules()
        _state.update { it.copy(rules = all) }
    }

    suspend fun pruneOlderThan(cutoffMs: Long): Int {
        val deleted = researchStore.pruneOlderThan(cutoffMs)
        val events = researchStore.loadEvents()
        val outcomes = researchStore.loadOutcomes()
        val snaps = researchStore.loadSnapshots()
        val totalSnaps = researchStore.countSnapshots()
        _state.update {
            it.copy(
                events = events,
                outcomes = outcomes,
                importedSnapshots = snaps,
                totalSnapshotCount = totalSnaps
            )
        }
        return deleted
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
        val enabledRules = _state.value.rules.filter { it.enabled }
        val step = eventRecorder.onSnapshot(snapshot, enabledRules)
        val enrichedEvents = if (step.updatedEvents.isNotEmpty()) {
            step.updatedEvents.map { ev ->
                val actualPre = ev.points.count { it.role == TrajectoryRole.PRE }
                if (actualPre < ev.targetPrePoints && ev.triggerTimestampMs > 0L) {
                    val priorSnaps = runCatching {
                        researchStore.loadPriorSnapshotsBefore(
                            symbol = ev.symbol,
                            timeframe = ev.timeframe.apiValue,
                            beforeBarCloseMs = ev.triggerTimestampMs,
                            limit = ev.targetPrePoints
                        )
                    }.getOrDefault(emptyList())
                    val merged = TrajectoryBackfillHelper.backfillPrePoints(ev, priorSnaps)
                    if (merged.points.size > ev.points.size) {
                        eventRecorder.replaceActiveEventPoints(merged)
                        merged
                    } else ev
                } else ev
            }
        } else emptyList()
        val skippedEv = if (enrichedEvents.isNotEmpty()) researchStore.upsertEvents(enrichedEvents) else 0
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

        val events = if (step.updatedEvents.isNotEmpty() || !deferUiReload) researchStore.loadEvents() else _state.value.events
        val outcomes = if (step.updatedOutcomes.isNotEmpty() || !deferUiReload) {
            mergeOutcomes(researchStore.loadOutcomes(), _state.value.outcomes)
        } else _state.value.outcomes
        val snaps = if (!deferUiReload) researchStore.loadSnapshots() else _state.value.importedSnapshots
        val totalSnaps = researchStore.countSnapshots()
        _state.update {
            it.copy(
                events = events,
                outcomes = outcomes,
                importedSnapshots = snaps,
                totalSnapshotCount = totalSnaps,
                runtimeNotice = when {
                    totalConflicts > 0 ->
                        "Skipped $totalConflicts duplicate/terminal record conflict(s) on ${snapshot.symbol} ${snapshot.timeframe}."
                    step.newlyTriggeredCount > 0 ->
                        "Local rule triggered ${step.newlyTriggeredCount} event(s) on ${snapshot.symbol} ${snapshot.timeframe}!"
                    else -> it.runtimeNotice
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
        val outcomes = mergeOutcomes(researchStore.loadOutcomes(limit = 500), _state.value.outcomes)
        val snaps = researchStore.loadSnapshots()
        val totalSnaps = researchStore.countSnapshots()
        _state.update {
            it.copy(
                events = events,
                outcomes = outcomes,
                importedSnapshots = snaps,
                totalSnapshotCount = totalSnaps,
                lastRecorderSummary = summary
            )
        }
        maybeUpdateNotification(force = true)
        val nowMs = System.currentTimeMillis()
        if (outcomes.any { it.status == OutcomeStatus.PENDING && it.expiresAtMs <= nowMs }) {
            catchUpOverdueOutcomes(nowMs)
        }
    }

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

                // Backfill PRE/POST trajectory points for each newly resolved overdue outcome's linked event
                val allEvents = researchStore.loadEvents(limit = 500)
                val eventById = allEvents.associateBy { it.eventId }
                val updatedEvents = ArrayList<RecordedObservationEvent>()
                var reconBudget = 12
                for (o in resolvedList) {
                    if (reconBudget <= 0) {
                        val ev = eventById[o.eventId] ?: continue
                        val (bf, _) = backfillEventFromSnapshotsAndHistory(ev, nowMs, maxReconstructions = 0)
                        if (bf.points.size > ev.points.size) updatedEvents.add(bf)
                        continue
                    }
                    val ev = eventById[o.eventId] ?: continue
                    val (bf, used) = backfillEventFromSnapshotsAndHistory(ev, nowMs, maxReconstructions = minOf(4, reconBudget))
                    reconBudget -= used
                    if (bf.points.size > ev.points.size) updatedEvents.add(bf)
                }
                if (updatedEvents.isNotEmpty()) {
                    researchStore.upsertEvents(updatedEvents)
                }

                val refreshedOutcomes = researchStore.loadOutcomes(limit = 500)
                val refreshedEvents = if (updatedEvents.isNotEmpty()) researchStore.loadEvents(limit = 500) else allEvents
                _state.update {
                    it.copy(
                        outcomes = refreshedOutcomes,
                        events = refreshedEvents,
                        runtimeNotice = buildString {
                            append("Resolved ${resolvedList.size} overdue outcome(s) via closed klines (intermediate MFE/MAE unobserved)")
                            if (updatedEvents.isNotEmpty()) append(" · backfilled ${updatedEvents.size} trajectory(ies)")
                            append('.')
                        }
                    )
                }
            }
        } finally {
            overdueCatchUpMutex.unlock()
        }
    }

    /**
     * Bounded startup backfill for recent `INTERRUPTED` events missing PRE (`t-N..t-1`) or POST
     * (`t+1..t+N`) rows (e.g., events recorded before PRE/POST backfill existed).
     * Never alters active `COLLECTING` sessions and caps REST reconstructions per launch.
     */
    private suspend fun backfillRecentIncompleteEvents(nowMs: Long = System.currentTimeMillis()) {
        if (!overdueCatchUpMutex.tryLock()) return
        try {
            val candidates = researchStore.loadEvents(limit = 500)
                .filter { ev ->
                    ev.recordingStatus == RecordingStatus.INTERRUPTED &&
                        ev.triggerTimestampMs > 0L &&
                        (ev.points.count { it.role == TrajectoryRole.PRE } < ev.targetPrePoints ||
                            ev.points.count { it.role == TrajectoryRole.POST } < ev.targetPostPoints)
                }
                .take(15)
            if (candidates.isEmpty()) return

            val updatedEvents = ArrayList<RecordedObservationEvent>()
            var reconBudget = 8
            for (ev in candidates) {
                val (bf, used) = backfillEventFromSnapshotsAndHistory(
                    ev = ev,
                    nowMs = nowMs,
                    maxReconstructions = minOf(2, reconBudget)
                )
                reconBudget = (reconBudget - used).coerceAtLeast(0)
                if (bf.points.size > ev.points.size) {
                    updatedEvents.add(bf)
                }
            }
            if (updatedEvents.isNotEmpty()) {
                researchStore.upsertEvents(updatedEvents)
                val refreshed = researchStore.loadEvents(limit = 500)
                _state.update {
                    it.copy(
                        events = refreshed,
                        runtimeNotice = "Backfilled PRE/POST points on ${updatedEvents.size} interrupted trajectory(ies) (provenance preserved)."
                    )
                }
            }
        } finally {
            overdueCatchUpMutex.unlock()
        }
    }

    private suspend fun backfillEventFromSnapshotsAndHistory(
        ev: RecordedObservationEvent,
        nowMs: Long,
        maxReconstructions: Int
    ): Pair<RecordedObservationEvent, Int> {
        var cur = ev
        var reconUsed = 0

        // 1. PRE backfill strictly from persisted closed snapshots (zero API weight)
        if (cur.points.count { it.role == TrajectoryRole.PRE } < cur.targetPrePoints) {
            val priorSnaps = runCatching {
                researchStore.loadPriorSnapshotsBefore(
                    symbol = cur.symbol,
                    timeframe = cur.timeframe.apiValue,
                    beforeBarCloseMs = cur.triggerTimestampMs,
                    limit = cur.targetPrePoints
                )
            }.getOrDefault(emptyList())
            cur = TrajectoryBackfillHelper.backfillPrePoints(cur, priorSnaps)
        }

        // 2. POST backfill first from persisted closed snapshots (zero API weight)
        val neededAfterDb = if (cur.points.count { it.role == TrajectoryRole.POST } < cur.targetPostPoints) {
            val postSnaps = runCatching {
                researchStore.loadSnapshotsAfter(
                    symbol = cur.symbol,
                    timeframe = cur.timeframe.apiValue,
                    afterBarCloseMs = cur.triggerTimestampMs,
                    limit = cur.targetPostPoints
                )
            }.getOrDefault(emptyList())
            cur = TrajectoryBackfillHelper.backfillPostPoints(cur, postSnaps, nowMs)
            (cur.targetPostPoints - cur.points.count { it.role == TrajectoryRole.POST }).coerceAtLeast(0)
        } else 0

        // 3. Fill remaining missing POST slots via bounded HistoricalTelemetryReconstructor
        //    (strictly closed bars after t0, tagged DMIATRL2_HISTORICAL_RECONSTRUCTED).
        if (neededAfterDb > 0 && maxReconstructions > 0) {
            val closedCutoffMs = nowMs - CandleWindowMerger.CLOSE_SAFETY_BUFFER_MS
            val existingPostTs = cur.points.filter { it.role == TrajectoryRole.POST }.mapTo(HashSet()) { it.timestampMs }
            val cachedPost = runCatching {
                chartStore.loadLatestCandles(cur.symbol, cur.timeframe, limit = 120)
            }.getOrDefault(emptyList())
            val candidateCandlesFromCache = cachedPost.filter {
                (it.isClosed || it.closeTimeMs <= closedCutoffMs) &&
                    it.closeTimeMs > cur.triggerTimestampMs &&
                    it.closeTimeMs !in existingPostTs
            }.sortedBy { it.closeTimeMs }

            val postCandles = if (candidateCandlesFromCache.size >= neededAfterDb) {
                candidateCandlesFromCache
            } else {
                val fetched = runCatching {
                    binanceApi.rateLimiter.awaitPermitCancellable()
                    binanceApi.fetchKlines(
                        symbol = cur.symbol,
                        timeframe = cur.timeframe,
                        limit = (cur.targetPostPoints + 3).coerceIn(5, 30),
                        startTimeMs = (cur.triggerTimestampMs + 1L)
                    )
                }.getOrDefault(emptyList())
                (candidateCandlesFromCache + fetched)
                    .filter {
                        (it.isClosed || it.closeTimeMs <= closedCutoffMs) &&
                            it.closeTimeMs > cur.triggerTimestampMs &&
                            it.closeTimeMs !in existingPostTs
                    }
                    .distinctBy { it.closeTimeMs }
                    .sortedBy { it.closeTimeMs }
            }

            val toReconstruct = postCandles.take(minOf(neededAfterDb, maxReconstructions))
            val reconstructedSnaps = ArrayList<TelemetrySnapshot>(toReconstruct.size)
            for (candle in toReconstruct) {
                val res = runCatching {
                    binanceApi.rateLimiter.awaitPermitCancellable()
                    historicalReconstructor.reconstruct(
                        symbol = cur.symbol,
                        timeframe = cur.timeframe,
                        targetBarOpenTimeMs = candle.openTimeMs,
                        targetBarCloseTimeMs = candle.closeTimeMs,
                        nowMs = nowMs
                    )
                }.getOrNull()
                reconUsed++
                if (res != null) {
                    reconstructedSnaps.add(res.snapshot)
                }
            }
            if (reconstructedSnaps.isNotEmpty()) {
                cur = TrajectoryBackfillHelper.backfillPostPoints(cur, reconstructedSnaps, nowMs)
            }
        }
        return cur to reconUsed
    }

    private suspend fun persistEngineState() {
        val cfgJson = runCatching {
            kotlinx.serialization.json.Json.encodeToString(BoundedRecordingConfig.serializer(), _state.value.recordingConfig)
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
}
