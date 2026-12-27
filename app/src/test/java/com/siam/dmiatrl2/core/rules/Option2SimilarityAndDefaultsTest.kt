package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.harvester.BoundedRecordingConfig
import com.siam.dmiatrl2.core.harvester.LocalRuleEventRecorder
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import com.siam.dmiatrl2.ui.rules.formatAdaptivePrice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Retained regression checks after Batch B removed `SIMILARITY` mode and replaced
 * auto-checked Method 3 dumps with the lean opt-in Card-grouped capture picker.
 */
class Option2SimilarityAndDefaultsTest {

    @Test
    fun leanPickerDefaultsZeroCheckedAndExcludesExtrasFromRuleCatalog() {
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

        val session = LeanTelemetryDraftBuilder.sessionFromSnapshot(doge)
        val availIds = session.candidates.filter { it.available }.map { it.spec.id }.toSet()
        assertFalse("BUY_SHARE_PCT excluded from Rule DSL", "BUY_SHARE_PCT" in availIds)
        assertFalse("SELL_SHARE_PCT excluded from Rule DSL", "SELL_SHARE_PCT" in availIds)

        // Default 0 checked
        val emptyRecord = LeanTelemetryDraftBuilder.buildRuleRecord(session, emptySet())
        assertFalse(emptyRecord.enabled)
        assertEquals(null, emptyRecord.symbolScope)
        assertEquals("DOGEUSDT", emptyRecord.metadata.provenance?.symbol)
        assertEquals(0, emptyRecord.rule.conditions.all.size)

        // Core V5 preset produces lean cross-symbol rule (excludes LIVE_PRICE / QUOTE_VOL_24H)
        val oiFlowIds = LeanTelemetryDraftBuilder.presetFieldIds(LeanRulePreset.OI_FLOW, session)
        val draft = LeanTelemetryDraftBuilder.buildRuleRecord(session, oiFlowIds)
        assertFalse("LIVE_PRICE" in oiFlowIds)
        assertFalse("QUOTE_VOL_24H" in oiFlowIds)

        val btc = doge.copy(
            observationId = "btc-match",
            symbol = "BTCUSDT",
            numericValues = doge.numericValues + mapOf("LIVE_PRICE" to 50_000.0, "QUOTE_VOL_24H" to 11_000_000_000.0)
        )
        val res = ResearchRuleEvaluator.evaluate(draft.copy(rule = draft.rule.copy(enabled = true)), btc)
        assertTrue("BTCUSDT should match cross-symbol lean rule regardless of LIVE_PRICE", res.matched)
    }

    @Test
    fun exactEvaluatorRecordsAuditListsAndAdaptivePriceFormats() {
        val rule = ResearchRuleRecord(
            rule = TelemetryRule(
                id = "ex-1",
                name = "Exact Audit",
                enabled = true,
                conditions = ConditionGroup(
                    all = listOf(
                        NumericCondition(NumericField.STRUCT, NumericOp.GTE, 60.0),
                        NumericCondition(NumericField.TACT, NumericOp.GTE, 50.0)
                    )
                )
            ),
            metadata = ResearchRuleMetadata(direction = RuleDirection.BULLISH)
        )

        val hit = snap("ETHUSDT", "15m", 2_000_000L, mapOf("STRUCT" to 70.0, "TACT" to 55.0, "LIVE_PRICE" to 1500.0))
        val recorder = LocalRuleEventRecorder(BoundedRecordingConfig(preTriggerPoints = 0, postTriggerPoints = 1))
        val step = recorder.onSnapshot(hit, enabledRules = listOf(rule))
        assertEquals(1, step.newlyTriggeredCount)
        val ev = step.updatedEvents.single()
        assertEquals("EXACT", ev.matchMode)
        assertEquals(100.0, ev.matchPct!!, 1e-6)
        assertEquals(2, ev.matchedConditions.size)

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
