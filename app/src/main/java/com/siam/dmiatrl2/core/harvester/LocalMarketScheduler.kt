package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.BinanceFuturesClient
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.engine.LocalEvaluationInput
import com.siam.dmiatrl2.core.engine.LocalTelemetryEvaluator
import com.siam.dmiatrl2.core.engine.StageHysteresisTracker
import com.siam.dmiatrl2.core.engine.TelemetryHistoryBuffer
import com.siam.dmiatrl2.core.engine.ValtMoveMode
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

data class SchedulerState(
    val isRunning: Boolean = false,
    val isScanningNow: Boolean = false,
    val watchlist: List<String> = DEFAULT_WATCHLIST,
    val timeframes: List<ChartTimeframe> = listOf(ChartTimeframe.M5, ChartTimeframe.M15),
    val intervalMs: Long = DEFAULT_INTERVAL_MS,
    val scanCount: Int = 0,
    val lastScanAtMs: Long? = null,
    val latestSnapshots: List<TelemetrySnapshot> = emptyList(),
    val statusNote: String = "Paused — tap Scan Once or Start",
    val lastError: String? = null
) {
    companion object {
        val DEFAULT_WATCHLIST = listOf("BTCUSDT", "ETHUSDT", "SOLUSDT")
        const val DEFAULT_INTERVAL_MS = 30_000L
    }
}

/**
 * Foreground-scoped multi-timeframe local market scheduler.
 *
 * - Manual **Start / Pause / Scan Once** — NO aggressive hidden background daemon by default.
 * - Uses shared [BinanceFuturesClient] (2,400/min rate limiter) and [LocalTelemetryEvaluator].
 * - Keeps `/fapi/v1/klines` native; clamps only `/futures/data/` endpoints (`"1m" -> "5m"`) with honest notes.
 */
class LocalMarketScheduler(
    private val scope: CoroutineScope,
    private val api: BinanceFuturesClient,
    private val historyBuffer: TelemetryHistoryBuffer,
    private val hysteresisTracker: StageHysteresisTracker,
    private val onSnapshotProduced: suspend (TelemetrySnapshot) -> Unit,
    private val onCycleCompleted: suspend (List<TelemetrySnapshot>) -> Unit = {}
) {
    private val _state = MutableStateFlow(SchedulerState())
    val state: StateFlow<SchedulerState> = _state.asStateFlow()

    private val snapshotCache = LinkedHashMap<String, TelemetrySnapshot>()
    private var loopJob: Job? = null

    fun setWatchlist(rawSymbols: List<String>) {
        val clean = rawSymbols
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(12)
        if (clean.isEmpty()) return
        _state.update { it.copy(watchlist = clean, statusNote = "Watchlist: ${clean.joinToString()}") }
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
        _state.update { it.copy(isRunning = false, isScanningNow = false, statusNote = "Paused") }
    }

    fun scanOnce() {
        if (_state.value.isScanningNow) return
        scope.launch { runSingleCycle() }
    }

    fun latestSnapshotFor(symbol: String, timeframe: ChartTimeframe): TelemetrySnapshot? {
        val key = "${symbol.trim().uppercase(Locale.US)}|${timeframe.apiValue}"
        return snapshotCache[key]
    }

    private suspend fun runSingleCycle() {
        val st = _state.value
        val targets = st.watchlist.flatMap { sym -> st.timeframes.map { tf -> sym to tf } }
        if (targets.isEmpty()) return

        _state.update { it.copy(isScanningNow = true, lastError = null, statusNote = "Scanning ${targets.size} pairs…") }
        val cycleSnapshots = ArrayList<TelemetrySnapshot>(targets.size)
        var lastErr: String? = null

        try {
            for ((symbol, tf) in targets) {
                val snap = evaluatePair(symbol, tf)
                if (snap != null) {
                    snapshotCache["$symbol|${tf.apiValue}"] = snap
                    cycleSnapshots.add(snap)
                    onSnapshotProduced(snap)
                } else if (lastErr == null) {
                    lastErr = "Skipped $symbol ${tf.label} (no klines returned)"
                }
            }
            val now = System.currentTimeMillis()
            if (cycleSnapshots.isNotEmpty()) {
                onCycleCompleted(cycleSnapshots)
            }
            val has1m = ChartTimeframe.M1 in _state.value.timeframes
            _state.update {
                it.copy(
                    isScanningNow = false,
                    scanCount = it.scanCount + 1,
                    lastScanAtMs = now,
                    latestSnapshots = snapshotCache.values.sortedByDescending { s -> s.capturedAtMs },
                    lastError = lastErr,
                    statusNote = buildString {
                        append("Scanned ${cycleSnapshots.size}/${targets.size} (${it.scanCount + 1})")
                        if (has1m) append(" · 1m→5m OI clamp")
                    }
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    isScanningNow = false,
                    lastError = e.message ?: "Scan failed",
                    statusNote = "Error: ${e.message?.take(60)}"
                )
            }
        }
    }

    private suspend fun evaluatePair(symbol: String, tf: ChartTimeframe): TelemetrySnapshot? {
        val candles = runCatching { api.fetchKlines(symbol, tf, limit = 100) }.getOrDefault(emptyList())
        if (candles.isEmpty()) return null

        val (prem, topTrader, globalLs, oiSamples, ticker24h) = coroutineScope {
            val premDef = async(Dispatchers.IO) { runCatching { api.fetchPremiumIndex(symbol) }.getOrNull() }
            val topDef = async(Dispatchers.IO) { runCatching { api.fetchTopTraderPositionRatio(symbol, tf, limit = 30) }.getOrDefault(emptyList()) }
            val glsDef = async(Dispatchers.IO) { runCatching { api.fetchGlobalLongShortRatio(symbol, tf, limit = 30) }.getOrDefault(emptyList()) }
            val oiDef = async(Dispatchers.IO) { runCatching { api.fetchOpenInterestHist(symbol, tf, limit = 60) }.getOrDefault(emptyList()) }
            val t24Def = async(Dispatchers.IO) { runCatching { api.fetchTicker24h(symbol) }.getOrNull() }
            Quint(premDef.await(), topDef.await(), glsDef.await(), oiDef.await(), t24Def.await())
        }

        val (engineKlines, hasTaker) = LocalTelemetryEvaluator.toEngineKlines(candles)
        // Pin closed-bar observation price to the latest CLOSED candle so repeated 30s polls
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
