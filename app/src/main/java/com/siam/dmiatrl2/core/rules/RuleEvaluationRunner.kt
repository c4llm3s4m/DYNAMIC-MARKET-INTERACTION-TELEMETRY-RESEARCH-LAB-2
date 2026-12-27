package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import java.util.Locale

enum class EvaluationSource(val label: String) {
    LIVE_SNAPSHOTS("Local Engine Snapshots"),
    PERSISTED_HARVEST("Persisted Snapshots")
}

data class RuleEvaluationMatch(
    val snapshot: TelemetrySnapshot,
    val evaluatedConditions: Int,
    val matchedConditions: Int,
    val missingFields: List<String>,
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
    val symbolScopeLabel: String = "All Symbols"
)

/**
 * Pure-Kotlin on-demand Scanner-parity rule replay runner wrapping [ResearchRuleEvaluator].
 *
 * Semantics:
 * - Evaluates chronological per-`(symbol, timeframe)` lookback windows (up to 20 bars back)
 *   so `DELTA_GTE`, `DELTA_LTE`, `BECAME`, and `CHANGED_FROM_TO` evaluate accurately.
 * - Rules with empty/null `symbolScope` evaluate across the FULL active universe.
 * - Temporarily treats the rule copy as enabled ONLY for this read-only replay pass.
 * - Missing fields or insufficient lookback history NEVER coerce to `0.0`.
 * - Enforces `cooldownScans` chronologically per `(symbol, timeframe)` series.
 */
object RuleEvaluationRunner {

    fun evaluateSnapshots(
        record: ResearchRuleRecord,
        snapshots: List<TelemetrySnapshot>,
        source: EvaluationSource,
        evaluatedAtMs: Long = System.currentTimeMillis(),
        maxLookbackWindow: Int = SnapshotLookbackBuffer.DEFAULT_MAX_BARS_PER_SERIES
    ): RuleEvaluationRunReport {
        val replayRule = record.rule.copy(enabled = true)
        val scopeRaw = record.symbolScope?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
        val scopeLabel = scopeRaw ?: "All Symbols"
        val tfScope = replayRule.resolvedTimeframeScope()

        val scoped = snapshots.filter { snap ->
            val symOk = scopeRaw == null || snap.symbol.equals(scopeRaw, ignoreCase = true)
            val tfOk = tfScope == null || snap.timeframe.equals(tfScope.apiValue, ignoreCase = true)
            symOk && tfOk
        }

        val scannedSymbolsSet = scoped.mapTo(LinkedHashSet()) { it.symbol.uppercase(Locale.US) }
        val symbolsWithMissingSet = LinkedHashSet<String>()
        val bySeries = scoped.groupBy { "${it.symbol.uppercase(Locale.US)}|${it.timeframe.lowercase(Locale.US)}" }

        val acceptedMatches = ArrayList<RuleEvaluationMatch>()
        var skippedMissing = 0
        var suppressedCooldown = 0
        val missingCounts = LinkedHashMap<String, Int>()
        val cooldown = replayRule.cooldownScans.coerceAtLeast(0)
        val windowCap = (maxLookbackWindow + 1).coerceAtLeast(1)

        for ((_, seriesRows) in bySeries) {
            val ordered = seriesRows.sortedWith(
                compareBy<TelemetrySnapshot>({ it.barCloseTimeMs }, { it.capturedAtMs })
            )
            var lastMatchScanIdx: Int? = null

            ordered.forEachIndexed { idx, snap ->
                val startIdx = (idx - windowCap + 1).coerceAtLeast(0)
                val historyWindow = ordered.subList(startIdx, idx + 1)
                val res = ResearchRuleEvaluator.evaluate(replayRule, historyWindow, scopeRaw)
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

        val sortedMatches = acceptedMatches.sortedByDescending {
            it.snapshot.barCloseTimeMs.takeIf { ts -> ts > 0L } ?: it.snapshot.capturedAtMs
        }
        val matchedSymbolsSet = sortedMatches.mapTo(LinkedHashSet()) { it.snapshot.symbol.uppercase(Locale.US) }
        val symbolsSkippedOnlyMissing = symbolsWithMissingSet.count { it !in matchedSymbolsSet }
        val bySymbol = sortedMatches.groupingBy { it.snapshot.symbol }.eachCount()
            .entries.sortedByDescending { it.value }
            .associate { it.key to it.value }
        val byTf = sortedMatches.groupingBy { it.snapshot.timeframe }.eachCount()
            .entries.sortedByDescending { it.value }
            .associate { it.key to it.value }

        return RuleEvaluationRunReport(
            ruleId = record.id,
            ruleName = record.name,
            ruleRevision = record.revision,
            ruleDirection = record.direction,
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
            symbolScopeLabel = scopeLabel
        )
    }
}
