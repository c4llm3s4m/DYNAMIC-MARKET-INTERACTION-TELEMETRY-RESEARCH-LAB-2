package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.rules.ConditionGroup
import com.siam.dmiatrl2.core.rules.NumericCondition
import com.siam.dmiatrl2.core.rules.NumericField
import com.siam.dmiatrl2.core.rules.NumericOp
import com.siam.dmiatrl2.core.rules.RecordEventAction
import com.siam.dmiatrl2.core.rules.ResearchRuleMetadata
import com.siam.dmiatrl2.core.rules.ResearchRuleRecord
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.rules.TagEventAction
import com.siam.dmiatrl2.core.rules.TelemetryRule
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class TrajectoryBackfillTest {

    private val barMs = 15 * 60_000L
    private val t0 = 1_798_401_599_999L

    private fun snap(
        closeMs: Long,
        symbol: String = "BTCUSDT",
        tf: String = "15m",
        price: Double = 50_000.0,
        struct: Double = 70.0,
        prov: ObservationProvenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
        missing: List<String> = emptyList()
    ) = TelemetrySnapshot(
        observationId = "${prov.name}-$symbol-$tf-$closeMs",
        symbol = symbol,
        timeframe = tf,
        barOpenTimeMs = closeMs - barMs + 1L,
        barCloseTimeMs = closeMs,
        capturedAtMs = closeMs + 2_000L,
        captureLagMs = 2_000L,
        provenance = prov,
        availability = if (missing.isEmpty()) TelemetryAvailability.AVAILABLE else TelemetryAvailability.PARTIAL,
        schemaVersion = "dmiatrl2_local_v5",
        numericValues = mapOf(
            "LIVE_PRICE" to price,
            "STRUCT" to struct,
            "VOL_SCALE" to 1.0,
            "RAW_INTENSITY" to 2.0
        ),
        enumValues = mapOf("CONFIRMED_STAGE" to "EARLY BULL"),
        booleanValues = mapOf("IS_CLEAN_BULL" to true),
        missingFields = missing
    )

    private fun smokeRule() = ResearchRuleRecord(
        rule = TelemetryRule(
            id = "r-bf",
            name = "Backfill Rule",
            enabled = true,
            timeframeFilter = "15m",
            cooldownScans = 0,
            conditions = ConditionGroup(
                all = listOf(NumericCondition(NumericField.STRUCT, NumericOp.GTE, 60.0, lookbackScans = 0))
            ),
            actions = listOf(
                RecordEventAction("bf", preTriggerScans = 2, postTriggerScans = 2),
                TagEventAction("bf", trackOutcomeMinutes = 30)
            )
        ),
        metadata = ResearchRuleMetadata(revision = 1, direction = RuleDirection.NEUTRAL)
    )

    @Test
    fun coldPreBuffer_attachesPrePointsFromHydratedLookbackAndPersistedSnapshots() {
        // 1. Cold priorBuffer + hydrated lookbackBuffer attaches t-2 and t-1 directly at trigger time
        val recorder = LocalRuleEventRecorder(BoundedRecordingConfig(preTriggerPoints = 2, postTriggerPoints = 2))
        val prior = listOf(
            snap(t0 - 3 * barMs, price = 49_000.0, struct = 40.0),
            snap(t0 - 2 * barMs, price = 49_500.0, struct = 45.0, prov = ObservationProvenance.SCANNER_IMPORTED_ARCHIVE),
            snap(t0 - 1 * barMs, price = 49_800.0, struct = 50.0, prov = ObservationProvenance.DMIATRL2_LOCAL_ENGINE)
        )
        recorder.hydrateLookbackBuffer(prior)

        val step = recorder.onSnapshot(snap(t0, price = 50_000.0, struct = 72.0), listOf(smokeRule()))
        assertEquals(1, step.newlyTriggeredCount)
        val ev = step.updatedEvents.single()
        assertEquals(listOf(-2, -1, 0), ev.points.map { it.stepOffset })
        assertEquals(listOf(TrajectoryRole.PRE, TrajectoryRole.PRE, TrajectoryRole.TRIGGER), ev.points.map { it.role })
        assertEquals(ObservationProvenance.SCANNER_IMPORTED_ARCHIVE, ev.points[0].provenance)
        assertEquals(ObservationProvenance.DMIATRL2_LOCAL_ENGINE, ev.points[1].provenance)
        assertEquals(t0 - 2 * barMs, ev.points[0].timestampMs)
        assertEquals(t0 - 1 * barMs, ev.points[1].timestampMs)
        assertEquals(t0, ev.points[2].timestampMs)

        // 2. Direct helper strictly ignores future bars & duplicate timestamps
        val bareEvent = ev.copy(points = ev.points.filter { it.role == TrajectoryRole.TRIGGER })
        val merged = TrajectoryBackfillHelper.backfillPrePoints(
            bareEvent,
            listOf(
                snap(t0 + barMs, price = 55_000.0), // FUTURE bar -> MUST be excluded
                snap(t0, price = 50_000.0),         // t0 itself -> MUST be excluded
                snap(t0 - barMs, price = 49_800.0),
                snap(t0 - barMs, price = 49_800.0), // duplicate -> deduped
                snap(t0 - 2 * barMs, price = 49_500.0)
            )
        )
        assertEquals(listOf(-2, -1, 0), merged.points.map { it.stepOffset })
        assertEquals(listOf(t0 - 2 * barMs, t0 - barMs, t0), merged.points.map { it.timestampMs })
    }

    @Test
    fun postBackfill_attachesChronologicalPostRowsWithHonestProvenanceAndRespectsClosedCutoff() {
        val t0Pt = TrajectoryPoint(
            stepOffset = 0,
            role = TrajectoryRole.TRIGGER,
            timestampMs = t0,
            barOpenTimeMs = t0 - barMs + 1L,
            isClosed = true,
            price = 50_000.0,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = TelemetryAvailability.AVAILABLE,
            numericValues = mapOf("LIVE_PRICE" to 50_000.0, "STRUCT" to 72.0)
        )
        val interrupted = RecordedObservationEvent(
            eventId = "ev-int",
            ruleId = "r-bf",
            ruleRevision = 1,
            ruleName = "Backfill Rule",
            direction = RuleDirection.NEUTRAL,
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            triggerTimestampMs = t0,
            capturedAtMs = t0 + 1_000L,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = TelemetryAvailability.AVAILABLE,
            recordingStatus = RecordingStatus.INTERRUPTED,
            targetPrePoints = 2,
            targetPostPoints = 2,
            outcomeHorizonMinutes = 30,
            points = listOf(t0Pt)
        )

        val withPre = TrajectoryBackfillHelper.backfillPrePoints(
            interrupted,
            listOf(
                snap(t0 - 2 * barMs, price = 49_500.0, struct = 45.0),
                snap(t0 - barMs, price = 49_800.0, struct = 52.0)
            )
        )
        // nowMs is just past t+2 close, while t+3 is still unclosed -> t+3 excluded
        val nowMs = t0 + 2 * barMs + 10_000L
        val withPost = TrajectoryBackfillHelper.backfillPostPoints(
            event = withPre,
            postSnapshots = listOf(
                snap(t0 + barMs, price = 50_400.0, struct = 74.0, prov = ObservationProvenance.DMIATRL2_LOCAL_ENGINE),
                snap(
                    t0 + 2 * barMs,
                    price = 50_900.0,
                    struct = 78.0,
                    prov = ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED,
                    missing = listOf("MARK_INDEX_BASIS")
                ),
                snap(t0 + 3 * barMs, price = 51_500.0, prov = ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED)
            ),
            nowMs = nowMs
        )

        assertEquals(listOf(-2, -1, 0, 1, 2), withPost.points.map { it.stepOffset })
        assertEquals(
            listOf(TrajectoryRole.PRE, TrajectoryRole.PRE, TrajectoryRole.TRIGGER, TrajectoryRole.POST, TrajectoryRole.POST),
            withPost.points.map { it.role }
        )
        assertEquals("INTERRUPTED status must stay honest", RecordingStatus.INTERRUPTED, withPost.recordingStatus)
        assertEquals(ObservationProvenance.DMIATRL2_LOCAL_ENGINE, withPost.points[3].provenance)
        assertEquals(ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED, withPost.points[4].provenance)
        assertTrue(TrajectoryBackfillHelper.hasBackfilledPoints(withPost))
        assertTrue("MARK_INDEX_BASIS" in withPost.missingFields)
        assertFalse(withPost.points.any { it.timestampMs == t0 + 3 * barMs })
    }

    @Test
    fun scannerParityExporter_includesAllBackfilledPreAndPostRowsWithBackfilledHistorySource() {
        val t0Pt = TrajectoryPoint(
            stepOffset = 0,
            role = TrajectoryRole.TRIGGER,
            timestampMs = t0,
            barOpenTimeMs = t0 - barMs + 1L,
            isClosed = true,
            price = 50_000.0,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = TelemetryAvailability.AVAILABLE,
            numericValues = mapOf("LIVE_PRICE" to 50_000.0, "STRUCT" to 70.0)
        )
        val base = RecordedObservationEvent(
            eventId = "ev-csv",
            ruleId = "r-bf",
            ruleRevision = 1,
            ruleName = "Backfill Rule",
            direction = RuleDirection.NEUTRAL,
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            triggerTimestampMs = t0,
            capturedAtMs = t0 + 1_000L,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = TelemetryAvailability.AVAILABLE,
            recordingStatus = RecordingStatus.INTERRUPTED,
            targetPrePoints = 2,
            targetPostPoints = 2,
            outcomeHorizonMinutes = 30,
            points = listOf(t0Pt)
        )
        val full = TrajectoryBackfillHelper.backfillPostPoints(
            TrajectoryBackfillHelper.backfillPrePoints(
                base,
                listOf(snap(t0 - 2 * barMs, price = 49_000.0), snap(t0 - barMs, price = 49_500.0))
            ),
            listOf(
                snap(t0 + barMs, price = 50_500.0, prov = ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED),
                snap(t0 + 2 * barMs, price = 51_000.0, prov = ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED)
            ),
            nowMs = t0 + 5 * barMs
        )
        val outcome = TrackedOutcome(
            outcomeId = "out-ev-csv",
            eventId = "ev-csv",
            ruleId = "r-bf",
            ruleRevision = 1,
            ruleName = "Backfill Rule",
            direction = RuleDirection.NEUTRAL,
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            status = OutcomeStatus.RESOLVED,
            triggeredAtMs = t0,
            expiresAtMs = t0 + 2 * barMs,
            resolvedAtMs = t0 + 2 * barMs,
            entryPrice = 50_000.0,
            currentPrice = 51_000.0,
            exitPrice = 51_000.0,
            rawReturnPct = 2.0,
            directionalReturnPct = null,
            gapDetected = true
        )

        // 140-col single-outcome CSV
        val singleOut = ByteArrayOutputStream()
        assertEquals(5, ScannerParityExporter.exportSingleOutcomeCsv(outcome, full, singleOut, listOf(smokeRule())))
        val sLines = singleOut.toString(Charsets.UTF_8.name()).trimEnd().lines()
        val sHeaders = CsvLineParser.parseCsvLine(sLines[0])
        assertEquals(140, sHeaders.size)
        val sRows = sLines.drop(1).map { sHeaders.zip(CsvLineParser.parseCsvLine(it)).toMap() }
        assertEquals(listOf("t-2", "t-1", "t0", "t+1", "t+2"), sRows.map { it["scanLabel"] })
        assertTrue(sRows.all { it["historySource"] == "RECORDED_EVENT_BACKFILLED" })
        assertEquals("2", sRows[2]["preSummaryScanCount"])

        // 147-col bulk trajectories CSV
        val bulkOut = ByteArrayOutputStream()
        assertEquals(5, ScannerParityExporter.writeBulkTrajectoriesCsv(listOf(outcome), listOf(full), bulkOut, listOf(smokeRule())))
        val bLines = bulkOut.toString(Charsets.UTF_8.name()).trimEnd().lines()
        val bHeaders = CsvLineParser.parseCsvLine(bLines[0])
        assertEquals(147, bHeaders.size)
        val bRows = bLines.drop(1).map { bHeaders.zip(CsvLineParser.parseCsvLine(it)).toMap() }
        assertEquals(listOf("t-2", "t-1", "t0", "t+1", "t+2"), bRows.map { it["scanLabel"] })
        val trig = bRows[2]
        assertEquals("RECORDED_EVENT_BACKFILLED", trig["historySource"])
        assertEquals("2", trig["actualPreScans"])
        assertEquals("COMPLETE", trig["preCoverageStatus"])
        assertEquals("2", trig["actualPostScans"])
        assertEquals("COMPLETE", trig["postCoverageStatus"])
    }
}
