package com.siam.dmiatrl2.core.telemetry

import java.net.URLEncoder

/**
 * Optional read-only query filters supported by PerpRadarScanner `TelemetryProvider`
 * on `/snapshot`, `/events`, `/outcomes`, `/trajectories`, and `/ml_harvest`.
 *
 * STRICT INVARIANT: [timeframe] is passed verbatim for strict case-insensitive equality.
 * NEVER clamp `"1m"` -> `"5m"` here.
 */
data class TelemetryQuery(
    val symbol: String? = null,
    val timeframe: String? = null,
    val sinceMs: Long? = null,
    val limit: Int? = null
) {
    fun toQueryString(): String {
        val parts = ArrayList<String>(4)
        symbol?.trim()?.takeIf { it.isNotEmpty() }?.let {
            parts.add("symbol=${encode(it.uppercase())}")
        }
        timeframe?.trim()?.takeIf { it.isNotEmpty() }?.let {
            parts.add("timeframe=${encode(it)}")
        }
        sinceMs?.takeIf { it >= 0L }?.let {
            parts.add("sinceMs=$it")
        }
        limit?.takeIf { it > 0 }?.let {
            parts.add("limit=$it")
        }
        return parts.joinToString("&")
    }

    private fun encode(v: String): String = URLEncoder.encode(v, Charsets.UTF_8.name())
}

/**
 * Verified read-only IPC contract constants for PerpRadarScanner's [TelemetryProvider].
 *
 * Verified read-only against `com.siam.perpradarscanner.telemetry.TelemetryProvider`
 * and `TelemetryIpcModels.kt` (no Scanner edits made from DMIATRL2).
 *
 * - Transport: `ContentResolver.openFileDescriptor(uri, "r")` (pipe `ParcelFileDescriptor`).
 * - Permission: `com.siam.perpradarscanner.permission.READ_TELEMETRY` (`signature`).
 * - PaperBot routes (`/bot_trades`, `/bot_archive`) are strictly EXCLUDED from DMIATRL2.
 */
object ScannerIpcContract {
    const val SCANNER_PACKAGE = "com.siam.perpradarscanner"
    const val AUTHORITY = "com.siam.perpradarscanner.telemetry"
    const val READ_PERMISSION = "com.siam.perpradarscanner.permission.READ_TELEMETRY"

    const val MIME_JSON = "application/json"
    const val MIME_CSV = "text/csv"

    // Research-eligible routes exposed by PerpRadarScanner
    const val PATH_HEALTH = "health"
    const val PATH_SNAPSHOT = "snapshot"
    const val PATH_EVENTS = "events"
    const val PATH_RULES = "rules"
    const val PATH_OUTCOMES = "outcomes"
    const val PATH_TRAJECTORIES = "trajectories"
    const val PATH_ML_HARVEST = "ml_harvest"

    const val URI_HEALTH = "content://$AUTHORITY/$PATH_HEALTH"
    const val URI_SNAPSHOT = "content://$AUTHORITY/$PATH_SNAPSHOT"
    const val URI_EVENTS = "content://$AUTHORITY/$PATH_EVENTS"
    const val URI_RULES = "content://$AUTHORITY/$PATH_RULES"
    const val URI_OUTCOMES = "content://$AUTHORITY/$PATH_OUTCOMES"
    const val URI_TRAJECTORIES = "content://$AUTHORITY/$PATH_TRAJECTORIES"
    const val URI_ML_HARVEST = "content://$AUTHORITY/$PATH_ML_HARVEST"

    // Schema versions emitted by PerpRadarScanner
    const val OUTCOMES_CSV_SCHEMA_VERSION = "scanner_outcomes_v2"
    const val SINGLE_OUTCOME_TRAJECTORY_SCHEMA_VERSION = "scanner_outcome_trajectory_v1"
    const val BULK_TRAJECTORY_CSV_SCHEMA_VERSION = "scanner_outcome_trajectory_v2"
    const val ML_HARVEST_CSV_SCHEMA_VERSION = 4

    // Default freshness window before live IPC data is labeled STALE (ms)
    const val DEFAULT_STALE_THRESHOLD_MS = 180_000L

    /** Builds a strict read-only URI string with optional backward-compatible query params. */
    fun buildUri(path: String, query: TelemetryQuery = TelemetryQuery()): String {
        val base = "content://$AUTHORITY/$path"
        val qs = query.toQueryString()
        return if (qs.isEmpty()) base else "$base?$qs"
    }

    fun healthUri(): String = URI_HEALTH
    fun rulesUri(): String = URI_RULES
    fun snapshotUri(query: TelemetryQuery = TelemetryQuery()): String = buildUri(PATH_SNAPSHOT, query)
    fun eventsUri(query: TelemetryQuery = TelemetryQuery()): String = buildUri(PATH_EVENTS, query)
    fun outcomesUri(query: TelemetryQuery = TelemetryQuery()): String = buildUri(PATH_OUTCOMES, query)
    fun trajectoriesUri(query: TelemetryQuery = TelemetryQuery()): String = buildUri(PATH_TRAJECTORIES, query)
    fun mlHarvestUri(query: TelemetryQuery = TelemetryQuery()): String = buildUri(PATH_ML_HARVEST, query)
}
