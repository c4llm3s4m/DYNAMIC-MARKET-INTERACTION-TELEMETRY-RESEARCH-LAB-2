package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.ScannerRecordedRuleEventDto
import com.siam.dmiatrl2.core.telemetry.ScannerRecordedScanPointDto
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

/** Converts PerpRadarScanner `/events`, `/outcomes`, and `/trajectories` into DMIATRL2 models. */
object ScannerHarvesterMapper {

    fun mapScanPoint(dto: ScannerRecordedScanPointDto, stepOffset: Int, role: TrajectoryRole): TrajectoryPoint {
        val nums = LinkedHashMap<String, Double>()
        val missing = ArrayList<String>()
        fun putNum(id: String, v: Double?) {
            if (v != null && v.isFinite()) nums[id] = v else missing.add(id)
        }
        putNum("LIVE_PRICE", dto.livePrice)
        putNum("STRUCT", dto.struct.toDouble())
        putNum("TACT", dto.tact.toDouble())
        putNum("INV", dto.inv.toDouble())
        putNum("CROWD", dto.crowd.toDouble())
        putNum("TRADE", dto.trade.toDouble())
        putNum("OI_DELTA_PCT", dto.oiDeltaPct)
        putNum("OI_20B_PCT", dto.oi20bPct)
        putNum("SMPE_RATIO", dto.smpeRatio)
        putNum("DELTA_PCT", dto.deltaPct)
        putNum("CLOSED_DELTA_PCT", dto.closedDeltaPct)
        putNum("BUY_SHARE_PCT", dto.buySharePct)
        putNum("SELL_SHARE_PCT", dto.sellSharePct)
        putNum("EFFORT_RATIO", dto.effortRatio)
        putNum("BAR_ELAPSED_RATIO", dto.barElapsedRatio)
        putNum("EFFORT_PACE", dto.effortPace)
        putNum("CLOSED_EFFORT_RATIO", dto.closedEffortRatio)
        putNum("VOL_SCALE", dto.volScale)
        putNum("RAW_INTENSITY", dto.rawIntensityYardstick)
        putNum("LATEST_MOVE_PCT", dto.latestRawMovePct)
        putNum("CHANGE_24H_PCT", dto.change24hPct)
        putNum("QUOTE_VOL_24H", dto.quoteVolume24h)
        putNum("OI_DELTA_STREAK_SCANS", dto.oiDeltaStreakScans?.toDouble())
        putNum("MARK_INDEX_BASIS", dto.markIndexBasisPct)
        putNum("FUNDING_RATE", dto.fundingRatePct)

        val enums = LinkedHashMap<String, String>()
        if (dto.confirmedStage.isNotBlank()) enums["CONFIRMED_STAGE"] = dto.confirmedStage
        if (dto.bearSubStage.isNotBlank()) enums["BEAR_SUB_STAGE"] = dto.bearSubStage
        if (dto.oiRegime.isNotBlank()) enums["OI_REGIME"] = dto.oiRegime
        if (dto.oiRegime20.isNotBlank()) enums["OI_20B_REGIME"] = dto.oiRegime20
        if (dto.flowRegime.isNotBlank()) enums["FLOW_REGIME"] = dto.flowRegime
        if (dto.consensusState.isNotBlank()) enums["CONSENSUS"] = dto.consensusState
        if (dto.intentState.isNotBlank()) enums["INTENT"] = dto.intentState
        if (dto.tradeabilityTier.isNotBlank()) enums["TRADEABILITY_TIER"] = dto.tradeabilityTier

        val bools = linkedMapOf(
            "IS_CHOPPY" to dto.isChoppy,
            "IS_DEAD_MARKET" to dto.isDeadMarket,
            "IS_CLEAN_BULL" to dto.isCleanBull,
            "IS_CLEAN_BEAR" to dto.isCleanBear,
            "IS_A_PLUS_LONG" to dto.isAPlusLong,
            "IS_A_PLUS_SHORT" to dto.isAPlusShort,
            "IS_NEAR_EARLY_BULL" to dto.isNearEarlyBull,
            "IS_LEVERAGED_STANDOFF" to dto.isLeveragedStandoff
        )

        return TrajectoryPoint(
            stepOffset = stepOffset,
            role = role,
            timestampMs = dto.timestampMs,
            barOpenTimeMs = dto.timestampMs,
            isClosed = true,
            price = dto.livePrice?.takeIf { it.isFinite() },
            provenance = ObservationProvenance.SCANNER_IPC_LIVE,
            availability = if (missing.isEmpty()) TelemetryAvailability.AVAILABLE else TelemetryAvailability.PARTIAL,
            numericValues = nums,
            enumValues = enums,
            booleanValues = bools,
            missingFields = missing
        )
    }

    fun mapEventDto(dto: ScannerRecordedRuleEventDto): RecordedObservationEvent {
        val tf = ChartTimeframe.entries.firstOrNull { it.apiValue.equals(dto.timeframe, ignoreCase = true) }
            ?: ChartTimeframe.M5
        val preList = dto.priorHistoryPoints + dto.historyPoints
        val points = ArrayList<TrajectoryPoint>(preList.size + dto.postTriggerPoints.size)
        if (preList.isNotEmpty()) {
            val triggerIdx = preList.lastIndex
            preList.forEachIndexed { idx, p ->
                val offset = idx - triggerIdx
                val role = if (offset == 0) TrajectoryRole.TRIGGER else TrajectoryRole.PRE
                points.add(mapScanPoint(p, offset, role))
            }
        }
        dto.postTriggerPoints.forEachIndexed { idx, p ->
            points.add(mapScanPoint(p, idx + 1, TrajectoryRole.POST))
        }
        val reqPre = dto.requestedPreTriggerScans ?: 0
        val reqPost = dto.maxPostTriggerScans ?: 0
        val status = when {
            dto.preHistoryTrimmed || dto.postHistoryTrimmed -> RecordingStatus.INCOMPLETE
            dto.postTriggerPoints.size >= reqPost && (preList.size - 1) >= reqPre -> RecordingStatus.COMPLETE
            else -> RecordingStatus.COLLECTING
        }
        return RecordedObservationEvent(
            eventId = dto.id,
            ruleId = dto.ruleId.ifBlank { null },
            ruleName = dto.ruleName.ifBlank { null },
            symbol = dto.symbol,
            timeframe = tf,
            triggerTimestampMs = dto.triggeredAtMs,
            capturedAtMs = dto.triggeredAtMs,
            provenance = ObservationProvenance.SCANNER_IPC_LIVE,
            availability = if (points.isEmpty()) TelemetryAvailability.NO_DATA else TelemetryAvailability.AVAILABLE,
            recordingStatus = status,
            targetPrePoints = reqPre,
            targetPostPoints = reqPost,
            points = points
        )
    }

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

    fun exportTrajectoriesCsv(events: List<RecordedObservationEvent>, output: OutputStream): Int {
        var rows = 0
        BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8)).use { w ->
            w.write("eventId,ruleId,ruleName,direction,symbol,timeframe,recordingStatus,provenance,stepOffset,role,timestampMs,price,struct,tact,inv,crowd,trade,oiDeltaPct,oi20bPct,deltaPct,effortRatio,confirmedStage,oiRegime,flowRegime,missingFields")
            w.newLine()
            for (ev in events) {
                for (pt in ev.points.sortedBy { it.stepOffset }) {
                    val line = listOf(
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
                        pt.price?.toString().orEmpty(),
                        pt.numericValues["STRUCT"]?.toString().orEmpty(),
                        pt.numericValues["TACT"]?.toString().orEmpty(),
                        pt.numericValues["INV"]?.toString().orEmpty(),
                        pt.numericValues["CROWD"]?.toString().orEmpty(),
                        pt.numericValues["TRADE"]?.toString().orEmpty(),
                        pt.numericValues["OI_DELTA_PCT"]?.toString().orEmpty(),
                        pt.numericValues["OI_20B_PCT"]?.toString().orEmpty(),
                        pt.numericValues["DELTA_PCT"]?.toString().orEmpty(),
                        pt.numericValues["EFFORT_RATIO"]?.toString().orEmpty(),
                        esc(pt.enumValues["CONFIRMED_STAGE"].orEmpty()),
                        esc(pt.enumValues["OI_REGIME"].orEmpty()),
                        esc(pt.enumValues["FLOW_REGIME"].orEmpty()),
                        esc(pt.missingFields.joinToString(";"))
                    ).joinToString(",")
                    w.write(line)
                    w.newLine()
                    rows++
                }
            }
            w.flush()
        }
        return rows
    }

    fun exportMlHarvestSnapshotsCsv(snapshots: List<TelemetrySnapshot>, output: OutputStream): Int {
        var rows = 0
        val numKeys = listOf("LIVE_PRICE", "STRUCT", "TACT", "INV", "CROWD", "TRADE", "OI_DELTA_PCT", "OI_20B_PCT", "SMPE_RATIO", "DELTA_PCT", "EFFORT_RATIO", "VOL_SCALE")
        val enumKeys = listOf("CONFIRMED_STAGE", "OI_REGIME", "FLOW_REGIME", "CONSENSUS", "INTENT", "TRADEABILITY_TIER")
        BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8)).use { w ->
            w.write((listOf("observationId", "symbol", "timeframe", "barOpenTimeMs", "barCloseTimeMs", "capturedAtMs", "captureLagMs", "provenance", "availability", "schemaVersion") + numKeys + enumKeys + listOf("missingFields")).joinToString(","))
            w.newLine()
            for (s in snapshots) {
                val base = listOf(
                    esc(s.observationId), esc(s.symbol), esc(s.timeframe),
                    s.barOpenTimeMs.toString(), s.barCloseTimeMs.toString(),
                    s.capturedAtMs.toString(), s.captureLagMs.toString(),
                    s.provenance.name, s.availability.name, esc(s.schemaVersion)
                )
                val nums = numKeys.map { s.numericValues[it]?.toString().orEmpty() }
                val enums = enumKeys.map { esc(s.enumValues[it].orEmpty()) }
                w.write((base + nums + enums + listOf(esc(s.missingFields.joinToString(";")))).joinToString(","))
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
