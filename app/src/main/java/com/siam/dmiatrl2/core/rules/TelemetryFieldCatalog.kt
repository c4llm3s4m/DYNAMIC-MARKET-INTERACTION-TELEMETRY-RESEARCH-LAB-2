package com.siam.dmiatrl2.core.rules

/**
 * UI and pruning categories for rule-compatible telemetry measurements.
 * Used by Visual Builder (Method 2) and Telemetry-Based Creation (Method 3).
 */
enum class TelemetryCategory(val label: String) {
    PRICE_STRUCTURE("Price / Structure"),
    OI_POSITIONING("OI / Positioning"),
    ORDER_FLOW("Order Flow"),
    CAMPAIGN_CARD8("Campaign / Card 8"),
    CONTEXT("Context & Flags")
}

data class TelemetryFieldSpec(
    val id: String,
    val label: String,
    val type: FieldValueType,
    val category: TelemetryCategory,
    val minHint: Double = 0.0,
    val maxHint: Double = 100.0,
    val enumOptions: List<String> = emptyList(),
    val unit: String = ""
)

/**
 * Scanner `TelemetryCatalog`-compatible field registry with exact case-sensitive
 * enum strings verified directly against PerpRadarScanner engines (read-only).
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
        // Price / Structure
        TelemetryFieldSpec("LIVE_PRICE", "Live Price", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, 0.0, 150_000.0),
        TelemetryFieldSpec("STRUCT", "Structural Score", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, 0.0, 100.0),
        TelemetryFieldSpec("TACT", "Tactical Score", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, 0.0, 100.0),
        TelemetryFieldSpec("SR_RANGE_POS_50", "S/R Range Pos (50b)", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, 0.0, 1.0),
        TelemetryFieldSpec("SR_RANGE_POS_20", "S/R Range Pos (20b)", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, 0.0, 1.0),
        TelemetryFieldSpec("SR_DIST_TO_LOW_20_PCT", "Dist to Low (20b) %", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, -5.0, 30.0, unit = "%"),
        TelemetryFieldSpec("CLOSED_5M_SR_RANGE_POS_50", "S/R Range Pos 50b (5m)", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, 0.0, 1.0),
        TelemetryFieldSpec("CLOSED_5M_SR_DIST_TO_LOW_20_PCT", "Dist to Low 20b (5m) %", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, -5.0, 30.0, unit = "%"),
        TelemetryFieldSpec("RANGE_WIDTH_20_PCT", "Range Width 20b %", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, 0.0, 30.0, unit = "%"),
        TelemetryFieldSpec("RET_1_PCT", "Closed 1-Bar Ret %", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, -10.0, 10.0, unit = "%"),
        TelemetryFieldSpec("LATEST_MOVE_PCT", "Latest Raw Move %", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, -10.0, 10.0, unit = "%"),
        TelemetryFieldSpec("CHANGE_24H_PCT", "24h Change %", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, -50.0, 50.0, unit = "%"),
        TelemetryFieldSpec("PAZ_BLEND_AB", "PAZ Blend A+B", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, -1.0, 1.0),

        // OI / Positioning
        TelemetryFieldSpec("INV", "Inventory Score", FieldValueType.NUMBER, TelemetryCategory.OI_POSITIONING, 0.0, 100.0),
        TelemetryFieldSpec("CROWD", "Crowding Risk", FieldValueType.NUMBER, TelemetryCategory.OI_POSITIONING, 0.0, 100.0),
        TelemetryFieldSpec("OI_DELTA_PCT", "OI Δ%", FieldValueType.NUMBER, TelemetryCategory.OI_POSITIONING, -15.0, 15.0, unit = "%"),
        TelemetryFieldSpec("OI_20B_PCT", "OI 20b Δ%", FieldValueType.NUMBER, TelemetryCategory.OI_POSITIONING, -30.0, 30.0, unit = "%"),
        TelemetryFieldSpec("CLOSED_5M_OI_DELTA_PCT", "Closed OI Δ% (5m)", FieldValueType.NUMBER, TelemetryCategory.OI_POSITIONING, -15.0, 15.0, unit = "%"),
        TelemetryFieldSpec("CLOSED_5M_OI_20B_PCT", "Closed OI 20b Δ% (5m)", FieldValueType.NUMBER, TelemetryCategory.OI_POSITIONING, -30.0, 30.0, unit = "%"),
        TelemetryFieldSpec("SMPE_RATIO", "SMPE Capital Ratio", FieldValueType.NUMBER, TelemetryCategory.OI_POSITIONING, 0.1, 5.0),
        TelemetryFieldSpec("OI_DELTA_STREAK_SCANS", "OI Δ Streak (Scans)", FieldValueType.NUMBER, TelemetryCategory.OI_POSITIONING, -20.0, 20.0),
        TelemetryFieldSpec("MARK_INDEX_BASIS", "Mark/Index Basis %", FieldValueType.NUMBER, TelemetryCategory.OI_POSITIONING, -2.0, 2.0, unit = "%"),
        TelemetryFieldSpec("FUNDING_RATE", "Funding Rate %", FieldValueType.NUMBER, TelemetryCategory.OI_POSITIONING, -0.5, 0.5, unit = "%"),
        TelemetryFieldSpec("OI_REGIME", "OI Active Regime", FieldValueType.ENUM, TelemetryCategory.OI_POSITIONING, enumOptions = OI_ACTIVE_REGIMES),
        TelemetryFieldSpec("OI_20B_REGIME", "OI 20b Regime", FieldValueType.ENUM, TelemetryCategory.OI_POSITIONING, enumOptions = OI_20B_REGIMES),

        // Order Flow
        TelemetryFieldSpec("DELTA_PCT", "Order Flow Δ%", FieldValueType.NUMBER, TelemetryCategory.ORDER_FLOW, -100.0, 100.0, unit = "%"),
        TelemetryFieldSpec("CLOSED_DELTA_PCT", "Closed Flow Δ%", FieldValueType.NUMBER, TelemetryCategory.ORDER_FLOW, -100.0, 100.0, unit = "%"),
        TelemetryFieldSpec("BUY_SHARE_PCT", "Buy Share %", FieldValueType.NUMBER, TelemetryCategory.ORDER_FLOW, 0.0, 100.0, unit = "%"),
        TelemetryFieldSpec("SELL_SHARE_PCT", "Sell Share %", FieldValueType.NUMBER, TelemetryCategory.ORDER_FLOW, 0.0, 100.0, unit = "%"),
        TelemetryFieldSpec("EFFORT_RATIO", "Effort Ratio", FieldValueType.NUMBER, TelemetryCategory.ORDER_FLOW, 0.0, 10.0),
        TelemetryFieldSpec("BAR_ELAPSED_RATIO", "Bar Elapsed Ratio", FieldValueType.NUMBER, TelemetryCategory.ORDER_FLOW, 0.0, 1.0),
        TelemetryFieldSpec("EFFORT_PACE", "Effort Pace", FieldValueType.NUMBER, TelemetryCategory.ORDER_FLOW, 0.0, 10.0),
        TelemetryFieldSpec("CLOSED_EFFORT_RATIO", "Closed Effort Ratio", FieldValueType.NUMBER, TelemetryCategory.ORDER_FLOW, 0.0, 10.0),
        TelemetryFieldSpec("MAX_CLOSED_EFFORT_RATIO_20", "Max Closed Effort (20b)", FieldValueType.NUMBER, TelemetryCategory.ORDER_FLOW, 0.0, 10.0),
        TelemetryFieldSpec("FLOW_REGIME", "Order Flow Regime", FieldValueType.ENUM, TelemetryCategory.ORDER_FLOW, enumOptions = FLOW_REGIMES),

        // Campaign / Card 8
        TelemetryFieldSpec("TRADE", "Tradeability Score", FieldValueType.NUMBER, TelemetryCategory.CAMPAIGN_CARD8, 0.0, 100.0),
        TelemetryFieldSpec("CONFIRMED_STAGE", "Confirmed Stage", FieldValueType.ENUM, TelemetryCategory.CAMPAIGN_CARD8, enumOptions = CONFIRMED_STAGES),
        TelemetryFieldSpec("BEAR_SUB_STAGE", "Bear Sub-Stage", FieldValueType.ENUM, TelemetryCategory.CAMPAIGN_CARD8, enumOptions = BEAR_SUB_STAGES),
        TelemetryFieldSpec("CONSENSUS", "Flow Consensus", FieldValueType.ENUM, TelemetryCategory.CAMPAIGN_CARD8, enumOptions = CONSENSUS_STATES),
        TelemetryFieldSpec("INTENT", "Market Intent", FieldValueType.ENUM, TelemetryCategory.CAMPAIGN_CARD8, enumOptions = INTENT_STATES),
        TelemetryFieldSpec("TRADEABILITY_TIER", "Tradeability Tier", FieldValueType.ENUM, TelemetryCategory.CAMPAIGN_CARD8, enumOptions = TRADEABILITY_TIERS),

        // Context & Boolean Flags
        TelemetryFieldSpec("VOL_SCALE", "VALT Vol Scale", FieldValueType.NUMBER, TelemetryCategory.CONTEXT, 0.0, 5.0),
        TelemetryFieldSpec("RAW_INTENSITY", "VALT Raw Intensity %", FieldValueType.NUMBER, TelemetryCategory.CONTEXT, 0.0, 10.0, unit = "%"),
        TelemetryFieldSpec("QUOTE_VOL_24H", "24h Quote Volume", FieldValueType.NUMBER, TelemetryCategory.CONTEXT, 0.0, 10_000_000_000.0),
        TelemetryFieldSpec("IS_CLEAN_BULL", "Clean Early Bull", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("IS_CLEAN_BEAR", "Clean Early Bear", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("IS_A_PLUS_LONG", "A+ Long Signal", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("IS_A_PLUS_SHORT", "A+ Short Signal", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("IS_NEAR_EARLY_BULL", "Near Early Bull", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("IS_CHOPPY", "Choppy Market", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("IS_DEAD_MARKET", "VALT Dead Market", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("LONG_TRAP", "Long Trap Flag", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("SHORT_TRAP", "Short Trap Flag", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("LEVERAGED_STANDOFF", "Leveraged Standoff", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("IS_LEVERAGED_STANDOFF", "Leveraged Standoff (Card8)", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("SQUEEZE_RISK", "Squeeze Risk Flag", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT),
        TelemetryFieldSpec("HAS_SQUEEZE_RISK", "Has Squeeze Risk", FieldValueType.BOOLEAN, TelemetryCategory.CONTEXT)
    )

    private val BY_ID: Map<String, TelemetryFieldSpec> = ALL.associateBy { it.id }

    /**
     * Fields kept visible in Method 3 drafts for optional opt-in, but unchecked by default:
     * - `LIVE_PRICE` / `QUOTE_VOL_24H`: absolute scale locks incompatible with cross-symbol testing.
     * - `BUY_SHARE_PCT` / `SELL_SHARE_PCT`: algebraic duplicates of `DELTA_PCT` (`50 ± Δ/2`).
     */
    val DEFAULT_DISABLED_IN_METHOD3: Set<String> = setOf(
        "LIVE_PRICE",
        "QUOTE_VOL_24H",
        "BUY_SHARE_PCT",
        "SELL_SHARE_PCT"
    )

    val QUIET_DEFAULT_ENUM_VALUES: Set<String> = setOf("NONE", "NEUTRAL")

    fun find(fieldId: String): TelemetryFieldSpec? = BY_ID[fieldId]

    fun byCategory(): Map<TelemetryCategory, List<TelemetryFieldSpec>> =
        TelemetryCategory.entries.associateWith { cat -> ALL.filter { it.category == cat } }

    fun isRuleCompatible(fieldId: String): Boolean = fieldId in BY_ID

    /**
     * True for low-information "quiet market" defaults (`boolean == false` or `NONE`/`NEUTRAL` enums)
     * that ~80–100% of bars satisfy automatically — used by Method 3's one-tap Prune Quiet helper.
     */
    fun isQuietDefaultCondition(c: RuleCondition): Boolean = when (c.fieldType) {
        FieldValueType.BOOLEAN -> c.booleanValue == false
        FieldValueType.ENUM -> c.op == ConditionOp.EQ &&
            c.enumValue?.trim()?.uppercase() in QUIET_DEFAULT_ENUM_VALUES
        FieldValueType.NUMBER -> false
    }

    /**
     * Unit-aware default `[min, max]` band for Method 3 numeric drafts.
     * Prevents raw relative `±5%` from collapsing near-zero oscillators (e.g., `OI_DELTA_PCT = -0.34%`).
     */
    fun defaultBandFor(fieldId: String, value: Double): Pair<Double, Double> {
        fun clampBand(delta: Double, loBound: Double? = null, hiBound: Double? = null): Pair<Double, Double> {
            val lo = loBound?.let { (value - delta).coerceAtLeast(it) } ?: (value - delta)
            val hi = hiBound?.let { (value + delta).coerceAtMost(it) } ?: (value + delta)
            return if (lo <= hi) lo to hi else hi to lo
        }
        return when (fieldId) {
            "STRUCT", "TACT", "INV", "CROWD", "TRADE", "BUY_SHARE_PCT", "SELL_SHARE_PCT" ->
                clampBand(5.0, 0.0, 100.0)
            "SR_RANGE_POS_50", "SR_RANGE_POS_20", "CLOSED_5M_SR_RANGE_POS_50", "BAR_ELAPSED_RATIO" ->
                clampBand(0.10, 0.0, 1.0)
            "PAZ_BLEND_AB" ->
                clampBand(0.15, -1.0, 1.0)
            "OI_DELTA_PCT", "CLOSED_5M_OI_DELTA_PCT", "RET_1_PCT", "LATEST_MOVE_PCT",
            "SR_DIST_TO_LOW_20_PCT", "CLOSED_5M_SR_DIST_TO_LOW_20_PCT" ->
                clampBand(0.25)
            "OI_20B_PCT", "CLOSED_5M_OI_20B_PCT", "RANGE_WIDTH_20_PCT" ->
                clampBand(0.50)
            "DELTA_PCT", "CLOSED_DELTA_PCT" ->
                clampBand(5.0, -100.0, 100.0)
            "CHANGE_24H_PCT" ->
                clampBand(2.0)
            "MARK_INDEX_BASIS", "FUNDING_RATE" ->
                clampBand(0.02)
            "OI_DELTA_STREAK_SCANS" ->
                clampBand(1.0)
            "SMPE_RATIO", "EFFORT_RATIO", "EFFORT_PACE", "CLOSED_EFFORT_RATIO", "MAX_CLOSED_EFFORT_RATIO_20" ->
                clampBand(maxOf(kotlin.math.abs(value) * 0.15, 0.15), 0.0, null)
            "VOL_SCALE", "RAW_INTENSITY" ->
                clampBand(maxOf(kotlin.math.abs(value) * 0.15, 0.05), 0.0, null)
            else ->
                clampBand(maxOf(kotlin.math.abs(value) * 0.05, 1e-6))
        }
    }

    fun allowedOperatorsFor(type: FieldValueType): List<ConditionOp> = when (type) {
        FieldValueType.NUMBER -> listOf(
            ConditionOp.GT,
            ConditionOp.GTE,
            ConditionOp.LT,
            ConditionOp.LTE,
            ConditionOp.EQ,
            ConditionOp.NEQ,
            ConditionOp.BETWEEN,
            ConditionOp.APPROX_EQ
        )
        FieldValueType.ENUM -> listOf(
            ConditionOp.EQ,
            ConditionOp.NEQ,
            ConditionOp.IN
        )
        FieldValueType.BOOLEAN -> listOf(
            ConditionOp.EQ
        )
    }
}
