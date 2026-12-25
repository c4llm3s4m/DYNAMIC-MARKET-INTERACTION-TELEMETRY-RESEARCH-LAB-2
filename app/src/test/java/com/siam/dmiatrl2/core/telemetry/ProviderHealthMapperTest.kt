package com.siam.dmiatrl2.core.telemetry

import com.siam.dmiatrl2.core.harvester.AllowedExportType
import com.siam.dmiatrl2.core.harvester.RecordingStatus
import com.siam.dmiatrl2.core.rules.ResearchRule
import com.siam.dmiatrl2.core.rules.RuleDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderHealthMapperTest {

    @Test
    fun mapsFailureKindsToExactHealthStates() {
        val now = 1_798_200_000_000L

        assertEquals(
            ProviderHealthState.NOT_INSTALLED,
            ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.PACKAGE_NOT_INSTALLED, now).state
        )
        assertEquals(
            ProviderHealthState.NOT_INSTALLED,
            ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.PROVIDER_MISSING, now).state
        )
        assertEquals(
            ProviderHealthState.PERMISSION_DENIED,
            ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.PERMISSION_DENIED, now).state
        )
        assertEquals(
            ProviderHealthState.NO_DATA,
            ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.EMPTY_OR_NOT_FOUND, now).state
        )
        assertEquals(
            ProviderHealthState.ERROR,
            ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.IO_OR_PARSE_ERROR, now).state
        )
    }

    @Test
    fun mapsPayloadFreshnessAndEmptyRecordsCorrectly() {
        val now = 1_798_200_000_000L
        val threshold = 120_000L

        val empty = ProviderHealthMapper.fromPayload(0, now, now, threshold)
        assertEquals(ProviderHealthState.NO_DATA, empty.state)

        val missingTs = ProviderHealthMapper.fromPayload(3, null, now, threshold)
        assertEquals(ProviderHealthState.STALE, missingTs.state)
        assertNull(missingTs.latestTimestampMs)

        val exactBoundary = ProviderHealthMapper.fromPayload(2, now - threshold, now, threshold)
        assertEquals(ProviderHealthState.CONNECTED, exactBoundary.state)
        assertEquals(threshold, exactBoundary.ageMs)

        val stale = ProviderHealthMapper.fromPayload(2, now - threshold - 1L, now, threshold)
        assertEquals(ProviderHealthState.STALE, stale.state)
        assertEquals(threshold + 1L, stale.ageMs)

        val futureSkew = ProviderHealthMapper.fromPayload(1, now + 5_000L, now, threshold)
        assertEquals(ProviderHealthState.CONNECTED, futureSkew.state)
        assertEquals(0L, futureSkew.ageMs)
    }

    @Test
    fun captureLagNeverReturnsNegative() {
        assertEquals(0L, TelemetrySnapshot.computeCaptureLagMs(capturedAtMs = 900L, barCloseTimeMs = 1_000L))
        assertEquals(250L, TelemetrySnapshot.computeCaptureLagMs(capturedAtMs = 1_250L, barCloseTimeMs = 1_000L))
    }

    @Test
    fun contractAndArchitectureInvariantsHold() {
        assertEquals("com.siam.perpradarscanner.telemetry", ScannerIpcContract.AUTHORITY)
        assertEquals("com.siam.perpradarscanner.permission.READ_TELEMETRY", ScannerIpcContract.READ_PERMISSION)
        assertEquals("content://com.siam.perpradarscanner.telemetry/rules", ScannerIpcContract.URI_RULES)
        assertEquals("content://com.siam.perpradarscanner.telemetry/outcomes", ScannerIpcContract.URI_OUTCOMES)
        assertEquals("content://com.siam.perpradarscanner.telemetry/trajectories", ScannerIpcContract.URI_TRAJECTORIES)

        // Default rule must be disabled and neutral
        val rule = ResearchRule()
        assertFalse(rule.enabled)
        assertEquals(RuleDirection.NEUTRAL, rule.direction)

        // Exactly two export types permitted
        assertEquals(
            setOf(AllowedExportType.TRAJECTORY_EXPORT, AllowedExportType.ML_HARVEST_EXPORT),
            AllowedExportType.entries.toSet()
        )

        // All required recording and provenance states exist
        assertTrue(ObservationProvenance.entries.contains(ObservationProvenance.SCANNER_IPC_LIVE))
        assertTrue(ObservationProvenance.entries.contains(ObservationProvenance.SCANNER_IMPORTED_ARCHIVE))
        assertTrue(ObservationProvenance.entries.contains(ObservationProvenance.DMIATRL2_CHART_ONLY))
        assertEquals(
            setOf(
                RecordingStatus.COLLECTING,
                RecordingStatus.COMPLETE,
                RecordingStatus.INTERRUPTED,
                RecordingStatus.INCOMPLETE
            ),
            RecordingStatus.entries.toSet()
        )
    }
}
