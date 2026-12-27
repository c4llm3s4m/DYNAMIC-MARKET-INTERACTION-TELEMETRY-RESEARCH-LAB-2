package com.siam.dmiatrl2.ui.chart

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.siam.dmiatrl2.core.chart.indicators.IndicatorKind
import com.siam.dmiatrl2.core.chart.indicators.RavvPriceSource
import com.siam.dmiatrl2.core.chart.indicators.RavvSettings
import com.siam.dmiatrl2.core.chart.indicators.RawIntensitySettings
import com.siam.dmiatrl2.core.chart.indicators.RawIntensityVolSource
import com.siam.dmiatrl2.core.chart.indicators.TsiCalculationMode
import com.siam.dmiatrl2.core.chart.indicators.TsiSettings
import com.siam.dmiatrl2.core.chart.indicators.TsiVolSource
import com.siam.dmiatrl2.core.chart.indicators.parseColorHexToArgb
import java.util.Locale

private val SheetBg = Color(0xFF131922)
private val SheetFieldBg = Color(0xFF0D1117)
private val SheetBorder = Color(0xFF212A36)
private val SheetTextPri = Color(0xFFE6EDF3)
private val SheetTextSec = Color(0xFF9BA6B2)
private val SheetAccent = Color(0xFF38BDF8)
private val SheetGreen = Color(0xFF16C784)
private val SheetRed = Color(0xFFEA3943)
private val SheetAmber = Color(0xFFF59E0B)

private enum class SettingsSubTab(val label: String) {
    INPUTS("Inputs"),
    STYLE("Style")
}

private val SWATCH_PALETTE = listOf(
    "#FFFFFF",
    "#16C784",
    "#B2FF59",
    "#FFEB3B",
    "#F59E0B",
    "#EA3943",
    "#38BDF8",
    "#00E6FF",
    "#0055FF",
    "#A855F7",
    "#9BA6B2",
    "#B3FFAA00",
    "#E6FF5500",
    "#FFFF0000",
    "#B300FFAA",
    "#E600E6FF",
    "#FF0055FF"
)

/**
 * TradingView-style indicator settings sheet for RAVV, TSI, and RIT.
 * Strictly decoupled from the V5 telemetry engine and Rule Studio.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IndicatorSettingsSheet(
    initialTab: IndicatorKind = IndicatorKind.RAVV,
    ravvSettings: RavvSettings,
    tsiSettings: TsiSettings,
    ritSettings: RawIntensitySettings,
    onApplyAll: (RavvSettings, TsiSettings, RawIntensitySettings) -> Unit,
    onResetKind: (IndicatorKind) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var activeTab by remember { mutableStateOf(initialTab) }
    var subTab by remember { mutableStateOf(SettingsSubTab.INPUTS) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    // Draft copies (all validated before applying)
    var ravvDraft by remember(ravvSettings) { mutableStateOf(ravvSettings) }
    var tsiDraft by remember(tsiSettings) { mutableStateOf(tsiSettings) }
    var ritDraft by remember(ritSettings) { mutableStateOf(ritSettings) }

    // Raw text buffers so decimals / backspace edit naturally
    var ravvAdxLen by remember(ravvSettings) { mutableStateOf(ravvSettings.adxLen.toString()) }
    var ravvAdxThresh by remember(ravvSettings) { mutableStateOf(ravvSettings.adxThreshold.toString()) }
    var ravvMult1 by remember(ravvSettings) { mutableStateOf(fmtPlain(ravvSettings.mult1)) }
    var ravvMult2 by remember(ravvSettings) { mutableStateOf(fmtPlain(ravvSettings.mult2)) }
    var ravvMult3 by remember(ravvSettings) { mutableStateOf(fmtPlain(ravvSettings.mult3)) }

    var tsiTargetVol by remember(tsiSettings) { mutableStateOf(fmtPlain(tsiSettings.targetVolPct)) }
    var tsiValtPeriod by remember(tsiSettings) { mutableStateOf(tsiSettings.valtPeriod.toString()) }
    var tsiAdxLen by remember(tsiSettings) { mutableStateOf(tsiSettings.adxLen.toString()) }
    var tsiAdxThresh by remember(tsiSettings) { mutableStateOf(fmtPlain(tsiSettings.adxThreshold)) }
    var tsiZoneAtr by remember(tsiSettings) { mutableStateOf(fmtPlain(tsiSettings.zoneAtrMult)) }
    var tsiOiLookback by remember(tsiSettings) { mutableStateOf(tsiSettings.oiLookback.toString()) }

    var ritValtPeriod by remember(ritSettings) { mutableStateOf(ritSettings.valtPeriod.toString()) }
    var ritFloor by remember(ritSettings) { mutableStateOf(fmtPlain(ritSettings.minIntensityFloor)) }
    var ritTarget by remember(ritSettings) { mutableStateOf(fmtPlain(ritSettings.highIntensityTarget)) }
    var ritSpike by remember(ritSettings) { mutableStateOf(fmtPlain(ritSettings.spikeMultiplier)) }
    var ritDrop by remember(ritSettings) { mutableStateOf(fmtPlain(ritSettings.dropMultiplier)) }

    fun parseAndApply() {
        val rLen = ravvAdxLen.trim().toIntOrNull()
        val rThr = ravvAdxThresh.trim().toIntOrNull()
        val rM1 = ravvMult1.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        val rM2 = ravvMult2.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        val rM3 = ravvMult3.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        if (rLen == null || rThr == null || rM1 == null || rM2 == null || rM3 == null) {
            errorMessage = "RAVV inputs contain an invalid number."
            activeTab = IndicatorKind.RAVV
            subTab = SettingsSubTab.INPUTS
            return
        }

        val tVol = tsiTargetVol.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        val tValt = tsiValtPeriod.trim().toIntOrNull()
        val tAdxL = tsiAdxLen.trim().toIntOrNull()
        val tAdxT = tsiAdxThresh.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        val tZone = tsiZoneAtr.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        val tOi = tsiOiLookback.trim().toIntOrNull()
        if (tVol == null || tValt == null || tAdxL == null || tAdxT == null || tZone == null || tOi == null) {
            errorMessage = "TSI inputs contain an invalid number."
            activeTab = IndicatorKind.TSI
            subTab = SettingsSubTab.INPUTS
            return
        }

        val riValt = ritValtPeriod.trim().toIntOrNull()
        val riFloor = ritFloor.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        val riTarget = ritTarget.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        val riSpike = ritSpike.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        val riDrop = ritDrop.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        if (riValt == null || riFloor == null || riTarget == null || riSpike == null || riDrop == null) {
            errorMessage = "RIT inputs contain an invalid number."
            activeTab = IndicatorKind.RIT
            subTab = SettingsSubTab.INPUTS
            return
        }

        val nextRavv = ravvDraft.copy(
            adxLen = rLen, adxThreshold = rThr, mult1 = rM1, mult2 = rM2, mult3 = rM3
        ).validated()
        val nextTsi = tsiDraft.copy(
            targetVolPct = tVol, valtPeriod = tValt, adxLen = tAdxL,
            adxThreshold = tAdxT, zoneAtrMult = tZone, oiLookback = tOi
        ).validated()
        val nextRit = ritDraft.copy(
            valtPeriod = riValt, minIntensityFloor = riFloor, highIntensityTarget = riTarget,
            spikeMultiplier = riSpike, dropMultiplier = riDrop
        ).validated()

        errorMessage = null
        onApplyAll(nextRavv, nextTsi, nextRit)
        onDismiss()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SheetBg,
        contentColor = SheetTextPri
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Indicator Settings",
                    color = SheetTextPri,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    "Decoupled from V5 rules",
                    color = SheetTextSec,
                    fontSize = 10.sp
                )
            }

            // Indicator tabs: RAVV | TSI | RIT
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                IndicatorKind.entries.forEach { kind ->
                    val sel = activeTab == kind
                    val accent = when (kind) {
                        IndicatorKind.RAVV -> SheetGreen
                        IndicatorKind.TSI -> SheetAmber
                        IndicatorKind.RIT -> SheetAccent
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (sel) accent.copy(alpha = 0.18f) else SheetFieldBg,
                        border = BorderStroke(1.dp, if (sel) accent else SheetBorder),
                        modifier = Modifier.clickable { activeTab = kind }
                    ) {
                        Text(
                            kind.label,
                            color = if (sel) accent else SheetTextSec,
                            fontSize = 11.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                        )
                    }
                }
            }

            // Sub-tabs: Inputs | Style
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SettingsSubTab.entries.forEach { st ->
                    val sel = subTab == st
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (sel) SheetAccent.copy(alpha = 0.18f) else SheetFieldBg,
                        border = BorderStroke(1.dp, if (sel) SheetAccent else SheetBorder),
                        modifier = Modifier.clickable { subTab = st }
                    ) {
                        Text(
                            st.label,
                            color = if (sel) SheetAccent else SheetTextSec,
                            fontSize = 10.5.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            errorMessage?.let { msg ->
                Text(msg, color = SheetRed, fontSize = 10.5.sp)
            }

            HorizontalDivider(color = SheetBorder)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (activeTab) {
                    IndicatorKind.RAVV -> {
                        if (subTab == SettingsSubTab.INPUTS) {
                            ToggleRow("Enabled on Chart", ravvDraft.enabled) { ravvDraft = ravvDraft.copy(enabled = it) }
                            NumericFieldRow("ADX Length (1–100)", ravvAdxLen, KeyboardType.Number) { ravvAdxLen = it }
                            NumericFieldRow("ADX Threshold (1–99)", ravvAdxThresh, KeyboardType.Number) { ravvAdxThresh = it }
                            ChipSelectorRow(
                                label = "Price Source",
                                options = RavvPriceSource.entries,
                                selected = ravvDraft.priceSource,
                                labelOf = { it.label },
                                onSelect = { ravvDraft = ravvDraft.copy(priceSource = it) }
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.weight(1f)) { NumericFieldRow("Mult 1", ravvMult1, KeyboardType.Decimal) { ravvMult1 = it } }
                                Box(Modifier.weight(1f)) { NumericFieldRow("Mult 2", ravvMult2, KeyboardType.Decimal) { ravvMult2 = it } }
                                Box(Modifier.weight(1f)) { NumericFieldRow("Mult 3", ravvMult3, KeyboardType.Decimal) { ravvMult3 = it } }
                            }
                        } else {
                            ToggleRow("Show Bands (U1–U3 / L1–L3)", ravvDraft.showBands) { ravvDraft = ravvDraft.copy(showBands = it) }
                            ToggleRow("Show Clouds", ravvDraft.showClouds) { ravvDraft = ravvDraft.copy(showClouds = it) }
                            ToggleRow("Show Trend Labels", ravvDraft.showLabels) { ravvDraft = ravvDraft.copy(showLabels = it) }
                            ToggleRow("ADX Candle Coloring", ravvDraft.showCandleColors) { ravvDraft = ravvDraft.copy(showCandleColors = it) }
                            ColorSwatchRow("VWAP Line", ravvDraft.vwapColorHex) { ravvDraft = ravvDraft.copy(vwapColorHex = it) }
                            ColorSwatchRow("Upper 1", ravvDraft.u1ColorHex) { ravvDraft = ravvDraft.copy(u1ColorHex = it) }
                            ColorSwatchRow("Upper 2", ravvDraft.u2ColorHex) { ravvDraft = ravvDraft.copy(u2ColorHex = it) }
                            ColorSwatchRow("Upper 3", ravvDraft.u3ColorHex) { ravvDraft = ravvDraft.copy(u3ColorHex = it) }
                            ColorSwatchRow("Lower 1", ravvDraft.l1ColorHex) { ravvDraft = ravvDraft.copy(l1ColorHex = it) }
                            ColorSwatchRow("Lower 2", ravvDraft.l2ColorHex) { ravvDraft = ravvDraft.copy(l2ColorHex = it) }
                            ColorSwatchRow("Lower 3", ravvDraft.l3ColorHex) { ravvDraft = ravvDraft.copy(l3ColorHex = it) }
                        }
                    }

                    IndicatorKind.TSI -> {
                        if (subTab == SettingsSubTab.INPUTS) {
                            ToggleRow("Enabled on Chart", tsiDraft.enabled) { tsiDraft = tsiDraft.copy(enabled = it) }
                            ChipSelectorRow(
                                label = "Calculation Mode",
                                options = TsiCalculationMode.entries,
                                selected = tsiDraft.mode,
                                labelOf = { it.label },
                                onSelect = { tsiDraft = tsiDraft.copy(mode = it) }
                            )
                            ChipSelectorRow(
                                label = "Volatility Source",
                                options = TsiVolSource.entries,
                                selected = tsiDraft.volSource,
                                labelOf = { it.label },
                                onSelect = { tsiDraft = tsiDraft.copy(volSource = it) }
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.weight(1f)) { NumericFieldRow("Target Vol %", tsiTargetVol, KeyboardType.Decimal) { tsiTargetVol = it } }
                                Box(Modifier.weight(1f)) { NumericFieldRow("VALT Period", tsiValtPeriod, KeyboardType.Number) { tsiValtPeriod = it } }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.weight(1f)) { NumericFieldRow("ADX Len", tsiAdxLen, KeyboardType.Number) { tsiAdxLen = it } }
                                Box(Modifier.weight(1f)) { NumericFieldRow("ADX Thresh", tsiAdxThresh, KeyboardType.Decimal) { tsiAdxThresh = it } }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.weight(1f)) { NumericFieldRow("Zone ATR Mult", tsiZoneAtr, KeyboardType.Decimal) { tsiZoneAtr = it } }
                                Box(Modifier.weight(1f)) { NumericFieldRow("OI Lookback", tsiOiLookback, KeyboardType.Number) { tsiOiLookback = it } }
                            }
                        } else {
                            ToggleRow("Show 40 / 60 / 80 Thresholds", tsiDraft.showThresholds) { tsiDraft = tsiDraft.copy(showThresholds = it) }
                            ColorSwatchRow("Strong (>=80)", tsiDraft.strongColorHex) { tsiDraft = tsiDraft.copy(strongColorHex = it) }
                            ColorSwatchRow("Moderate (>=60)", tsiDraft.modColorHex) { tsiDraft = tsiDraft.copy(modColorHex = it) }
                            ColorSwatchRow("Neutral (>=40)", tsiDraft.neutColorHex) { tsiDraft = tsiDraft.copy(neutColorHex = it) }
                            ColorSwatchRow("Dead (<40)", tsiDraft.deadColorHex) { tsiDraft = tsiDraft.copy(deadColorHex = it) }
                        }
                    }

                    IndicatorKind.RIT -> {
                        if (subTab == SettingsSubTab.INPUTS) {
                            ToggleRow("Enabled on Chart", ritDraft.enabled) { ritDraft = ritDraft.copy(enabled = it) }
                            ChipSelectorRow(
                                label = "Volatility Source",
                                options = RawIntensityVolSource.entries,
                                selected = ritDraft.volSource,
                                labelOf = { it.label },
                                onSelect = { ritDraft = ritDraft.copy(volSource = it) }
                            )
                            NumericFieldRow("VALT Period (1–200)", ritValtPeriod, KeyboardType.Number) { ritValtPeriod = it }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.weight(1f)) { NumericFieldRow("Min Floor %", ritFloor, KeyboardType.Decimal) { ritFloor = it } }
                                Box(Modifier.weight(1f)) { NumericFieldRow("High Target %", ritTarget, KeyboardType.Decimal) { ritTarget = it } }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.weight(1f)) { NumericFieldRow("Spike Mult", ritSpike, KeyboardType.Decimal) { ritSpike = it } }
                                Box(Modifier.weight(1f)) { NumericFieldRow("Drop Mult", ritDrop, KeyboardType.Decimal) { ritDrop = it } }
                            }
                        } else {
                            ToggleRow("Show MA Yardstick Line", ritDraft.showMaLine) { ritDraft = ritDraft.copy(showMaLine = it) }
                            ToggleRow("Show Threshold Floor Line", ritDraft.showThresholds) { ritDraft = ritDraft.copy(showThresholds = it) }
                            ColorSwatchRow("Rising Bars", ritDraft.riseColorHex) { ritDraft = ritDraft.copy(riseColorHex = it) }
                            ColorSwatchRow("Falling Bars", ritDraft.fallColorHex) { ritDraft = ritDraft.copy(fallColorHex = it) }
                            ColorSwatchRow("MA Line", ritDraft.maColorHex) { ritDraft = ritDraft.copy(maColorHex = it) }
                        }
                    }
                }
            }

            HorizontalDivider(color = SheetBorder)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        errorMessage = null
                        onResetKind(activeTab)
                        when (activeTab) {
                            IndicatorKind.RAVV -> {
                                val def = RavvSettings(enabled = ravvDraft.enabled)
                                ravvDraft = def
                                ravvAdxLen = def.adxLen.toString()
                                ravvAdxThresh = def.adxThreshold.toString()
                                ravvMult1 = fmtPlain(def.mult1)
                                ravvMult2 = fmtPlain(def.mult2)
                                ravvMult3 = fmtPlain(def.mult3)
                            }
                            IndicatorKind.TSI -> {
                                val def = TsiSettings(enabled = tsiDraft.enabled)
                                tsiDraft = def
                                tsiTargetVol = fmtPlain(def.targetVolPct)
                                tsiValtPeriod = def.valtPeriod.toString()
                                tsiAdxLen = def.adxLen.toString()
                                tsiAdxThresh = fmtPlain(def.adxThreshold)
                                tsiZoneAtr = fmtPlain(def.zoneAtrMult)
                                tsiOiLookback = def.oiLookback.toString()
                            }
                            IndicatorKind.RIT -> {
                                val def = RawIntensitySettings(enabled = ritDraft.enabled)
                                ritDraft = def
                                ritValtPeriod = def.valtPeriod.toString()
                                ritFloor = fmtPlain(def.minIntensityFloor)
                                ritTarget = fmtPlain(def.highIntensityTarget)
                                ritSpike = fmtPlain(def.spikeMultiplier)
                                ritDrop = fmtPlain(def.dropMultiplier)
                            }
                        }
                    }
                ) {
                    Text("Reset ${activeTab.label}", fontSize = 11.sp, color = SheetAmber)
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) {
                    Text("Cancel", fontSize = 11.sp, color = SheetTextSec)
                }
                Button(
                    onClick = ::parseAndApply,
                    colors = ButtonDefaults.buttonColors(containerColor = SheetAccent, contentColor = SheetFieldBg)
                ) {
                    Text("Apply", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = SheetTextPri, fontSize = 11.5.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun NumericFieldRow(
    label: String,
    value: String,
    keyboardType: KeyboardType,
    onValueChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 10.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun <T> ChipSelectorRow(
    label: String,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = SheetTextSec, fontSize = 10.sp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            options.forEach { opt ->
                val isSel = opt == selected
                Surface(
                    shape = RoundedCornerShape(5.dp),
                    color = if (isSel) SheetAccent.copy(alpha = 0.2f) else SheetFieldBg,
                    border = BorderStroke(1.dp, if (isSel) SheetAccent else SheetBorder),
                    modifier = Modifier.clickable { onSelect(opt) }
                ) {
                    Text(
                        labelOf(opt),
                        color = if (isSel) SheetAccent else SheetTextSec,
                        fontSize = 10.sp,
                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ColorSwatchRow(
    label: String,
    selectedHex: String,
    onSelectHex: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, color = SheetTextPri, fontSize = 11.sp, modifier = Modifier.weight(1f))
            val preview = Color(parseColorHexToArgb(selectedHex, 0xFFFFFFFFL))
            Box(
                modifier = Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(preview)
                    .border(1.dp, SheetBorder, CircleShape)
            )
            Text(selectedHex, color = SheetTextSec, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SWATCH_PALETTE.forEach { hex ->
                val c = Color(parseColorHexToArgb(hex, 0xFFFFFFFFL))
                val isSel = selectedHex.equals(hex, ignoreCase = true)
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(c)
                        .border(
                            width = if (isSel) 2.5.dp else 1.dp,
                            color = if (isSel) Color.White else SheetBorder,
                            shape = CircleShape
                        )
                        .clickable { onSelectHex(hex) }
                )
            }
        }
    }
}

private fun fmtPlain(value: Double): String {
    if (!value.isFinite()) return ""
    val s = String.format(Locale.US, "%.4f", value).trimEnd('0').trimEnd('.')
    return if (s.isEmpty() || s == "-0") "0" else s
}
