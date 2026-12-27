package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.harvester.CsvLineParser
import com.siam.dmiatrl2.core.harvester.OutcomeStatus
import com.siam.dmiatrl2.core.harvester.RecordedObservationEvent
import com.siam.dmiatrl2.core.harvester.RecordingStatus
import com.siam.dmiatrl2.core.harvester.ScannerParityExporter
import com.siam.dmiatrl2.core.harvester.TrackedOutcome
import com.siam.dmiatrl2.core.harvester.TrajectoryPoint
import com.siam.dmiatrl2.core.harvester.TrajectoryRole
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class ScannerParityExporterTest {

    private fun sampleRule(
        id: String = "rule-parity-1",
        name: String = "Clean Bull, \"Breakout\"",
        tag: String = "BREAKOUT_LONG"
    ) = ResearchRuleRecord(
        rule = TelemetryRule(
            id = id,
            name = name,
            enabled = true,
            timeframeFilter = "15m",
            conditions = ConditionGroup(
                all = listOf(
                    NumericCondition(NumericField.STRUCT, NumericOp.GTE, 60.0),
                    EnumCondition(EnumField.CONFIRMED_STAGE, EnumOp.EQ, "EARLY BULL"),
                    BooleanCondition(BooleanField.IS_CLEAN_BULL, BooleanOp.IS, true)
                )
            ),
            actions = listOf(TagEventAction(tag = tag))
        ),
        metadata = ResearchRuleMetadata(direction = RuleDirection.BULLISH)
    )

    private fun sampleEvent(
        eventId: String = "ev-1",
        ruleId: String = "rule-parity-1",
        direction: RuleDirection = RuleDirection.BULLISH,
        t0Ms: Long = 1_735_200_899_999L
    ) = RecordedObservationEvent(
        eventId = eventId,
        ruleId = ruleId,
        ruleRevision = 2,
        ruleName = "Clean Bull, \"Breakout\"",
        direction = direction,
        symbol = "BTCUSDT",
        timeframe = ChartTimeframe.M15,
        triggerTimestampMs = t0Ms,
        capturedAtMs = t0Ms + 1_200L,
        provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
        availability = TelemetryAvailability.PARTIAL,
        recordingStatus = RecordingStatus.COMPLETE,
        targetPrePoints = 2,
        targetPostPoints = 1,
        outcomeHorizonMinutes = 60,
        matchedConditions = listOf("STRUCT >= 60", "CONFIRMED_STAGE == \"EARLY BULL\""),
        points = listOf(
            TrajectoryPoint(
                stepOffset = -2,
                role = TrajectoryRole.PRE,
                timestampMs = t0Ms - 1_800_000L,
                barOpenTimeMs = t0Ms - 2_699_999L,
                isClosed = true,
                price = 50_000.0,
                provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
                availability = TelemetryAvailability.PARTIAL,
                numericValues = mapOf(
                    "STRUCT" to 52.0, "TACT" to 40.0, "INV" to 50.0, "CROWD" to 20.0, "TRADE" to 55.0,
                    "OI_DELTA_PCT" to 0.50, "VOL_SCALE" to 1.0, "EFFORT_RATIO" to 1.1
                ),
                enumValues = mapOf("CONFIRMED_STAGE" to "ROTATION"),
                booleanValues = emptyMap() // intentionally omit booleans to test blank honesty
            ),
            TrajectoryPoint(
                stepOffset = -1,
                role = TrajectoryRole.PRE,
                timestampMs = t0Ms - 900_000L,
                barOpenTimeMs = t0Ms - 1_799_999L,
                isClosed = true,
                price = 50_500.0,
                provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
                availability = TelemetryAvailability.PARTIAL,
                numericValues = mapOf(
                    "STRUCT" to 61.0, "TACT" to 48.0, "INV" to 55.0, "CROWD" to 28.0, "TRADE" to 62.0,
                    "OI_DELTA_PCT" to 0.75, "VOL_SCALE" to 1.2, "EFFORT_RATIO" to 1.8
                ),
                enumValues = mapOf("CONFIRMED_STAGE" to "EARLY BULL"),
                booleanValues = mapOf("IS_CLEAN_BULL" to false)
            ),
            TrajectoryPoint(
                stepOffset = 0,
                role = TrajectoryRole.TRIGGER,
                timestampMs = t0Ms,
                barOpenTimeMs = t0Ms - 899_999L,
                isClosed = true,
                price = 51_000.0,
                provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
                availability = TelemetryAvailability.PARTIAL,
                numericValues = mapOf(
                    "LIVE_PRICE" to 51_000.0,
                    "STRUCT" to 72.0, "TACT" to 66.0, "INV" to 64.0, "CROWD" to 31.0, "TRADE" to 70.0,
                    "OI_DELTA_PCT" to 1.25, "OI_20B_PCT" to 4.5, "EFFORT_RATIO" to 1.4, "VOL_SCALE" to 1.5,
                    "CHANGE_24H_PCT" to 3.2, "SMPE_RATIO" to 1.35, "DELTA_PCT" to 14.5,
                    "CLOSED_DELTA_PCT" to 11.2, "BUY_SHARE_PCT" to 55.6, "SELL_SHARE_PCT" to 44.4,
                    "FUNDING_RATE" to 0.01, "MARK_INDEX_BASIS" to 0.02, "RAW_INTENSITY" to 0.9,
                    "LATEST_MOVE_PCT" to 0.99, "QUOTE_VOL_24H" to 1_234_567_890.0
                ),
                enumValues = mapOf(
                    "CONFIRMED_STAGE" to "EARLY BULL",
                    "OI_REGIME" to "NEW LONGS",
                    "FLOW_REGIME" to "EXPANSIVE BUYING",
                    "BEAR_SUB_STAGE" to "NONE",
                    "OI_20B_REGIME" to "NEW LONG EXPANSION",
                    "CONSENSUS" to "STRONG BULLISH CONTINUATION",
                    "INTENT" to "INITIATIVE BUYING",
                    "TRADEABILITY_TIER" to "GOOD"
                ),
                booleanValues = mapOf("IS_CLEAN_BULL" to true, "IS_CHOPPY" to false) // IS_DEAD_MARKET omitted
            ),
            TrajectoryPoint(
                stepOffset = 1,
                role = TrajectoryRole.POST,
                timestampMs = t0Ms + 900_000L,
                barOpenTimeMs = t0Ms + 1L,
                isClosed = true,
                price = 52_020.0,
                provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
                availability = TelemetryAvailability.PARTIAL,
                numericValues = mapOf("STRUCT" to 78.0),
                missingFields = listOf("SMPE_RATIO", "TACT")
            )
        )
    )

    private fun sampleOutcome(
        id: String = "out-1",
        eventId: String = "ev-1",
        ruleId: String = "rule-parity-1",
        direction: RuleDirection = RuleDirection.BULLISH,
        t0Ms: Long = 1_735_200_899_999L,
        rawRet: Double = 2.0,
        dirRet: Double? = 2.0
    ) = TrackedOutcome(
        outcomeId = id,
        eventId = eventId,
        ruleId = ruleId,
        ruleRevision = 2,
        ruleName = "Clean Bull, \"Breakout\"",
        direction = direction,
        symbol = "BTCUSDT",
        timeframe = ChartTimeframe.M15,
        status = OutcomeStatus.RESOLVED,
        triggeredAtMs = t0Ms,
        expiresAtMs = t0Ms + 3_600_000L,
        resolvedAtMs = t0Ms + 3_600_000L,
        entryPrice = 51_000.0,
        currentPrice = 52_020.0,
        exitPrice = 52_020.0,
        rawReturnPct = rawRet,
        directionalReturnPct = dirRet,
        mfePct = 2.5,
        maePct = -0.4,
        mfeAtMs = t0Ms + 2_400_000L,
        maeAtMs = t0Ms + 600_000L,
        minutesToMfe = 40.0,
        minutesToMae = 10.0
    )

    @Test
    fun exactHeaderCountsSchemaVersionsAndNoDuplicates() {
        assertEquals(33, ScannerParityExporter.OUTCOMES_HEADERS.size)
        assertEquals(140, ScannerParityExporter.SINGLE_OUTCOME_HEADERS.size)
        assertEquals(147, ScannerParityExporter.BULK_TRAJECTORIES_HEADERS.size)

        assertEquals(33, ScannerParityExporter.OUTCOMES_HEADERS.toSet().size)
        assertEquals(140, ScannerParityExporter.SINGLE_OUTCOME_HEADERS.toSet().size)
        assertEquals(147, ScannerParityExporter.BULK_TRAJECTORIES_HEADERS.toSet().size)

        // Exact key positional parity with PerpRadarScanner RuleEventRecorder.kt
        assertEquals("id", ScannerParityExporter.OUTCOMES_HEADERS[0])
        assertEquals("exportSchemaVersion", ScannerParityExporter.OUTCOMES_HEADERS[29])
        assertEquals("sellSharePct", ScannerParityExporter.OUTCOMES_HEADERS[32])

        assertEquals("outcomeId", ScannerParityExporter.SINGLE_OUTCOME_HEADERS[0])
        assertEquals("matchedConditionsSummary", ScannerParityExporter.SINGLE_OUTCOME_HEADERS[26])
        assertEquals("scanLabel", ScannerParityExporter.SINGLE_OUTCOME_HEADERS[27])
        assertEquals("ruleSnapshotJson", ScannerParityExporter.SINGLE_OUTCOME_HEADERS[135])
        assertEquals("exportSchemaVersion", ScannerParityExporter.SINGLE_OUTCOME_HEADERS[136])
        assertEquals("sellSharePct", ScannerParityExporter.SINGLE_OUTCOME_HEADERS[139])

        assertEquals("outcomeId", ScannerParityExporter.BULK_TRAJECTORIES_HEADERS[0])
        assertEquals("outcomeStatus", ScannerParityExporter.BULK_TRAJECTORIES_HEADERS[10])
        assertEquals("matchedConditionsSummary", ScannerParityExporter.BULK_TRAJECTORIES_HEADERS[33])
        assertEquals("scanLabel", ScannerParityExporter.BULK_TRAJECTORIES_HEADERS[34])
        assertEquals("ruleSnapshotJson", ScannerParityExporter.BULK_TRAJECTORIES_HEADERS[142])
        assertEquals("exportSchemaVersion", ScannerParityExporter.BULK_TRAJECTORIES_HEADERS[143])
        assertEquals("sellSharePct", ScannerParityExporter.BULK_TRAJECTORIES_HEADERS[146])
    }

    @Test
    fun outcomesCsv_mapsDirectionsHonestlyAndRoundTripsQuotes() {
        val bull = sampleOutcome("o-bull", "ev-b", direction = RuleDirection.BULLISH, rawRet = 2.0, dirRet = 2.0)
        val bear = sampleOutcome("o-bear", "ev-r", direction = RuleDirection.BEARISH, rawRet = -2.0, dirRet = 2.0)
        val neutral = sampleOutcome("o-neut", "ev-n", direction = RuleDirection.NEUTRAL, rawRet = 2.0, dirRet = null)
        val rules = listOf(sampleRule())
        val out = ByteArrayOutputStream()
        val count = ScannerParityExporter.exportOutcomesCsv(
            outcomes = listOf(bull, bear, neutral),
            events = listOf(sampleEvent("ev-b"), sampleEvent("ev-r", direction = RuleDirection.BEARISH), sampleEvent("ev-n", direction = RuleDirection.NEUTRAL)),
            output = out,
            rules = rules
        )
        assertEquals(3, count)
        val lines = out.toString(Charsets.UTF_8.name()).trimEnd().lines()
        val headers = CsvLineParser.parseCsvLine(lines[0])
        assertEquals(33, headers.size)

        fun rowMap(idx: Int): Map<String, String> {
            val cols = CsvLineParser.parseCsvLine(lines[idx])
            assertEquals("Row $idx col count", 33, cols.size)
            return headers.zip(cols).toMap()
        }

        val rBull = rowMap(1)
        assertEquals("LONG", rBull["expectedSide"])
        assertEquals("2.0000", rBull["directionalReturnPct"])
        assertEquals("BREAKOUT_LONG", rBull["tag"])
        assertEquals("Clean Bull, \"Breakout\"", rBull["ruleName"])
        assertEquals("scanner_outcomes_v2", rBull["exportSchemaVersion"])
        assertEquals("11.2000", rBull["closedDeltaPct"])
        assertEquals("55.6000", rBull["buySharePct"])
        assertEquals("44.4000", rBull["sellSharePct"])

        val rBear = rowMap(2)
        assertEquals("SHORT", rBear["expectedSide"])
        assertEquals("2.0000", rBear["directionalReturnPct"])
        assertEquals("-2.0000", rBear["forwardReturnPct"])

        val rNeut = rowMap(3)
        assertEquals("", rNeut["expectedSide"])
        assertEquals("", rNeut["directionalReturnPct"])
        assertEquals("2.0000", rNeut["forwardReturnPct"])
    }

    @Test
    fun singleOutcomeCsv_preservesHonestBlanksPreSummaryAndRuleJsonRoundTrip() {
        val rule = sampleRule()
        val ev = sampleEvent()
        val outcome = sampleOutcome()
        val out = ByteArrayOutputStream()
        val count = ScannerParityExporter.exportSingleOutcomeCsv(outcome, ev, out, listOf(rule))
        assertEquals(4, count)

        val csv = out.toString(Charsets.UTF_8.name()).trimEnd()
        val lines = csv.lines()
        val headers = CsvLineParser.parseCsvLine(lines[0])
        assertEquals(140, headers.size)

        for (i in 1..4) {
            val cols = CsvLineParser.parseCsvLine(lines[i])
            assertEquals("Single row $i col count", 140, cols.size)
            val m = headers.zip(cols).toMap()
            assertEquals("scanner_outcome_trajectory_v1", m["exportSchemaVersion"])
            assertEquals("RECORDED_EVENT", m["historySource"])
            // All 24 mkt* columns MUST stay honestly blank
            val mktKeys = headers.filter { it.startsWith("mkt") }
            assertEquals(24, mktKeys.size)
            assertTrue("All mkt* cols must be blank", mktKeys.all { m[it] == "" })
            // Unavailable Scanner-only fields MUST stay blank (never 0/false)
            assertEquals("", m["pendingStage"])
            assertEquals("", m["pendingCount"])
            assertEquals("", m["isHighIntensity"])
            assertEquals("", m["smpeRegime"])
            assertEquals("", m["globalLsRatio"])
            assertEquals("", m["rawStruct"])
            assertEquals("", m["exitClassification"])
            // preSummary* repeats on all rows in single-outcome export
            assertEquals("2", m["preSummaryScanCount"])
            assertEquals("1800000", m["preSummaryWindowMs"])
            assertEquals("2.0000", m["preSummaryPriceChangePct"])
            assertEquals("20", m["preSummaryStructDelta"]) // 72 - 52
            assertEquals("1", m["preSummaryStageTransitions"]) // ROTATION -> EARLY BULL
            assertEquals("55", m["preSummaryMinTradeability"])
            assertEquals("31", m["preSummaryMaxCrowding"])
            assertEquals("1.8000", m["preSummaryMaxEffortRatio"])
            // Embedded ruleSnapshotJson decodes back cleanly as pure Scanner TelemetryRule
            val rawRuleJson = m["ruleSnapshotJson"]!!
            assertTrue(rawRuleJson.isNotBlank())
            val decoded = RuleJsonCodec.decode(rawRuleJson).getOrThrow()
            assertEquals(rule.id, decoded.id)
            assertEquals(3, decoded.conditions.all.size)
            assertFalse("No DMIATRL2 direction metadata inside Scanner ruleSnapshotJson", rawRuleJson.contains("authoringPath"))
        }

        // Row 3 (t0 TRIGGER) checks booleans: IS_CLEAN_BULL=true, IS_CHOPPY=false, IS_DEAD_MARKET=""
        val trig = headers.zip(CsvLineParser.parseCsvLine(lines[3])).toMap()
        assertEquals("t0", trig["scanLabel"])
        assertEquals("true", trig["isCleanBull"])
        assertEquals("false", trig["isChoppy"])
        assertEquals("", trig["isDeadMarket"])

        // Row 4 (t+1 POST) omits SMPE_RATIO and TACT -> must be blank, not 0
        val post = headers.zip(CsvLineParser.parseCsvLine(lines[4])).toMap()
        assertEquals("t+1", post["scanLabel"])
        assertEquals("", post["smpeRatio"])
        assertEquals("", post["tact"])
        assertEquals("78", post["struct"])
    }

    @Test
    fun bulkTrajectoriesCsv_emitsOutcomeTailOnlyOnTriggerAndHandlesFallback() {
        val rule = sampleRule()
        val ev = sampleEvent()
        val outcome = sampleOutcome()
        val orphanOutcome = sampleOutcome(
            id = "out-orphan",
            eventId = "missing-ev",
            direction = RuleDirection.NEUTRAL,
            t0Ms = 1_735_299_899_999L,
            dirRet = null
        )

        val out = ByteArrayOutputStream()
        val count = ScannerParityExporter.writeBulkTrajectoriesCsv(
            outcomes = listOf(outcome, orphanOutcome),
            events = listOf(ev),
            output = out,
            rules = listOf(rule)
        )
        assertEquals(5, count) // 4 rows from ev + 1 TRIGGER_ONLY_FALLBACK row
        val lines = out.toString(Charsets.UTF_8.name()).trimEnd().lines()
        val headers = CsvLineParser.parseCsvLine(lines[0])
        assertEquals(147, headers.size)

        val pre = headers.zip(CsvLineParser.parseCsvLine(lines[1])).toMap()
        assertEquals(147, pre.size)
        assertEquals("PRE", pre["scanPhase"])
        assertEquals("", pre["outcomeStatus"])
        assertEquals("", pre["preSummaryScanCount"])
        assertEquals("", pre["ruleSnapshotJson"])
        assertEquals("scanner_outcome_trajectory_v2", pre["exportSchemaVersion"])

        val trig = headers.zip(CsvLineParser.parseCsvLine(lines[3])).toMap()
        assertEquals("TRIGGER", trig["scanPhase"])
        assertEquals("RESOLVED", trig["outcomeStatus"])
        assertEquals("COMPLETE", trig["preCoverageStatus"])
        assertEquals("COMPLETE", trig["postCoverageStatus"])
        assertEquals("2", trig["preSummaryScanCount"])
        assertTrue(trig["ruleSnapshotJson"]!!.contains("BREAKOUT_LONG"))
        assertEquals("STRUCT >= 60 | CONFIRMED_STAGE == \"EARLY BULL\"", trig["matchedConditionsSummary"])

        val fallback = headers.zip(CsvLineParser.parseCsvLine(lines[5])).toMap()
        assertEquals("TRIGGER_ONLY_FALLBACK", fallback["historySource"])
        assertEquals("", fallback["expectedSide"])
        assertEquals("", fallback["directionalReturnPct"])
        assertEquals("", fallback["preSummaryScanCount"])
    }
}
