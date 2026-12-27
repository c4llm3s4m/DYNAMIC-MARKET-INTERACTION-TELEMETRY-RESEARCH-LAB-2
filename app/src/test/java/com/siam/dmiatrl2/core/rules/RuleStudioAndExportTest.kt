package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.harvester.AllowedExportType
import com.siam.dmiatrl2.core.harvester.OutcomeCalculator
import com.siam.dmiatrl2.core.harvester.RecordedObservationEvent
import com.siam.dmiatrl2.core.harvester.RecordingStatus
import com.siam.dmiatrl2.core.harvester.RestrictedExporter
import com.siam.dmiatrl2.core.harvester.TrajectoryPoint
import com.siam.dmiatrl2.core.harvester.TrajectoryRole
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class RuleStudioAndExportTest {

    @Test
    fun `Method 1 JSON Editor roundtrips canonical TelemetryRule and validates errors`() {
        val rule = TelemetryRule(
            id = "r1",
            name = "Struct High",
            timeframeFilter = ChartTimeframe.M15.apiValue,
            conditions = ConditionGroup(
                all = listOf(NumericCondition(NumericField.STRUCT, NumericOp.GTE, 65.0))
            )
        )
        val encoded = RuleJsonCodec.encode(rule)
        val decoded = RuleJsonCodec.decode(encoded).getOrThrow()
        assertEquals(rule.name, decoded.name)
        assertEquals(ChartTimeframe.M15, decoded.resolvedTimeframeScope())
        assertTrue(RuleValidator.validate(decoded).isValid)

        val invalid = rule.copy(name = "", conditions = ConditionGroup())
        assertFalse(RuleValidator.validate(invalid).isValid)
    }

    @Test
    fun `Trajectory Row seeds lean opt-in picker preserving exact step provenance`() {
        val tMinus3 = TrajectoryPoint(
            stepOffset = -3,
            role = TrajectoryRole.PRE,
            timestampMs = 1_700_000_000_000L,
            barOpenTimeMs = 1_700_000_000_000L,
            isClosed = true,
            price = 50_000.0,
            provenance = ObservationProvenance.SCANNER_IPC_LIVE,
            availability = TelemetryAvailability.PARTIAL,
            numericValues = mapOf(
                "STRUCT" to 71.0,
                "OI_DELTA_PCT" to 1.4,
                "DELTA_PCT" to 12.0,
                "NON_EXISTENT_FIELD" to 99.0,
                "NAN_BAD" to Double.NaN
            ),
            enumValues = mapOf("CONFIRMED_STAGE" to "EARLY BULL"),
            booleanValues = mapOf("IS_CLEAN_BULL" to true),
            missingFields = listOf("SMPE_RATIO")
        )
        val session = LeanTelemetryDraftBuilder.sessionFromTrajectoryPoint(
            point = tMinus3,
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M5,
            eventId = "evt-42"
        )
        val availIds = session.candidates.filter { it.available }.map { it.spec.id }.toSet()
        assertTrue("STRUCT" in availIds)
        assertTrue("OI_DELTA_PCT" in availIds)
        assertTrue("DELTA_PCT" in availIds)
        assertTrue("CONFIRMED_STAGE" in availIds)
        assertTrue("IS_CLEAN_BULL" in availIds)
        assertFalse("Missing SMPE_RATIO must never be selectable", "SMPE_RATIO" in availIds)
        assertFalse("Unsupported field must never be selectable", "NON_EXISTENT_FIELD" in availIds)
        assertFalse("NaN field must never be selectable", "NAN_BAD" in availIds)

        val draft = LeanTelemetryDraftBuilder.buildRuleRecord(
            session = session,
            checkedFieldIds = setOf("STRUCT", "OI_DELTA_PCT", "CONFIRMED_STAGE"),
            direction = RuleDirection.BEARISH
        )
        assertFalse("Draft must ALWAYS start disabled", draft.enabled)
        assertEquals(AuthoringPath.TELEMETRY_SELECTION, draft.authoringPath)
        assertEquals(RuleDirection.BEARISH, draft.direction)
        assertEquals("t-3", draft.metadata.provenance?.relativeStepLabel)
        assertEquals("evt-42", draft.metadata.provenance?.sourceObservationId)
        assertEquals(3, draft.rule.conditions.all.size)
        assertTrue(RuleValidator.validate(draft.rule).isValid)
    }

    @Test
    fun `OutcomeCalculator keeps NEUTRAL unbiased without directional sign`() {
        val bull = OutcomeCalculator.compute(100.0, 105.0, 98.0, 107.0, RuleDirection.BULLISH)!!
        assertEquals(5.0, bull.directionalReturnPct!!, 1e-6)
        assertEquals(7.0, bull.mfePct!!, 1e-6)
        assertEquals(-2.0, bull.maePct!!, 1e-6)

        val bear = OutcomeCalculator.compute(100.0, 95.0, 92.0, 103.0, RuleDirection.BEARISH)!!
        assertEquals(5.0, bear.directionalReturnPct!!, 1e-6)
        assertEquals(8.0, bear.mfePct!!, 1e-6)
        assertEquals(-3.0, bear.maePct!!, 1e-6)

        val neutral = OutcomeCalculator.compute(100.0, 104.0, 97.0, 106.0, RuleDirection.NEUTRAL)!!
        assertEquals(4.0, neutral.rawReturnPct, 1e-6)
        assertNull("NEUTRAL must not impose directional win/loss return", neutral.directionalReturnPct)
    }

    @Test
    fun `RestrictedExporter allows ONLY Trajectory export after ML Harvest removal`() {
        assertEquals(
            listOf(AllowedExportType.TRAJECTORY_EXPORT),
            RestrictedExporter.allowedTypes
        )
        val ev = RecordedObservationEvent(
            eventId = "e1",
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M5,
            triggerTimestampMs = 1000L,
            capturedAtMs = 1000L,
            provenance = ObservationProvenance.SCANNER_IPC_LIVE,
            availability = TelemetryAvailability.PARTIAL,
            recordingStatus = RecordingStatus.COMPLETE,
            points = listOf(
                TrajectoryPoint(0, TrajectoryRole.TRIGGER, 1000L, 1000L, true, 50_000.0, ObservationProvenance.SCANNER_IPC_LIVE, TelemetryAvailability.PARTIAL, numericValues = mapOf("STRUCT" to 70.0), missingFields = listOf("SMPE_RATIO"))
            )
        )
        val out = ByteArrayOutputStream()
        val count = RestrictedExporter.exportTrajectoriesCsv(listOf(ev), out)
        assertEquals(1, count)
        val csv = out.toString(Charsets.UTF_8.name())
        assertTrue(csv.contains("SCANNER_IPC_LIVE"))
        assertTrue(csv.contains("SMPE_RATIO"))
    }
}
