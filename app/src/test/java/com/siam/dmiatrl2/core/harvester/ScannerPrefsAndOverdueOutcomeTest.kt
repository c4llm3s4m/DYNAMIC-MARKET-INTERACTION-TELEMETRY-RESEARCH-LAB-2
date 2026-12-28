package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.OhlcvCandle
import com.siam.dmiatrl2.core.market.ScanScopeMode
import com.siam.dmiatrl2.core.rules.RuleDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class ScannerPrefsAndOverdueOutcomeTest {

    private class InMemoryScannerKv : ScannerKeyValueStore {
        private val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) {
            map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
    }

    private fun closedCandle(
        openMs: Long,
        closeMs: Long,
        close: Double,
        isClosed: Boolean = true
    ) = OhlcvCandle(
        openTimeMs = openMs,
        closeTimeMs = closeMs,
        open = close,
        high = close * 1.01,
        low = close * 0.99,
        close = close,
        volume = 100.0,
        isClosed = isClosed
    )

    @Test
    fun scannerPreferencesStore_roundTripsAllFieldsAndHandlesReset() {
        val kv = InMemoryScannerKv()
        val store = ScannerPreferencesStore(kv)
        assertFalse(store.hasSavedConfig())

        val saved = store.save(
            PersistedScannerPreferences(
                scopeMode = ScanScopeMode.TOP_BY_VOLUME.name,
                topN = 50,
                customWatchlist = listOf(" dogeusdt ", "xrpusdt", "DOGEUSDT", ""),
                selectedTimeframes = listOf("1h", "5m", "5m"),
                recordingConfig = BoundedRecordingConfig(
                    preTriggerPoints = 8,
                    postTriggerPoints = 4,
                    samplingIntervalMs = 30_000L,
                    maxConcurrentSessions = 128
                )
            )
        )
        assertTrue(store.hasSavedConfig())
        assertEquals(ScanScopeMode.TOP_BY_VOLUME, saved.resolvedScopeMode())
        assertEquals(50, saved.topN)
        assertEquals(listOf("DOGEUSDT", "XRPUSDT"), saved.customWatchlist)
        assertEquals(listOf(ChartTimeframe.M5, ChartTimeframe.H1), saved.resolvedTimeframes())
        assertEquals(8, saved.recordingConfig.preTriggerPoints)
        assertEquals(128, saved.recordingConfig.maxConcurrentSessions)

        val reloaded = ScannerPreferencesStore(kv).load()
        assertEquals(saved, reloaded)

        val reset = store.reset()
        assertFalse(store.hasSavedConfig())
        assertEquals(ScanScopeMode.CUSTOM_WATCHLIST, reset.resolvedScopeMode())
        assertEquals(SchedulerState.DEFAULT_WATCHLIST, reset.customWatchlist)
    }

    @Test
    fun scannerPreferencesStore_fallsBackSafelyOnCorruptOrInvalidValues() {
        val kv = InMemoryScannerKv()
        val store = ScannerPreferencesStore(kv)

        // Corrupt JSON
        kv.putString(ScannerPreferencesStore.STORAGE_KEY, "{not valid json!!!")
        val fromCorrupt = store.load()
        assertEquals(ScanScopeMode.CUSTOM_WATCHLIST, fromCorrupt.resolvedScopeMode())
        assertEquals(SchedulerState.DEFAULT_WATCHLIST, fromCorrupt.customWatchlist)
        assertEquals(listOf(ChartTimeframe.M5, ChartTimeframe.M15), fromCorrupt.resolvedTimeframes())
        assertEquals(SchedulerState.DEFAULT_TOP_N, fromCorrupt.topN)

        // Invalid enum/TF/out-of-range numbers clamp/fallback cleanly
        kv.putString(
            ScannerPreferencesStore.STORAGE_KEY,
            """{"scopeMode":"BOGUS_MODE","topN":-9,"customWatchlist":["   "],"selectedTimeframes":["99z"],"recordingConfig":{"preTriggerPoints":99,"postTriggerPoints":-3,"maxConcurrentSessions":0,"retentionDays":0}}"""
        )
        val clamped = store.load()
        assertEquals(ScanScopeMode.CUSTOM_WATCHLIST, clamped.resolvedScopeMode())
        assertEquals(1, clamped.topN)
        assertEquals(SchedulerState.DEFAULT_WATCHLIST, clamped.customWatchlist)
        assertEquals(listOf(ChartTimeframe.M5, ChartTimeframe.M15), clamped.resolvedTimeframes())
        assertEquals(30, clamped.recordingConfig.preTriggerPoints)
        assertEquals(0, clamped.recordingConfig.postTriggerPoints)
        assertEquals(1, clamped.recordingConfig.maxConcurrentSessions)
        assertEquals(1, clamped.recordingConfig.retentionDays)
    }

    @Test
    fun overdueOutcomeResolver_resolvesFromEarliestClosedBarAtOrAfterHorizonWithHonestGap() {
        val t0 = 1_798_402_499_999L
        val target = t0 + 15 * 60_000L
        val now = target + 4 * 60 * 60_000L // 4 hours later (matches Pad 6 sleep gap)

        val pendingBull = TrackedOutcome(
            outcomeId = "out-bull",
            eventId = "ev-bull",
            ruleId = "r1",
            ruleRevision = 2,
            direction = RuleDirection.BULLISH,
            symbol = "AIOTUSDT",
            timeframe = ChartTimeframe.M15,
            status = OutcomeStatus.PENDING,
            triggeredAtMs = t0,
            expiresAtMs = target,
            entryPrice = 100.0,
            currentPrice = 100.0,
            rawReturnPct = 0.0,
            directionalReturnPct = 0.0,
            mfePct = 0.0,
            maePct = 0.0
        )
        val pendingBear = pendingBull.copy(outcomeId = "out-bear", direction = RuleDirection.BEARISH)
        val pendingNeutral = pendingBull.copy(outcomeId = "out-neut", direction = RuleDirection.NEUTRAL, directionalReturnPct = null)

        val candles = listOf(
            closedCandle(target - 900_000L, target - 1L, close = 99.0),
            closedCandle(target - 899_999L, target, close = 104.0),       // earliest closed bar completing horizon
            closedCandle(target + 1L, target + 900_000L, close = 110.0)   // later bar (must NOT be chosen)
        )

        val bullRes = OverdueOutcomeResolver.resolveIfOverdue(pendingBull, candles, now)
        assertNotNull(bullRes)
        assertEquals(OutcomeStatus.RESOLVED, bullRes!!.status)
        assertEquals(104.0, bullRes.exitPrice!!, 1e-6)
        assertEquals(target, bullRes.resolvedAtMs)
        assertEquals(4.0, bullRes.rawReturnPct!!, 1e-6)
        assertEquals(4.0, bullRes.directionalReturnPct!!, 1e-6)
        assertTrue(bullRes.gapDetected)
        assertTrue(bullRes.coverageNote!!.contains("intermediate MFE/MAE unobserved"))
        assertTrue(OverdueOutcomeResolver.MISSING_INTERMEDIATE_MFE_MAE in bullRes.missingFields)
        assertNull("Intermediate MFE must never be fabricated as 0.0", bullRes.mfePct)
        assertNull("Intermediate MAE must never be fabricated as 0.0", bullRes.maePct)
        assertNull(bullRes.minutesToMfe)
        assertNull(bullRes.minutesToMae)

        val bearRes = OverdueOutcomeResolver.resolveIfOverdue(pendingBear, candles, now)!!
        assertEquals(-4.0, bearRes.directionalReturnPct!!, 1e-6)

        val neutRes = OverdueOutcomeResolver.resolveIfOverdue(pendingNeutral, candles, now)!!
        assertEquals(4.0, neutRes.rawReturnPct!!, 1e-6)
        assertNull(neutRes.directionalReturnPct)

        // Verify CSV export leaves unobserved MFE/MAE honestly blank while marking resolved
        val out = ByteArrayOutputStream()
        ScannerParityExporter.exportSingleOutcomeCsv(bullRes, null, out)
        val lines = out.toString(Charsets.UTF_8.name()).trimEnd().lines()
        val headers = CsvLineParser.parseCsvLine(lines[0])
        val row = headers.zip(CsvLineParser.parseCsvLine(lines[1])).toMap()
        assertEquals("true", row["isResolved"])
        assertEquals("104", row["resolvedPrice"])
        assertEquals("4.0000", row["forwardReturnPct"])
        assertEquals("", row["maxFavorableExcursionPct"])
        assertEquals("", row["maxAdverseExcursionPct"])
    }

    @Test
    fun overdueOutcomeResolver_staysNullBeforeHorizonOrWhenOnlyUnclosedCandleExists() {
        val t0 = 1_798_402_499_999L
        val target = t0 + 15 * 60_000L
        val pending = TrackedOutcome(
            outcomeId = "out-wait",
            eventId = "ev-wait",
            ruleId = "r1",
            ruleRevision = 1,
            direction = RuleDirection.NEUTRAL,
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            status = OutcomeStatus.PENDING,
            triggeredAtMs = t0,
            expiresAtMs = target,
            entryPrice = 50_000.0,
            currentPrice = 50_000.0
        )

        // Not overdue yet
        assertNull(
            OverdueOutcomeResolver.resolveIfOverdue(
                pending,
                listOf(closedCandle(target - 900_000L, target, close = 51_000.0)),
                nowMs = target - 1_000L
            )
        )
        // Overdue, but only an unclosed forming candle covers target -> must NOT resolve yet
        assertNull(
            OverdueOutcomeResolver.resolveIfOverdue(
                pending,
                listOf(closedCandle(target - 899_999L, target, close = 51_000.0, isClosed = false)),
                nowMs = target + 500L
            )
        )
        // Already resolved -> returns null
        assertNull(
            OverdueOutcomeResolver.resolveIfOverdue(
                pending.copy(status = OutcomeStatus.RESOLVED),
                listOf(closedCandle(target - 899_999L, target, close = 51_000.0)),
                nowMs = target + 60_000L
            )
        )
    }
}
