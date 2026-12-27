package com.siam.dmiatrl2.ui.rules

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.siam.dmiatrl2.core.rules.AlertAction
import com.siam.dmiatrl2.core.rules.BooleanCondition
import com.siam.dmiatrl2.core.rules.BooleanOp
import com.siam.dmiatrl2.core.rules.EnumCondition
import com.siam.dmiatrl2.core.rules.EnumOp
import com.siam.dmiatrl2.core.rules.NumericCondition
import com.siam.dmiatrl2.core.rules.NumericOp
import com.siam.dmiatrl2.core.rules.RecordEventAction
import com.siam.dmiatrl2.core.rules.RuleAction
import com.siam.dmiatrl2.core.rules.RuleCondition
import com.siam.dmiatrl2.core.rules.RuleValidator
import com.siam.dmiatrl2.core.rules.TagEventAction
import com.siam.dmiatrl2.core.rules.TelemetryFieldCatalog
import com.siam.dmiatrl2.core.rules.displaySymbol
import com.siam.dmiatrl2.core.rules.fieldId
import com.siam.dmiatrl2.core.rules.formatPlainNumber

private val CardBg = Color(0xFF0D1117)
private val PanelBg = Color(0xFF131922)
private val BorderCol = Color(0xFF212A36)
private val PriText = Color(0xFFE6EDF3)
private val SecText = Color(0xFF9BA6B2)
private val Cyan = Color(0xFF38BDF8)
private val Green = Color(0xFF16C784)
private val Red = Color(0xFFEA3943)
private val Amber = Color(0xFFF59E0B)

/**
 * Scanner-parity inline condition editor shared inside the single Visual Builder.
 *
 * - Numeric: `>`, `>=`, `<`, `<=`, `==`, `Δ>=`, `Δ<=` (+ `lookbackScans` for delta ops; NO `NEQ`/`BETWEEN`/`APPROX_EQ`).
 * - Enum: `==`, `!=`, `BECAME`, `CHANGED_FROM_TO` (+ `fromValue` & `lookbackScans`; NO `IN`).
 * - Boolean: `IS`, `BECAME` (+ `lookbackScans`; NO `EQ`/`NEQ`).
 */
@Composable
fun InlineConditionEditor(
    condition: RuleCondition,
    rawError: String?,
    onUpdate: ((RuleCondition) -> RuleCondition) -> Unit,
    onRawError: (String?) -> Unit,
    onRemove: () -> Unit
) {
    val spec = TelemetryFieldCatalog.find(condition.fieldId)
    val validatorError = remember(condition) { RuleValidator.validateCondition(condition) }
    val displayError = rawError ?: validatorError
    var showOpMenu by remember { mutableStateOf(false) }

    val opLabel = when (condition) {
        is NumericCondition -> condition.op.displaySymbol()
        is EnumCondition -> condition.op.displaySymbol()
        is BooleanCondition -> condition.op.displaySymbol()
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = CardBg,
        border = BorderStroke(1.dp, if (displayError != null) Red else BorderCol),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = spec?.label ?: condition.fieldId,
                        color = PriText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                    Text(
                        text = condition.fieldId + (spec?.unit?.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""),
                        color = SecText,
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                // Operator dropdown
                Box {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = Cyan.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, Cyan.copy(alpha = 0.45f)),
                        modifier = Modifier.clickable { showOpMenu = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(opLabel, color = Cyan, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                            Icon(Icons.Default.ArrowDropDown, contentDescription = "Operator", tint = Cyan, modifier = Modifier.size(14.dp))
                        }
                    }
                    DropdownMenu(expanded = showOpMenu, onDismissRequest = { showOpMenu = false }) {
                        when (condition) {
                            is NumericCondition -> NumericOp.entries.forEach { op ->
                                DropdownMenuItem(
                                    text = { Text("${op.displaySymbol()}  (${op.name})", fontSize = 11.sp, fontFamily = FontFamily.Monospace) },
                                    onClick = {
                                        showOpMenu = false
                                        onRawError(null)
                                        val nextLb = if ((op == NumericOp.DELTA_GTE || op == NumericOp.DELTA_LTE) && condition.lookbackScans <= 0) 1 else condition.lookbackScans
                                        onUpdate { c -> if (c is NumericCondition) c.copy(op = op, lookbackScans = nextLb) else c }
                                    }
                                )
                            }
                            is EnumCondition -> EnumOp.entries.forEach { op ->
                                DropdownMenuItem(
                                    text = { Text("${op.displaySymbol()}  (${op.name})", fontSize = 11.sp, fontFamily = FontFamily.Monospace) },
                                    onClick = {
                                        showOpMenu = false
                                        onRawError(null)
                                        val opts = spec?.enumOptions.orEmpty()
                                        val nextFrom = if (op == EnumOp.CHANGED_FROM_TO) condition.fromValue ?: opts.firstOrNull() else null
                                        val nextLb = if ((op == EnumOp.BECAME || op == EnumOp.CHANGED_FROM_TO) && condition.lookbackScans <= 0) 1 else condition.lookbackScans
                                        onUpdate { c -> if (c is EnumCondition) c.copy(op = op, fromValue = nextFrom, lookbackScans = nextLb) else c }
                                    }
                                )
                            }
                            is BooleanCondition -> BooleanOp.entries.forEach { op ->
                                DropdownMenuItem(
                                    text = { Text("${op.displaySymbol()}  (${op.name})", fontSize = 11.sp, fontFamily = FontFamily.Monospace) },
                                    onClick = {
                                        showOpMenu = false
                                        onRawError(null)
                                        val nextLb = if (op == BooleanOp.BECAME && condition.lookbackScans <= 0) 1 else condition.lookbackScans
                                        onUpdate { c -> if (c is BooleanCondition) c.copy(op = op, lookbackScans = nextLb) else c }
                                    }
                                )
                            }
                        }
                    }
                }

                IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Delete, contentDescription = "Remove condition", tint = Red, modifier = Modifier.size(16.dp))
                }
            }

            when (condition) {
                is NumericCondition -> NumericValueEditor(condition, spec?.minHint ?: 0.0, spec?.maxHint ?: 100.0, onUpdate, onRawError)
                is EnumCondition -> EnumValueEditor(condition, spec?.enumOptions.orEmpty(), onUpdate)
                is BooleanCondition -> BooleanValueEditor(condition, onUpdate)
            }

            displayError?.let { err ->
                Text(err, color = Red, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
private fun NumericValueEditor(
    c: NumericCondition,
    minHint: Double,
    maxHint: Double,
    onUpdate: ((RuleCondition) -> RuleCondition) -> Unit,
    onRawError: (String?) -> Unit
) {
    var text by remember(c.field) { mutableStateOf(formatPlainNumber(c.value)) }
    var lbText by remember(c.field, c.op) { mutableStateOf(c.lookbackScans.toString()) }
    LaunchedEffect(c.value) {
        val parsed = text.trim().toDoubleOrNull()
        if (parsed == null || kotlin.math.abs(parsed - c.value) > 1e-12) {
            text = formatPlainNumber(c.value)
        }
    }
    val lo = minHint.toFloat()
    val hi = if (maxHint > minHint) maxHint.toFloat() else (minHint + 100.0).toFloat()
    val isDelta = c.op == NumericOp.DELTA_GTE || c.op == NumericOp.DELTA_LTE

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!isDelta && hi > lo) {
            Slider(
                value = c.value.toFloat().coerceIn(lo, hi),
                onValueChange = { nv ->
                    val rounded = kotlin.math.round(nv * 100.0) / 100.0
                    text = formatPlainNumber(rounded)
                    onRawError(null)
                    onUpdate { cur -> if (cur is NumericCondition) cur.copy(value = rounded) else cur }
                },
                valueRange = lo..hi,
                colors = SliderDefaults.colors(thumbColor = Cyan, activeTrackColor = Cyan),
                modifier = Modifier.weight(1f)
            )
        }
        OutlinedTextField(
            value = text,
            onValueChange = { raw ->
                text = raw
                val parsed = raw.trim().toDoubleOrNull()
                if (parsed == null || !parsed.isFinite()) {
                    onRawError("Enter a valid finite number for ${c.field.name}.")
                } else {
                    onRawError(null)
                    onUpdate { cur -> if (cur is NumericCondition) cur.copy(value = parsed) else cur }
                }
            },
            label = { Text(if (isDelta) "Delta" else "Value", fontSize = 9.sp) },
            singleLine = true,
            textStyle = TextStyle(color = PriText, fontSize = 11.sp, fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.width(if (isDelta) 130.dp else 110.dp)
        )
        if (isDelta || c.lookbackScans > 0) {
            OutlinedTextField(
                value = lbText,
                onValueChange = { raw ->
                    lbText = raw
                    val lb = raw.trim().toIntOrNull()
                    if (lb == null || (isDelta && lb <= 0) || lb < 0) {
                        onRawError("lookbackScans must be ${if (isDelta) "> 0" else ">= 0"}.")
                    } else {
                        onRawError(null)
                        onUpdate { cur -> if (cur is NumericCondition) cur.copy(lookbackScans = lb) else cur }
                    }
                },
                label = { Text("Lookback", fontSize = 9.sp) },
                singleLine = true,
                textStyle = TextStyle(color = Amber, fontSize = 11.sp, fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(84.dp)
            )
        }
    }
}

@Composable
private fun EnumValueEditor(
    c: EnumCondition,
    options: List<String>,
    onUpdate: ((RuleCondition) -> RuleCondition) -> Unit
) {
    var showValMenu by remember { mutableStateOf(false) }
    var showFromMenu by remember { mutableStateOf(false) }
    var lbText by remember(c.field, c.op) { mutableStateOf(c.lookbackScans.toString()) }
    val needsLookback = c.op == EnumOp.BECAME || c.op == EnumOp.CHANGED_FROM_TO

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        if (c.op == EnumOp.CHANGED_FROM_TO) {
            Box {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = PanelBg,
                    border = BorderStroke(1.dp, BorderCol),
                    modifier = Modifier.fillMaxWidth().clickable { showFromMenu = true }
                ) {
                    Row(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("FROM: ${c.fromValue ?: "(pick)"}", color = Amber, fontSize = 10.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                        Icon(Icons.Default.ArrowDropDown, contentDescription = "From enum", tint = SecText, modifier = Modifier.size(16.dp))
                    }
                }
                DropdownMenu(expanded = showFromMenu, onDismissRequest = { showFromMenu = false }) {
                    options.forEach { opt ->
                        DropdownMenuItem(
                            text = { Text(opt, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace) },
                            onClick = {
                                showFromMenu = false
                                onUpdate { cur -> if (cur is EnumCondition) cur.copy(fromValue = opt) else cur }
                            }
                        )
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(modifier = Modifier.weight(1f)) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = PanelBg,
                    border = BorderStroke(1.dp, BorderCol),
                    modifier = Modifier.fillMaxWidth().clickable { showValMenu = true }
                ) {
                    Row(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (c.op == EnumOp.CHANGED_FROM_TO) "TO: ${c.value}" else c.value,
                            color = PriText, fontSize = 10.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f)
                        )
                        Icon(Icons.Default.ArrowDropDown, contentDescription = "Enum value", tint = SecText, modifier = Modifier.size(16.dp))
                    }
                }
                DropdownMenu(expanded = showValMenu, onDismissRequest = { showValMenu = false }) {
                    options.forEach { opt ->
                        DropdownMenuItem(
                            text = { Text(opt, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace) },
                            onClick = {
                                showValMenu = false
                                onUpdate { cur -> if (cur is EnumCondition) cur.copy(value = opt) else cur }
                            }
                        )
                    }
                }
            }
            if (needsLookback) {
                OutlinedTextField(
                    value = lbText,
                    onValueChange = { raw ->
                        lbText = raw
                        raw.trim().toIntOrNull()?.takeIf { it > 0 }?.let { lb ->
                            onUpdate { cur -> if (cur is EnumCondition) cur.copy(lookbackScans = lb) else cur }
                        }
                    },
                    label = { Text("LB", fontSize = 9.sp) },
                    singleLine = true,
                    textStyle = TextStyle(color = Amber, fontSize = 11.sp, fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(64.dp)
                )
            }
        }
    }
}

@Composable
private fun BooleanValueEditor(
    c: BooleanCondition,
    onUpdate: ((RuleCondition) -> RuleCondition) -> Unit
) {
    var lbText by remember(c.field, c.op) { mutableStateOf(c.lookbackScans.toString()) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(true, false).forEach { flag ->
            val sel = c.value == flag
            val col = if (flag) Green else Red
            Surface(
                shape = RoundedCornerShape(5.dp),
                color = if (sel) col.copy(alpha = 0.2f) else PanelBg,
                border = BorderStroke(1.dp, if (sel) col else BorderCol),
                modifier = Modifier.clickable {
                    onUpdate { cur -> if (cur is BooleanCondition) cur.copy(value = flag) else cur }
                }
            ) {
                Text(
                    if (flag) "TRUE" else "FALSE",
                    color = if (sel) col else SecText,
                    fontSize = 10.sp,
                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
        if (c.op == BooleanOp.BECAME) {
            OutlinedTextField(
                value = lbText,
                onValueChange = { raw ->
                    lbText = raw
                    raw.trim().toIntOrNull()?.takeIf { it > 0 }?.let { lb ->
                        onUpdate { cur -> if (cur is BooleanCondition) cur.copy(lookbackScans = lb) else cur }
                    }
                },
                label = { Text("Lookback", fontSize = 9.sp) },
                singleLine = true,
                textStyle = TextStyle(color = Amber, fontSize = 11.sp, fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(84.dp)
            )
        }
    }
}

/** Inline editor for Scanner-parity actions (`AlertAction`, `RecordEventAction`, `TagEventAction`; NO PaperBot). */
@Composable
fun RuleActionEditorRow(
    action: RuleAction,
    onUpdate: ((RuleAction) -> RuleAction) -> Unit,
    onRemove: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = CardBg,
        border = BorderStroke(1.dp, BorderCol),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val label = when (action) {
                    is AlertAction -> "ALERT"
                    is RecordEventAction -> "RECORD EVENT"
                    is TagEventAction -> "TAG EVENT"
                }
                Text(label, color = Cyan, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, modifier = Modifier.weight(1f))
                IconButton(onClick = onRemove, modifier = Modifier.size(24.dp)) {
                    Icon(Icons.Default.Delete, contentDescription = "Remove action", tint = Red, modifier = Modifier.size(15.dp))
                }
            }
            when (action) {
                is AlertAction -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = action.title,
                            onValueChange = { t -> onUpdate { if (it is AlertAction) it.copy(title = t) else it } },
                            label = { Text("Title", fontSize = 9.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf("NORMAL", "HIGH").forEach { pr ->
                                val sel = action.priority == pr
                                Surface(
                                    shape = RoundedCornerShape(5.dp),
                                    color = if (sel) Amber.copy(alpha = 0.2f) else PanelBg,
                                    border = BorderStroke(1.dp, if (sel) Amber else BorderCol),
                                    modifier = Modifier.clickable { onUpdate { if (it is AlertAction) it.copy(priority = pr) else it } }
                                ) {
                                    Text(pr, color = if (sel) Amber else SecText, fontSize = 9.sp, modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp))
                                }
                            }
                        }
                    }
                }
                is RecordEventAction -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = action.tag,
                            onValueChange = { t -> onUpdate { if (it is RecordEventAction) it.copy(tag = t) else it } },
                            label = { Text("Tag", fontSize = 9.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = action.preTriggerScans?.toString().orEmpty(),
                            onValueChange = { v -> onUpdate { if (it is RecordEventAction) it.copy(preTriggerScans = v.trim().toIntOrNull()) else it } },
                            label = { Text("Pre", fontSize = 9.sp) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.width(62.dp)
                        )
                        OutlinedTextField(
                            value = action.postTriggerScans?.toString().orEmpty(),
                            onValueChange = { v -> onUpdate { if (it is RecordEventAction) it.copy(postTriggerScans = v.trim().toIntOrNull()) else it } },
                            label = { Text("Post", fontSize = 9.sp) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.width(62.dp)
                        )
                    }
                }
                is TagEventAction -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = action.tag,
                            onValueChange = { t -> onUpdate { if (it is TagEventAction) it.copy(tag = t) else it } },
                            label = { Text("Tag", fontSize = 9.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = action.trackOutcomeMinutes.toString(),
                            onValueChange = { v ->
                                v.trim().toIntOrNull()?.takeIf { it > 0 }?.let { mins ->
                                    onUpdate { if (it is TagEventAction) it.copy(trackOutcomeMinutes = mins) else it }
                                }
                            },
                            label = { Text("Min", fontSize = 9.sp) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.width(68.dp)
                        )
                    }
                }
            }
        }
    }
}
