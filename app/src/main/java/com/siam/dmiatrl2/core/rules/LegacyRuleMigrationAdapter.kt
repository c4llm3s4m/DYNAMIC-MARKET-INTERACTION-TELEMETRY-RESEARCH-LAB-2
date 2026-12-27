package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Locale
import java.util.UUID

/**
 * Pure-Kotlin non-destructive converter from legacy DMIATRL2 v1 `ResearchRule` JSON
 * into Scanner-parity [TelemetryRule] + separate [ResearchRuleMetadata] + explicit
 * `migrationWarnings`.
 *
 * Safety invariant: any lossy, ambiguous, unsupported, or `SIMILARITY` conversion
 * automatically sets `enabled = false` and appends an explicit human-readable warning.
 */
object LegacyRuleMigrationAdapter {

    private val lenientJson = Json { ignoreUnknownKeys = true }

    data class MigrationResult(
        val record: ResearchRuleRecord,
        val originalJson: String,
        val autoDisabled: Boolean
    )

    fun migrate(rawJson: String): MigrationResult {
        val obj = runCatching { lenientJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
        if (obj == null) {
            val fallback = ResearchRuleRecord(
                rule = TelemetryRule(
                    id = "legacy-${UUID.randomUUID().toString().take(8)}",
                    name = "Unreadable Legacy Rule",
                    enabled = false
                ),
                metadata = ResearchRuleMetadata(
                    migrationWarnings = listOf("Legacy rule JSON could not be parsed; preserved verbatim in rule_json_v1_backup and auto-disabled.")
                )
            )
            return MigrationResult(fallback, rawJson, autoDisabled = true)
        }

        val warnings = ArrayList<String>()
        var forceDisable = false

        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: "legacy-${UUID.randomUUID().toString().take(8)}"
        val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: "Untitled Legacy Rule"
        val origEnabled = obj.bool("enabled") ?: false
        val revision = (obj.int("revision") ?: 1).coerceAtLeast(1)
        val direction = obj.str("direction")?.let { d ->
            RuleDirection.entries.firstOrNull { it.name.equals(d, ignoreCase = true) }
        } ?: RuleDirection.NEUTRAL
        val authoringPath = obj.str("authoringPath")?.let { p ->
            AuthoringPath.entries.firstOrNull { it.name.equals(p, ignoreCase = true) }
        } ?: AuthoringPath.VISUAL_BUILDER
        val symbolScope = obj.str("symbolScope")?.trim()?.takeIf { it.isNotEmpty() }
        val timeframeScope = obj.str("timeframeScope")?.trim()?.takeIf { it.isNotEmpty() }?.let { rawTf ->
            ChartTimeframe.entries.firstOrNull {
                it.name.equals(rawTf, ignoreCase = true) || it.apiValue.equals(rawTf, ignoreCase = true)
            }?.apiValue ?: rawTf
        }
        val cooldownScans = (obj.int("cooldownScans") ?: 3).coerceAtLeast(0)
        val trackOutcomeMinutes = (obj.int("trackOutcomeMinutes") ?: 60).coerceAtLeast(1)
        val rootLogic = obj.str("rootLogic")?.uppercase(Locale.US) ?: "AND"
        val matchMode = obj.str("matchMode")?.uppercase(Locale.US) ?: "EXACT"
        val notes = obj.str("notes").orEmpty()
        val createdAtMs = obj.long("createdAtMs") ?: 0L
        val updatedAtMs = obj.long("updatedAtMs") ?: 0L
        val provenance = parseProvenance(obj["provenance"] as? JsonObject)

        if (matchMode == "SIMILARITY") {
            val pct = obj.int("minMatchPct") ?: 80
            forceDisable = true
            warnings.add("Migrated from SIMILARITY (>=$pct%) to EXACT matching (Scanner-parity); auto-disabled for manual review.")
        }

        val outAll = ArrayList<RuleCondition>()
        val outAny = ArrayList<RuleCondition>()
        var anySlotUsedBy: String? = null

        val groups = (obj["groups"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val multiGroupWithOr = groups.size > 1 && rootLogic == "OR"
        if (multiGroupWithOr) {
            forceDisable = true
            warnings.add("Legacy root OR across ${groups.size} groups cannot be represented identically in flat ConditionGroup(all, any); auto-disabled for manual review.")
        }

        for ((gIdx, grp) in groups.withIndex()) {
            val grpLogic = grp.str("logic")?.uppercase(Locale.US) ?: "AND"
            val conditions = (grp["conditions"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
            val active = conditions.filter { it.bool("enabled") != false }
            if (active.isEmpty()) continue

            if (grpLogic == "OR" && active.size > 1 && anySlotUsedBy != null) {
                forceDisable = true
                warnings.add("Group ${gIdx + 1} (OR) collides with '$anySlotUsedBy' inside flat ConditionGroup.any; auto-disabled for manual review.")
            }

            for (c in active) {
                val fieldId = c.str("fieldId").orEmpty().trim()
                val fieldType = c.str("fieldType")?.uppercase(Locale.US).orEmpty()
                val op = c.str("op")?.uppercase(Locale.US).orEmpty()
                val lookback = (c.int("lookbackScans") ?: 0).coerceAtLeast(0)

                if (!TelemetryFieldCatalog.isRuleCompatible(fieldId)) {
                    forceDisable = true
                    warnings.add("Dropped non-Scanner-catalog field '$fieldId' ($op); auto-disabled for manual review.")
                    continue
                }

                when (fieldType) {
                    "NUMBER" -> {
                        val numField = TelemetryFieldCatalog.numericField(fieldId)
                        if (numField == null) {
                            forceDisable = true
                            warnings.add("Dropped field '$fieldId' (type mismatch with numeric); auto-disabled.")
                            continue
                        }
                        when (op) {
                            "BETWEEN" -> {
                                val loRaw = c.double("minValue")
                                val hiRaw = c.double("maxValue")
                                if (loRaw == null || hiRaw == null || !loRaw.isFinite() || !hiRaw.isFinite()) {
                                    forceDisable = true
                                    warnings.add("Dropped invalid BETWEEN on '$fieldId' (non-finite bounds); auto-disabled.")
                                } else {
                                    val lo = minOf(loRaw, hiRaw)
                                    val hi = maxOf(loRaw, hiRaw)
                                    if (grpLogic == "OR" || rootLogic == "OR") {
                                        forceDisable = true
                                        warnings.add("BETWEEN on '$fieldId' was inside an OR group — cannot nest sub-AND in flat ConditionGroup; auto-disabled.")
                                    } else {
                                        outAll.add(NumericCondition(numField, NumericOp.GTE, lo, lookback))
                                        outAll.add(NumericCondition(numField, NumericOp.LTE, hi, lookback))
                                    }
                                }
                            }
                            "APPROX_EQ" -> {
                                val v = c.double("numericValue")
                                if (v == null || !v.isFinite()) {
                                    forceDisable = true
                                    warnings.add("Dropped invalid APPROX_EQ on '$fieldId'; auto-disabled.")
                                } else if (grpLogic == "OR" || rootLogic == "OR") {
                                    forceDisable = true
                                    warnings.add("APPROX_EQ on '$fieldId' was inside an OR group — cannot nest sub-AND in flat ConditionGroup; auto-disabled.")
                                } else {
                                    val (loRaw, hiRaw) = TelemetryFieldCatalog.legacyApproxBandFor(fieldId, v)
                                    val lo = minOf(loRaw, hiRaw)
                                    val hi = maxOf(loRaw, hiRaw)
                                    outAll.add(NumericCondition(numField, NumericOp.GTE, lo, lookback))
                                    outAll.add(NumericCondition(numField, NumericOp.LTE, hi, lookback))
                                }
                            }
                            "NEQ" -> {
                                forceDisable = true
                                warnings.add("Dropped NumericOp.NEQ on '$fieldId' (unsupported in Scanner-parity rules); auto-disabled.")
                            }
                            "GT", "GTE", "LT", "LTE", "EQ", "DELTA_GTE", "DELTA_LTE" -> {
                                val v = c.double("numericValue")
                                val targetOp = NumericOp.entries.firstOrNull { it.name == op }
                                if (v == null || !v.isFinite() || targetOp == null) {
                                    forceDisable = true
                                    warnings.add("Dropped invalid numeric condition '$fieldId' ($op); auto-disabled.")
                                } else {
                                    val effLb = if ((targetOp == NumericOp.DELTA_GTE || targetOp == NumericOp.DELTA_LTE) && lookback <= 0) 1 else lookback
                                    val cond = NumericCondition(numField, targetOp, v, effLb)
                                    if (grpLogic == "OR") {
                                        anySlotUsedBy = anySlotUsedBy ?: "Group ${gIdx + 1}"
                                        outAny.add(cond)
                                    } else {
                                        outAll.add(cond)
                                    }
                                }
                            }
                            else -> {
                                forceDisable = true
                                warnings.add("Dropped unsupported numeric op '$op' on '$fieldId'; auto-disabled.")
                            }
                        }
                    }

                    "ENUM" -> {
                        val enumField = TelemetryFieldCatalog.enumField(fieldId)
                        if (enumField == null) {
                            forceDisable = true
                            warnings.add("Dropped field '$fieldId' (type mismatch with enum); auto-disabled.")
                            continue
                        }
                        when (op) {
                            "IN" -> {
                                val vals = (c["enumValues"] as? JsonArray)
                                    ?.mapNotNull { it.jsonPrimitive.content.takeIf(String::isNotBlank) }
                                    .orEmpty()
                                when {
                                    vals.isEmpty() -> {
                                        forceDisable = true
                                        warnings.add("Dropped empty IN condition on '$fieldId'; auto-disabled.")
                                    }
                                    vals.size == 1 -> {
                                        val cond = EnumCondition(enumField, EnumOp.EQ, vals.first(), lookbackScans = lookback.coerceAtLeast(1))
                                        if (grpLogic == "OR") {
                                            anySlotUsedBy = anySlotUsedBy ?: "Group ${gIdx + 1}"
                                            outAny.add(cond)
                                        } else {
                                            outAll.add(cond)
                                        }
                                    }
                                    else -> {
                                        if (anySlotUsedBy != null && anySlotUsedBy != "IN:$fieldId") {
                                            forceDisable = true
                                            warnings.add("IN on '$fieldId' collides with '$anySlotUsedBy' inside flat ConditionGroup.any; auto-disabled.")
                                        } else {
                                            anySlotUsedBy = "IN:$fieldId"
                                            vals.forEach { v ->
                                                outAny.add(EnumCondition(enumField, EnumOp.EQ, v, lookbackScans = lookback.coerceAtLeast(1)))
                                            }
                                        }
                                    }
                                }
                            }
                            "EQ", "NEQ", "BECAME", "CHANGED_FROM_TO" -> {
                                val v = c.str("enumValue").orEmpty()
                                val targetOp = EnumOp.entries.firstOrNull { it.name == op }
                                if (v.isBlank() || targetOp == null) {
                                    forceDisable = true
                                    warnings.add("Dropped invalid enum condition '$fieldId' ($op); auto-disabled.")
                                } else {
                                    val cond = EnumCondition(
                                        field = enumField,
                                        op = targetOp,
                                        value = v,
                                        fromValue = c.str("fromValue"),
                                        lookbackScans = lookback.coerceAtLeast(1)
                                    )
                                    if (grpLogic == "OR") {
                                        anySlotUsedBy = anySlotUsedBy ?: "Group ${gIdx + 1}"
                                        outAny.add(cond)
                                    } else {
                                        outAll.add(cond)
                                    }
                                }
                            }
                            else -> {
                                forceDisable = true
                                warnings.add("Dropped unsupported enum op '$op' on '$fieldId'; auto-disabled.")
                            }
                        }
                    }

                    "BOOLEAN" -> {
                        val boolField = TelemetryFieldCatalog.booleanField(fieldId)
                        val bVal = c.bool("booleanValue")
                        if (boolField == null || bVal == null) {
                            forceDisable = true
                            warnings.add("Dropped invalid boolean condition '$fieldId' ($op); auto-disabled.")
                            continue
                        }
                        val cond = when (op) {
                            "EQ", "IS" -> BooleanCondition(boolField, BooleanOp.IS, bVal, lookback.coerceAtLeast(1))
                            "NEQ" -> BooleanCondition(boolField, BooleanOp.IS, !bVal, lookback.coerceAtLeast(1))
                            "BECAME" -> BooleanCondition(boolField, BooleanOp.BECAME, bVal, lookback.coerceAtLeast(1))
                            else -> {
                                forceDisable = true
                                warnings.add("Dropped unsupported boolean op '$op' on '$fieldId'; auto-disabled.")
                                null
                            }
                        }
                        if (cond != null) {
                            if (grpLogic == "OR") {
                                anySlotUsedBy = anySlotUsedBy ?: "Group ${gIdx + 1}"
                                outAny.add(cond)
                            } else {
                                outAll.add(cond)
                            }
                        }
                    }

                    else -> {
                        forceDisable = true
                        warnings.add("Dropped unknown fieldType '$fieldType' on '$fieldId'; auto-disabled.")
                    }
                }
            }
        }

        if (outAll.isEmpty() && outAny.isEmpty()) {
            forceDisable = true
            warnings.add("No convertible active conditions remained after migration; auto-disabled.")
        }

        val tag = name.uppercase(Locale.US).replace(Regex("[^A-Z0-9_]+"), "_").trim('_').take(24).ifBlank { "RESEARCH" }
        val finalEnabled = if (forceDisable) false else origEnabled
        val rule = TelemetryRule(
            id = id,
            name = name,
            enabled = finalEnabled,
            timeframeFilter = timeframeScope,
            cooldownScans = cooldownScans,
            conditions = ConditionGroup(all = outAll, any = outAny),
            actions = listOf(
                RecordEventAction(tag = tag, includeHistoryScans = 10),
                TagEventAction(tag = tag, trackOutcomeMinutes = trackOutcomeMinutes)
            )
        )
        val metadata = ResearchRuleMetadata(
            revision = revision,
            direction = direction,
            authoringPath = authoringPath,
            symbolScope = symbolScope,
            provenance = provenance,
            notes = notes,
            migrationWarnings = warnings,
            createdAtMs = createdAtMs,
            updatedAtMs = updatedAtMs
        )
        return MigrationResult(
            record = ResearchRuleRecord(rule = rule, metadata = metadata),
            originalJson = rawJson,
            autoDisabled = origEnabled && !finalEnabled
        )
    }

    private fun parseProvenance(obj: JsonObject?): RuleProvenance? {
        if (obj == null) return null
        val srcStr = obj.str("source") ?: return null
        val src = ObservationProvenance.entries.firstOrNull { it.name == srcStr } ?: return null
        val tfStr = obj.str("timeframe")
        val tf = tfStr?.let { t ->
            ChartTimeframe.entries.firstOrNull { it.name == t || it.apiValue.equals(t, ignoreCase = true) }
        }
        return RuleProvenance(
            source = src,
            sourceObservationId = obj.str("sourceObservationId"),
            relativeStepLabel = obj.str("relativeStepLabel"),
            referenceTimestampMs = obj.long("referenceTimestampMs"),
            symbol = obj.str("symbol"),
            timeframe = tf
        )
    }

    private fun JsonObject.str(key: String): String? =
        runCatching { this[key]?.jsonPrimitive?.let { if (it.isString) it.content else null } }.getOrNull()

    private fun JsonObject.bool(key: String): Boolean? =
        runCatching { this[key]?.jsonPrimitive?.booleanOrNull }.getOrNull()

    private fun JsonObject.int(key: String): Int? =
        runCatching { this[key]?.jsonPrimitive?.intOrNull }.getOrNull()

    private fun JsonObject.long(key: String): Long? =
        runCatching { this[key]?.jsonPrimitive?.longOrNull }.getOrNull()

    private fun JsonObject.double(key: String): Double? =
        runCatching { this[key]?.jsonPrimitive?.doubleOrNull }.getOrNull()
}
