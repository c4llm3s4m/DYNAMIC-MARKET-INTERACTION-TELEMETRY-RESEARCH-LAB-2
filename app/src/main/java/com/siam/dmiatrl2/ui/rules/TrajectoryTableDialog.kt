package com.siam.dmiatrl2.ui.rules

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
 * Compact Scanner-style selectable pre/post trajectory table (`t-N ... t0 ... t+N`).
 * Every row is individually selectable to inspect telemetry or seed Method 3.
 */
@Composable
fun TrajectoryTableDialog(
    event: RecordedObservationEvent,
    onCreateRuleFromRow: (TrajectoryPoint) -> Unit,
    onDismiss: () -> Unit
) {
    val ordered = remember(event.points) { event.points.sortedBy { it.stepOffset } }
    var selectedIdx by remember(event.eventId) { mutableStateOf<Int?>(null) }
    val t0Ms = remember(ordered) { ordered.firstOrNull { it.role == TrajectoryRole.TRIGGER }?.timestampMs ?: event.triggerTimestampMs }
    val hScroll = rememberScrollState()

    AlertDialog(
        containerColor = PanelDark,
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(
                    "${event.symbol} · ${event.timeframe.label} Trajectory",
                    color = TextPri, fontSize = 15.sp, fontWeight = FontWeight.Bold
                )
                Text(
                    "Status: ${event.recordingStatus.label} · PRE ${ordered.count { it.role == TrajectoryRole.PRE }}/${event.targetPrePoints} · POST ${ordered.count { it.role == TrajectoryRole.POST }}/${event.targetPostPoints} · ${event.provenance.label}",
                    color = TextSec, fontSize = 10.sp, fontFamily = FontFamily.Monospace
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (ordered.isEmpty()) {
                    Text("No trajectory observations recorded.", color = TextSec, fontSize = 12.sp)
                } else {
                    Column(modifier = Modifier.fillMaxWidth().horizontalScroll(hScroll)) {
                        // Header row
                        Row(
                            modifier = Modifier.background(BgDark).padding(vertical = 4.dp, horizontal = 4.dp)
                        ) {
                            HeaderCell("Step", 44)
                            HeaderCell("Phs", 38)
                            HeaderCell("Δs", 44)
                            HeaderCell("Price", 70)
                            HeaderCell("STR", 36)
                            HeaderCell("TAC", 36)
                            HeaderCell("INV", 36)
                            HeaderCell("CRD", 36)
                            HeaderCell("TRD", 36)
                            HeaderCell("OI%", 52)
                            HeaderCell("FLW%", 52)
                            HeaderCell("Stage", 86)
                            HeaderCell("OI Reg", 92)
                            HeaderCell("Flow Reg", 92)
                        }
                        HorizontalDivider(color = BorderDark)
                        LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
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
                                Row(
                                    modifier = Modifier
                                        .background(rowBg)
                                        .clickable { selectedIdx = idx }
                                        .padding(vertical = 5.dp, horizontal = 4.dp)
                                ) {
                                    DataCell(stepLbl, 44, roleColor, bold = true)
                                    DataCell(pt.role.name.take(3), 38, roleColor)
                                    DataCell("${if (deltaSec > 0) "+" else ""}${deltaSec}s", 44, TextSec)
                                    DataCell(pt.price?.let { String.format(Locale.US, "%.2f", it) } ?: "—", 70, TextPri)
                                    DataCell(fmtInt(pt.numericValues["STRUCT"]), 36, TextPri)
                                    DataCell(fmtInt(pt.numericValues["TACT"]), 36, TextPri)
                                    DataCell(fmtInt(pt.numericValues["INV"]), 36, TextPri)
                                    DataCell(fmtInt(pt.numericValues["CROWD"]), 36, TextPri)
                                    DataCell(fmtInt(pt.numericValues["TRADE"]), 36, TextPri)
                                    DataCell(fmtPct(pt.numericValues["OI_DELTA_PCT"]), 52, TextPri)
                                    DataCell(fmtPct(pt.numericValues["DELTA_PCT"]), 52, TextPri)
                                    DataCell(pt.enumValues["CONFIRMED_STAGE"] ?: "—", 86, TextSec)
                                    DataCell(pt.enumValues["OI_REGIME"] ?: "—", 92, TextSec)
                                    DataCell(pt.enumValues["FLOW_REGIME"] ?: "—", 92, TextSec)
                                }
                                HorizontalDivider(color = BorderDark.copy(alpha = 0.5f))
                            }
                        }
                    }

                    // Selected Row Action Bar
                    val selPt = selectedIdx?.let { ordered.getOrNull(it) }
                    if (selPt != null) {
                        val stepLbl = when {
                            selPt.stepOffset == 0 -> "t0"
                            selPt.stepOffset > 0 -> "t+${selPt.stepOffset}"
                            else -> "t${selPt.stepOffset}"
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = BgDark,
                            border = BorderStroke(1.dp, AccentCyan.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    "Selected Row: $stepLbl (${selPt.role.label}) · ${selPt.numericValues.size} nums · ${selPt.enumValues.size} enums · ${selPt.booleanValues.size} bools · missing=${selPt.missingFields.size}",
                                    color = AccentCyan, fontSize = 10.sp, fontWeight = FontWeight.SemiBold
                                )
                                Button(onClick = { onCreateRuleFromRow(selPt) }) {
                                    Text("Create Rule from $stepLbl (Disabled Draft)", fontSize = 11.sp)
                                }
                            }
                        }
                    } else {
                        Text("Tap any row (t-N, t0, t+N) to inspect telemetry or seed Method 3.", color = TextSec, fontSize = 10.sp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close", color = AccentCyan) }
        }
    )
}

@Composable
private fun HeaderCell(text: String, widthDp: Int) {
    Text(
        text = text,
        color = TextSec,
        fontSize = 9.sp,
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
        fontSize = 9.sp,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        fontFamily = FontFamily.Monospace,
        maxLines = 1,
        modifier = Modifier.width(widthDp.dp)
    )
}

private fun fmtInt(v: Double?): String = v?.let { it.toInt().toString() } ?: "—"
private fun fmtPct(v: Double?): String = v?.let { String.format(Locale.US, "%+.2f", it) } ?: "—"
