package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.engine.LocalCaptureMatcher
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * JVM verification tests for Stage 4 standalone guarantees:
 * 1. Startup recovery converts stale `COLLECTING` trajectories & `PENDING` outcomes to `INTERRUPTED`
 *    while preserving genuine `PRE`/`TRIGGER` points verbatim (never fabricating `POST`).
 * 2. `LocalCaptureMatcher` prefers exact matching `DMIATRL2_LOCAL_ENGINE` bars and falls back
 *    honestly to `DMIATRL2_CHART_ONLY` for older historical candles, different symbols, or TF mismatches.
 * 3. `AndroidManifest.xml` contains NO `READ_TELEMETRY` permission and NO `com.siam.perpradarscanner` query.
 * 4. `LocalMlHarvestStore` daily UTC CSV headers declare explicit `schemaVersion`, `provenance`,
 *    and `missingFields` columns by name.
 */
class Stage4StandaloneTest {

    @Test
    fun startupRecovery_marksCollectingAndPendingAsInterrupted_preservingPoints() {
        val prePt = TrajectoryPoint(
            stepOffset = -1, role = TrajectoryRole.PRE, timestampMs = 1_000L,
            barOpenTimeMs = 700L, isClosed = true, price = 99.0,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = TelemetryAvailability.AVAILABLE,
            numericValues = mapOf("STRUCT" to 60.0)
        )
        val trigPt = prePt.copy(stepOffset = 0, role = TrajectoryRole.TRIGGER, timestampMs = 1_300L, price = 100.0)

        val collecting = RecordedObservationEvent(
            eventId = "ev-1", ruleId = "r1", symbol = "BTCUSDT", timeframe = ChartTimeframe.M5,
            triggerTimestampMs = 1_300L, capturedAtMs = 1_300L,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = TelemetryAvailability.AVAILABLE,
            recordingStatus = RecordingStatus.COLLECTING,
            targetPrePoints = 1, targetPostPoints = 5,
            points = listOf(prePt, trigPt)
        )
        val alreadyComplete = collecting.copy(eventId = "ev-2", recordingStatus = RecordingStatus.COMPLETE)

        val recoveredEvents = StartupRecoveryHelper.recoverInterruptedEvents(listOf(collecting, alreadyComplete))
        assertEquals(1, recoveredEvents.size)
        assertEquals("ev-1", recoveredEvents[0].eventId)
        assertEquals(RecordingStatus.INTERRUPTED, recoveredEvents[0].recordingStatus)
        assertEquals("PRE and TRIGGER points must remain verbatim without fabricated POST", 2, recoveredEvents[0].points.size)
        assertEquals(listOf(-1, 0), recoveredEvents[0].points.map { it.stepOffset })

        val pendingOut = TrackedOutcome(
            outcomeId = "o-1", eventId = "ev-1", ruleId = "r1", ruleRevision = 1,
            direction = RuleDirection.NEUTRAL, symbol = "BTCUSDT", timeframe = ChartTimeframe.M5,
            status = OutcomeStatus.PENDING, triggeredAtMs = 1_300L, expiresAtMs = 10_000L,
            entryPrice = 100.0, currentPrice = 100.0
        )
        val resolvedOut = pendingOut.copy(outcomeId = "o-2", status = OutcomeStatus.RESOLVED)

        val recoveredOutcomes = StartupRecoveryHelper.recoverInterruptedOutcomes(listOf(pendingOut, resolvedOut))
        assertEquals(1, recoveredOutcomes.size)
        assertEquals("o-1", recoveredOutcomes[0].outcomeId)
        assertEquals(OutcomeStatus.INTERRUPTED, recoveredOutcomes[0].status)
    }

    @Test
    fun captureMatcher_matchesExactLocalBar_andFallsBackForHistoricalOrTfMismatch() {
        val localSnap = TelemetrySnapshot(
            observationId = "local-BTCUSDT-5m-1735000299999",
            symbol = "BTCUSDT",
            timeframe = "5m",
            barOpenTimeMs = 1_735_000_000_000L,
            barCloseTimeMs = 1_735_000_299_999L,
            capturedAtMs = 1_735_000_302_000L,
            captureLagMs = 2_001L,
            provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
            availability = TelemetryAvailability.AVAILABLE,
            schemaVersion = "dmiatrl2_local_v5",
            numericValues = mapOf("STRUCT" to 78.0)
        )
        val legacySnap = localSnap.copy(provenance = ObservationProvenance.SCANNER_IPC_LIVE)

        // Exact matching closed bar -> DMIATRL2_LOCAL_ENGINE
        val exact = LocalCaptureMatcher.resolveCapture(
            candidates = listOf(localSnap),
            targetSymbol = "BTCUSDT",
            targetTimeframe = "5m",
            candleOpenTimeMs = 1_735_000_000_000L,
            candleCloseTimeMs = 1_735_000_299_999L,
            isCandleClosed = true
        )
        assertEquals(ObservationProvenance.DMIATRL2_LOCAL_ENGINE, exact.provenance)
        assertNotNull(exact.matchedSnapshot)

        // Older historical candle -> MUST fall back to DMIATRL2_CHART_ONLY
        val historical = LocalCaptureMatcher.resolveCapture(
            candidates = listOf(localSnap),
            targetSymbol = "BTCUSDT",
            targetTimeframe = "5m",
            candleOpenTimeMs = 1_734_999_700_000L,
            candleCloseTimeMs = 1_734_999_999_999L,
            isCandleClosed = true
        )
        assertEquals(ObservationProvenance.DMIATRL2_CHART_ONLY, historical.provenance)
        assertNull(historical.matchedSnapshot)

        // Strict timeframe check: "1m" must NEVER match "5m"
        val tfMismatch = LocalCaptureMatcher.resolveCapture(
            candidates = listOf(localSnap),
            targetSymbol = "BTCUSDT",
            targetTimeframe = "1m",
            candleOpenTimeMs = 1_735_000_000_000L,
            candleCloseTimeMs = 1_735_000_299_999L,
            isCandleClosed = true
        )
        assertEquals(ObservationProvenance.DMIATRL2_CHART_ONLY, tfMismatch.provenance)

        // Legacy SCANNER_IPC_LIVE snapshots must NOT satisfy live Capture Now
        val legacyRejected = LocalCaptureMatcher.resolveCapture(
            candidates = listOf(legacySnap),
            targetSymbol = "BTCUSDT",
            targetTimeframe = "5m",
            candleOpenTimeMs = 1_735_000_000_000L,
            candleCloseTimeMs = 1_735_000_299_999L,
            isCandleClosed = true
        )
        assertEquals(ObservationProvenance.DMIATRL2_CHART_ONLY, legacyRejected.provenance)
    }

    @Test
    fun androidManifest_hasNoReadTelemetryPermissionOrScannerQueries() {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml")
        )
        val manifest = candidates.firstOrNull { it.exists() }
        assertNotNull("AndroidManifest.xml must be readable from test cwd", manifest)
        val xml = manifest!!.readText(Charsets.UTF_8)
        assertFalse("READ_TELEMETRY permission must be removed", xml.contains("READ_TELEMETRY"))
        assertFalse("PerpRadarScanner package query must be removed", xml.contains("com.siam.perpradarscanner"))
        assertTrue("INTERNET permission must remain", xml.contains("android.permission.INTERNET"))
    }

    @Test
    fun localMlHarvestStore_headersExposeExplicitSchemaProvenanceAndMissingFields() {
        val dir = Files.createTempDirectory("dmiatrl2_s4_harvest").toFile()
        try {
            val store = LocalMlHarvestStore(dir, usableSpaceBytesProvider = { 5_000L * 1_048_576L })
            assertTrue("schemaVersion" in store.headerCols)
            assertTrue("provenance" in store.headerCols)
            assertTrue("missingFields" in store.headerCols)
            assertEquals("dmiatrl2_harvest_v4_compact", LocalMlHarvestStore.ARCHIVE_SCHEMA_TAG)
        } finally {
            dir.deleteRecursively()
        }
    }
}
