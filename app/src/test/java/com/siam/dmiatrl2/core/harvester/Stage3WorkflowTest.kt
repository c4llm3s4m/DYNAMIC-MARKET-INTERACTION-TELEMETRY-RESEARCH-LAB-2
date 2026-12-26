package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.BinanceParsers
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.SqliteChartStore
import com.siam.dmiatrl2.core.engine.StageHysteresisTracker
import com.siam.dmiatrl2.core.engine.TelemetryHistoryBuffer
import com.siam.dmiatrl2.core.rules.ConditionOp
import com.siam.dmiatrl2.core.rules.FieldValueType
import com.siam.dmiatrl2.core.rules.ResearchRule
import com.siam.dmiatrl2.core.rules.RuleCondition
import com.siam.dmiatrl2.core.rules.RuleConditionGroup
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.rules.RuleLogicOp
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * JVM tests for Stage 3:
 * - Ticker 24h parsing & non-finite guard
 * - SqliteChartStore v2 schema constants (taker_buy_base_volume column)
 * - StageHysteresisTracker + OI_DELTA_STREAK_SCANS export/restore persistence
 * - LocalRuleEventRecorder full lifecycle (PRE/TRIGGER/POST, cooldownScans, dedup, outcomes, NEUTRAL honesty, INTERRUPTED)
 * - BoundedRecordingConfig retentionDays pruning & minFreeSpaceMb write guard
 */
class Stage3WorkflowTest {

    private val t0 = 1_735_100_000_000L
    private val barMs = 300_000L // 5m

    private fun makeSnap(
        barIdx: Int,
        price: Double,
        struct: Double,
        symbol: String = "BTCUSDT",
        tf: String = "5m",
        missing: List<String> = emptyList()
    ): TelemetrySnapshot {
        val open = t0 + barIdx * barMs
        val close = open + barMs - 1L
        return TelemetrySnapshot(
            observationId = "local-$symbol-$tf-$close",
            symbol = symbol,
            timeframe = tf,
            barOpenTimeMs = open,
            barCloseTimeMs = close,
            capturedAtMs = close + 500L,
            captureLagMs = 500L,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = if (missing.isEmpty()) TelemetryAvailability.AVAILABLE else TelemetryAvailability.PARTIAL,
            schemaVersion = "dmiatrl2_local_v5",
            methodologyTag = "V5_LOCAL_FULL_CANDLE",
            numericValues = mapOf(
                "LIVE_PRICE" to price,
                "STRUCT" to struct,
                "TACT" to 65.0
            ),
            enumValues = mapOf(
                "CONFIRMED_STAGE" to "EARLY BULL",
                "OI_REGIME" to "NEW LONGS",
                "FLOW_REGIME" to "EXPANSIVE BUYING"
            ),
            missingFields = missing
        )
    }

    private fun makeRule(
        id: String = "r-bull",
        direction: RuleDirection = RuleDirection.BULLISH,
        cooldownScans: Int = 2,
        trackOutcomeMinutes: Int = 10,
        minStruct: Double = 70.0
    ) = ResearchRule(
        id = id,
        name = "Test $direction Rule",
        enabled = true,
        direction = direction,
        timeframeScope = ChartTimeframe.M5,
        cooldownScans = cooldownScans,
        trackOutcomeMinutes = trackOutcomeMinutes,
        groups = listOf(
            RuleConditionGroup(
                id = "grp-1",
                logic = RuleLogicOp.AND,
                conditions = listOf(
                    RuleCondition(
                        fieldId = "STRUCT",
                        fieldType = FieldValueType.NUMBER,
                        op = ConditionOp.GTE,
                        numericValue = minStruct
                    )
                )
            )
        )
    )

    @Test
    fun ticker24hParser_andChartStoreV2Schema() {
        val parsed = BinanceParsers.parseTicker24h(
            """{"symbol":"BTCUSDT","priceChangePercent":"2.45","lastPrice":"98500.5","quoteVolume":"123456789.0","closeTime":1735100000000}""",
            "BTCUSDT"
        )
        assertNotNull(parsed)
        assertEquals(2.45, parsed!!.priceChangePct, 1e-6)
        assertEquals(123456789.0, parsed.quoteVolume24h, 1e-2)

        assertNull(
            BinanceParsers.parseTicker24h(
                """{"symbol":"BTCUSDT","priceChangePercent":"NaN","quoteVolume":"100.0"}""",
                "BTCUSDT"
            )
        )
        assertTrue(SqliteChartStore.DB_VERSION >= 2)
        assertEquals("taker_buy_base_volume", SqliteChartStore.COL_TAKER_BUY_BASE_VOL)
    }

    @Test
    fun hysteresisAndOiStreaks_surviveExportRestoreRestart() {
        val tracker1 = StageHysteresisTracker()
        val buf1 = TelemetryHistoryBuffer()

        tracker1.update("BTCUSDT", "5m", "RANGEBOUND / ROTATION", 25, 50, "CHOPPY", 95_000.0, 1000L)
        // 1st hit of EARLY BULL -> pendingCount = 1 (not confirmed yet)
        val (pending, ev1) = tracker1.update("BTCUSDT", "5m", "EARLY BULL", 20, 75, "GOOD", 95_500.0, 2000L)
        assertEquals("RANGEBOUND / ROTATION", pending.confirmedStage)
        assertEquals(1, pending.pendingCount)
        assertNull(ev1)

        buf1.getOrCreate("BTCUSDT").updateOiDeltaStreak("5m", 0.5)
        buf1.getOrCreate("BTCUSDT").updateOiDeltaStreak("5m", 0.8)

        // Simulate process restart with brand new instances
        val savedStates = tracker1.exportStates()
        val savedStreaks = buf1.exportOiStreaks()

        val tracker2 = StageHysteresisTracker()
        val buf2 = TelemetryHistoryBuffer()
        tracker2.restoreStates(savedStates)
        buf2.restoreOiStreaks(savedStreaks)

        // 2nd hit immediately after restart MUST confirm EARLY BULL!
        val (confirmed, ev2) = tracker2.update("BTCUSDT", "5m", "EARLY BULL", 20, 78, "GOOD", 96_000.0, 3000L)
        assertEquals("EARLY BULL", confirmed.confirmedStage)
        assertNotNull(ev2)
        // Next positive OI delta extends streak 2 -> 3
        assertEquals(3, buf2.getOrCreate("BTCUSDT").updateOiDeltaStreak("5m", 0.4))
    }

    @Test
    fun localRuleEventRecorder_collectsPreTriggerPost_enforcesCooldown_andComputesOutcomes() {
        val cfg = BoundedRecordingConfig(preTriggerPoints = 2, postTriggerPoints = 2, cooldownScans = 2, maxConcurrentSessions = 4)
        val recorder = LocalRuleEventRecorder(cfg)
        val bullRule = makeRule(id = "r-bull", direction = RuleDirection.BULLISH, cooldownScans = 2, trackOutcomeMinutes = 10, minStruct = 70.0)
        val neutralRule = makeRule(id = "r-neut", direction = RuleDirection.NEUTRAL, cooldownScans = 0, trackOutcomeMinutes = 10, minStruct = 70.0)

        // Seed 2 genuine PRE bars (STRUCT < 70 so no trigger)
        recorder.onSnapshot(makeSnap(0, price = 99.0, struct = 50.0), listOf(bullRule, neutralRule))
        recorder.onSnapshot(makeSnap(1, price = 99.5, struct = 55.0), listOf(bullRule, neutralRule))

        // Bar 2: triggers both BULLISH and NEUTRAL at entry = 100.0
        val triggerRes = recorder.onSnapshot(makeSnap(2, price = 100.0, struct = 80.0, missing = listOf("SMPE_RATIO")), listOf(bullRule, neutralRule))
        assertEquals(2, triggerRes.newlyTriggeredCount)
        assertEquals(2, recorder.activeSessionCount())

        val bullEv = triggerRes.updatedEvents.first { it.ruleId == "r-bull" }
        assertEquals(ObservationProvenance.DMIATRL2_LOCAL_ENGINE, bullEv.provenance)
        assertEquals(RecordingStatus.COLLECTING, bullEv.recordingStatus)
        assertEquals(listOf(-2, -1, 0), bullEv.points.map { it.stepOffset })
        assertEquals(listOf(TrajectoryRole.PRE, TrajectoryRole.PRE, TrajectoryRole.TRIGGER), bullEv.points.map { it.role })
        assertTrue("SMPE_RATIO" in bullEv.missingFields)

        // Re-evaluating the exact same closed bar must NOT duplicate trigger
        val dupRes = recorder.onSnapshot(makeSnap(2, price = 100.0, struct = 80.0), listOf(bullRule, neutralRule))
        assertEquals(0, dupRes.newlyTriggeredCount)

        // Bar 3 (+5m): price rallies to 105.0; bullRule is on cooldown (remaining 2 -> 1 -> suppressed)
        val step3 = recorder.onSnapshot(makeSnap(3, price = 105.0, struct = 82.0), listOf(bullRule, neutralRule))
        assertEquals("bullRule must be suppressed by cooldownScans", 1, step3.cooldownSuppressedCount)
        assertEquals("neutralRule has cooldown=0 and triggers again", 1, step3.newlyTriggeredCount)

        val bullOut3 = step3.updatedOutcomes.first { it.ruleId == "r-bull" }
        assertEquals(OutcomeStatus.PENDING, bullOut3.status)
        assertEquals(5.0, bullOut3.mfePct!!, 1e-6)
        assertEquals(5.0, bullOut3.minutesToMfe!!, 1e-6)

        // Bar 4 (+10m): price drops to 98.0 -> completes bullEv trajectory & resolves bullOut (+10m >= 10m horizon)
        val step4 = recorder.onSnapshot(makeSnap(4, price = 98.0, struct = 50.0), listOf(bullRule, neutralRule))
        val bullEv4 = step4.updatedEvents.first { it.eventId == bullEv.eventId }
        assertEquals(RecordingStatus.COMPLETE, bullEv4.recordingStatus)
        assertEquals(listOf(-2, -1, 0, 1, 2), bullEv4.points.map { it.stepOffset })

        val bullOut4 = step4.updatedOutcomes.first { it.outcomeId == "out-${bullEv.eventId}" }
        assertEquals(OutcomeStatus.RESOLVED, bullOut4.status)
        assertEquals(-2.0, bullOut4.rawReturnPct!!, 1e-6)
        assertEquals(-2.0, bullOut4.directionalReturnPct!!, 1e-6)
        assertEquals(5.0, bullOut4.mfePct!!, 1e-6)
        assertEquals(-2.0, bullOut4.maePct!!, 1e-6)
        assertEquals(5.0, bullOut4.minutesToMfe!!, 1e-6)
        assertEquals(10.0, bullOut4.minutesToMae!!, 1e-6)
        assertTrue("SMPE_RATIO" in bullOut4.missingFields)

        // Verify NEUTRAL outcome has NO win/loss directionalReturnPct
        val neutOut4 = step4.updatedOutcomes.first { it.outcomeId == "out-local-r-neut-BTCUSDT-5m-${t0 + 2 * barMs + barMs - 1L}" }
        assertEquals(OutcomeStatus.RESOLVED, neutOut4.status)
        assertEquals(-2.0, neutOut4.rawReturnPct!!, 1e-6)
        assertNull("NEUTRAL rule must not impose directionalReturnPct", neutOut4.directionalReturnPct)

        // Any remaining active sessions transition cleanly to INTERRUPTED
        val interrupted = recorder.markActiveSessionsInterrupted()
        assertTrue(interrupted.updatedEvents.all { it.recordingStatus == RecordingStatus.INTERRUPTED })
        assertEquals(0, recorder.activeSessionCount())
    }

    @Test
    fun localRuleEventRecorder_bearishOutcomeInvertsReturnAndMfeMae() {
        val recorder = LocalRuleEventRecorder(BoundedRecordingConfig(preTriggerPoints = 1, postTriggerPoints = 1))
        val bearRule = makeRule(id = "r-bear", direction = RuleDirection.BEARISH, cooldownScans = 0, trackOutcomeMinutes = 5)

        recorder.onSnapshot(makeSnap(0, price = 100.0, struct = 80.0), listOf(bearRule))
        val res = recorder.onSnapshot(makeSnap(1, price = 94.0, struct = 50.0), listOf(bearRule))
        val bearOut = res.updatedOutcomes.first()
        assertEquals(OutcomeStatus.RESOLVED, bearOut.status)
        assertEquals(-6.0, bearOut.rawReturnPct!!, 1e-6)
        assertEquals(6.0, bearOut.directionalReturnPct!!, 1e-6)
        assertEquals(6.0, bearOut.mfePct!!, 1e-6)
        assertEquals(0.0, bearOut.maePct!!, 1e-6)
    }

    @Test
    fun mlHarvestStore_enforcesLowSpaceGuardAndRetentionPruning() {
        val tempDir: File = Files.createTempDirectory("dmiatrl2_harvest_test").toFile()
        try {
            val cfg = BoundedRecordingConfig(retentionDays = 7, minFreeSpaceMb = 500L)
            var fakeFreeBytes = 200L * 1_048_576L // 200 MB (< 500 MB)

            val store = LocalMlHarvestStore(
                archiveDir = tempDir,
                config = cfg,
                usableSpaceBytesProvider = { fakeFreeBytes }
            )
            val snap = makeSnap(0, price = 100.0, struct = 72.0)

            // 1. Blocked when free space < minFreeSpaceMb
            val blocked = store.appendSnapshot(snap)
            assertTrue(blocked is HarvestAppendResult.BlockedLowSpace)
            assertEquals(0, store.storageSummary().archiveFileCount)
            assertTrue(store.storageSummary().writeBlockedByLowSpace)

            // 2. Writes cleanly once space >= minFreeSpaceMb
            fakeFreeBytes = 2_000L * 1_048_576L
            val written = store.appendSnapshot(snap)
            assertTrue(written is HarvestAppendResult.Written)
            val f = File(tempDir, (written as HarvestAppendResult.Written).fileName)
            assertTrue(f.exists())
            val lines = f.readLines(Charsets.UTF_8)
            assertEquals(2, lines.size)
            assertTrue(lines[0].contains("observationId,symbol,timeframe"))
            assertTrue(lines[1].contains("DMIATRL2_LOCAL_ENGINE"))

            // 3. Pruning deletes archives strictly older than retentionDays (7d)
            val oldDate = "2024-01-01"
            val oldFile = File(tempDir, "ml_harvest_$oldDate.csv")
            oldFile.writeText("header\nrow\n")
            val pruned = store.pruneExpiredArchives(nowMs = snap.capturedAtMs)
            assertEquals(1, pruned)
            assertFalse(oldFile.exists())
            assertTrue(f.exists())
            assertEquals(1, store.storageSummary().archiveFileCount)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
