package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.harvester.TrajectoryPoint
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import kotlinx.serialization.json.Json
import java.math.BigDecimal
import java.util.UUID
import kotlin.math.abs

/**
 * Formats finite doubles cleanly without scientific notation (e.g., `49952.8`, `-0.25`, `0.00012`).
 */
fun formatPlainNumber(value: Double): String {
    if (!value.isFinite()) return ""
    return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
}

/**
 * Human-friendly compact operator labels used in inline Visual Builder dropdowns.
 */
fun ConditionOp.displaySymbol(): String = when (this) {
    ConditionOp.GT -> ">"
    ConditionOp.GTE -> ">="
    ConditionOp.LT -> "<"
    ConditionOp.LTE -> "<="
    ConditionOp.EQ -> "=="
    ConditionOp.NEQ -> "!="
    ConditionOp.BETWEEN -> "BETWEEN"
    ConditionOp.APPROX_EQ -> "≈"
    ConditionOp.DELTA_GTE -> "Δ>="
    ConditionOp.DELTA_LTE -> "Δ<="
    ConditionOp.IN -> "IN"
}

/** Canonical JSON codec shared by Method 1 (JSON Editor) and SQLite persistence. */
object RuleJsonCodec {
    val json: Json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(rule: ResearchRule): String = json.encodeToString(ResearchRule.serializer(), rule)

    fun decode(raw: String): Result<ResearchRule> = runCatching {
        json.decodeFromString(ResearchRule.serializer(), raw)
    }
}

data class RuleValidationResult(
    val isValid: Boolean,
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList()
)

object RuleValidator {
    /** Validates a single condition and returns a concise inline error hint or null if valid. */
    fun validateCondition(c: RuleCondition): String? {
        val spec = TelemetryFieldCatalog.find(c.fieldId)
            ?: return "Unsupported or non-catalog field '${c.fieldId}'."
        if (spec.type != c.fieldType) {
            return "Field '${c.fieldId}' expects type ${spec.type}, got ${c.fieldType}."
        }
        return when (c.fieldType) {
            FieldValueType.NUMBER -> when (c.op) {
                ConditionOp.BETWEEN -> {
                    val minV = c.minValue
                    val maxV = c.maxValue
                    when {
                        minV == null || !minV.isFinite() || maxV == null || !maxV.isFinite() ->
                            "BETWEEN on '${c.fieldId}' requires finite minValue and maxValue."
                        minV > maxV ->
                            "BETWEEN on '${c.fieldId}' has min (${formatPlainNumber(minV)}) > max (${formatPlainNumber(maxV)})."
                        else -> null
                    }
                }
                ConditionOp.DELTA_GTE, ConditionOp.DELTA_LTE ->
                    "Operator ${c.op.name} on '${c.fieldId}' requires lookbackScans delta evaluation, which is not yet implemented."
                ConditionOp.GT, ConditionOp.GTE, ConditionOp.LT, ConditionOp.LTE,
                ConditionOp.EQ, ConditionOp.NEQ, ConditionOp.APPROX_EQ -> {
                    val v = c.numericValue
                    if (v == null || !v.isFinite()) {
                        "Condition '${c.fieldId}' (${c.op.displaySymbol()}) requires a finite numericValue."
                    } else null
                }
                ConditionOp.IN -> "Operator IN is only supported for categorical/enum fields."
            }
            FieldValueType.ENUM -> when (c.op) {
                ConditionOp.EQ, ConditionOp.NEQ -> {
                    if (c.enumValue.isNullOrBlank()) "Select a value for '${c.fieldId}'." else null
                }
                ConditionOp.IN -> {
                    val cleaned = c.enumValues.filter { it.isNotBlank() }
                    if (cleaned.isEmpty()) "Select at least one value for '${c.fieldId}' IN." else null
                }
                else -> "Enum field '${c.fieldId}' only supports ==, !=, or IN."
            }
            FieldValueType.BOOLEAN -> when (c.op) {
                ConditionOp.EQ, ConditionOp.NEQ -> {
                    if (c.booleanValue == null) "Boolean condition '${c.fieldId}' requires true or false." else null
                }
                else -> "Boolean field '${c.fieldId}' only supports == / !=."
            }
        }
    }

    fun validate(rule: ResearchRule): RuleValidationResult {
        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()

        if (rule.name.isBlank()) errors.add("Rule name must not be blank.")
        if (rule.cooldownScans < 0) errors.add("cooldownScans must be >= 0.")
        if (rule.trackOutcomeMinutes <= 0) errors.add("trackOutcomeMinutes must be > 0.")
        if (rule.minMatchPct !in 1..100) errors.add("minMatchPct must be between 1 and 100.")

        val enabledConditions = rule.groups.flatMap { it.conditions }.filter { it.enabled }
        if (enabledConditions.isEmpty()) {
            errors.add("At least one enabled condition is required.")
        }

        for (grp in rule.groups) {
            for (c in grp.conditions) {
                if (!c.enabled) continue
                validateCondition(c)?.let { errors.add(it) }
            }
        }

        if (enabledConditions.size > 40) {
            warnings.add("Large condition count (${enabledConditions.size}); consider pruning weak filters.")
        }

        return RuleValidationResult(errors.isEmpty(), errors, warnings)
    }
}

/**
 * Method 3 (Telemetry-Based Creation) helper.
 * Auto-loads every available rule-compatible measurement grouped by [TelemetryCategory]
 * and ALWAYS outputs a **disabled** canonical [ResearchRule] (`enabled = false`).
 */
object TelemetryToRuleBuilder {

    fun buildDraftFromSnapshot(
        snapshot: TelemetrySnapshot,
        direction: RuleDirection = RuleDirection.NEUTRAL,
        name: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): ResearchRule {
        val tf = ChartTimeframe.entries.firstOrNull { it.apiValue.equals(snapshot.timeframe, ignoreCase = true) }
        return buildDraft(
            symbol = snapshot.symbol,
            timeframe = tf,
            provenance = snapshot.provenance,
            sourceObservationId = snapshot.observationId,
            relativeStepLabel = null,
            referenceTimestampMs = snapshot.barCloseTimeMs.takeIf { it > 0L } ?: snapshot.capturedAtMs,
            numericValues = snapshot.numericValues,
            enumValues = snapshot.enumValues,
            booleanValues = snapshot.booleanValues,
            direction = direction,
            name = name ?: "${snapshot.symbol} ${snapshot.timeframe} Draft",
            nowMs = nowMs
        )
    }

    fun buildDraftFromTrajectoryPoint(
        point: TrajectoryPoint,
        symbol: String,
        timeframe: ChartTimeframe,
        eventId: String,
        direction: RuleDirection = RuleDirection.NEUTRAL,
        name: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): ResearchRule {
        val stepLabel = when {
            point.stepOffset == 0 -> "t0"
            point.stepOffset > 0 -> "t+${point.stepOffset}"
            else -> "t${point.stepOffset}"
        }
        return buildDraft(
            symbol = symbol,
            timeframe = timeframe,
            provenance = point.provenance,
            sourceObservationId = eventId,
            relativeStepLabel = stepLabel,
            referenceTimestampMs = point.timestampMs,
            numericValues = point.numericValues,
            enumValues = point.enumValues,
            booleanValues = point.booleanValues,
            direction = direction,
            name = name ?: "$symbol ${timeframe.label} ($stepLabel) Draft",
            nowMs = nowMs
        )
    }

    fun buildDraft(
        symbol: String,
        timeframe: ChartTimeframe?,
        provenance: ObservationProvenance,
        sourceObservationId: String?,
        relativeStepLabel: String?,
        referenceTimestampMs: Long?,
        numericValues: Map<String, Double>,
        enumValues: Map<String, String>,
        booleanValues: Map<String, Boolean>,
        direction: RuleDirection,
        name: String,
        nowMs: Long = System.currentTimeMillis()
    ): ResearchRule {
        val groupedConditions = LinkedHashMap<TelemetryCategory, MutableList<RuleCondition>>()

        for (spec in TelemetryFieldCatalog.ALL) {
            val defaultEnabled = spec.id !in TelemetryFieldCatalog.DEFAULT_DISABLED_IN_METHOD3
            val condition = when (spec.type) {
                FieldValueType.NUMBER -> {
                    val v = numericValues[spec.id]
                    if (v != null && v.isFinite()) {
                        val (lo, hi) = TelemetryFieldCatalog.defaultBandFor(spec.id, v)
                        RuleCondition(
                            id = "c-${spec.id.lowercase()}",
                            fieldId = spec.id,
                            fieldType = FieldValueType.NUMBER,
                            op = ConditionOp.BETWEEN,
                            enabled = defaultEnabled,
                            numericValue = v,
                            minValue = lo,
                            maxValue = hi
                        )
                    } else null
                }
                FieldValueType.ENUM -> {
                    val v = enumValues[spec.id]?.takeIf { it.isNotBlank() }
                    if (v != null) {
                        RuleCondition(
                            id = "c-${spec.id.lowercase()}",
                            fieldId = spec.id,
                            fieldType = FieldValueType.ENUM,
                            op = ConditionOp.EQ,
                            enabled = defaultEnabled,
                            enumValue = v
                        )
                    } else null
                }
                FieldValueType.BOOLEAN -> {
                    val v = booleanValues[spec.id]
                    if (v != null) {
                        RuleCondition(
                            id = "c-${spec.id.lowercase()}",
                            fieldId = spec.id,
                            fieldType = FieldValueType.BOOLEAN,
                            op = ConditionOp.EQ,
                            enabled = defaultEnabled,
                            booleanValue = v
                        )
                    } else null
                }
            }
            if (condition != null) {
                groupedConditions.getOrPut(spec.category) { ArrayList() }.add(condition)
            }
        }

        val groups = groupedConditions.entries.map { (cat, conds) ->
            RuleConditionGroup(
                id = "grp-${cat.name.lowercase()}",
                logic = RuleLogicOp.AND,
                conditions = conds
            )
        }

        return ResearchRule(
            id = "rule-${UUID.randomUUID().toString().take(8)}",
            name = name,
            revision = 1,
            enabled = false, // INVARIANT: Method 3 ALWAYS saves DISABLED by default
            direction = direction,
            authoringPath = AuthoringPath.TELEMETRY_SELECTION,
            // Default to All Symbols (null) so rules seeded from one candle test cross-symbol immediately;
            // the originating candle's symbol is preserved in provenance.
            symbolScope = null,
            timeframeScope = timeframe,
            rootLogic = RuleLogicOp.AND,
            matchMode = RuleMatchMode.EXACT,
            minMatchPct = ResearchRule.DEFAULT_MIN_MATCH_PCT,
            groups = groups,
            provenance = RuleProvenance(
                source = provenance,
                sourceObservationId = sourceObservationId,
                relativeStepLabel = relativeStepLabel,
                referenceTimestampMs = referenceTimestampMs,
                symbol = symbol.takeIf { it.isNotBlank() },
                timeframe = timeframe
            ),
            createdAtMs = nowMs,
            updatedAtMs = nowMs
        )
    }
}

/** Deterministic evaluator over a single [TelemetrySnapshot] with honest missing-field semantics. */
object ResearchRuleEvaluator {

    data class EvaluationResult(
        val matched: Boolean,
        val evaluatedConditions: Int,
        val matchedConditions: Int,
        val missingFields: List<String>,
        val matchMode: RuleMatchMode = RuleMatchMode.EXACT,
        val matchPct: Double = 0.0,
        val passedConditions: List<String> = emptyList(),
        val failedConditions: List<String> = emptyList()
    )

    fun evaluate(rule: ResearchRule, snapshot: TelemetrySnapshot, approxTolerancePct: Double = 0.05): EvaluationResult {
        if (!rule.enabled) return EvaluationResult(false, 0, 0, emptyList(), matchMode = rule.matchMode)
        if (!rule.symbolScope.isNullOrBlank() && !snapshot.symbol.equals(rule.symbolScope, ignoreCase = true)) {
            return EvaluationResult(false, 0, 0, emptyList(), matchMode = rule.matchMode)
        }
        if (rule.timeframeScope != null && !snapshot.timeframe.equals(rule.timeframeScope.apiValue, ignoreCase = true)) {
            return EvaluationResult(false, 0, 0, emptyList(), matchMode = rule.matchMode)
        }

        val missing = ArrayList<String>()
        val passedLabels = ArrayList<String>()
        val failedLabels = ArrayList<String>()
        var evalCount = 0
        var matchCount = 0
        val groupResults = ArrayList<Boolean>()

        for (grp in rule.groups) {
            val active = grp.conditions.filter { it.enabled }
            if (active.isEmpty()) continue
            val results = active.map { c ->
                evalCount++
                val r = evalCondition(c, snapshot, approxTolerancePct)
                if (r == null) {
                    missing.add(c.fieldId)
                    false
                } else {
                    if (r) {
                        matchCount++
                        passedLabels.add(describeCondition(c, snapshot, true))
                    } else {
                        failedLabels.add(describeCondition(c, snapshot, false))
                    }
                    r
                }
            }
            groupResults.add(
                if (grp.logic == RuleLogicOp.AND) results.all { it } else results.any { it }
            )
        }

        // Missing fields ALWAYS remain in the denominator as NOT satisfied (never boost similarity %).
        val pct = if (evalCount > 0) (matchCount * 100.0) / evalCount else 0.0
        val matched = when (rule.matchMode) {
            RuleMatchMode.EXACT -> {
                if (groupResults.isEmpty()) false
                else if (rule.rootLogic == RuleLogicOp.AND) groupResults.all { it }
                else groupResults.any { it }
            }
            RuleMatchMode.SIMILARITY -> {
                evalCount > 0 && pct >= rule.minMatchPct.coerceIn(1, 100)
            }
        }

        return EvaluationResult(
            matched = matched,
            evaluatedConditions = evalCount,
            matchedConditions = matchCount,
            missingFields = missing.distinct(),
            matchMode = rule.matchMode,
            matchPct = pct,
            passedConditions = passedLabels,
            failedConditions = failedLabels
        )
    }

    private fun describeCondition(c: RuleCondition, s: TelemetrySnapshot, passed: Boolean): String = when (c.fieldType) {
        FieldValueType.NUMBER -> {
            val actual = s.numericValues[c.fieldId]?.let { formatCompact(it) } ?: "null"
            if (c.op == ConditionOp.BETWEEN) {
                val lo = c.minValue?.let { formatCompact(it) } ?: "?"
                val hi = c.maxValue?.let { formatCompact(it) } ?: "?"
                "${c.fieldId}=$actual ${if (passed) "in" else "out"} [$lo,$hi]"
            } else {
                val tgt = c.numericValue?.let { formatCompact(it) } ?: "?"
                "${c.fieldId}=$actual ${c.op.displaySymbol()} $tgt"
            }
        }
        FieldValueType.ENUM -> {
            val actual = s.enumValues[c.fieldId] ?: "null"
            val tgt = if (c.op == ConditionOp.IN) c.enumValues.joinToString("|") else c.enumValue.orEmpty()
            "${c.fieldId}=$actual ${c.op.displaySymbol()} $tgt"
        }
        FieldValueType.BOOLEAN -> {
            val actual = s.booleanValues[c.fieldId]?.toString() ?: "null"
            "${c.fieldId}=$actual ${c.op.displaySymbol()} ${c.booleanValue}"
        }
    }

    private fun formatCompact(v: Double): String {
        if (!v.isFinite()) return "?"
        val av = abs(v)
        return when {
            av >= 100.0 -> String.format(java.util.Locale.US, "%.1f", v)
            av >= 1.0 -> String.format(java.util.Locale.US, "%.2f", v)
            av >= 0.01 -> String.format(java.util.Locale.US, "%.4f", v)
            else -> formatPlainNumber(v)
        }
    }

    private fun evalCondition(c: RuleCondition, s: TelemetrySnapshot, tolPct: Double): Boolean? {
        return when (c.fieldType) {
            FieldValueType.NUMBER -> {
                val actual = s.numericValues[c.fieldId] ?: return null
                if (!actual.isFinite()) return null
                when (c.op) {
                    ConditionOp.GT -> c.numericValue?.let { actual > it }
                    ConditionOp.GTE -> c.numericValue?.let { actual >= it }
                    ConditionOp.LT -> c.numericValue?.let { actual < it }
                    ConditionOp.LTE -> c.numericValue?.let { actual <= it }
                    ConditionOp.DELTA_GTE, ConditionOp.DELTA_LTE -> null // Never silently compare raw levels as deltas
                    ConditionOp.EQ -> c.numericValue?.let { abs(actual - it) <= 1e-9 }
                    ConditionOp.NEQ -> c.numericValue?.let { abs(actual - it) > 1e-9 }
                    ConditionOp.BETWEEN -> {
                        val lo = c.minValue ?: return null
                        val hi = c.maxValue ?: return null
                        actual in lo..hi
                    }
                    ConditionOp.APPROX_EQ -> {
                        val target = c.numericValue ?: return null
                        val tol = maxOf(abs(target) * tolPct, 1e-6)
                        abs(actual - target) <= tol
                    }
                    ConditionOp.IN -> null
                }
            }
            FieldValueType.ENUM -> {
                val actual = s.enumValues[c.fieldId] ?: return null
                when (c.op) {
                    ConditionOp.EQ -> c.enumValue?.let { actual.equals(it, ignoreCase = true) }
                    ConditionOp.NEQ -> c.enumValue?.let { !actual.equals(it, ignoreCase = true) }
                    ConditionOp.IN -> {
                        val set = c.enumValues.filter { it.isNotBlank() }
                        if (set.isEmpty()) null else set.any { actual.equals(it, ignoreCase = true) }
                    }
                    else -> null
                }
            }
            FieldValueType.BOOLEAN -> {
                val actual = s.booleanValues[c.fieldId] ?: return null
                val target = c.booleanValue ?: return null
                when (c.op) {
                    ConditionOp.EQ -> actual == target
                    ConditionOp.NEQ -> actual != target
                    else -> null
                }
            }
        }
    }
}
