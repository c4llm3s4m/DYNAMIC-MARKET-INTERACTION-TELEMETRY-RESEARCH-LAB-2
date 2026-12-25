package com.siam.dmiatrl2.core.telemetry

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Pure-Kotlin streaming importer for Scanner ML Harvest `.csv` and `.zip` archives.
 * Strictly resolves every column by header name (never positional index) and tags
 * imported rows with [ObservationProvenance.SCANNER_IMPORTED_ARCHIVE].
 */
class StreamingMlHarvestImporter : MlHarvestArchiveImporter {

    companion object {
        private val REQUIRED_COLUMNS = listOf("symbol", "timeframe", "barOpenTimeMs", "barCloseTimeMs")

        private val NUMERIC_HEADER_MAP = linkedMapOf(
            "close" to "LIVE_PRICE",
            "livePrice" to "LIVE_PRICE",
            "structuralDirectionScore" to "STRUCT",
            "struct" to "STRUCT",
            "tacticalDirectionScore" to "TACT",
            "tact" to "TACT",
            "inventoryScore" to "INV",
            "inv" to "INV",
            "crowdingRiskScore" to "CROWD",
            "crowd" to "CROWD",
            "tradeabilityScore" to "TRADE",
            "trade" to "TRADE",
            "oiDeltaPercent" to "OI_DELTA_PCT",
            "oiDeltaPct" to "OI_DELTA_PCT",
            "oiDelta20Pct" to "OI_20B_PCT",
            "oi20bPct" to "OI_20B_PCT",
            "smpeCapitalRatio" to "SMPE_RATIO",
            "smpeRatio" to "SMPE_RATIO",
            "ofDeltaPct" to "DELTA_PCT",
            "deltaPct" to "DELTA_PCT",
            "closedDeltaPct" to "CLOSED_DELTA_PCT",
            "ofEffortRatio" to "EFFORT_RATIO",
            "effortRatio" to "EFFORT_RATIO",
            "valtVolScaleFactor" to "VOL_SCALE",
            "volScale" to "VOL_SCALE",
            "valtRawIntensityYardstick" to "RAW_INTENSITY",
            "rawIntensity" to "RAW_INTENSITY",
            "valtLatestRawMovePct" to "LATEST_MOVE_PCT",
            "latestMovePct" to "LATEST_MOVE_PCT",
            "change24hPct" to "CHANGE_24H_PCT",
            "quoteVol24h" to "QUOTE_VOL_24H",
            "barElapsedRatio" to "BAR_ELAPSED_RATIO",
            "effortPace" to "EFFORT_PACE",
            "closedEffortRatio" to "CLOSED_EFFORT_RATIO",
            "maxClosedEffortRatio20" to "MAX_CLOSED_EFFORT_RATIO_20",
            "srRangePos50" to "SR_RANGE_POS_50",
            "srRangePos20" to "SR_RANGE_POS_20",
            "srDistToLow20Pct" to "SR_DIST_TO_LOW_20_PCT",
            "closed5mSrRangePos50" to "CLOSED_5M_SR_RANGE_POS_50",
            "closed5mSrDistToLow20Pct" to "CLOSED_5M_SR_DIST_TO_LOW_20_PCT",
            "rangeWidth20Pct" to "RANGE_WIDTH_20_PCT",
            "ret1Pct" to "RET_1_PCT",
            "closed5mOiDeltaPct" to "CLOSED_5M_OI_DELTA_PCT",
            "closed5mOiDelta20Pct" to "CLOSED_5M_OI_20B_PCT",
            "pazBlendAb" to "PAZ_BLEND_AB",
            "oiDeltaStreakScans" to "OI_DELTA_STREAK_SCANS",
            "oiMarkIndexBasisPct" to "MARK_INDEX_BASIS",
            "markIndexBasisPct" to "MARK_INDEX_BASIS",
            "oiFundingRatePct" to "FUNDING_RATE",
            "fundingRatePct" to "FUNDING_RATE"
        )

        private val ENUM_HEADER_MAP = linkedMapOf(
            "confirmedStage" to "CONFIRMED_STAGE",
            "confirmedBearSubStage" to "BEAR_SUB_STAGE",
            "bearSubStage" to "BEAR_SUB_STAGE",
            "oiActiveRegime" to "OI_REGIME",
            "oiRegime" to "OI_REGIME",
            "oiRegime20" to "OI_20B_REGIME",
            "oi20bRegime" to "OI_20B_REGIME",
            "ofActiveRegime" to "FLOW_REGIME",
            "flowRegime" to "FLOW_REGIME",
            "consensusState" to "CONSENSUS",
            "consensus" to "CONSENSUS",
            "intentState" to "INTENT",
            "intent" to "INTENT",
            "tradeabilityTier" to "TRADEABILITY_TIER"
        )

        private val BOOL_HEADER_MAP = linkedMapOf(
            "isCleanBull" to "IS_CLEAN_BULL",
            "isCleanBear" to "IS_CLEAN_BEAR",
            "isAPlusLongSignal" to "IS_A_PLUS_LONG",
            "isAPlusLong" to "IS_A_PLUS_LONG",
            "isAPlusShortSignal" to "IS_A_PLUS_SHORT",
            "isAPlusShort" to "IS_A_PLUS_SHORT",
            "isNearEarlyBull" to "IS_NEAR_EARLY_BULL",
            "isChoppy" to "IS_CHOPPY",
            "valtIsDeadMarket" to "IS_DEAD_MARKET",
            "isDeadMarket" to "IS_DEAD_MARKET",
            "longTrap" to "LONG_TRAP",
            "shortTrap" to "SHORT_TRAP",
            "isLeveragedStandoff" to "IS_LEVERAGED_STANDOFF",
            "leveragedStandoff" to "LEVERAGED_STANDOFF",
            "squeezeRisk" to "SQUEEZE_RISK"
        )

        /** RFC 4180 single-line CSV parser preserving empty cells and escaped quotes. */
        fun parseCsvLine(line: String): List<String> {
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var inQuotes = false
            var i = 0
            while (i < line.length) {
                val ch = line[i]
                when {
                    ch == '"' -> {
                        if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                            cur.append('"')
                            i++
                        } else {
                            inQuotes = !inQuotes
                        }
                    }
                    ch == ',' && !inQuotes -> {
                        out.add(cur.toString())
                        cur.setLength(0)
                    }
                    else -> cur.append(ch)
                }
                i++
            }
            out.add(cur.toString())
            return out
        }
    }

    override suspend fun importStream(
        inputStream: InputStream,
        sourceName: String,
        onSnapshot: suspend (TelemetrySnapshot) -> Unit
    ): ArchiveImportSummary {
        var entries = 0
        var imported = 0
        var skipped = 0
        var schemaVersion: Int? = null
        val missingOptional = LinkedHashSet<String>()

        return try {
            if (sourceName.lowercase(Locale.US).endsWith(".zip")) {
                ZipInputStream(inputStream).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name.lowercase(Locale.US).endsWith(".csv")) {
                            entries++
                            val r = processCsvReader(
                                reader = BufferedReader(InputStreamReader(zis, Charsets.UTF_8)),
                                sourceEntry = entry.name,
                                onSnapshot = onSnapshot
                            )
                            imported += r.imported
                            skipped += r.skipped
                            if (schemaVersion == null) schemaVersion = r.schemaVersion
                            missingOptional.addAll(r.missingOptional)
                            if (r.error != null) {
                                return ArchiveImportSummary(sourceName, entries, imported, skipped, schemaVersion, missingOptional.toList(), r.error)
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            } else {
                entries = 1
                val r = processCsvReader(
                    reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)),
                    sourceEntry = sourceName,
                    onSnapshot = onSnapshot
                )
                imported += r.imported
                skipped += r.skipped
                schemaVersion = r.schemaVersion
                missingOptional.addAll(r.missingOptional)
                if (r.error != null) {
                    return ArchiveImportSummary(sourceName, entries, imported, skipped, schemaVersion, missingOptional.toList(), r.error)
                }
            }
            ArchiveImportSummary(sourceName, entries, imported, skipped, schemaVersion, missingOptional.toList())
        } catch (e: Exception) {
            ArchiveImportSummary(sourceName, entries, imported, skipped, schemaVersion, missingOptional.toList(), e.message ?: "Import failed")
        }
    }

    private data class CsvPassResult(
        val imported: Int,
        val skipped: Int,
        val schemaVersion: Int?,
        val missingOptional: List<String>,
        val error: String? = null
    )

    private suspend fun processCsvReader(
        reader: BufferedReader,
        sourceEntry: String,
        onSnapshot: suspend (TelemetrySnapshot) -> Unit
    ): CsvPassResult {
        val headerLine = reader.readLine()?.removePrefix("\uFEFF")
            ?: return CsvPassResult(0, 0, null, emptyList(), "Empty CSV: $sourceEntry")
        val headers = parseCsvLine(headerLine).map { it.trim() }
        val indexByName = headers.withIndex().associate { (idx, name) -> name to idx }
        val missingRequired = REQUIRED_COLUMNS.filter { it !in indexByName }
        if (missingRequired.isNotEmpty()) {
            return CsvPassResult(
                0, 0, null, emptyList(),
                "Header validation failed in $sourceEntry: missing ${missingRequired.joinToString()}"
            )
        }
        val missingOptional = (NUMERIC_HEADER_MAP.keys + ENUM_HEADER_MAP.keys).filter { it !in indexByName }
        var imported = 0
        var skipped = 0
        var schemaVersion: Int? = null

        var line = reader.readLine()
        while (line != null) {
            if (line.isBlank()) {
                line = reader.readLine()
                continue
            }
            val cols = parseCsvLine(line)
            fun cell(name: String): String? = indexByName[name]?.let { cols.getOrNull(it)?.trim() }?.takeIf { it.isNotEmpty() }
            val sym = cell("symbol")
            val tf = cell("timeframe")
            val openMs = cell("barOpenTimeMs")?.toLongOrNull()
            val closeMs = cell("barCloseTimeMs")?.toLongOrNull()
            if (sym == null || tf == null || openMs == null || closeMs == null) {
                skipped++
                line = reader.readLine()
                continue
            }
            if (schemaVersion == null) {
                schemaVersion = cell("schemaVersion")?.toIntOrNull()
            }
            val capturedAtMs = cell("capturedAtMs")?.toLongOrNull() ?: closeMs
            val lagMs = cell("captureLagMs")?.toLongOrNull() ?: TelemetrySnapshot.computeCaptureLagMs(capturedAtMs, closeMs)

            val nums = LinkedHashMap<String, Double>()
            val missing = ArrayList<String>()
            for ((header, fieldId) in NUMERIC_HEADER_MAP) {
                if (fieldId in nums) continue
                val d = cell(header)?.toDoubleOrNull()
                if (d != null && d.isFinite()) nums[fieldId] = d
            }
            for (fieldId in NUMERIC_HEADER_MAP.values.toSet()) {
                if (fieldId !in nums) missing.add(fieldId)
            }

            val enums = LinkedHashMap<String, String>()
            for ((header, fieldId) in ENUM_HEADER_MAP) {
                if (fieldId in enums) continue
                val v = cell(header)
                if (v != null) enums[fieldId] = v
            }
            val bools = LinkedHashMap<String, Boolean>()
            for ((header, fieldId) in BOOL_HEADER_MAP) {
                val raw = cell(header)?.lowercase(Locale.US) ?: continue
                if (raw == "true" || raw == "false") bools[fieldId] = raw == "true"
            }

            onSnapshot(
                TelemetrySnapshot(
                    observationId = "arch-$sym-$tf-$closeMs",
                    symbol = sym,
                    timeframe = tf,
                    barOpenTimeMs = openMs,
                    barCloseTimeMs = closeMs,
                    capturedAtMs = capturedAtMs,
                    captureLagMs = lagMs,
                    provenance = ObservationProvenance.SCANNER_IMPORTED_ARCHIVE,
                    availability = if (missing.isEmpty()) TelemetryAvailability.AVAILABLE else TelemetryAvailability.PARTIAL,
                    schemaVersion = "ml_harvest_v${schemaVersion ?: 4}",
                    sourceEntry = sourceEntry,
                    numericValues = nums,
                    enumValues = enums,
                    booleanValues = bools,
                    missingFields = missing
                )
            )
            imported++
            line = reader.readLine()
        }
        return CsvPassResult(imported, skipped, schemaVersion, missingOptional)
    }
}
