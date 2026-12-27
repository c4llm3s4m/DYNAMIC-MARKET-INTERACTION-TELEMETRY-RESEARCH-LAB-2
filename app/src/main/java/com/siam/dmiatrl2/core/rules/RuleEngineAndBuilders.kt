package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.harvester.TrajectoryPoint
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigDecimal
import java.util.Locale
import kotlin.math.abs

/** Formats finite doubles cleanly without scientific notation. */
fun formatPlainNumber(value: Double): String {
    if (!value.isFinite()) return ""
    return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
}

fun NumericOp.displaySymbol(): String = when (this) {
    NumericOp.GT -> ">"
    NumericOp.GTE -> ">="
    NumericOp.LT -> "<"
    NumericOp.LTE -> "<="
    NumericOp.EQ -> "=="
    NumericOp.DELTA_GTE -> "Δ>="
    NumericOp.DELTA_LTE -> "Δ<="
}

fun EnumOp.displaySymbol(): String = when (this) {
    EnumOp.EQ -> "=="
    EnumOp.NEQ -> "!="
    EnumOp.BECAME -> "BECAME"
    EnumOp.CHANGED_FROM_TO -> "FROM→TO"
}

fun BooleanOp.displaySymbol(): String = when (this) {
    BooleanOp.IS -> "IS"
    BooleanOp.BECAME -> "BECAME"
}

/**
 * Scanner-compatible JSON codec (`classDiscriminator = "type"`).
 * Pre-validates raw JSON so unsupported actions (`paper_bot`), unsupported operators
 * (`NumericOp.NEQ`, `BooleanOp.EQ`/`NEQ`), and non-catalog fields fail loudly.
 */
object RuleJsonCodec {
    val json: Json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val compactJson: Json = Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    fun encode(rule: TelemetryRule): String = json.encodeToString(TelemetryRule.serializer(), rule)

    /** Single-line JSON matching PerpRadarScanner's `RuleJson.json.encodeToString(rule)` for CSV embedding. */
    fun encodeCompact(rule: TelemetryRule): String = compactJson.encodeToString(TelemetryRule.serializer(), rule)

    fun decode(raw: String): Result<TelemetryRule> = runCatching {
        val root = json.parseToJsonElement(raw)
        if (root !is JsonObject) throw IllegalArgumentException("Rule JSON must be an object.")
        preValidateJson(root)
        json.decodeFromString(TelemetryRule.serializer(), raw)
    }

    fun encodeMetadata(metadata: ResearchRuleMetadata): String =
        json.encodeToString(ResearchRuleMetadata.serializer(), metadata)

    fun decodeMetadata(raw: String): Result<ResearchRuleMetadata> = runCatching {
        json.decodeFromString(ResearchRuleMetadata.serializer(), raw)
    }

    private fun preValidateJson(root: JsonObject) {
        // Validate actions strictly (reject PaperBotAction loudly!)
        val actionsEl = root["actions"]
        if (actionsEl is JsonArray) {
            actionsEl.forEachIndexed { idx, el ->
                val obj = el as? JsonObject ?: return@forEachIndexed
                val type = obj["type"]?.jsonPrimitive?.content
                if (type.equals("paper_bot", ignoreCase = true)) {
                    throw IllegalArgumentException(
                        "actions[$idx]: PaperBotAction ('paper_bot') is not supported in DMIATRL2."
                    )
                }
                if (type != null && type !in setOf("alert", "record_event", "tag_event")) {
                    throw IllegalArgumentException(
                        "actions[$idx]: Unsupported action type '$type'. Allowed: alert, record_event, tag_event."
                    )
                }
            }
        }

        // Validate conditions strictly (reject NumericOp.NEQ, BooleanOp.EQ/NEQ, non-43 catalog fields)
        val condObj = root["conditions"] as? JsonObject ?: return
        checkConditionList(condObj["all"], "conditions.all")
        checkConditionList(condObj["any"], "conditions.any")
    }

    private fun checkConditionList(el: JsonElement?, path: String) {
        val arr = el as? JsonArray ?: return
        arr.forEachIndexed { idx, item ->
            val obj = item as? JsonObject ?: throw IllegalArgumentException("$path[$idx] must be a JSON object.")
            val type = obj["type"]?.jsonPrimitive?.content
                ?: throw IllegalArgumentException("$path[$idx]: missing discriminator 'type' (numeric/enum/boolean).")
            val field = obj["field"]?.jsonPrimitive?.content
                ?: throw IllegalArgumentException("$path[$idx]: missing 'field'.")
            val op = obj["op"]?.jsonPrimitive?.content
                ?: throw IllegalArgumentException("$path[$idx]: missing 'op'.")

            when (type) {
                "numeric" -> {
                    if (TelemetryFieldCatalog.numericField(field) == null) {
                        throw IllegalArgumentException(
                            "$path[$idx]: Unsupported numeric field '$field' (not in Scanner 43-field catalog)."
                        )
                    }
                    if (op == "NEQ") {
                        throw IllegalArgumentException(
                            "$path[$idx]: NumericOp.NEQ is not supported in Scanner-parity rules (use LT/GT or EQ)."
                        )
                    }
                    if (NumericOp.entries.none { it.name == op }) {
                        throw IllegalArgumentException(
                            "$path[$idx]: Unsupported numeric op '$op'."
                        )
                    }
                }
                "enum" -> {
                    if (TelemetryFieldCatalog.enumField(field) == null) {
                        throw IllegalArgumentException(
                            "$path[$idx]: Unsupported enum field '$field' (not in Scanner 43-field catalog)."
                        )
                    }
                    if (EnumOp.entries.none { it.name == op }) {
                        throw IllegalArgumentException(
                            "$path[$idx]: Unsupported enum op '$op'."
                        )
                    }
                }
                "boolean" -> {
                    if (TelemetryFieldCatalog.booleanField(field) == null) {
                        throw IllegalArgumentException(
                            "$path[$idx]: Unsupported boolean field '$field' (not in Scanner 43-field catalog)."
                        )
                    }
                    if (op == "EQ" || op == "NEQ") {
                        throw IllegalArgumentException(
                            "$path[$idx]: Boolean conditions must use op 'IS' or 'BECAME' (got '$op')."
                        )
                    }
                    if (BooleanOp.entries.none { it.name == op }) {
                        throw IllegalArgumentException(
                            "$path[$idx]: Unsupported boolean op '$op'."
                        )
                    }
                }
                else -> throw IllegalArgumentException(
                    "$path[$idx]: Unsupported condition type '$type'. Allowed: numeric, enum, boolean."
                )
            }
        }
    }
}

data class RuleValidationResult(
    val isValid: Boolean,
    val errors: List<String> = emptyList(),
    val warnings: List<String> = emptyList()
)

object RuleValidator {
    fun validateCondition(c: RuleCondition): String? = when (c) {
        is NumericCondition -> when {
            !c.value.isFinite() ->
                "Numeric condition '${c.field.name}' (${c.op.displaySymbol()}) requires a finite value."
            (c.op == NumericOp.DELTA_GTE || c.op == NumericOp.DELTA_LTE) && c.lookbackScans <= 0 ->
                "${c.op.name} on '${c.field.name}' requires lookbackScans > 0."
            c.lookbackScans < 0 ->
                "lookbackScans on '${c.field.name}' must be >= 0."
            else -> null
        }
        is EnumCondition -> {
            val opts = TelemetryFieldCatalog.find(c.field.name)?.enumOptions.orEmpty()
            when {
                c.value.isBlank() -> "Select a value for '${c.field.name}'."
                c.op == EnumOp.BECAME && c.lookbackScans <= 0 ->
                    "BECAME on '${c.field.name}' requires lookbackScans > 0."
                c.op == EnumOp.CHANGED_FROM_TO && c.lookbackScans <= 0 ->
                    "CHANGED_FROM_TO on '${c.field.name}' requires lookbackScans > 0."
                c.op == EnumOp.CHANGED_FROM_TO && c.fromValue.isNullOrBlank() ->
                    "CHANGED_FROM_TO on '${c.field.name}' requires a non-blank fromValue."
                opts.isNotEmpty() && c.value !in opts ->
                    "Unknown enum value '${c.value}' for '${c.field.name}'."
                c.op == EnumOp.CHANGED_FROM_TO && opts.isNotEmpty() && c.fromValue !in opts ->
                    "Unknown fromValue '${c.fromValue}' for '${c.field.name}'."
                else -> null
            }
        }
        is BooleanCondition -> when {
            c.op == BooleanOp.BECAME && c.lookbackScans <= 0 ->
                "BECAME on '${c.field.name}' requires lookbackScans > 0."
            else -> null
        }
    }

    fun validate(rule: TelemetryRule): RuleValidationResult {
        val errors = ArrayList<String>()
        val warnings = ArrayList<String>()

        if (rule.name.isBlank()) errors.add("Rule name must not be blank.")
        if (rule.cooldownScans < 0) errors.add("cooldownScans must be >= 0.")

        val tf = rule.timeframeFilter?.trim()
        if (!tf.isNullOrEmpty() && rule.resolvedTimeframeScope() == null) {
            errors.add("Unsupported timeframeFilter '$tf'.")
        }

        val totalConditions = rule.conditions.all.size + rule.conditions.any.size
        if (totalConditions == 0) {
            errors.add("Add at least one condition in ALL or ANY before saving.")
        }

        for (c in rule.conditions.all) {
            validateCondition(c)?.let(errors::add)
        }
        for (c in rule.conditions.any) {
            validateCondition(c)?.let(errors::add)
        }

        if (rule.actions.isEmpty()) {
            warnings.add("No actions configured — rule will match silently without recording events.")
        }
        for (a in rule.actions) {
            when (a) {
                is AlertAction -> if (a.title.isBlank()) errors.add("AlertAction title must not be blank.")
                is RecordEventAction -> {
                    if (a.tag.isBlank()) errors.add("RecordEventAction tag must not be blank.")
                    if (a.includeHistoryScans < 0) errors.add("RecordEventAction includeHistoryScans must be >= 0.")
                    if (a.preTriggerScans != null && a.preTriggerScans < 0) errors.add("preTriggerScans must be >= 0.")
                    if (a.postTriggerScans != null && a.postTriggerScans < 0) errors.add("postTriggerScans must be >= 0.")
                }
                is TagEventAction -> {
                    if (a.tag.isBlank()) errors.add("TagEventAction tag must not be blank.")
                    if (a.trackOutcomeMinutes <= 0) errors.add("TagEventAction trackOutcomeMinutes must be > 0.")
                    if (a.postTriggerScans != null && a.postTriggerScans < 0) errors.add("postTriggerScans must be >= 0.")
                }
            }
        }

        return RuleValidationResult(errors.isEmpty(), errors, warnings)
    }
}

// ---------------------------------------------------------------------------
// Lean opt-in capture picker & draft builder (0 checked by default!)
// ---------------------------------------------------------------------------

data class LeanCaptureCandidate(
    val spec: TelemetryFieldSpec,
    val available: Boolean,
    val numericValue: Double? = null,
    val enumValue: String? = null,
    val booleanValue: Boolean? = null,
    val missingReason: String? = null
) {
    val displayValue: String
        get() = when {
            !available -> "Missing"
            spec.type == FieldValueType.NUMBER -> numericValue?.let { formatCompactNumber(it) } ?: "Missing"
            spec.type == FieldValueType.ENUM -> enumValue ?: "Missing"
            spec.type == FieldValueType.BOOLEAN -> booleanValue?.toString() ?: "Missing"
            else -> "Missing"
        }
}

data class LeanCaptureSession(
    val symbol: String,
    val timeframe: ChartTimeframe?,
    val provenance: ObservationProvenance,
    val sourceObservationId: String?,
    val relativeStepLabel: String?,
    val referenceTimestampMs: Long?,
    val defaultName: String,
    val candidates: List<LeanCaptureCandidate>,
    val missingFields: List<String>
)

object LeanTelemetryDraftBuilder {

    fun sessionFromSnapshot(
        snapshot: TelemetrySnapshot,
        name: String? = null
    ): LeanCaptureSession {
        val tf = ChartTimeframe.entries.firstOrNull { it.apiValue.equals(snapshot.timeframe, ignoreCase = true) }
        return buildSession(
            symbol = snapshot.symbol,
            timeframe = tf,
            provenance = snapshot.provenance,
            sourceObservationId = snapshot.observationId,
            relativeStepLabel = null,
            referenceTimestampMs = snapshot.barCloseTimeMs.takeIf { it > 0L } ?: snapshot.capturedAtMs,
            numericValues = snapshot.numericValues,
            enumValues = snapshot.enumValues,
            booleanValues = snapshot.booleanValues,
            defaultName = name ?: "${snapshot.symbol} ${snapshot.timeframe} Draft"
        )
    }

    fun sessionFromTrajectoryPoint(
        point: TrajectoryPoint,
        symbol: String,
        timeframe: ChartTimeframe,
        eventId: String,
        name: String? = null
    ): LeanCaptureSession {
        val stepLabel = when {
            point.stepOffset == 0 -> "t0"
            point.stepOffset > 0 -> "t+${point.stepOffset}"
            else -> "t${point.stepOffset}"
        }
        return buildSession(
            symbol = symbol,
            timeframe = timeframe,
            provenance = point.provenance,
            sourceObservationId = eventId,
            relativeStepLabel = stepLabel,
            referenceTimestampMs = point.timestampMs,
            numericValues = point.numericValues,
            enumValues = point.enumValues,
            booleanValues = point.booleanValues,
            defaultName = name ?: "$symbol ${timeframe.label} ($stepLabel) Draft"
        )
    }

    fun buildSession(
        symbol: String,
        timeframe: ChartTimeframe?,
        provenance: ObservationProvenance,
        sourceObservationId: String?,
        relativeStepLabel: String?,
        referenceTimestampMs: Long?,
        numericValues: Map<String, Double>,
        enumValues: Map<String, String>,
        booleanValues: Map<String, Boolean>,
        defaultName: String
    ): LeanCaptureSession {
        val candidates = ArrayList<LeanCaptureCandidate>(TelemetryFieldCatalog.PICKER_FIELDS.size)
        val missing = ArrayList<String>()

        for (spec in TelemetryFieldCatalog.PICKER_FIELDS) {
            when (spec.type) {
                FieldValueType.NUMBER -> {
                    val v = numericValues[spec.id]?.takeIf { it.isFinite() }
                    if (v != null) {
                        candidates.add(LeanCaptureCandidate(spec, available = true, numericValue = v))
                    } else {
                        candidates.add(LeanCaptureCandidate(spec, available = false, missingReason = "Unavailable"))
                        missing.add(spec.id)
                    }
                }
                FieldValueType.ENUM -> {
                    val v = enumValues[spec.id]?.takeIf { it.isNotBlank() }
                    if (v != null) {
                        candidates.add(LeanCaptureCandidate(spec, available = true, enumValue = v))
                    } else {
                        candidates.add(LeanCaptureCandidate(spec, available = false, missingReason = "Unavailable"))
                        missing.add(spec.id)
                    }
                }
                FieldValueType.BOOLEAN -> {
                    val v = booleanValues[spec.id]
                    if (v != null) {
                        candidates.add(LeanCaptureCandidate(spec, available = true, booleanValue = v))
                    } else {
                        candidates.add(LeanCaptureCandidate(spec, available = false, missingReason = "Unavailable"))
                        missing.add(spec.id)
                    }
                }
            }
        }
        return LeanCaptureSession(
            symbol = symbol,
            timeframe = timeframe,
            provenance = provenance,
            sourceObservationId = sourceObservationId,
            relativeStepLabel = relativeStepLabel,
            referenceTimestampMs = referenceTimestampMs,
            defaultName = defaultName,
            candidates = candidates,
            missingFields = missing
        )
    }

    /**
     * Resolves the lean 1-tap preset field IDs strictly among **available** fields in [session].
     * Missing fields are never selected or coerced to `0.0`.
     */
    fun presetFieldIds(preset: LeanRulePreset, session: LeanCaptureSession): Set<String> {
        val availableById = session.candidates.filter { it.available }.associateBy { it.spec.id }
        val desired = when (preset) {
            LeanRulePreset.CORE_V5 -> TelemetryFieldCatalog.CORE_V5_PRESET_IDS
            LeanRulePreset.OI_FLOW -> TelemetryFieldCatalog.OI_FLOW_PRESET_IDS
            LeanRulePreset.STAGE_TRAPS -> buildList {
                add("CONFIRMED_STAGE")
                add("INTENT")
                add("TRADEABILITY_TIER")
                if (availableById["LONG_TRAP"]?.booleanValue == true) {
                    add("LONG_TRAP")
                } else if (availableById["SHORT_TRAP"]?.booleanValue == true) {
                    add("SHORT_TRAP")
                }
                if (availableById["SQUEEZE_RISK"]?.booleanValue == true) {
                    add("SQUEEZE_RISK")
                }
            }
        }
        return desired.filterTo(LinkedHashSet()) { it in availableById }
    }

    /** Materializes ONLY [checkedFieldIds] into a disabled Scanner-compatible [ResearchRuleRecord]. */
    fun buildRuleRecord(
        session: LeanCaptureSession,
        checkedFieldIds: Set<String>,
        direction: RuleDirection = RuleDirection.NEUTRAL,
        name: String = session.defaultName,
        ruleId: String = "rule-${java.util.UUID.randomUUID().toString().take(8)}",
        nowMs: Long = System.currentTimeMillis()
    ): ResearchRuleRecord {
        val allConditions = ArrayList<RuleCondition>()
        for (cand in session.candidates) {
            if (!cand.available || cand.spec.id !in checkedFieldIds) continue
            val cond: RuleCondition? = when (cand.spec.type) {
                FieldValueType.NUMBER -> {
                    val f = TelemetryFieldCatalog.numericField(cand.spec.id)
                    val v = cand.numericValue
                    if (f != null && v != null && v.isFinite()) {
                        NumericCondition(
                            field = f,
                            op = if (v >= 0.0) NumericOp.GTE else NumericOp.LTE,
                            value = v,
                            lookbackScans = 0
                        )
                    } else null
                }
                FieldValueType.ENUM -> {
                    val f = TelemetryFieldCatalog.enumField(cand.spec.id)
                    val v = cand.enumValue
                    if (f != null && !v.isNullOrBlank()) {
                        EnumCondition(field = f, op = EnumOp.EQ, value = v, lookbackScans = 1)
                    } else null
                }
                FieldValueType.BOOLEAN -> {
                    val f = TelemetryFieldCatalog.booleanField(cand.spec.id)
                    val v = cand.booleanValue
                    if (f != null && v != null) {
                        BooleanCondition(field = f, op = BooleanOp.IS, value = v, lookbackScans = 1)
                    } else null
                }
            }
            if (cond != null) allConditions.add(cond)
        }

        val tag = name.uppercase(Locale.US).replace(Regex("[^A-Z0-9_]+"), "_").trim('_').take(24).ifBlank { "RESEARCH" }
        val rule = TelemetryRule(
            id = ruleId,
            name = name,
            enabled = false,
            timeframeFilter = session.timeframe?.apiValue,
            cooldownScans = 3,
            conditions = ConditionGroup(all = allConditions, any = emptyList()),
            actions = listOf(
                RecordEventAction(tag = tag, includeHistoryScans = 10),
                TagEventAction(tag = tag, trackOutcomeMinutes = 60)
            )
        )
        val metadata = ResearchRuleMetadata(
            revision = 1,
            direction = direction,
            authoringPath = AuthoringPath.TELEMETRY_SELECTION,
            symbolScope = null, // All Symbols default — originating symbol preserved in provenance
            provenance = RuleProvenance(
                source = session.provenance,
                sourceObservationId = session.sourceObservationId,
                relativeStepLabel = session.relativeStepLabel,
                referenceTimestampMs = session.referenceTimestampMs,
                symbol = session.symbol.takeIf { it.isNotBlank() },
                timeframe = session.timeframe
            ),
            createdAtMs = nowMs,
            updatedAtMs = nowMs
        )
        return ResearchRuleRecord(rule = rule, metadata = metadata)
    }
}

// ---------------------------------------------------------------------------
// Scanner-parity evaluator over chronological historySnapshots
// ---------------------------------------------------------------------------

object ResearchRuleEvaluator {

    data class EvaluationResult(
        val matched: Boolean,
        val evaluatedConditions: Int,
        val matchedConditions: Int,
        val missingFields: List<String>,
        val passedConditions: List<String> = emptyList(),
        val failedConditions: List<String> = emptyList()
    )

    fun evaluate(
        record: ResearchRuleRecord,
        snapshot: TelemetrySnapshot
    ): EvaluationResult = evaluate(record.rule, listOf(snapshot), record.symbolScope)

    fun evaluate(
        record: ResearchRuleRecord,
        historySnapshots: List<TelemetrySnapshot>
    ): EvaluationResult = evaluate(record.rule, historySnapshots, record.symbolScope)

    fun evaluate(
        rule: TelemetryRule,
        snapshot: TelemetrySnapshot,
        symbolScope: String? = null
    ): EvaluationResult = evaluate(rule, listOf(snapshot), symbolScope)

    /**
     * Exact Scanner `RuleEvaluator` semantics over chronological [historySnapshots]
     * (where `historySnapshots.last()` is the current bar and `historySnapshots[size - 1 - k]`
     * is `k` bars earlier). Missing fields or insufficient lookback return `null` -> fail.
     */
    fun evaluate(
        rule: TelemetryRule,
        historySnapshots: List<TelemetrySnapshot>,
        symbolScope: String? = null
    ): EvaluationResult {
        if (!rule.enabled || historySnapshots.isEmpty()) {
            return EvaluationResult(false, 0, 0, emptyList())
        }
        val current = historySnapshots.last()
        if (!symbolScope.isNullOrBlank() && !current.symbol.equals(symbolScope, ignoreCase = true)) {
            return EvaluationResult(false, 0, 0, emptyList())
        }
        val tfScope = rule.resolvedTimeframeScope()
        if (tfScope != null && !current.timeframe.equals(tfScope.apiValue, ignoreCase = true)) {
            return EvaluationResult(false, 0, 0, emptyList())
        }

        val allConds = rule.conditions.all
        val anyConds = rule.conditions.any
        if (allConds.isEmpty() && anyConds.isEmpty()) {
            return EvaluationResult(false, 0, 0, emptyList())
        }

        val missing = ArrayList<String>()
        val passed = ArrayList<String>()
        val failed = ArrayList<String>()
        var evalCount = 0
        var matchCount = 0

        var allOk = true
        for (c in allConds) {
            evalCount++
            val res = evalCondition(c, historySnapshots)
            if (res == null) {
                missing.add(c.fieldId)
                allOk = false
                failed.add("${c.fieldId} (missing/lookback)")
            } else if (res.first) {
                matchCount++
                passed.add(res.second)
            } else {
                allOk = false
                failed.add(res.second)
            }
        }

        val anyOk = if (anyConds.isEmpty()) {
            true
        } else {
            var hit = false
            for (c in anyConds) {
                evalCount++
                val res = evalCondition(c, historySnapshots)
                if (res == null) {
                    missing.add(c.fieldId)
                    failed.add("${c.fieldId} (missing/lookback)")
                } else if (res.first) {
                    matchCount++
                    hit = true
                    passed.add(res.second)
                } else {
                    failed.add(res.second)
                }
            }
            hit
        }

        return EvaluationResult(
            matched = allOk && anyOk,
            evaluatedConditions = evalCount,
            matchedConditions = matchCount,
            missingFields = missing.distinct(),
            passedConditions = passed,
            failedConditions = failed
        )
    }

    private fun evalCondition(c: RuleCondition, history: List<TelemetrySnapshot>): Pair<Boolean, String>? =
        when (c) {
            is NumericCondition -> evalNumeric(c, history)
            is EnumCondition -> evalEnum(c, history)
            is BooleanCondition -> evalBoolean(c, history)
        }

    private fun evalNumeric(c: NumericCondition, history: List<TelemetrySnapshot>): Pair<Boolean, String>? {
        val current = history.last()
        val curVal = current.numericValues[c.field.name]?.takeIf { it.isFinite() } ?: return null
        if (!c.value.isFinite()) return null

        return when (c.op) {
            NumericOp.DELTA_GTE, NumericOp.DELTA_LTE -> {
                if (c.lookbackScans <= 0) return null
                val past = snapshotAt(history, c.lookbackScans) ?: return null
                val pastVal = past.numericValues[c.field.name]?.takeIf { it.isFinite() } ?: return null
                val delta = curVal - pastVal
                val ok = if (c.op == NumericOp.DELTA_GTE) delta >= c.value else delta <= c.value
                ok to "${c.field.name} Δ(${c.lookbackScans}b)=${formatCompactNumber(delta)} ${c.op.displaySymbol()} ${formatCompactNumber(c.value)}"
            }
            else -> {
                val target = snapshotAt(history, c.lookbackScans.coerceAtLeast(0)) ?: return null
                val valToCheck = target.numericValues[c.field.name]?.takeIf { it.isFinite() } ?: return null
                val ok = when (c.op) {
                    NumericOp.GT -> valToCheck > c.value
                    NumericOp.GTE -> valToCheck >= c.value
                    NumericOp.LT -> valToCheck < c.value
                    NumericOp.LTE -> valToCheck <= c.value
                    NumericOp.EQ -> abs(valToCheck - c.value) <= 1e-9
                    NumericOp.DELTA_GTE, NumericOp.DELTA_LTE -> return null
                }
                ok to "${c.field.name}=${formatCompactNumber(valToCheck)} ${c.op.displaySymbol()} ${formatCompactNumber(c.value)}"
            }
        }
    }

    private fun evalEnum(c: EnumCondition, history: List<TelemetrySnapshot>): Pair<Boolean, String>? {
        val curVal = history.last().enumValues[c.field.name]?.takeIf { it.isNotBlank() } ?: return null
        return when (c.op) {
            EnumOp.EQ -> {
                val ok = curVal.equals(c.value, ignoreCase = true)
                ok to "${c.field.name}=$curVal == ${c.value}"
            }
            EnumOp.NEQ -> {
                val ok = !curVal.equals(c.value, ignoreCase = true)
                ok to "${c.field.name}=$curVal != ${c.value}"
            }
            EnumOp.BECAME -> {
                if (c.lookbackScans <= 0) return null
                val past = snapshotAt(history, c.lookbackScans) ?: return null
                val pastVal = past.enumValues[c.field.name]?.takeIf { it.isNotBlank() } ?: return null
                val ok = curVal.equals(c.value, ignoreCase = true) && !pastVal.equals(c.value, ignoreCase = true)
                ok to "${c.field.name}: $pastVal→$curVal (became ${c.value})"
            }
            EnumOp.CHANGED_FROM_TO -> {
                val from = c.fromValue?.takeIf { it.isNotBlank() } ?: return null
                if (c.lookbackScans <= 0) return null
                val past = snapshotAt(history, c.lookbackScans) ?: return null
                val pastVal = past.enumValues[c.field.name]?.takeIf { it.isNotBlank() } ?: return null
                val ok = pastVal.equals(from, ignoreCase = true) && curVal.equals(c.value, ignoreCase = true)
                ok to "${c.field.name}: $pastVal→$curVal (want $from→${c.value})"
            }
        }
    }

    private fun evalBoolean(c: BooleanCondition, history: List<TelemetrySnapshot>): Pair<Boolean, String>? {
        val curVal = history.last().booleanValues[c.field.name] ?: return null
        return when (c.op) {
            BooleanOp.IS -> {
                val ok = curVal == c.value
                ok to "${c.field.name}=$curVal IS ${c.value}"
            }
            BooleanOp.BECAME -> {
                if (c.lookbackScans <= 0) return null
                val past = snapshotAt(history, c.lookbackScans) ?: return null
                val pastVal = past.booleanValues[c.field.name] ?: return null
                val ok = curVal == c.value && pastVal != c.value
                ok to "${c.field.name}: $pastVal→$curVal (became ${c.value})"
            }
        }
    }

    private fun snapshotAt(history: List<TelemetrySnapshot>, lookbackScans: Int): TelemetrySnapshot? {
        if (lookbackScans < 0 || lookbackScans >= history.size) return null
        return history[history.size - 1 - lookbackScans]
    }
}

internal fun formatCompactNumber(v: Double): String {
    if (!v.isFinite()) return "?"
    val av = abs(v)
    return when {
        av >= 100.0 -> String.format(Locale.US, "%.1f", v)
        av >= 1.0 -> String.format(Locale.US, "%.2f", v)
        av >= 0.01 -> String.format(Locale.US, "%.4f", v)
        else -> formatPlainNumber(v)
    }
}
