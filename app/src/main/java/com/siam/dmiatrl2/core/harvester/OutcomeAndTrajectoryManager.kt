package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.rules.ResearchRuleRecord
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.rules.RuleJsonCodec
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.math.BigDecimal
import java.util.Locale
import kotlin.math.abs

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
        val header = CsvLineParser.parseCsvLine(lines.first().removePrefix("\uFEFF")).map { it.trim() }
        val idx = header.withIndex().associate { (i, h) -> h to i }
        return lines.drop(1).mapNotNull { line ->
            val cols = CsvLineParser.parseCsvLine(line)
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
        val header = CsvLineParser.parseCsvLine(headerLine).map { it.trim() }
        val idx = header.withIndex().associate { (i, h) -> h to i }
        val buckets = LinkedHashMap<String, MutableList<Pair<TrajectoryPoint, Map<String, String?>>>>()

        var line = reader.readLine()
        while (line != null) {
            if (line.isBlank()) {
                line = reader.readLine()
                continue
            }
            val cols = CsvLineParser.parseCsvLine(line)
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
 * Scanner-parity CSV exporters matching `PerpRadarScanner`'s `RuleEventRecorder.kt` verbatim:
 * 1. [AllowedExportType.OUTCOMES_SUMMARY_CSV] — `scanner_outcomes_v2` (**33 columns**)
 * 2. [AllowedExportType.SINGLE_OUTCOME_TRAJECTORY_CSV] — `scanner_outcome_trajectory_v1` (**140 columns**)
 * 3. [AllowedExportType.BULK_TRAJECTORIES_CSV] — `scanner_outcome_trajectory_v2` (**147 columns**)
 *
 * Honest blank-cell contract:
 * - Unavailable columns (`mkt*`, `pendingStage`, `pendingCount`, `exitClassification`,
 *   `activeCandleOpen`, missing telemetry fields, etc.) ALWAYS emit `""` — never `0`, `0.0`, or `false`.
 * - Uses period decimal separator (`Locale.US`), plain non-scientific numbers, and RFC-4180 quoting.
 */
object ScannerParityExporter {
    const val OUTCOMES_CSV_SCHEMA_VERSION = "scanner_outcomes_v2"
    const val SINGLE_OUTCOME_CSV_SCHEMA_VERSION = "scanner_outcome_trajectory_v1"
    const val BULK_TRAJECTORY_CSV_SCHEMA_VERSION = "scanner_outcome_trajectory_v2"

    private const val EVENT_MATCH_TOLERANCE_MS = 2_000L

    val allowedTypes: List<AllowedExportType> = listOf(
        AllowedExportType.OUTCOMES_SUMMARY_CSV,
        AllowedExportType.SINGLE_OUTCOME_TRAJECTORY_CSV,
        AllowedExportType.BULK_TRAJECTORIES_CSV
    )

    val OUTCOMES_HEADERS: List<String> = listOf(
        "id", "ruleId", "ruleName", "tag", "symbol", "timeframe", "triggeredAtMs",
        "trackOutcomeMinutes", "targetAtMs", "isResolved", "entryPrice", "resolvedPrice",
        "forwardReturnPct", "struct", "tact", "inv", "crowd", "trade", "oiDeltaPct",
        "oi20bPct", "effortRatio", "volScale", "change24hPct", "confirmedStage",
        "oiRegime", "flowRegime", "expectedSide", "directionalReturnPct", "resolvedAtMs",
        "exportSchemaVersion", "closedDeltaPct", "buySharePct", "sellSharePct"
    )

    private val TRAJ_OUTCOME_PREFIX: List<String> = listOf(
        "outcomeId", "ruleId", "ruleName", "tag", "symbol", "timeframe", "triggeredAtMs"
    )

    private val TRAJ_OUTCOME_FIELDS_SINGLE: List<String> = listOf(
        "trackOutcomeMinutes", "targetAtMs", "isResolved", "entryPrice", "resolvedPrice",
        "forwardReturnPct", "expectedSide", "directionalReturnPct", "resolvedAtMs",
        "maxFavorableExcursionPct", "maxAdverseExcursionPct", "mfeAtMs", "maeAtMs",
        "minutesToMfe", "minutesToMae", "minObservedPrice", "maxObservedPrice",
        "historySource", "matchedEventId", "matchedConditionsSummary"
    )

    private val TRAJ_OUTCOME_FIELDS_BULK: List<String> = listOf(
        "trackOutcomeMinutes", "targetAtMs", "isResolved", "outcomeStatus",
        "entryPrice", "resolvedPrice", "forwardReturnPct", "expectedSide",
        "directionalReturnPct", "resolvedAtMs", "maxFavorableExcursionPct",
        "maxAdverseExcursionPct", "mfeAtMs", "maeAtMs", "minutesToMfe", "minutesToMae",
        "minObservedPrice", "maxObservedPrice", "historySource", "matchedEventId",
        "requestedPreScans", "actualPreScans", "preCoverageStatus",
        "requestedPostScans", "actualPostScans", "postCoverageStatus",
        "matchedConditionsSummary"
    )

    private val TRAJ_STEP_AND_TELEMETRY_HEADERS: List<String> = listOf(
        "scanLabel", "scanOffset", "scanPhase", "timestampMs", "stepDeltaSec", "livePrice",
        "struct", "tact", "inv", "crowd", "trade", "oiDeltaPct", "oi20bPct", "effortRatio",
        "volScale", "change24hPct", "confirmedStage", "oiRegime", "flowRegime", "bearSubStage",
        "pendingStage", "pendingCount", "warningFlags",
        "isChoppy", "isDeadMarket", "isHighIntensity", "isCleanBull", "isCleanBear",
        "isAPlusLong", "isAPlusShort", "isNearEarlyBull", "isLeveragedStandoff",
        "smpeRatio", "smpeRegime", "smpeDominance", "longAccountPct", "shortAccountPct",
        "longCapitalDeltaPct", "shortCapitalDeltaPct", "deltaPct", "priceDeltaPct", "priceDelta20Pct",
        "oiRegime20", "oiPercentile50", "fundingRatePct", "markIndexBasisPct", "leverageScore",
        "globalLsRatio", "crowdingSide", "flowEfficiency", "directionalEfficiency", "effSlope",
        "volSlope", "persistenceCount", "currentRegimeAgeBars", "convictionBullPct",
        "consensusState", "intentState", "invVsFlowBias", "tradeabilityTier", "totalConfidence",
        "rawStruct", "rawTact", "flowScore", "rawIntensityYardstick", "latestRawMovePct",
        "intensityRatio", "quoteVolume24h", "activeCandleOpen", "exitClassification",
        "preSummaryScanCount", "preSummaryWindowMs", "preSummaryPriceChangePct",
        "preSummaryStructDelta", "preSummaryTactDelta", "preSummaryInvDelta",
        "preSummaryCrowdDelta", "preSummaryTradeDelta", "preSummaryOiDeltaAccumPct",
        "preSummaryVolScaleDelta", "preSummaryStageTransitions", "preSummaryMinTradeability",
        "preSummaryMaxCrowding", "preSummaryMaxEffortRatio",
        "mktCapturedAtMs", "mktUniverseSize", "mktDeadMarketCount", "mktChoppyCount",
        "mktBullStageCount", "mktBearStageCount", "mktRotationStageCount",
        "mktAPlusLongCount", "mktAPlusShortCount", "mktCleanBullCount", "mktCleanBearCount",
        "mktSqueezeRiskCount", "mktLongTrapCount", "mktLeveragedStandoffCount",
        "mktMedianTradeability", "mktMedianCrowding", "mktMedianVolScale", "mktMedianChange24hPct",
        "mktBtcLivePrice", "mktBtcConfirmedStage", "mktBtcFlowRegime", "mktBtcOiRegime",
        "mktBtcChange24hPct", "mktBtcFundingRatePct",
        "ruleSnapshotJson", "exportSchemaVersion", "closedDeltaPct", "buySharePct", "sellSharePct"
    )

    val SINGLE_OUTCOME_HEADERS: List<String> =
        TRAJ_OUTCOME_PREFIX + TRAJ_OUTCOME_FIELDS_SINGLE + TRAJ_STEP_AND_TELEMETRY_HEADERS

    val BULK_TRAJECTORIES_HEADERS: List<String> =
        TRAJ_OUTCOME_PREFIX + TRAJ_OUTCOME_FIELDS_BULK + TRAJ_STEP_AND_TELEMETRY_HEADERS

    /** Formats rule performance summary CSV (**33 columns**, `scanner_outcomes_v2`). */
    fun exportOutcomesCsv(
        outcomes: List<TrackedOutcome>,
        events: List<RecordedObservationEvent>,
        output: OutputStream,
        rules: List<ResearchRuleRecord> = emptyList()
    ): Int {
        val ruleById = rules.associateBy { it.id }
        var rows = 0
        BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8)).use { w ->
            w.write(OUTCOMES_HEADERS.joinToString(","))
            w.newLine()
            for (o in outcomes) {
                val ev = matchEventForOutcome(o, events)
                val triggerPt = ev?.points?.firstOrNull { it.role == TrajectoryRole.TRIGGER }
                    ?: ev?.points?.firstOrNull { it.stepOffset == 0 }
                    ?: ev?.points?.firstOrNull()
                val ruleRec = ruleById[o.ruleId]
                val tag = extractTag(ruleRec, o.ruleName)
                val horizonMins = resolveHorizonMinutes(o, ev, ruleRec)
                val isResolved = o.status == OutcomeStatus.RESOLVED
                val resolvedPrice = if (isResolved) o.exitPrice else null
                val expectedSide = expectedSideFor(o.direction)
                val dirReturn = if (o.direction == RuleDirection.NEUTRAL) null else o.directionalReturnPct

                val cells = listOf(
                    esc(o.outcomeId),
                    esc(o.ruleId),
                    esc(o.ruleName ?: ruleRec?.name.orEmpty()),
                    esc(tag),
                    esc(o.symbol),
                    esc(o.timeframe.apiValue),
                    o.triggeredAtMs.toString(),
                    horizonMins.toString(),
                    o.expiresAtMs.toString(),
                    isResolved.toString(),
                    fmtNum(o.entryPrice),
                    fmtNum(resolvedPrice),
                    fmtFixed4(o.rawReturnPct),
                    fmtScoreInt(triggerPt, "STRUCT"),
                    fmtScoreInt(triggerPt, "TACT"),
                    fmtScoreInt(triggerPt, "INV"),
                    fmtScoreInt(triggerPt, "CROWD"),
                    fmtScoreInt(triggerPt, "TRADE"),
                    fmtFixed4(triggerPt?.numericValues?.get("OI_DELTA_PCT")),
                    fmtFixed4(triggerPt?.numericValues?.get("OI_20B_PCT")),
                    fmtFixed4(triggerPt?.numericValues?.get("EFFORT_RATIO")),
                    fmtFixed4(triggerPt?.numericValues?.get("VOL_SCALE")),
                    fmtFixed4(triggerPt?.numericValues?.get("CHANGE_24H_PCT")),
                    esc(triggerPt?.enumValues?.get("CONFIRMED_STAGE").orEmpty()),
                    esc(triggerPt?.enumValues?.get("OI_REGIME").orEmpty()),
                    esc(triggerPt?.enumValues?.get("FLOW_REGIME").orEmpty()),
                    esc(expectedSide),
                    fmtFixed4(dirReturn),
                    o.resolvedAtMs?.toString().orEmpty(),
                    OUTCOMES_CSV_SCHEMA_VERSION,
                    fmtFixed4(triggerPt?.numericValues?.get("CLOSED_DELTA_PCT")),
                    fmtFixed4(triggerPt?.numericValues?.get("BUY_SHARE_PCT")),
                    fmtFixed4(triggerPt?.numericValues?.get("SELL_SHARE_PCT"))
                )
                check(cells.size == OUTCOMES_HEADERS.size) { "Expected ${OUTCOMES_HEADERS.size} outcomes cols, got ${cells.size}" }
                w.write(cells.joinToString(","))
                w.newLine()
                rows++
            }
            w.flush()
        }
        return rows
    }

    /** Formats a single outcome/event trajectory CSV (**140 columns**, `scanner_outcome_trajectory_v1`). */
    fun exportSingleOutcomeCsv(
        outcome: TrackedOutcome?,
        event: RecordedObservationEvent?,
        output: OutputStream,
        rules: List<ResearchRuleRecord> = emptyList()
    ): Int {
        if (outcome == null && event == null) {
            BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8)).use { w ->
                w.write(SINGLE_OUTCOME_HEADERS.joinToString(","))
                w.newLine()
                w.flush()
            }
            return 0
        }
        val ruleById = rules.associateBy { it.id }
        val effOutcome = outcome ?: synthesizeOutcomeFromEvent(event!!)
        val ruleRec = ruleById[effOutcome.ruleId]
        val ruleSnapshotJson = ruleRec?.let { RuleJsonCodec.encodeCompact(it.rule) }.orEmpty()
        val steps = buildOrderedSteps(event, effOutcome)
        val preSummary = computePreSummary(steps)
        val (minPrice, maxPrice) = observedPriceBounds(steps, effOutcome)
        val historySource = historySourceFor(event)
        val tag = extractTag(ruleRec, effOutcome.ruleName)
        val horizonMins = resolveHorizonMinutes(effOutcome, event, ruleRec)
        val isResolved = effOutcome.status == OutcomeStatus.RESOLVED
        val resolvedPrice = if (isResolved) effOutcome.exitPrice else null
        val expectedSide = expectedSideFor(effOutcome.direction)
        val dirReturn = if (effOutcome.direction == RuleDirection.NEUTRAL) null else effOutcome.directionalReturnPct
        val matchedConds = event?.matchedConditions?.joinToString(" | ").orEmpty()

        var rows = 0
        BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8)).use { w ->
            w.write(SINGLE_OUTCOME_HEADERS.joinToString(","))
            w.newLine()
            for (idx in steps.indices) {
                val pt = steps[idx]
                val stepDeltaSec: Double? = if (idx == 0) null else {
                    ((pt.timestampMs - steps[idx - 1].timestampMs).coerceAtLeast(0L)) / 1000.0
                }
                val prefix = listOf(
                    esc(effOutcome.outcomeId),
                    esc(effOutcome.ruleId),
                    esc(effOutcome.ruleName ?: ruleRec?.name.orEmpty()),
                    esc(tag),
                    esc(effOutcome.symbol),
                    esc(effOutcome.timeframe.apiValue),
                    effOutcome.triggeredAtMs.toString()
                )
                val mid = listOf(
                    horizonMins.toString(),
                    effOutcome.expiresAtMs.toString(),
                    isResolved.toString(),
                    fmtNum(effOutcome.entryPrice),
                    fmtNum(resolvedPrice),
                    fmtFixed4(effOutcome.rawReturnPct),
                    esc(expectedSide),
                    fmtFixed4(dirReturn),
                    effOutcome.resolvedAtMs?.toString().orEmpty(),
                    fmtFixed4(effOutcome.mfePct),
                    fmtFixed4(effOutcome.maePct),
                    effOutcome.mfeAtMs?.toString().orEmpty(),
                    effOutcome.maeAtMs?.toString().orEmpty(),
                    fmtFixed4(effOutcome.minutesToMfe),
                    fmtFixed4(effOutcome.minutesToMae),
                    fmtNum(minPrice),
                    fmtNum(maxPrice),
                    historySource,
                    esc(event?.eventId.orEmpty()),
                    esc(matchedConds)
                )
                val tail = buildStepTelemetryAndTailCells(
                    pt = pt,
                    stepDeltaSec = stepDeltaSec,
                    preSummary = preSummary,
                    ruleSnapshotJson = ruleSnapshotJson,
                    schemaVersion = SINGLE_OUTCOME_CSV_SCHEMA_VERSION,
                    includeTail = true
                )
                val cells = prefix + mid + tail
                check(cells.size == SINGLE_OUTCOME_HEADERS.size) { "Expected ${SINGLE_OUTCOME_HEADERS.size} single cols, got ${cells.size}" }
                w.write(cells.joinToString(","))
                w.newLine()
                rows++
            }
            w.flush()
        }
        return rows
    }

    /** Streaming bulk trajectories CSV (**147 columns**, `scanner_outcome_trajectory_v2`). */
    fun writeBulkTrajectoriesCsv(
        outcomes: List<TrackedOutcome>,
        events: List<RecordedObservationEvent>,
        output: OutputStream,
        rules: List<ResearchRuleRecord> = emptyList()
    ): Int {
        val ruleById = rules.associateBy { it.id }
        val ruleJsonCache = HashMap<String, String>()
        val usedEventIds = HashSet<String>()
        var rows = 0

        BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8), 64 * 1024).use { w ->
            w.write(BULK_TRAJECTORIES_HEADERS.joinToString(","))
            w.newLine()

            val items = ArrayList<Pair<TrackedOutcome, RecordedObservationEvent?>>(outcomes.size + events.size)
            for (o in outcomes) {
                val ev = matchEventForOutcome(o, events)
                if (ev != null) usedEventIds.add(ev.eventId)
                items.add(o to ev)
            }
            // Include any recorded events without a linked outcome row
            for (ev in events) {
                if (ev.eventId !in usedEventIds) {
                    items.add(synthesizeOutcomeFromEvent(ev) to ev)
                }
            }

            for ((o, ev) in items) {
                val ruleRec = ruleById[o.ruleId]
                val ruleSnapshotJson = ruleRec?.let { rec ->
                    ruleJsonCache.getOrPut(rec.id) { RuleJsonCodec.encodeCompact(rec.rule) }
                }.orEmpty()
                val steps = buildOrderedSteps(ev, o)
                val preSummary = computePreSummary(steps)
                val (minPrice, maxPrice) = observedPriceBounds(steps, o)
                val historySource = historySourceFor(ev)
                val tag = extractTag(ruleRec, o.ruleName)
                val horizonMins = resolveHorizonMinutes(o, ev, ruleRec)
                val isResolved = o.status == OutcomeStatus.RESOLVED
                val resolvedPrice = if (isResolved) o.exitPrice else null
                val expectedSide = expectedSideFor(o.direction)
                val dirReturn = if (o.direction == RuleDirection.NEUTRAL) null else o.directionalReturnPct
                val matchedConds = ev?.matchedConditions?.joinToString(" | ").orEmpty()

                val reqPre: Int? = ev?.targetPrePoints
                val actPre = steps.count { it.role == TrajectoryRole.PRE }
                val preCov = when {
                    reqPre == null -> "UNKNOWN_LEGACY"
                    reqPre == 0 && actPre == 0 -> "INTENTIONALLY_OMITTED"
                    actPre >= reqPre -> "COMPLETE"
                    else -> "PARTIAL"
                }
                val reqPost: Int? = ev?.targetPostPoints
                val actPost = steps.count { it.role == TrajectoryRole.POST }
                val postCov = when {
                    reqPost == null -> "UNKNOWN_LEGACY"
                    reqPost == 0 && actPost == 0 -> "INTENTIONALLY_OMITTED"
                    !isResolved -> "INCOMPLETE_PENDING"
                    actPost >= reqPost -> "COMPLETE"
                    else -> "PARTIAL_MISSED_SCANS"
                }

                for (idx in steps.indices) {
                    val pt = steps[idx]
                    val isTrigger = pt.role == TrajectoryRole.TRIGGER
                    val stepDeltaSec: Double? = if (idx == 0) null else {
                        ((pt.timestampMs - steps[idx - 1].timestampMs).coerceAtLeast(0L)) / 1000.0
                    }
                    val prefix = listOf(
                        esc(o.outcomeId),
                        esc(o.ruleId),
                        esc(o.ruleName ?: ruleRec?.name.orEmpty()),
                        esc(tag),
                        esc(o.symbol),
                        esc(o.timeframe.apiValue),
                        o.triggeredAtMs.toString()
                    )
                    val mid = if (isTrigger) {
                        listOf(
                            horizonMins.toString(),
                            o.expiresAtMs.toString(),
                            isResolved.toString(),
                            o.status.name,
                            fmtNum(o.entryPrice),
                            fmtNum(resolvedPrice),
                            fmtFixed4(o.rawReturnPct),
                            esc(expectedSide),
                            fmtFixed4(dirReturn),
                            o.resolvedAtMs?.toString().orEmpty(),
                            fmtFixed4(o.mfePct),
                            fmtFixed4(o.maePct),
                            o.mfeAtMs?.toString().orEmpty(),
                            o.maeAtMs?.toString().orEmpty(),
                            fmtFixed4(o.minutesToMfe),
                            fmtFixed4(o.minutesToMae),
                            fmtNum(minPrice),
                            fmtNum(maxPrice),
                            historySource,
                            esc(ev?.eventId.orEmpty()),
                            reqPre?.toString().orEmpty(),
                            actPre.toString(),
                            preCov,
                            reqPost?.toString().orEmpty(),
                            actPost.toString(),
                            postCov,
                            esc(matchedConds)
                        )
                    } else {
                        List(TRAJ_OUTCOME_FIELDS_BULK.size) { "" }
                    }
                    val tail = buildStepTelemetryAndTailCells(
                        pt = pt,
                        stepDeltaSec = stepDeltaSec,
                        preSummary = preSummary,
                        ruleSnapshotJson = ruleSnapshotJson,
                        schemaVersion = BULK_TRAJECTORY_CSV_SCHEMA_VERSION,
                        includeTail = isTrigger
                    )
                    val cells = prefix + mid + tail
                    check(cells.size == BULK_TRAJECTORIES_HEADERS.size) { "Expected ${BULK_TRAJECTORIES_HEADERS.size} bulk cols, got ${cells.size}" }
                    w.write(cells.joinToString(","))
                    w.newLine()
                    rows++
                }
            }
            w.flush()
        }
        return rows
    }

    private data class PreSummary(
        val scanCount: Int,
        val windowMs: Long,
        val priceChangePct: Double?,
        val structDelta: Int?,
        val tactDelta: Int?,
        val invDelta: Int?,
        val crowdDelta: Int?,
        val tradeDelta: Int?,
        val oiDeltaAccumPct: Double?,
        val volScaleDelta: Double?,
        val stageTransitions: Int?,
        val minTradeability: Int?,
        val maxCrowding: Int?,
        val maxEffortRatio: Double?
    )

    private fun buildStepTelemetryAndTailCells(
        pt: TrajectoryPoint,
        stepDeltaSec: Double?,
        preSummary: PreSummary?,
        ruleSnapshotJson: String,
        schemaVersion: String,
        includeTail: Boolean
    ): List<String> {
        val scanLabel = when {
            pt.stepOffset == 0 -> "t0"
            pt.stepOffset > 0 -> "t+${pt.stepOffset}"
            else -> "t${pt.stepOffset}"
        }
        val num = pt.numericValues
        val en = pt.enumValues
        val bo = pt.booleanValues
        val leveragedStandoff = bo["IS_LEVERAGED_STANDOFF"] ?: bo["LEVERAGED_STANDOFF"]

        val stepAndTelemetry = listOf(
            scanLabel,
            pt.stepOffset.toString(),
            pt.role.name,
            pt.timestampMs.toString(),
            fmtNum(stepDeltaSec),
            fmtNum(pt.price ?: num["LIVE_PRICE"]),
            fmtScoreInt(pt, "STRUCT"),
            fmtScoreInt(pt, "TACT"),
            fmtScoreInt(pt, "INV"),
            fmtScoreInt(pt, "CROWD"),
            fmtScoreInt(pt, "TRADE"),
            fmtFixed4(num["OI_DELTA_PCT"]),
            fmtFixed4(num["OI_20B_PCT"]),
            fmtFixed4(num["EFFORT_RATIO"]),
            fmtFixed4(num["VOL_SCALE"]),
            fmtFixed4(num["CHANGE_24H_PCT"]),
            esc(en["CONFIRMED_STAGE"].orEmpty()),
            esc(en["OI_REGIME"].orEmpty()),
            esc(en["FLOW_REGIME"].orEmpty()),
            esc(en["BEAR_SUB_STAGE"].orEmpty()),
            "", // pendingStage (unavailable)
            "", // pendingCount (unavailable)
            "", // warningFlags (unavailable)
            fmtBool(bo["IS_CHOPPY"]),
            fmtBool(bo["IS_DEAD_MARKET"]),
            "", // isHighIntensity (unavailable)
            fmtBool(bo["IS_CLEAN_BULL"]),
            fmtBool(bo["IS_CLEAN_BEAR"]),
            fmtBool(bo["IS_A_PLUS_LONG"]),
            fmtBool(bo["IS_A_PLUS_SHORT"]),
            fmtBool(bo["IS_NEAR_EARLY_BULL"]),
            fmtBool(leveragedStandoff),
            fmtFixed4(num["SMPE_RATIO"]),
            "", // smpeRegime
            "", // smpeDominance
            "", // longAccountPct
            "", // shortAccountPct
            "", // longCapitalDeltaPct
            "", // shortCapitalDeltaPct
            fmtFixed4(num["DELTA_PCT"]),
            "", // priceDeltaPct
            "", // priceDelta20Pct
            esc(en["OI_20B_REGIME"].orEmpty()),
            "", // oiPercentile50
            fmtFixed4(num["FUNDING_RATE"]),
            fmtFixed4(num["MARK_INDEX_BASIS"]),
            "", // leverageScore
            "", // globalLsRatio
            "", // crowdingSide
            "", // flowEfficiency
            "", // directionalEfficiency
            "", // effSlope
            "", // volSlope
            "", // persistenceCount
            "", // currentRegimeAgeBars
            "", // convictionBullPct
            esc(en["CONSENSUS"].orEmpty()),
            esc(en["INTENT"].orEmpty()),
            "", // invVsFlowBias
            esc(en["TRADEABILITY_TIER"].orEmpty()),
            "", // totalConfidence
            "", // rawStruct
            "", // rawTact
            "", // flowScore
            fmtFixed4(num["RAW_INTENSITY"]),
            fmtFixed4(num["LATEST_MOVE_PCT"]),
            "", // intensityRatio
            fmtNum(num["QUOTE_VOL_24H"]),
            "", // activeCandleOpen
            ""  // exitClassification
        )

        val preCols = if (includeTail && preSummary != null) {
            listOf(
                preSummary.scanCount.toString(),
                preSummary.windowMs.toString(),
                fmtFixed4(preSummary.priceChangePct),
                preSummary.structDelta?.toString().orEmpty(),
                preSummary.tactDelta?.toString().orEmpty(),
                preSummary.invDelta?.toString().orEmpty(),
                preSummary.crowdDelta?.toString().orEmpty(),
                preSummary.tradeDelta?.toString().orEmpty(),
                fmtFixed4(preSummary.oiDeltaAccumPct),
                fmtFixed4(preSummary.volScaleDelta),
                preSummary.stageTransitions?.toString().orEmpty(),
                preSummary.minTradeability?.toString().orEmpty(),
                preSummary.maxCrowding?.toString().orEmpty(),
                fmtFixed4(preSummary.maxEffortRatio)
            )
        } else {
            List(14) { "" }
        }

        // 24 mkt* market-breadth columns — honestly blank (never fabricated 0/0.0/false)
        val mktCols = List(24) { "" }

        val endCols = listOf(
            if (includeTail) esc(ruleSnapshotJson) else "",
            schemaVersion,
            fmtFixed4(num["CLOSED_DELTA_PCT"]),
            fmtFixed4(num["BUY_SHARE_PCT"]),
            fmtFixed4(num["SELL_SHARE_PCT"])
        )

        return stepAndTelemetry + preCols + mktCols + endCols
    }

    private fun computePreSummary(orderedSteps: List<TrajectoryPoint>): PreSummary? {
        val pre = orderedSteps.filter { it.role == TrajectoryRole.PRE }
        if (pre.isEmpty()) return null
        val trigger = orderedSteps.firstOrNull { it.role == TrajectoryRole.TRIGGER }
        val window = if (trigger != null) pre + trigger else pre
        val first = window.first()
        val last = window.last()

        val pStart = first.price ?: first.numericValues["LIVE_PRICE"]
        val pEnd = last.price ?: last.numericValues["LIVE_PRICE"]
        val priceChg = if (pStart != null && pEnd != null && pStart.isFinite() && pEnd.isFinite() && pStart > 0.0) {
            ((pEnd - pStart) / pStart) * 100.0
        } else null

        fun intDelta(key: String): Int? {
            val a = first.numericValues[key]?.takeIf { it.isFinite() } ?: return null
            val b = last.numericValues[key]?.takeIf { it.isFinite() } ?: return null
            return Math.round(b).toInt() - Math.round(a).toInt()
        }

        val oiSamples = pre.mapNotNull { it.numericValues["OI_DELTA_PCT"]?.takeIf { d -> d.isFinite() } }
        val volA = first.numericValues["VOL_SCALE"]?.takeIf { it.isFinite() }
        val volB = last.numericValues["VOL_SCALE"]?.takeIf { it.isFinite() }
        val stages = window.mapNotNull { it.enumValues["CONFIRMED_STAGE"]?.takeIf(String::isNotBlank) }
        val stageTransitions = if (stages.size >= 2) {
            stages.zipWithNext().count { (a, b) -> !a.equals(b, ignoreCase = true) }
        } else null
        val tradeVals = window.mapNotNull { it.numericValues["TRADE"]?.takeIf { d -> d.isFinite() }?.let { Math.round(it).toInt() } }
        val crowdVals = window.mapNotNull { it.numericValues["CROWD"]?.takeIf { d -> d.isFinite() }?.let { Math.round(it).toInt() } }
        val effVals = window.mapNotNull { it.numericValues["EFFORT_RATIO"]?.takeIf { d -> d.isFinite() } }

        return PreSummary(
            scanCount = pre.size,
            windowMs = (last.timestampMs - first.timestampMs).coerceAtLeast(0L),
            priceChangePct = priceChg,
            structDelta = intDelta("STRUCT"),
            tactDelta = intDelta("TACT"),
            invDelta = intDelta("INV"),
            crowdDelta = intDelta("CROWD"),
            tradeDelta = intDelta("TRADE"),
            oiDeltaAccumPct = if (oiSamples.isNotEmpty()) oiSamples.sum() else null,
            volScaleDelta = if (volA != null && volB != null) volB - volA else null,
            stageTransitions = stageTransitions,
            minTradeability = tradeVals.minOrNull(),
            maxCrowding = crowdVals.maxOrNull(),
            maxEffortRatio = effVals.maxOrNull()
        )
    }

    private fun buildOrderedSteps(event: RecordedObservationEvent?, outcome: TrackedOutcome): List<TrajectoryPoint> {
        val pts = event?.points?.sortedBy { it.stepOffset }.orEmpty()
        if (pts.isNotEmpty()) return pts
        return listOf(
            TrajectoryPoint(
                stepOffset = 0,
                role = TrajectoryRole.TRIGGER,
                timestampMs = outcome.triggeredAtMs,
                barOpenTimeMs = outcome.triggeredAtMs,
                isClosed = true,
                price = outcome.entryPrice.takeIf { it.isFinite() && it > 0.0 },
                provenance = event?.provenance ?: ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
                availability = event?.availability ?: TelemetryAvailability.PARTIAL,
                missingFields = outcome.missingFields
            )
        )
    }

    private fun observedPriceBounds(steps: List<TrajectoryPoint>, outcome: TrackedOutcome): Pair<Double?, Double?> {
        val prices = ArrayList<Double>()
        if (outcome.entryPrice.isFinite() && outcome.entryPrice > 0.0) prices.add(outcome.entryPrice)
        if (outcome.currentPrice.isFinite() && outcome.currentPrice > 0.0) prices.add(outcome.currentPrice)
        outcome.exitPrice?.takeIf { it.isFinite() && it > 0.0 }?.let(prices::add)
        steps.forEach { pt ->
            val p = pt.price ?: pt.numericValues["LIVE_PRICE"]
            if (p != null && p.isFinite() && p > 0.0) prices.add(p)
        }
        return if (prices.isEmpty()) null to null else prices.minOrNull() to prices.maxOrNull()
    }

    private fun matchEventForOutcome(
        outcome: TrackedOutcome,
        events: List<RecordedObservationEvent>
    ): RecordedObservationEvent? {
        if (events.isEmpty()) return null
        return events.firstOrNull { it.eventId == outcome.eventId }
            ?: events.firstOrNull { it.eventId == "traj-${outcome.outcomeId}" }
            ?: events.firstOrNull {
                it.symbol.equals(outcome.symbol, ignoreCase = true) &&
                    it.timeframe == outcome.timeframe &&
                    outcome.triggeredAtMs > 0L &&
                    abs(it.triggerTimestampMs - outcome.triggeredAtMs) <= EVENT_MATCH_TOLERANCE_MS
            }
    }

    private fun synthesizeOutcomeFromEvent(ev: RecordedObservationEvent): TrackedOutcome {
        val trigger = ev.points.firstOrNull { it.role == TrajectoryRole.TRIGGER } ?: ev.points.firstOrNull()
        val entry = trigger?.price ?: trigger?.numericValues?.get("LIVE_PRICE") ?: Double.NaN
        val horizonMins = ev.outcomeHorizonMinutes.takeIf { it > 0 } ?: 60
        return TrackedOutcome(
            outcomeId = "out-${ev.eventId}",
            eventId = ev.eventId,
            ruleId = ev.ruleId.orEmpty(),
            ruleRevision = ev.ruleRevision ?: 1,
            ruleName = ev.ruleName,
            direction = ev.direction ?: RuleDirection.NEUTRAL,
            symbol = ev.symbol,
            timeframe = ev.timeframe,
            status = OutcomeStatus.PENDING,
            triggeredAtMs = ev.triggerTimestampMs,
            expiresAtMs = ev.triggerTimestampMs + horizonMins * 60_000L,
            entryPrice = if (entry.isFinite() && entry > 0.0) entry else Double.NaN,
            currentPrice = if (entry.isFinite() && entry > 0.0) entry else Double.NaN,
            missingFields = ev.missingFields
        )
    }

    private fun historySourceFor(event: RecordedObservationEvent?): String = when {
        event == null || event.points.isEmpty() -> "TRIGGER_ONLY_FALLBACK"
        event.points.any { it.provenance == ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED } -> "RECORDED_EVENT_BACKFILLED"
        else -> "RECORDED_EVENT"
    }

    private fun extractTag(rule: ResearchRuleRecord?, fallbackName: String?): String =
        rule?.rule?.actions?.filterIsInstance<com.siam.dmiatrl2.core.rules.TagEventAction>()?.firstOrNull()?.tag
            ?: rule?.rule?.actions?.filterIsInstance<com.siam.dmiatrl2.core.rules.RecordEventAction>()?.firstOrNull()?.tag
            ?: (rule?.name ?: fallbackName).orEmpty()

    private fun resolveHorizonMinutes(
        outcome: TrackedOutcome,
        event: RecordedObservationEvent?,
        rule: ResearchRuleRecord?
    ): Int {
        if (outcome.expiresAtMs > outcome.triggeredAtMs && outcome.triggeredAtMs > 0L) {
            return ((outcome.expiresAtMs - outcome.triggeredAtMs) / 60_000L).toInt().coerceAtLeast(1)
        }
        return event?.outcomeHorizonMinutes?.takeIf { it > 0 }
            ?: rule?.trackOutcomeMinutes?.takeIf { it > 0 }
            ?: 60
    }

    private fun expectedSideFor(direction: RuleDirection): String = when (direction) {
        RuleDirection.BULLISH -> "LONG"
        RuleDirection.BEARISH -> "SHORT"
        RuleDirection.NEUTRAL -> ""
    }

    private fun fmtScoreInt(pt: TrajectoryPoint?, key: String): String {
        val v = pt?.numericValues?.get(key)?.takeIf { it.isFinite() } ?: return ""
        return Math.round(v).toInt().toString()
    }

    private fun fmtFixed4(v: Double?): String {
        if (v == null || !v.isFinite()) return ""
        return String.format(Locale.US, "%.4f", v)
    }

    private fun fmtNum(v: Double?): String {
        if (v == null || !v.isFinite()) return ""
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
    }

    private fun fmtBool(v: Boolean?): String = v?.toString().orEmpty()

    private fun esc(s: String): String {
        if (s.indexOfAny(charArrayOf(',', '"', '\r', '\n')) < 0) return s
        return "\"" + s.replace("\"", "\"\"") + "\""
    }
}
