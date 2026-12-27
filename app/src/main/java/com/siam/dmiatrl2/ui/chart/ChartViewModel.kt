package com.siam.dmiatrl2.ui.chart

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.siam.dmiatrl2.core.chart.BinanceFuturesClient
import com.siam.dmiatrl2.core.chart.BinanceKlineWebSocketManager
import com.siam.dmiatrl2.core.chart.BinanceKlineWsParser
import com.siam.dmiatrl2.core.chart.BinanceOiPaginator
import com.siam.dmiatrl2.core.chart.CandleWindowMerger
import com.siam.dmiatrl2.core.chart.LiveStreamState
import com.siam.dmiatrl2.core.chart.ChartObservationRecord
import com.siam.dmiatrl2.core.chart.ChartSelection
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.MarketSymbol
import com.siam.dmiatrl2.core.chart.MergedCandleWindow
import com.siam.dmiatrl2.core.chart.OhlcvCandle
import com.siam.dmiatrl2.core.chart.OiAvailabilityStatus
import com.siam.dmiatrl2.core.chart.OiCoverageState
import com.siam.dmiatrl2.core.chart.OiSample
import com.siam.dmiatrl2.core.chart.SqliteChartStore
import com.siam.dmiatrl2.core.chart.indicators.IndicatorKind
import com.siam.dmiatrl2.core.chart.indicators.IndicatorSettingsStore
import com.siam.dmiatrl2.core.chart.indicators.RavvAdxAnchoredVwap
import com.siam.dmiatrl2.core.chart.indicators.RavvSeriesResult
import com.siam.dmiatrl2.core.chart.indicators.RavvSettings
import com.siam.dmiatrl2.core.chart.indicators.RawIntensityIndicator
import com.siam.dmiatrl2.core.chart.indicators.RawIntensitySeriesResult
import com.siam.dmiatrl2.core.chart.indicators.RawIntensitySettings
import com.siam.dmiatrl2.core.chart.indicators.TsiIndicator
import com.siam.dmiatrl2.core.chart.indicators.TsiSeriesResult
import com.siam.dmiatrl2.core.chart.indicators.TsiSettings
import com.siam.dmiatrl2.core.engine.BinanceHistoricalDataSource
import com.siam.dmiatrl2.core.engine.HistoricalTelemetryReconstructor
import com.siam.dmiatrl2.core.engine.LocalCaptureMatcher
import com.siam.dmiatrl2.core.engine.LocalEvaluationInput
import com.siam.dmiatrl2.core.engine.LocalTelemetryEvaluator
import com.siam.dmiatrl2.core.engine.StageHysteresisTracker
import com.siam.dmiatrl2.core.engine.TelemetryHistoryBuffer
import com.siam.dmiatrl2.core.engine.ValtMoveMode
import com.siam.dmiatrl2.core.market.MarketUniverseSnapshot
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

enum class ChartToolMode(val label: String) {
    BROWSE("Crosshair"),
    CANDLE("Candle"),
    PRICE_LEVEL("Price Line"),
    RANGE("Range")
}

data class ChartUiState(
    val symbol: String = MarketSymbol.DEFAULT_SYMBOL,
    val activeMeta: MarketSymbol = MarketSymbol.SEED_SYMBOLS.first(),
    val symbols: List<MarketSymbol> = MarketSymbol.SEED_SYMBOLS,
    val quoteVolume24hBySymbol: Map<String, Double> = emptyMap(),
    val universeFetchedAtMs: Long? = null,
    val isRefreshingUniverse: Boolean = false,
    val timeframe: ChartTimeframe = ChartTimeframe.M15,
    val window: MergedCandleWindow = MergedCandleWindow(),
    val isLoading: Boolean = false,
    val isLoadingOlder: Boolean = false,
    val errorMessage: String? = null,
    val statusNotice: String? = null,
    val toolMode: ChartToolMode = ChartToolMode.BROWSE,
    val crosshairOpenTimeMs: Long? = null,
    val crosshairPrice: Double? = null,
    val crosshairMagnetEnabled: Boolean = false,
    val selection: ChartSelection? = null,
    val pendingRangeStart: Pair<Long, Double>? = null,
    val ravvEnabled: Boolean = true,
    val tsiEnabled: Boolean = true,
    val ritEnabled: Boolean = true,
    val ravvSettings: RavvSettings = RavvSettings(),
    val tsiSettings: TsiSettings = TsiSettings(),
    val ritSettings: RawIntensitySettings = RawIntensitySettings(),
    val ravvSeries: RavvSeriesResult? = null,
    val tsiSeries: TsiSeriesResult? = null,
    val ritSeries: RawIntensitySeriesResult? = null,
    val oiCoverage: OiCoverageState = OiCoverageState(),
    val liveStreamState: LiveStreamState = LiveStreamState.IDLE,
    val lastTickAtMs: Long? = null,
    val serverTimeOffsetMs: Long = 0L,
    val returnToLatestToken: Int = 0,
    val snapshotCheckNote: String? = null,
    val localSnapshot: TelemetrySnapshot? = null,
    val matchedLocalSnapshot: TelemetrySnapshot? = null,
    val isComputingLocal: Boolean = false,
    val isReconstructingHistorical: Boolean = false,
    val localEngineNote: String? = null,
    val lastCapturedSnapshot: TelemetrySnapshot? = null,
    val capturedCount: Int = 0,
    val savedObservations: List<ChartObservationRecord> = emptyList(),
    val showTelemetryDialog: Boolean = false,
    val showSavedCapturesDialog: Boolean = false
)

class ChartViewModel(application: Application) : AndroidViewModel(application) {

    private val api = BinanceFuturesClient()
    private val store = SqliteChartStore(application)
    private val indicatorSettingsStore = IndicatorSettingsStore.fromContext(application)
    private val historyBuffer = TelemetryHistoryBuffer()
    private val hysteresisTracker = StageHysteresisTracker()
    private val reconstructor = HistoricalTelemetryReconstructor(BinanceHistoricalDataSource(api))
    private val persistedMatchCache = object : LinkedHashMap<String, TelemetrySnapshot>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TelemetrySnapshot>?): Boolean = size > 128
    }

    /** Optional lookup into Rule Studio's live `LocalMarketScheduler` snapshot cache. */
    var externalLocalSnapshotProvider: ((String, ChartTimeframe) -> TelemetrySnapshot?)? = null
    /** Optional exact lookup into Rule Studio's persisted SQLite `imported_snapshots` table. */
    var externalPersistedSnapshotProvider: (suspend (String, ChartTimeframe, Long) -> TelemetrySnapshot?)? = null
    /** Optional notification fired whenever the live WebSocket finalizes a closed bar (`x = true`). */
    var onLiveCandleClosed: ((String, ChartTimeframe, OhlcvCandle) -> Unit)? = null
    /** Optional sync callback fired when the chart loads/refreshes the active perpetual universe. */
    var onUniverseUpdated: ((MarketUniverseSnapshot) -> Unit)? = null

    private val wsManager = BinanceKlineWebSocketManager(
        scope = viewModelScope,
        onStateChanged = { next ->
            _uiState.update { it.copy(liveStreamState = next) }
        },
        onKlineUpdate = { sym, tf, candle ->
            handleLiveKlineUpdate(sym, tf, candle)
        },
        onGapFillNeeded = { sym, tf ->
            gapFillFromRest(sym, tf)
        },
        onServerTimeOffset = { offsetMs ->
            _uiState.update { it.copy(serverTimeOffsetMs = offsetMs) }
        },
        onLog = { msg -> android.util.Log.w("DMIATRL2_WS", msg) }
    )

    private val memoryCandles = LinkedHashMap<String, List<OhlcvCandle>>()
    private var loadJob: Job? = null
    private var olderJob: Job? = null
    private var oiJob: Job? = null
    private var indicatorJob: Job? = null
    private var ravvJob: Job? = null
    private var tsiJob: Job? = null
    private var ritJob: Job? = null
    private var localEngineJob: Job? = null
    private var reconstructJob: Job? = null
    private var persistedLookupJob: Job? = null
    private var gapFillJob: Job? = null
    private var olderExhaustedForKey = HashSet<String>()

    private val initialIndicatorSettings = indicatorSettingsStore.load()
    private val _uiState = MutableStateFlow(
        ChartUiState(
            ravvEnabled = initialIndicatorSettings.ravv.enabled,
            tsiEnabled = initialIndicatorSettings.tsi.enabled,
            ritEnabled = initialIndicatorSettings.rit.enabled,
            ravvSettings = initialIndicatorSettings.ravv,
            tsiSettings = initialIndicatorSettings.tsi,
            ritSettings = initialIndicatorSettings.rit
        )
    )
    val uiState: StateFlow<ChartUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val saved = store.loadChartObservations()
            _uiState.update { it.copy(capturedCount = saved.size, savedObservations = saved) }
        }
        loadSymbols()
        loadMarket(MarketSymbol.DEFAULT_SYMBOL, ChartTimeframe.M15)
    }

    fun selectSymbol(symbol: String) {
        val clean = symbol.trim().uppercase()
        if (clean.isEmpty() || clean == _uiState.value.symbol) return
        val meta = _uiState.value.symbols.firstOrNull { it.symbol == clean }
            ?: MarketSymbol(clean, clean.removeSuffix("USDT"))
        _uiState.update {
            it.copy(
                symbol = clean,
                activeMeta = meta,
                selection = null,
                crosshairOpenTimeMs = null,
                crosshairPrice = null,
                pendingRangeStart = null,
                statusNotice = null,
                localSnapshot = null,
                localEngineNote = null,
                matchedLocalSnapshot = null,
                lastCapturedSnapshot = null,
                returnToLatestToken = it.returnToLatestToken + 1
            )
        }
        loadMarket(clean, _uiState.value.timeframe)
    }

    fun selectTimeframe(timeframe: ChartTimeframe) {
        if (timeframe == _uiState.value.timeframe) return
        _uiState.update {
            it.copy(
                timeframe = timeframe,
                selection = null,
                crosshairOpenTimeMs = null,
                crosshairPrice = null,
                pendingRangeStart = null,
                statusNotice = null,
                localSnapshot = null,
                localEngineNote = null,
                matchedLocalSnapshot = null,
                lastCapturedSnapshot = null,
                returnToLatestToken = it.returnToLatestToken + 1
            )
        }
        loadMarket(_uiState.value.symbol, timeframe)
    }

    /** Jumps directly to a matching observation from Rule Studio's Evaluation Report. */
    fun jumpToObservation(symbol: String, timeframe: ChartTimeframe, barOpenTimeMs: Long?) {
        val clean = symbol.trim().uppercase()
        if (clean.isEmpty()) return
        val cur = _uiState.value
        val meta = cur.symbols.firstOrNull { it.symbol == clean }
            ?: MarketSymbol(clean, clean.removeSuffix("USDT"))
        val sameMarket = cur.symbol == clean && cur.timeframe == timeframe
        _uiState.update {
            it.copy(
                symbol = clean,
                activeMeta = meta,
                timeframe = timeframe,
                selection = null,
                crosshairOpenTimeMs = barOpenTimeMs,
                crosshairPrice = null,
                pendingRangeStart = null,
                statusNotice = if (barOpenTimeMs != null) "Jumped to $clean ${timeframe.label} match" else "Opened $clean ${timeframe.label}",
                localSnapshot = if (sameMarket) it.localSnapshot else null,
                localEngineNote = if (sameMarket) it.localEngineNote else null,
                matchedLocalSnapshot = if (sameMarket) it.matchedLocalSnapshot else null,
                lastCapturedSnapshot = if (sameMarket) it.lastCapturedSnapshot else null,
                returnToLatestToken = if (barOpenTimeMs == null) it.returnToLatestToken + 1 else it.returnToLatestToken
            )
        }
        if (!sameMarket) {
            loadMarket(clean, timeframe)
        }
    }

    fun syncUniverseFromStudio(snapshot: MarketUniverseSnapshot) {
        if (snapshot.symbols.isEmpty()) return
        _uiState.update { state ->
            val active = snapshot.symbols.firstOrNull { it.symbol == state.symbol } ?: state.activeMeta
            state.copy(
                symbols = snapshot.symbols,
                activeMeta = active,
                quoteVolume24hBySymbol = snapshot.quoteVolume24hBySymbol,
                universeFetchedAtMs = snapshot.fetchedAtMs,
                isRefreshingUniverse = false
            )
        }
    }

    fun refreshUniverse() {
        loadSymbols(forceNetwork = true)
    }

    fun refresh() {
        loadMarket(_uiState.value.symbol, _uiState.value.timeframe)
    }

    fun requestReturnToLatest() {
        _uiState.update { it.copy(returnToLatestToken = it.returnToLatestToken + 1) }
    }

    fun onForegroundResume() {
        if (isNetworkConnected()) {
            wsManager.resume()
        }
    }

    fun onBackgroundPause() {
        wsManager.pause()
    }

    /**
     * Atomically applies incoming Binance USD-M Futures `@kline_{interval}` ticks inside `_uiState.update`:
     * - Allocation-light O(1)-tail upsert (zero `sortedMapOf` churn per tick).
     * - Short-circuits stale, duplicate, and closed->forming downgrades cleanly.
     * - Recomputes decoupled indicators on bar close OR when a new bar opens (prevents RAVV vanishing!).
     * - NEVER overwrites or shifts user `selection`, `crosshairOpenTimeMs`, `crosshairPrice`, or `pendingRangeStart`.
     */
    private fun handleLiveKlineUpdate(symbol: String, timeframe: ChartTimeframe, candle: OhlcvCandle) {
        var barAppended = false
        var updatedWindow: MergedCandleWindow? = null

        _uiState.update { current ->
            if (current.symbol != symbol || current.timeframe != timeframe) return@update current
            val res = BinanceKlineWsParser.upsertLiveWindow(current.window, candle)
            if (!res.changed) return@update current
            barAppended = res.barAppended
            updatedWindow = res.window
            current.copy(
                window = res.window,
                lastTickAtMs = System.currentTimeMillis()
            )
        }

        val snapWindow = updatedWindow ?: return

        if (candle.isClosed || barAppended) {
            val key = "$symbol|${timeframe.apiValue}"
            memoryCandles[key] = snapWindow.allAscending()
            recomputeIndicators()
        }
        if (candle.isClosed) {
            viewModelScope.launch {
                store.upsertCandles(symbol, timeframe, listOf(candle))
            }
            onLiveCandleClosed?.invoke(symbol, timeframe, candle)
        }
    }

    /** Cancellable REST gap-fill triggered on foreground resume or reconnect. */
    private fun gapFillFromRest(symbol: String, timeframe: ChartTimeframe) {
        gapFillJob?.cancel()
        gapFillJob = viewModelScope.launch {
            if (!isNetworkConnected()) return@launch
            runCatching {
                api.fetchKlines(symbol, timeframe, limit = 100)
            }.onSuccess { fetched ->
                if (fetched.isEmpty()) return@onSuccess
                var mergedForSideEffects: MergedCandleWindow? = null
                _uiState.update { cur ->
                    if (cur.symbol != symbol || cur.timeframe != timeframe) return@update cur
                    val merged = CandleWindowMerger.merge(cur.window.allAscending(), fetched, timeframe)
                    mergedForSideEffects = merged
                    cur.copy(window = merged)
                }
                val finalMerged = mergedForSideEffects ?: return@onSuccess
                store.upsertCandles(symbol, timeframe, fetched)
                memoryCandles["$symbol|${timeframe.apiValue}"] = finalMerged.allAscending()
                recomputeIndicators()
            }
        }
    }

    /**
     * Matches only an exact snapshot for the selected `(symbol, timeframe, bar)`:
     * 1. Scheduler live `DMIATRL2_LOCAL_ENGINE` snapshot (in-memory)
     * 2. Chart's own live `DMIATRL2_LOCAL_ENGINE` snapshot (in-memory)
     * 3. Previously looked-up SQLite `imported_snapshots` row (keeps original provenance)
     * 4. Cached on-demand `DMIATRL2_HISTORICAL_RECONSTRUCTED` snapshot (in-memory)
     * Never substitutes a newer/unrelated bar.
     */
    fun resolveLocalSnapshotForSelection(candle: OhlcvCandle): TelemetrySnapshot? {
        val state = _uiState.value
        val key = persistedKey(state.symbol, state.timeframe, candle.closeTimeMs)
        val candidates = buildList {
            externalLocalSnapshotProvider?.invoke(state.symbol, state.timeframe)?.let(this::add)
            state.localSnapshot?.let(this::add)
            synchronized(persistedMatchCache) { persistedMatchCache[key] }?.let(this::add)
            reconstructor.getCached(state.symbol, state.timeframe, candle.openTimeMs)?.snapshot?.let(this::add)
        }
        return LocalCaptureMatcher.resolveCapture(
            candidates = candidates,
            targetSymbol = state.symbol,
            targetTimeframe = state.timeframe.apiValue,
            candleOpenTimeMs = candle.openTimeMs,
            candleCloseTimeMs = candle.closeTimeMs,
            isCandleClosed = candle.isClosed
        ).matchedSnapshot
    }

    private fun persistedKey(symbol: String, tf: ChartTimeframe, closeMs: Long): String =
        "${symbol.trim().uppercase()}|${tf.apiValue}|$closeMs"

    private fun refreshPersistedSnapshotForSelection(sel: ChartSelection.CandleSelection) {
        if (!sel.isClosed) {
            updateSnapshotMatchNote()
            return
        }
        persistedLookupJob?.cancel()
        updateSnapshotMatchNote()
        val provider = externalPersistedSnapshotProvider ?: return
        persistedLookupJob = viewModelScope.launch {
            val found = runCatching { provider(sel.symbol, sel.timeframe, sel.closeTimeMs) }.getOrNull()
            if (found != null) {
                synchronized(persistedMatchCache) {
                    persistedMatchCache[persistedKey(sel.symbol, sel.timeframe, sel.closeTimeMs)] = found
                }
                val cur = _uiState.value.selection
                if (cur is ChartSelection.CandleSelection &&
                    cur.symbol == sel.symbol &&
                    cur.timeframe == sel.timeframe &&
                    cur.openTimeMs == sel.openTimeMs
                ) {
                    updateSnapshotMatchNote()
                }
            }
        }
    }

    /**
     * On-demand historical V5 telemetry resolution for the selected closed candle:
     * 1. Returns exact in-memory / scheduler / cached reconstructed snapshot if present.
     * 2. Checks persisted SQLite `imported_snapshots` FIRST (preserving original live/archive provenance).
     * 3. Otherwise fetches historical Binance data strictly `<= candle.closeTimeMs` via
     *    [HistoricalTelemetryReconstructor] with zero live leakage and zero side effects on
     *    `LocalRuleEventRecorder`.
     */
    fun reconstructTelemetryForSelection(onReady: ((TelemetrySnapshot) -> Unit)? = null) {
        val state = _uiState.value
        val sel = state.selection
        if (sel !is ChartSelection.CandleSelection) {
            notifyNoExactSnapshotForSelection()
            return
        }
        if (!sel.isClosed) {
            _uiState.update {
                it.copy(statusNotice = "Wait for the forming candle to close before reconstructing historical telemetry.")
            }
            return
        }
        val candle = OhlcvCandle(
            sel.openTimeMs, sel.closeTimeMs, sel.open, sel.high, sel.low, sel.close, sel.volume, sel.isClosed
        )
        resolveLocalSnapshotForSelection(candle)?.let { existing ->
            updateSnapshotMatchNote()
            _uiState.update {
                it.copy(
                    matchedLocalSnapshot = existing,
                    statusNotice = "Matched existing ${existing.provenance.label} snapshot for ${sel.symbol} ${sel.timeframe.label}."
                )
            }
            onReady?.invoke(existing)
            return
        }

        reconstructJob?.cancel()
        _uiState.update {
            it.copy(
                isReconstructingHistorical = true,
                statusNotice = "Reconstructing historical telemetry for ${sel.symbol} ${sel.timeframe.label}…"
            )
        }
        reconstructJob = viewModelScope.launch {
            try {
                // Step 1: Always check persisted SQLite snapshots FIRST (never discard original live/archive data)
                val persisted = externalPersistedSnapshotProvider?.let { provider ->
                    runCatching { provider(sel.symbol, sel.timeframe, sel.closeTimeMs) }.getOrNull()
                }
                if (persisted != null) {
                    synchronized(persistedMatchCache) {
                        persistedMatchCache[persistedKey(sel.symbol, sel.timeframe, sel.closeTimeMs)] = persisted
                    }
                    _uiState.update {
                        it.copy(
                            isReconstructingHistorical = false,
                            matchedLocalSnapshot = persisted,
                            snapshotCheckNote = "Matched persisted ${persisted.provenance.name} bar (${persisted.observationId}).",
                            statusNotice = "Loaded persisted ${persisted.provenance.label} snapshot."
                        )
                    }
                    onReady?.invoke(persisted)
                    return@launch
                }

                // Step 2: Reconstruct strictly from historical Binance endpoints <= barCloseTimeMs
                if (!isNetworkConnected()) {
                    _uiState.update {
                        it.copy(
                            isReconstructingHistorical = false,
                            statusNotice = "Offline — cannot reconstruct historical telemetry for unrecorded bar."
                        )
                    }
                    return@launch
                }
                val res = reconstructor.reconstruct(
                    symbol = sel.symbol,
                    timeframe = sel.timeframe,
                    targetBarOpenTimeMs = sel.openTimeMs,
                    targetBarCloseTimeMs = sel.closeTimeMs
                )
                val cur = _uiState.value.selection
                val stillSelected = cur is ChartSelection.CandleSelection &&
                    cur.symbol == sel.symbol &&
                    cur.timeframe == sel.timeframe &&
                    cur.openTimeMs == sel.openTimeMs
                if (stillSelected) {
                    _uiState.update {
                        it.copy(
                            isReconstructingHistorical = false,
                            matchedLocalSnapshot = res.snapshot,
                            snapshotCheckNote = res.statusNote,
                            statusNotice = res.statusNote
                        )
                    }
                    onReady?.invoke(res.snapshot)
                } else {
                    _uiState.update { it.copy(isReconstructingHistorical = false) }
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isReconstructingHistorical = false,
                        statusNotice = "Historical reconstruction unavailable: ${e.message}"
                    )
                }
            }
        }
    }

    /**
     * Resolves the exact telemetry snapshot displayed in the Inspect Telemetry dialog.
     * Returns only [matchedLocalSnapshot] for candle/latest selections and `null` for
     * anchor-only price lines or ranges — never substituting an unrelated live/latest snapshot.
     */
    fun resolveInspectedTelemetrySnapshot(
        selection: ChartSelection?,
        matchedLocalSnapshot: TelemetrySnapshot?
    ): TelemetrySnapshot? = resolveInspectedSnapshot(selection, matchedLocalSnapshot)

    private fun updateSnapshotMatchNote() {
        val state = _uiState.value
        val (matched, note) = evaluateSelectionTelemetryMatch(
            selection = state.selection,
            symbol = state.symbol,
            timeframe = state.timeframe,
            latestCandle = state.window.allAscending().lastOrNull(),
            matcher = ::resolveLocalSnapshotForSelection
        )
        _uiState.update { it.copy(matchedLocalSnapshot = matched, snapshotCheckNote = note) }
    }

    fun notifyNoExactSnapshotForSelection() {
        val state = _uiState.value
        val msg = when (state.selection) {
            is ChartSelection.PriceLevelSelection ->
                "Price line is an anchor only — select a candle with an exact local V5 snapshot to seed a rule."
            is ChartSelection.RangeSelection ->
                "Select a single candle with an exact local V5 snapshot to seed a rule."
            else ->
                "No exact matching local V5 snapshot for this ${state.symbol} ${state.timeframe.label} bar — refusing to substitute another bar."
        }
        _uiState.update { it.copy(statusNotice = msg) }
    }

    fun setToolMode(mode: ChartToolMode) {
        _uiState.update {
            it.copy(
                toolMode = mode,
                pendingRangeStart = if (mode == ChartToolMode.RANGE) it.pendingRangeStart else null,
                statusNotice = when (mode) {
                    ChartToolMode.BROWSE -> null
                    ChartToolMode.CANDLE -> "Tap a candle to select"
                    ChartToolMode.PRICE_LEVEL -> "Tap price level (anchor only — not telemetry)"
                    ChartToolMode.RANGE -> "Tap start candle for range"
                }
            )
        }
    }

    fun updateCrosshair(openTimeMs: Long?, price: Double?) {
        val cleanPrice = price?.takeIf { it.isFinite() && it > 0.0 }
        _uiState.update {
            if (it.crosshairOpenTimeMs == openTimeMs && it.crosshairPrice == cleanPrice) {
                it
            } else {
                it.copy(crosshairOpenTimeMs = openTimeMs, crosshairPrice = cleanPrice)
            }
        }
    }

    fun toggleCrosshairMagnet() {
        _uiState.update { it.copy(crosshairMagnetEnabled = !it.crosshairMagnetEnabled) }
    }

    fun clearCrosshair() {
        _uiState.update {
            if (it.crosshairOpenTimeMs == null && it.crosshairPrice == null) it
            else it.copy(crosshairOpenTimeMs = null, crosshairPrice = null)
        }
    }

    fun onCandleTapped(index: Int) {
        val state = _uiState.value
        val candles = state.window.allAscending()
        val candle = candles.getOrNull(index) ?: return
        when (state.toolMode) {
            ChartToolMode.BROWSE -> {
                _uiState.update {
                    it.copy(crosshairOpenTimeMs = candle.openTimeMs, crosshairPrice = candle.close)
                }
            }
            ChartToolMode.CANDLE -> {
                val sel = CandleWindowMerger.buildCandleSelection(state.symbol, state.timeframe, candle)
                _uiState.update {
                    it.copy(
                        selection = sel,
                        crosshairOpenTimeMs = candle.openTimeMs,
                        crosshairPrice = candle.close,
                        pendingRangeStart = null,
                        statusNotice = null
                    )
                }
                refreshPersistedSnapshotForSelection(sel)
            }
            ChartToolMode.RANGE -> {
                val start = state.pendingRangeStart
                if (start == null) {
                    _uiState.update {
                        it.copy(
                            pendingRangeStart = candle.openTimeMs to candle.close,
                            statusNotice = "Tap end candle to complete range"
                        )
                    }
                } else {
                    val sel = CandleWindowMerger.buildRangeSelection(
                        symbol = state.symbol,
                        timeframe = state.timeframe,
                        candles = candles,
                        firstOpenTimeMs = start.first,
                        secondOpenTimeMs = candle.openTimeMs,
                        firstPrice = start.second,
                        secondPrice = candle.close
                    )
                    _uiState.update {
                        it.copy(
                            selection = sel,
                            pendingRangeStart = null,
                            statusNotice = null
                        )
                    }
                }
            }
            ChartToolMode.PRICE_LEVEL -> Unit
        }
    }

    fun onPriceLevelTapped(price: Double, contextCandleIndex: Int?) {
        if (!price.isFinite() || price <= 0.0) return
        val state = _uiState.value
        val ctxTs = contextCandleIndex?.let { state.window.allAscending().getOrNull(it)?.openTimeMs }
        val sel = ChartSelection.PriceLevelSelection(
            symbol = state.symbol,
            timeframe = state.timeframe,
            price = price,
            selectedAtMs = System.currentTimeMillis(),
            contextTimestampMs = ctxTs
        )
        _uiState.update {
            it.copy(
                selection = sel,
                pendingRangeStart = null,
                statusNotice = "Price line placed — anchor only, not a telemetry snapshot."
            )
        }
    }

    fun clearSelection() {
        _uiState.update {
            it.copy(
                selection = null,
                crosshairOpenTimeMs = null,
                crosshairPrice = null,
                pendingRangeStart = null,
                statusNotice = null
            )
        }
    }

    fun toggleRavv() {
        val next = _uiState.value.ravvSettings.copy(enabled = !_uiState.value.ravvEnabled).validated()
        indicatorSettingsStore.saveRavv(next)
        _uiState.update { it.copy(ravvEnabled = next.enabled, ravvSettings = next) }
        recomputeSingleIndicator(IndicatorKind.RAVV)
    }

    fun toggleTsi() {
        val next = _uiState.value.tsiSettings.copy(enabled = !_uiState.value.tsiEnabled).validated()
        indicatorSettingsStore.saveTsi(next)
        _uiState.update { it.copy(tsiEnabled = next.enabled, tsiSettings = next) }
        recomputeSingleIndicator(IndicatorKind.TSI)
    }

    fun toggleRit() {
        val next = _uiState.value.ritSettings.copy(enabled = !_uiState.value.ritEnabled).validated()
        indicatorSettingsStore.saveRit(next)
        _uiState.update { it.copy(ritEnabled = next.enabled, ritSettings = next) }
        recomputeSingleIndicator(IndicatorKind.RIT)
    }

    fun updateRavvSettings(settings: RavvSettings) {
        val prev = _uiState.value.ravvSettings
        val next = settings.validated()
        indicatorSettingsStore.saveRavv(next)
        _uiState.update { it.copy(ravvEnabled = next.enabled, ravvSettings = next) }
        val inputsChanged = prev.enabled != next.enabled ||
            prev.adxLen != next.adxLen ||
            prev.adxThreshold != next.adxThreshold ||
            prev.showLabels != next.showLabels ||
            prev.priceSource != next.priceSource ||
            prev.mult1 != next.mult1 ||
            prev.mult2 != next.mult2 ||
            prev.mult3 != next.mult3
        if (inputsChanged) recomputeSingleIndicator(IndicatorKind.RAVV)
    }

    fun updateTsiSettings(settings: TsiSettings) {
        val prev = _uiState.value.tsiSettings
        val next = settings.validated()
        indicatorSettingsStore.saveTsi(next)
        _uiState.update { it.copy(tsiEnabled = next.enabled, tsiSettings = next) }
        val inputsChanged = prev.enabled != next.enabled ||
            prev.targetVolPct != next.targetVolPct ||
            prev.volSource != next.volSource ||
            prev.valtPeriod != next.valtPeriod ||
            prev.adxLen != next.adxLen ||
            prev.adxThreshold != next.adxThreshold ||
            prev.zoneAtrMult != next.zoneAtrMult ||
            prev.oiLookback != next.oiLookback ||
            prev.mode != next.mode
        if (inputsChanged) recomputeSingleIndicator(IndicatorKind.TSI)
    }

    fun updateRawIntensitySettings(settings: RawIntensitySettings) {
        val prev = _uiState.value.ritSettings
        val next = settings.validated()
        indicatorSettingsStore.saveRit(next)
        _uiState.update { it.copy(ritEnabled = next.enabled, ritSettings = next) }
        val inputsChanged = prev.enabled != next.enabled ||
            prev.volSource != next.volSource ||
            prev.valtPeriod != next.valtPeriod ||
            prev.minIntensityFloor != next.minIntensityFloor ||
            prev.highIntensityTarget != next.highIntensityTarget ||
            prev.spikeMultiplier != next.spikeMultiplier ||
            prev.dropMultiplier != next.dropMultiplier
        if (inputsChanged) recomputeSingleIndicator(IndicatorKind.RIT)
    }

    fun resetIndicatorSettings(kind: IndicatorKind) {
        val restored = indicatorSettingsStore.reset(kind)
        when (kind) {
            IndicatorKind.RAVV -> {
                _uiState.update { it.copy(ravvEnabled = restored.ravv.enabled, ravvSettings = restored.ravv) }
                recomputeSingleIndicator(IndicatorKind.RAVV)
            }
            IndicatorKind.TSI -> {
                _uiState.update { it.copy(tsiEnabled = restored.tsi.enabled, tsiSettings = restored.tsi) }
                recomputeSingleIndicator(IndicatorKind.TSI)
            }
            IndicatorKind.RIT -> {
                _uiState.update { it.copy(ritEnabled = restored.rit.enabled, ritSettings = restored.rit) }
                recomputeSingleIndicator(IndicatorKind.RIT)
            }
        }
    }

    fun openTelemetryInspector() {
        updateSnapshotMatchNote()
        val state = _uiState.value
        if (state.selection == null && state.matchedLocalSnapshot == null) {
            computeLocalTelemetryForChart()
        }
        _uiState.update { it.copy(showTelemetryDialog = true) }
    }

    /**
     * Runs DMIATRL2's ported pure-Kotlin V5 engine pipeline (`DMIATRL2_LOCAL_ENGINE`)
     * on the active symbol/timeframe for side-by-side comparison against PerpRadarScanner `/snapshot`.
     */
    fun computeLocalTelemetryForChart() {
        val state = _uiState.value
        val candles = state.window.allAscending()
        if (candles.isEmpty()) {
            _uiState.update {
                it.copy(localSnapshot = null, isComputingLocal = false, localEngineNote = "No chart candles loaded yet.")
            }
            return
        }
        val symbol = state.symbol
        val timeframe = state.timeframe
        localEngineJob?.cancel()
        _uiState.update { it.copy(isComputingLocal = true, localEngineNote = "Running local V5 pipeline…") }

        localEngineJob = viewModelScope.launch {
            try {
                val (premium, topTrader, globalLs, oiSamples, ticker24h) = coroutineScope {
                    val premDef = async(Dispatchers.IO) { runCatching { api.fetchPremiumIndex(symbol) }.getOrNull() }
                    val topDef = async(Dispatchers.IO) { runCatching { api.fetchTopTraderPositionRatio(symbol, timeframe, limit = 30) }.getOrDefault(emptyList()) }
                    val glsDef = async(Dispatchers.IO) { runCatching { api.fetchGlobalLongShortRatio(symbol, timeframe, limit = 30) }.getOrDefault(emptyList()) }
                    val oiDef = async(Dispatchers.IO) {
                        val existing = state.oiCoverage.samples
                        if (existing.isNotEmpty() && state.oiCoverage.symbol == symbol && state.oiCoverage.timeframe == timeframe) {
                            existing
                        } else {
                            runCatching { api.fetchOpenInterestHist(symbol, timeframe, limit = 60) }.getOrDefault(emptyList())
                        }
                    }
                    val t24Def = async(Dispatchers.IO) { runCatching { api.fetchTicker24h(symbol) }.getOrNull() }
                    Quint(premDef.await(), topDef.await(), glsDef.await(), oiDef.await(), t24Def.await())
                }
                val (engineKlines, hasTaker) = LocalTelemetryEvaluator.toEngineKlines(candles)
                val livePrice = candles.last().close
                val nowMs = System.currentTimeMillis()
                val input = LocalEvaluationInput(
                    symbol = symbol,
                    timeframe = timeframe.apiValue,
                    livePrice = livePrice,
                    klines = engineKlines,
                    openInterestHist = LocalTelemetryEvaluator.toEngineOiPoints(oiSamples),
                    topTraderPosition = topTrader,
                    globalLongShort = globalLs,
                    premiumIndex = premium,
                    liveOpenInterest = state.oiCoverage.liveSample?.openInterestContracts ?: oiSamples.lastOrNull()?.openInterestContracts,
                    priceChange24hPct = ticker24h?.priceChangePct ?: 0.0,
                    quoteVolume24h = ticker24h?.quoteVolume24h ?: 0.0,
                    moveMode = ValtMoveMode.FULL_CANDLE,
                    nowMs = nowMs
                )
                val (result, snap) = withContext(Dispatchers.Default) {
                    val r = LocalTelemetryEvaluator.evaluate(input, historyBuffer, hysteresisTracker)
                    r to LocalTelemetryEvaluator.toTelemetrySnapshot(r, input, hasTakerBuyVolume = hasTaker)
                }
                if (_uiState.value.symbol == symbol && _uiState.value.timeframe == timeframe) {
                    _uiState.update {
                        it.copy(
                            localSnapshot = snap,
                            isComputingLocal = false,
                            localEngineNote = buildString {
                                append("Local V5 (FULL_CANDLE) · ${result.confirmedStage}")
                                if (!hasTaker) append(" · taker vol absent (cached bars)")
                                if (topTrader.isEmpty()) append(" · SMPE unavailable")
                                if (oiSamples.isEmpty()) append(" · OI hist unavailable")
                                if (premium == null) append(" · premiumIndex unavailable")
                            }
                        )
                    }
                    updateSnapshotMatchNote()
                }
            } catch (e: Exception) {
                if (_uiState.value.symbol == symbol && _uiState.value.timeframe == timeframe) {
                    _uiState.update {
                        it.copy(
                            isComputingLocal = false,
                            localEngineNote = "Local engine error: ${e.message}"
                        )
                    }
                }
            }
        }
    }

    private data class Quint<A, B, C, D, E>(val first: A, val second: B, val third: C, val fourth: D, val fifth: E)

    fun dismissTelemetryInspector() {
        _uiState.update { it.copy(showTelemetryDialog = false) }
    }

    fun openSavedCaptures() {
        viewModelScope.launch {
            val saved = store.loadChartObservations()
            _uiState.update {
                it.copy(
                    capturedCount = saved.size,
                    savedObservations = saved,
                    showSavedCapturesDialog = true
                )
            }
        }
    }

    fun dismissSavedCaptures() {
        _uiState.update { it.copy(showSavedCapturesDialog = false) }
    }

    fun deleteSavedObservation(observationId: String) {
        viewModelScope.launch {
            store.deleteChartObservation(observationId)
            val saved = store.loadChartObservations()
            _uiState.update {
                it.copy(
                    capturedCount = saved.size,
                    savedObservations = saved,
                    statusNotice = "Deleted capture."
                )
            }
        }
    }

    fun reopenSavedObservation(record: ChartObservationRecord) {
        val candle = OhlcvCandle(
            openTimeMs = record.barOpenTimeMs,
            closeTimeMs = record.barCloseTimeMs,
            open = record.open,
            high = record.high,
            low = record.low,
            close = record.close,
            volume = record.volume,
            isClosed = record.isClosed
        )
        val sel = CandleWindowMerger.buildCandleSelection(record.symbol, record.timeframe, candle)
        val sameMarket = _uiState.value.symbol == record.symbol && _uiState.value.timeframe == record.timeframe
        val meta = _uiState.value.symbols.firstOrNull { it.symbol == record.symbol }
            ?: MarketSymbol(record.symbol, record.symbol.removeSuffix("USDT"))
        _uiState.update {
            it.copy(
                symbol = record.symbol,
                activeMeta = meta,
                timeframe = record.timeframe,
                selection = sel,
                toolMode = ChartToolMode.CANDLE,
                showSavedCapturesDialog = false,
                statusNotice = "Reopened ${record.symbol} ${record.timeframe.label} (${record.provenance.label})."
            )
        }
        if (!sameMarket) {
            loadMarket(record.symbol, record.timeframe)
        }
    }

    /**
     * Standalone chart-driven **Capture Now**.
     * - Checks exact matching `DMIATRL2_LOCAL_ENGINE` snapshot (from `LocalMarketScheduler`
     *   or `LocalTelemetryEvaluator`) for the selected `(symbol, timeframe, bar)` first.
     * - Falls back honestly to [ObservationProvenance.DMIATRL2_CHART_ONLY] for older historical
     *   candles — NEVER substitutes a live snapshot for a historical selection.
     */
    fun captureSelectedObservation() {
        val state = _uiState.value
        val sel = state.selection
        val nowMs = System.currentTimeMillis()
        val candle = when (sel) {
            is ChartSelection.PriceLevelSelection -> {
                _uiState.update {
                    it.copy(statusNotice = "Price level is not a telemetry observation — select a candle.")
                }
                return
            }
            is ChartSelection.CandleSelection -> OhlcvCandle(
                sel.openTimeMs, sel.closeTimeMs, sel.open, sel.high, sel.low, sel.close, sel.volume, sel.isClosed
            )
            is ChartSelection.RangeSelection -> {
                _uiState.update {
                    it.copy(statusNotice = "Select a single candle to capture an observation.")
                }
                return
            }
            null -> state.window.allAscending().lastOrNull() ?: return
        }
        viewModelScope.launch {
            var matchedLocal = resolveLocalSnapshotForSelection(candle)
            if (matchedLocal == null && candle.isClosed) {
                val persisted = externalPersistedSnapshotProvider?.let { provider ->
                    runCatching { provider(state.symbol, state.timeframe, candle.closeTimeMs) }.getOrNull()
                }
                if (persisted != null) {
                    synchronized(persistedMatchCache) {
                        persistedMatchCache[persistedKey(state.symbol, state.timeframe, candle.closeTimeMs)] = persisted
                    }
                    matchedLocal = persisted
                }
            }
            val provenance = matchedLocal?.provenance ?: ObservationProvenance.DMIATRL2_CHART_ONLY
            val record = ChartObservationRecord(
                observationId = "chart-${UUID.randomUUID().toString().take(12)}",
                symbol = state.symbol,
                timeframe = state.timeframe,
                barOpenTimeMs = candle.openTimeMs,
                barCloseTimeMs = candle.closeTimeMs,
                capturedAtMs = nowMs,
                open = candle.open,
                high = candle.high,
                low = candle.low,
                close = candle.close,
                volume = candle.volume,
                isClosed = candle.isClosed,
                provenance = provenance,
                selectionType = if (sel != null) "CANDLE" else "LATEST_BAR"
            )
            store.insertChartObservation(record)
            val saved = store.loadChartObservations()
            _uiState.update {
                it.copy(
                    capturedCount = saved.size,
                    savedObservations = saved,
                    matchedLocalSnapshot = matchedLocal,
                    lastCapturedSnapshot = matchedLocal,
                    statusNotice = "Saved ${state.symbol} ${state.timeframe.label} as ${provenance.label} (#${saved.size})."
                )
            }
        }
    }

    fun loadOlderHistory() {
        val state = _uiState.value
        val key = "${state.symbol}|${state.timeframe.apiValue}"
        if (state.isLoading || state.isLoadingOlder || key in olderExhaustedForKey) return
        val oldestMs = state.window.closedCandles.firstOrNull()?.openTimeMs ?: return
        if (!isNetworkConnected()) return

        olderJob?.cancel()
        olderJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingOlder = true) }
            try {
                val older = api.fetchKlines(
                    symbol = state.symbol,
                    timeframe = state.timeframe,
                    limit = BinanceFuturesClient.DEFAULT_PAGE_LIMIT,
                    endTimeMs = oldestMs - 1L
                )
                if (older.isEmpty() || older.first().openTimeMs >= oldestMs) {
                    olderExhaustedForKey.add(key)
                }
                if (older.isNotEmpty()) {
                    store.upsertCandles(state.symbol, state.timeframe, older)
                    val curState = _uiState.value
                    if (curState.symbol == state.symbol && curState.timeframe == state.timeframe) {
                        val merged = CandleWindowMerger.merge(curState.window.allAscending(), older, state.timeframe)
                        memoryCandles[key] = merged.allAscending()
                        _uiState.update { it.copy(window = merged) }
                        recomputeIndicators()
                        loadOiHistory(state.symbol, state.timeframe, merged)
                    }
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(statusNotice = "Older history fetch failed: ${e.message}") }
            } finally {
                _uiState.update { it.copy(isLoadingOlder = false) }
            }
        }
    }

    private fun loadSymbols(forceNetwork: Boolean = false) {
        viewModelScope.launch {
            val cached = store.loadMarketUniverse("USDT")
            if (cached != null && cached.symbols.isNotEmpty()) {
                _uiState.update { state ->
                    val active = cached.symbols.firstOrNull { it.symbol == state.symbol } ?: state.activeMeta
                    state.copy(
                        symbols = cached.symbols,
                        activeMeta = active,
                        quoteVolume24hBySymbol = cached.quoteVolume24hBySymbol,
                        universeFetchedAtMs = cached.fetchedAtMs
                    )
                }
                onUniverseUpdated?.invoke(cached)
            }
            val nowMs = System.currentTimeMillis()
            val needsFetch = forceNetwork || cached == null || cached.isStale(nowMs)
            if (!needsFetch || !isNetworkConnected()) return@launch

            _uiState.update { it.copy(isRefreshingUniverse = true) }
            runCatching {
                val list = api.fetchActivePerpetuals("USDT")
                val vols = runCatching { api.fetchAllTickers24h() }
                    .getOrDefault(emptyList())
                    .associate { it.symbol.uppercase() to it.quoteVolume24h }
                MarketUniverseSnapshot(
                    quoteAsset = "USDT",
                    symbols = list,
                    fetchedAtMs = System.currentTimeMillis(),
                    quoteVolume24hBySymbol = vols
                )
            }.onSuccess { snap ->
                store.upsertMarketUniverse(snap)
                _uiState.update { state ->
                    val active = snap.symbols.firstOrNull { it.symbol == state.symbol } ?: state.activeMeta
                    state.copy(
                        symbols = snap.symbols,
                        activeMeta = active,
                        quoteVolume24hBySymbol = snap.quoteVolume24hBySymbol,
                        universeFetchedAtMs = snap.fetchedAtMs,
                        isRefreshingUniverse = false
                    )
                }
                onUniverseUpdated?.invoke(snap)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isRefreshingUniverse = false,
                        statusNotice = if (forceNetwork) "Universe refresh failed: ${err.message}" else it.statusNotice
                    )
                }
            }
        }
    }

    private fun loadMarket(symbol: String, timeframe: ChartTimeframe) {
        val key = "$symbol|${timeframe.apiValue}"
        loadJob?.cancel()
        oiJob?.cancel()
        olderJob?.cancel()
        gapFillJob?.cancel()
        // Keep the persistent WebSocket alive across symbol/TF switches; subscribe() swaps streams in-place
        olderExhaustedForKey.remove(key)

        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }

            // 1. Show cached candles immediately (memory -> SQLite)
            val mem = memoryCandles[key]
            val cached = if (!mem.isNullOrEmpty()) mem else store.loadLatestCandles(symbol, timeframe, 500)
            if (cached.isNotEmpty()) {
                val mergedCached = CandleWindowMerger.merge(emptyList(), cached, timeframe)
                memoryCandles[key] = mergedCached.allAscending()
                _uiState.update { it.copy(window = mergedCached) }
                recomputeIndicators()
                loadOiHistory(symbol, timeframe, mergedCached)
            }

            // 2. Fetch fresh Binance USD-M Futures klines (native timeframe)
            if (!isNetworkConnected()) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = if (cached.isEmpty()) "Offline — no cached candles" else "Offline — showing cached data"
                    )
                }
                return@launch
            }
            try {
                val fetched = api.fetchKlines(symbol, timeframe, limit = BinanceFuturesClient.DEFAULT_PAGE_LIMIT)
                if (_uiState.value.symbol != symbol || _uiState.value.timeframe != timeframe) return@launch
                if (fetched.isNotEmpty()) {
                    store.upsertCandles(symbol, timeframe, fetched)
                    val merged = CandleWindowMerger.merge(cached, fetched, timeframe)
                    memoryCandles[key] = merged.allAscending()
                    _uiState.update { it.copy(window = merged, isLoading = false, errorMessage = null) }
                    recomputeIndicators()
                    loadOiHistory(symbol, timeframe, merged)
                } else {
                    _uiState.update { it.copy(isLoading = false, errorMessage = "No candles returned for $symbol") }
                }
            } catch (e: Exception) {
                if (_uiState.value.symbol == symbol && _uiState.value.timeframe == timeframe) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = if (cached.isEmpty()) "Load failed: ${e.message}" else "Refresh failed — using cached candles"
                        )
                    }
                }
            } finally {
                // Always start live WS stream when still on this market & online (even if REST failed!)
                if (_uiState.value.symbol == symbol && _uiState.value.timeframe == timeframe && isNetworkConnected()) {
                    wsManager.subscribe(symbol, timeframe)
                }
            }
        }
    }

    private fun loadOiHistory(symbol: String, timeframe: ChartTimeframe, window: MergedCandleWindow) {
        val supported = OiSample.supportedBinancePeriod(timeframe)
        if (supported == null) {
            _uiState.update {
                it.copy(
                    oiCoverage = OiCoverageState(
                        symbol = symbol,
                        timeframe = timeframe,
                        status = OiAvailabilityStatus.CADENCE_MISMATCH,
                        message = "1m unsupported by Binance openInterestHist (request clamped to 5m; never fabricated onto 1m bars)"
                    )
                )
            }
            recomputeIndicators()
            return
        }

        val oldestNeededMs = window.closedCandles.firstOrNull()?.openTimeMs ?: -1L
        val nowMs = System.currentTimeMillis()
        val predates = oldestNeededMs > 0L && oldestNeededMs < OiSample.retentionCutoffMs(nowMs)

        oiJob?.cancel()
        oiJob = viewModelScope.launch {
            val cachedOi = store.loadOiSamples(symbol, supported, 1_500)
            if (cachedOi.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        oiCoverage = OiCoverageState(
                            symbol = symbol,
                            timeframe = timeframe,
                            status = OiAvailabilityStatus.PARTIAL,
                            samples = cachedOi,
                            predates30dRetention = predates,
                            message = "Loaded ${cachedOi.size} cached OI samples"
                        )
                    )
                }
                recomputeIndicators()
            } else {
                _uiState.update {
                    it.copy(
                        oiCoverage = OiCoverageState(
                            symbol = symbol,
                            timeframe = timeframe,
                            status = OiAvailabilityStatus.LOADING,
                            predates30dRetention = predates
                        )
                    )
                }
            }

            if (!isNetworkConnected()) {
                _uiState.update {
                    it.copy(
                        oiCoverage = it.oiCoverage.copy(
                            status = if (cachedOi.isEmpty()) OiAvailabilityStatus.OFFLINE else OiAvailabilityStatus.PARTIAL,
                            message = "Offline — cached OI only"
                        )
                    )
                }
                recomputeIndicators()
                return@launch
            }

            try {
                val paged = BinanceOiPaginator.fetchBackwardToTarget(
                    oldestNeededMs = if (oldestNeededMs > 0L) oldestNeededMs else OiSample.retentionCutoffMs(nowMs),
                    nowMs = nowMs
                ) { limit, endTimeMs ->
                    api.fetchOpenInterestHist(symbol, timeframe, limit = limit, endTimeMs = endTimeMs)
                }
                val live = runCatching { api.fetchLiveOpenInterest(symbol, timeframe) }.getOrNull()
                if (_uiState.value.symbol != symbol || _uiState.value.timeframe != timeframe) return@launch
                if (paged.samples.isNotEmpty()) {
                    store.upsertOiSamples(symbol, supported, paged.samples)
                }
                val mergedMap = LinkedHashMap<Long, OiSample>()
                for (s in cachedOi) mergedMap[s.timestampMs] = s
                for (s in paged.samples) mergedMap[s.timestampMs] = s
                val merged = mergedMap.values.sortedBy { it.timestampMs }
                _uiState.update {
                    it.copy(
                        oiCoverage = OiCoverageState(
                            symbol = symbol,
                            timeframe = timeframe,
                            status = when {
                                merged.isEmpty() -> OiAvailabilityStatus.UNAVAILABLE
                                paged.predates30dRetention -> OiAvailabilityStatus.PARTIAL
                                else -> OiAvailabilityStatus.AVAILABLE
                            },
                            samples = merged,
                            liveSample = live,
                            predates30dRetention = paged.predates30dRetention,
                            message = if (paged.predates30dRetention) {
                                "Binance OI (${paged.pagesFetched}p) · older range predates 30d retention"
                            } else {
                                "Binance OI (${paged.pagesFetched}p, ${merged.size} samples)"
                            }
                        )
                    )
                }
                recomputeIndicators()
            } catch (e: Exception) {
                if (_uiState.value.symbol == symbol && _uiState.value.timeframe == timeframe) {
                    _uiState.update {
                        it.copy(
                            oiCoverage = it.oiCoverage.copy(
                                status = if (cachedOi.isEmpty()) OiAvailabilityStatus.UNAVAILABLE else OiAvailabilityStatus.PARTIAL,
                                message = "OI unavailable: ${e.message}"
                            )
                        )
                    }
                    recomputeIndicators()
                }
            }
        }
    }

    private fun recomputeIndicators() {
        val state = _uiState.value
        val candles = state.window.allAscending()
        if (candles.isEmpty()) return
        val cov = state.oiCoverage
        val oiMap = if (cov.symbol == state.symbol && cov.timeframe == state.timeframe) cov.toAlignedMap() else emptyMap()
        val liveOi = if (cov.symbol == state.symbol && cov.timeframe == state.timeframe) cov.liveSample else null
        val oiStatus = if (cov.symbol == state.symbol && cov.timeframe == state.timeframe) cov.status else OiAvailabilityStatus.UNAVAILABLE

        indicatorJob?.cancel()
        ravvJob?.cancel()
        tsiJob?.cancel()
        ritJob?.cancel()
        indicatorJob = viewModelScope.launch {
            val (ravv, tsi, rit) = withContext(Dispatchers.Default) {
                Triple(
                    if (state.ravvEnabled) RavvAdxAnchoredVwap.computeSeries(state.symbol, state.timeframe, candles, state.ravvSettings) else null,
                    if (state.tsiEnabled) TsiIndicator.computeSeries(state.symbol, state.timeframe, candles, state.tsiSettings, oiMap, liveOi, oiStatus, cov.message) else null,
                    if (state.ritEnabled) RawIntensityIndicator.computeSeries(state.symbol, state.timeframe, candles, state.ritSettings) else null
                )
            }
            if (_uiState.value.symbol == state.symbol && _uiState.value.timeframe == state.timeframe) {
                _uiState.update { it.copy(ravvSeries = ravv, tsiSeries = tsi, ritSeries = rit) }
            }
        }
    }

    private fun recomputeSingleIndicator(kind: IndicatorKind) {
        val state = _uiState.value
        val candles = state.window.allAscending()
        if (candles.isEmpty()) return
        when (kind) {
            IndicatorKind.RAVV -> {
                ravvJob?.cancel()
                val settings = state.ravvSettings
                ravvJob = viewModelScope.launch {
                    val result = withContext(Dispatchers.Default) {
                        if (state.ravvEnabled) RavvAdxAnchoredVwap.computeSeries(state.symbol, state.timeframe, candles, settings) else null
                    }
                    if (_uiState.value.symbol == state.symbol && _uiState.value.timeframe == state.timeframe && _uiState.value.ravvSettings == settings) {
                        _uiState.update { it.copy(ravvSeries = result) }
                    }
                }
            }
            IndicatorKind.TSI -> {
                tsiJob?.cancel()
                val settings = state.tsiSettings
                val cov = state.oiCoverage
                val oiMap = if (cov.symbol == state.symbol && cov.timeframe == state.timeframe) cov.toAlignedMap() else emptyMap()
                val liveOi = if (cov.symbol == state.symbol && cov.timeframe == state.timeframe) cov.liveSample else null
                val oiStatus = if (cov.symbol == state.symbol && cov.timeframe == state.timeframe) cov.status else OiAvailabilityStatus.UNAVAILABLE
                tsiJob = viewModelScope.launch {
                    val result = withContext(Dispatchers.Default) {
                        if (state.tsiEnabled) TsiIndicator.computeSeries(state.symbol, state.timeframe, candles, settings, oiMap, liveOi, oiStatus, cov.message) else null
                    }
                    if (_uiState.value.symbol == state.symbol && _uiState.value.timeframe == state.timeframe && _uiState.value.tsiSettings == settings) {
                        _uiState.update { it.copy(tsiSeries = result) }
                    }
                }
            }
            IndicatorKind.RIT -> {
                ritJob?.cancel()
                val settings = state.ritSettings
                ritJob = viewModelScope.launch {
                    val result = withContext(Dispatchers.Default) {
                        if (state.ritEnabled) RawIntensityIndicator.computeSeries(state.symbol, state.timeframe, candles, settings) else null
                    }
                    if (_uiState.value.symbol == state.symbol && _uiState.value.timeframe == state.timeframe && _uiState.value.ritSettings == settings) {
                        _uiState.update { it.copy(ritSeries = result) }
                    }
                }
            }
        }
    }

    private fun isNetworkConnected(): Boolean {
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    override fun onCleared() {
        wsManager.shutdown()
        loadJob?.cancel()
        olderJob?.cancel()
        oiJob?.cancel()
        indicatorJob?.cancel()
        ravvJob?.cancel()
        tsiJob?.cancel()
        ritJob?.cancel()
        localEngineJob?.cancel()
        reconstructJob?.cancel()
        persistedLookupJob?.cancel()
        gapFillJob?.cancel()
        store.close()
        super.onCleared()
    }
}

/**
 * Pure helper ensuring the Inspect Telemetry dialog displays only the exact matched snapshot
 * for a candle/latest selection and `null` for anchor-only price lines or ranges.
 */
internal fun resolveInspectedSnapshot(
    selection: ChartSelection?,
    matchedLocalSnapshot: TelemetrySnapshot?
): TelemetrySnapshot? = when (selection) {
    is ChartSelection.PriceLevelSelection,
    is ChartSelection.RangeSelection -> null
    else -> matchedLocalSnapshot
}

/**
 * Pure helper returning the consistent `(matchedSnapshot, honestNote)` pair for the
 * chart selection inspector without ever substituting an unrelated latest snapshot.
 */
internal fun evaluateSelectionTelemetryMatch(
    selection: ChartSelection?,
    symbol: String,
    timeframe: ChartTimeframe,
    latestCandle: OhlcvCandle?,
    matcher: (OhlcvCandle) -> TelemetrySnapshot?
): Pair<TelemetrySnapshot?, String> = when (selection) {
    is ChartSelection.PriceLevelSelection ->
        null to "Price line is an anchor only — not a telemetry observation. No telemetry snapshot attached."
    is ChartSelection.RangeSelection ->
        null to "Range selection covers ${selection.barCount} bars — select a single candle to inspect exact telemetry."
    is ChartSelection.CandleSelection -> {
        val candle = OhlcvCandle(
            selection.openTimeMs, selection.closeTimeMs, selection.open,
            selection.high, selection.low, selection.close, selection.volume, selection.isClosed
        )
        val matched = matcher(candle)
        val note = if (matched != null) {
            "Matched exact $symbol ${timeframe.label} ${matched.provenance.name} bar (${matched.observationId})."
        } else {
            "No exact matching local V5 snapshot for this $symbol ${timeframe.label} bar — Capture Now will tag DMIATRL2_CHART_ONLY. Refusing to substitute an unrelated snapshot."
        }
        matched to note
    }
    null -> {
        val matched = latestCandle?.let(matcher)
        val note = when {
            latestCandle == null -> "No chart candles loaded yet."
            matched != null -> "Matched exact $symbol ${timeframe.label} ${matched.provenance.name} bar (${matched.observationId})."
            else -> "No exact matching local V5 snapshot for the latest bar — Capture Now will tag DMIATRL2_CHART_ONLY."
        }
        matched to note
    }
}
