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
    fun `numeric Scanner-parity operators evaluate accurately`() {
        val snap = sampleSnapshot(struct = 70.0, oiDelta = -1.25)

        fun evalSingle(c: RuleCondition): Boolean {
            val r = TelemetryRule(
                name = "Single",
                enabled = true,
                timeframeFilter = ChartTimeframe.M5.apiValue,
                conditions = ConditionGroup(all = listOf(c))
            )
            return ResearchRuleEvaluator.evaluate(r, listOf(snap), symbolScope = "BTCUSDT").matched
        }

        assertTrue(evalSingle(NumericCondition(NumericField.STRUCT, NumericOp.GT, 69.9)))
        assertFalse(evalSingle(NumericCondition(NumericField.STRUCT, NumericOp.GT, 70.0)))
        assertTrue(evalSingle(NumericCondition(NumericField.STRUCT, NumericOp.GTE, 70.0)))
        assertTrue(evalSingle(NumericCondition(NumericField.STRUCT, NumericOp.LT, 70.1)))
        assertTrue(evalSingle(NumericCondition(NumericField.STRUCT, NumericOp.LTE, 70.0)))
        assertTrue(evalSingle(NumericCondition(NumericField.STRUCT, NumericOp.EQ, 70.0)))
        assertTrue(evalSingle(NumericCondition(NumericField.OI_DELTA_PCT, NumericOp.LTE, -1.25)))
        assertNotNull(RuleValidator.validateCondition(NumericCondition(NumericField.STRUCT, NumericOp.DELTA_GTE, 5.0, lookbackScans = 0)))
    }

    @Test
    fun `out-of-slider typed values preserve exact precision without scientific notation or clamping`() {
        val cond = NumericCondition(NumericField.OI_DELTA_PCT, NumericOp.LT, -42.75)
        val hugeCond = NumericCondition(NumericField.LIVE_PRICE, NumericOp.GTE, 1_234_567.89)
        assertEquals("-42.75", formatPlainNumber(-42.75))
        assertEquals("1234567.89", formatPlainNumber(1_234_567.89))

        val rule = TelemetryRule(
            name = "Out of range",
            enabled = true,
            conditions = ConditionGroup(all = listOf(cond, hugeCond))
        )
        val roundTripped = RuleJsonCodec.decode(RuleJsonCodec.encode(rule)).getOrThrow()
        assertEquals(-42.75, (roundTripped.conditions.all[0] as NumericCondition).value, 1e-12)
        assertEquals(1_234_567.89, (roundTripped.conditions.all[1] as NumericCondition).value, 1e-9)
    }

    @Test
    fun `enum exact Scanner strings and boolean IS validate and evaluate cleanly`() {
        assertTrue("NEW LONGS" in TelemetryFieldCatalog.OI_ACTIVE_REGIMES)
        assertTrue("EXPANSIVE SELLING" in TelemetryFieldCatalog.FLOW_REGIMES)

        val snap = sampleSnapshot(oiRegime = "NEW LONGS", flowRegime = "EXPANSIVE SELLING")
        val eqCond = EnumCondition(EnumField.OI_REGIME, EnumOp.EQ, "NEW LONGS")
        val neqCond = EnumCondition(EnumField.FLOW_REGIME, EnumOp.NEQ, "BALANCED FLOW")
        val boolCond = BooleanCondition(BooleanField.IS_CLEAN_BULL, BooleanOp.IS, true)

        val rule = TelemetryRule(
            name = "Enum & Bool",
            enabled = true,
            conditions = ConditionGroup(all = listOf(eqCond, neqCond, boolCond))
        )
        assertNull(RuleValidator.validateCondition(eqCond))
        assertTrue(ResearchRuleEvaluator.evaluate(rule, snap).matched)
        assertFalse(ResearchRuleEvaluator.evaluate(rule, sampleSnapshot(oiRegime = "NEW SHORTS")).matched)

        assertNotNull(RuleValidator.validateCondition(eqCond.copy(value = "INVALID REGIME")))
    }

    @Test
    fun `ALL and ANY ConditionGroup semantics and lossless JSON-Visual round-trip parity`() {
        val snap = sampleSnapshot(struct = 62.0, oiDelta = -0.8, oiRegime = "NEW LONGS", flowRegime = "EXPANSIVE SELLING", isCleanBull = false)

        val visualRule = TelemetryRule(
            id = "r-parity",
            name = "All Any Parity",
            enabled = true,
            timeframeFilter = ChartTimeframe.M5.apiValue,
            cooldownScans = 7,
            conditions = ConditionGroup(
                all = listOf(
                    NumericCondition(NumericField.STRUCT, NumericOp.GTE, 60.0),
                    NumericCondition(NumericField.OI_DELTA_PCT, NumericOp.GTE, -2.0),
                    NumericCondition(NumericField.OI_DELTA_PCT, NumericOp.LTE, 0.0)
                ),
                any = listOf(
                    EnumCondition(EnumField.FLOW_REGIME, EnumOp.EQ, "EXPANSIVE BUYING"),
                    EnumCondition(EnumField.OI_REGIME, EnumOp.EQ, "NEW LONGS")
                )
            ),
            actions = listOf(
                RecordEventAction(tag = "PARITY", includeHistoryScans = 8),
                TagEventAction(tag = "PARITY", trackOutcomeMinutes = 120)
            )
        )
        val jsonRule = RuleJsonCodec.decode(RuleJsonCodec.encode(visualRule)).getOrThrow()
        assertEquals(visualRule, jsonRule)

        val visualEval = ResearchRuleEvaluator.evaluate(visualRule, snap)
        val jsonEval = ResearchRuleEvaluator.evaluate(jsonRule, snap)
        assertTrue(visualEval.matched)
        assertEquals(visualEval, jsonEval)

        // Tightening ANY to only the failing condition causes match to fail
        val failingAny = visualRule.copy(
            conditions = visualRule.conditions.copy(any = listOf(EnumCondition(EnumField.FLOW_REGIME, EnumOp.EQ, "EXPANSIVE BUYING")))
        )
        assertFalse(ResearchRuleEvaluator.evaluate(failingAny, snap).matched)
    }
}
