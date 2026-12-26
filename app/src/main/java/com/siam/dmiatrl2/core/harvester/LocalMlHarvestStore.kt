package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.rules.FieldValueType
import com.siam.dmiatrl2.core.rules.TelemetryFieldCatalog
import com.siam.dmiatrl2.core.telemetry.StreamingMlHarvestImporter
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class StorageUsageSummary(
    val archiveFileCount: Int = 0,
    val archiveTotalBytes: Long = 0L,
    val sqliteDbBytes: Long = 0L,
    val freeSpaceMb: Long = 0L,
    val minFreeSpaceMb: Long = 500L,
    val retentionDays: Int = 30,
    val oldestUtcDate: String? = null,
    val writeBlockedByLowSpace: Boolean = false
)

sealed interface HarvestAppendResult {
    data class Written(val fileName: String, val utcDate: String) : HarvestAppendResult
    data class SkippedDuplicate(val fileName: String, val utcDate: String, val barKey: String) : HarvestAppendResult
    data class BlockedLowSpace(val freeMb: Long, val requiredMb: Long) : HarvestAppendResult
}

/**
 * Pure-Kotlin storage hygiene policy enforcing [BoundedRecordingConfig.minFreeSpaceMb]
 * and [BoundedRecordingConfig.retentionDays].
 */
object StoragePolicyGuard {
    private const val BYTES_PER_MB = 1_048_576L
    const val MS_PER_DAY = 86_400_000L

    fun canWrite(usableSpaceBytes: Long, config: BoundedRecordingConfig): Boolean {
        val freeMb = usableSpaceBytes / BYTES_PER_MB
        return freeMb >= config.minFreeSpaceMb
    }

    fun retentionCutoffMs(nowMs: Long, config: BoundedRecordingConfig): Long =
        nowMs - (config.retentionDays.coerceAtLeast(1).toLong() * MS_PER_DAY)

    fun utcDateString(timestampMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return fmt.format(Date(timestampMs))
    }

    fun parseArchiveDateMs(fileName: String): Long? {
        val m = Regex("""ml_harvest_(\d{4}-\d{2}-\d{2})\.csv""").matchEntire(fileName) ?: return null
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
        return runCatching { fmt.parse(m.groupValues[1])?.time }.getOrNull()
    }
}

/**
 * Local daily-UTC CSV archive writer using compact `dmiatrl2_harvest_v4_compact` schema,
 * including all boolean flags from [TelemetryFieldCatalog], deduplicating by
 * `(symbol, timeframe, barCloseTimeMs)` across repeated scans and restarts, and bounded by
 * [BoundedRecordingConfig] (`retentionDays` + `minFreeSpaceMb`).
 *
 * Strictly zero Android imports so JVM tests can exercise real temp directories.
 */
class LocalMlHarvestStore(
    private val archiveDir: File,
    private val config: BoundedRecordingConfig = BoundedRecordingConfig(),
    private val usableSpaceBytesProvider: (File) -> Long = { dir -> dir.usableSpace }
) {
    private val numKeys = listOf(
        "LIVE_PRICE", "STRUCT", "TACT", "INV", "CROWD", "TRADE",
        "OI_DELTA_PCT", "OI_20B_PCT", "SMPE_RATIO", "DELTA_PCT",
        "EFFORT_RATIO", "VOL_SCALE", "RAW_INTENSITY", "MARK_INDEX_BASIS", "FUNDING_RATE"
    )
    private val enumKeys = listOf(
        "CONFIRMED_STAGE", "BEAR_SUB_STAGE", "OI_REGIME", "OI_20B_REGIME",
        "FLOW_REGIME", "CONSENSUS", "INTENT", "TRADEABILITY_TIER"
    )
    val boolKeys: List<String> = TelemetryFieldCatalog.ALL
        .filter { it.type == FieldValueType.BOOLEAN }
        .map { it.id }

    val headerCols = listOf(
        "observationId", "symbol", "timeframe", "barOpenTimeMs", "barCloseTimeMs",
        "capturedAtMs", "captureLagMs", "provenance", "availability", "schemaVersion"
    ) + numKeys + enumKeys + boolKeys + listOf("missingFields")

    private val seenKeysByFile = HashMap<String, MutableSet<String>>()

    companion object {
        const val ARCHIVE_SCHEMA_TAG = "dmiatrl2_harvest_v4_compact"

        fun dedupKey(symbol: String, timeframe: String, barCloseTimeMs: Long): String =
            "${symbol.trim().uppercase(Locale.US)}|${timeframe.trim().lowercase(Locale.US)}|$barCloseTimeMs"
    }

    private fun ensureDir() {
        if (!archiveDir.exists()) archiveDir.mkdirs()
    }

    /** Hydrates seen `(symbol, timeframe, barCloseTimeMs)` keys from an existing daily CSV by header name. */
    private fun loadSeenKeysLocked(file: File): MutableSet<String> {
        seenKeysByFile[file.name]?.let { return it }
        val seen = HashSet<String>()
        if (file.exists() && file.length() > 0L) {
            runCatching {
                file.bufferedReader(Charsets.UTF_8).use { reader ->
                    val headerLine = reader.readLine()?.removePrefix("\uFEFF") ?: return@use
                    val headers = StreamingMlHarvestImporter.parseCsvLine(headerLine).map { it.trim() }
                    val symIdx = headers.indexOf("symbol")
                    val tfIdx = headers.indexOf("timeframe")
                    val closeIdx = headers.indexOf("barCloseTimeMs")
                    if (symIdx >= 0 && tfIdx >= 0 && closeIdx >= 0) {
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val raw = line ?: continue
                            if (raw.isBlank()) continue
                            val cols = StreamingMlHarvestImporter.parseCsvLine(raw)
                            val sym = cols.getOrNull(symIdx)?.trim().orEmpty()
                            val tf = cols.getOrNull(tfIdx)?.trim().orEmpty()
                            val closeMs = cols.getOrNull(closeIdx)?.trim()?.toLongOrNull() ?: continue
                            if (sym.isNotEmpty() && tf.isNotEmpty() && closeMs > 0L) {
                                seen.add(dedupKey(sym, tf, closeMs))
                            }
                        }
                    }
                }
            }
        }
        seenKeysByFile[file.name] = seen
        return seen
    }

    @Synchronized
    fun appendSnapshot(snapshot: TelemetrySnapshot): HarvestAppendResult {
        ensureDir()
        val usableBytes = usableSpaceBytesProvider(archiveDir)
        if (!StoragePolicyGuard.canWrite(usableBytes, config)) {
            return HarvestAppendResult.BlockedLowSpace(
                freeMb = usableBytes / 1_048_576L,
                requiredMb = config.minFreeSpaceMb
            )
        }
        val refCloseMs = snapshot.barCloseTimeMs.takeIf { it > 0L } ?: 0L
        val utcDate = StoragePolicyGuard.utcDateString(
            if (refCloseMs > 0L) refCloseMs else snapshot.capturedAtMs
        )
        val fileName = "ml_harvest_$utcDate.csv"
        val file = File(archiveDir, fileName)
        val seen = loadSeenKeysLocked(file)

        val key = if (refCloseMs > 0L) dedupKey(snapshot.symbol, snapshot.timeframe, refCloseMs) else null
        if (key != null && key in seen) {
            return HarvestAppendResult.SkippedDuplicate(fileName = fileName, utcDate = utcDate, barKey = key)
        }

        val writeHeader = !file.exists() || file.length() == 0L
        file.appendText(
            buildString {
                if (writeHeader) {
                    append(headerCols.joinToString(",")).append('\n')
                }
                val base = listOf(
                    esc(snapshot.observationId), esc(snapshot.symbol), esc(snapshot.timeframe),
                    snapshot.barOpenTimeMs.toString(), snapshot.barCloseTimeMs.toString(),
                    snapshot.capturedAtMs.toString(), snapshot.captureLagMs.toString(),
                    snapshot.provenance.name, snapshot.availability.name, esc(snapshot.schemaVersion)
                )
                val nums = numKeys.map { snapshot.numericValues[it]?.takeIf { d -> d.isFinite() }?.toString().orEmpty() }
                val enums = enumKeys.map { esc(snapshot.enumValues[it].orEmpty()) }
                // Honest missing booleans: write "" when absent, never coerce null to false
                val bools = boolKeys.map { k -> snapshot.booleanValues[k]?.toString().orEmpty() }
                append((base + nums + enums + bools + listOf(esc(snapshot.missingFields.joinToString(";")))).joinToString(","))
                append('\n')
            },
            Charsets.UTF_8
        )
        if (key != null) seen.add(key)
        return HarvestAppendResult.Written(fileName = fileName, utcDate = utcDate)
    }

    /** Removes daily CSV archives strictly older than `config.retentionDays` relative to [nowMs]. */
    @Synchronized
    fun pruneExpiredArchives(nowMs: Long = System.currentTimeMillis()): Int {
        if (!archiveDir.exists()) return 0
        val cutoffMs = StoragePolicyGuard.retentionCutoffMs(nowMs, config)
        var deleted = 0
        for (f in archiveDir.listFiles().orEmpty()) {
            val fileDateMs = StoragePolicyGuard.parseArchiveDateMs(f.name) ?: continue
            if (fileDateMs < cutoffMs && f.delete()) {
                seenKeysByFile.remove(f.name)
                deleted++
            }
        }
        return deleted
    }

    @Synchronized
    fun storageSummary(sqliteDbBytes: Long = 0L): StorageUsageSummary {
        ensureDir()
        val files = archiveDir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("ml_harvest_") && it.name.endsWith(".csv") }
            .sortedBy { it.name }
        val totalBytes = files.sumOf { it.length() }
        val usableMb = usableSpaceBytesProvider(archiveDir) / 1_048_576L
        val oldestDate = files.firstOrNull()?.name
            ?.removePrefix("ml_harvest_")
            ?.removeSuffix(".csv")
        return StorageUsageSummary(
            archiveFileCount = files.size,
            archiveTotalBytes = totalBytes,
            sqliteDbBytes = sqliteDbBytes,
            freeSpaceMb = usableMb,
            minFreeSpaceMb = config.minFreeSpaceMb,
            retentionDays = config.retentionDays,
            oldestUtcDate = oldestDate,
            writeBlockedByLowSpace = usableMb < config.minFreeSpaceMb
        )
    }

    private fun esc(s: String): String {
        if (s.indexOfAny(charArrayOf(',', '"', '\r', '\n')) < 0) return s
        return "\"" + s.replace("\"", "\"\"") + "\""
    }
}
