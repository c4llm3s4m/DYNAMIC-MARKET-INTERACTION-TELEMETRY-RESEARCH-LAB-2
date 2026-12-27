package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScannerParityRuleTest {

    private fun snap(
        closeMs: Long,
        symbol: String = "BTCUSDT",
        tf: String = "15m",
        nums: Map<String, Double> = emptyMap(),
        enums: Map<String, String> = emptyMap(),
        bools: Map<String, Boolean> = emptyMap()
    ) = TelemetrySnapshot(
        observationId = "obs-$symbol-$tf-$closeMs",
        symbol = symbol,
        timeframe = tf,
        barOpenTimeMs = closeMs - 899_999L,
        barCloseTimeMs = closeMs,
        capturedAtMs = closeMs + 1_000L,
        captureLagMs = 1_000L,
        provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
        availability = TelemetryAvailability.AVAILABLE,
        schemaVersion = "dmiatrl2_v5",
        numericValues = nums,
        enumValues = enums,
        booleanValues = bools
    )

    @Test
    fun catalogHasExact43ScannerFieldsAndHidesAliasDuplicatesFromPicker() {
        assertEquals(22, NumericField.entries.size)
        assertEquals(8, EnumField.entries.size)
        assertEquals(13, BooleanField.entries.size)
        assertEquals(43, TelemetryFieldCatalog.ALL.size)
        assertEquals(41, TelemetryFieldCatalog.PICKER_FIELDS.size)
        assertEquals(setOf("HAS_SQUEEZE_RISK", "IS_LEVERAGED_STANDOFF"), TelemetryFieldCatalog.HIDDEN_ALIAS_FIELDS)

        // DMIATRL2-only extras excluded from Scanner-parity Rule DSL
        for (excluded in listOf(
            "BUY_SHARE_PCT", "SELL_SHARE_PCT", "SR_RANGE_POS_50",
            "SR_RANGE_POS_20", "RANGE_WIDTH_20_PCT", "RET_1_PCT",
            "CLOSED_DELTA_PCT", "MAX_CLOSED_EFFORT_RATIO_20"
        )) {
            assertFalse("Field $excluded must NOT be in Rule DSL catalog", TelemetryFieldCatalog.isRuleCompatible(excluded))
        }
    }

    @Test
    fun scannerJsonRoundTripHasTypeDiscriminatorAndZeroLocalMetadata() {
        val rule = TelemetryRule(
            id = "scn-1",
            name = "Parity Test",
            enabled = false,
            timeframeFilter = "15m",
            cooldownScans = 3,
            conditions = ConditionGroup(
                all = listOf(
                    NumericCondition(NumericField.STRUCT, NumericOp.DELTA_GTE, 10.0, lookbackScans = 2),
                    EnumCondition(EnumField.OI_REGIME, EnumOp.CHANGED_FROM_TO, "NEW LONGS", fromValue = "NEUTRAL", lookbackScans = 1),
                    BooleanCondition(BooleanField.IS_DEAD_MARKET, BooleanOp.IS, false, lookbackScans = 1)
                ),
                any = listOf(
                    BooleanCondition(BooleanField.IS_CLEAN_BULL, BooleanOp.BECAME, true, lookbackScans = 1)
                )
            ),
            actions = listOf(
                AlertAction(title = "Alert", priority = "HIGH"),
                RecordEventAction(tag = "PARITY", includeHistoryScans = 10, preTriggerScans = 3, postTriggerScans = 4),
                TagEventAction(tag = "PARITY", trackOutcomeMinutes = 45, postTriggerScans = 4)
            )
        )

        val encoded = RuleJsonCodec.encode(rule)
        assertTrue(encoded.contains("\"type\": \"numeric\""))
        assertTrue(encoded.contains("\"type\": \"enum\""))
        assertTrue(encoded.contains("\"type\": \"boolean\""))
        assertTrue(encoded.contains("\"op\": \"IS\""))
        assertTrue(encoded.contains("\"type\": \"record_event\""))
        assertTrue(encoded.contains("\"type\": \"tag_event\""))
        assertTrue(encoded.contains("\"type\": \"alert\""))
        // Local DMIATRL2 metadata must NEVER leak into exported Scanner TelemetryRule JSON
        assertFalse(encoded.contains("authoringPath"))
        assertFalse(encoded.contains("symbolScope"))
        assertFalse(encoded.contains("migrationWarnings"))
        assertFalse(encoded.contains("direction"))

        val decoded = RuleJsonCodec.decode(encoded).getOrThrow()
        assertEquals(rule, decoded)
        assertTrue(RuleValidator.validate(decoded).isValid)
    }

    @Test
    fun codecRejectsPaperBotActionNumericNeqBooleanEqAndExtraFields() {
        val paperBotJson = """
            {"id":"r1","name":"Bad","enabled":false,"conditions":{"all":[{"type":"numeric","field":"STRUCT","op":"GTE","value":60.0}],"any":[]},"actions":[{"type":"paper_bot","side":"LONG"}]}
        """.trimIndent()
        val resPb = RuleJsonCodec.decode(paperBotJson)
        assertTrue(resPb.isFailure)
        assertTrue(resPb.exceptionOrNull()!!.message!!.contains("paper_bot", ignoreCase = true))

        val numericNeqJson = """
            {"id":"r2","name":"Bad","enabled":false,"conditions":{"all":[{"type":"numeric","field":"STRUCT","op":"NEQ","value":50.0}],"any":[]},"actions":[]}
        """.trimIndent()
        val resNeq = RuleJsonCodec.decode(numericNeqJson)
        assertTrue(resNeq.isFailure)
        assertTrue(resNeq.exceptionOrNull()!!.message!!.contains("NEQ"))

        val boolEqJson = """
            {"id":"r3","name":"Bad","enabled":false,"conditions":{"all":[{"type":"boolean","field":"IS_CHOPPY","op":"EQ","value":false}],"any":[]},"actions":[]}
        """.trimIndent()
        val resBool = RuleJsonCodec.decode(boolEqJson)
        assertTrue(resBool.isFailure)
        assertTrue(resBool.exceptionOrNull()!!.message!!.contains("IS"))

        val extraFieldJson = """
            {"id":"r4","name":"Bad","enabled":false,"conditions":{"all":[{"type":"numeric","field":"BUY_SHARE_PCT","op":"GTE","value":55.0}],"any":[]},"actions":[]}
        """.trimIndent()
        assertTrue(RuleJsonCodec.decode(extraFieldJson).isFailure)
    }

    @Test
    fun evaluatorSupportsDeltaGteDeltaLteBecameChangedFromToAndBooleanIs() {
        val t0 = 1_000_000L
        val h1 = snap(
            closeMs = t0,
            nums = mapOf("STRUCT" to 40.0, "OI_DELTA_PCT" to 1.5),
            enums = mapOf("OI_REGIME" to "NEUTRAL"),
            bools = mapOf("IS_CLEAN_BULL" to false, "IS_DEAD_MARKET" to false)
        )
        val h2 = snap(
            closeMs = t0 + 900_000L,
            nums = mapOf("STRUCT" to 58.0, "OI_DELTA_PCT" to 0.2),
            enums = mapOf("OI_REGIME" to "NEW LONGS"),
            bools = mapOf("IS_CLEAN_BULL" to true, "IS_DEAD_MARKET" to false)
        )
        val rule = TelemetryRule(
            id = "r-trans",
            name = "Transition",
            enabled = true,
            conditions = ConditionGroup(
                all = listOf(
                    NumericCondition(NumericField.STRUCT, NumericOp.DELTA_GTE, 15.0, lookbackScans = 1),
                    NumericCondition(NumericField.OI_DELTA_PCT, NumericOp.DELTA_LTE, -1.0, lookbackScans = 1),
                    EnumCondition(EnumField.OI_REGIME, EnumOp.CHANGED_FROM_TO, "NEW LONGS", fromValue = "NEUTRAL", lookbackScans = 1),
                    BooleanCondition(BooleanField.IS_CLEAN_BULL, BooleanOp.BECAME, true, lookbackScans = 1),
                    BooleanCondition(BooleanField.IS_DEAD_MARKET, BooleanOp.IS, false, lookbackScans = 1)
                )
            )
        )

        // Insufficient lookback fails honestly (never coerces missing past bar to 0.0)
        val noLookback = ResearchRuleEvaluator.evaluate(rule, listOf(h2))
        assertFalse(noLookback.matched)
        assertTrue("STRUCT" in noLookback.missingFields)

        // Genuine 2-bar window passes all 5 conditions
        val ok = ResearchRuleEvaluator.evaluate(rule, listOf(h1, h2))
        assertTrue(ok.matched)
        assertEquals(5, ok.matchedConditions)
        assertTrue(ok.missingFields.isEmpty())

        // SnapshotLookbackBuffer stays bounded and chronological
        val buf = SnapshotLookbackBuffer(maxBarsPerSeries = 2)
        buf.recordAndWindow(h2)
        val win = buf.recordAndWindow(h1) // out-of-order insert sorted chronologically
        assertEquals(listOf(h1.barCloseTimeMs, h2.barCloseTimeMs), win.map { it.barCloseTimeMs })
    }

    @Test
    fun leanCaptureDefaultsZeroCheckedAndCoreV5PresetPicksHeadlineFields() {
        val s = snap(
            closeMs = 2_000_000L,
            symbol = "DOGEUSDT",
            tf = "15m",
            nums = mapOf("STRUCT" to 65.0, "TACT" to 52.0, "OI_DELTA_PCT" to -0.34, "DELTA_PCT" to 12.0, "SMPE_RATIO" to 1.4),
            enums = mapOf("CONFIRMED_STAGE" to "EARLY BULL", "OI_REGIME" to "NEW LONGS", "FLOW_REGIME" to "EXPANSIVE BUYING", "INTENT" to "INITIATIVE BUYING", "TRADEABILITY_TIER" to "GOOD"),
            bools = mapOf("IS_DEAD_MARKET" to false, "LONG_TRAP" to true, "SQUEEZE_RISK" to false)
        )
        val session = LeanTelemetryDraftBuilder.sessionFromSnapshot(s)
        // Picker excludes hidden alias duplicates
        assertEquals(41, session.candidates.size)

        // 0 checked by default
        val emptyRecord = LeanTelemetryDraftBuilder.buildRuleRecord(session, emptySet())
        assertEquals(0, emptyRecord.rule.conditions.all.size)
        assertFalse(emptyRecord.enabled)
        assertEquals(null, emptyRecord.symbolScope)
        assertEquals(AuthoringPath.TELEMETRY_SELECTION, emptyRecord.authoringPath)
        assertEquals("DOGEUSDT", emptyRecord.metadata.provenance?.symbol)
        assertEquals(ChartTimeframe.M15, emptyRecord.metadata.provenance?.timeframe)

        // Core V5 preset picks 6 headline fields
        val coreIds = LeanTelemetryDraftBuilder.presetFieldIds(LeanRulePreset.CORE_V5, session)
        assertEquals(setOf("CONFIRMED_STAGE", "OI_REGIME", "FLOW_REGIME", "STRUCT", "TACT", "IS_DEAD_MARKET"), coreIds)
        val built = LeanTelemetryDraftBuilder.buildRuleRecord(session, coreIds)
        assertEquals(6, built.rule.conditions.all.size)
        assertFalse(built.enabled)
        assertTrue(RuleValidator.validate(built.rule).isValid)

        // Stage + Traps includes active LONG_TRAP and omits inactive SQUEEZE_RISK
        val trapIds = LeanTelemetryDraftBuilder.presetFieldIds(LeanRulePreset.STAGE_TRAPS, session)
        assertEquals(setOf("CONFIRMED_STAGE", "INTENT", "TRADEABILITY_TIER", "LONG_TRAP"), trapIds)
    }
}
