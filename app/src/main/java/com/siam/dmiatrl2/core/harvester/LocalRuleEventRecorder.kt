package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.rules.ResearchRule
import com.siam.dmiatrl2.core.rules.ResearchRuleEvaluator
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import java.util.Locale

data class RecorderStepResult(
    val updatedEvents: List<RecordedObservationEvent> = emptyList(),
    val updatedOutcomes: List<TrackedOutcome> = emptyList(),
    val newlyTriggeredCount: Int = 0,
    val cooldownSuppressedCount: Int = 0
)

/**
 * Pure-Kotlin local rule event recorder & trajectory/outcome lifecycle manager.
 *
 * - Maintains bounded rolling pre-trigger buffers per `(symbol, timeframe)`.
 * - Evaluates enabled [ResearchRule]s strictly on newly closed bar timestamps (no duplicate
 *   triggers on repeated polls of the same bar).
 * - Enforces per-`(symbol, timeframe, ruleId)` `cooldownScans`.
 * - Respects [BoundedRecordingConfig.maxConcurrentSessions].
 * - Opens `t-N ... t0 ... t+N` trajectory windows tagged [ObservationProvenance.DMIATRL2_LOCAL_ENGINE]
 *   with `COLLECTING -> COMPLETE / INTERRUPTED` lifecycle.
 * - Tracks forward outcomes via [OutcomeCalculator], preserving exact MFE/MAE, excursion timing,
 *   directional returns (`BULLISH`/`BEARISH`), raw movement without win/loss labels (`NEUTRAL`),
 *   and honest `missingFields` coverage.
 */
class LocalRuleEventRecorder(
    @Volatile private var config: BoundedRecordingConfig = BoundedRecordingConfig()
) {
    @Synchronized
    fun currentConfig(): BoundedRecordingConfig = config

    @Synchronized
    fun updateConfig(next: BoundedRecordingConfig) {
        config = next.copy(
            preTriggerPoints = next.preTriggerPoints.coerceIn(0, 30),
            postTriggerPoints = next.postTriggerPoints.coerceIn(0, 30),
            samplingIntervalMs = next.samplingIntervalMs.coerceAtLeast(0L)
        )
    }
    private data class MarketKey(val symbol: String, val timeframe: String)
    private data class RuleKey(val symbol: String, val timeframe: String, val ruleId: String)

    private class ActiveTrajectory(
        var event: RecordedObservationEvent,
        val targetPost: Int,
        var postCollected: Int = 0
    )

    private class ActiveOutcome(
        var outcome: TrackedOutcome,
        var minPrice: Double,
        var maxPrice: Double,
        var mfeAtMs: Long,
        var maeAtMs: Long,
        val missing: LinkedHashSet<String>
    )

    private val preBuffers = HashMap<MarketKey, ArrayDeque<TrajectoryPoint>>()
    private val lastEvaluatedBarClose = HashMap<MarketKey, Long>()
    private val cooldownRemaining = HashMap<RuleKey, Int>()
    private val activeTrajectories = LinkedHashMap<String, ActiveTrajectory>()
    private val activeOutcomes = LinkedHashMap<String, ActiveOutcome>()

    @Synchronized
    fun activeSessionCount(): Int = activeTrajectories.size

    @Synchronized
    fun onSnapshot(
        snapshot: TelemetrySnapshot,
        enabledRules: List<ResearchRule>,
        nowMs: Long = snapshot.capturedAtMs
    ): RecorderStepResult {
        val sym = snapshot.symbol.trim().uppercase(Locale.US)
        val tfNorm = snapshot.timeframe.trim().lowercase(Locale.US)
        val tfEnum = ChartTimeframe.entries.firstOrNull { it.apiValue == tfNorm } ?: ChartTimeframe.M5
        val marketKey = MarketKey(sym, tfNorm)

        val price = snapshot.numericValues["LIVE_PRICE"]?.takeIf { it.isFinite() && it > 0.0 }
        val obsTs = snapshot.barCloseTimeMs.takeIf { it > 0L } ?: nowMs
        val isNewClosedBar = snapshot.barCloseTimeMs > 0L &&
            snapshot.barCloseTimeMs > (lastEvaluatedBarClose[marketKey] ?: 0L)

        val updatedEvents = ArrayList<RecordedObservationEvent>()
        val updatedOutcomes = ArrayList<TrackedOutcome>()
        var newlyTriggered = 0
        var suppressed = 0

        // 1. Advance existing COLLECTING trajectories for this (symbol, timeframe)
        val finishedTrajIds = ArrayList<String>()
        for ((evId, session) in activeTrajectories) {
            if (!session.event.symbol.equals(sym, ignoreCase = true) ||
                session.event.timeframe.apiValue != tfNorm
            ) continue
            val lastTs = session.event.points.lastOrNull()?.timestampMs ?: 0L
            if (obsTs <= lastTs) continue
            val minGap = session.event.samplingIntervalMs
            if (minGap > 0L && (obsTs - lastTs) < minGap) continue

            val nextOffset = session.postCollected + 1
            val pt = snapshotToPoint(snapshot, stepOffset = nextOffset, role = TrajectoryRole.POST, tsMs = obsTs, price = price)
            session.postCollected = nextOffset
            val nextStatus = if (nextOffset >= session.targetPost) RecordingStatus.COMPLETE else RecordingStatus.COLLECTING
            session.event = session.event.copy(
                recordingStatus = nextStatus,
                points = session.event.points + pt,
                missingFields = (session.event.missingFields + pt.missingFields).distinct()
            )
            updatedEvents.add(session.event)
            if (nextStatus == RecordingStatus.COMPLETE) {
                finishedTrajIds.add(evId)
            }
        }
        for (id in finishedTrajIds) activeTrajectories.remove(id)

        // 2. Advance existing PENDING outcomes for this (symbol, timeframe)
        val resolvedOutcomeIds = ArrayList<String>()
        for ((oId, ao) in activeOutcomes) {
            if (!ao.outcome.symbol.equals(sym, ignoreCase = true) ||
                ao.outcome.timeframe.apiValue != tfNorm
            ) continue
            if (price != null) {
                if (ao.outcome.direction == RuleDirection.BULLISH || ao.outcome.direction == RuleDirection.NEUTRAL) {
                    if (price >= ao.maxPrice) {
                        ao.maxPrice = price
                        ao.mfeAtMs = obsTs
                    }
                    if (price <= ao.minPrice) {
                        ao.minPrice = price
                        ao.maeAtMs = obsTs
                    }
                } else {
                    // BEARISH: lower price is favorable (MFE), higher price is adverse (MAE)
                    if (price <= ao.minPrice) {
                        ao.minPrice = price
                        ao.mfeAtMs = obsTs
                    }
                    if (price >= ao.maxPrice) {
                        ao.maxPrice = price
                        ao.maeAtMs = obsTs
                    }
                }
            } else {
                ao.missing.add("LIVE_PRICE")
            }

            val refPrice = price ?: ao.outcome.currentPrice
            val metrics = OutcomeCalculator.compute(
                entryPrice = ao.outcome.entryPrice,
                currentOrExitPrice = refPrice,
                minObservedPrice = ao.minPrice,
                maxObservedPrice = ao.maxPrice,
                direction = ao.outcome.direction
            )
            val resolved = obsTs >= ao.outcome.expiresAtMs
            val minsMfe = ((ao.mfeAtMs - ao.outcome.triggeredAtMs).coerceAtLeast(0L)) / 60_000.0
            val minsMae = ((ao.maeAtMs - ao.outcome.triggeredAtMs).coerceAtLeast(0L)) / 60_000.0

            ao.outcome = ao.outcome.copy(
                status = if (resolved) OutcomeStatus.RESOLVED else OutcomeStatus.PENDING,
                resolvedAtMs = if (resolved) obsTs else null,
                currentPrice = refPrice,
                exitPrice = if (resolved) refPrice else null,
                rawReturnPct = metrics?.rawReturnPct,
                directionalReturnPct = metrics?.directionalReturnPct,
                mfePct = metrics?.mfePct,
                maePct = metrics?.maePct,
                mfeAtMs = ao.mfeAtMs,
                maeAtMs = ao.maeAtMs,
                minutesToMfe = minsMfe,
                minutesToMae = minsMae,
                missingFields = ao.missing.toList()
            )
            updatedOutcomes.add(ao.outcome)
            if (resolved) resolvedOutcomeIds.add(oId)
        }
        for (id in resolvedOutcomeIds) activeOutcomes.remove(id)

        // 3. Evaluate enabled rules strictly on newly closed bars
        val priorBuffer = preBuffers.getOrPut(marketKey) { ArrayDeque() }
        if (isNewClosedBar) {
            lastEvaluatedBarClose[marketKey] = snapshot.barCloseTimeMs
            // Decrement cooldown counters for this (symbol, tf)
            val cdIter = cooldownRemaining.entries.iterator()
            while (cdIter.hasNext()) {
                val entry = cdIter.next()
                if (entry.key.symbol == sym && entry.key.timeframe == tfNorm) {
                    val nextVal = entry.value - 1
                    if (nextVal <= 0) cdIter.remove() else entry.setValue(nextVal)
                }
            }

            for (rule in enabledRules) {
                if (!rule.enabled) continue
                if (rule.timeframeScope != null && !rule.timeframeScope.apiValue.equals(tfNorm, ignoreCase = true)) {
                    continue
                }
                val symScope = rule.symbolScope?.trim()
                if (!symScope.isNullOrEmpty() && !symScope.equals(sym, ignoreCase = true)) {
                    continue
                }
                val eval = ResearchRuleEvaluator.evaluate(rule, snapshot)
                if (!eval.matched) continue

                val ruleKey = RuleKey(sym, tfNorm, rule.id)
                val remaining = cooldownRemaining[ruleKey] ?: 0
                if (remaining > 0) {
                    suppressed++
                    continue
                }
                if (activeTrajectories.size >= config.maxConcurrentSessions.coerceAtLeast(1)) {
                    continue
                }

                // Build PRE points (t-N .. t-1) from genuine prior buffer ONLY (never fabricated)
                val preSlice = priorBuffer.toList().takeLast(config.preTriggerPoints.coerceAtLeast(0))
                val prePoints = preSlice.mapIndexed { idx, oldPt ->
                    oldPt.copy(
                        stepOffset = -(preSlice.size - idx),
                        role = TrajectoryRole.PRE
                    )
                }
                val triggerPt = snapshotToPoint(
                    s = snapshot,
                    stepOffset = 0,
                    role = TrajectoryRole.TRIGGER,
                    tsMs = obsTs,
                    price = price
                )
                val targetPost = config.postTriggerPoints.coerceAtLeast(0)
                val initialStatus = if (targetPost == 0) RecordingStatus.COMPLETE else RecordingStatus.COLLECTING
                val eventId = "local-${rule.id}-${sym}-${tfNorm}-$obsTs"
                val allPoints = prePoints + triggerPt
                val event = RecordedObservationEvent(
                    eventId = eventId,
                    ruleId = rule.id,
                    ruleRevision = rule.revision,
                    ruleName = rule.name,
                    direction = rule.direction,
                    symbol = sym,
                    timeframe = tfEnum,
                    triggerTimestampMs = obsTs,
                    capturedAtMs = nowMs,
                    provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
                    availability = if (snapshot.missingFields.isEmpty()) TelemetryAvailability.AVAILABLE else TelemetryAvailability.PARTIAL,
                    recordingStatus = initialStatus,
                    targetPrePoints = config.preTriggerPoints.coerceAtLeast(0),
                    targetPostPoints = targetPost,
                    samplingIntervalMs = config.samplingIntervalMs,
                    points = allPoints,
                    missingFields = snapshot.missingFields
                )
                updatedEvents.add(event)
                if (initialStatus == RecordingStatus.COLLECTING) {
                    activeTrajectories[eventId] = ActiveTrajectory(event = event, targetPost = targetPost)
                }

                // Create linked forward outcome if entry price is valid
                if (price != null) {
                    val outcomeId = "out-$eventId"
                    val expiresAtMs = obsTs + rule.trackOutcomeMinutes.coerceAtLeast(1) * 60_000L
                    val missing = LinkedHashSet(snapshot.missingFields)
                    val outcome = TrackedOutcome(
                        outcomeId = outcomeId,
                        eventId = eventId,
                        ruleId = rule.id,
                        ruleRevision = rule.revision,
                        ruleName = rule.name,
                        direction = rule.direction,
                        symbol = sym,
                        timeframe = tfEnum,
                        status = OutcomeStatus.PENDING,
                        triggeredAtMs = obsTs,
                        expiresAtMs = expiresAtMs,
                        entryPrice = price,
                        currentPrice = price,
                        rawReturnPct = 0.0,
                        directionalReturnPct = if (rule.direction == RuleDirection.NEUTRAL) null else 0.0,
                        mfePct = 0.0,
                        maePct = 0.0,
                        mfeAtMs = obsTs,
                        maeAtMs = obsTs,
                        minutesToMfe = 0.0,
                        minutesToMae = 0.0,
                        missingFields = missing.toList()
                    )
                    activeOutcomes[outcomeId] = ActiveOutcome(
                        outcome = outcome,
                        minPrice = price,
                        maxPrice = price,
                        mfeAtMs = obsTs,
                        maeAtMs = obsTs,
                        missing = missing
                    )
                    updatedOutcomes.add(outcome)
                }

                val cd = maxOf(rule.cooldownScans, 0)
                if (cd > 0) cooldownRemaining[ruleKey] = cd
                newlyTriggered++
            }
        }

        // 4. Append current observation to rolling pre-trigger buffer (bounded by maxRamBufferPoints)
        val lastBufTs = priorBuffer.lastOrNull()?.timestampMs ?: 0L
        if (obsTs > lastBufTs) {
            val bufPt = snapshotToPoint(snapshot, stepOffset = -1, role = TrajectoryRole.PRE, tsMs = obsTs, price = price)
            val maxBuf = config.maxRamBufferPoints.coerceAtLeast(config.preTriggerPoints).coerceAtLeast(1)
            while (priorBuffer.size >= maxBuf) priorBuffer.removeFirst()
            priorBuffer.addLast(bufPt)
        }

        return RecorderStepResult(
            updatedEvents = updatedEvents,
            updatedOutcomes = updatedOutcomes,
            newlyTriggeredCount = newlyTriggered,
            cooldownSuppressedCount = suppressed
        )
    }

    /** Marks any in-flight `COLLECTING` trajectories and `PENDING` outcomes as `INTERRUPTED`. */
    @Synchronized
    fun markActiveSessionsInterrupted(): RecorderStepResult {
        val events = activeTrajectories.values.map { s ->
            s.event.copy(recordingStatus = RecordingStatus.INTERRUPTED)
        }
        val outcomes = activeOutcomes.values.map { o ->
            o.outcome.copy(status = OutcomeStatus.INTERRUPTED)
        }
        activeTrajectories.clear()
        activeOutcomes.clear()
        return RecorderStepResult(updatedEvents = events, updatedOutcomes = outcomes)
    }

    private fun snapshotToPoint(
        s: TelemetrySnapshot,
        stepOffset: Int,
        role: TrajectoryRole,
        tsMs: Long,
        price: Double?
    ): TrajectoryPoint = TrajectoryPoint(
        stepOffset = stepOffset,
        role = role,
        timestampMs = tsMs,
        barOpenTimeMs = s.barOpenTimeMs,
        isClosed = s.barCloseTimeMs > 0L,
        price = price,
        provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
        availability = s.availability,
        numericValues = s.numericValues,
        enumValues = s.enumValues,
        booleanValues = s.booleanValues,
        missingFields = s.missingFields
    )
}

/**
 * Pure-Kotlin startup recovery helper converting leftover in-flight `COLLECTING` trajectories
 * from a prior process kill into `INTERRUPTED`, preserving all genuine recorded `PRE`/`TRIGGER`
 * points without fabricating missing `POST` bars.
 *
 * `PENDING` outcomes intentionally stay `PENDING` so forward return / MFE / MAE tracking
 * resumes cleanly across restarts.
 */
object StartupRecoveryHelper {
    fun recoverInterruptedEvents(events: List<RecordedObservationEvent>): List<RecordedObservationEvent> =
        events.filter { it.recordingStatus == RecordingStatus.COLLECTING }
            .map { it.copy(recordingStatus = RecordingStatus.INTERRUPTED) }

    fun recoverInterruptedOutcomes(outcomes: List<TrackedOutcome>): List<TrackedOutcome> =
        emptyList()
}

