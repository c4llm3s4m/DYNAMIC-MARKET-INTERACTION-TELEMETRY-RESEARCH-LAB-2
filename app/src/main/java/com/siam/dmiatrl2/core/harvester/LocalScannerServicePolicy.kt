package com.siam.dmiatrl2.core.harvester

import java.util.Locale

data class BackgroundScanState(
    val isServiceRunning: Boolean = false,
    val pausedBySystemTimeout: Boolean = false,
    val serviceStartedAtMs: Long = 0L
) {
    fun elapsedMs(nowMs: Long): Long =
        if (isServiceRunning && serviceStartedAtMs > 0L) (nowMs - serviceStartedAtMs).coerceAtLeast(0L) else 0L
}

/**
 * Pure-Kotlin formatting & policy helpers for [ScannerForegroundService].
 */
object LocalScannerServicePolicy {

    fun formatShortDuration(elapsedMs: Long): String {
        val totalMin = (elapsedMs.coerceAtLeast(0L) / 60_000L).toInt()
        val hours = totalMin / 60
        val mins = totalMin % 60
        return String.format(Locale.US, "%dh%02dm", hours, mins)
    }

    fun formatOngoingNotificationText(
        scopeLabel: String,
        timeframes: List<String>,
        statusNote: String,
        lastRecorderSummary: String?,
        elapsedMs: Long
    ): String {
        val tfPart = timeframes.joinToString("/").ifBlank { "5m/15m" }
        val durationPart = formatShortDuration(elapsedMs)
        val core = "$scopeLabel · $tfPart · $durationPart"
        return when {
            statusNote.startsWith("Scanning ") -> "$core · $statusNote"
            !lastRecorderSummary.isNullOrBlank() -> "$core · $lastRecorderSummary"
            else -> "$core · $statusNote"
        }
    }

    /** Only start/keep the FGS running when user explicitly opted in and Android has not timed it out. */
    fun shouldRunForegroundService(isSchedulerRunning: Boolean, pausedBySystemTimeout: Boolean): Boolean =
        isSchedulerRunning && !pausedBySystemTimeout
}
