package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyRuleMigrationTest {

    @Test
    fun migratesBetweenApproxEqAndBooleanEqCleanlyInsideAndGroup() {
        val v1Json = """
            {
              "schemaVersion": 1,
              "id": "leg-clean",
              "name": "Clean Legacy",
              "revision": 3,
              "enabled": true,
              "direction": "BULLISH",
              "authoringPath": "TELEMETRY_SELECTION",
              "symbolScope": null,
              "timeframeScope": "M15",
              "cooldownScans": 4,
              "trackOutcomeMinutes": 45,
              "rootLogic": "AND",
              "matchMode": "EXACT",
              "groups": [
                {
                  "id": "grp-1",
                  "logic": "AND",
                  "conditions": [
                    {"id":"c1","fieldId":"STRUCT","fieldType":"NUMBER","op":"BETWEEN","enabled":true,"minValue":50.0,"maxValue":70.0},
                    {"id":"c2","fieldId":"OI_DELTA_PCT","fieldType":"NUMBER","op":"APPROX_EQ","enabled":true,"numericValue":-0.34},
                    {"id":"c3","fieldId":"IS_DEAD_MARKET","fieldType":"BOOLEAN","op":"EQ","enabled":true,"booleanValue":false}
                  ]
                }
              ],
              "provenance": {
                "source": "DMIATRL2_HISTORICAL_RECONSTRUCTED",
                "sourceObservationId": "hist-DOGEUSDT-15m-1000",
                "symbol": "DOGEUSDT",
                "timeframe": "M15"
              }
            }
        """.trimIndent()

        val res = LegacyRuleMigrationAdapter.migrate(v1Json)
        val rec = res.record
        assertEquals(v1Json, res.originalJson)
        assertTrue("Clean AND migration stays enabled", rec.enabled)
        assertTrue(rec.migrationWarnings.isEmpty())
        assertEquals(3, rec.revision)
        assertEquals(RuleDirection.BULLISH, rec.direction)
        assertEquals(AuthoringPath.TELEMETRY_SELECTION, rec.authoringPath)
        assertEquals(null, rec.symbolScope)
        assertEquals(ChartTimeframe.M15, rec.timeframeScope)
        assertEquals(ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED, rec.metadata.provenance?.source)
        assertEquals(45, rec.trackOutcomeMinutes)

        // BETWEEN -> GTE/LTE; APPROX_EQ -> unit-aware GTE/LTE; Boolean EQ -> IS
        assertEquals(5, rec.rule.conditions.all.size)
        val oiConds = rec.rule.conditions.all.filterIsInstance<NumericCondition>().filter { it.field == NumericField.OI_DELTA_PCT }
        assertEquals(2, oiConds.size)
        val lo = oiConds.first { it.op == NumericOp.GTE }.value
        val hi = oiConds.first { it.op == NumericOp.LTE }.value
        assertTrue("Negative near-zero band must satisfy lo <= hi", lo <= hi)
        assertTrue(rec.rule.conditions.all.any { it is BooleanCondition && it.field == BooleanField.IS_DEAD_MARKET && it.op == BooleanOp.IS && !it.value })
    }

    @Test
    fun migratesEnumInUnambiguouslyToAnyBranch() {
        val v1Json = """
            {
              "id":"leg-in","name":"IN Test","enabled":true,"direction":"NEUTRAL","rootLogic":"AND",
              "groups":[{"id":"g1","logic":"AND","conditions":[
                {"fieldId":"OI_REGIME","fieldType":"ENUM","op":"IN","enabled":true,"enumValues":["NEW LONGS","SHORT EXIT"]}
              ]}]
            }
        """.trimIndent()
        val res = LegacyRuleMigrationAdapter.migrate(v1Json)
        assertTrue(res.record.enabled)
        assertTrue(res.record.migrationWarnings.isEmpty())
        assertEquals(2, res.record.rule.conditions.any.size)
        assertTrue(res.record.rule.conditions.any.all { it is EnumCondition && it.op == EnumOp.EQ })
    }

    @Test
    fun autoDisablesAndWarnsOnSimilarityBetweenInOrAndExtraFields() {
        val v1Json = """
            {
              "id":"leg-warn","name":"Lossy Legacy","enabled":true,"direction":"BEARISH",
              "rootLogic":"AND","matchMode":"SIMILARITY","minMatchPct":75,
              "groups":[
                {"id":"g1","logic":"OR","conditions":[
                  {"fieldId":"STRUCT","fieldType":"NUMBER","op":"BETWEEN","enabled":true,"minValue":20.0,"maxValue":40.0},
                  {"fieldId":"BUY_SHARE_PCT","fieldType":"NUMBER","op":"GTE","enabled":true,"numericValue":55.0},
                  {"fieldId":"TACT","fieldType":"NUMBER","op":"NEQ","enabled":true,"numericValue":50.0},
                  {"fieldId":"OI_REGIME","fieldType":"ENUM","op":"EQ","enabled":true,"enumValue":"NEW SHORTS"}
                ]}
              ]
            }
        """.trimIndent()

        val res = LegacyRuleMigrationAdapter.migrate(v1Json)
        assertFalse("Lossy migration MUST auto-disable", res.record.enabled)
        assertTrue(res.autoDisabled)
        assertEquals(v1Json, res.originalJson)
        val joined = res.record.migrationWarnings.joinToString("\n")
        assertTrue(joined.contains("SIMILARITY"))
        assertTrue(joined.contains("BETWEEN"))
        assertTrue(joined.contains("BUY_SHARE_PCT"))
        assertTrue(joined.contains("NEQ"))
        // Remaining valid condition kept intact
        assertEquals(1, res.record.rule.conditions.any.size)
    }
}
