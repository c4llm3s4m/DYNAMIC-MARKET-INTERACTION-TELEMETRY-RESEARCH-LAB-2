package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import kotlinx.serialization.Serializable
import java.util.UUID

/** Hypothesis direction declared by the user (not a prediction or outcome). */
@Serializable
enum class RuleDirection(val label: String) {
    BULLISH("BULLISH"),
    BEARISH("BEARISH"),
    NEUTRAL("NEUTRAL")
}

/** Three manual authoring paths sharing one canonical [ResearchRule] model. */
@Serializable
enum class AuthoringPath(val label: String) {
    JSON_EDITOR("JSON Editor"),
    VISUAL_BUILDER("Visual Builder"),
    TELEMETRY_SELECTION("Telemetry Selection")
}

@Serializable
enum class RuleLogicOp {
    AND,
    OR
}

/** Explicit opt-in rule matching mode. Defaults to deterministic [EXACT]. */
@Serializable
enum class RuleMatchMode(val label: String) {
    EXACT("EXACT"),
    SIMILARITY("SIMILARITY")
}

@Serializable
enum class FieldValueType {
    NUMBER,
    ENUM,
    BOOLEAN
}

@Serializable
enum class ConditionOp {
    GT,
    GTE,
    LT,
    LTE,
    EQ,
    NEQ,
    BETWEEN,
    APPROX_EQ,
    DELTA_GTE,
    DELTA_LTE,
    IN
}

@Serializable
data class RuleCondition(
    val id: String = UUID.randomUUID().toString().take(8),
    val fieldId: String,
    val fieldType: FieldValueType,
    val op: ConditionOp,
    val enabled: Boolean = true,
    val numericValue: Double? = null,
    val minValue: Double? = null,
    val maxValue: Double? = null,
    val enumValue: String? = null,
    val enumValues: List<String> = emptyList(),
    val booleanValue: Boolean? = null,
    val lookbackScans: Int = 0
)

@Serializable
data class RuleConditionGroup(
    val id: String = "grp-1",
    val logic: RuleLogicOp = RuleLogicOp.AND,
    val conditions: List<RuleCondition> = emptyList()
)

@Serializable
data class RuleProvenance(
    val source: ObservationProvenance,
    val sourceObservationId: String? = null,
    val relativeStepLabel: String? = null,
    val referenceTimestampMs: Long? = null,
    val symbol: String? = null,
    val timeframe: ChartTimeframe? = null
)

/**
 * Canonical versioned ResearchRule shared by all three manual authoring paths.
 *
 * INVARIANTS:
 * - Always defaults to `enabled = false` (must be explicitly enabled by the user).
 * - Uses Scanner `TelemetryCatalog`-compatible field IDs where supported.
 * - Never includes PaperBot / live-trading execution actions.
 */
@Serializable
data class ResearchRule(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val id: String = UUID.randomUUID().toString(),
    val name: String = "Untitled Rule",
    val revision: Int = 1,
    val enabled: Boolean = false,
    val direction: RuleDirection = RuleDirection.NEUTRAL,
    val authoringPath: AuthoringPath = AuthoringPath.VISUAL_BUILDER,
    val symbolScope: String? = null,
    val timeframeScope: ChartTimeframe? = null,
    val cooldownScans: Int = 3,
    val trackOutcomeMinutes: Int = 60,
    val rootLogic: RuleLogicOp = RuleLogicOp.AND,
    val matchMode: RuleMatchMode = RuleMatchMode.EXACT,
    val minMatchPct: Int = DEFAULT_MIN_MATCH_PCT,
    val groups: List<RuleConditionGroup> = listOf(RuleConditionGroup()),
    val provenance: RuleProvenance? = null,
    val notes: String = "",
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        const val DEFAULT_MIN_MATCH_PCT = 80
        val SIMILARITY_PCT_PRESETS = listOf(60, 70, 75, 80, 90)
    }
}
