package com.siam.dmiatrl2.ui.rules

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.siam.dmiatrl2.core.harvester.RecordedObservationEvent
import com.siam.dmiatrl2.core.harvester.TrajectoryPoint
import com.siam.dmiatrl2.core.harvester.TrajectoryRole
import java.util.Locale

private val BgDark = Color(0xFF0D1117)
private val PanelDark = Color(0xFF131922)
private val BorderDark = Color(0xFF212A36)
private val TextPri = Color(0xFFE6EDF3)
private val TextSec = Color(0xFF9BA6B2)
private val AccentCyan = Color(0xFF38BDF8)
private val BullGreen = Color(0xFF16C784)
private val BearRed = Color(0xFFEA3943)
private val WarnAmber = Color(0xFFF59E0B)

/**
 * Wide Scanner-style selectable pre/post trajectory modal sheet (`t-N ... t0 ... t+N`).
 * Displays core scores, OI/flow, SMPE_RATIO, EFFORT_RATIO, VOL_SCALE, compact boolean flags,
 * and exact missing-field names for the selected row.
 */
@Composable
fun TrajectoryTableDialog(
    event: RecordedObservationEvent,
    onCreateRuleFromRow: (TrajectoryPoint) -> Unit,
    onExportSingleCsv: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val ordered = remember(event.points) { event.points.sortedBy { it.stepOffset } }
    var selectedIdx by remember(event.eventId) { mutableStateOf<Int?>(null) }
    val t0Ms = remember(ordered) { ordered.firstOrNull { it.role == TrajectoryRole.TRIGGER }?.timestampMs ?: event.triggerTimestampMs }
    val hScroll = rememberScrollState()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(BgDark)
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars)
        ) {
            // Sheet Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(PanelDark)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "${event.symbol} · ${event.timeframe.label} Trajectory",
                        color = TextPri, fontSize = 15.sp, fontWeight = FontWeight.Bold
                    )
                    Text(
                        "Status: ${event.recordingStatus.label} · PRE ${ordered.count { it.role == TrajectoryRole.PRE }}/${event.targetPrePoints} · POST ${ordered.count { it.role == TrajectoryRole.POST }}/${event.targetPostPoints} · ${event.provenance.label}",
                        color = TextSec, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                    )
                    if (event.matchMode != null || event.matchedConditions.isNotEmpty() || event.failedConditions.isNotEmpty()) {
                        val pctStr = event.matchPct?.let { String.format(Locale.US, " %.1f%%", it) }.orEmpty()
                        Text(
                            "Match: ${event.matchMode ?: "EXACT"}$pctStr · pass ${event.matchedConditions.size} · fail ${event.failedConditions.size} · miss ${event.missingConditionFields.size}",
                            color = AccentCyan, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace
                        )
                    }
                    if (onExportSingleCsv != null) {
                        OutlinedButton(
                            onClick = onExportSingleCsv,
                            modifier = Modifier.padding(top = 6.dp)
                        ) {
                            Text("Export Single CSV", fontSize = 10.sp, color = AccentCyan)
                        }
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "Close trajectory", tint = TextSec)
                }
            }
            HorizontalDivider(color = BorderDark)

            if (ordered.isEmpty()) {
                Text(
                    "No trajectory observations recorded.",
                    color = TextSec, fontSize = 12.sp,
                    modifier = Modifier.padding(16.dp)
                )
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .horizontalScroll(hScroll)
                ) {
                    // Header row (18 columns)
                    Row(
                        modifier = Modifier
                            .background(PanelDark)
                            .padding(vertical = 6.dp, horizontal = 8.dp)
                    ) {
                        HeaderCell("Step", 44)
                        HeaderCell("Phs", 60)
                        HeaderCell("Δs", 68)
                        HeaderCell("Price", 84)
                        HeaderCell("STR", 38)
                        HeaderCell("TAC", 38)
                        HeaderCell("INV", 38)
                        HeaderCell("CRD", 38)
                        HeaderCell("TRD", 38)
                        HeaderCell("OI%", 56)
                        HeaderCell("FLW%", 56)
                        HeaderCell("SMPE", 48)
                        HeaderCell("EFF", 46)
                        HeaderCell("VOL", 46)
                        HeaderCell("Flags", 82)
                        HeaderCell("Stage", 104)
                        HeaderCell("OI Reg", 106)
                        HeaderCell("Flow Reg", 106)
                    }
                    HorizontalDivider(color = BorderDark)
                    LazyColumn(modifier = Modifier.weight(1f)) {
                        itemsIndexed(ordered) { idx, pt ->
                            val isSel = selectedIdx == idx
                            val roleColor = when (pt.role) {
                                TrajectoryRole.PRE -> TextSec
                                TrajectoryRole.TRIGGER -> AccentCyan
                                TrajectoryRole.POST -> WarnAmber
                            }
                            val rowBg = when {
                                isSel -> AccentCyan.copy(alpha = 0.22f)
                                pt.role == TrajectoryRole.TRIGGER -> AccentCyan.copy(alpha = 0.08f)
                                else -> Color.Transparent
                            }
                            val stepLbl = when {
                                pt.stepOffset == 0 -> "t0"
                                pt.stepOffset > 0 -> "t+${pt.stepOffset}"
                                else -> "t${pt.stepOffset}"
                            }
                            val deltaSec = if (t0Ms > 0L && pt.timestampMs > 0L) (pt.timestampMs - t0Ms) / 1000L else 0L
                            val flags = formatFlagsCompact(pt.booleanValues)
                            Row(
                                modifier = Modifier
                                    .background(rowBg)
                                    .clickable { selectedIdx = idx }
                                    .padding(vertical = 7.dp, horizontal = 8.dp)
                            ) {
                                DataCell(stepLbl, 44, roleColor, bold = true)
                                DataCell(pt.role.label, 60, roleColor)
                                DataCell("${if (deltaSec > 0) "+" else ""}${deltaSec}s", 68, TextSec)
                                DataCell(formatAdaptivePrice(pt.price), 84, TextPri)
                                DataCell(fmtInt(pt.numericValues["STRUCT"]), 38, TextPri)
                                DataCell(fmtInt(pt.numericValues["TACT"]), 38, TextPri)
                                DataCell(fmtInt(pt.numericValues["INV"]), 38, TextPri)
                                DataCell(fmtInt(pt.numericValues["CROWD"]), 38, TextPri)
                                DataCell(fmtInt(pt.numericValues["TRADE"]), 38, TextPri)
                                DataCell(fmtPct(pt.numericValues["OI_DELTA_PCT"]), 56, TextPri)
                                DataCell(fmtPct(pt.numericValues["DELTA_PCT"]), 56, TextPri)
                                DataCell(fmtDec(pt.numericValues["SMPE_RATIO"]), 48, TextPri)
                                DataCell(fmtDec(pt.numericValues["EFFORT_RATIO"]), 46, TextPri)
                                DataCell(fmtDec(pt.numericValues["VOL_SCALE"]), 46, TextPri)
                                DataCell(flags, 82, if (flags == "—") TextSec else BullGreen)
                                DataCell(pt.enumValues["CONFIRMED_STAGE"] ?: "—", 104, TextSec)
                                DataCell(pt.enumValues["OI_REGIME"] ?: "—", 106, TextSec)
                                DataCell(pt.enumValues["FLOW_REGIME"] ?: "—", 106, TextSec)
                            }
                            HorizontalDivider(color = BorderDark.copy(alpha = 0.5f))
                        }
                    }
                }
            }

            // Bottom Selected Row Inspector & Method 3 Trigger
            HorizontalDivider(color = BorderDark)
            Surface(color = PanelDark, modifier = Modifier.fillMaxWidth()) {
                val selPt = selectedIdx?.let { ordered.getOrNull(it) }
                if (selPt != null) {
                    val stepLbl = when {
                        selPt.stepOffset == 0 -> "t0"
                        selPt.stepOffset > 0 -> "t+${selPt.stepOffset}"
                        else -> "t${selPt.stepOffset}"
                    }
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        val provTag = if (selPt.provenance == com.siam.dmiatrl2.core.telemetry.ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED) {
                            "${selPt.provenance.label} (Backfilled)"
                        } else {
                            selPt.provenance.label
                        }
                        Text(
                            "Selected Row: $stepLbl (${selPt.role.label}) · $provTag · ${selPt.numericValues.size} nums · ${selPt.enumValues.size} enums · ${selPt.booleanValues.size} bools",
                            color = if (selPt.provenance == com.siam.dmiatrl2.core.telemetry.ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED) WarnAmber else AccentCyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        val trueBools = selPt.booleanValues.filterValues { it }.keys.sorted()
                        if (trueBools.isNotEmpty()) {
                            Text(
                                "Active Flags: ${trueBools.joinToString(", ")}",
                                color = BullGreen, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                            )
                        }
                        if (selPt.role == TrajectoryRole.TRIGGER && event.matchedConditions.isNotEmpty()) {
                            Text(
                                "Passed (${event.matchedConditions.size}): ${event.matchedConditions.take(6).joinToString("; ")}${if (event.matchedConditions.size > 6) "…" else ""}",
                                color = BullGreen, fontSize = 9.sp, fontFamily = FontFamily.Monospace
                            )
                        }
                        if (selPt.role == TrajectoryRole.TRIGGER && event.failedConditions.isNotEmpty()) {
                            Text(
                                "Failed (${event.failedConditions.size}): ${event.failedConditions.take(4).joinToString("; ")}${if (event.failedConditions.size > 4) "…" else ""}",
                                color = BearRed, fontSize = 9.sp, fontFamily = FontFamily.Monospace
                            )
                        }
                        if (selPt.missingFields.isNotEmpty()) {
                            Text(
                                "Missing (${selPt.missingFields.size}): ${selPt.missingFields.joinToString(", ")}",
                                color = WarnAmber, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace
                            )
                        } else {
                            Text("Missing: none", color = TextSec, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onCreateRuleFromRow(selPt) }) {
                                Text("Create Rule from $stepLbl (Disabled Draft)", fontSize = 11.sp)
                            }
                            TextButton(onClick = onDismiss) { Text("Close", color = TextSec) }
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Tap any row (t-N, t0, t+N) to inspect flags, missing fields, or seed Method 3.",
                            color = TextSec, fontSize = 10.sp, modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onDismiss) { Text("Close", color = AccentCyan) }
                    }
                }
            }
        }
    }
}

private fun formatFlagsCompact(bools: Map<String, Boolean>): String {
    val tags = ArrayList<String>(4)
    if (bools["IS_CLEAN_BULL"] == true) tags.add("CB")
    if (bools["IS_CLEAN_BEAR"] == true) tags.add("CR")
    if (bools["IS_A_PLUS_LONG"] == true) tags.add("A+L")
    if (bools["IS_A_PLUS_SHORT"] == true) tags.add("A+S")
    if (bools["IS_CHOPPY"] == true) tags.add("CHP")
    if (bools["IS_DEAD_MARKET"] == true) tags.add("DM")
    if (bools["IS_LEVERAGED_STANDOFF"] == true) tags.add("LS")
    return if (tags.isEmpty()) "—" else tags.joinToString(" ")
}

@Composable
private fun HeaderCell(text: String, widthDp: Int) {
    Text(
        text = text,
        color = TextSec,
        fontSize = 9.5.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier.width(widthDp.dp)
    )
}

@Composable
private fun DataCell(text: String, widthDp: Int, color: Color, bold: Boolean = false) {
    Text(
        text = text,
        color = color,
        fontSize = 9.5.sp,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        fontFamily = FontFamily.Monospace,
        maxLines = 1,
        modifier = Modifier.width(widthDp.dp)
    )
}

private fun fmtInt(v: Double?): String = v?.let { it.toInt().toString() } ?: "—"
private fun fmtPct(v: Double?): String = v?.let { String.format(Locale.US, "%+.2f", it) } ?: "—"
private fun fmtDec(v: Double?): String = v?.let { String.format(Locale.US, "%.2f", it) } ?: "—"

internal fun formatAdaptivePrice(price: Double?): String {
    if (price == null || !price.isFinite() || price <= 0.0) return "—"
    return when {
        price >= 1_000.0 -> String.format(Locale.US, "%.1f", price)
        price >= 100.0 -> String.format(Locale.US, "%.2f", price)
        price >= 1.0 -> String.format(Locale.US, "%.4f", price)
        price >= 0.01 -> String.format(Locale.US, "%.5f", price)
        else -> String.format(Locale.US, "%.6f", price).trimEnd('0').trimEnd('.')
    }
}
