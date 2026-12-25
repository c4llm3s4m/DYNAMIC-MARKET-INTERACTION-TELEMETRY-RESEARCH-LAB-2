package com.siam.dmiatrl2.core.chart

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

enum class LiveStreamState(val label: String) {
    IDLE("Idle"),
    CONNECTING("Connecting"),
    LIVE("Live"),
    RECONNECTING("Reconnecting"),
    OFFLINE("Offline")
}

data class ParsedKlineFrame(
    val candle: OhlcvCandle,
    val eventTimeMs: Long?,
    val symbol: String? = null,
    val interval: String? = null
)

data class LiveWindowUpsertResult(
    val window: MergedCandleWindow,
    val changed: Boolean,
    val barAppended: Boolean
)

/**
 * Pure-Kotlin Binance Futures `@kline_{interval}` parser, upsert helper, backoff math,
 * and countdown formatter. Zero Android imports for deterministic JVM unit testing.
 */
object BinanceKlineWsParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    const val BASE_BACKOFF_MS = 1_000L
    const val MAX_BACKOFF_MS = 30_000L
    const val JITTER_FRACTION = 0.20

    /**
     * Parses a Binance USD-M Futures kline WebSocket JSON frame including server event time `E`.
     * Supports both `/market/ws/{symbol}@kline_{tf}` (direct payload) and
     * `/market/stream?streams=...` (combined `{"stream":...,"data":{...}}` envelope).
     */
    fun parseKlineFrame(rawJson: String): ParsedKlineFrame? {
        val outer = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
        val root = runCatching { outer["data"]?.jsonObject }.getOrNull() ?: outer
        val eventTimeMs = root["E"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }
        val k = runCatching { root["k"]?.jsonObject }.getOrNull() ?: return null

        val openTime = k["t"]?.jsonPrimitive?.longOrNull ?: return null
        val closeTime = k["T"]?.jsonPrimitive?.longOrNull ?: return null
        val open = k["o"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return null
        val high = k["h"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return null
        val low = k["l"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return null
        val close = k["c"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return null
        val volume = k["v"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return null
        val isClosed = k["x"]?.jsonPrimitive?.booleanOrNull ?: return null

        val takerBuyBase = k["V"]?.jsonPrimitive?.content?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0.0 }
        val symbol = (k["s"] ?: root["s"])?.jsonPrimitive?.content?.trim()?.uppercase(Locale.US)
            ?.takeIf { it.isNotEmpty() }
        val interval = k["i"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }

        val candle = OhlcvCandle(
            openTimeMs = openTime,
            closeTimeMs = closeTime,
            open = open,
            high = high,
            low = low,
            close = close,
            volume = volume,
            isClosed = isClosed,
            takerBuyBaseVolume = takerBuyBase
        )
        return if (candle.isValid()) ParsedKlineFrame(candle, eventTimeMs, symbol, interval) else null
    }

    /** Parses a Binance USD-M Futures kline WebSocket JSON frame into an [OhlcvCandle]. */
    fun parseKlineEvent(rawJson: String): OhlcvCandle? = parseKlineFrame(rawJson)?.candle

    /**
     * Computes exchange-minus-local clock offset (clamped sensibly to ±10 min to guard against
     * bogus timestamps) so the bar countdown tracks Binance server time accurately.
     */
    fun computeServerTimeOffsetMs(eventTimeMs: Long?, localReceivedMs: Long): Long? {
        if (eventTimeMs == null || eventTimeMs <= 0L) return null
        val diff = eventTimeMs - localReceivedMs
        return diff.takeIf { it in -600_000L..600_000L }
    }

    /**
     * Allocation-light O(1)-tail upsert directly on [MergedCandleWindow] (zero `sortedMapOf`
     * churn per live tick).
     * - Stale older `openTimeMs`, closed->forming downgrades, and identical ticks return `changed = false`.
     * - Forming ticks update ONLY `formingCandle` without copying `closedCandles`.
     * - Strictly newer bars finalize the prior forming bar and set `barAppended = true`.
     */
    fun upsertLiveWindow(window: MergedCandleWindow, incoming: OhlcvCandle): LiveWindowUpsertResult {
        if (!incoming.isValid()) return LiveWindowUpsertResult(window, changed = false, barAppended = false)
        val last = window.formingCandle ?: window.closedCandles.lastOrNull()
            ?: return LiveWindowUpsertResult(
                window = if (incoming.isClosed) {
                    window.copy(closedCandles = listOf(incoming), formingCandle = null)
                } else {
                    window.copy(closedCandles = emptyList(), formingCandle = incoming)
                },
                changed = true,
                barAppended = true
            )

        return when {
            incoming.openTimeMs < last.openTimeMs -> {
                LiveWindowUpsertResult(window, changed = false, barAppended = false)
            }
            incoming.openTimeMs == last.openTimeMs -> {
                if (last.isClosed && !incoming.isClosed) {
                    return LiveWindowUpsertResult(window, changed = false, barAppended = false)
                }
                if (last == incoming) {
                    return LiveWindowUpsertResult(window, changed = false, barAppended = false)
                }
                if (incoming.isClosed) {
                    val nextClosed = if (window.formingCandle != null) {
                        window.closedCandles + incoming
                    } else {
                        window.closedCandles.dropLast(1) + incoming
                    }
                    LiveWindowUpsertResult(
                        window = window.copy(closedCandles = nextClosed, formingCandle = null),
                        changed = true,
                        barAppended = false
                    )
                } else {
                    // Forming tick on active bar: zero copy of closedCandles!
                    LiveWindowUpsertResult(
                        window = window.copy(formingCandle = incoming),
                        changed = true,
                        barAppended = false
                    )
                }
            }
            else -> {
                // Strictly newer bar opened: finalize prior forming bar into closedCandles
                val baseClosed = if (window.formingCandle != null) {
                    window.closedCandles + window.formingCandle.copy(isClosed = true)
                } else {
                    window.closedCandles
                }
                val nextWindow = if (incoming.isClosed) {
                    window.copy(closedCandles = baseClosed + incoming, formingCandle = null)
                } else {
                    window.copy(closedCandles = baseClosed, formingCandle = incoming)
                }
                LiveWindowUpsertResult(window = nextWindow, changed = true, barAppended = true)
            }
        }
    }

    /**
     * Strict trailing-bar upsert semantics:
     * - Same `openTimeMs`: updates trailing bar (never downgrades closed -> forming).
     * - Strictly newer `openTimeMs`: promotes previous trailing bar to closed and appends.
     * - Strictly older `openTimeMs`: ignores stale out-of-order tick.
     */
    fun upsertLiveCandle(existing: List<OhlcvCandle>, incoming: OhlcvCandle): List<OhlcvCandle> {
        if (!incoming.isValid()) return existing
        if (existing.isEmpty()) return listOf(incoming)
        val last = existing.last()
        return when {
            incoming.openTimeMs == last.openTimeMs -> {
                if (last.isClosed && !incoming.isClosed) existing
                else existing.dropLast(1) + incoming
            }
            incoming.openTimeMs > last.openTimeMs -> {
                val finalizedPrev = if (!last.isClosed) last.copy(isClosed = true) else last
                existing.dropLast(1) + finalizedPrev + incoming
            }
            else -> existing // ignore stale out-of-order tick
        }
    }

    /**
     * Exponential backoff: 1s base up to 30s max with ±20% jitter.
     * @param randomFactor value in `[0.0, 1.0]` mapped to `[-20%, +20%]`.
     */
    fun computeBackoffDelayMs(attempt: Int, randomFactor: Double = Random.nextDouble()): Long {
        val safeAttempt = attempt.coerceAtLeast(1)
        val exp = (BASE_BACKOFF_MS.toDouble() * 2.0.pow((safeAttempt - 1).coerceAtMost(6))).toLong()
        val capped = min(exp, MAX_BACKOFF_MS)
        val r = randomFactor.coerceIn(0.0, 1.0)
        val jitterMultiplier = 1.0 + ((r * 2.0 - 1.0) * JITTER_FRACTION)
        return (capped * jitterMultiplier).toLong().coerceAtLeast(500L)
    }

    /** Formats remaining time until bar close as `mm:ss` or `hh:mm:ss`. */
    fun formatCountdown(remainingMs: Long): String {
        val totalSec = (remainingMs.coerceAtLeast(0L) / 1_000L)
        val hours = totalSec / 3_600L
        val mins = (totalSec % 3_600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    /**
     * Official post-April-2026 Binance USD-M Futures routed market data endpoint.
     * Legacy unrouted `/ws/...` silently stopped pushing kline frames on 2026-04-23.
     */
    fun streamName(symbol: String, timeframe: ChartTimeframe): String =
        "${symbol.trim().lowercase(Locale.US)}@kline_${timeframe.apiValue}"

    fun streamUrl(symbol: String, timeframe: ChartTimeframe): String =
        "wss://fstream.binance.com/market/stream?streams=${streamName(symbol, timeframe)}"

    fun subscribeMessage(stream: String, id: Long): String =
        """{"method":"SUBSCRIBE","params":["$stream"],"id":$id}"""

    fun unsubscribeMessage(stream: String, id: Long): String =
        """{"method":"UNSUBSCRIBE","params":["$stream"],"id":$id}"""

    /**
     * Rejects stale in-flight frames from a previously subscribed symbol/timeframe
     * during dynamic `UNSUBSCRIBE` -> `SUBSCRIBE` swaps on the shared socket.
     */
    fun matchesTarget(frame: ParsedKlineFrame, symbol: String, timeframe: ChartTimeframe): Boolean {
        val symOk = frame.symbol == null || frame.symbol.equals(symbol.trim(), ignoreCase = true)
        val tfOk = frame.interval == null || frame.interval.equals(timeframe.apiValue, ignoreCase = false)
        return symOk && tfOk
    }

    /**
     * Prefers IPv4 records ahead of IPv6/NAT64 addresses (avoiding 64:ff9b:: stalls)
     * and rotates the starting IPv4 entry on each attempt so reconnects spread across
     * Binance edge nodes instead of repeatedly retrying a degraded IP.
     */
    internal fun preferIpv4AndRotate(addresses: List<InetAddress>, attempt: Int): List<InetAddress> {
        val v4 = addresses.filterIsInstance<Inet4Address>()
        val v6 = addresses.filterNot { it is Inet4Address }
        val rotatedV4 = if (v4.size <= 1) {
            v4
        } else {
            val shift = ((attempt % v4.size) + v4.size) % v4.size
            v4.drop(shift) + v4.take(shift)
        }
        return rotatedV4 + v6
    }
}

/**
 * Lifecycle-aware OkHttp WebSocket manager for Binance USD-M Futures live kline streams.
 *
 * Reliability invariants:
 * - Every callback guards against stale socket instances (`ws !== activeSocket`) and `IDLE` state.
 * - `attemptCount` resets to `0` ONLY after receiving a valid parsed kline tick (or server ACK).
 * - 5-second watchdog forces reconnect if no tick arrives for >30s or uptime approaches 23h 50m.
 * - Clean pause/disconnect on background and reconnect + REST gap-fill signal on resume.
 */
class BinanceKlineWebSocketManager(
    private val scope: CoroutineScope,
    private val onStateChanged: (LiveStreamState) -> Unit,
    private val onKlineUpdate: (symbol: String, timeframe: ChartTimeframe, candle: OhlcvCandle) -> Unit,
    private val onGapFillNeeded: (symbol: String, timeframe: ChartTimeframe) -> Unit = { _, _ -> },
    private val onServerTimeOffset: (Long) -> Unit = {},
    private val onLog: (String) -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val client: OkHttpClient = defaultOkHttpClient()
) {
    @Volatile
    private var activeSocket: WebSocket? = null
    @Volatile
    private var activeSymbol: String? = null
    @Volatile
    private var activeTimeframe: ChartTimeframe? = null
    @Volatile
    private var subscribedStreamName: String? = null
    @Volatile
    private var currentState: LiveStreamState = LiveStreamState.IDLE
    @Volatile
    private var hasOpenedCurrentSocket: Boolean = false

    private val isStopped = AtomicBoolean(true)
    private val attemptCount = AtomicInteger(0)
    private val rpcIdCounter = AtomicLong(1L)
    private val connectedAtMs = AtomicLong(0L)
    private val lastTickAtMs = AtomicLong(0L)

    private var reconnectJob: Job? = null
    private var watchdogJob: Job? = null
    private var hasEverPausedAfterSubscribe = false

    fun streamState(): LiveStreamState = currentState

    /**
     * Switches the active `(symbol, timeframe)` kline stream.
     * When the persistent socket is already open, swaps subscriptions in-place via
     * `UNSUBSCRIBE` + `SUBSCRIBE` without tearing down TCP/TLS or reconnecting.
     * If a handshake is already in flight, retargets it and swaps immediately in `onOpen`.
     */
    @Synchronized
    fun subscribe(symbol: String, timeframe: ChartTimeframe) {
        val cleanSym = symbol.trim().uppercase(Locale.US)
        val newStream = BinanceKlineWsParser.streamName(cleanSym, timeframe)
        if (!isStopped.get() && activeSymbol == cleanSym && activeTimeframe == timeframe && activeSocket != null) {
            return
        }
        val prevStream = subscribedStreamName
        activeSymbol = cleanSym
        activeTimeframe = timeframe
        isStopped.set(false)
        hasEverPausedAfterSubscribe = false
        reconnectJob?.cancel()

        val ws = activeSocket
        if (ws != null && hasOpenedCurrentSocket) {
            // Fast path: reuse live persistent connection with zero reconnect!
            val swapped = swapStreamOnSocket(ws, prevStream, newStream)
            if (swapped) {
                attemptCount.set(0)
                lastTickAtMs.set(clockMs())
                ensureWatchdogRunning()
                return
            }
            // Send buffer closed/broken -> fall through to fresh connection
            closeActiveSocketSilently()
        } else if (ws != null && !hasOpenedCurrentSocket) {
            // Handshake already in flight; onOpen will swap from initialStream -> active target
            onLog("RETARGET pending socket $prevStream -> $newStream")
            ensureWatchdogRunning()
            return
        }

        attemptCount.set(0)
        emitState(LiveStreamState.CONNECTING)
        connectInternal(cleanSym, timeframe)
        ensureWatchdogRunning()
    }

    private fun swapStreamOnSocket(ws: WebSocket, oldStream: String?, newStream: String): Boolean {
        if (oldStream == newStream) return true
        var ok = true
        if (!oldStream.isNullOrEmpty()) {
            val unsub = BinanceKlineWsParser.unsubscribeMessage(oldStream, rpcIdCounter.getAndIncrement())
            ok = ws.send(unsub)
        }
        if (ok) {
            val sub = BinanceKlineWsParser.subscribeMessage(newStream, rpcIdCounter.getAndIncrement())
            ok = ws.send(sub)
        }
        if (ok) {
            subscribedStreamName = newStream
            onLog("SWAP ${oldStream ?: "none"} -> $newStream")
        }
        return ok
    }

    /** Clean foreground-exit pause; cancels watchdog and reconnect without resetting target market. */
    @Synchronized
    fun pause() {
        if (isStopped.get()) return
        isStopped.set(true)
        hasEverPausedAfterSubscribe = activeSymbol != null && activeTimeframe != null
        reconnectJob?.cancel()
        watchdogJob?.cancel()
        closeActiveSocketSilently()
        emitState(LiveStreamState.IDLE)
    }

    /** Resumes the previously subscribed stream and triggers an immediate REST gap-fill. */
    @Synchronized
    fun resume() {
        val sym = activeSymbol ?: return
        val tf = activeTimeframe ?: return
        if (!isStopped.get() && activeSocket != null) return
        val needGapFill = hasEverPausedAfterSubscribe
        hasEverPausedAfterSubscribe = false
        isStopped.set(false)
        attemptCount.set(0)
        emitState(LiveStreamState.CONNECTING)
        if (needGapFill) {
            onGapFillNeeded(sym, tf)
        }
        connectInternal(sym, tf)
        ensureWatchdogRunning()
    }

    @Synchronized
    fun shutdown() {
        isStopped.set(true)
        reconnectJob?.cancel()
        watchdogJob?.cancel()
        closeActiveSocketSilently()
        activeSymbol = null
        activeTimeframe = null
        emitState(LiveStreamState.IDLE)
    }

    /** Exposed for deterministic JVM verification of the stale-socket callback guard. */
    @Synchronized
    internal fun isCallbackValid(socketRef: Any?): Boolean =
        !isStopped.get() && socketRef !== null && socketRef === activeSocket

    @Synchronized
    private fun connectInternal(symbol: String, timeframe: ChartTimeframe) {
        val initialStream = BinanceKlineWsParser.streamName(symbol, timeframe)
        val url = BinanceKlineWsParser.streamUrl(symbol, timeframe)
        val req = Request.Builder().url(url).build()
        val now = clockMs()
        hasOpenedCurrentSocket = false
        subscribedStreamName = initialStream
        connectedAtMs.set(now)
        lastTickAtMs.set(now)
        onLog("CONNECT $url")

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCallbackValid(webSocket)) {
                    webSocket.cancel()
                    return
                }
                val targetSym: String?
                val targetTf: ChartTimeframe?
                synchronized(this@BinanceKlineWebSocketManager) {
                    if (!isCallbackValid(webSocket)) {
                        webSocket.cancel()
                        return
                    }
                    hasOpenedCurrentSocket = true
                    connectedAtMs.set(clockMs())
                    lastTickAtMs.set(clockMs())
                    targetSym = activeSymbol
                    targetTf = activeTimeframe
                    onLog("OPEN $url (HTTP ${response.code})")
                    // If user switched TF/symbol while connecting, swap immediately without reconnecting
                    if (targetSym != null && targetTf != null) {
                        val desired = BinanceKlineWsParser.streamName(targetSym, targetTf)
                        if (desired != initialStream) {
                            swapStreamOnSocket(webSocket, initialStream, desired)
                        }
                    }
                }
                // Stay CONNECTING until the first valid kline frame arrives so a silent socket never shows Live
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCallbackValid(webSocket)) return
                val parsed = BinanceKlineWsParser.parseKlineFrame(text)
                if (parsed != null) {
                    val curSym = activeSymbol ?: return
                    val curTf = activeTimeframe ?: return
                    if (!BinanceKlineWsParser.matchesTarget(parsed, curSym, curTf)) {
                        // Drop trailing in-flight frame from previous stream during in-place UNSUBSCRIBE/SUBSCRIBE
                        return
                    }
                    val now = clockMs()
                    hasOpenedCurrentSocket = true
                    attemptCount.set(0)
                    lastTickAtMs.set(now)
                    BinanceKlineWsParser.computeServerTimeOffsetMs(parsed.eventTimeMs, now)
                        ?.let(onServerTimeOffset)
                    if (currentState != LiveStreamState.LIVE) {
                        emitState(LiveStreamState.LIVE)
                    }
                    onKlineUpdate(curSym, curTf, parsed.candle)
                } else if (text.contains("\"result\":null")) {
                    // Valid server ACK resets backoff counter
                    attemptCount.set(0)
                } else {
                    onLog("UNPARSED ${activeSymbol ?: ""} ${activeTimeframe?.apiValue ?: ""}: ${text.take(120)}")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCallbackValid(webSocket)) return
                onLog("CLOSING ${activeSymbol ?: ""} ${activeTimeframe?.apiValue ?: ""} code=$code reason=$reason")
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCallbackValid(webSocket)) return
                val sym = activeSymbol ?: return
                val tf = activeTimeframe ?: return
                onLog("CLOSED $sym ${tf.apiValue} code=$code reason=$reason")
                scheduleReconnect(sym, tf)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!isCallbackValid(webSocket)) return
                val sym = activeSymbol ?: return
                val tf = activeTimeframe ?: return
                onLog("FAIL $sym ${tf.apiValue} code=${response?.code} err=${t.javaClass.simpleName}: ${t.message}")
                scheduleReconnect(sym, tf)
            }
        }
        activeSocket = client.newWebSocket(req, listener)
    }

    @Synchronized
    private fun scheduleReconnect(symbol: String, timeframe: ChartTimeframe) {
        if (isStopped.get()) return
        val curSym = activeSymbol ?: return
        val curTf = activeTimeframe ?: return
        if (curSym != symbol || curTf != timeframe) return
        closeActiveSocketSilently()
        val nextAttempt = attemptCount.incrementAndGet()
        val waitMs = BinanceKlineWsParser.computeBackoffDelayMs(nextAttempt)
        onLog("RECONNECT $curSym ${curTf.apiValue} attempt=$nextAttempt wait=${waitMs}ms silent=${clockMs() - lastTickAtMs.get()}ms")
        emitState(if (nextAttempt >= 4) LiveStreamState.OFFLINE else LiveStreamState.RECONNECTING)
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            delay(waitMs)
            val retrySym = activeSymbol ?: return@launch
            val retryTf = activeTimeframe ?: return@launch
            if (isStopped.get()) return@launch
            onGapFillNeeded(retrySym, retryTf)
            connectInternal(retrySym, retryTf)
        }
    }

    private fun ensureWatchdogRunning() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch(Dispatchers.IO) {
            while (isActive && !isStopped.get()) {
                delay(WATCHDOG_INTERVAL_MS)
                if (isStopped.get()) break
                val sym = activeSymbol ?: continue
                val tf = activeTimeframe ?: continue
                val now = clockMs()
                val silentMs = now - lastTickAtMs.get()
                val uptimeMs = now - connectedAtMs.get()
                val timeoutMs = if (hasOpenedCurrentSocket) STALE_TICK_TIMEOUT_MS else HANDSHAKE_TIMEOUT_MS
                if (activeSocket != null && (silentMs > timeoutMs || uptimeMs >= MAX_SESSION_UPTIME_MS)) {
                    scheduleReconnect(sym, tf)
                }
            }
        }
    }

    private fun closeActiveSocketSilently() {
        val old = activeSocket
        activeSocket = null
        hasOpenedCurrentSocket = false
        subscribedStreamName = null
        // Cancel immediately so a stalled HTTP 101 handshake never lingers and competes on reconnect
        runCatching { old?.cancel() }
    }

    private fun emitState(next: LiveStreamState) {
        currentState = next
        onStateChanged(next)
    }

    companion object {
        const val WATCHDOG_INTERVAL_MS = 2_000L
        const val HANDSHAKE_TIMEOUT_MS = 6_000L
        const val STALE_TICK_TIMEOUT_MS = 30_000L
        const val MAX_SESSION_UPTIME_MS = (23L * 60L + 50L) * 60_000L // 23h 50m (before Binance 24h drop)

        private val dnsRotation = AtomicInteger(0)

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            // Force HTTP/1.1: OkHttp WebSocket upgrade requires HTTP/1.1 and avoids HTTP/2 stalls
            .protocols(listOf(Protocol.HTTP_1_1))
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val addrs = Dns.SYSTEM.lookup(hostname)
                    return BinanceKlineWsParser.preferIpv4AndRotate(addrs, dnsRotation.getAndIncrement())
                }
            })
            .pingInterval(20, TimeUnit.SECONDS)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // required for long-lived WebSocket
            .build()
    }
}
