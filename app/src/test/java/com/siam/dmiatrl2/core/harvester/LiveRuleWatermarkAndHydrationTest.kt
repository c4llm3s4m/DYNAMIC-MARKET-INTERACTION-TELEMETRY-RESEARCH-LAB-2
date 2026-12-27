package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.engine.PersistedEngineState
import com.siam.dmiatrl2.core.rules.BooleanCondition
import com.siam.dmiatrl2.core.rules.BooleanField
import com.siam.dmiatrl2.core.rules.BooleanOp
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
import com.siam.dmiatrl2.ui.rules.formatRecorderCycleSummary
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveRuleWatermarkAndHydrationTest {

    private fun snap(
        symbol: String = "AIOTUSDT",
        tf: String = "15m",
        barCloseMs: Long = 1_798_401_599_999L,
        capturedAtMs: Long = barCloseMs + 5_000L,
        rawIntensity: Double = 4.63,
        volScale: Double = 1.0,
        oiDeltaPct: Double? = 0.5,
        struct: Double = 60.0,
        isCleanBull: Boolean = false
    ): TelemetrySnapshot {
        val nums = LinkedHashMap<String, Double>()
        nums["LIVE_PRICE"] = 1.25
        nums["RAW_INTENSITY"] = rawIntensity
        nums["VOL_SCALE"] = volScale
        nums["STRUCT"] = struct
        val missing = ArrayList<String>()
        if (oiDeltaPct != null) nums["OI_DELTA_PCT"] = oiDeltaPct else missing.add("OI_DELTA_PCT")
        return TelemetrySnapshot(
            observationId = "local-$symbol-$tf-$barCloseMs",
            symbol = symbol,
            timeframe = tf,
            barOpenTimeMs = barCloseMs - 899_999L,
            barCloseTimeMs = barCloseMs,
            capturedAtMs = capturedAtMs,
            captureLagMs = capturedAtMs - barCloseMs,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = if (missing.isEmpty()) TelemetryAvailability.AVAILABLE else TelemetryAvailability.PARTIAL,
            schemaVersion = "dmiatrl2_local_v5",
            numericValues = nums,
            booleanValues = mapOf("IS_CLEAN_BULL" to isCleanBull),
            missingFields = missing
        )
    }

    private fun intensityRule(id: String, revision: Int, minIntensity: Double, cooldown: Int = 2) =
        ResearchRuleRecord(
            rule = TelemetryRule(
                id = id,
                name = "PIPELINE_SMOKE_TEST",
                enabled = true,
                timeframeFilter = "15m",
                cooldownScans = cooldown,
                conditions = ConditionGroup(
                    all = listOf(
                        NumericCondition(NumericField.VOL_SCALE, NumericOp.GTE, 0.5, lookbackScans = 0),
                        NumericCondition(NumericField.RAW_INTENSITY, NumericOp.GTE, minIntensity, lookbackScans = 0),
                        NumericCondition(NumericField.OI_DELTA_PCT, NumericOp.GTE, -5.0, lookbackScans = 0)
                    )
                ),
                actions = listOf(
                    RecordEventAction("smoke", preTriggerScans = 2, postTriggerScans = 2),
                    TagEventAction("smoke", trackOutcomeMinutes = 15)
                )
            ),
            metadata = ResearchRuleMetadata(revision = revision, direction = RuleDirection.NEUTRAL)
        )

    @Test
    fun editedRuleRevision_reEvaluatesCurrentClosedBarImmediatelyWithoutDuplicates() {
        val barClose = 1_798_401_599_999L
        val recorder = LocalRuleEventRecorder()
        val rev1 = intensityRule("rule-92331fd7", revision = 1, minIntensity = 5.0)
        val rev2 = intensityRule("rule-92331fd7", revision = 2, minIntensity = 1.49)

        // First scan with rev=1 misses (4.63 < 5.0), advances market bar-close watermark
        val step1 = recorder.onSnapshot(snap(barCloseMs = barClose, rawIntensity = 4.63), listOf(rev1))
        assertEquals(0, step1.newlyTriggeredCount)
        assertEquals(0, step1.alreadyEvaluatedCount)

        // Edit rule to rev=2 and re-scan the EXACT same closed bar -> MUST trigger immediately
        val step2 = recorder.onSnapshot(snap(barCloseMs = barClose, rawIntensity = 4.63), listOf(rev2))
        assertEquals(1, step2.newlyTriggeredCount)
        assertEquals(1, step2.updatedEvents.size)
        assertEquals(1, step2.updatedOutcomes.size)
        assertEquals(2, step2.updatedEvents[0].ruleRevision)
        assertEquals(0, step2.alreadyEvaluatedCount)

        // Re-scan rev=2 on the SAME closed bar -> MUST NOT duplicate-trigger; wm skip increments
        val step3 = recorder.onSnapshot(snap(barCloseMs = barClose, rawIntensity = 4.63), listOf(rev2))
        assertEquals(0, step3.newlyTriggeredCount)
        assertEquals(1, step3.alreadyEvaluatedCount)
        assertTrue(step3.updatedEvents.isEmpty())

        // Simulate restart: restore exported per-rule watermarks -> still does not re-trigger rev=2
        val recorder2 = LocalRuleEventRecorder()
        recorder2.restoreState(
            barCloseByKey = recorder.exportLastEvaluatedBarClose(),
            cooldownByKey = recorder.exportCooldownRemaining(),
            existingEventIds = emptyList(),
            ruleBarCloseByKey = recorder.exportLastRuleBarClose()
        )
        val stepAfterRestart = recorder2.onSnapshot(snap(barCloseMs = barClose, rawIntensity = 4.63), listOf(rev2))
        assertEquals(0, stepAfterRestart.newlyTriggeredCount)
        assertEquals(1, stepAfterRestart.alreadyEvaluatedCount)
    }

    @Test
    fun tenSimultaneousMatches_allRecordedWithDefaultConfig() {
        val defaultCfg = BoundedRecordingConfig()
        assertTrue("Default maxConcurrentSessions should cover broad sweeps", defaultCfg.maxConcurrentSessions >= 10)
        val recorder = LocalRuleEventRecorder(defaultCfg)
        val rule = intensityRule("rule-sweep", revision = 1, minIntensity = 1.49)
        val symbols = listOf(
            "AIOTUSDT", "BLESSUSDT", "BTWUSDT", "HOMEUSDT", "INITUSDT",
            "MAGMAUSDT", "PIPPINUSDT", "RIVERUSDT", "SKYAIUSDT", "THEUSDT"
        )
        var triggered = 0
        var capSkipped = 0
        for (sym in symbols) {
            val res = recorder.onSnapshot(snap(symbol = sym, rawIntensity = 2.5), listOf(rule))
            triggered += res.newlyTriggeredCount
            capSkipped += res.sessionCapSkippedCount
        }
        assertEquals(10, triggered)
        assertEquals(0, capSkipped)
        assertEquals(10, recorder.activeSessionCount())
        assertEquals(10, recorder.activeOutcomeCount())
    }

    @Test
    fun skipCounters_trackTriggeredWmCooldownMissingLookbackAndSessionCap() {
        val bar1 = 1_798_401_599_999L
        val bar2 = bar1 + 900_000L
        val recorder = LocalRuleEventRecorder(BoundedRecordingConfig(maxConcurrentSessions = 1))
        val rule = intensityRule("rule-cnt", revision = 1, minIntensity = 1.0, cooldown = 2)

        // 1. Trigger BTCUSDT on bar1 (occupies the 1 session slot)
        val s1 = recorder.onSnapshot(snap(symbol = "BTCUSDT", barCloseMs = bar1, rawIntensity = 3.0), listOf(rule))
        assertEquals(1, s1.newlyTriggeredCount)

        // 2. Re-scan BTCUSDT on bar1 -> alreadyEvaluated (wm)
        val s2 = recorder.onSnapshot(snap(symbol = "BTCUSDT", barCloseMs = bar1, rawIntensity = 3.0), listOf(rule))
        assertEquals(1, s2.alreadyEvaluatedCount)

        // 3. ETHUSDT matches on bar1 but activeTrajectories == maxConcurrentSessions(1) -> sessionCapSkipped
        val s3 = recorder.onSnapshot(snap(symbol = "ETHUSDT", barCloseMs = bar1, rawIntensity = 3.0), listOf(rule))
        assertEquals(0, s3.newlyTriggeredCount)
        assertEquals(1, s3.sessionCapSkippedCount)

        // 4. SOLUSDT missing OI_DELTA_PCT on bar1 -> missingLookback
        val s4 = recorder.onSnapshot(snap(symbol = "SOLUSDT", barCloseMs = bar1, oiDeltaPct = null), listOf(rule))
        assertEquals(0, s4.newlyTriggeredCount)
        assertEquals(1, s4.missingLookbackCount)

        // 5. Next bar for BTCUSDT (bar2): cooldown starts at 2, decrements to 1 -> cooldownSuppressed
        val s5 = recorder.onSnapshot(snap(symbol = "BTCUSDT", barCloseMs = bar2, rawIntensity = 3.0), listOf(rule))
        assertEquals(0, s5.newlyTriggeredCount)
        assertEquals(1, s5.cooldownSuppressedCount)

        val summary = formatRecorderCycleSummary(
            triggered = 1,
            alreadyEvaluated = 1,
            cooldown = 1,
            missingLookback = 1,
            sessionCapSkipped = 1,
            conflicts = 0
        )
        assertEquals("triggered=1 · skip: wm=1, cd=1, lb=1, cap=1", summary)
    }

    @Test
    fun hydrateLookbackBuffer_enablesDeltaAndBecameOnFirstScanAfterRestart() {
        val t0 = 1_798_400_000_000L
        val t1 = t0 + 900_000L
        val persistedHistory = listOf(
            snap(symbol = "BTCUSDT", tf = "15m", barCloseMs = t0, struct = 50.0, isCleanBull = false)
        )
        val recorder = LocalRuleEventRecorder()
        val hydrated = recorder.hydrateLookbackBuffer(persistedHistory)
        assertEquals(1, hydrated)
        assertEquals(1, recorder.lookbackWindowSize("BTCUSDT", "15m"))
        assertEquals("Hydration must not trigger or advance watermarks", 0, recorder.activeSessionCount())

        val deltaAndBecameRule = ResearchRuleRecord(
            rule = TelemetryRule(
                id = "rule-lb",
                name = "Delta + Became",
                enabled = true,
                timeframeFilter = "15m",
                conditions = ConditionGroup(
                    all = listOf(
                        NumericCondition(NumericField.STRUCT, NumericOp.DELTA_GTE, 10.0, lookbackScans = 1),
                        BooleanCondition(BooleanField.IS_CLEAN_BULL, BooleanOp.BECAME, true, lookbackScans = 1)
                    )
                )
            ),
            metadata = ResearchRuleMetadata(revision = 1, direction = RuleDirection.BULLISH)
        )

        // First live bar after restart compares cleanly against hydrated t0!
        val res = recorder.onSnapshot(
            snap(symbol = "BTCUSDT", tf = "15m", barCloseMs = t1, struct = 65.0, isCleanBull = true),
            listOf(deltaAndBecameRule)
        )
        assertEquals(1, res.newlyTriggeredCount)
        assertEquals(0, res.missingLookbackCount)
    }

    @Test
    fun persistedEngineStateAndConfig_backwardCompatibleWithLegacyJson() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val legacyState = json.decodeFromString(
            PersistedEngineState.serializer(),
            """{"lastEvaluatedBarClose":{"BTCUSDT|15m":1798401599999},"savedAtMs":1798402268222}"""
        )
        assertEquals(1, legacyState.lastEvaluatedBarClose.size)
        assertTrue(legacyState.lastRuleBarClose.isEmpty())

        val defaultFromEmpty = json.decodeFromString(BoundedRecordingConfig.serializer(), "{}")
        assertEquals(64, defaultFromEmpty.maxConcurrentSessions)
    }

    @Test
    fun legacyRev1EventId_blocksDuplicateRev1ButAllowsRev2() {
        val barClose = 1_798_401_599_999L
        val recorder = LocalRuleEventRecorder()
        recorder.restoreState(
            barCloseByKey = mapOf("AIOTUSDT|15m" to barClose),
            cooldownByKey = emptyMap(),
            existingEventIds = listOf("local-rule-leg-AIOTUSDT-15m-$barClose")
        )
        val rev1 = intensityRule("rule-leg", revision = 1, minIntensity = 1.0)
        val rev2 = intensityRule("rule-leg", revision = 2, minIntensity = 1.0)

        val r1 = recorder.onSnapshot(snap(barCloseMs = barClose, rawIntensity = 2.0), listOf(rev1))
        assertEquals(0, r1.newlyTriggeredCount)
        assertEquals(1, r1.conflictsSkippedCount)

        val r2 = recorder.onSnapshot(snap(barCloseMs = barClose, rawIntensity = 2.0), listOf(rev2))
        assertEquals(1, r2.newlyTriggeredCount)
        assertEquals(0, r2.conflictsSkippedCount)
    }
}
