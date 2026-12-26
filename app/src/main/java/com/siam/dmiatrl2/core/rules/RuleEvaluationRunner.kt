package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import java.util.Locale

enum class EvaluationSource(val label: String) {
    LIVE_SNAPSHOTS("Local Engine Snapshots"),
    PERSISTED_HARVEST("Persisted ML Harvest")
}

data class RuleEvaluationMatch(
    val snapshot: TelemetrySnapshot,
    val evaluatedConditions: Int,
    val matchedConditions: Int,
    val missingFields: List<String>,
    val matchMode: RuleMatchMode = RuleMatchMode.EXACT,
    val matchPct: Double = 100.0,
    val passedConditions: List<String> = emptyList(),
    val failedConditions: List<String> = emptyList()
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
    val missingFieldCounts: Map<String, Int>,
    val symbolsScanned: Int = 0,
    val symbolsMatched: Int = 0,
    val symbolsSkippedMissing: Int = 0,
    val symbolScopeLabel: String = "All Symbols",
    val matchMode: RuleMatchMode = RuleMatchMode.EXACT,
    val minMatchPct: Int = ResearchRule.DEFAULT_MIN_MATCH_PCT
)

/**
 * Pure-Kotlin on-demand rule evaluation / replay runner wrapping [ResearchRuleEvaluator].
 *
 * Semantics:
 * - Evaluates the exact canonical [ResearchRule] regardless of authoring path (JSON / Visual / Method 3).
 * - Rules with empty/null `symbolScope` evaluate across the FULL active universe (no source-symbol restriction).
 * - Respects explicit `matchMode` (`EXACT` vs opt-in `SIMILARITY >= minMatchPct%`).
 * - Temporarily treats the evaluated copy as active ONLY for this read-only replay pass
 *   (so disabled drafts can be tested without mutating or enabling the persisted rule!).
 * - Missing required condition fields NEVER coerce to `0.0` and ALWAYS stay in the denominator.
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
        val scopeLabel = replayRule.symbolScope?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            ?: "All Symbols"

        val scoped = snapshots.filter { snap ->
            val symOk = replayRule.symbolScope.isNullOrBlank() ||
                snap.symbol.equals(replayRule.symbolScope, ignoreCase = true)
            val tfOk = replayRule.timeframeScope == null ||
                snap.timeframe.equals(replayRule.timeframeScope.apiValue, ignoreCase = true)
            symOk && tfOk
        }

        val scannedSymbolsSet = scoped.mapTo(LinkedHashSet()) { it.symbol.uppercase(Locale.US) }
        val symbolsWithMissingSet = LinkedHashSet<String>()

        // Chronological grouping per (symbol, timeframe) for honest cooldownScans tracking.
        val bySeries = scoped.groupBy { "${it.symbol.uppercase(Locale.US)}|${it.timeframe.lowercase(Locale.US)}" }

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
                                    missingFields = res.missingFields,
                                    matchMode = res.matchMode,
                                    matchPct = res.matchPct,
                                    passedConditions = res.passedConditions,
                                    failedConditions = res.failedConditions
                                )
                            )
                        }
                    }
                    res.missingFields.isNotEmpty() -> {
                        skippedMissing++
                        symbolsWithMissingSet.add(snap.symbol.uppercase(Locale.US))
                    }
                }
            }
        }

        val sortedMatches = acceptedMatches.sortedWith(
            compareByDescending<RuleEvaluationMatch> { it.matchPct }
                .thenByDescending { it.snapshot.barCloseTimeMs.takeIf { ts -> ts > 0L } ?: it.snapshot.capturedAtMs }
        )
        val matchedSymbolsSet = sortedMatches.mapTo(LinkedHashSet()) { it.snapshot.symbol.uppercase(Locale.US) }
        val symbolsSkippedOnlyMissing = symbolsWithMissingSet.count { it !in matchedSymbolsSet }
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
            missingFieldCounts = missingCounts.entries.sortedByDescending { it.value }.associate { it.key to it.value },
            symbolsScanned = scannedSymbolsSet.size,
            symbolsMatched = matchedSymbolsSet.size,
            symbolsSkippedMissing = symbolsSkippedOnlyMissing,
            symbolScopeLabel = scopeLabel,
            matchMode = rule.matchMode,
            minMatchPct = rule.minMatchPct
        )
    }
}
