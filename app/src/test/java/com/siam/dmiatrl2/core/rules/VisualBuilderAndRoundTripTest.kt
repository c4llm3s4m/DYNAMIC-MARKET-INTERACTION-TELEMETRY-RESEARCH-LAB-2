package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualBuilderAndRoundTripTest {

    private fun sampleSnapshot(
        struct: Double = 70.0,
        oiDelta: Double = -1.25,
        oiRegime: String = "NEW LONGS",
        flowRegime: String = "EXPANSIVE SELLING",
        isCleanBull: Boolean = true
    ) = TelemetrySnapshot(
        observationId = "obs-p3",
        symbol = "BTCUSDT",
        timeframe = "5m",
        barOpenTimeMs = 1_700_000_000_000L,
        barCloseTimeMs = 1_700_000_299_999L,
        capturedAtMs = 1_700_000_305_000L,
        captureLagMs = 5_001L,
        provenance = ObservationProvenance.SCANNER_IPC_LIVE,
        availability = TelemetryAvailability.AVAILABLE,
        schemaVersion = "scanner_snapshot_v4",
        numericValues = mapOf(
            "STRUCT" to struct,
            "OI_DELTA_PCT" to oiDelta,
            "LIVE_PRICE" to 49_952.8
        ),
        enumValues = mapOf(
            "OI_REGIME" to oiRegime,
            "FLOW_REGIME" to flowRegime
        ),
        booleanValues = mapOf(
            "IS_CLEAN_BULL" to isCleanBull
        )
    )

    @Test
    fun `numeric operators including BETWEEN inclusive and validation rejection work accurately`() {
        val snap = sampleSnapshot(struct = 70.0, oiDelta = -1.25)

        fun evalSingle(c: RuleCondition): Boolean {
            val r = ResearchRule(
                name = "Single",
                enabled = true,
                symbolScope = "BTCUSDT",
                timeframeScope = ChartTimeframe.M5,
                groups = listOf(RuleConditionGroup(id = "g1", conditions = listOf(c)))
            )
            return ResearchRuleEvaluator.evaluate(r, snap).matched
        }

        assertTrue(evalSingle(RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.GT, numericValue = 69.9)))
        assertFalse(evalSingle(RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.GT, numericValue = 70.0)))
        assertTrue(evalSingle(RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.GTE, numericValue = 70.0)))
        assertTrue(evalSingle(RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.LT, numericValue = 70.1)))
        assertTrue(evalSingle(RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.LTE, numericValue = 70.0)))
        assertTrue(evalSingle(RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.EQ, numericValue = 70.0)))
        assertTrue(evalSingle(RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.NEQ, numericValue = 71.0)))
        assertTrue(evalSingle(RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.BETWEEN, minValue = 70.0, maxValue = 80.0)))
        assertTrue(evalSingle(RuleCondition(fieldId = "OI_DELTA_PCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.BETWEEN, minValue = -2.0, maxValue = -1.25)))
        assertFalse(evalSingle(RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.BETWEEN, minValue = 71.0, maxValue = 80.0)))

        val badRange = RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.BETWEEN, minValue = 85.0, maxValue = 50.0)
        assertNotNull(RuleValidator.validateCondition(badRange))
    }

    @Test
    fun `out-of-slider typed values preserve exact precision without scientific notation or clamping`() {
        val cond = RuleCondition(
            fieldId = "OI_DELTA_PCT",
            fieldType = FieldValueType.NUMBER,
            op = ConditionOp.LT,
            numericValue = -42.75
        )
        val hugeCond = RuleCondition(
            fieldId = "LIVE_PRICE",
            fieldType = FieldValueType.NUMBER,
            op = ConditionOp.GTE,
            numericValue = 1_234_567.89
        )
        assertEquals("-42.75", formatPlainNumber(-42.75))
        assertEquals("1234567.89", formatPlainNumber(1_234_567.89))

        val rule = ResearchRule(
            name = "Out of range",
            enabled = true,
            groups = listOf(RuleConditionGroup(conditions = listOf(cond, hugeCond)))
        )
        val roundTripped = RuleJsonCodec.decode(RuleJsonCodec.encode(rule)).getOrThrow()
        assertEquals(-42.75, roundTripped.groups.first().conditions[0].numericValue!!, 1e-12)
        assertEquals(1_234_567.89, roundTripped.groups.first().conditions[1].numericValue!!, 1e-9)
    }

    @Test
    fun `enum exact Scanner strings and multi-select IN operator validate and evaluate cleanly`() {
        assertTrue("NEW LONGS" in TelemetryFieldCatalog.OI_ACTIVE_REGIMES)
        assertTrue("EXPANSIVE SELLING" in TelemetryFieldCatalog.FLOW_REGIMES)

        val snap = sampleSnapshot(oiRegime = "NEW LONGS", flowRegime = "EXPANSIVE SELLING")
        val inCond = RuleCondition(
            fieldId = "OI_REGIME",
            fieldType = FieldValueType.ENUM,
            op = ConditionOp.IN,
            enumValues = listOf("NEW LONGS", "SHORT EXIT")
        )
        val neqCond = RuleCondition(
            fieldId = "FLOW_REGIME",
            fieldType = FieldValueType.ENUM,
            op = ConditionOp.NEQ,
            enumValue = "BALANCED FLOW"
        )
        val boolCond = RuleCondition(
            fieldId = "IS_CLEAN_BULL",
            fieldType = FieldValueType.BOOLEAN,
            op = ConditionOp.EQ,
            booleanValue = true
        )
        val rule = ResearchRule(
            name = "Enum & Bool",
            enabled = true,
            groups = listOf(RuleConditionGroup(logic = RuleLogicOp.AND, conditions = listOf(inCond, neqCond, boolCond)))
        )
        assertNull(RuleValidator.validateCondition(inCond))
        assertTrue(ResearchRuleEvaluator.evaluate(rule, snap).matched)
        assertFalse(ResearchRuleEvaluator.evaluate(rule, sampleSnapshot(oiRegime = "NEW SHORTS")).matched)

        val emptyIn = inCond.copy(enumValues = emptyList())
        assertNotNull(RuleValidator.validateCondition(emptyIn))
    }

    @Test
    fun `AND and OR group combinator semantics and lossless 3-method round-trip parity`() {
        val snap = sampleSnapshot(struct = 62.0, oiDelta = -0.8, oiRegime = "NEW LONGS", flowRegime = "EXPANSIVE SELLING", isCleanBull = false)

        // (STRUCT >= 60 AND OI_DELTA_PCT BETWEEN [-2, 0]) AND (FLOW_REGIME == "EXPANSIVE BUYING" OR OI_REGIME IN ["NEW LONGS"])
        val grpA = RuleConditionGroup(
            id = "grp-a",
            logic = RuleLogicOp.AND,
            conditions = listOf(
                RuleCondition(fieldId = "STRUCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.GTE, numericValue = 60.0),
                RuleCondition(fieldId = "OI_DELTA_PCT", fieldType = FieldValueType.NUMBER, op = ConditionOp.BETWEEN, minValue = -2.0, maxValue = 0.0)
            )
        )
        val grpB = RuleConditionGroup(
            id = "grp-b",
            logic = RuleLogicOp.OR,
            conditions = listOf(
                RuleCondition(fieldId = "FLOW_REGIME", fieldType = FieldValueType.ENUM, op = ConditionOp.EQ, enumValue = "EXPANSIVE BUYING"),
                RuleCondition(fieldId = "OI_REGIME", fieldType = FieldValueType.ENUM, op = ConditionOp.IN, enumValues = listOf("NEW LONGS", "LONG EXIT"))
            )
        )
        val visualRule = ResearchRule(
            id = "r-parity",
            name = "Multi-Group Parity",
            enabled = true,
            direction = RuleDirection.BEARISH,
            authoringPath = AuthoringPath.VISUAL_BUILDER,
            symbolScope = "BTCUSDT",
            timeframeScope = ChartTimeframe.M5,
            cooldownScans = 7,
            trackOutcomeMinutes = 120,
            rootLogic = RuleLogicOp.AND,
            groups = listOf(grpA, grpB)
        )
        val jsonRule = RuleJsonCodec.decode(RuleJsonCodec.encode(visualRule))
            .getOrThrow()
            .copy(authoringPath = AuthoringPath.JSON_EDITOR)

        val method3Draft = TelemetryToRuleBuilder.buildDraftFromSnapshot(snap, direction = RuleDirection.BEARISH)
        assertFalse("Method 3 must always default to disabled", method3Draft.enabled)
        assertEquals(ObservationProvenance.SCANNER_IPC_LIVE, method3Draft.provenance?.source)
        assertEquals(1_700_000_299_999L, method3Draft.provenance?.referenceTimestampMs)

        // Exact field/config round-trip
        assertEquals(visualRule.direction, jsonRule.direction)
        assertEquals(visualRule.cooldownScans, jsonRule.cooldownScans)
        assertEquals(visualRule.trackOutcomeMinutes, jsonRule.trackOutcomeMinutes)
        assertEquals(visualRule.timeframeScope, jsonRule.timeframeScope)
        assertEquals(visualRule.rootLogic, jsonRule.rootLogic)
        assertEquals(visualRule.groups, jsonRule.groups)

        // Evaluator parity across Visual Builder & JSON Editor
        val visualEval = ResearchRuleEvaluator.evaluate(visualRule, snap)
        val jsonEval = ResearchRuleEvaluator.evaluate(jsonRule, snap)
        assertTrue(visualEval.matched)
        assertEquals(visualEval, jsonEval)

        // Root AND vs Root OR check when grpB is tightened to fail
        val failingGrpB = grpB.copy(conditions = listOf(grpB.conditions.first()))
        assertFalse(ResearchRuleEvaluator.evaluate(visualRule.copy(groups = listOf(grpA, failingGrpB), rootLogic = RuleLogicOp.AND), snap).matched)
        assertTrue(ResearchRuleEvaluator.evaluate(visualRule.copy(groups = listOf(grpA, failingGrpB), rootLogic = RuleLogicOp.OR), snap).matched)
    }
}
