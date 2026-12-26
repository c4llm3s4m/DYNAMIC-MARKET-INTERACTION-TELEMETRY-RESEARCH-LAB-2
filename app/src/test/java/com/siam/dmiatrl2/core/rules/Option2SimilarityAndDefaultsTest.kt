package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.harvester.BoundedRecordingConfig
import com.siam.dmiatrl2.core.harvester.LocalRuleEventRecorder
import com.siam.dmiatrl2.core.harvester.RestrictedExporter
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import com.siam.dmiatrl2.ui.rules.formatAdaptivePrice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class Option2SimilarityAndDefaultsTest {

    @Test
    fun method3DefaultsUncheckScaleAndRedundantFieldsAndUseUnitAwareBands() {
        val doge = snap(
            symbol = "DOGEUSDT",
            tf = "15m",
            barCloseMs = 1_000_000L,
            nums = mapOf(
                "LIVE_PRICE" to 0.05018,
                "QUOTE_VOL_24H" to 250_000_000.0,
                "STRUCT" to 45.0,
                "TACT" to 34.0,
                "OI_DELTA_PCT" to -0.337,
                "DELTA_PCT" to -14.3,
                "BUY_SHARE_PCT" to 42.85,
                "SELL_SHARE_PCT" to 57.15
            ),
            enums = mapOf("FLOW_REGIME" to "EXPANSIVE SELLING"),
            bools = mapOf("IS_CLEAN_BULL" to false, "IS_DEAD_MARKET" to true)
        )

        val draft = TelemetryToRuleBuilder.buildDraftFromSnapshot(doge, direction = RuleDirection.NEUTRAL)
        assertFalse(draft.enabled)
        assertEquals(null, draft.symbolScope)
        assertEquals("DOGEUSDT", draft.provenance?.symbol)
        assertEquals(RuleMatchMode.EXACT, draft.matchMode)
        assertEquals(80, draft.minMatchPct)

        val byId = draft.groups.flatMap { it.conditions }.associateBy { it.fieldId }
        // Present for opt-in, NOT enabled by default
        for (id in listOf("LIVE_PRICE", "QUOTE_VOL_24H", "BUY_SHARE_PCT", "SELL_SHARE_PCT")) {
            assertTrue("$id should remain present in draft", id in byId)
            assertFalse("$id should default disabled", byId.getValue(id).enabled)
        }
        // Core signal fields default enabled with BETWEEN unit-aware bands
        val oiCond = byId.getValue("OI_DELTA_PCT")
        assertTrue(oiCond.enabled)
        assertEquals(ConditionOp.BETWEEN, oiCond.op)
        assertEquals(-0.587, oiCond.minValue!!, 1e-6)
        assertEquals(-0.087, oiCond.maxValue!!, 1e-6)

        val structCond = byId.getValue("STRUCT")
        assertEquals(ConditionOp.BETWEEN, structCond.op)
        assertEquals(40.0, structCond.minValue!!, 1e-6)
        assertEquals(50.0, structCond.maxValue!!, 1e-6)

        // Quiet default helper distinguishes false / NONE / NEUTRAL
        assertTrue(TelemetryFieldCatalog.isQuietDefaultCondition(byId.getValue("IS_CLEAN_BULL")))
        assertFalse(TelemetryFieldCatalog.isQuietDefaultCondition(byId.getValue("IS_DEAD_MARKET")))
        assertFalse(TelemetryFieldCatalog.isQuietDefaultCondition(byId.getValue("FLOW_REGIME")))

        // Cross-symbol: a $50k BTCUSDT snapshot with matching telemetry matches despite LIVE_PRICE
        val btc = doge.copy(
            observationId = "btc-match",
            symbol = "BTCUSDT",
            numericValues = doge.numericValues + mapOf("LIVE_PRICE" to 50_000.0, "QUOTE_VOL_24H" to 11_000_000_000.0)
        )
        val res = ResearchRuleEvaluator.evaluate(draft.copy(enabled = true), btc)
        assertTrue("BTCUSDT should match when LIVE_PRICE & QUOTE_VOL_24H are disabled", res.matched)
    }

    @Test
    fun similarityModeKeepsMissingInDenominatorAndRecordsAuditLists() {
        val rule = ResearchRule(
            id = "sim-1",
            name = "Sim 75%",
            enabled = true,
            direction = RuleDirection.BULLISH,
            matchMode = RuleMatchMode.SIMILARITY,
            minMatchPct = 75,
            groups = listOf(
                RuleConditionGroup(
                    id = "grp-1",
                    logic = RuleLogicOp.AND,
                    conditions = listOf(
                        RuleCondition("c1", "STRUCT", FieldValueType.NUMBER, ConditionOp.GTE, numericValue = 60.0),
                        RuleCondition("c2", "TACT", FieldValueType.NUMBER, ConditionOp.GTE, numericValue = 50.0),
                        RuleCondition("c3", "INV", FieldValueType.NUMBER, ConditionOp.GTE, numericValue = 40.0),
                        RuleCondition("c4", "SMPE_RATIO", FieldValueType.NUMBER, ConditionOp.GTE, numericValue = 1.2)
                    )
                )
            )
        )

        // 3 pass, 1 missing => 3/4 = 75.0% (missing stays in denominator!) => MATCH
        val s75 = snap("ETHUSDT", "15m", 2_000_000L, mapOf("STRUCT" to 70.0, "TACT" to 55.0, "INV" to 45.0))
        val r75 = ResearchRuleEvaluator.evaluate(rule, s75)
        assertTrue(r75.matched)
        assertEquals(75.0, r75.matchPct, 1e-6)
        assertEquals(3, r75.passedConditions.size)
        assertEquals(0, r75.failedConditions.size)
        assertEquals(listOf("SMPE_RATIO"), r75.missingFields)

        // 1 pass, 1 fail, 2 missing => 1/4 = 25.0% => NO MATCH
        val s25 = snap("SOLUSDT", "15m", 2_000_000L, mapOf("STRUCT" to 70.0, "TACT" to 30.0))
        val r25 = ResearchRuleEvaluator.evaluate(rule, s25)
        assertFalse(r25.matched)
        assertEquals(25.0, r25.matchPct, 1e-6)
        assertEquals(1, r25.passedConditions.size)
        assertEquals(1, r25.failedConditions.size)
        assertEquals(listOf("INV", "SMPE_RATIO"), r25.missingFields)

        // LocalRuleEventRecorder persists audit fields on triggered events
        val recorder = LocalRuleEventRecorder(BoundedRecordingConfig(preTriggerPoints = 0, postTriggerPoints = 1))
        val step = recorder.onSnapshot(
            s75.copy(numericValues = s75.numericValues + ("LIVE_PRICE" to 1500.0)),
            enabledRules = listOf(rule)
        )
        assertEquals(1, step.newlyTriggeredCount)
        val ev = step.updatedEvents.single()
        assertEquals(RuleMatchMode.SIMILARITY, ev.matchMode)
        assertEquals(75.0, ev.matchPct!!, 1e-6)
        assertEquals(3, ev.matchedConditions.size)
        assertEquals(listOf("SMPE_RATIO"), ev.missingConditionFields)

        // Validator rejects invalid minMatchPct
        assertFalse(RuleValidator.validate(rule.copy(minMatchPct = 0)).isValid)
        assertFalse(RuleValidator.validate(rule.copy(minMatchPct = 101)).isValid)
    }

    @Test
    fun legacyRuleJsonDecodesWithExactDefaultAndStreamingExportMatches() {
        val legacyJson = """
            {"schemaVersion":1,"id":"leg-1","name":"Legacy","revision":1,"enabled":false,"direction":"NEUTRAL","groups":[]}
        """.trimIndent()
        val decoded = RuleJsonCodec.decode(legacyJson).getOrThrow()
        assertEquals(RuleMatchMode.EXACT, decoded.matchMode)
        assertEquals(80, decoded.minMatchPct)

        val rows = listOf(
            snap("BTCUSDT", "15m", 1000L, mapOf("LIVE_PRICE" to 50_000.0)),
            snap("ESPORTSUSDT", "5m", 2000L, mapOf("LIVE_PRICE" to 0.008123))
        )
        val baos = ByteArrayOutputStream()
        val count = RestrictedExporter.exportMlHarvestSnapshotsStreaming(baos) { emit ->
            rows.forEach(emit)
        }
        assertEquals(2, count)
        val lines = baos.toString(Charsets.UTF_8.name()).trim().lines()
        assertEquals(3, lines.size)
        assertTrue(lines[1].contains("BTCUSDT"))
        assertTrue(lines[2].contains("ESPORTSUSDT"))

        // Adaptive price formatting preserves sub-dollar precision
        assertEquals("0.008123", formatAdaptivePrice(0.008123))
        assertEquals("0.05018", formatAdaptivePrice(0.05018))
        assertEquals("49284.6", formatAdaptivePrice(49284.6))
    }

    private fun snap(
        symbol: String,
        tf: String,
        barCloseMs: Long,
        nums: Map<String, Double>,
        enums: Map<String, String> = emptyMap(),
        bools: Map<String, Boolean> = emptyMap()
    ) = TelemetrySnapshot(
        observationId = "obs-$symbol-$tf-$barCloseMs",
        symbol = symbol,
        timeframe = tf,
        barOpenTimeMs = barCloseMs - 900_000L,
        barCloseTimeMs = barCloseMs,
        capturedAtMs = barCloseMs + 100L,
        captureLagMs = 100L,
        provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
        availability = TelemetryAvailability.AVAILABLE,
        schemaVersion = "dmiatrl2_local_v5",
        numericValues = nums,
        enumValues = enums,
        booleanValues = bools
    )
}
