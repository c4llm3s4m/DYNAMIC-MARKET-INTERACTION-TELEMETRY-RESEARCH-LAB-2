package com.siam.dmiatrl2.core.harvester

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalScannerServicePolicyTest {

    @Test
    fun formatShortDuration_handlesZeroMinutesAndHours() {
        assertEquals("0h00m", LocalScannerServicePolicy.formatShortDuration(0L))
        assertEquals("0h00m", LocalScannerServicePolicy.formatShortDuration(-5_000L))
        assertEquals("0h12m", LocalScannerServicePolicy.formatShortDuration(12 * 60_000L))
        assertEquals("2h05m", LocalScannerServicePolicy.formatShortDuration((2 * 60 + 5) * 60_000L))
    }

    @Test
    fun formatOngoingNotificationText_prefersScanningProgressThenSummary() {
        val scanning = LocalScannerServicePolicy.formatOngoingNotificationText(
            scopeLabel = "Top 25",
            timeframes = listOf("5m", "15m"),
            statusNote = "Scanning 12/50 · w 180/2400",
            lastRecorderSummary = "triggered=2 · skip: wm=10, cd=0, lb=0, cap=0",
            elapsedMs = 7 * 60_000L
        )
        assertEquals("Top 25 · 5m/15m · 0h07m · Scanning 12/50 · w 180/2400", scanning)

        val idleBetweenCycles = LocalScannerServicePolicy.formatOngoingNotificationText(
            scopeLabel = "Top 25",
            timeframes = listOf("5m", "15m"),
            statusNote = "Scanned 50/50 · w 240/2400",
            lastRecorderSummary = "triggered=2 · skip: wm=10, cd=0, lb=0, cap=0",
            elapsedMs = 65 * 60_000L
        )
        assertEquals("Top 25 · 5m/15m · 1h05m · triggered=2 · skip: wm=10, cd=0, lb=0, cap=0", idleBetweenCycles)
    }

    @Test
    fun shouldRunForegroundService_requiresOptInAndNoTimeout() {
        assertTrue(LocalScannerServicePolicy.shouldRunForegroundService(isSchedulerRunning = true, pausedBySystemTimeout = false))
        assertFalse(LocalScannerServicePolicy.shouldRunForegroundService(isSchedulerRunning = false, pausedBySystemTimeout = false))
        assertFalse(LocalScannerServicePolicy.shouldRunForegroundService(isSchedulerRunning = true, pausedBySystemTimeout = true))
    }

    @Test
    fun backgroundScanState_elapsedZeroWhenStopped() {
        val stopped = BackgroundScanState(isServiceRunning = false, serviceStartedAtMs = 1_000L)
        assertEquals(0L, stopped.elapsedMs(60_000L))

        val running = BackgroundScanState(isServiceRunning = true, serviceStartedAtMs = 1_000L)
        assertEquals(59_000L, running.elapsedMs(60_000L))
    }
}
