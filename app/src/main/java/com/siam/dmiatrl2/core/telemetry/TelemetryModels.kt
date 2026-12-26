package com.siam.dmiatrl2.core.telemetry

import kotlinx.serialization.Serializable

/**
 * Mandatory provenance tag attached to every observation persisted or rendered in DMIATRL2.
 * Missing telemetry must NEVER be fabricated from OHLCV or chart indicators.
 *
 * Note: [SCANNER_IPC_LIVE] is retained solely for backward-compatible deserialization of
 * historical SQLite rows captured prior to Stage 4 (live IPC retired in Stage 4).
 */
@Serializable
enum class ObservationProvenance(val label: String) {
    /** Historical observation fetched via PerpRadarScanner IPC prior to Stage 4 retirement. */
    SCANNER_IPC_LIVE("Scanner Archive (Legacy IPC)"),

    /** Historical observation parsed from a header-validated Scanner ML Harvest CSV/ZIP archive. */
    SCANNER_IMPORTED_ARCHIVE("Scanner Archive"),

    /** Chart OHLCV / pure indicator observation recorded without V5 telemetry. */
    DMIATRL2_CHART_ONLY("Chart Only"),

    /** Telemetry computed locally by DMIATRL2's ported pure-Kotlin V5 engine pipeline. */
    DMIATRL2_LOCAL_ENGINE("Local Engine"),

    /** Historical candle telemetry reconstructed on-demand strictly from data <= barCloseTimeMs. */
    DMIATRL2_HISTORICAL_RECONSTRUCTED("Historical (Reconstructed)")
}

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
