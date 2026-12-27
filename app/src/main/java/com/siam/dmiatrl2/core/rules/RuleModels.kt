package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.UUID

/** Hypothesis direction declared locally by the user (stored in DMIATRL2 metadata, NOT Scanner rule JSON). */
@Serializable
enum class RuleDirection(val label: String) {
    BULLISH("BULLISH"),
    BEARISH("BEARISH"),
    NEUTRAL("NEUTRAL")
}

/** Three manual authoring paths sharing one canonical [TelemetryRule] model. */
@Serializable
enum class AuthoringPath(val label: String) {
    JSON_EDITOR("JSON Editor"),
    VISUAL_BUILDER("Visual Builder"),
    TELEMETRY_SELECTION("Telemetry Selection")
}

@Serializable
enum class FieldValueType {
    NUMBER,
    ENUM,
    BOOLEAN
}

// ---------------------------------------------------------------------------
// Scanner-parity 43-field Rule DSL enums (verbatim match to PerpRadarScanner)
// ---------------------------------------------------------------------------

@Serializable
enum class NumericField(val label: String) {
    LIVE_PRICE("Live Price"),
    STRUCT("Structural Score"),
    TACT("Tactical Score"),
    INV("Inventory Score"),
    CROWD("Crowding Risk"),
    TRADE("Tradeability Score"),
    OI_DELTA_PCT("OI Δ%"),
    OI_20B_PCT("OI 20b Δ%"),
    SMPE_RATIO("SMPE Capital Ratio"),
    DELTA_PCT("Order Flow Δ%"),
    EFFORT_RATIO("Effort Ratio"),
    VOL_SCALE("VALT Vol Scale"),
    RAW_INTENSITY("VALT Raw Intensity %"),
    LATEST_MOVE_PCT("Latest Raw Move %"),
    CHANGE_24H_PCT("24h Change %"),
    QUOTE_VOL_24H("24h Quote Volume"),
    BAR_ELAPSED_RATIO("Bar Elapsed Ratio"),
    EFFORT_PACE("Effort Pace"),
    CLOSED_EFFORT_RATIO("Closed Effort Ratio"),
    OI_DELTA_STREAK_SCANS("OI Δ Streak (Scans)"),
    MARK_INDEX_BASIS("Mark/Index Basis %"),
    FUNDING_RATE("Funding Rate %")
}

@Serializable
enum class EnumField(val label: String) {
    CONFIRMED_STAGE("Confirmed Stage"),
    BEAR_SUB_STAGE("Bear Sub-Stage"),
    OI_REGIME("OI Active Regime"),
    OI_20B_REGIME("OI 20b Regime"),
    FLOW_REGIME("Order Flow Regime"),
    CONSENSUS("Flow Consensus"),
    INTENT("Market Intent"),
    TRADEABILITY_TIER("Tradeability Tier")
}

@Serializable
enum class BooleanField(val label: String) {
    IS_CLEAN_BULL("Clean Early Bull"),
    IS_CLEAN_BEAR("Clean Early Bear"),
    IS_A_PLUS_LONG("A+ Long Signal"),
    IS_A_PLUS_SHORT("A+ Short Signal"),
    IS_NEAR_EARLY_BULL("Near Early Bull"),
    IS_CHOPPY("Choppy Market"),
    IS_DEAD_MARKET("VALT Dead Market"),
    LONG_TRAP("Long Trap Flag"),
    SHORT_TRAP("Short Trap Flag"),
    LEVERAGED_STANDOFF("Leveraged Standoff"),
    SQUEEZE_RISK("Squeeze Risk Flag"),
    IS_LEVERAGED_STANDOFF("Leveraged Standoff (Card8)"),
    HAS_SQUEEZE_RISK("Has Squeeze Risk")
}

// ---------------------------------------------------------------------------
// Scanner-parity operators & sealed condition/action hierarchies
// ---------------------------------------------------------------------------

@Serializable
enum class NumericOp {
    GT,
    GTE,
    LT,
    LTE,
    EQ,
    DELTA_GTE,
    DELTA_LTE
}

@Serializable
enum class EnumOp {
    EQ,
    NEQ,
    BECAME,
    CHANGED_FROM_TO
}

@Serializable
enum class BooleanOp {
    IS,
    BECAME
}

@Serializable
sealed interface RuleCondition

val RuleCondition.fieldId: String
    get() = when (this) {
        is NumericCondition -> field.name
        is EnumCondition -> field.name
        is BooleanCondition -> field.name
    }

val RuleCondition.fieldType: FieldValueType
    get() = when (this) {
        is NumericCondition -> FieldValueType.NUMBER
        is EnumCondition -> FieldValueType.ENUM
        is BooleanCondition -> FieldValueType.BOOLEAN
    }

@Serializable
@SerialName("numeric")
data class NumericCondition(
    val field: NumericField,
    val op: NumericOp,
    val value: Double,
    val lookbackScans: Int = 0
) : RuleCondition

@Serializable
@SerialName("enum")
data class EnumCondition(
    val field: EnumField,
    val op: EnumOp,
    val value: String,
    val fromValue: String? = null,
    val lookbackScans: Int = 1
) : RuleCondition

@Serializable
@SerialName("boolean")
data class BooleanCondition(
    val field: BooleanField,
    val op: BooleanOp,
    val value: Boolean,
    val lookbackScans: Int = 1
) : RuleCondition

@Serializable
data class ConditionGroup(
    val all: List<RuleCondition> = emptyList(),
    val any: List<RuleCondition> = emptyList()
)

@Serializable
sealed interface RuleAction

@Serializable
@SerialName("alert")
data class AlertAction(
    val title: String,
    val priority: String = "NORMAL"
) : RuleAction

@Serializable
@SerialName("record_event")
data class RecordEventAction(
    val tag: String,
    val includeHistoryScans: Int = 10,
    val preTriggerScans: Int? = null,
    val postTriggerScans: Int? = null
) : RuleAction

@Serializable
@SerialName("tag_event")
data class TagEventAction(
    val tag: String,
    val trackOutcomeMinutes: Int = 30,
    val postTriggerScans: Int? = null
) : RuleAction

/**
 * Pure Scanner-compatible `TelemetryRule` wire format.
 * NO DMIATRL2-only metadata and NO `PaperBotAction` ever appear in this JSON.
 */
@Serializable
data class TelemetryRule(
    val id: String = "rule-${UUID.randomUUID().toString().take(8)}",
    val name: String = "Untitled Rule",
    val enabled: Boolean = false,
    val timeframeFilter: String? = null,
    val cooldownScans: Int = 3,
    val conditions: ConditionGroup = ConditionGroup(),
    val actions: List<RuleAction> = listOf(
        RecordEventAction(tag = "RESEARCH", includeHistoryScans = 10),
        TagEventAction(tag = "RESEARCH", trackOutcomeMinutes = 60)
    )
) {
    /** Resolves strict case-insensitive [ChartTimeframe] scope, or null when unrestricted. */
    fun resolvedTimeframeScope(): ChartTimeframe? = timeframeFilter
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { tf -> ChartTimeframe.entries.firstOrNull { it.apiValue.equals(tf, ignoreCase = true) } }

    /** Effective outcome tracking horizon derived from [TagEventAction], defaulting to 60m. */
    fun effectiveOutcomeHorizonMinutes(): Int = actions
        .filterIsInstance<TagEventAction>()
        .firstOrNull()
        ?.trackOutcomeMinutes
        ?.takeIf { it > 0 }
        ?: 60
}

// ---------------------------------------------------------------------------
// DMIATRL2-local sidecar metadata (stored in SQLite `metadata_json`, NEVER in rule JSON)
// ---------------------------------------------------------------------------

@Serializable
data class RuleProvenance(
    val source: ObservationProvenance,
    val sourceObservationId: String? = null,
    val relativeStepLabel: String? = null,
    val referenceTimestampMs: Long? = null,
    val symbol: String? = null,
    val timeframe: ChartTimeframe? = null
)

@Serializable
data class ResearchRuleMetadata(
    val revision: Int = 1,
    val direction: RuleDirection = RuleDirection.NEUTRAL,
    val authoringPath: AuthoringPath = AuthoringPath.VISUAL_BUILDER,
    /** Null or blank = All Symbols (cross-symbol default). */
    val symbolScope: String? = null,
    val provenance: RuleProvenance? = null,
    val notes: String = "",
    val migrationWarnings: List<String> = emptyList(),
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L
)

/**
 * Combined local record pairing pure Scanner-compatible [TelemetryRule] with
 * DMIATRL2-local [ResearchRuleMetadata].
 */
@Serializable
data class ResearchRuleRecord(
    val rule: TelemetryRule = TelemetryRule(),
    val metadata: ResearchRuleMetadata = ResearchRuleMetadata()
) {
    val id: String get() = rule.id
    val name: String get() = rule.name
    val enabled: Boolean get() = rule.enabled
    val revision: Int get() = metadata.revision
    val direction: RuleDirection get() = metadata.direction
    val authoringPath: AuthoringPath get() = metadata.authoringPath
    val symbolScope: String? get() = metadata.symbolScope
    val timeframeScope: ChartTimeframe? get() = rule.resolvedTimeframeScope()
    val cooldownScans: Int get() = rule.cooldownScans
    val trackOutcomeMinutes: Int get() = rule.effectiveOutcomeHorizonMinutes()
    val migrationWarnings: List<String> get() = metadata.migrationWarnings
}
