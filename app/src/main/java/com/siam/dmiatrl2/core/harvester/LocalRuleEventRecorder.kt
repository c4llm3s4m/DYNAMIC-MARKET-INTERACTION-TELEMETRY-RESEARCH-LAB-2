package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.CandleWindowMerger
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.OhlcvCandle
import com.siam.dmiatrl2.core.rules.RecordEventAction
import com.siam.dmiatrl2.core.rules.ResearchRuleEvaluator
import com.siam.dmiatrl2.core.rules.ResearchRuleRecord
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.rules.SnapshotLookbackBuffer
import com.siam.dmiatrl2.core.rules.TagEventAction
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import java.util.Locale

data class RecorderStepResult(
    val updatedEvents: List<RecordedObservationEvent> = emptyList(),
    val updatedOutcomes: List<TrackedOutcome> = emptyList(),
    val newlyTriggeredCount: Int = 0,
    val cooldownSuppressedCount: Int = 0,
    val conflictsSkippedCount: Int = 0,
    val alreadyEvaluatedCount: Int = 0,
    val missingLookbackCount: Int = 0,
    val sessionCapSkippedCount: Int = 0
)

/**
 * Pure-Kotlin local rule event recorder & trajectory/outcome lifecycle manager.
 *
 * - Maintains bounded rolling pre-trigger buffers per `(symbol, timeframe)`.
 * - Uses `lastEvaluatedBarClose[symbol|tf]` strictly to ingest each closed bar once into
 *   [SnapshotLookbackBuffer] and decrement `cooldownRemaining`.
 * - Tracks rule evaluation separately via `lastRuleBarClose[symbol|tf|ruleId|rev]` so enabling
 *   or editing a rule evaluates the current closed bar immediately without waiting for the next
 *   candle close or duplicating triggers for the same revision.
 * - Enforces per-`(symbol, timeframe, ruleId)` `cooldownScans` and persists effective recording
 *   configuration (`targetPrePoints`, `targetPostPoints`, `samplingIntervalMs`, `outcomeHorizonMinutes`)
 *   on every newly created event so later default edits never alter existing trajectories.
 * - Enforces `samplingIntervalMs` when appending post-trigger points.
 * - Tracks forward outcomes with gap detection (`gapDetected`, `coverageNote`, `incompleteReason`)
 *   and safe startup rehydration for recoverable `PENDING` outcomes.
 */
class LocalRuleEventRecorder(
    @Volatile private var config: BoundedRecordingConfig = BoundedRecordingConfig()
) {
    private data class MarketKey(val symbol: String, val timeframe: String)
    private data class RuleKey(val symbol: String, val timeframe: String, val ruleId: String)
    private data class RuleRevisionKey(
        val symbol: String,
        val timeframe: String,
        val ruleId: String,
        val revision: Int
    )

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
    private val lookbackBuffer = SnapshotLookbackBuffer()
    private val lastEvaluatedBarClose = HashMap<MarketKey, Long>()
    private val lastRuleBarClose = object : LinkedHashMap<RuleRevisionKey, Long>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RuleRevisionKey, Long>?): Boolean =
            size > MAX_RULE_WATERMARKS
    }
    private val cooldownRemaining = HashMap<RuleKey, Int>()
    private val knownEventIds = HashSet<String>()
    private val activeTrajectories = LinkedHashMap<String, ActiveTrajectory>()
    private val activeOutcomes = LinkedHashMap<String, ActiveOutcome>()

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

    @Synchronized
    fun activeSessionCount(): Int = activeTrajectories.size

    @Synchronized
    fun activeOutcomeCount(): Int = activeOutcomes.size

    /** Exports persisted bar-close watermarks keyed `"SYMBOL|tf"`. */
    @Synchronized
    fun exportLastEvaluatedBarClose(): Map<String, Long> =
        lastEvaluatedBarClose.entries.associate { (k, v) -> "${k.symbol}|${k.timeframe}" to v }

    /** Exports persisted per-rule/revision bar-close watermarks keyed `"SYMBOL|tf|ruleId|rev"`. */
    @Synchronized
    fun exportLastRuleBarClose(): Map<String, Long> =
        lastRuleBarClose.entries.associate { (k, v) -> "${k.symbol}|${k.timeframe}|${k.ruleId}|${k.revision}" to v }

    /** Exports persisted cooldown counters keyed `"SYMBOL|tf|ruleId"`. */
    @Synchronized
    fun exportCooldownRemaining(): Map<String, Int> =
        cooldownRemaining.entries.associate { (k, v) -> "${k.symbol}|${k.timeframe}|${k.ruleId}" to v }

    /**
     * Hydrates the in-memory [SnapshotLookbackBuffer] from persisted chronological closed bars
     * on startup without touching watermarks, cooldowns, or triggering rules.
     */
    @Synchronized
    fun hydrateLookbackBuffer(snapshots: List<TelemetrySnapshot>): Int {
        val ordered = snapshots
            .filter { it.barCloseTimeMs > 0L }
            .sortedWith(compareBy<TelemetrySnapshot>({ it.barCloseTimeMs }, { it.capturedAtMs }))
        for (snap in ordered) {
            lookbackBuffer.recordAndWindow(snap)
        }
        return ordered.size
    }

    /** Returns the current hydrated lookback window size for `(symbol, timeframe)`. */
    @Synchronized
    fun lookbackWindowSize(symbol: String, timeframe: String): Int =
        lookbackBuffer.windowFor(symbol, timeframe).size

    /** Restores persisted watermarks, cooldowns, and known event IDs on app startup. */
    @Synchronized
    fun restoreState(
        barCloseByKey: Map<String, Long>,
        cooldownByKey: Map<String, Int>,
        existingEventIds: Collection<String>,
        ruleBarCloseByKey: Map<String, Long> = emptyMap()
    ) {
        for ((raw, ts) in barCloseByKey) {
            val parts = raw.split('|')
            if (parts.size == 2 && ts > 0L) {
                val key = MarketKey(parts[0].uppercase(Locale.US), parts[1].lowercase(Locale.US))
                val prev = lastEvaluatedBarClose[key] ?: 0L
                if (ts > prev) lastEvaluatedBarClose[key] = ts
            }
        }
        for ((raw, ts) in ruleBarCloseByKey) {
            if (ts <= 0L) continue
            val parts = raw.split('|')
            if (parts.size >= 4) {
                val rev = parts.last().toIntOrNull() ?: continue
                val ruleId = parts.subList(2, parts.size - 1).joinToString("|")
                if (ruleId.isEmpty()) continue
                val key = RuleRevisionKey(parts[0].uppercase(Locale.US), parts[1].lowercase(Locale.US), ruleId, rev)
                val prev = lastRuleBarClose[key] ?: 0L
                if (ts > prev) lastRuleBarClose[key] = ts
            }
        }
        for ((raw, rem) in cooldownByKey) {
            val parts = raw.split('|')
            if (parts.size == 3 && rem > 0) {
                cooldownRemaining[RuleKey(parts[0].uppercase(Locale.US), parts[1].lowercase(Locale.US), parts[2])] = rem
            }
        }
        knownEventIds.addAll(existingEventIds)
    }

    /**
     * Rehydrates `PENDING` outcomes after process restart:
     * - Irrecoverable outcomes (missing valid entry price, trigger time, horizon, eventId, or symbol)
     *   transition to [OutcomeStatus.INCOMPLETE] with an explicit `incompleteReason`.
     * - Recoverable outcomes past horizon (`nowMs >= expiresAtMs`) stay `PENDING` awaiting the next
     *   genuine observation with `gapDetected = true` and explicit unobserved-horizon note.
     * - Recoverable outcomes before horizon rehydrate into `activeOutcomes`, marking `gapDetected = true`
     *   if elapsed downtime exceeded 1.5× the timeframe duration.
     *
     * Returns only the outcome rows whose persisted metadata changed (for SQLite upsert).
     */
    @Synchronized
    fun restorePendingOutcomes(
        outcomes: List<TrackedOutcome>,
        nowMs: Long = System.currentTimeMillis()
    ): List<TrackedOutcome> {
        val changed = ArrayList<TrackedOutcome>()
        for (raw in outcomes) {
            if (raw.status != OutcomeStatus.PENDING) continue
            val invalidReason = validateOutcomeRecoverability(raw)
            if (invalidReason != null) {
                changed.add(
                    raw.copy(
                        status = OutcomeStatus.INCOMPLETE,
                        incompleteReason = invalidReason,
                        gapDetected = true,
                        coverageNote = "Marked incomplete on startup: $invalidReason"
                    )
                )
                continue
            }

            val lastSeen = raw.lastObservedAtMs ?: raw.triggeredAtMs
            val gapThresholdMs = (raw.timeframe.durationMs * 3L) / 2L
            val afterHorizon = nowMs >= raw.expiresAtMs
            val hasDowntimeGap = (nowMs - lastSeen) > gapThresholdMs

            val updated = when {
                afterHorizon -> raw.copy(
                    gapDetected = true,
                    coverageNote = "Restarted after horizon — intermediate MFE/MAE unobserved; awaiting genuine exit observation."
                )
                hasDowntimeGap -> raw.copy(
                    gapDetected = true,
                    coverageNote = "Resumed after restart — gap during downtime; MFE/MAE may miss intermediate extremes."
                )
                else -> raw
            }

            val minObserved = listOfNotNull(updated.entryPrice, updated.currentPrice).minOrNull() ?: updated.entryPrice
            val maxObserved = listOfNotNull(updated.entryPrice, updated.currentPrice).maxOrNull() ?: updated.entryPrice
            activeOutcomes[updated.outcomeId] = ActiveOutcome(
                outcome = updated,
                minPrice = minObserved,
                maxPrice = maxObserved,
                mfeAtMs = updated.mfeAtMs ?: updated.triggeredAtMs,
                maeAtMs = updated.maeAtMs ?: updated.triggeredAtMs,
                missing = LinkedHashSet(updated.missingFields)
            )
            if (updated != raw) changed.add(updated)
        }
        return changed
    }

    private fun validateOutcomeRecoverability(o: TrackedOutcome): String? = when {
        o.eventId.isBlank() -> "Missing eventId"
        o.symbol.isBlank() -> "Missing symbol"
        !o.entryPrice.isFinite() || o.entryPrice <= 0.0 -> "Missing valid entryPrice"
        o.triggeredAtMs <= 0L -> "Missing valid triggeredAtMs"
        o.expiresAtMs <= o.triggeredAtMs -> "Invalid horizon (expiresAtMs <= triggeredAtMs)"
        else -> null
    }

    @Synchronized
    fun onSnapshot(
        snapshot: TelemetrySnapshot,
        enabledRules: List<ResearchRuleRecord>,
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
        var conflictsSkipped = 0
        var alreadyEvaluated = 0
        var missingLookback = 0
        var sessionCapSkipped = 0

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
            if (obsTs <= ao.outcome.triggeredAtMs) continue

            val prevSeen = ao.outcome.lastObservedAtMs ?: ao.outcome.triggeredAtMs
            val gapThresholdMs = tfEnum.durationMs * 2L
            val hitGap = obsTs - prevSeen > gapThresholdMs
            val nextGap = ao.outcome.gapDetected || hitGap
            val nextNote = when {
                ao.outcome.coverageNote != null -> ao.outcome.coverageNote
                hitGap -> "Observation gap detected between samples; MFE/MAE may miss intermediate extremes."
                else -> null
            }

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
                missingFields = ao.missing.toList(),
                gapDetected = nextGap,
                coverageNote = nextNote,
                lastObservedAtMs = obsTs
            )
            updatedOutcomes.add(ao.outcome)
            if (resolved) resolvedOutcomeIds.add(oId)
        }
        for (id in resolvedOutcomeIds) activeOutcomes.remove(id)

        // 3. Ingest closed bar once into lookback buffer & decrement cooldowns per closed (symbol, tf) bar,
        //    then evaluate each enabled rule revision against its own per-rule/revision watermark.
        val priorBuffer = preBuffers.getOrPut(marketKey) { ArrayDeque() }
        val effectiveCfg = config
        if (snapshot.barCloseTimeMs > 0L) {
            val historyWindow = if (isNewClosedBar) {
                lastEvaluatedBarClose[marketKey] = snapshot.barCloseTimeMs
                val cdIter = cooldownRemaining.entries.iterator()
                while (cdIter.hasNext()) {
                    val entry = cdIter.next()
                    if (entry.key.symbol == sym && entry.key.timeframe == tfNorm) {
                        val nextVal = entry.value - 1
                        if (nextVal <= 0) cdIter.remove() else entry.setValue(nextVal)
                    }
                }
                lookbackBuffer.recordAndWindow(snapshot)
            } else {
                lookbackBuffer.windowFor(sym, tfNorm).ifEmpty { listOf(snapshot) }
            }

            val maxSessions = effectiveCfg.maxConcurrentSessions.coerceAtLeast(1)
            for (record in enabledRules) {
                val rule = record.rule
                if (!rule.enabled) continue
                val tfScope = record.timeframeScope
                if (tfScope != null && !tfScope.apiValue.equals(tfNorm, ignoreCase = true)) {
                    continue
                }
                val symScope = record.symbolScope?.trim()
                if (!symScope.isNullOrEmpty() && !symScope.equals(sym, ignoreCase = true)) {
                    continue
                }

                val ruleRevKey = RuleRevisionKey(sym, tfNorm, record.id, record.revision)
                if (snapshot.barCloseTimeMs <= (lastRuleBarClose[ruleRevKey] ?: 0L)) {
                    alreadyEvaluated++
                    continue
                }

                val eval = ResearchRuleEvaluator.evaluate(record, historyWindow)
                if (!eval.matched) {
                    lastRuleBarClose[ruleRevKey] = snapshot.barCloseTimeMs
                    if (eval.missingFields.isNotEmpty()) {
                        missingLookback++
                    }
                    continue
                }

                val eventId = "local-${record.id}-r${record.revision}-${sym}-${tfNorm}-$obsTs"
                val legacyEventId = "local-${record.id}-${sym}-${tfNorm}-$obsTs"
                if (eventId in knownEventIds || (record.revision == 1 && legacyEventId in knownEventIds)) {
                    lastRuleBarClose[ruleRevKey] = snapshot.barCloseTimeMs
                    conflictsSkipped++
                    continue
                }

                val ruleKey = RuleKey(sym, tfNorm, record.id)
                val remaining = cooldownRemaining[ruleKey] ?: 0
                if (remaining > 0) {
                    lastRuleBarClose[ruleRevKey] = snapshot.barCloseTimeMs
                    suppressed++
                    continue
                }
                if (activeTrajectories.size >= maxSessions) {
                    sessionCapSkipped++
                    continue
                }
                lastRuleBarClose[ruleRevKey] = snapshot.barCloseTimeMs

                // Honor RecordEventAction / TagEventAction parameters bounded by BoundedRecordingConfig
                val recordAction = rule.actions.filterIsInstance<RecordEventAction>().firstOrNull()
                val tagAction = rule.actions.filterIsInstance<TagEventAction>().firstOrNull()
                val maxPre = effectiveCfg.maxRamBufferPoints.coerceAtLeast(0)
                val targetPre = (recordAction?.preTriggerScans ?: effectiveCfg.preTriggerPoints)
                    .coerceIn(0, maxPre)
                val targetPost = (recordAction?.postTriggerScans ?: tagAction?.postTriggerScans ?: effectiveCfg.postTriggerPoints)
                    .coerceIn(0, 30)
                val horizonMins = tagAction?.trackOutcomeMinutes?.takeIf { it > 0 } ?: 60

                val preSlice = priorBuffer.toList().takeLast(targetPre)
                val livePrePoints = preSlice.mapIndexed { idx, oldPt ->
                    oldPt.copy(
                        stepOffset = -(preSlice.size - idx),
                        role = TrajectoryRole.PRE
                    )
                }
                val fallbackPreSnapshots = if (livePrePoints.size < targetPre) {
                    historyWindow.filter { it.barCloseTimeMs in 1 until obsTs }
                } else {
                    emptyList()
                }
                val triggerPt = snapshotToPoint(
                    s = snapshot,
                    stepOffset = 0,
                    role = TrajectoryRole.TRIGGER,
                    tsMs = obsTs,
                    price = price
                )
                val initialStatus = if (targetPost == 0) RecordingStatus.COMPLETE else RecordingStatus.COLLECTING
                val matchPct = if (eval.evaluatedConditions > 0) {
                    (eval.matchedConditions * 100.0) / eval.evaluatedConditions
                } else null
                val rawEvent = RecordedObservationEvent(
                    eventId = eventId,
                    ruleId = record.id,
                    ruleRevision = record.revision,
                    ruleName = record.name,
                    direction = record.direction,
                    symbol = sym,
                    timeframe = tfEnum,
                    triggerTimestampMs = obsTs,
                    capturedAtMs = nowMs,
                    provenance = ObservationProvenance.DMIATRL2_LOCAL_ENGINE,
                    availability = if (snapshot.missingFields.isEmpty()) TelemetryAvailability.AVAILABLE else TelemetryAvailability.PARTIAL,
                    recordingStatus = initialStatus,
                    targetPrePoints = targetPre,
                    targetPostPoints = targetPost,
                    samplingIntervalMs = effectiveCfg.samplingIntervalMs,
                    outcomeHorizonMinutes = horizonMins,
                    points = livePrePoints + triggerPt,
                    missingFields = snapshot.missingFields,
                    matchMode = "EXACT",
                    matchPct = matchPct,
                    matchedConditions = eval.passedConditions,
                    failedConditions = eval.failedConditions,
                    missingConditionFields = eval.missingFields
                )
                val event = if (fallbackPreSnapshots.isNotEmpty()) {
                    TrajectoryBackfillHelper.backfillPrePoints(rawEvent, fallbackPreSnapshots)
                } else {
                    rawEvent
                }
                knownEventIds.add(eventId)
                updatedEvents.add(event)
                if (initialStatus == RecordingStatus.COLLECTING) {
                    activeTrajectories[eventId] = ActiveTrajectory(event = event, targetPost = targetPost)
                }

                if (price != null) {
                    val outcomeId = "out-$eventId"
                    val expiresAtMs = obsTs + horizonMins * 60_000L
                    val missing = LinkedHashSet(snapshot.missingFields)
                    val outcome = TrackedOutcome(
                        outcomeId = outcomeId,
                        eventId = eventId,
                        ruleId = record.id,
                        ruleRevision = record.revision,
                        ruleName = record.name,
                        direction = record.direction,
                        symbol = sym,
                        timeframe = tfEnum,
                        status = OutcomeStatus.PENDING,
                        triggeredAtMs = obsTs,
                        expiresAtMs = expiresAtMs,
                        entryPrice = price,
                        currentPrice = price,
                        rawReturnPct = 0.0,
                        directionalReturnPct = if (record.direction == RuleDirection.NEUTRAL) null else 0.0,
                        mfePct = 0.0,
                        maePct = 0.0,
                        mfeAtMs = obsTs,
                        maeAtMs = obsTs,
                        minutesToMfe = 0.0,
                        minutesToMae = 0.0,
                        missingFields = missing.toList(),
                        lastObservedAtMs = obsTs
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

        // 4. Append current observation to rolling pre-trigger buffer
        val lastBufTs = priorBuffer.lastOrNull()?.timestampMs ?: 0L
        if (obsTs > lastBufTs) {
            val bufPt = snapshotToPoint(snapshot, stepOffset = -1, role = TrajectoryRole.PRE, tsMs = obsTs, price = price)
            val maxBuf = effectiveCfg.maxRamBufferPoints.coerceAtLeast(effectiveCfg.preTriggerPoints).coerceAtLeast(1)
            while (priorBuffer.size >= maxBuf) priorBuffer.removeFirst()
            priorBuffer.addLast(bufPt)
        }

        return RecorderStepResult(
            updatedEvents = updatedEvents,
            updatedOutcomes = updatedOutcomes,
            newlyTriggeredCount = newlyTriggered,
            cooldownSuppressedCount = suppressed,
            conflictsSkippedCount = conflictsSkipped,
            alreadyEvaluatedCount = alreadyEvaluated,
            missingLookbackCount = missingLookback,
            sessionCapSkippedCount = sessionCapSkipped
        )
    }

    /** Removes an outcome from active in-memory tracking after external catch-up resolution. */
    @Synchronized
    fun markOutcomeResolved(outcomeId: String) {
        activeOutcomes.remove(outcomeId)
    }

    /** Marks any in-flight `COLLECTING` trajectories as `INTERRUPTED` (leaves `PENDING` outcomes resumable). */
    @Synchronized
    fun markActiveSessionsInterrupted(): RecorderStepResult {
        val events = activeTrajectories.values.map { s ->
            s.event.copy(recordingStatus = RecordingStatus.INTERRUPTED)
        }
        activeTrajectories.clear()
        return RecorderStepResult(updatedEvents = events)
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
        provenance = s.provenance,
        availability = s.availability,
        numericValues = s.numericValues,
        enumValues = s.enumValues,
        booleanValues = s.booleanValues,
        missingFields = s.missingFields
    )

    /** Keeps an active in-memory trajectory's PRE points in sync after SQLite PRE backfill. */
    @Synchronized
    fun replaceActiveEventPoints(updated: RecordedObservationEvent) {
        activeTrajectories[updated.eventId]?.let { session ->
            session.event = session.event.copy(
                points = updated.points,
                missingFields = updated.missingFields
            )
        }
    }

    companion object {
        const val MAX_RULE_WATERMARKS = 25_000
    }
}

/**
 * Pure-Kotlin PRE (`t-N..t-1`) and POST (`t+1..t+N`) trajectory backfill helper.
 *
 * Guarantees:
 * - Strictly preserves existing live-captured points verbatim.
 * - Strictly enforces `barCloseTimeMs < t0` for PRE and `barCloseTimeMs > t0` for POST
 *   (zero future leakage into PRE, zero duplicate bars).
 * - Preserves each candidate snapshot's exact [ObservationProvenance] (e.g.,
 *   `DMIATRL2_HISTORICAL_RECONSTRUCTED` vs `DMIATRL2_LOCAL_ENGINE` vs `SCANNER_IMPORTED_ARCHIVE`).
 */
object TrajectoryBackfillHelper {

    fun backfillPrePoints(
        event: RecordedObservationEvent,
        priorSnapshots: List<TelemetrySnapshot>
    ): RecordedObservationEvent {
        val targetPre = event.targetPrePoints.coerceAtLeast(0)
        if (targetPre == 0 || priorSnapshots.isEmpty()) return event
        val t0 = event.triggerTimestampMs
        if (t0 <= 0L) return event

        val existingPre = event.points.filter { it.role == TrajectoryRole.PRE }.sortedBy { it.timestampMs }
        if (existingPre.size >= targetPre) return event

        val triggerAndPost = event.points.filter { it.role != TrajectoryRole.PRE }
        val existingTs = existingPre.mapTo(HashSet()) { it.timestampMs }

        val needed = targetPre - existingPre.size
        val candidates = priorSnapshots
            .asSequence()
            .filter { snap ->
                snap.symbol.equals(event.symbol, ignoreCase = true) &&
                    snap.timeframe.equals(event.timeframe.apiValue, ignoreCase = true) &&
                    snap.barCloseTimeMs in 1 until t0 &&
                    snap.barCloseTimeMs !in existingTs
            }
            .sortedByDescending { it.barCloseTimeMs }
            .distinctBy { it.barCloseTimeMs }
            .take(needed)
            .map { snap -> snapshotToBackfillPoint(snap, role = TrajectoryRole.PRE) }
            .toList()

        if (candidates.isEmpty()) return event

        val mergedPre = (existingPre + candidates)
            .sortedBy { it.timestampMs }
            .takeLast(targetPre)
            .mapIndexed { idx, pt -> pt.copy(stepOffset = -(minOf(existingPre.size + candidates.size, targetPre) - idx), role = TrajectoryRole.PRE) }

        val allPoints = (mergedPre + triggerAndPost).sortedBy { it.stepOffset }
        val mergedMissing = (event.missingFields + candidates.flatMap { it.missingFields }).distinct()
        return event.copy(points = allPoints, missingFields = mergedMissing)
    }

    fun backfillPostPoints(
        event: RecordedObservationEvent,
        postSnapshots: List<TelemetrySnapshot>,
        nowMs: Long = System.currentTimeMillis()
    ): RecordedObservationEvent {
        val targetPost = event.targetPostPoints.coerceAtLeast(0)
        if (targetPost == 0 || postSnapshots.isEmpty()) return event
        val t0 = event.triggerTimestampMs
        if (t0 <= 0L) return event

        val preAndTrigger = event.points.filter { it.role != TrajectoryRole.POST }
        val existingPost = event.points.filter { it.role == TrajectoryRole.POST }.sortedBy { it.timestampMs }
        if (existingPost.size >= targetPost) return event

        val closedCutoffMs = nowMs - CandleWindowMerger.CLOSE_SAFETY_BUFFER_MS
        val existingTs = existingPost.mapTo(HashSet()) { it.timestampMs }
        val needed = targetPost - existingPost.size

        val candidates = postSnapshots
            .asSequence()
            .filter { snap ->
                snap.symbol.equals(event.symbol, ignoreCase = true) &&
                    snap.timeframe.equals(event.timeframe.apiValue, ignoreCase = true) &&
                    snap.barCloseTimeMs > t0 &&
                    snap.barCloseTimeMs <= closedCutoffMs &&
                    snap.barCloseTimeMs !in existingTs
            }
            .sortedBy { it.barCloseTimeMs }
            .distinctBy { it.barCloseTimeMs }
            .take(needed)
            .map { snap -> snapshotToBackfillPoint(snap, role = TrajectoryRole.POST) }
            .toList()

        if (candidates.isEmpty()) return event

        val mergedPost = (existingPost + candidates)
            .sortedBy { it.timestampMs }
            .take(targetPost)
            .mapIndexed { idx, pt -> pt.copy(stepOffset = idx + 1, role = TrajectoryRole.POST) }

        val allPoints = (preAndTrigger + mergedPost).sortedBy { it.stepOffset }
        val mergedMissing = (event.missingFields + candidates.flatMap { it.missingFields }).distinct()
        return event.copy(points = allPoints, missingFields = mergedMissing)
    }

    /** Returns `true` when any trajectory point came from historical reconstruction or a different provenance than live capture. */
    fun hasBackfilledPoints(event: RecordedObservationEvent): Boolean =
        event.points.any { it.provenance == ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED }

    private fun snapshotToBackfillPoint(
        s: TelemetrySnapshot,
        role: TrajectoryRole
    ): TrajectoryPoint {
        val price = s.numericValues["LIVE_PRICE"]?.takeIf { it.isFinite() && it > 0.0 }
        return TrajectoryPoint(
            stepOffset = if (role == TrajectoryRole.PRE) -1 else 1,
            role = role,
            timestampMs = s.barCloseTimeMs,
            barOpenTimeMs = s.barOpenTimeMs,
            isClosed = true,
            price = price,
            provenance = s.provenance,
            availability = s.availability,
            numericValues = s.numericValues,
            enumValues = s.enumValues,
            booleanValues = s.booleanValues,
            missingFields = s.missingFields
        )
    }
}

/**
 * Pure-Kotlin startup recovery helper converting leftover in-flight `COLLECTING` trajectories
 * from a prior process kill into `INTERRUPTED`, preserving all genuine recorded `PRE`/`TRIGGER`
 * points without fabricating missing `POST` bars.
 *
 * `PENDING` outcomes remain `PENDING` until [LocalRuleEventRecorder.restorePendingOutcomes]
 * rehydrates recoverable rows and marks irrecoverable rows [OutcomeStatus.INCOMPLETE].
 */
object StartupRecoveryHelper {
    fun recoverInterruptedEvents(events: List<RecordedObservationEvent>): List<RecordedObservationEvent> =
        events.filter { it.recordingStatus == RecordingStatus.COLLECTING }
            .map { it.copy(recordingStatus = RecordingStatus.INTERRUPTED) }

    @Suppress("UNUSED_PARAMETER")
    fun recoverInterruptedOutcomes(outcomes: List<TrackedOutcome>): List<TrackedOutcome> =
        emptyList()
}

/**
 * Resolves overdue `PENDING` outcomes (`expiresAtMs <= nowMs`) using the earliest authentic
 * **closed** candle at or after `expiresAtMs`, while preserving honest gap metadata and never
 * fabricating intermediate MFE/MAE values.
 */
object OverdueOutcomeResolver {
    const val MISSING_INTERMEDIATE_MFE_MAE = "INTERMEDIATE_MFE_MAE"

    fun resolveIfOverdue(
        outcome: TrackedOutcome,
        candles: List<OhlcvCandle>,
        nowMs: Long = System.currentTimeMillis()
    ): TrackedOutcome? {
        if (outcome.status != OutcomeStatus.PENDING) return null
        if (outcome.triggeredAtMs <= 0L || outcome.expiresAtMs <= outcome.triggeredAtMs) return null
        if (nowMs < outcome.expiresAtMs) return null
        if (!outcome.entryPrice.isFinite() || outcome.entryPrice <= 0.0) return null

        val closedCutoffMs = nowMs - CandleWindowMerger.CLOSE_SAFETY_BUFFER_MS
        val exitCandle = candles
            .asSequence()
            .filter {
                it.close.isFinite() && it.close > 0.0 &&
                    (it.isClosed || it.closeTimeMs <= closedCutoffMs) &&
                    it.closeTimeMs >= outcome.expiresAtMs
            }
            .minByOrNull { it.closeTimeMs }
            ?: return null

        val metrics = OutcomeCalculator.compute(
            entryPrice = outcome.entryPrice,
            currentOrExitPrice = exitCandle.close,
            minObservedPrice = null,
            maxObservedPrice = null,
            direction = outcome.direction
        ) ?: return null

        val missing = (outcome.missingFields + MISSING_INTERMEDIATE_MFE_MAE).distinct()
        return outcome.copy(
            status = OutcomeStatus.RESOLVED,
            resolvedAtMs = exitCandle.closeTimeMs,
            currentPrice = exitCandle.close,
            exitPrice = exitCandle.close,
            rawReturnPct = metrics.rawReturnPct,
            directionalReturnPct = metrics.directionalReturnPct,
            mfePct = null,
            maePct = null,
            mfeAtMs = null,
            maeAtMs = null,
            minutesToMfe = null,
            minutesToMae = null,
            missingFields = missing,
            gapDetected = true,
            coverageNote = "Resolved via overdue catch-up (closed ${outcome.timeframe.apiValue} bar) — intermediate MFE/MAE unobserved.",
            lastObservedAtMs = exitCandle.closeTimeMs
        )
    }
}
