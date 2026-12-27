package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.harvester.BoundedRecordingConfig
import com.siam.dmiatrl2.core.harvester.CsvLineParser
import com.siam.dmiatrl2.core.harvester.LocalRuleEventRecorder
import com.siam.dmiatrl2.core.harvester.OutcomeStatus
import com.siam.dmiatrl2.core.harvester.RecordedObservationEvent
import com.siam.dmiatrl2.core.harvester.RecordingStatus
import com.siam.dmiatrl2.core.harvester.ScannerParityExporter
import com.siam.dmiatrl2.core.harvester.TrackedOutcome
import com.siam.dmiatrl2.core.harvester.TrajectoryPoint
import com.siam.dmiatrl2.core.harvester.TrajectoryRole
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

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
    fun ruleValidatorAndEvaluator_requireLookbackAndComputeDeltasHonestly() {
        for (op in listOf(NumericOp.DELTA_GTE, NumericOp.DELTA_LTE)) {
            val badRule = TelemetryRule(
                id = "r-delta-bad-$op",
                name = "Delta Zero Lookback",
                enabled = true,
                conditions = ConditionGroup(
                    all = listOf(NumericCondition(field = NumericField.STRUCT, op = op, value = 10.0, lookbackScans = 0))
                )
            )
            val badValidation = RuleValidator.validate(badRule)
            assertFalse("Validator must reject $op with lookbackScans=0", badValidation.isValid)
            assertTrue(badValidation.errors.any { it.contains("lookbackScans") && it.contains(op.name) })

            val rule = TelemetryRule(
                id = "r-delta-$op",
                name = "Delta Test",
                enabled = true,
                conditions = ConditionGroup(
                    all = listOf(NumericCondition(field = NumericField.STRUCT, op = op, value = 10.0, lookbackScans = 1))
                )
            )
            assertTrue(RuleValidator.validate(rule).isValid)
            // Single bar has no lookback -> must fail honestly instead of comparing raw level
            val eval = ResearchRuleEvaluator.evaluate(rule, listOf(sampleSnapshot(1_735_200_299_999L, struct = 80.0)))
            assertFalse("Evaluator must never silently compare raw level for $op", eval.matched)
        }
    }

    @Test
    fun scannerParityExporter_includesAllNumericsEnumsBooleansAndOutcomeMfeMae() {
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

        val singleOut = ByteArrayOutputStream()
        assertEquals(1, ScannerParityExporter.exportSingleOutcomeCsv(outcome, ev, singleOut))
        val singleLines = singleOut.toString(Charsets.UTF_8.name()).trim().lines()
        val singleHeaders = CsvLineParser.parseCsvLine(singleLines[0])
        val singleRow = CsvLineParser.parseCsvLine(singleLines[1])
        assertEquals(140, singleHeaders.size)
        assertEquals(140, singleRow.size)
        for (col in listOf(
            "smpeRatio", "volScale", "rawIntensityYardstick", "markIndexBasisPct", "fundingRatePct",
            "bearSubStage", "oiRegime20", "consensusState", "intentState", "tradeabilityTier",
            "isCleanBull", "isDeadMarket", "maxFavorableExcursionPct", "maxAdverseExcursionPct",
            "minutesToMfe", "minutesToMae"
        )) {
            assertTrue("Single trajectory CSV missing column $col", col in singleHeaders)
        }
        assertEquals("2.5000", singleRow[singleHeaders.indexOf("maxFavorableExcursionPct")])
        assertEquals("-0.5000", singleRow[singleHeaders.indexOf("maxAdverseExcursionPct")])
        assertEquals("4.0000", singleRow[singleHeaders.indexOf("minutesToMfe")])
        assertEquals("1.0000", singleRow[singleHeaders.indexOf("minutesToMae")])
        assertEquals("true", singleRow[singleHeaders.indexOf("isCleanBull")])
        assertEquals("", singleRow[singleHeaders.indexOf("isDeadMarket")])
    }

    @Test
    fun localRuleEventRecorder_enforcesSamplingIntervalMsForPostTriggerPoints() {
        val t0 = 1_735_200_000_000L
        val recorder = LocalRuleEventRecorder(
            BoundedRecordingConfig(preTriggerPoints = 0, postTriggerPoints = 2, samplingIntervalMs = 60_000L)
        )
        val rule = ResearchRuleRecord(
            rule = TelemetryRule(
                id = "r-int", name = "Interval Rule", enabled = true, cooldownScans = 3,
                conditions = ConditionGroup(all = listOf(NumericCondition(NumericField.STRUCT, NumericOp.GTE, 70.0))),
                actions = listOf(RecordEventAction("INT"), TagEventAction("INT", trackOutcomeMinutes = 10))
            ),
            metadata = ResearchRuleMetadata(direction = RuleDirection.NEUTRAL)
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
        val rule = ResearchRuleRecord(
            rule = TelemetryRule(
                id = "r-restart", name = "Restart Rule", enabled = true, cooldownScans = 2,
                conditions = ConditionGroup(all = listOf(NumericCondition(NumericField.STRUCT, NumericOp.GTE, 70.0))),
                actions = listOf(RecordEventAction("RST"), TagEventAction("RST", trackOutcomeMinutes = 15))
            ),
            metadata = ResearchRuleMetadata(direction = RuleDirection.BULLISH)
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
