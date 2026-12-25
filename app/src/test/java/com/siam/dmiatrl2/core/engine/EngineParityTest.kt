package com.siam.dmiatrl2.core.engine

import com.siam.dmiatrl2.core.chart.BinanceParsers
import com.siam.dmiatrl2.core.chart.BinanceRateLimiter
import com.siam.dmiatrl2.core.chart.RateLimitMode
import com.siam.dmiatrl2.core.rules.TelemetryFieldCatalog
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshotRowDto
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic JVM parity tests for DMIATRL2's ported pure-Kotlin V5 engines (`core.engine`),
 * `LocalTelemetryEvaluator` provenance/sanitization contracts, `BinanceParsers`, and `BinanceRateLimiter`.
 */
class EngineParityTest {

    private val baseTimeMs = 1_735_000_000_000L
    private val tfMs = 300_000L // 5m

    private fun buildBullishKlines(count: Int = 55, startPrice: Double = 100.0): List<EngineKline> {
        val out = ArrayList<EngineKline>(count)
        var price = startPrice
        for (i in 0 until count) {
            val open = price
            val close = open * 1.006
            val high = close * 1.004
            val low = open * 0.996
            val vol = if (i == count - 1) 2_200.0 else 1_000.0 + (i % 5) * 20.0
            val takerBuy = vol * 0.68
            val openTime = baseTimeMs + i * tfMs
            out.add(
                EngineKline(
                    openTimeMs = openTime,
                    closeTimeMs = openTime + tfMs - 1L,
                    open = open,
                    high = high,
                    low = low,
                    close = close,
                    volume = vol,
                    takerBuyBaseVolume = takerBuy
                )
            )
            price = close
        }
        return out
    }

    private fun buildOiPoints(count: Int = 30, startOi: Double = 10_000.0, stepPct: Double = 0.008): List<EngineOiPoint> {
        val out = ArrayList<EngineOiPoint>(count)
        var oi = startOi
        val startOffset = (55 - count) * tfMs
        for (i in 0 until count) {
            out.add(
                EngineOiPoint(
                    timestampMs = baseTimeMs + startOffset + i * tfMs,
                    oiContracts = oi,
                    oiNotionalUsd = oi * 120.0
                )
            )
            oi *= (1.0 + stepPct)
        }
        return out
    }

    private fun buildRatioPoints(count: Int = 20, startLong: Double = 0.56, step: Double = 0.004): List<EngineRatioPoint> {
        val out = ArrayList<EngineRatioPoint>(count)
        val startOffset = (55 - count) * tfMs
        for (i in 0 until count) {
            val l = (startLong + i * step).coerceIn(0.1, 0.9)
            val s = 1.0 - l
            out.add(
                EngineRatioPoint(
                    timestampMs = baseTimeMs + startOffset + i * tfMs,
                    longAccount = l,
                    shortAccount = s,
                    longShortRatio = l / s
                )
            )
        }
        return out
    }

    @Test
    fun fullPipeline_producesCanonicalLocalSnapshotAndValidCatalogEnums() {
        val klines = buildBullishKlines()
        val oi = buildOiPoints()
        val topTrader = buildRatioPoints()
        val globalLs = buildRatioPoints(startLong = 0.52, step = 0.001)
        val lastClose = klines.last().close
        val nowMs = klines.last().openTimeMs + 150_000L
        val premium = EnginePremiumIndex(
            symbol = "BTCUSDT",
            markPrice = lastClose * 1.0005,
            indexPrice = lastClose,
            lastFundingRate = 0.0001, // 0.01%
            timestampMs = nowMs
        )

        val input = LocalEvaluationInput(
            symbol = "BTCUSDT",
            timeframe = "5m",
            livePrice = lastClose,
            klines = klines,
            openInterestHist = oi,
            topTraderPosition = topTrader,
            globalLongShort = globalLs,
            premiumIndex = premium,
            liveOpenInterest = oi.last().oiContracts,
            moveMode = ValtMoveMode.FULL_CANDLE,
            nowMs = nowMs
        )

        val buffer = TelemetryHistoryBuffer()
        val tracker = StageHysteresisTracker()
        val result = LocalTelemetryEvaluator.evaluate(input, buffer, tracker)
        val snap = LocalTelemetryEvaluator.toTelemetrySnapshot(result, input, hasTakerBuyVolume = true)

        assertEquals(ObservationProvenance.DMIATRL2_LOCAL_ENGINE, snap.provenance)
        assertEquals(LocalTelemetryEvaluator.LOCAL_SCHEMA_VERSION, snap.schemaVersion)
        assertEquals(LocalTelemetryEvaluator.METHODOLOGY_TAG_FULL_CANDLE, snap.methodologyTag)
        assertEquals(TelemetryAvailability.AVAILABLE, snap.availability)
        assertTrue("Expected zero missingFields on complete input, got ${snap.missingFields}", snap.missingFields.isEmpty())

        // All required numeric fields must exist and be finite
        val requiredNums = listOf(
            "STRUCT", "TACT", "INV", "CROWD", "TRADE",
            "SMPE_RATIO", "OI_DELTA_PCT", "DELTA_PCT", "EFFORT_RATIO",
            "VOL_SCALE", "RAW_INTENSITY", "MARK_INDEX_BASIS", "FUNDING_RATE"
        )
        for (k in requiredNums) {
            val v = snap.numericValues[k]
            assertNotNull("Missing numeric field $k", v)
            assertTrue("Non-finite numeric field $k: $v", v!!.isFinite())
        }

        // Verify basis % and funding % exact scaling
        assertEquals(0.05, snap.numericValues["MARK_INDEX_BASIS"]!!, 1e-4)
        assertEquals(0.01, snap.numericValues["FUNDING_RATE"]!!, 1e-6)
        assertEquals(1, snap.numericValues["OI_DELTA_STREAK_SCANS"]!!.toInt())
        assertTrue("Bullish taker flow should yield positive DELTA_PCT", snap.numericValues["DELTA_PCT"]!! > 20.0)
        assertTrue("Top-trader long > short should yield SMPE_RATIO > 1.0", snap.numericValues["SMPE_RATIO"]!! > 1.0)

        // Exact case-sensitive enum strings must match TelemetryFieldCatalog verbatim
        assertTrue(snap.enumValues["CONFIRMED_STAGE"] in TelemetryFieldCatalog.CONFIRMED_STAGES)
        assertTrue(snap.enumValues["BEAR_SUB_STAGE"] in TelemetryFieldCatalog.BEAR_SUB_STAGES)
        assertTrue(snap.enumValues["OI_REGIME"] in TelemetryFieldCatalog.OI_ACTIVE_REGIMES)
        assertTrue(snap.enumValues["OI_20B_REGIME"] in TelemetryFieldCatalog.OI_20B_REGIMES)
        assertTrue(snap.enumValues["FLOW_REGIME"] in TelemetryFieldCatalog.FLOW_REGIMES)
        assertTrue(snap.enumValues["CONSENSUS"] in TelemetryFieldCatalog.CONSENSUS_STATES)
        assertTrue(snap.enumValues["INTENT"] in TelemetryFieldCatalog.INTENT_STATES)
        assertTrue(snap.enumValues["TRADEABILITY_TIER"] in TelemetryFieldCatalog.TRADEABILITY_TIERS)

        // Required boolean flags must be present
        for (bKey in listOf("IS_DEAD_MARKET", "IS_CHOPPY", "IS_A_PLUS_LONG", "IS_A_PLUS_SHORT", "LONG_TRAP", "SHORT_TRAP", "SQUEEZE_RISK")) {
            assertTrue("Missing boolean flag $bKey", bKey in snap.booleanValues)
        }
    }

    @Test
    fun valtEngine_fullCandleVsBodyOnly_exactParityFormula() {
        val klines = (0 until 25).map { i ->
            EngineKline(
                openTimeMs = baseTimeMs + i * tfMs,
                closeTimeMs = baseTimeMs + (i + 1) * tfMs - 1L,
                open = 100.0,
                high = 103.0,
                low = 99.0,
                close = 101.0,
                volume = 1_000.0,
                takerBuyBaseVolume = 500.0
            )
        }
        val full = ValtEngine.evaluateKlines(klines, "5m", targetVolPct = 2.0, moveMode = ValtMoveMode.FULL_CANDLE)
        val body = ValtEngine.evaluateKlines(klines, "5m", targetVolPct = 2.0, moveMode = ValtMoveMode.BODY_ONLY)

        // FULL_CANDLE: (103 - 99) / 101 * 100 = 3.960396%
        assertEquals((4.0 / 101.0) * 100.0, full.rawIntensityYardstick, 1e-6)
        // BODY_ONLY: |101 - 100| / 101 * 100 = 0.990099%
        assertEquals((1.0 / 101.0) * 100.0, body.rawIntensityYardstick, 1e-6)
        // Scanner quirk: volScaleFactor is clamped to [0.0, 1.0]
        assertEquals(1.0, full.volScaleFactor, 1e-9)
        assertFalse(full.isDeadMarket)
        assertTrue(body.isDeadMarket)
        assertTrue(body.volScaleFactor < 1.0)
    }

    @Test
    fun nonFiniteAndMissingInputs_neverCoercedToZero() {
        val klines = buildBullishKlines(count = 10)
        val input = LocalEvaluationInput(
            symbol = "ETHUSDT",
            timeframe = "15m",
            livePrice = klines.last().close,
            klines = klines,
            openInterestHist = emptyList(),
            topTraderPosition = emptyList(),
            premiumIndex = null,
            nowMs = klines.last().closeTimeMs + 1_000L
        )
        val result = LocalTelemetryEvaluator.evaluate(input)
        val snap = LocalTelemetryEvaluator.toTelemetrySnapshot(
            result = result,
            input = input,
            hasTakerBuyVolume = false,
            extraNumericOverrides = mapOf(
                "STRUCT" to Double.NaN,
                "TACT" to Double.POSITIVE_INFINITY,
                "INV" to Double.NEGATIVE_INFINITY
            )
        )

        assertEquals(TelemetryAvailability.PARTIAL, snap.availability)
        for (absent in listOf("OI_DELTA_PCT", "OI_20B_PCT", "SMPE_RATIO", "DELTA_PCT", "MARK_INDEX_BASIS", "FUNDING_RATE", "STRUCT", "TACT", "INV")) {
            assertNull("$absent must NOT be coerced to 0.0", snap.numericValues[absent])
            assertTrue("$absent must be recorded in missingFields", absent in snap.missingFields)
        }
    }

    @Test
    fun oiDeltaStreakAndStageHysteresis_trackStateCorrectly() {
        val buf = EngineSessionBuffer("SOLUSDT")
        assertEquals(1, buf.updateOiDeltaStreak("5m", 0.5))
        assertEquals(2, buf.updateOiDeltaStreak("5m", 0.3))
        assertEquals(-1, buf.updateOiDeltaStreak("5m", -0.2))
        assertEquals(-2, buf.updateOiDeltaStreak("5m", -0.4))
        assertEquals(0, buf.updateOiDeltaStreak("5m", 0.0))
        assertEquals(0, buf.updateOiDeltaStreak("5m", Double.NaN))

        val tracker = StageHysteresisTracker()
        val (s1, e1) = tracker.update("SOLUSDT", "5m", "RANGEBOUND / ROTATION", 20, 50, "CHOPPY", 150.0, 1000L)
        assertEquals("RANGEBOUND / ROTATION", s1.confirmedStage)
        assertNull(e1)

        // First sighting of new stage stays pending (count = 1)
        val (s2, e2) = tracker.update("SOLUSDT", "5m", "EARLY BULL", 20, 75, "GOOD", 152.0, 2000L)
        assertEquals("RANGEBOUND / ROTATION", s2.confirmedStage)
        assertEquals(1, s2.pendingCount)
        assertNull(e2)

        // Second consecutive sighting confirms transition
        val (s3, e3) = tracker.update("SOLUSDT", "5m", "EARLY BULL", 20, 78, "GOOD", 153.0, 3000L)
        assertEquals("EARLY BULL", s3.confirmedStage)
        assertNotNull(e3)
        assertEquals("RANGEBOUND / ROTATION", e3!!.fromStage)
        assertEquals("EARLY BULL", e3.toStage)
    }

    @Test
    fun scannerSnapshotDto_sharesExactFieldKeysWithLocalSnapshot() {
        val json = Json { ignoreUnknownKeys = true }
        val sampleIpcJson = """
            {
              "symbol": "BTCUSDT",
              "timeframe": "5m",
              "livePrice": 96500.0,
              "barOpenTimeMs": 1735000000000,
              "barCloseTimeMs": 1735000299999,
              "capturedAtMs": 1735000305000,
              "hasClosedBar": true,
              "isStale": false,
              "struct": 72,
              "tact": 68,
              "inv": 65,
              "crowd": 28,
              "trade": 74,
              "oiDeltaPct": 1.25,
              "smpeRatio": 1.45,
              "deltaPct": 14.0,
              "effortRatio": 1.32,
              "volScale": 1.0,
              "rawIntensity": 0.92,
              "markIndexBasisPct": 0.04,
              "fundingRatePct": 0.01,
              "confirmedStage": "EARLY BULL",
              "bearSubStage": "NONE",
              "oiRegime": "NEW LONGS",
              "oi20bRegime": "NEW LONG EXPANSION",
              "flowRegime": "EXPANSIVE BUYING",
              "consensus": "STRONG BULLISH CONTINUATION",
              "intent": "INITIATIVE BUYING",
              "tradeabilityTier": "GOOD"
            }
        """.trimIndent()

        val ipcDto = json.decodeFromString(TelemetrySnapshotRowDto.serializer(), sampleIpcJson)
        val ipcSnap = ipcDto.toTelemetrySnapshot()
        val klines = buildBullishKlines()
        val localInput = LocalEvaluationInput(
            symbol = "BTCUSDT",
            timeframe = "5m",
            livePrice = klines.last().close,
            klines = klines,
            openInterestHist = buildOiPoints(),
            topTraderPosition = buildRatioPoints(),
            globalLongShort = buildRatioPoints(startLong = 0.52, step = 0.001),
            premiumIndex = EnginePremiumIndex("BTCUSDT", klines.last().close * 1.0004, klines.last().close, 0.0001),
            nowMs = klines.last().openTimeMs + 150_000L
        )
        val localSnap = LocalTelemetryEvaluator.toTelemetrySnapshot(LocalTelemetryEvaluator.evaluate(localInput), localInput)

        assertEquals(ObservationProvenance.SCANNER_IPC_LIVE, ipcSnap.provenance)
        assertEquals(ObservationProvenance.DMIATRL2_LOCAL_ENGINE, localSnap.provenance)
        // Every core comparison key must align 1-to-1 across IPC and Local snapshots
        val sharedKeys = listOf(
            "STRUCT", "TACT", "INV", "CROWD", "TRADE",
            "SMPE_RATIO", "OI_DELTA_PCT", "DELTA_PCT", "EFFORT_RATIO",
            "VOL_SCALE", "RAW_INTENSITY", "MARK_INDEX_BASIS", "FUNDING_RATE"
        )
        for (k in sharedKeys) {
            assertTrue("IPC missing $k", k in ipcSnap.numericValues)
            assertTrue("Local missing $k", k in localSnap.numericValues)
        }
    }

    @Test
    fun binanceParsers_parseTakerBuyVolumePremiumIndexAndRatios() {
        val klineBody = """
            [[1735000000000,"100.0","105.0","99.0","104.0","1200.0",1735000299999,"124800.0",500,"720.5","74880.0","0"],
             [1735000300000,"104.0","106.0","103.0","105.0","800.0",1735000599999]]
        """.trimIndent()
        val klines = BinanceParsers.parseRestKlines(klineBody, referenceNowMs = 1735000900000L)
        assertEquals(2, klines.size)
        assertEquals(720.5, klines[0].takerBuyBaseVolume!!, 1e-6)
        assertNull("Absent index 9 must stay null, never 0.0", klines[1].takerBuyBaseVolume)

        val prem = BinanceParsers.parsePremiumIndex(
            """{"symbol":"BTCUSDT","markPrice":"96550.0","indexPrice":"96500.0","lastFundingRate":"0.00012","nextFundingTime":1735020000000,"time":1735000300000}""",
            "BTCUSDT"
        )
        assertNotNull(prem)
        assertEquals(96550.0, prem!!.markPrice, 1e-6)
        assertEquals(0.00012, prem.lastFundingRate, 1e-8)

        val ratios = BinanceParsers.parseRatioPoints(
            """[{"symbol":"BTCUSDT","longShortRatio":"1.50","longAccount":"0.60","shortAccount":"0.40","timestamp":1735000000000},
                {"symbol":"BTCUSDT","longShortRatio":"NaN","longAccount":"NaN","shortAccount":"0.50","timestamp":1735000300000}]"""
        )
        assertEquals(1, ratios.size)
        assertEquals(1.5, ratios[0].longShortRatio, 1e-6)
    }

    @Test
    fun binanceRateLimiter_handlesThresholds429And418() {
        var now = 1_735_000_010_000L
        val slept = ArrayList<Long>()
        val limiter = BinanceRateLimiter(clockMs = { now }, sleepMs = { slept.add(it) })

        limiter.recordResponseHeaders(200, "1200", null)
        assertEquals(RateLimitMode.NORMAL, limiter.snapshot().mode)
        assertEquals(0L, limiter.requiredDelayMs())

        limiter.recordResponseHeaders(200, "1850", null)
        assertEquals(RateLimitMode.PACED, limiter.snapshot().mode)
        assertEquals(BinanceRateLimiter.SOFT_PACE_DELAY_MS, limiter.requiredDelayMs())

        limiter.recordResponseHeaders(200, "2050", null)
        assertEquals(RateLimitMode.PAUSED, limiter.snapshot().mode)
        assertTrue(limiter.requiredDelayMs() >= 2_000L)

        limiter.recordResponseHeaders(429, "2100", "15")
        assertEquals(RateLimitMode.BACKOFF_429, limiter.snapshot().mode)
        assertEquals(15_000L, limiter.requiredDelayMs())

        limiter.recordResponseHeaders(418, "2400", "90")
        assertEquals(RateLimitMode.BANNED_418, limiter.snapshot().mode)
        assertEquals(90_000L, limiter.requiredDelayMs())

        now += 91_000L
        assertEquals(0L, limiter.requiredDelayMs())
        assertEquals(RateLimitMode.NORMAL, limiter.snapshot().mode)
    }
}
