package com.siam.dmiatrl2.core.telemetry

/**
 * Verified read-only IPC contract constants for PerpRadarScanner's [TelemetryProvider].
 *
 * Source verified directly against `com.siam.perpradarscanner.telemetry.TelemetryProvider`
 * and `PerpRadarScanner/app/src/main/AndroidManifest.xml` (read-only).
 *
 * IMPORTANT:
 * - Transport is `ContentResolver.openFileDescriptor(uri, "r")` (pipe `ParcelFileDescriptor`).
 * - `query()` always returns `null`; `insert()`, `update()`, and `delete()` throw
 *   `UnsupportedOperationException`.
 * - Permission `com.siam.perpradarscanner.permission.READ_TELEMETRY` has
 *   `android:protectionLevel="signature"` — DMIATRL2 MUST share Scanner's signing key on device.
 * - PaperBot routes (`/bot_trades`, `/bot_archive`) are intentionally excluded from DMIATRL2.
 */
object ScannerIpcContract {
    const val SCANNER_PACKAGE = "com.siam.perpradarscanner"
    const val AUTHORITY = "com.siam.perpradarscanner.telemetry"
    const val READ_PERMISSION = "com.siam.perpradarscanner.permission.READ_TELEMETRY"

    const val MIME_JSON = "application/json"
    const val MIME_CSV = "text/csv"

    // Currently exposed research-eligible routes in PerpRadarScanner
    const val PATH_RULES = "rules"
    const val PATH_OUTCOMES = "outcomes"
    const val PATH_TRAJECTORIES = "trajectories"

    const val URI_RULES = "content://$AUTHORITY/$PATH_RULES"
    const val URI_OUTCOMES = "content://$AUTHORITY/$PATH_OUTCOMES"
    const val URI_TRAJECTORIES = "content://$AUTHORITY/$PATH_TRAJECTORIES"

    // PaperBot routes exist in Scanner but are strictly OUT OF SCOPE for DMIATRL2:
    // - content://com.siam.perpradarscanner.telemetry/bot_trades
    // - content://com.siam.perpradarscanner.telemetry/bot_archive

    // Verified schema versions emitted by PerpRadarScanner
    const val OUTCOMES_CSV_SCHEMA_VERSION = "scanner_outcomes_v2"
    const val SINGLE_OUTCOME_TRAJECTORY_SCHEMA_VERSION = "scanner_outcome_trajectory_v1"
    const val BULK_TRAJECTORY_CSV_SCHEMA_VERSION = "scanner_outcome_trajectory_v2"
    const val ML_HARVEST_CSV_SCHEMA_VERSION = 4

    // Default freshness window before live IPC data is labeled STALE (ms)
    const val DEFAULT_STALE_THRESHOLD_MS = 120_000L
}
