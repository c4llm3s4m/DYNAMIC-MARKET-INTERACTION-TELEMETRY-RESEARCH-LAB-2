package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.harvester.BoundedRecordingConfig
import com.siam.dmiatrl2.core.harvester.HarvestAppendResult
import com.siam.dmiatrl2.core.harvester.LocalMlHarvestStore
import com.siam.dmiatrl2.core.harvester.LocalRuleEventRecorder
import com.siam.dmiatrl2.core.harvester.OutcomeStatus
import com.siam.dmiatrl2.core.harvester.RecordedObservationEvent
import com.siam.dmiatrl2.core.harvester.RecordingStatus
import com.siam.dmiatrl2.core.harvester.RestrictedExporter
import com.siam.dmiatrl2.core.harvester.TrackedOutcome
import com.siam.dmiatrl2.core.harvester.TrajectoryPoint
import com.siam.dmiatrl2.core.harvester.TrajectoryRole
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.StreamingMlHarvestImporter
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class AuditRiskFixTest {

    private fun sampleSnapshot(
        barCloseMs: Long,
        capturedAtMs: Long = barCloseMs + 2_000L,
        livePrice: Double = 50_000.0,
        struct: Double = 75.0,
        includeBooleans: Boolean = true
    ) = TelemetrySnapshot(
        observationId = "local-BTCUSDT-5m-$barCloseMs",
        symbol = "BTCUSDT",
        timeframe = "5m",
        barOpenTimeMs = barCloseMs - 299_999L,
        barCloseTimeMs = barCloseMs,
        capturedAtMs = capturedAtMs,
        captureLagMs = capturedAtMs - barCloseMs,
        provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
        availability = TelemetryAvailability.PARTIAL,
        schemaVersion = "dmiatrl2_local_v5",
        numericValues = mapOf(
            "LIVE_PRICE" to livePrice,
            "STRUCT" to struct,
            "SMPE_RATIO" to 1.42,
            "VOL_SCALE" to 1.0,
            "RAW_INTENSITY" to 0.85,
            "MARK_INDEX_BASIS" to 0.03,
            "FUNDING_RATE" to 0.01
        ),
        enumValues = mapOf(
            "CONFIRMED_STAGE" to "EARLY BULL",
            "BEAR_SUB_STAGE" to "NONE",
            "OI_REGIME" to "NEW LONGS",
            "OI_20B_REGIME" to "NEW LONG EXPANSION",
            "FLOW_REGIME" to "EXPANSIVE BUYING",
            "CONSENSUS" to "STRONG BULLISH CONTINUATION",
            "INTENT" to "INITIATIVE BUYING",
            "TRADEABILITY_TIER" to "GOOD"
        ),
        booleanValues = if (includeBooleans) {
            mapOf("IS_CLEAN_BULL" to true, "IS_CHOPPY" to false)
        } else {
            emptyMap()
        },
        missingFields = listOf("TACT")
    )

    @Test
    fun ruleValidatorAndEvaluator_failLoudlyOnDeltaOperators() {
        for (op in listOf(ConditionOp.DELTA_GTE, ConditionOp.DELTA_LTE)) {
            val rule = ResearchRule(
                id = "r-delta-$op",
                name = "Delta Test",
                enabled = true,
                groups = listOf(
                    RuleConditionGroup(
                        id = "g1",
                        conditions = listOf(
                            RuleCondition(
                                fieldId = "STRUCT",
                                fieldType = FieldValueType.NUMBER,
                                op = op,
                                numericValue = 10.0,
                                lookbackScans = 3
                            )
                        )
                    )
                )
            )
            val validation = RuleValidator.validate(rule)
            assertFalse("Validator must reject $op", validation.isValid)
            assertTrue(
                "Error must mention lookbackScans / not yet implemented",
                validation.errors.any { it.contains("lookbackScans") && it.contains(op.name) }
            )
            val eval = ResearchRuleEvaluator.evaluate(rule, sampleSnapshot(1_735_200_299_999L, struct = 80.0))
            assertFalse("Evaluator must never silently compare raw level for $op", eval.matched)
        }
    }

    @Test
    fun mlHarvestStore_deduplicatesClosedBarsAcrossRestartAndWritesHonestBooleans() {
        val dir = Files.createTempDirectory("dmiatrl2_dedup_test").toFile()
        try {
            val closeMs = 1_735_200_299_999L
            val store1 = LocalMlHarvestStore(dir, usableSpaceBytesProvider = { 5_000L * 1_048_576L })
            assertTrue("IS_CLEAN_BULL" in store1.headerCols)
            assertTrue("IS_DEAD_MARKET" in store1.headerCols)

            val first = store1.appendSnapshot(sampleSnapshot(closeMs, livePrice = 50_000.0, includeBooleans = true))
            assertTrue(first is HarvestAppendResult.Written)

            // Same closed bar polled 30s later with drifting live price MUST be skipped
            val dupSameInstance = store1.appendSnapshot(sampleSnapshot(closeMs, capturedAtMs = closeMs + 32_000L, livePrice = 50_150.0))
            assertTrue(dupSameInstance is HarvestAppendResult.SkippedDuplicate)

            // Fresh store instance simulating process restart must hydrate seen keys from CSV
            val store2 = LocalMlHarvestStore(dir, usableSpaceBytesProvider = { 5_000L * 1_048_576L })
            val dupAfterRestart = store2.appendSnapshot(sampleSnapshot(closeMs, capturedAtMs = closeMs + 62_000L, livePrice = 50_220.0))
            assertTrue(dupAfterRestart is HarvestAppendResult.SkippedDuplicate)

            // Next closed bar writes cleanly with missing booleans left blank (NOT coerced to false)
            val nextCloseMs = closeMs + 300_000L
            val second = store2.appendSnapshot(sampleSnapshot(nextCloseMs, includeBooleans = false))
            assertTrue(second is HarvestAppendResult.Written)

            val csvFile = File(dir, (first as HarvestAppendResult.Written).fileName)
            val lines = csvFile.readLines(Charsets.UTF_8)
            assertEquals("Header + exactly 2 unique closed bars", 3, lines.size)

            val headers = StreamingMlHarvestImporter.parseCsvLine(lines[0])
            val row1 = StreamingMlHarvestImporter.parseCsvLine(lines[1])
            val row2 = StreamingMlHarvestImporter.parseCsvLine(lines[2])
            val cleanBullIdx = headers.indexOf("IS_CLEAN_BULL")
            val choppyIdx = headers.indexOf("IS_CHOPPY")
            val deadIdx = headers.indexOf("IS_DEAD_MARKET")
            assertEquals("true", row1[cleanBullIdx])
            assertEquals("false", row1[choppyIdx])
            assertEquals("", row1[deadIdx]) // missing -> blank, never "false"
            assertEquals("", row2[cleanBullIdx]) // missing -> blank, never "false"
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun restrictedExporter_includesAllNumericsEnumsBooleansAndOutcomeMfeMae() {
        val snap = sampleSnapshot(1_735_200_299_999L)
        val ev = RecordedObservationEvent(
            eventId = "ev-1", ruleId = "r1", ruleName = "Bull Rule", direction = RuleDirection.BULLISH,
            symbol = "BTCUSDT", timeframe = ChartTimeframe.M5,
            triggerTimestampMs = snap.barCloseTimeMs, capturedAtMs = snap.capturedAtMs,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = TelemetryAvailability.PARTIAL,
            recordingStatus = RecordingStatus.COMPLETE,
            points = listOf(
                TrajectoryPoint(
                    stepOffset = 0, role = TrajectoryRole.TRIGGER, timestampMs = snap.barCloseTimeMs,
                    barOpenTimeMs = snap.barOpenTimeMs, isClosed = true, price = 50_000.0,
                    provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
                    availability = TelemetryAvailability.PARTIAL,
                    numericValues = snap.numericValues, enumValues = snap.enumValues,
                    booleanValues = snap.booleanValues, missingFields = snap.missingFields
                )
            )
        )
        val outcome = TrackedOutcome(
            outcomeId = "out-ev-1", eventId = "ev-1", ruleId = "r1", ruleRevision = 1,
            direction = RuleDirection.BULLISH, symbol = "BTCUSDT", timeframe = ChartTimeframe.M5,
            status = OutcomeStatus.RESOLVED, triggeredAtMs = snap.barCloseTimeMs,
            expiresAtMs = snap.barCloseTimeMs + 600_000L, entryPrice = 50_000.0, currentPrice = 50_500.0,
            exitPrice = 50_500.0, rawReturnPct = 1.0, directionalReturnPct = 1.0,
            mfePct = 2.5, maePct = -0.5, minutesToMfe = 4.0, minutesToMae = 1.0
        )

        val trajOut = ByteArrayOutputStream()
        assertEquals(1, RestrictedExporter.exportTrajectoriesCsv(listOf(ev), trajOut, listOf(outcome)))
        val trajLines = trajOut.toString(Charsets.UTF_8.name()).trim().lines()
        val trajHeaders = StreamingMlHarvestImporter.parseCsvLine(trajLines[0])
        val trajRow = StreamingMlHarvestImporter.parseCsvLine(trajLines[1])
        for (col in listOf(
            "SMPE_RATIO", "VOL_SCALE", "RAW_INTENSITY", "MARK_INDEX_BASIS", "FUNDING_RATE",
            "BEAR_SUB_STAGE", "OI_20B_REGIME", "CONSENSUS", "INTENT", "TRADEABILITY_TIER",
            "IS_CLEAN_BULL", "IS_DEAD_MARKET", "SQUEEZE_RISK", "mfePct", "maePct", "minutesToMfe", "minutesToMae"
        )) {
            assertTrue("Trajectory CSV missing column $col", col in trajHeaders)
        }
        assertEquals("2.5", trajRow[trajHeaders.indexOf("mfePct")])
        assertEquals("-0.5", trajRow[trajHeaders.indexOf("maePct")])
        assertEquals("true", trajRow[trajHeaders.indexOf("IS_CLEAN_BULL")])
        assertEquals("", trajRow[trajHeaders.indexOf("IS_DEAD_MARKET")])

        val harvestOut = ByteArrayOutputStream()
        assertEquals(1, RestrictedExporter.exportMlHarvestSnapshotsCsv(listOf(snap), harvestOut))
        val hLines = harvestOut.toString(Charsets.UTF_8.name()).trim().lines()
        val hHeaders = StreamingMlHarvestImporter.parseCsvLine(hLines[0])
        val hRow = StreamingMlHarvestImporter.parseCsvLine(hLines[1])
        for (col in listOf(
            "MARK_INDEX_BASIS", "FUNDING_RATE", "BEAR_SUB_STAGE", "OI_20B_REGIME",
            "IS_CLEAN_BULL", "IS_DEAD_MARKET", "HAS_SQUEEZE_RISK"
        )) {
            assertTrue("ML Harvest export CSV missing column $col", col in hHeaders)
        }
        assertEquals("0.03", hRow[hHeaders.indexOf("MARK_INDEX_BASIS")])
        assertEquals("true", hRow[hHeaders.indexOf("IS_CLEAN_BULL")])
        assertEquals("", hRow[hHeaders.indexOf("IS_DEAD_MARKET")])
    }

    @Test
    fun localRuleEventRecorder_enforcesSamplingIntervalMsForPostTriggerPoints() {
        val t0 = 1_735_200_000_000L
        val recorder = LocalRuleEventRecorder(
            BoundedRecordingConfig(preTriggerPoints = 0, postTriggerPoints = 2, samplingIntervalMs = 60_000L)
        )
        val rule = ResearchRule(
            id = "r-int", name = "Interval Rule", enabled = true,
            direction = RuleDirection.NEUTRAL, cooldownScans = 3, trackOutcomeMinutes = 10,
            groups = listOf(
                RuleConditionGroup(
                    conditions = listOf(
                        RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.GTE, numericValue = 70.0)
                    )
                )
            )
        )

        val trig = recorder.onSnapshot(sampleSnapshot(t0, struct = 80.0), listOf(rule))
        assertEquals(1, trig.newlyTriggeredCount)

        // +20s (< 60s samplingIntervalMs) -> MUST NOT append POST point
        val tooSoon = recorder.onSnapshot(sampleSnapshot(t0 + 20_000L, struct = 72.0), listOf(rule))
        assertTrue(tooSoon.updatedEvents.isEmpty())

        // +60s (>= 60s samplingIntervalMs) -> appends POST t+1
        val ok1 = recorder.onSnapshot(sampleSnapshot(t0 + 60_000L, struct = 65.0), listOf(rule))
        assertEquals(1, ok1.updatedEvents.size)
        assertEquals(listOf(0, 1), ok1.updatedEvents[0].points.map { it.stepOffset })
        assertEquals(RecordingStatus.COLLECTING, ok1.updatedEvents[0].recordingStatus)

        // +120s -> appends POST t+2 and marks COMPLETE
        val ok2 = recorder.onSnapshot(sampleSnapshot(t0 + 120_000L, struct = 60.0), listOf(rule))
        assertEquals(listOf(0, 1, 2), ok2.updatedEvents[0].points.map { it.stepOffset })
        assertEquals(RecordingStatus.COMPLETE, ok2.updatedEvents[0].recordingStatus)
    }

    @Test
    fun chartScreen_hasNoLastCapturedSnapshotFallback() {
        val candidates = listOf(
            File("src/main/java/com/siam/dmiatrl2/ui/chart/ChartScreen.kt"),
            File("app/src/main/java/com/siam/dmiatrl2/ui/chart/ChartScreen.kt")
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("ChartScreen.kt must exist", file)
        val src = file!!.readText(Charsets.UTF_8)
        assertFalse("ChartScreen must never fall back to state.lastCapturedSnapshot", src.contains("lastCapturedSnapshot"))
    }

    @Test
    fun restartSafety_preventsReTriggerOnSameClosedBarAndPreservesPriorEventConfig() {
        val t0 = 1_735_200_299_999L
        val rule = ResearchRule(
            id = "r-restart", name = "Restart Rule", enabled = true,
            direction = RuleDirection.BULLISH, cooldownScans = 2, trackOutcomeMinutes = 15,
            groups = listOf(
                RuleConditionGroup(
                    conditions = listOf(
                        RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.GTE, numericValue = 70.0)
                    )
                )
            )
        )

        val recorder1 = LocalRuleEventRecorder(
            BoundedRecordingConfig(preTriggerPoints = 3, postTriggerPoints = 4, samplingIntervalMs = 30_000L)
        )
        val first = recorder1.onSnapshot(sampleSnapshot(t0, struct = 82.0), listOf(rule))
        assertEquals(1, first.newlyTriggeredCount)
        val ev1 = first.updatedEvents.single()
        assertEquals(3, ev1.targetPrePoints)
        assertEquals(4, ev1.targetPostPoints)
        assertEquals(30_000L, ev1.samplingIntervalMs)
        assertEquals(15, ev1.outcomeHorizonMinutes)

        // Export state simulating persistence before process kill
        val savedBarCloses = recorder1.exportLastEvaluatedBarClose()
        val savedCooldowns = recorder1.exportCooldownRemaining()

        // Fresh recorder simulating restart + changed global recording defaults
        val recorder2 = LocalRuleEventRecorder(
            BoundedRecordingConfig(preTriggerPoints = 1, postTriggerPoints = 1, samplingIntervalMs = 5_000L)
        )
        recorder2.restoreState(savedBarCloses, savedCooldowns, existingEventIds = listOf(ev1.eventId))

        // Same closed bar re-processed after restart -> MUST NOT re-trigger
        val replaySameBar = recorder2.onSnapshot(sampleSnapshot(t0, capturedAtMs = t0 + 45_000L, struct = 85.0), listOf(rule))
        assertEquals(0, replaySameBar.newlyTriggeredCount)
        assertTrue(replaySameBar.updatedEvents.isEmpty())

        // Changing global config never mutates ev1 metadata; next eligible event uses new config
        assertEquals(4, ev1.targetPostPoints)
        assertEquals(30_000L, ev1.samplingIntervalMs)
        assertEquals(15, ev1.outcomeHorizonMinutes)

        // Even if watermark wasn't present, knownEventIds blocks overwriting the same trigger identity
        val recorder3 = LocalRuleEventRecorder()
        recorder3.restoreState(emptyMap(), emptyMap(), existingEventIds = listOf(ev1.eventId))
        val blockedById = recorder3.onSnapshot(sampleSnapshot(t0, struct = 90.0), listOf(rule))
        assertEquals(0, blockedById.newlyTriggeredCount)
        assertEquals(1, blockedById.conflictsSkippedCount)
    }

    @Test
    fun outcomeRecovery_handlesBeforeHorizonAfterHorizonAndIrrecoverable() {
        val t0 = 1_735_200_000_000L
        val horizonMs = 15 * 60_000L

        val beforeHorizon = TrackedOutcome(
            outcomeId = "out-before", eventId = "ev-before", ruleId = "r1", ruleRevision = 1,
            direction = RuleDirection.BULLISH, symbol = "BTCUSDT", timeframe = ChartTimeframe.M5,
            status = OutcomeStatus.PENDING, triggeredAtMs = t0, expiresAtMs = t0 + horizonMs,
            entryPrice = 50_000.0, currentPrice = 50_000.0, lastObservedAtMs = t0
        )
        val afterHorizon = TrackedOutcome(
            outcomeId = "out-after", eventId = "ev-after", ruleId = "r1", ruleRevision = 1,
            direction = RuleDirection.BULLISH, symbol = "ETHUSDT", timeframe = ChartTimeframe.M5,
            status = OutcomeStatus.PENDING, triggeredAtMs = t0, expiresAtMs = t0 + horizonMs,
            entryPrice = 3_000.0, currentPrice = 3_000.0, lastObservedAtMs = t0
        )
        val irrecoverable = TrackedOutcome(
            outcomeId = "out-bad", eventId = "ev-bad", ruleId = "r1", ruleRevision = 1,
            direction = RuleDirection.BULLISH, symbol = "SOLUSDT", timeframe = ChartTimeframe.M5,
            status = OutcomeStatus.PENDING, triggeredAtMs = t0, expiresAtMs = t0, // invalid horizon
            entryPrice = 0.0, currentPrice = 0.0
        )

        // 1. Restart BEFORE horizon (+10m downtime > 1.5 * 5m -> gapDetected = true, stays PENDING)
        val rBefore = LocalRuleEventRecorder()
        val chBefore = rBefore.restorePendingOutcomes(listOf(beforeHorizon, irrecoverable), nowMs = t0 + 10 * 60_000L)
        assertEquals(2, chBefore.size)
        val badUpdated = chBefore.first { it.outcomeId == "out-bad" }
        assertEquals(OutcomeStatus.INCOMPLETE, badUpdated.status)
        assertNotNull(badUpdated.incompleteReason)
        val resumedBefore = chBefore.first { it.outcomeId == "out-before" }
        assertEquals(OutcomeStatus.PENDING, resumedBefore.status)
        assertTrue(resumedBefore.gapDetected)
        assertEquals(1, rBefore.activeOutcomeCount())

        // Resolve resumed outcome at +16m using genuine observation -> preserves gapDetected honesty
        val resStep = rBefore.onSnapshot(sampleSnapshot(t0 + 16 * 60_000L, livePrice = 50_500.0), emptyList())
        val resolvedBefore = resStep.updatedOutcomes.single { it.outcomeId == "out-before" }
        assertEquals(OutcomeStatus.RESOLVED, resolvedBefore.status)
        assertTrue(resolvedBefore.gapDetected)
        assertEquals(1.0, resolvedBefore.directionalReturnPct!!, 1e-6)

        // 2. Restart AFTER horizon (+30m > 15m) -> flags gap & unobserved intermediate extremes
        val rAfter = LocalRuleEventRecorder()
        val chAfter = rAfter.restorePendingOutcomes(listOf(afterHorizon), nowMs = t0 + 30 * 60_000L)
        val resumedAfter = chAfter.single()
        assertEquals(OutcomeStatus.PENDING, resumedAfter.status)
        assertTrue(resumedAfter.gapDetected)
        assertTrue(resumedAfter.coverageNote!!.contains("after horizon", ignoreCase = true))

        val ethSnap = sampleSnapshot(t0 + 30 * 60_000L, livePrice = 3_060.0).copy(symbol = "ETHUSDT")
        val afterStep = rAfter.onSnapshot(ethSnap, emptyList())
        val resolvedAfter = afterStep.updatedOutcomes.single { it.outcomeId == "out-after" }
        assertEquals(OutcomeStatus.RESOLVED, resolvedAfter.status)
        assertTrue(resolvedAfter.gapDetected)
        assertEquals(2.0, resolvedAfter.directionalReturnPct!!, 1e-6)
    }
}
