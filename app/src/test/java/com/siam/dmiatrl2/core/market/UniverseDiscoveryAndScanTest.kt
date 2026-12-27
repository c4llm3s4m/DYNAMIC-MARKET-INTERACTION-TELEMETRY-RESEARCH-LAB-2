package com.siam.dmiatrl2.core.market

import com.siam.dmiatrl2.core.chart.BinanceParsers
import com.siam.dmiatrl2.core.chart.BinanceRateLimiter
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.MarketSymbol
import com.siam.dmiatrl2.core.chart.RateLimitMode
import com.siam.dmiatrl2.core.rules.ConditionGroup
import com.siam.dmiatrl2.core.rules.EvaluationSource
import com.siam.dmiatrl2.core.rules.LeanTelemetryDraftBuilder
import com.siam.dmiatrl2.core.rules.NumericCondition
import com.siam.dmiatrl2.core.rules.NumericField
import com.siam.dmiatrl2.core.rules.NumericOp
import com.siam.dmiatrl2.core.rules.ResearchRuleMetadata
import com.siam.dmiatrl2.core.rules.ResearchRuleRecord
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.rules.RuleEvaluationRunner
import com.siam.dmiatrl2.core.rules.TelemetryRule
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UniverseDiscoveryAndScanTest {

    @Test
    fun exchangeInfoFiltersStrictlyToTradingPerpetualsAndConfigurableQuote() {
        val json = """
            {
              "symbols": [
                {"symbol":"BTCUSDT","baseAsset":"BTC","quoteAsset":"USDT","contractType":"PERPETUAL","status":"TRADING","pricePrecision":1,"filters":[{"filterType":"PRICE_FILTER","tickSize":"0.10"}]},
                {"symbol":"ETHUSDT","baseAsset":"ETH","quoteAsset":"USDT","contractType":"PERPETUAL","status":"TRADING","pricePrecision":2,"filters":[{"filterType":"PRICE_FILTER","tickSize":"0.01"}]},
                {"symbol":"BTCUSDC","baseAsset":"BTC","quoteAsset":"USDC","contractType":"PERPETUAL","status":"TRADING","pricePrecision":1,"filters":[{"filterType":"PRICE_FILTER","tickSize":"0.10"}]},
                {"symbol":"BTCUSDT_260626","baseAsset":"BTC","quoteAsset":"USDT","contractType":"CURRENT_QUARTER","status":"TRADING","pricePrecision":1,"filters":[]},
                {"symbol":"OLDUSDT","baseAsset":"OLD","quoteAsset":"USDT","contractType":"PERPETUAL","status":"CLOSE","pricePrecision":4,"filters":[]}
              ]
            }
        """.trimIndent()

        val usdt = BinanceParsers.parseExchangeSymbols(json, quoteAsset = "USDT")
        assertEquals(listOf("BTCUSDT", "ETHUSDT"), usdt.map { it.symbol })

        val usdc = BinanceParsers.parseExchangeSymbols(json, quoteAsset = "USDC")
        assertEquals(listOf("BTCUSDC"), usdc.map { it.symbol })
    }

    @Test
    fun liftsTwelveSymbolCapAndOrdersTopNAndFullUniverseByVolume() {
        val custom20 = (1..20).map { "SYM${it}USDT" }
        val resolvedCustom = MarketUniverseSelector.resolveScanSymbols(
            mode = ScanScopeMode.CUSTOM_WATCHLIST,
            customWatchlist = custom20 + "sym1usdt",
            universe = emptyList(),
            quoteVolume24hBySymbol = emptyMap(),
            topN = 5
        )
        assertEquals(20, resolvedCustom.size)

        val universe = (1..30).map { MarketSymbol("COIN${it}USDT", "COIN$it") }
        val volumes = mapOf(
            "COIN15USDT" to 900_000_000.0,
            "COIN3USDT" to 500_000_000.0,
            "COIN22USDT" to 120_000_000.0
        )
        val top3 = MarketUniverseSelector.resolveScanSymbols(
            mode = ScanScopeMode.TOP_BY_VOLUME,
            customWatchlist = emptyList(),
            universe = universe,
            quoteVolume24hBySymbol = volumes,
            topN = 3
        )
        assertEquals(listOf("COIN15USDT", "COIN3USDT", "COIN22USDT"), top3)

        val full = MarketUniverseSelector.resolveScanSymbols(
            mode = ScanScopeMode.FULL_UNIVERSE,
            customWatchlist = emptyList(),
            universe = universe,
            quoteVolume24hBySymbol = volumes
        )
        assertEquals(30, full.size)
        assertEquals("COIN15USDT", full.first())
    }

    @Test
    fun ruleEvaluationMatchesCrossSymbolWhenScopeEmptyAndRespectsExplicitScope() {
        val snaps = listOf(
            snap("BTCUSDT", "15m", struct = 80.0, barCloseMs = 1_000L),
            snap("ETHUSDT", "15m", struct = 76.0, barCloseMs = 1_000L),
            snap("SOLUSDT", "15m", struct = null, barCloseMs = 1_000L), // missing field
            snap("DOGEUSDT", "15m", struct = 40.0, barCloseMs = 1_000L)
        )

        // Seed from a BTCUSDT snapshot: defaults symbolScope = null while preserving provenance.
        val session = LeanTelemetryDraftBuilder.sessionFromSnapshot(snaps.first())
        val seeded = LeanTelemetryDraftBuilder.buildRuleRecord(session, setOf("STRUCT"), direction = RuleDirection.BULLISH)
        assertNull(seeded.symbolScope)
        assertEquals("BTCUSDT", seeded.metadata.provenance?.symbol)

        val ruleAll = ResearchRuleRecord(
            rule = TelemetryRule(
                id = "r-all",
                name = "High Struct Cross-Symbol",
                enabled = false,
                timeframeFilter = ChartTimeframe.M15.apiValue,
                cooldownScans = 0,
                conditions = ConditionGroup(
                    all = listOf(NumericCondition(field = NumericField.STRUCT, op = NumericOp.GTE, value = 70.0))
                )
            ),
            metadata = ResearchRuleMetadata(direction = RuleDirection.BULLISH, symbolScope = null)
        )
        val reportAll = RuleEvaluationRunner.evaluateSnapshots(ruleAll, snaps, EvaluationSource.LIVE_SNAPSHOTS)
        assertEquals("All Symbols", reportAll.symbolScopeLabel)
        assertEquals(4, reportAll.symbolsScanned)
        assertEquals(2, reportAll.symbolsMatched)
        assertEquals(1, reportAll.symbolsSkippedMissing)
        assertEquals(setOf("BTCUSDT", "ETHUSDT"), reportAll.matchesBySymbol.keys)

        // Blank string also behaves as All Symbols
        val reportBlank = RuleEvaluationRunner.evaluateSnapshots(
            ruleAll.copy(metadata = ruleAll.metadata.copy(symbolScope = "  ")),
            snaps,
            EvaluationSource.LIVE_SNAPSHOTS
        )
        assertEquals(2, reportBlank.symbolsMatched)

        // Explicit symbolScope restricts strictly to ETHUSDT
        val reportScoped = RuleEvaluationRunner.evaluateSnapshots(
            ruleAll.copy(metadata = ruleAll.metadata.copy(symbolScope = "ETHUSDT")),
            snaps,
            EvaluationSource.LIVE_SNAPSHOTS
        )
        assertEquals("ETHUSDT", reportScoped.symbolScopeLabel)
        assertEquals(1, reportScoped.symbolsScanned)
        assertEquals(1, reportScoped.symbolsMatched)
        assertEquals(setOf("ETHUSDT"), reportScoped.matchesBySymbol.keys)
    }

    @Test
    fun rateLimiterPacesAt1800PausesAt2000AndHonorsRetryAfter429() {
        var nowMs = 10_000L
        val sleeps = ArrayList<Long>()
        val limiter = BinanceRateLimiter(
            weightLimit1m = 2_400,
            softPaceThreshold = 1_800,
            hardPauseThreshold = 2_000,
            clockMs = { nowMs },
            sleepMs = { ms ->
                sleeps.add(ms)
                nowMs += ms
            }
        )

        // Normal usage: no delay
        limiter.recordResponseHeaders(200, "640", null)
        assertEquals(RateLimitMode.NORMAL, limiter.snapshot().mode)
        assertEquals(0L, limiter.requiredDelayMs())

        // Soft pace at 1,800
        limiter.recordResponseHeaders(200, "1820", null)
        assertEquals(RateLimitMode.PACED, limiter.snapshot().mode)
        limiter.awaitPermitIfNeeded()
        assertEquals(listOf(BinanceRateLimiter.SOFT_PACE_DELAY_MS), sleeps)

        // Hard pause at 2,000 until next minute boundary
        limiter.recordResponseHeaders(200, "2050", null)
        assertEquals(RateLimitMode.PAUSED, limiter.snapshot().mode)
        val pauseWait = limiter.requiredDelayMs()
        assertTrue(pauseWait in 2_000L..60_000L)

        // HTTP 429 honors Retry-After header
        limiter.recordResponseHeaders(429, "2400", "17")
        assertEquals(RateLimitMode.BACKOFF_429, limiter.snapshot().mode)
        assertEquals(17_000L, limiter.requiredDelayMs())
    }

    private fun snap(symbol: String, tf: String, struct: Double?, barCloseMs: Long): TelemetrySnapshot {
        val nums = if (struct != null) mapOf("STRUCT" to struct) else emptyMap()
        val missing = if (struct == null) listOf("STRUCT") else emptyList()
        return TelemetrySnapshot(
            observationId = "obs-$symbol-$tf-$barCloseMs",
            symbol = symbol,
            timeframe = tf,
            barOpenTimeMs = barCloseMs - 900_000L,
            barCloseTimeMs = barCloseMs,
            capturedAtMs = barCloseMs + 500L,
            captureLagMs = 500L,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = if (struct != null) TelemetryAvailability.AVAILABLE else TelemetryAvailability.PARTIAL,
            schemaVersion = "dmiatrl2_local_v5",
            numericValues = nums,
            missingFields = missing
        )
    }
}
