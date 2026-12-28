package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.BinanceFuturesClient
import com.siam.dmiatrl2.core.chart.BinanceRateLimiter
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.MarketSymbol
import com.siam.dmiatrl2.core.chart.RateLimitMode
import com.siam.dmiatrl2.core.engine.EngineTicker24h
import com.siam.dmiatrl2.core.engine.LocalEvaluationInput
import com.siam.dmiatrl2.core.engine.LocalTelemetryEvaluator
import com.siam.dmiatrl2.core.engine.StageHysteresisTracker
import com.siam.dmiatrl2.core.engine.TelemetryHistoryBuffer
import com.siam.dmiatrl2.core.engine.ValtMoveMode
import com.siam.dmiatrl2.core.market.MarketUniverseSelector
import com.siam.dmiatrl2.core.market.ScanScopeMode
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.coroutineContext

data class SchedulerState(
    val isRunning: Boolean = false,
    val isScanningNow: Boolean = false,
    val scopeMode: ScanScopeMode = ScanScopeMode.CUSTOM_WATCHLIST,
    val topNCount: Int = DEFAULT_TOP_N,
    val watchlist: List<String> = DEFAULT_WATCHLIST,
    val universeSymbols: List<MarketSymbol> = emptyList(),
    val quoteVolume24hBySymbol: Map<String, Double> = emptyMap(),
    val universeFetchedAtMs: Long? = null,
    val isRefreshingUniverse: Boolean = false,
    val timeframes: List<ChartTimeframe> = listOf(ChartTimeframe.M5, ChartTimeframe.M15),
    val intervalMs: Long = DEFAULT_INTERVAL_MS,
    val scanCount: Int = 0,
    val lastScanAtMs: Long? = null,
    val scannedInCycle: Int = 0,
    val totalInCycle: Int = 0,
    val usedWeight1m: Int = 0,
    val weightLimit1m: Int = BinanceRateLimiter.DEFAULT_WEIGHT_LIMIT_1M,
    val rateLimitMode: RateLimitMode = RateLimitMode.NORMAL,
    val latestSnapshots: List<TelemetrySnapshot> = emptyList(),
    val statusNote: String = "Paused — tap Scan Once or Start",
    val lastError: String? = null
) {
    /** Effective symbol list resolved for the currently selected [scopeMode]. */
    fun effectiveSymbols(): List<String> = MarketUniverseSelector.resolveScanSymbols(
        mode = scopeMode,
        customWatchlist = watchlist,
        universe = universeSymbols,
        quoteVolume24hBySymbol = quoteVolume24hBySymbol,
        topN = topNCount
    )

    companion object {
        val DEFAULT_WATCHLIST = listOf("BTCUSDT", "ETHUSDT", "SOLUSDT")
        const val DEFAULT_TOP_N = 25
        const val DEFAULT_INTERVAL_MS = 30_000L
    }
}

/**
 * Foreground-scoped multi-timeframe local market scheduler.
 *
 * - Manual **Start / Pause / Scan Once / Cancel** — NO hidden background daemon by default.
 * - No artificial 12-symbol cap: supports unlimited Custom Watchlist, Top-N by 24h quote volume,
 *   and full active USDT-M perpetual universe scans.
 * - Paces strictly through shared [BinanceRateLimiter] (soft pace 1,800, pause 2,000, Retry-After
 *   on 429/418) with cancellable waits and live progress readout.
 * - Pins closed-bar ML Harvest observations to `lastClosedCandle.close` so forming prices never
 *   contaminate closed-bar records.
 */
class LocalMarketScheduler(
    private val scope: CoroutineScope,
    private val api: BinanceFuturesClient,
    private val historyBuffer: TelemetryHistoryBuffer,
    private val hysteresisTracker: StageHysteresisTracker,
    private val onSnapshotProduced: suspend (TelemetrySnapshot, deferUiReload: Boolean) -> Unit,
    private val onCycleCompleted: suspend (List<TelemetrySnapshot>) -> Unit = {}
) {
    private val _state = MutableStateFlow(SchedulerState())
    val state: StateFlow<SchedulerState> = _state.asStateFlow()

    private val snapshotCache = LinkedHashMap<String, TelemetrySnapshot>()
    private var loopJob: Job? = null
    private var singleScanJob: Job? = null

    /** Applies persisted scanner preferences atomically without starting a scan. */
    fun applyPreferences(prefs: PersistedScannerPreferences) {
        val clean = prefs.validated()
        val mode = clean.resolvedScopeMode()
        val tfs = clean.resolvedTimeframes()
        _state.update { st ->
            val next = st.copy(
                scopeMode = mode,
                topNCount = clean.topN,
                watchlist = clean.customWatchlist,
                timeframes = tfs
            )
            val count = next.effectiveSymbols().size
            next.copy(
                statusNote = if (st.isScanningNow) st.statusNote
                else when (mode) {
                    ScanScopeMode.CUSTOM_WATCHLIST -> "Scope: Custom ($count sym)"
                    ScanScopeMode.TOP_BY_VOLUME -> "Scope: Top ${next.topNCount} by 24h vol ($count ready)"
                    ScanScopeMode.FULL_UNIVERSE -> "Scope: Active Universe ($count sym)"
                }
            )
        }
    }

    /** Replaces the custom watchlist with NO 12-symbol cap. */
    fun setWatchlist(rawSymbols: List<String>) {
        val clean = rawSymbols
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (clean.isEmpty()) return
        _state.update {
            it.copy(
                watchlist = clean,
                statusNote = if (clean.size <= 5) "Watchlist: ${clean.joinToString()}"
                else "Watchlist: ${clean.size} symbols"
            )
        }
    }

    fun setScopeMode(mode: ScanScopeMode) {
        _state.update { st ->
            val next = st.copy(scopeMode = mode)
            val count = next.effectiveSymbols().size
            next.copy(
                statusNote = when (mode) {
                    ScanScopeMode.CUSTOM_WATCHLIST -> "Scope: Custom ($count sym)"
                    ScanScopeMode.TOP_BY_VOLUME -> "Scope: Top ${next.topNCount} by 24h vol ($count ready)"
                    ScanScopeMode.FULL_UNIVERSE -> "Scope: Active Universe ($count sym)"
                }
            )
        }
    }

    fun setTopNCount(n: Int) {
        val safe = n.coerceAtLeast(1)
        _state.update { st ->
            val next = st.copy(topNCount = safe)
            val count = next.effectiveSymbols().size
            next.copy(statusNote = "Scope: Top $safe by 24h vol ($count ready)")
        }
    }

    fun setUniverseRefreshing(refreshing: Boolean) {
        _state.update { it.copy(isRefreshingUniverse = refreshing) }
    }

    fun updateUniverse(
        symbols: List<MarketSymbol>,
        quoteVolume24hBySymbol: Map<String, Double>,
        fetchedAtMs: Long
    ) {
        _state.update { st ->
            val next = st.copy(
                universeSymbols = symbols,
                quoteVolume24hBySymbol = quoteVolume24hBySymbol,
                universeFetchedAtMs = fetchedAtMs,
                isRefreshingUniverse = false
            )
            val count = next.effectiveSymbols().size
            next.copy(
                statusNote = if (st.isScanningNow) st.statusNote
                else "Universe ready: ${symbols.size} perps · scope $count sym"
            )
        }
    }

    fun toggleTimeframe(tf: ChartTimeframe) {
        _state.update { st ->
            val next = if (tf in st.timeframes) {
                if (st.timeframes.size > 1) st.timeframes - tf else st.timeframes
            } else {
                (st.timeframes + tf).sortedBy { it.durationMs }
            }
            val clampNote = if (ChartTimeframe.M1 in next) " (1m OI/ratio clamped to 5m)" else ""
            st.copy(timeframes = next, statusNote = "TFs: ${next.joinToString { it.label }}$clampNote")
        }
    }

    fun start() {
        if (loopJob?.isActive == true) return
        singleScanJob?.cancel()
        singleScanJob = null
        _state.update { it.copy(isRunning = true, statusNote = "Running (${it.intervalMs / 1000}s interval)…") }
        loopJob = scope.launch {
            while (isActive) {
                runSingleCycle()
                delay(_state.value.intervalMs.coerceAtLeast(10_000L))
            }
        }
    }

    fun pause() {
        loopJob?.cancel()
        loopJob = null
        singleScanJob?.cancel()
        singleScanJob = null
        val snap = api.rateLimiter.snapshot()
        _state.update {
            it.copy(
                isRunning = false,
                isScanningNow = false,
                usedWeight1m = snap.usedWeight1m,
                weightLimit1m = snap.weightLimit1m,
                rateLimitMode = snap.mode,
                statusNote = if (it.isScanningNow && it.totalInCycle > 0) {
                    "Paused (${it.scannedInCycle}/${it.totalInCycle} · w ${snap.usedWeight1m}/${snap.weightLimit1m})"
                } else "Paused"
            )
        }
    }

    fun cancelScan() = pause()

    fun scanOnce() {
        if (_state.value.isScanningNow) return
        singleScanJob = scope.launch {
            try {
                runSingleCycle()
            } finally {
                singleScanJob = null
            }
        }
    }

    fun latestSnapshotFor(symbol: String, timeframe: ChartTimeframe): TelemetrySnapshot? {
        val key = "${symbol.trim().uppercase(Locale.US)}|${timeframe.apiValue}"
        return snapshotCache[key]
    }

    private fun formatProgressNote(done: Int, total: Int): String {
        val rl = api.rateLimiter.snapshot()
        val weightTag = "w ${rl.usedWeight1m}/${rl.weightLimit1m}"
        return when (rl.mode) {
            RateLimitMode.PACED -> "Scanning $done/$total · paced $weightTag"
            RateLimitMode.PAUSED -> "Scanning $done/$total · paused $weightTag"
            RateLimitMode.BACKOFF_429 -> "Scanning $done/$total · 429 backoff $weightTag"
            RateLimitMode.BANNED_418 -> "Scanning $done/$total · 418 pause $weightTag"
            RateLimitMode.NORMAL -> "Scanning $done/$total · $weightTag"
        }
    }

    private suspend fun runSingleCycle() {
        val st = _state.value
        val resolvedSymbols = st.effectiveSymbols()
        if (resolvedSymbols.isEmpty()) {
            _state.update {
                it.copy(
                    isScanningNow = false,
                    lastError = "No symbols in current scan scope — refresh Universe or add watchlist symbols.",
                    statusNote = "No symbols in scope"
                )
            }
            return
        }
        val targets = resolvedSymbols.flatMap { sym -> st.timeframes.map { tf -> sym to tf } }
        val deferUiReload = targets.size > 10

        val startRl = api.rateLimiter.snapshot()
        _state.update {
            it.copy(
                isScanningNow = true,
                lastError = null,
                scannedInCycle = 0,
                totalInCycle = targets.size,
                usedWeight1m = startRl.usedWeight1m,
                weightLimit1m = startRl.weightLimit1m,
                rateLimitMode = startRl.mode,
                statusNote = formatProgressNote(0, targets.size)
            )
        }

        val cycleSnapshots = ArrayList<TelemetrySnapshot>(targets.size)
        var lastErr: String? = null
        var skippedPairs = 0

        // For large sweeps (>10 symbols), fetch all 24h tickers once (weight 40) instead of N individual calls.
        val bulkTickers: Map<String, EngineTicker24h> = if (resolvedSymbols.size > 10) {
            api.rateLimiter.awaitPermitCancellable()
            runCatching { api.fetchAllTickers24h() }
                .getOrDefault(emptyList())
                .associateBy { it.symbol.uppercase(Locale.US) }
                .also { map ->
                    if (map.isNotEmpty()) {
                        val vols = map.mapValues { (_, t) -> t.quoteVolume24h }
                        _state.update { cur -> cur.copy(quoteVolume24hBySymbol = vols) }
                    }
                }
        } else emptyMap()

        try {
            for ((index, pair) in targets.withIndex()) {
                coroutineContext.ensureActive()
                val (symbol, tf) = pair

                // Honor Binance soft-pace / pause / 429 / 418 limits cleanly and cancellably
                val preRl = api.rateLimiter.snapshot()
                if (preRl.mode != RateLimitMode.NORMAL) {
                    _state.update {
                        it.copy(
                            usedWeight1m = preRl.usedWeight1m,
                            weightLimit1m = preRl.weightLimit1m,
                            rateLimitMode = preRl.mode,
                            statusNote = formatProgressNote(index, targets.size)
                        )
                    }
                }
                api.rateLimiter.awaitPermitCancellable()

                val snap = evaluatePair(symbol, tf, bulkTickers[symbol])
                val postRl = api.rateLimiter.snapshot()
                if (snap != null) {
                    snapshotCache["$symbol|${tf.apiValue}"] = snap
                    cycleSnapshots.add(snap)
                    onSnapshotProduced(snap, deferUiReload)
                } else {
                    skippedPairs++
                    if (lastErr == null) {
                        lastErr = "Skipped $symbol ${tf.label} (no klines returned)"
                    }
                }

                val done = index + 1
                _state.update {
                    it.copy(
                        scannedInCycle = done,
                        totalInCycle = targets.size,
                        usedWeight1m = postRl.usedWeight1m,
                        weightLimit1m = postRl.weightLimit1m,
                        rateLimitMode = postRl.mode,
                        statusNote = formatProgressNote(done, targets.size),
                        latestSnapshots = if (!deferUiReload || done == targets.size || done % 10 == 0) {
                            snapshotCache.values.sortedByDescending { s -> s.capturedAtMs }
                        } else it.latestSnapshots
                    )
                }
            }

            val now = System.currentTimeMillis()
            val finalRl = api.rateLimiter.snapshot()
            onCycleCompleted(cycleSnapshots)
            val has1m = ChartTimeframe.M1 in _state.value.timeframes
            _state.update {
                it.copy(
                    isScanningNow = false,
                    scanCount = it.scanCount + 1,
                    lastScanAtMs = now,
                    scannedInCycle = targets.size,
                    totalInCycle = targets.size,
                    usedWeight1m = finalRl.usedWeight1m,
                    weightLimit1m = finalRl.weightLimit1m,
                    rateLimitMode = finalRl.mode,
                    latestSnapshots = snapshotCache.values.sortedByDescending { s -> s.capturedAtMs },
                    lastError = lastErr,
                    statusNote = buildString {
                        append("Scanned ${cycleSnapshots.size}/${targets.size}")
                        if (skippedPairs > 0) append(" ($skippedPairs skip)")
                        append(" · w ${finalRl.usedWeight1m}/${finalRl.weightLimit1m}")
                        if (has1m) append(" · 1m→5m OI clamp")
                    }
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val errRl = api.rateLimiter.snapshot()
            _state.update {
                it.copy(
                    isScanningNow = false,
                    usedWeight1m = errRl.usedWeight1m,
                    weightLimit1m = errRl.weightLimit1m,
                    rateLimitMode = errRl.mode,
                    lastError = e.message ?: "Scan failed",
                    statusNote = "Error: ${e.message?.take(60)}"
                )
            }
        }
    }

    private suspend fun evaluatePair(
        symbol: String,
        tf: ChartTimeframe,
        cachedTicker24h: EngineTicker24h?
    ): TelemetrySnapshot? {
        val candles = runCatching { api.fetchKlines(symbol, tf, limit = 100) }.getOrDefault(emptyList())
        if (candles.isEmpty()) return null

        val (prem, topTrader, globalLs, oiSamples, ticker24h) = coroutineScope {
            val premDef = async(Dispatchers.IO) { runCatching { api.fetchPremiumIndex(symbol) }.getOrNull() }
            val topDef = async(Dispatchers.IO) { runCatching { api.fetchTopTraderPositionRatio(symbol, tf, limit = 30) }.getOrDefault(emptyList()) }
            val glsDef = async(Dispatchers.IO) { runCatching { api.fetchGlobalLongShortRatio(symbol, tf, limit = 30) }.getOrDefault(emptyList()) }
            val oiDef = async(Dispatchers.IO) { runCatching { api.fetchOpenInterestHist(symbol, tf, limit = 60) }.getOrDefault(emptyList()) }
            val t24Def = if (cachedTicker24h != null) null else async(Dispatchers.IO) {
                runCatching { api.fetchTicker24h(symbol) }.getOrNull()
            }
            Quint(
                premDef.await(),
                topDef.await(),
                glsDef.await(),
                oiDef.await(),
                cachedTicker24h ?: t24Def?.await()
            )
        }

        val (engineKlines, hasTaker) = LocalTelemetryEvaluator.toEngineKlines(candles)
        // Pin closed-bar observation price to the latest CLOSED candle so repeated polls
        // never mix drifting forming-candle prices into a fixed closed-bar ML identity.
        val lastClosedCandle = if (candles.size > 1) candles[candles.lastIndex - 1] else candles.last()
        val canonicalClosedPrice = lastClosedCandle.close
        val nowMs = System.currentTimeMillis()
        val input = LocalEvaluationInput(
            symbol = symbol,
            timeframe = tf.apiValue,
            livePrice = canonicalClosedPrice,
            klines = engineKlines,
            openInterestHist = LocalTelemetryEvaluator.toEngineOiPoints(oiSamples),
            topTraderPosition = topTrader,
            globalLongShort = globalLs,
            premiumIndex = prem,
            liveOpenInterest = oiSamples.lastOrNull()?.openInterestContracts,
            priceChange24hPct = ticker24h?.priceChangePct ?: 0.0,
            quoteVolume24h = ticker24h?.quoteVolume24h ?: 0.0,
            moveMode = ValtMoveMode.FULL_CANDLE,
            nowMs = nowMs
        )
        return withContext(Dispatchers.Default) {
            val result = LocalTelemetryEvaluator.evaluate(input, historyBuffer, hysteresisTracker)
            val snap = LocalTelemetryEvaluator.toTelemetrySnapshot(result, input, hasTakerBuyVolume = hasTaker)
            if (tf == ChartTimeframe.M1) {
                snap.copy(methodologyTag = "${snap.methodologyTag}_1M_CLAMPED_5M_OI")
            } else {
                snap
            }
        }
    }

    private data class Quint<A, B, C, D, E>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E
    )
}
