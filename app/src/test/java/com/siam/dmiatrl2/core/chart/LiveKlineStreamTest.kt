package com.siam.dmiatrl2.core.chart

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic JVM tests for Stage 5 live Binance Futures WebSocket kline streaming:
 * - JSON frame parsing (forming x=false vs closed x=true, takerBuyBaseVolume "V", non-finite rejection)
 * - Upsert semantics (same openTimeMs updates, newer appends & closes prior, older stale ignored)
 * - Backoff bounds (1s..30s ±20% jitter) & countdown formatting
 * - Stale-socket / IDLE callback guard
 */
class LiveKlineStreamTest {

    private fun frame(
        openTime: Long = 1_735_200_000_000L,
        closeTime: Long = 1_735_200_059_999L,
        o: String = "50000.0",
        h: String = "50120.5",
        l: String = "49980.0",
        c: String = "50100.0",
        v: String = "125.4",
        takerBuyV: String? = "72.8",
        closed: Boolean = false
    ): String {
        val vField = if (takerBuyV != null) ""","V":"$takerBuyV"""" else ""
        return """{"e":"kline","E":1735200030000,"s":"BTCUSDT","k":{"t":$openTime,"T":$closeTime,"s":"BTCUSDT","i":"1m","o":"$o","c":"$c","h":"$h","l":"$l","v":"$v","x":$closed$vField}}"""
    }

    @Test
    fun parseKlineEvent_handlesFormingClosedMissingTakerBuyAndNonFinite() {
        val forming = BinanceKlineWsParser.parseKlineEvent(frame(closed = false, takerBuyV = "72.8"))
        assertNotNull(forming)
        assertFalse(forming!!.isClosed)
        assertEquals(50100.0, forming.close, 1e-6)
        assertEquals(72.8, forming.takerBuyBaseVolume!!, 1e-6)

        val closed = BinanceKlineWsParser.parseKlineEvent(frame(closed = true, takerBuyV = null))
        assertNotNull(closed)
        assertTrue(closed!!.isClosed)
        assertNull("Missing V must stay null, never 0.0", closed.takerBuyBaseVolume)

        // Non-finite, negative volume, invalid JSON must be rejected safely
        assertNull(BinanceKlineWsParser.parseKlineEvent(frame(c = "NaN")))
        assertNull(BinanceKlineWsParser.parseKlineEvent(frame(h = "Infinity")))
        assertNull(BinanceKlineWsParser.parseKlineEvent(frame(v = "-10.0")))
        assertNull(BinanceKlineWsParser.parseKlineEvent("""{"result":null,"id":1}"""))
        assertNull(BinanceKlineWsParser.parseKlineEvent("not-json"))
    }

    @Test
    fun upsertLiveCandle_updatesTrailing_appendsNew_ignoresStaleAndNeverDowngradesClosed() {
        val b1Open = 1_735_200_000_000L
        val b2Open = 1_735_200_060_000L
        val b1Forming = OhlcvCandle(b1Open, b1Open + 59_999L, 100.0, 102.0, 99.0, 101.0, 10.0, isClosed = false, takerBuyBaseVolume = 6.0)
        val b1Tick = b1Forming.copy(high = 104.0, close = 103.5, volume = 15.0, takerBuyBaseVolume = 9.5)
        val b1Closed = b1Tick.copy(close = 103.0, isClosed = true)
        val b2Forming = OhlcvCandle(b2Open, b2Open + 59_999L, 103.0, 105.0, 102.5, 104.0, 5.0, isClosed = false)
        val staleOld = OhlcvCandle(b1Open - 60_000L, b1Open - 1L, 95.0, 96.0, 94.0, 95.5, 8.0, isClosed = true)

        var list = BinanceKlineWsParser.upsertLiveCandle(emptyList(), b1Forming)
        assertEquals(1, list.size)

        // Same openTimeMs updates trailing bar in place
        list = BinanceKlineWsParser.upsertLiveCandle(list, b1Tick)
        assertEquals(1, list.size)
        assertEquals(104.0, list[0].high, 1e-6)
        assertEquals(9.5, list[0].takerBuyBaseVolume!!, 1e-6)

        // Closing bar finalizes it
        list = BinanceKlineWsParser.upsertLiveCandle(list, b1Closed)
        assertTrue(list[0].isClosed)

        // Forming tick for an already-closed bar must NOT downgrade it
        val noDowngrade = BinanceKlineWsParser.upsertLiveCandle(list, b1Forming)
        assertTrue(noDowngrade[0].isClosed)
        assertEquals(103.0, noDowngrade[0].close, 1e-6)

        // Stale older openTimeMs ignored
        assertEquals(1, BinanceKlineWsParser.upsertLiveCandle(list, staleOld).size)

        // Strictly newer openTimeMs appends without duplicating
        list = BinanceKlineWsParser.upsertLiveCandle(list, b2Forming)
        assertEquals(2, list.size)
        assertEquals(b2Open, list.last().openTimeMs)
        assertFalse(list.last().isClosed)
    }

    @Test
    fun backoffBoundsAndCountdownFormatting() {
        // Attempt 1: 1s ±20% -> [800ms, 1200ms]
        assertEquals(800L, BinanceKlineWsParser.computeBackoffDelayMs(1, randomFactor = 0.0))
        assertEquals(1_000L, BinanceKlineWsParser.computeBackoffDelayMs(1, randomFactor = 0.5))
        assertEquals(1_200L, BinanceKlineWsParser.computeBackoffDelayMs(1, randomFactor = 1.0))

        // High attempt capped at 30s ±20% -> [24000ms, 36000ms]
        assertEquals(24_000L, BinanceKlineWsParser.computeBackoffDelayMs(10, randomFactor = 0.0))
        assertEquals(30_000L, BinanceKlineWsParser.computeBackoffDelayMs(10, randomFactor = 0.5))
        assertEquals(36_000L, BinanceKlineWsParser.computeBackoffDelayMs(10, randomFactor = 1.0))

        assertEquals("00:00", BinanceKlineWsParser.formatCountdown(-500L))
        assertEquals("00:45", BinanceKlineWsParser.formatCountdown(45_000L))
        assertEquals("04:59", BinanceKlineWsParser.formatCountdown(299_000L))
        assertEquals("01:05:09", BinanceKlineWsParser.formatCountdown(3_909_000L))
        assertEquals(
            "wss://fstream.binance.com/market/stream?streams=btcusdt@kline_1m",
            BinanceKlineWsParser.streamUrl("BTCUSDT", ChartTimeframe.M1)
        )
        // Verify combined /market/stream envelope unwrapping
        val combined = """{"stream":"btcusdt@kline_1m","data":${frame(closed = false, takerBuyV = "55.5")}}"""
        val parsedCombined = BinanceKlineWsParser.parseKlineFrame(combined)
        assertNotNull(parsedCombined)
        assertEquals(55.5, parsedCombined!!.candle.takerBuyBaseVolume!!, 1e-6)
        assertEquals(1_735_200_030_000L, parsedCombined.eventTimeMs)
    }

    @Test
    fun staleSocketGuard_rejectsNullAndIdleCallbacks() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val manager = BinanceKlineWebSocketManager(
                scope = scope,
                onStateChanged = {},
                onKlineUpdate = { _, _, _ -> }
            )
            assertEquals(LiveStreamState.IDLE, manager.streamState())
            assertFalse("Null socket must never be accepted", manager.isCallbackValid(null))
            assertFalse("Arbitrary stale socket must be rejected while IDLE", manager.isCallbackValid(Any()))
            manager.pause()
            assertFalse(manager.isCallbackValid(Any()))
            assertEquals(LiveStreamState.IDLE, manager.streamState())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun parseKlineFrame_extractsServerEventTimeAndClampsOffset() {
        val parsed = BinanceKlineWsParser.parseKlineFrame(frame(closed = false))
        assertNotNull(parsed)
        assertEquals(1_735_200_030_000L, parsed!!.eventTimeMs)
        assertEquals(2_000L, BinanceKlineWsParser.computeServerTimeOffsetMs(1_735_200_030_000L, 1_735_200_028_000L))
        assertEquals(-1_500L, BinanceKlineWsParser.computeServerTimeOffsetMs(1_735_200_030_000L, 1_735_200_031_500L))
        // Bogus skew > 10 minutes must be rejected cleanly
        assertNull(BinanceKlineWsParser.computeServerTimeOffsetMs(1_735_200_030_000L, 1_735_202_000_000L))
        assertNull(BinanceKlineWsParser.computeServerTimeOffsetMs(null, 1_735_200_030_000L))
    }

    @Test
    fun preferIpv4AndRotate_sortsV4FirstAndRotatesAcrossAttempts() {
        val v6a = java.net.InetAddress.getByName("64:ff9b::39b6:7723")
        val v6b = java.net.InetAddress.getByName("64:ff9b::34c4:5edb")
        val v4a = java.net.InetAddress.getByName("54.250.105.133")
        val v4b = java.net.InetAddress.getByName("13.158.195.11")
        val v4c = java.net.InetAddress.getByName("43.206.170.58")
        val mixed = listOf(v6a, v6b, v4a, v4b, v4c)

        val r0 = BinanceKlineWsParser.preferIpv4AndRotate(mixed, 0)
        assertEquals(listOf(v4a, v4b, v4c, v6a, v6b), r0)

        val r1 = BinanceKlineWsParser.preferIpv4AndRotate(mixed, 1)
        assertEquals(listOf(v4b, v4c, v4a, v6a, v6b), r1)

        val r3 = BinanceKlineWsParser.preferIpv4AndRotate(mixed, 3)
        assertEquals(listOf(v4a, v4b, v4c, v6a, v6b), r3)

        // IPv6-only fallback stays intact
        assertEquals(listOf(v6a, v6b), BinanceKlineWsParser.preferIpv4AndRotate(listOf(v6a, v6b), 2))
        assertEquals(6_000L, BinanceKlineWebSocketManager.HANDSHAKE_TIMEOUT_MS)
        assertEquals(30_000L, BinanceKlineWebSocketManager.STALE_TICK_TIMEOUT_MS)
    }

    @Test
    fun streamMultiplexHelpers_formatPayloadsAndFilterStaleFrames() {
        assertEquals("btcusdt@kline_5m", BinanceKlineWsParser.streamName(" BTCUSDT ", ChartTimeframe.M5))
        assertEquals(
            """{"method":"UNSUBSCRIBE","params":["btcusdt@kline_15m"],"id":1}""",
            BinanceKlineWsParser.unsubscribeMessage("btcusdt@kline_15m", 1L)
        )
        assertEquals(
            """{"method":"SUBSCRIBE","params":["btcusdt@kline_5m"],"id":2}""",
            BinanceKlineWsParser.subscribeMessage("btcusdt@kline_5m", 2L)
        )

        val parsed = BinanceKlineWsParser.parseKlineFrame(frame(closed = false))!!
        assertTrue(BinanceKlineWsParser.matchesTarget(parsed, "BTCUSDT", ChartTimeframe.M1))
        assertFalse(BinanceKlineWsParser.matchesTarget(parsed, "BTCUSDT", ChartTimeframe.M5))
        assertFalse(BinanceKlineWsParser.matchesTarget(parsed, "ETHUSDT", ChartTimeframe.M1))
    }

    @Test
    fun upsertLiveWindow_shortCircuitsStaleDuplicates_andReusesClosedListOnFormingTicks() {
        val b1Open = 1_735_200_000_000L
        val b2Open = 1_735_200_060_000L
        val b3Open = 1_735_200_120_000L
        val closed1 = OhlcvCandle(b1Open, b1Open + 59_999L, 100.0, 101.0, 99.0, 100.5, 10.0, isClosed = true)
        val forming2 = OhlcvCandle(b2Open, b2Open + 59_999L, 100.5, 102.0, 100.0, 101.5, 8.0, isClosed = false)
        val forming2Tick = forming2.copy(high = 103.0, close = 102.5, volume = 12.0)
        val closed2 = forming2Tick.copy(isClosed = true)
        val forming3 = OhlcvCandle(b3Open, b3Open + 59_999L, 102.5, 103.5, 102.0, 103.0, 3.0, isClosed = false)
        val staleOld = closed1.copy(openTimeMs = b1Open - 60_000L, closeTimeMs = b1Open - 1L)

        val initial = MergedCandleWindow(closedCandles = listOf(closed1), formingCandle = forming2)

        // Forming tick updates formingCandle while keeping the exact same closedCandles list instance
        val tickRes = BinanceKlineWsParser.upsertLiveWindow(initial, forming2Tick)
        assertTrue(tickRes.changed)
        assertFalse(tickRes.barAppended)
        assertTrue("closedCandles must not be copied on forming ticks", tickRes.window.closedCandles === initial.closedCandles)
        assertEquals(102.5, tickRes.window.formingCandle!!.close, 1e-6)

        // Identical duplicate tick must short-circuit with changed = false
        val dupRes = BinanceKlineWsParser.upsertLiveWindow(tickRes.window, forming2Tick)
        assertFalse(dupRes.changed)
        assertFalse(dupRes.barAppended)

        // Stale older tick must short-circuit with changed = false
        val staleRes = BinanceKlineWsParser.upsertLiveWindow(tickRes.window, staleOld)
        assertFalse(staleRes.changed)

        // Closing bar moves it to closedCandles and clears formingCandle
        val closeRes = BinanceKlineWsParser.upsertLiveWindow(tickRes.window, closed2)
        assertTrue(closeRes.changed)
        assertFalse(closeRes.barAppended)
        assertEquals(2, closeRes.window.closedCandles.size)
        assertNull(closeRes.window.formingCandle)

        // Downgrading closed bar back to forming must be rejected
        val downgradeRes = BinanceKlineWsParser.upsertLiveWindow(closeRes.window, forming2Tick)
        assertFalse(downgradeRes.changed)

        // Opening new bar sets barAppended = true (triggers indicator recompute!)
        val newBarRes = BinanceKlineWsParser.upsertLiveWindow(tickRes.window, forming3)
        assertTrue(newBarRes.changed)
        assertTrue(newBarRes.barAppended)
        assertEquals(2, newBarRes.window.closedCandles.size)
        assertTrue(newBarRes.window.closedCandles.last().isClosed)
        assertEquals(b3Open, newBarRes.window.formingCandle!!.openTimeMs)
    }
}
