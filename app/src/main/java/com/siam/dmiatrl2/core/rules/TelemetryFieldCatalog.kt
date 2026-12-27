package com.siam.dmiatrl2.core.rules

import kotlin.math.abs

/**
 * Scanner card-aligned categories for the lean capture picker & Visual Builder.
 */
enum class TelemetryCategory(val label: String) {
    CARD_3_SMPE("Card 3 (SMPE)"),
    CARD_6_OI_CARRY("Card 6 (OI & Carry)"),
    CARD_7_ORDER_FLOW("Card 7 (Order Flow)"),
    CARD_8_CONSENSUS("Card 8 (Flow Consensus)"),
    VALT("VALT (Volatility)"),
    STAGE_FLAGS("Stage & Flags"),
    ROW_CONTEXT("Row Context")
}

/** Lean 1-tap starter presets for opt-in telemetry rule capture (4–6 headline fields). */
enum class LeanRulePreset(val label: String, val description: String) {
    CORE_V5("Core V5", "Stage, OI Regime, Flow Regime, STRUCT, TACT, Dead Market"),
    OI_FLOW("OI + Flow", "OI Δ%, OI Regime, Delta%, Flow Regime, SMPE Ratio"),
    STAGE_TRAPS("Stage + Traps", "Stage, Intent, Tier + active trap/squeeze flags")
}

data class TelemetryFieldSpec(
    val id: String,
    val label: String,
    val type: FieldValueType,
    val category: TelemetryCategory,
    val minHint: Double = 0.0,
    val maxHint: Double = 100.0,
    val enumOptions: List<String> = emptyList(),
    val unit: String = "",
    /** Alias duplicates stay accepted in JSON validation/evaluation but hidden from presets & pickers. */
    val hiddenFromPicker: Boolean = false
)

/**
 * Exact 43-field Scanner-parity Rule DSL catalog:
 * - Numeric: 22
 * - Enum: 8
 * - Boolean: 13 (including 2 hidden alias duplicates: `HAS_SQUEEZE_RISK`, `IS_LEVERAGED_STANDOFF`)
 *
 * DMIATRL2-only extras (`BUY_SHARE_PCT`, `SELL_SHARE_PCT`, `SR_RANGE_POS_*`,
 * `RANGE_WIDTH_20_PCT`, `RET_1_PCT`, `CLOSED_DELTA_PCT`, `MAX_CLOSED_EFFORT_RATIO_20`, etc.)
 * are intentionally excluded from rule JSON generation and validation.
 */
object TelemetryFieldCatalog {

    val OI_ACTIVE_REGIMES = listOf(
        "NEW LONGS",
        "NEW SHORTS",
        "SHORT EXIT",
        "LONG EXIT",
        "NEUTRAL"
    )

    val OI_20B_REGIMES = listOf(
        "NEW LONG EXPANSION",
        "NEW SHORT EXPANSION",
        "SHORT COVERING RALLY",
        "LONG LIQUIDATION CASCADE",
        "BALANCED OI TRAJECTORY"
    )

    val FLOW_REGIMES = listOf(
        "EXPANSIVE BUYING",
        "ASK ABSORPTION",
        "SHORT TRAP",
        "THIN-ASK DRIFT",
        "EXPANSIVE SELLING",
        "BID ABSORPTION",
        "LONG TRAP",
        "THIN-BID DROP",
        "BALANCED FLOW"
    )

    val CONFIRMED_STAGES = listOf(
        "EARLY BULL",
        "ESTABLISHED BULL",
        "LATE-STAGE BULL",
        "BULL EXHAUSTION",
        "DISTRIBUTION",
        "EARLY / ESTABLISHED BEAR",
        "LATE-STAGE BEAR / SQUEEZE RISK",
        "RANGEBOUND / ROTATION"
    )

    val BEAR_SUB_STAGES = listOf(
        "NONE",
        "EARLY_BEAR",
        "ESTABLISHED_BEAR"
    )

    val CONSENSUS_STATES = listOf(
        "SMART MONEY DOMINANCE",
        "LONG TRAP",
        "SHORT TRAP",
        "BULLISH ABSORPTION TRAP",
        "BEARISH DISTRIBUTION WALL",
        "STRONG BULLISH CONTINUATION",
        "STRONG BEARISH CONTINUATION",
        "LONG LIQUIDATION CASCADE",
        "CAPITULATION REVERSAL",
        "SHORT SQUEEZE",
        "DISTRIBUTION",
        "ACCUMULATION",
        "NEUTRAL"
    )

    val INTENT_STATES = listOf(
        "SHORT SQUEEZE",
        "LONG LIQUIDATION",
        "BULL TRAP FORMING",
        "BEAR TRAP FORMING",
        "INITIATIVE BUYING",
        "INITIATIVE SHORTING",
        "INITIATIVE BUYING (UNCONFIRMED)",
        "INITIATIVE SHORTING (UNCONFIRMED)",
        "INVENTORY TRANSFER",
        "PROFIT TAKING",
        "SHORT COVERING",
        "NEUTRAL AUCTION"
    )

    val TRADEABILITY_TIERS = listOf(
        "PREMIUM",
        "GOOD",
        "CHOPPY",
        "VERY POOR",
        "DO NOT TOUCH"
    )

    val ALL: List<TelemetryFieldSpec> = listOf(
        // Card 3 (SMPE) — 1
        TelemetryFieldSpec("SMPE_RATIO", "SMPE Capital Ratio", FieldValueType.NUMBER, TelemetryCategory.CARD_3_SMPE, 0.1, 5.0),

        // Card 6 (OI & Carry) — 7
        TelemetryFieldSpec("OI_DELTA_PCT", "OI Δ%", FieldValueType.NUMBER, TelemetryCategory.CARD_6_OI_CARRY, -15.0, 15.0, unit = "%"),
        TelemetryFieldSpec("OI_20B_PCT", "OI 20b Δ%", FieldValueType.NUMBER, TelemetryCategory.CARD_6_OI_CARRY, -30.0, 30.0, unit = "%"),
        TelemetryFieldSpec("OI_DELTA_STREAK_SCANS", "OI Δ Streak (Scans)", FieldValueType.NUMBER, TelemetryCategory.CARD_6_OI_CARRY, -20.0, 20.0),
        TelemetryFieldSpec("MARK_INDEX_BASIS", "Mark/Index Basis %", FieldValueType.NUMBER, TelemetryCategory.CARD_6_OI_CARRY, -2.0, 2.0, unit = "%"),
        TelemetryFieldSpec("FUNDING_RATE", "Funding Rate %", FieldValueType.NUMBER, TelemetryCategory.CARD_6_OI_CARRY, -0.5, 0.5, unit = "%"),
        TelemetryFieldSpec("OI_REGIME", "OI Active Regime", FieldValueType.ENUM, TelemetryCategory.CARD_6_OI_CARRY, enumOptions = OI_ACTIVE_REGIMES),
        TelemetryFieldSpec("OI_20B_REGIME", "OI 20b Regime", FieldValueType.ENUM, TelemetryCategory.CARD_6_OI_CARRY, enumOptions = OI_20B_REGIMES),

        // Card 7 (Order Flow) — 5
        TelemetryFieldSpec("DELTA_PCT", "Order Flow Δ%", FieldValueType.NUMBER, TelemetryCategory.CARD_7_ORDER_FLOW, -100.0, 100.0, unit = "%"),
        TelemetryFieldSpec("EFFORT_RATIO", "Effort Ratio", FieldValueType.NUMBER, TelemetryCategory.CARD_7_ORDER_FLOW, 0.0, 10.0),
        TelemetryFieldSpec("EFFORT_PACE", "Effort Pace", FieldValueType.NUMBER, TelemetryCategory.CARD_7_ORDER_FLOW, 0.0, 10.0),
        TelemetryFieldSpec("CLOSED_EFFORT_RATIO", "Closed Effort Ratio", FieldValueType.NUMBER, TelemetryCategory.CARD_7_ORDER_FLOW, 0.0, 10.0),
        TelemetryFieldSpec("FLOW_REGIME", "Order Flow Regime", FieldValueType.ENUM, TelemetryCategory.CARD_7_ORDER_FLOW, enumOptions = FLOW_REGIMES),

        // Card 8 (Flow Consensus) — 8
        TelemetryFieldSpec("STRUCT", "Structural Score", FieldValueType.NUMBER, TelemetryCategory.CARD_8_CONSENSUS, 0.0, 100.0),
        TelemetryFieldSpec("TACT", "Tactical Score", FieldValueType.NUMBER, TelemetryCategory.CARD_8_CONSENSUS, 0.0, 100.0),
        TelemetryFieldSpec("INV", "Inventory Score", FieldValueType.NUMBER, TelemetryCategory.CARD_8_CONSENSUS, 0.0, 100.0),
        TelemetryFieldSpec("CROWD", "Crowding Risk", FieldValueType.NUMBER, TelemetryCategory.CARD_8_CONSENSUS, 0.0, 100.0),
        TelemetryFieldSpec("TRADE", "Tradeability Score", FieldValueType.NUMBER, TelemetryCategory.CARD_8_CONSENSUS, 0.0, 100.0),
        TelemetryFieldSpec("CONSENSUS", "Flow Consensus", FieldValueType.ENUM, TelemetryCategory.CARD_8_CONSENSUS, enumOptions = CONSENSUS_STATES),
        TelemetryFieldSpec("INTENT", "Market Intent", FieldValueType.ENUM, TelemetryCategory.CARD_8_CONSENSUS, enumOptions = INTENT_STATES),
        TelemetryFieldSpec("TRADEABILITY_TIER", "Tradeability Tier", FieldValueType.ENUM, TelemetryCategory.CARD_8_CONSENSUS, enumOptions = TRADEABILITY_TIERS),

        // VALT (Volatility) — 4
        TelemetryFieldSpec("VOL_SCALE", "VALT Vol Scale", FieldValueType.NUMBER, TelemetryCategory.VALT, 0.0, 5.0),
        TelemetryFieldSpec("RAW_INTENSITY", "VALT Raw Intensity %", FieldValueType.NUMBER, TelemetryCategory.VALT, 0.0, 10.0, unit = "%"),
        TelemetryFieldSpec("LATEST_MOVE_PCT", "Latest Raw Move %", FieldValueType.NUMBER, TelemetryCategory.VALT, -10.0, 10.0, unit = "%"),
        TelemetryFieldSpec("IS_DEAD_MARKET", "VALT Dead Market", FieldValueType.BOOLEAN, TelemetryCategory.VALT),

        // Stage & Flags — 14 (12 visible + 2 hidden alias duplicates)
        TelemetryFieldSpec("CONFIRMED_STAGE", "Confirmed Stage", FieldValueType.ENUM, TelemetryCategory.STAGE_FLAGS, enumOptions = CONFIRMED_STAGES),
        TelemetryFieldSpec("BEAR_SUB_STAGE", "Bear Sub-Stage", FieldValueType.ENUM, TelemetryCategory.STAGE_FLAGS, enumOptions = BEAR_SUB_STAGES),
        TelemetryFieldSpec("IS_CLEAN_BULL", "Clean Early Bull", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS),
        TelemetryFieldSpec("IS_CLEAN_BEAR", "Clean Early Bear", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS),
        TelemetryFieldSpec("IS_A_PLUS_LONG", "A+ Long Signal", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS),
        TelemetryFieldSpec("IS_A_PLUS_SHORT", "A+ Short Signal", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS),
        TelemetryFieldSpec("IS_NEAR_EARLY_BULL", "Near Early Bull", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS),
        TelemetryFieldSpec("IS_CHOPPY", "Choppy Market", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS),
        TelemetryFieldSpec("LONG_TRAP", "Long Trap Flag", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS),
        TelemetryFieldSpec("SHORT_TRAP", "Short Trap Flag", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS),
        TelemetryFieldSpec("LEVERAGED_STANDOFF", "Leveraged Standoff", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS),
        TelemetryFieldSpec("SQUEEZE_RISK", "Squeeze Risk Flag", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS),
        TelemetryFieldSpec("IS_LEVERAGED_STANDOFF", "Leveraged Standoff (Card8)", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS, hiddenFromPicker = true),
        TelemetryFieldSpec("HAS_SQUEEZE_RISK", "Has Squeeze Risk", FieldValueType.BOOLEAN, TelemetryCategory.STAGE_FLAGS, hiddenFromPicker = true),

        // Row Context — 4
        TelemetryFieldSpec("LIVE_PRICE", "Live Price", FieldValueType.NUMBER, TelemetryCategory.ROW_CONTEXT, 0.0, 150_000.0),
        TelemetryFieldSpec("CHANGE_24H_PCT", "24h Change %", FieldValueType.NUMBER, TelemetryCategory.ROW_CONTEXT, -50.0, 50.0, unit = "%"),
        TelemetryFieldSpec("QUOTE_VOL_24H", "24h Quote Volume", FieldValueType.NUMBER, TelemetryCategory.ROW_CONTEXT, 0.0, 10_000_000_000.0),
        TelemetryFieldSpec("BAR_ELAPSED_RATIO", "Bar Elapsed Ratio", FieldValueType.NUMBER, TelemetryCategory.ROW_CONTEXT, 0.0, 1.0)
    )

    val PICKER_FIELDS: List<TelemetryFieldSpec> = ALL.filter { !it.hiddenFromPicker }

    val HIDDEN_ALIAS_FIELDS: Set<String> = ALL.filter { it.hiddenFromPicker }.mapTo(LinkedHashSet()) { it.id }

    private val BY_ID: Map<String, TelemetryFieldSpec> = ALL.associateBy { it.id }

    val CORE_V5_PRESET_IDS: List<String> = listOf(
        "CONFIRMED_STAGE",
        "OI_REGIME",
        "FLOW_REGIME",
        "STRUCT",
        "TACT",
        "IS_DEAD_MARKET"
    )

    val OI_FLOW_PRESET_IDS: List<String> = listOf(
        "OI_DELTA_PCT",
        "OI_REGIME",
        "DELTA_PCT",
        "FLOW_REGIME",
        "SMPE_RATIO"
    )

    fun find(fieldId: String): TelemetryFieldSpec? = BY_ID[fieldId]

    fun numericField(fieldId: String): NumericField? =
        NumericField.entries.firstOrNull { it.name == fieldId }

    fun enumField(fieldId: String): EnumField? =
        EnumField.entries.firstOrNull { it.name == fieldId }

    fun booleanField(fieldId: String): BooleanField? =
        BooleanField.entries.firstOrNull { it.name == fieldId }

    fun byCategory(includeHiddenAliases: Boolean = false): Map<TelemetryCategory, List<TelemetryFieldSpec>> {
        val src = if (includeHiddenAliases) ALL else PICKER_FIELDS
        return TelemetryCategory.entries.associateWith { cat -> src.filter { it.category == cat } }
    }

    fun isRuleCompatible(fieldId: String): Boolean = fieldId in BY_ID

    fun allowedNumericOps(): List<NumericOp> = NumericOp.entries.toList()
    fun allowedEnumOps(): List<EnumOp> = EnumOp.entries.toList()
    fun allowedBooleanOps(): List<BooleanOp> = BooleanOp.entries.toList()

    /**
     * Unit-aware tolerance band used by [LegacyRuleMigrationAdapter] when translating legacy
     * v1 `APPROX_EQ` conditions into Scanner-parity `[GTE(lo), LTE(hi)]` pairs.
     */
    fun legacyApproxBandFor(fieldId: String, value: Double): Pair<Double, Double> {
        fun clampBand(delta: Double, loBound: Double? = null, hiBound: Double? = null): Pair<Double, Double> {
            val lo = loBound?.let { (value - delta).coerceAtLeast(it) } ?: (value - delta)
            val hi = hiBound?.let { (value + delta).coerceAtMost(it) } ?: (value + delta)
            return if (lo <= hi) lo to hi else hi to lo
        }
        return when (fieldId) {
            "STRUCT", "TACT", "INV", "CROWD", "TRADE" -> clampBand(5.0, 0.0, 100.0)
            "BAR_ELAPSED_RATIO" -> clampBand(0.10, 0.0, 1.0)
            "OI_DELTA_PCT", "LATEST_MOVE_PCT" -> clampBand(0.25)
            "OI_20B_PCT" -> clampBand(0.50)
            "DELTA_PCT" -> clampBand(5.0, -100.0, 100.0)
            "CHANGE_24H_PCT" -> clampBand(2.0)
            "MARK_INDEX_BASIS", "FUNDING_RATE" -> clampBand(0.02)
            "OI_DELTA_STREAK_SCANS" -> clampBand(1.0)
            "SMPE_RATIO", "EFFORT_RATIO", "EFFORT_PACE", "CLOSED_EFFORT_RATIO" ->
                clampBand(maxOf(abs(value) * 0.15, 0.15), 0.0, null)
            "VOL_SCALE", "RAW_INTENSITY" ->
                clampBand(maxOf(abs(value) * 0.15, 0.05), 0.0, null)
            else ->
                clampBand(maxOf(abs(value) * 0.05, 1e-6))
        }
    }
}
