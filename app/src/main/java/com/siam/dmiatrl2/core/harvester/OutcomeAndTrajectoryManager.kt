package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.StreamingMlHarvestImporter
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.Locale

/**
 * Pure directional return & MFE/MAE calculator.
 * For [RuleDirection.NEUTRAL], preserves raw movement without imposing win/loss bias.
 */
object OutcomeCalculator {
    data class Metrics(
        val rawReturnPct: Double,
        val directionalReturnPct: Double?,
        val mfePct: Double?,
        val maePct: Double?
    )

    fun compute(
        entryPrice: Double,
        currentOrExitPrice: Double,
        minObservedPrice: Double?,
        maxObservedPrice: Double?,
        direction: RuleDirection
    ): Metrics? {
        if (!entryPrice.isFinite() || entryPrice <= 0.0 || !currentOrExitPrice.isFinite()) return null
        val rawPct = ((currentOrExitPrice - entryPrice) / entryPrice) * 100.0
        val upExcursion = maxObservedPrice?.takeIf { it.isFinite() }?.let { ((it - entryPrice) / entryPrice) * 100.0 }
        val dnExcursion = minObservedPrice?.takeIf { it.isFinite() }?.let { ((it - entryPrice) / entryPrice) * 100.0 }
        return when (direction) {
            RuleDirection.BULLISH -> Metrics(
                rawReturnPct = rawPct,
                directionalReturnPct = rawPct,
                mfePct = upExcursion,
                maePct = dnExcursion
            )
            RuleDirection.BEARISH -> Metrics(
                rawReturnPct = rawPct,
                directionalReturnPct = -rawPct,
                mfePct = dnExcursion?.let { -it },
                maePct = upExcursion?.let { -it }
            )
            RuleDirection.NEUTRAL -> Metrics(
                rawReturnPct = rawPct,
                directionalReturnPct = null, // No win/loss directional sign imposed
                mfePct = upExcursion,
                maePct = dnExcursion
            )
        }
    }
}

/** Pure CSV parsers for legacy/offline PerpRadarScanner outcomes & trajectory exports. */
object ScannerHarvesterMapper {

    fun parseOutcomesCsv(csv: String): List<TrackedOutcome> {
        val lines = csv.lineSequence().filter { it.isNotBlank() }.toList()
        if (lines.size < 2) return emptyList()
        val header = StreamingMlHarvestImporter.parseCsvLine(lines.first().removePrefix("\uFEFF")).map { it.trim() }
        val idx = header.withIndex().associate { (i, h) -> h to i }
        return lines.drop(1).mapNotNull { line ->
            val cols = StreamingMlHarvestImporter.parseCsvLine(line)
            fun cell(name: String): String? = idx[name]?.let { cols.getOrNull(it)?.trim() }?.takeIf { it.isNotEmpty() }
            fun numAny(vararg names: String): Double? = names.firstNotNullOfOrNull { cell(it)?.toDoubleOrNull()?.takeIf { d -> d.isFinite() } }
            fun longAny(vararg names: String): Long? = names.firstNotNullOfOrNull { cell(it)?.toLongOrNull() }

            val id = cell("id") ?: cell("outcomeId") ?: return@mapNotNull null
            val symbol = cell("symbol") ?: return@mapNotNull null
            val tfStr = cell("timeframe") ?: "5m"
            val tf = ChartTimeframe.entries.firstOrNull { it.apiValue.equals(tfStr, ignoreCase = true) } ?: ChartTimeframe.M5
            val entryPrice = cell("entryPrice")?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
            val resolvedPrice = cell("resolvedPrice")?.toDoubleOrNull()?.takeIf { it.isFinite() }
            val isResolved = cell("isResolved").equals("true", ignoreCase = true)
            val triggeredAtMs = longAny("triggeredAtMs") ?: 0L
            val expectedSide = cell("expectedSide")?.uppercase(Locale.US)
            val dir = when (expectedSide) {
                "LONG", "BULLISH" -> RuleDirection.BULLISH
                "SHORT", "BEARISH" -> RuleDirection.BEARISH
                else -> RuleDirection.NEUTRAL
            }
            val rawRet = cell("forwardReturnPct")?.toDoubleOrNull()?.takeIf { it.isFinite() }
            val dirRet = if (dir == RuleDirection.NEUTRAL) null else cell("directionalReturnPct")?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: rawRet?.let {
                if (dir == RuleDirection.BEARISH) -it else it
            }
            val mfePct = numAny("maxFavorableExcursionPct", "mfePct")
            val maePct = numAny("maxAdverseExcursionPct", "maePct")
            val mfeAtMs = longAny("mfeAtMs")?.takeIf { it > 0L }
            val maeAtMs = longAny("maeAtMs")?.takeIf { it > 0L }
            val minutesToMfe = numAny("minutesToMfe") ?: if (mfeAtMs != null && triggeredAtMs > 0L) {
                ((mfeAtMs - triggeredAtMs) / 60_000.0).coerceAtLeast(0.0)
            } else null
            val minutesToMae = numAny("minutesToMae") ?: if (maeAtMs != null && triggeredAtMs > 0L) {
                ((maeAtMs - triggeredAtMs) / 60_000.0).coerceAtLeast(0.0)
            } else null

            val missing = ArrayList<String>()
            if (isResolved && resolvedPrice == null) missing.add("resolvedPrice")
            if (mfePct == null) missing.add("MFE")
            if (maePct == null) missing.add("MAE")
            if (mfePct != null && minutesToMfe == null) missing.add("minutesToMfe")
            if (maePct != null && minutesToMae == null) missing.add("minutesToMae")
            if (numAny("oiDeltaPct") == null) missing.add("oiDeltaPct")
            if (numAny("closedDeltaPct") == null) missing.add("closedDeltaPct")
            if (numAny("effortRatio") == null) missing.add("effortRatio")
            if (numAny("volScale") == null) missing.add("volScale")

            TrackedOutcome(
                outcomeId = id,
                eventId = cell("matchedEventId") ?: id,
                ruleId = cell("ruleId").orEmpty(),
                ruleRevision = 1,
                ruleName = cell("ruleName"),
                direction = dir,
                symbol = symbol,
                timeframe = tf,
                status = if (isResolved) OutcomeStatus.RESOLVED else OutcomeStatus.PENDING,
                triggeredAtMs = triggeredAtMs,
                expiresAtMs = longAny("targetAtMs") ?: 0L,
                resolvedAtMs = longAny("resolvedAtMs"),
                entryPrice = entryPrice,
                currentPrice = resolvedPrice ?: entryPrice,
                exitPrice = resolvedPrice,
                rawReturnPct = rawRet,
                directionalReturnPct = dirRet,
                mfePct = mfePct,
                maePct = maePct,
                mfeAtMs = mfeAtMs,
                maeAtMs = maeAtMs,
                minutesToMfe = minutesToMfe,
                minutesToMae = minutesToMae,
                missingFields = missing
            )
        }
    }

    /** Streams `/trajectories` CSV into grouped [RecordedObservationEvent] windows by `outcomeId`. */
    fun parseTrajectoriesStream(stream: InputStream, maxEvents: Int = 60): List<RecordedObservationEvent> {
        val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
        val headerLine = reader.readLine()?.removePrefix("\uFEFF") ?: return emptyList()
        val header = StreamingMlHarvestImporter.parseCsvLine(headerLine).map { it.trim() }
        val idx = header.withIndex().associate { (i, h) -> h to i }
        val buckets = LinkedHashMap<String, MutableList<Pair<TrajectoryPoint, Map<String, String?>>>>()

        var line = reader.readLine()
        while (line != null) {
            if (line.isBlank()) {
                line = reader.readLine()
                continue
            }
            val cols = StreamingMlHarvestImporter.parseCsvLine(line)
            fun cell(name: String): String? = idx[name]?.let { cols.getOrNull(it)?.trim() }?.takeIf { it.isNotEmpty() }
            val outcomeId = cell("outcomeId") ?: run {
                line = reader.readLine()
                continue
            }
            if (outcomeId !in buckets && buckets.size >= maxEvents) {
                line = reader.readLine()
                continue
            }
            val offset = cell("scanOffset")?.toIntOrNull() ?: 0
            val phase = cell("scanPhase")?.uppercase(Locale.US)
            val role = when {
                phase == "PRE" || offset < 0 -> TrajectoryRole.PRE
                phase == "POST" || offset > 0 -> TrajectoryRole.POST
                else -> TrajectoryRole.TRIGGER
            }
            val nums = LinkedHashMap<String, Double>()
            val missing = ArrayList<String>()
            fun putN(col: String, id: String) {
                val parsed = cell(col)?.toDoubleOrNull()?.takeIf { it.isFinite() }
                if (parsed != null) nums[id] = parsed else missing.add(id)
            }
            putN("livePrice", "LIVE_PRICE")
            putN("struct", "STRUCT")
            putN("tact", "TACT")
            putN("inv", "INV")
            putN("crowd", "CROWD")
            putN("trade", "TRADE")
            putN("oiDeltaPct", "OI_DELTA_PCT")
            putN("oi20bPct", "OI_20B_PCT")
            putN("smpeRatio", "SMPE_RATIO")
            putN("deltaPct", "DELTA_PCT")
            putN("closedDeltaPct", "CLOSED_DELTA_PCT")
            putN("effortRatio", "EFFORT_RATIO")
            putN("volScale", "VOL_SCALE")
            putN("rawIntensityYardstick", "RAW_INTENSITY")
            putN("buySharePct", "BUY_SHARE_PCT")
            putN("sellSharePct", "SELL_SHARE_PCT")
            putN("barElapsedRatio", "BAR_ELAPSED_RATIO")
            putN("effortPace", "EFFORT_PACE")
            putN("closedEffortRatio", "CLOSED_EFFORT_RATIO")
            putN("change24hPct", "CHANGE_24H_PCT")

            val enums = LinkedHashMap<String, String>()
            cell("confirmedStage")?.let { enums["CONFIRMED_STAGE"] = it }
            cell("oiRegime")?.let { enums["OI_REGIME"] = it }
            cell("flowRegime")?.let { enums["FLOW_REGIME"] = it }
            cell("bearSubStage")?.let { enums["BEAR_SUB_STAGE"] = it }
            cell("consensusState")?.let { enums["CONSENSUS"] = it }
            cell("intentState")?.let { enums["INTENT"] = it }
            cell("tradeabilityTier")?.let { enums["TRADEABILITY_TIER"] = it }

            val bools = LinkedHashMap<String, Boolean>()
            fun putB(col: String, id: String) {
                val r = cell(col)?.lowercase(Locale.US) ?: return
                if (r == "true" || r == "false") bools[id] = r == "true"
            }
            putB("isChoppy", "IS_CHOPPY")
            putB("isDeadMarket", "IS_DEAD_MARKET")
            putB("isCleanBull", "IS_CLEAN_BULL")
            putB("isCleanBear", "IS_CLEAN_BEAR")
            putB("isAPlusLong", "IS_A_PLUS_LONG")
            putB("isAPlusShort", "IS_A_PLUS_SHORT")
            putB("isNearEarlyBull", "IS_NEAR_EARLY_BULL")
            putB("isLeveragedStandoff", "IS_LEVERAGED_STANDOFF")

            val pt = TrajectoryPoint(
                stepOffset = offset,
                role = role,
                timestampMs = cell("timestampMs")?.toLongOrNull() ?: 0L,
                barOpenTimeMs = cell("timestampMs")?.toLongOrNull() ?: 0L,
                isClosed = true,
                price = nums["LIVE_PRICE"],
                provenance = ObservationProvenance.SCANNER_IPC_LIVE,
                availability = when {
                    nums.isEmpty() -> TelemetryAvailability.NO_DATA
                    missing.isNotEmpty() -> TelemetryAvailability.PARTIAL
                    else -> TelemetryAvailability.AVAILABLE
                },
                numericValues = nums,
                enumValues = enums,
                booleanValues = bools,
                missingFields = missing
            )
            val meta = mapOf(
                "symbol" to cell("symbol"),
                "timeframe" to cell("timeframe"),
                "ruleId" to cell("ruleId"),
                "ruleName" to cell("ruleName"),
                "triggeredAtMs" to cell("triggeredAtMs"),
                "expectedSide" to cell("expectedSide"),
                "requestedPreScans" to cell("requestedPreScans"),
                "requestedPostScans" to cell("requestedPostScans")
            )
            buckets.getOrPut(outcomeId) { ArrayList() }.add(pt to meta)
            line = reader.readLine()
        }

        return buckets.entries.map { (id, items) ->
            val meta = items.first().second
            val tfStr = meta["timeframe"] ?: "5m"
            val tf = ChartTimeframe.entries.firstOrNull { it.apiValue.equals(tfStr, ignoreCase = true) } ?: ChartTimeframe.M5
            val pts = items.map { it.first }.sortedBy { it.stepOffset }
            val dir = when (meta["expectedSide"]?.uppercase(Locale.US)) {
                "LONG", "BULLISH" -> RuleDirection.BULLISH
                "SHORT", "BEARISH" -> RuleDirection.BEARISH
                else -> RuleDirection.NEUTRAL
            }
            val reqPre = meta["requestedPreScans"]?.toIntOrNull() ?: 0
            val reqPost = meta["requestedPostScans"]?.toIntOrNull() ?: 0
            val preCount = pts.count { it.role == TrajectoryRole.PRE }
            val postCount = pts.count { it.role == TrajectoryRole.POST }
            val status = if (preCount >= reqPre && postCount >= reqPost) RecordingStatus.COMPLETE else RecordingStatus.INCOMPLETE
            RecordedObservationEvent(
                eventId = "traj-$id",
                ruleId = meta["ruleId"],
                ruleName = meta["ruleName"],
                direction = dir,
                symbol = meta["symbol"].orEmpty(),
                timeframe = tf,
                triggerTimestampMs = meta["triggeredAtMs"]?.toLongOrNull() ?: pts.firstOrNull()?.timestampMs ?: 0L,
                capturedAtMs = pts.firstOrNull { it.role == TrajectoryRole.TRIGGER }?.timestampMs ?: 0L,
                provenance = ObservationProvenance.SCANNER_IPC_LIVE,
                availability = TelemetryAvailability.AVAILABLE,
                recordingStatus = status,
                targetPrePoints = reqPre,
                targetPostPoints = reqPost,
                points = pts
            )
        }
    }
}

/** Pure filter helpers for Events and Outcomes tabs. */
data class ResearchFilterState(
    val symbolQuery: String = "",
    val timeframe: ChartTimeframe? = null,
    val direction: RuleDirection? = null
) {
    val isActive: Boolean
        get() = symbolQuery.isNotBlank() || timeframe != null || direction != null
}

object ResearchListFilters {
    fun filterEvents(
        events: List<RecordedObservationEvent>,
        filter: ResearchFilterState
    ): List<RecordedObservationEvent> {
        val q = filter.symbolQuery.trim().uppercase(Locale.US)
        return events.filter { ev ->
            val symOk = q.isEmpty() || ev.symbol.uppercase(Locale.US).contains(q) ||
                ev.ruleName.orEmpty().uppercase(Locale.US).contains(q)
            val tfOk = filter.timeframe == null || ev.timeframe == filter.timeframe
            val dirOk = filter.direction == null || ev.direction == filter.direction
            symOk && tfOk && dirOk
        }
    }

    fun filterOutcomes(
        outcomes: List<TrackedOutcome>,
        filter: ResearchFilterState
    ): List<TrackedOutcome> {
        val q = filter.symbolQuery.trim().uppercase(Locale.US)
        return outcomes.filter { o ->
            val symOk = q.isEmpty() || o.symbol.uppercase(Locale.US).contains(q) ||
                o.ruleName.orEmpty().uppercase(Locale.US).contains(q)
            val tfOk = filter.timeframe == null || o.timeframe == filter.timeframe
            val dirOk = filter.direction == null || o.direction == filter.direction
            symOk && tfOk && dirOk
        }
    }
}

/**
 * Strictly restricted exporter supporting ONLY:
 * 1. [AllowedExportType.TRAJECTORY_EXPORT]
 * 2. [AllowedExportType.ML_HARVEST_EXPORT]
 *
 * Streams directly to an [OutputStream] to keep memory bounded.
 */
object RestrictedExporter {
    val allowedTypes: List<AllowedExportType> = listOf(
        AllowedExportType.TRAJECTORY_EXPORT,
        AllowedExportType.ML_HARVEST_EXPORT
    )

    val TRAJECTORY_NUM_KEYS: List<String> = listOf(
        "STRUCT", "TACT", "INV", "CROWD", "TRADE",
        "OI_DELTA_PCT", "OI_20B_PCT", "SMPE_RATIO", "DELTA_PCT",
        "EFFORT_RATIO", "VOL_SCALE", "RAW_INTENSITY", "MARK_INDEX_BASIS", "FUNDING_RATE"
    )
    val HARVEST_NUM_KEYS: List<String> = listOf("LIVE_PRICE") + TRAJECTORY_NUM_KEYS

    val ALL_ENUM_KEYS: List<String> = listOf(
        "CONFIRMED_STAGE", "BEAR_SUB_STAGE", "OI_REGIME", "OI_20B_REGIME",
        "FLOW_REGIME", "CONSENSUS", "INTENT", "TRADEABILITY_TIER"
    )

    val ALL_BOOL_KEYS: List<String> = com.siam.dmiatrl2.core.rules.TelemetryFieldCatalog.ALL
        .filter { it.type == com.siam.dmiatrl2.core.rules.FieldValueType.BOOLEAN }
        .map { it.id }

    fun exportTrajectoriesCsv(
        events: List<RecordedObservationEvent>,
        output: OutputStream,
        outcomes: List<TrackedOutcome> = emptyList()
    ): Int {
        var rows = 0
        val outcomeByEventId = outcomes.associateBy { it.eventId }
        val header = listOf(
            "eventId", "ruleId", "ruleName", "direction", "symbol", "timeframe",
            "recordingStatus", "provenance", "stepOffset", "role", "timestampMs", "price"
        ) + TRAJECTORY_NUM_KEYS + ALL_ENUM_KEYS + ALL_BOOL_KEYS + listOf(
            "outcomeStatus", "rawReturnPct", "directionalReturnPct",
            "mfePct", "maePct", "minutesToMfe", "minutesToMae",
            "gapDetected", "coverageNote", "incompleteReason", "missingFields"
        )
        BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8)).use { w ->
            w.write(header.joinToString(","))
            w.newLine()
            for (ev in events) {
                val out = outcomeByEventId[ev.eventId]
                for (pt in ev.points.sortedBy { it.stepOffset }) {
                    val base = listOf(
                        esc(ev.eventId),
                        esc(ev.ruleId.orEmpty()),
                        esc(ev.ruleName.orEmpty()),
                        esc(ev.direction?.name.orEmpty()),
                        esc(ev.symbol),
                        esc(ev.timeframe.apiValue),
                        esc(ev.recordingStatus.name),
                        esc(pt.provenance.name),
                        pt.stepOffset.toString(),
                        pt.role.name,
                        pt.timestampMs.toString(),
                        pt.price?.takeIf { it.isFinite() }?.toString().orEmpty()
                    )
                    val nums = TRAJECTORY_NUM_KEYS.map { k ->
                        pt.numericValues[k]?.takeIf { it.isFinite() }?.toString().orEmpty()
                    }
                    val enums = ALL_ENUM_KEYS.map { k -> esc(pt.enumValues[k].orEmpty()) }
                    val bools = ALL_BOOL_KEYS.map { k -> pt.booleanValues[k]?.toString().orEmpty() }
                    val outCols = listOf(
                        esc(out?.status?.name.orEmpty()),
                        out?.rawReturnPct?.takeIf { it.isFinite() }?.toString().orEmpty(),
                        out?.directionalReturnPct?.takeIf { it.isFinite() }?.toString().orEmpty(),
                        out?.mfePct?.takeIf { it.isFinite() }?.toString().orEmpty(),
                        out?.maePct?.takeIf { it.isFinite() }?.toString().orEmpty(),
                        out?.minutesToMfe?.takeIf { it.isFinite() }?.toString().orEmpty(),
                        out?.minutesToMae?.takeIf { it.isFinite() }?.toString().orEmpty(),
                        out?.gapDetected?.toString().orEmpty(),
                        esc(out?.coverageNote.orEmpty()),
                        esc(out?.incompleteReason.orEmpty()),
                        esc(pt.missingFields.joinToString(";"))
                    )
                    w.write((base + nums + enums + bools + outCols).joinToString(","))
                    w.newLine()
                    rows++
                }
            }
            w.flush()
        }
        return rows
    }

    fun exportMlHarvestSnapshotsCsv(snapshots: List<TelemetrySnapshot>, output: OutputStream): Int =
        exportMlHarvestSnapshotsStreaming(output) { emit ->
            for (s in snapshots) emit(s)
        }

    /** Streaming ML Harvest CSV exporter — writes rows directly as produced (no 200-row RAM cap). */
    fun exportMlHarvestSnapshotsStreaming(
        output: OutputStream,
        producer: ((TelemetrySnapshot) -> Unit) -> Unit
    ): Int {
        var rows = 0
        val header = listOf(
            "observationId", "symbol", "timeframe", "barOpenTimeMs", "barCloseTimeMs",
            "capturedAtMs", "captureLagMs", "provenance", "availability", "schemaVersion"
        ) + HARVEST_NUM_KEYS + ALL_ENUM_KEYS + ALL_BOOL_KEYS + listOf("missingFields")
        BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8)).use { w ->
            w.write(header.joinToString(","))
            w.newLine()
            producer { s ->
                val base = listOf(
                    esc(s.observationId), esc(s.symbol), esc(s.timeframe),
                    s.barOpenTimeMs.toString(), s.barCloseTimeMs.toString(),
                    s.capturedAtMs.toString(), s.captureLagMs.toString(),
                    s.provenance.name, s.availability.name, esc(s.schemaVersion)
                )
                val nums = HARVEST_NUM_KEYS.map { k ->
                    s.numericValues[k]?.takeIf { it.isFinite() }?.toString().orEmpty()
                }
                val enums = ALL_ENUM_KEYS.map { k -> esc(s.enumValues[k].orEmpty()) }
                val bools = ALL_BOOL_KEYS.map { k -> s.booleanValues[k]?.toString().orEmpty() }
                w.write((base + nums + enums + bools + listOf(esc(s.missingFields.joinToString(";")))).joinToString(","))
                w.newLine()
                rows++
            }
            w.flush()
        }
        return rows
    }

    private fun esc(s: String): String {
        if (s.indexOfAny(charArrayOf(',', '"', '\r', '\n')) < 0) return s
        return "\"" + s.replace("\"", "\"\"") + "\""
    }
}
