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
 * Scanner `TelemetryCatalog`-compatible field registry.
 * Only fields listed here are rule-compatible and eligible for auto-selection in Method 3.
 */
object TelemetryFieldCatalog {

    val ALL: List<TelemetryFieldSpec> = listOf(
        // Price / Structure
        TelemetryFieldSpec("LIVE_PRICE", "Live Price", FieldValueType.NUMBER, TelemetryCategory.PRICE_STRUCTURE, 0.0, 200_000.0),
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
        TelemetryFieldSpec(
            "OI_REGIME", "OI Active Regime", FieldValueType.ENUM, TelemetryCategory.OI_POSITIONING,
            enumOptions = listOf("LONG BUILDUP", "SHORT BUILDUP", "LONG UNWIND", "SHORT COVER", "NEUTRAL")
        ),
        TelemetryFieldSpec(
            "OI_20B_REGIME", "OI 20b Regime", FieldValueType.ENUM, TelemetryCategory.OI_POSITIONING,
            enumOptions = listOf("LONG BUILDUP", "SHORT BUILDUP", "LONG UNWIND", "SHORT COVER", "NEUTRAL")
        ),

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
        TelemetryFieldSpec(
            "FLOW_REGIME", "Order Flow Regime", FieldValueType.ENUM, TelemetryCategory.ORDER_FLOW,
            enumOptions = listOf("ACCUMULATION", "DISTRIBUTION", "BREAKOUT", "ABSORPTION", "SHORT TRAP", "LONG TRAP", "NEUTRAL")
        ),

        // Campaign / Card 8
        TelemetryFieldSpec("TRADE", "Tradeability Score", FieldValueType.NUMBER, TelemetryCategory.CAMPAIGN_CARD8, 0.0, 100.0),
        TelemetryFieldSpec(
            "CONFIRMED_STAGE", "Confirmed Stage", FieldValueType.ENUM, TelemetryCategory.CAMPAIGN_CARD8,
            enumOptions = listOf("EARLY_BULL", "BULL_TREND", "ROTATION", "EARLY_BEAR", "BEAR_TREND", "NEUTRAL")
        ),
        TelemetryFieldSpec(
            "BEAR_SUB_STAGE", "Bear Sub-Stage", FieldValueType.ENUM, TelemetryCategory.CAMPAIGN_CARD8,
            enumOptions = listOf("NONE", "BREAKDOWN", "CONTINUATION", "CAPITULATION", "RELIEF")
        ),
        TelemetryFieldSpec(
            "CONSENSUS", "Flow Consensus", FieldValueType.ENUM, TelemetryCategory.CAMPAIGN_CARD8,
            enumOptions = listOf("ALIGNED BULL", "ALIGNED BEAR", "MIXED", "SHORT TRAP", "LONG TRAP", "NEUTRAL")
        ),
        TelemetryFieldSpec(
            "INTENT", "Market Intent", FieldValueType.ENUM, TelemetryCategory.CAMPAIGN_CARD8,
            enumOptions = listOf("AGGRESSIVE BUY", "AGGRESSIVE SELL", "ABSORPTION", "UNWIND", "NEUTRAL")
        ),
        TelemetryFieldSpec(
            "TRADEABILITY_TIER", "Tradeability Tier", FieldValueType.ENUM, TelemetryCategory.CAMPAIGN_CARD8,
            enumOptions = listOf("A", "B", "C", "D")
        ),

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

    fun find(fieldId: String): TelemetryFieldSpec? = BY_ID[fieldId]

    fun byCategory(): Map<TelemetryCategory, List<TelemetryFieldSpec>> =
        TelemetryCategory.entries.associateWith { cat -> ALL.filter { it.category == cat } }

    fun isRuleCompatible(fieldId: String): Boolean = fieldId in BY_ID
}
