package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartSelection
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.OhlcvCandle
import com.siam.dmiatrl2.core.engine.LocalCaptureMatcher
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import com.siam.dmiatrl2.ui.chart.evaluateSelectionTelemetryMatch
import com.siam.dmiatrl2.ui.chart.resolveInspectedSnapshot
import com.siam.dmiatrl2.ui.rules.resolveAuthoringPathOnSave
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V11TargetedFixesTest {

    private fun sampleSnapshot(
        symbol: String = "BTCUSDT",
        timeframe: String = "15m",
        barOpenMs: Long = 1_798_248_600_000L,
        barCloseMs: Long = 1_798_249_499_999L,
        deltaPct: Double = 2.4,
        struct: Double = 95.0
    ) = TelemetrySnapshot(
        observationId = "local-$symbol-$timeframe-$barCloseMs",
        symbol = symbol,
        timeframe = timeframe,
        barOpenTimeMs = barOpenMs,
        barCloseTimeMs = barCloseMs,
        capturedAtMs = barCloseMs + 5_000L,
        captureLagMs = 5_000L,
        provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
        availability = TelemetryAvailability.AVAILABLE,
        schemaVersion = "dmiatrl2_local_v5",
        numericValues = mapOf(
            "LIVE_PRICE" to 49_979.6,
            "STRUCT" to struct,
            "DELTA_PCT" to deltaPct
        ),
        enumValues = mapOf("CONFIRMED_STAGE" to "RANGEBOUND / ROTATION")
    )

    @Test
    fun inspectorReturnsExactMatchedSnapshotAndNeverSubstitutesLatest() {
        val schedulerSnap = sampleSnapshot(deltaPct = 2.4)
        val unrelatedLiveSnap = sampleSnapshot(
            barOpenMs = 1_798_249_500_000L,
            barCloseMs = 1_798_250_399_999L,
            deltaPct = 0.07
        )
        val selectedCandle = ChartSelection.CandleSelection(
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            openTimeMs = schedulerSnap.barOpenTimeMs,
            closeTimeMs = schedulerSnap.barCloseTimeMs,
            open = 49_993.9,
            high = 50_063.8,
            low = 49_979.2,
            close = 49_979.6,
            volume = 1_160.3,
            isClosed = true
        )
        val (matched, note) = evaluateSelectionTelemetryMatch(
            selection = selectedCandle,
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            latestCandle = OhlcvCandle(
                unrelatedLiveSnap.barOpenTimeMs,
                unrelatedLiveSnap.barCloseTimeMs,
                49_979.6, 50_010.0, 49_970.0, 49_989.2, 800.0, isClosed = true
            ),
            matcher = { candle ->
                LocalCaptureMatcher.resolveCapture(
                    candidates = listOf(schedulerSnap, unrelatedLiveSnap),
                    targetSymbol = "BTCUSDT",
                    targetTimeframe = "15m",
                    candleOpenTimeMs = candle.openTimeMs,
                    candleCloseTimeMs = candle.closeTimeMs,
                    isCandleClosed = candle.isClosed
                ).matchedSnapshot
            }
        )
        val inspected = resolveInspectedSnapshot(selectedCandle, matched)
        assertNotNull(inspected)
        assertEquals(schedulerSnap.observationId, inspected?.observationId)
        assertEquals(2.4, inspected?.numericValues?.get("DELTA_PCT") ?: Double.NaN, 1e-9)
        assertTrue(note.contains(schedulerSnap.observationId))
    }

    @Test
    fun inspectorReportsUnavailableForOlderCandlePriceLineAndRange() {
        val latestSnap = sampleSnapshot()
        val olderCandle = ChartSelection.CandleSelection(
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            openTimeMs = 1_798_134_300_000L,
            closeTimeMs = 1_798_135_199_999L,
            open = 49_746.2,
            high = 49_761.0,
            low = 49_407.7,
            close = 49_577.2,
            volume = 4_808.1,
            isClosed = true
        )
        val (olderMatch, olderNote) = evaluateSelectionTelemetryMatch(
            selection = olderCandle,
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            latestCandle = null,
            matcher = { null }
        )
        assertNull(olderMatch)
        assertNull(resolveInspectedSnapshot(olderCandle, olderMatch))
        assertTrue(olderNote.contains("DMIATRL2_CHART_ONLY"))

        val priceLine = ChartSelection.PriceLevelSelection(
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            price = 48_989.8,
            selectedAtMs = 1_798_249_500_000L
        )
        val (lineMatch, lineNote) = evaluateSelectionTelemetryMatch(
            selection = priceLine,
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            latestCandle = null,
            matcher = { latestSnap }
        )
        assertNull(lineMatch)
        assertNull(resolveInspectedSnapshot(priceLine, latestSnap))
        assertTrue(lineNote.contains("anchor only"))

        val range = ChartSelection.RangeSelection(
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            startTimestampMs = 1_798_134_300_000L,
            endTimestampMs = 1_798_149_599_999L,
            startPrice = 49_000.0,
            endPrice = 50_000.0,
            barCount = 17,
            gapCount = 0
        )
        val (rangeMatch, rangeNote) = evaluateSelectionTelemetryMatch(
            selection = range,
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            latestCandle = null,
            matcher = { latestSnap }
        )
        assertNull(rangeMatch)
        assertNull(resolveInspectedSnapshot(range, latestSnap))
        assertTrue(rangeNote.contains("17 bars"))
    }

    @Test
    fun authoringPathPreservedAcrossJsonAndVisualRoundTrips() {
        val snap = sampleSnapshot()
        val session = LeanTelemetryDraftBuilder.sessionFromSnapshot(snap)
        val telemetryDraft = LeanTelemetryDraftBuilder.buildRuleRecord(
            session = session,
            checkedFieldIds = LeanTelemetryDraftBuilder.presetFieldIds(LeanRulePreset.CORE_V5, session),
            direction = RuleDirection.BEARISH
        )
        assertEquals(AuthoringPath.TELEMETRY_SELECTION, telemetryDraft.authoringPath)
        assertFalse(telemetryDraft.enabled)

        // Round-trip pure Scanner TelemetryRule JSON — no local metadata leaks
        val encoded = RuleJsonCodec.encode(telemetryDraft.rule)
        val decoded = RuleJsonCodec.decode(encoded).getOrThrow()
        val preservedFromDraft = resolveAuthoringPathOnSave(
            fallbackPath = AuthoringPath.JSON_EDITOR,
            draftId = telemetryDraft.id,
            savedId = decoded.id,
            draftPath = telemetryDraft.authoringPath,
            existingRule = null
        )
        assertEquals(AuthoringPath.TELEMETRY_SELECTION, preservedFromDraft)
        assertEquals(RuleDirection.BEARISH, telemetryDraft.direction)
        assertFalse(decoded.enabled)

        // Existing saved TELEMETRY_SELECTION rule edited in JSON tab still keeps TELEMETRY_SELECTION
        val preservedFromExisting = resolveAuthoringPathOnSave(
            fallbackPath = AuthoringPath.JSON_EDITOR,
            draftId = decoded.id,
            savedId = decoded.id,
            draftPath = AuthoringPath.VISUAL_BUILDER,
            existingRule = telemetryDraft
        )
        assertEquals(AuthoringPath.TELEMETRY_SELECTION, preservedFromExisting)

        // New JSON rule retains JSON_EDITOR
        assertEquals(
            AuthoringPath.JSON_EDITOR,
            resolveAuthoringPathOnSave(
                fallbackPath = AuthoringPath.JSON_EDITOR,
                draftId = "rule-json-new",
                savedId = "rule-json-new",
                draftPath = AuthoringPath.JSON_EDITOR,
                existingRule = null
            )
        )

        // New Visual Builder rule retains VISUAL_BUILDER even after switching to JSON editor and saving
        assertEquals(
            AuthoringPath.VISUAL_BUILDER,
            resolveAuthoringPathOnSave(
                fallbackPath = AuthoringPath.JSON_EDITOR,
                draftId = "rule-visual-new",
                savedId = "rule-visual-new",
                draftPath = AuthoringPath.VISUAL_BUILDER,
                existingRule = null
            )
        )
    }

    @Test
    fun evaluationSourceLabelsUseStandaloneTerminology() {
        assertEquals("Local Engine Snapshots", EvaluationSource.LIVE_SNAPSHOTS.label)
        assertFalse(EvaluationSource.LIVE_SNAPSHOTS.label.contains("/snapshot", ignoreCase = true))
        assertEquals("Persisted Snapshots", EvaluationSource.PERSISTED_HARVEST.label)
    }
}
