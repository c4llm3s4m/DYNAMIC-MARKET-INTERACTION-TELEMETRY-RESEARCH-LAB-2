package com.siam.dmiatrl2.core.telemetry

import java.io.InputStream

/**
 * Result of streaming a read-only PerpRadarScanner ML Harvest `.csv` or `.zip` archive.
 * All columns MUST be resolved by header name (never positional index).
 */
data class ArchiveImportSummary(
    val sourceName: String,
    val entriesProcessed: Int,
    val rowsImported: Int,
    val rowsSkipped: Int,
    val schemaVersion: Int?,
    val missingOptionalColumns: List<String> = emptyList(),
    val error: String? = null
)

interface MlHarvestArchiveImporter {
    suspend fun importStream(
        inputStream: InputStream,
        sourceName: String,
        onSnapshot: suspend (TelemetrySnapshot) -> Unit
    ): ArchiveImportSummary
}
