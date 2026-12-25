package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartObservationRecord
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.harvester.OutcomeStatus
import com.siam.dmiatrl2.core.harvester.RecordedObservationEvent
import com.siam.dmiatrl2.core.harvester.RecordingStatus
import com.siam.dmiatrl2.core.harvester.ResearchFilterState
import com.siam.dmiatrl2.core.harvester.ResearchListFilters
import com.siam.dmiatrl2.core.harvester.ScannerHarvesterMapper
import com.siam.dmiatrl2.core.harvester.TrackedOutcome
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Stage1WorkflowTest {

    private fun snap(
        id: String,
        symbol: String,
        tf: String,
        closeMs: Long,
        struct: Double?,
        oiDelta: Double? = 1.0
    ): TelemetrySnapshot {
        val nums = LinkedHashMap<String, Double>()
        if (struct != null) nums["STRUCT"] = struct
        if (oiDelta != null) nums["OI_DELTA_PCT"] = oiDelta
        return TelemetrySnapshot(
            observationId = id,
            symbol = symbol,
            timeframe = tf,
            barOpenTimeMs = closeMs - 300_000L,
            barCloseTimeMs = closeMs,
            capturedAtMs = closeMs + 1_000L,
            captureLagMs = 1_000L,
            provenance = ObservationProvenance.SCANNER_IMPORTED_ARCHIVE,
            availability = if (struct == null || oiDelta == null) TelemetryAvailability.PARTIAL else TelemetryAvailability.AVAILABLE,
            schemaVersion = "ml_harvest_v4",
            numericValues = nums
        )
    }

    @Test
    fun `EvaluationRunner tracks multi-symbol matches, missing-field skips, and cooldownScans`() {
        val rule = ResearchRule(
            id = "r-eval",
            name = "High Struct",
            enabled = false, // Disabled draft should still replay without mutating
            direction = RuleDirection.BULLISH,
            cooldownScans = 2,
            groups = listOf(
                RuleConditionGroup(
                    conditions = listOf(
                        RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.GTE, numericValue = 70.0)
                    )
                )
            )
        )
        val rows = listOf(
            snap("b1", "BTCUSDT", "5m", 1_000_000L, 75.0), // match #1 (idx 0)
            snap("b2", "BTCUSDT", "5m", 1_300_000L, 80.0), // suppressed by cooldown (idx 1, delta=1<=2)
            snap("b3", "BTCUSDT", "5m", 1_600_000L, 72.0), // suppressed by cooldown (idx 2, delta=2<=2)
            snap("b4", "BTCUSDT", "5m", 1_900_000L, 74.0), // match #2 (idx 3, delta=3>2)
            snap("b5", "BTCUSDT", "5m", 2_200_000L, null), // missing STRUCT -> skipped
            snap("e1", "ETHUSDT", "15m", 1_000_000L, 82.0) // match #3 (different symbol/TF)
        )

        val report = RuleEvaluationRunner.evaluateSnapshots(rule, rows, EvaluationSource.PERSISTED_HARVEST)
        assertFalse("Original draft must remain disabled", rule.enabled)
        assertEquals(6, report.totalRowsScanned)
        assertEquals(3, report.matches.size)
        assertEquals(2, report.suppressedByCooldown)
        assertEquals(1, report.skippedDueToMissingFields)
        assertEquals(2, report.matchesBySymbol["BTCUSDT"])
        assertEquals(1, report.matchesBySymbol["ETHUSDT"])
        assertEquals(2, report.matchesByTimeframe["5m"])
        assertEquals(1, report.matchesByTimeframe["15m"])
        assertEquals(1, report.missingFieldCounts["STRUCT"])
    }

    @Test
    fun `parseOutcomesCsv extracts MFE, MAE, excursion timing, coverage, and keeps NEUTRAL raw`() {
        val csv = """
            id,ruleId,ruleName,symbol,timeframe,triggeredAtMs,targetAtMs,isResolved,entryPrice,resolvedPrice,forwardReturnPct,expectedSide,directionalReturnPct,resolvedAtMs,maxFavorableExcursionPct,maxAdverseExcursionPct,mfeAtMs,maeAtMs,oiDeltaPct,closedDeltaPct,effortRatio,volScale
            o1,r1,Breakout,BTCUSDT,5m,1000000,4600000,true,50000.0,51000.0,2.0,LONG,2.0,4600000,3.2,-0.8,2200000,1600000,1.2,,1.5,
            o2,r2,Range Test,ETHUSDT,15m,1000000,4600000,true,3000.0,3090.0,3.0,,3.0,4600000,,,,,0.5,2.0,1.1,1.0
        """.trimIndent()

        val parsed = ScannerHarvesterMapper.parseOutcomesCsv(csv)
        assertEquals(2, parsed.size)

        val bull = parsed[0]
        assertEquals("Breakout", bull.ruleName)
        assertEquals(RuleDirection.BULLISH, bull.direction)
        assertEquals(2.0, bull.directionalReturnPct!!, 1e-6)
        assertEquals(3.2, bull.mfePct!!, 1e-6)
        assertEquals(-0.8, bull.maePct!!, 1e-6)
        assertEquals(20.0, bull.minutesToMfe!!, 1e-6)
        assertEquals(10.0, bull.minutesToMae!!, 1e-6)
        assertTrue("closedDeltaPct" in bull.missingFields)
        assertTrue("volScale" in bull.missingFields)
        assertFalse("MFE" in bull.missingFields)

        val neutral = parsed[1]
        assertEquals(RuleDirection.NEUTRAL, neutral.direction)
        assertEquals(3.0, neutral.rawReturnPct!!, 1e-6)
        assertNull("NEUTRAL must not impose directional return", neutral.directionalReturnPct)
        assertTrue("MFE" in neutral.missingFields)
        assertTrue("MAE" in neutral.missingFields)
    }

    @Test
    fun `ResearchListFilters filters Events and Outcomes by symbol, timeframe, and direction`() {
        val ev1 = RecordedObservationEvent("e1", ruleName = "Bull Break", direction = RuleDirection.BULLISH, symbol = "ESPORTSUSDT", timeframe = ChartTimeframe.M5, triggerTimestampMs = 1L, capturedAtMs = 1L, provenance = ObservationProvenance.SCANNER_IPC_LIVE, availability = TelemetryAvailability.AVAILABLE, recordingStatus = RecordingStatus.COLLECTING)
        val ev2 = RecordedObservationEvent("e2", ruleName = "Bear Reject", direction = RuleDirection.BEARISH, symbol = "BTCUSDT", timeframe = ChartTimeframe.M15, triggerTimestampMs = 2L, capturedAtMs = 2L, provenance = ObservationProvenance.SCANNER_IPC_LIVE, availability = TelemetryAvailability.AVAILABLE, recordingStatus = RecordingStatus.COMPLETE)
        val evFiltered = ResearchListFilters.filterEvents(listOf(ev1, ev2), ResearchFilterState(symbolQuery = "btc", timeframe = ChartTimeframe.M15, direction = RuleDirection.BEARISH))
        assertEquals(listOf("e2"), evFiltered.map { it.eventId })

        val o1 = TrackedOutcome("o1", "e1", "r1", 1, ruleName = "Noise", direction = RuleDirection.NEUTRAL, symbol = "ESPORTSUSDT", timeframe = ChartTimeframe.M5, status = OutcomeStatus.PENDING, triggeredAtMs = 1L, expiresAtMs = 2L, entryPrice = 1.0, currentPrice = 1.0)
        val o2 = TrackedOutcome("o2", "e2", "r2", 1, ruleName = "Bear Reject", direction = RuleDirection.BEARISH, symbol = "ETHUSDT", timeframe = ChartTimeframe.M5, status = OutcomeStatus.RESOLVED, triggeredAtMs = 2L, expiresAtMs = 3L, entryPrice = 3000.0, currentPrice = 2900.0)
        val oFiltered = ResearchListFilters.filterOutcomes(listOf(o1, o2), ResearchFilterState(symbolQuery = "reject", timeframe = ChartTimeframe.M5))
        assertEquals(listOf("o2"), oFiltered.map { it.outcomeId })
    }

    @Test
    fun `ChartObservationRecord round-trips cleanly preserving provenance and candle identity`() {
        val rec = ChartObservationRecord(
            observationId = "chart-abc123",
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            barOpenTimeMs = 1_700_000_000_000L,
            barCloseTimeMs = 1_700_000_899_999L,
            capturedAtMs = 1_700_000_901_000L,
            open = 49_500.0,
            high = 50_100.0,
            low = 49_400.0,
            close = 49_950.0,
            volume = 1234.5,
            isClosed = true,
            provenance = ObservationProvenance.DMIATRL2_CHART_ONLY,
            selectionType = "CANDLE"
        )
        val encoded = Json.encodeToString(ChartObservationRecord.serializer(), rec)
        val decoded = Json.decodeFromString(ChartObservationRecord.serializer(), encoded)
        assertEquals(rec, decoded)
    }
}
