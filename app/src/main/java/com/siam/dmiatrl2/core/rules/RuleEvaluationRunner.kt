package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot

enum class EvaluationSource(val label: String) {
    LIVE_SNAPSHOTS("Local Engine Snapshots"),
    PERSISTED_HARVEST("Persisted ML Harvest")
}

data class RuleEvaluationMatch(
    val snapshot: TelemetrySnapshot,
    val evaluatedConditions: Int,
    val matchedConditions: Int,
    val missingFields: List<String>
)

data class RuleEvaluationRunReport(
    val ruleId: String,
    val ruleName: String,
    val ruleRevision: Int,
    val ruleDirection: RuleDirection,
    val source: EvaluationSource,
    val evaluatedAtMs: Long,
    val totalRowsScanned: Int,
    val matches: List<RuleEvaluationMatch>,
    val skippedDueToMissingFields: Int,
    val suppressedByCooldown: Int,
    val matchesBySymbol: Map<String, Int>,
    val matchesByTimeframe: Map<String, Int>,
    val missingFieldCounts: Map<String, Int>
)

/**
 * Pure-Kotlin on-demand rule evaluation / replay runner wrapping [ResearchRuleEvaluator].
 *
 * Semantics:
 * - Evaluates the exact canonical [ResearchRule] regardless of authoring path (JSON / Visual / Method 3).
 * - Temporarily treats the evaluated copy as active ONLY for this read-only replay pass
 *   (so disabled drafts can be tested without mutating or enabling the persisted rule!).
 * - Missing required condition fields NEVER coerce to `0.0` and are counted honestly.
 * - Enforces `cooldownScans` chronologically per `(symbol, timeframe)` series.
 */
object RuleEvaluationRunner {

    fun evaluateSnapshots(
        rule: ResearchRule,
        snapshots: List<TelemetrySnapshot>,
        source: EvaluationSource,
        evaluatedAtMs: Long = System.currentTimeMillis(),
        approxTolerancePct: Double = 0.05
    ): RuleEvaluationRunReport {
        // Replay evaluates the rule even if saved DISABLED, without modifying the stored rule.
        val replayRule = rule.copy(enabled = true)

        val scoped = snapshots.filter { snap ->
            val symOk = replayRule.symbolScope.isNullOrBlank() ||
                snap.symbol.equals(replayRule.symbolScope, ignoreCase = true)
            val tfOk = replayRule.timeframeScope == null ||
                snap.timeframe.equals(replayRule.timeframeScope.apiValue, ignoreCase = true)
            symOk && tfOk
        }

        // Chronological grouping per (symbol, timeframe) for honest cooldownScans tracking.
        val bySeries = scoped.groupBy { "${it.symbol.uppercase()}|${it.timeframe.lowercase()}" }

        val acceptedMatches = ArrayList<RuleEvaluationMatch>()
        var skippedMissing = 0
        var suppressedCooldown = 0
        val missingCounts = LinkedHashMap<String, Int>()

        val cooldown = replayRule.cooldownScans.coerceAtLeast(0)

        for ((_, seriesRows) in bySeries) {
            val ordered = seriesRows.sortedWith(
                compareBy<TelemetrySnapshot>({ it.barCloseTimeMs }, { it.capturedAtMs })
            )
            var lastMatchScanIdx: Int? = null

            ordered.forEachIndexed { idx, snap ->
                val res = ResearchRuleEvaluator.evaluate(replayRule, snap, approxTolerancePct)
                for (mf in res.missingFields) {
                    missingCounts[mf] = (missingCounts[mf] ?: 0) + 1
                }
                when {
                    res.matched -> {
                        val prev = lastMatchScanIdx
                        val inCooldown = prev != null && cooldown > 0 && (idx - prev) <= cooldown
                        if (inCooldown) {
                            suppressedCooldown++
                        } else {
                            lastMatchScanIdx = idx
                            acceptedMatches.add(
                                RuleEvaluationMatch(
                                    snapshot = snap,
                                    evaluatedConditions = res.evaluatedConditions,
                                    matchedConditions = res.matchedConditions,
                                    missingFields = res.missingFields
                                )
                            )
                        }
                    }
                    res.missingFields.isNotEmpty() -> {
                        skippedMissing++
                    }
                }
            }
        }

        val sortedMatches = acceptedMatches.sortedByDescending { it.snapshot.barCloseTimeMs.takeIf { ts -> ts > 0L } ?: it.snapshot.capturedAtMs }
        val bySymbol = sortedMatches.groupingBy { it.snapshot.symbol }.eachCount()
            .entries.sortedByDescending { it.value }
            .associate { it.key to it.value }
        val byTf = sortedMatches.groupingBy { it.snapshot.timeframe }.eachCount()
            .entries.sortedByDescending { it.value }
            .associate { it.key to it.value }

        return RuleEvaluationRunReport(
            ruleId = rule.id,
            ruleName = rule.name,
            ruleRevision = rule.revision,
            ruleDirection = rule.direction,
            source = source,
            evaluatedAtMs = evaluatedAtMs,
            totalRowsScanned = scoped.size,
            matches = sortedMatches,
            skippedDueToMissingFields = skippedMissing,
            suppressedByCooldown = suppressedCooldown,
            matchesBySymbol = bySymbol,
            matchesByTimeframe = byTf,
            missingFieldCounts = missingCounts.entries.sortedByDescending { it.value }.associate { it.key to it.value }
        )
    }
}
