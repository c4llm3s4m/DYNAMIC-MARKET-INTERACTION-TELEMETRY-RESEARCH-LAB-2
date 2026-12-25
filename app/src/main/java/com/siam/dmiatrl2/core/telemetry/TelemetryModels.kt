package com.siam.dmiatrl2.core.telemetry

import kotlinx.serialization.Serializable

/**
 * Mandatory provenance tag attached to every observation persisted or rendered in DMIATRL2.
 * Missing Scanner telemetry must NEVER be fabricated from OHLCV or chart indicators.
 */
@Serializable
enum class ObservationProvenance(val label: String) {
    /** Live or recent observation fetched via PerpRadarScanner `TelemetryProvider` IPC. */
    SCANNER_IPC_LIVE("Scanner IPC Live"),

    /** Historical observation parsed from a header-validated Scanner ML Harvest CSV/ZIP archive. */
    SCANNER_IMPORTED_ARCHIVE("Scanner Archive"),

    /** Chart OHLCV / pure indicator observation recorded without Scanner telemetry. */
    DMIATRL2_CHART_ONLY("Chart Only"),

    /** Telemetry computed locally by DMIATRL2's ported pure-Kotlin V5 engine pipeline. */
    DMIATRL2_LOCAL_ENGINE("Local Engine")
}

/**
 * Explicit health states for the PerpRadarScanner `TelemetryProvider` IPC link.
 */
@Serializable
enum class ProviderHealthState(val label: String) {
    CONNECTED("Connected"),
    STALE("Stale"),
    NO_DATA("No Data"),
    PERMISSION_DENIED("Permission Denied"),
    NOT_INSTALLED("Not Installed"),
    ERROR("Error")
}

/**
 * Result of checking or reading from PerpRadarScanner's `TelemetryProvider`.
 */
@Serializable
data class ProviderHealthStatus(
    val state: ProviderHealthState,
    val checkedAtMs: Long,
    val latestTimestampMs: Long? = null,
    val ageMs: Long? = null,
    val detail: String = ""
)

/**
 * Availability classification for a single telemetry snapshot payload.
 */
@Serializable
enum class TelemetryAvailability(val label: String) {
    AVAILABLE("Available"),
    PARTIAL("Partial"),
    NO_DATA("No Data")
}

/**
 * Typed telemetry snapshot preserving exact timing, freshness, provenance, and schema identity.
 * Values are strictly nullable/omitted when absent — never coerced to `0.0`.
 */
@Serializable
data class TelemetrySnapshot(
    val observationId: String,
    val symbol: String,
    val timeframe: String,
    val barOpenTimeMs: Long,
    val barCloseTimeMs: Long,
    val capturedAtMs: Long,
    val captureLagMs: Long,
    val provenance: ObservationProvenance,
    val availability: TelemetryAvailability,
    val schemaVersion: String,
    val headerFingerprint: String? = null,
    val methodologyTag: String = "",
    val sourceEntry: String? = null,
    val numericValues: Map<String, Double> = emptyMap(),
    val enumValues: Map<String, String> = emptyMap(),
    val booleanValues: Map<String, Boolean> = emptyMap(),
    val missingFields: List<String> = emptyList()
) {
    companion object {
        /** Computes non-negative lag between capture time and bar close time. */
        fun computeCaptureLagMs(capturedAtMs: Long, barCloseTimeMs: Long): Long =
            (capturedAtMs - barCloseTimeMs).coerceAtLeast(0L)
    }
}

/**
 * Typed outcome wrapper for IPC reads so callers always handle health states explicitly.
 */
sealed interface IpcReadResult<out T> {
    data class Success<T>(
        val data: T,
        val health: ProviderHealthStatus
    ) : IpcReadResult<T>

    data class Unavailable(
        val health: ProviderHealthStatus
    ) : IpcReadResult<Nothing>
}
