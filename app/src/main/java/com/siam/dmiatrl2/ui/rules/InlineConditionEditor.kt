package com.siam.dmiatrl2.ui.rules

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.siam.dmiatrl2.core.rules.ConditionOp
import com.siam.dmiatrl2.core.rules.FieldValueType
import com.siam.dmiatrl2.core.rules.RuleCondition
import com.siam.dmiatrl2.core.rules.RuleValidator
import com.siam.dmiatrl2.core.rules.TelemetryFieldCatalog
import com.siam.dmiatrl2.core.rules.displaySymbol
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
 * Shared inline condition editor used by both Method 2 (Visual Builder)
 * and Method 3 (Telemetry-Based Creation drafts).
 *
 * Guarantees:
 * - Never silently clamps typed out-of-slider-range numeric values.
 * - Preserves exact case-sensitive Scanner enum strings.
 * - Surfaces inline validation errors without discarding user input.
 */
@Composable
fun InlineConditionEditor(
    condition: RuleCondition,
    rawError: String?,
    onToggleEnabled: () -> Unit,
    onUpdate: ((RuleCondition) -> RuleCondition) -> Unit,
    onRawError: (String?) -> Unit,
    onRemove: () -> Unit,
    compactWhenDisabled: Boolean = false
) {
    val spec = TelemetryFieldCatalog.find(condition.fieldId)
    val allowedOps = remember(condition.fieldType) {
        TelemetryFieldCatalog.allowedOperatorsFor(condition.fieldType)
    }
    var showOpMenu by remember { mutableStateOf(false) }

    val validatorError = remember(condition) {
        if (condition.enabled) RuleValidator.validateCondition(condition) else null
    }
    val displayError = if (condition.enabled) rawError ?: validatorError else null

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = CardBg,
        border = BorderStroke(
            1.dp,
            when {
                displayError != null -> Red
                condition.enabled -> BorderCol
                else -> BorderCol.copy(alpha = 0.4f)
            }
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // Top row: checkbox, field label, operator dropdown, delete
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Checkbox(
                    checked = condition.enabled,
                    onCheckedChange = { onToggleEnabled() },
                    modifier = Modifier.size(28.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = spec?.label ?: condition.fieldId,
                        color = if (condition.enabled) PriText else SecText,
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

                // Operator selector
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
                            Text(
                                text = condition.op.displaySymbol(),
                                color = Cyan,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                            Icon(Icons.Default.ArrowDropDown, contentDescription = "Operator", tint = Cyan, modifier = Modifier.size(14.dp))
                        }
                    }
                    DropdownMenu(expanded = showOpMenu, onDismissRequest = { showOpMenu = false }) {
                        allowedOps.forEach { op ->
                            DropdownMenuItem(
                                text = { Text(op.displaySymbol(), fontSize = 11.sp, fontFamily = FontFamily.Monospace) },
                                onClick = {
                                    showOpMenu = false
                                    onRawError(null)
                                    onUpdate { c -> adaptConditionForOperator(c, op, spec?.minHint ?: 0.0, spec?.maxHint ?: 100.0, spec?.enumOptions.orEmpty()) }
                                }
                            )
                        }
                    }
                }

                IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Delete, contentDescription = "Remove condition", tint = Red, modifier = Modifier.size(16.dp))
                }
            }

            if (!compactWhenDisabled || condition.enabled) {
                when (condition.fieldType) {
                    FieldValueType.NUMBER -> NumericConditionControls(
                        condition = condition,
                        minHint = spec?.minHint ?: 0.0,
                        maxHint = spec?.maxHint ?: 100.0,
                        onUpdate = onUpdate,
                        onRawError = onRawError
                    )
                    FieldValueType.ENUM -> EnumConditionControls(
                        condition = condition,
                        options = spec?.enumOptions.orEmpty(),
                        onUpdate = onUpdate,
                        onRawError = onRawError
                    )
                    FieldValueType.BOOLEAN -> BooleanConditionControls(
                        condition = condition,
                        onUpdate = onUpdate
                    )
                }
            }

            if (displayError != null) {
                Text(displayError, color = Red, fontSize = 9.5.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

private fun adaptConditionForOperator(
    c: RuleCondition,
    newOp: ConditionOp,
    minHint: Double,
    maxHint: Double,
    enumOptions: List<String>
): RuleCondition = when (c.fieldType) {
    FieldValueType.NUMBER -> if (newOp == ConditionOp.BETWEEN) {
        val anchor = c.numericValue?.takeIf { it.isFinite() } ?: ((minHint + maxHint) / 2.0)
        val lo = c.minValue?.takeIf { it.isFinite() } ?: minOf(anchor, maxHint)
        val hi = c.maxValue?.takeIf { it.isFinite() } ?: maxOf(lo, anchor)
        c.copy(op = newOp, minValue = lo, maxValue = hi)
    } else {
        val v = c.numericValue?.takeIf { it.isFinite() } ?: c.minValue ?: ((minHint + maxHint) / 2.0)
        c.copy(op = newOp, numericValue = v)
    }
    FieldValueType.ENUM -> if (newOp == ConditionOp.IN) {
        val initial = c.enumValues.ifEmpty { listOfNotNull(c.enumValue?.takeIf { it.isNotBlank() } ?: enumOptions.firstOrNull()) }
        c.copy(op = newOp, enumValues = initial)
    } else {
        val single = c.enumValue?.takeIf { it.isNotBlank() } ?: c.enumValues.firstOrNull() ?: enumOptions.firstOrNull()
        c.copy(op = newOp, enumValue = single)
    }
    FieldValueType.BOOLEAN -> c.copy(op = newOp, booleanValue = c.booleanValue ?: true)
}

@Composable
private fun NumericConditionControls(
    condition: RuleCondition,
    minHint: Double,
    maxHint: Double,
    onUpdate: ((RuleCondition) -> RuleCondition) -> Unit,
    onRawError: (String?) -> Unit
) {
    val safeMin = minHint.toFloat()
    val safeMax = maxOf(maxHint, minHint + 1.0).toFloat()

    if (condition.op == ConditionOp.BETWEEN) {
        var minText by remember(condition.id) { mutableStateOf(condition.minValue?.let(::formatPlainNumber).orEmpty()) }
        var maxText by remember(condition.id) { mutableStateOf(condition.maxValue?.let(::formatPlainNumber).orEmpty()) }
        LaunchedEffect(condition.minValue) {
            val cur = minText.toDoubleOrNull()
            if (condition.minValue != null && (cur == null || kotlin.math.abs(cur - condition.minValue) > 1e-12)) {
                minText = formatPlainNumber(condition.minValue)
            }
        }
        LaunchedEffect(condition.maxValue) {
            val cur = maxText.toDoubleOrNull()
            if (condition.maxValue != null && (cur == null || kotlin.math.abs(cur - condition.maxValue) > 1e-12)) {
                maxText = formatPlainNumber(condition.maxValue)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = minText,
                onValueChange = { raw ->
                    minText = raw
                    val parsed = raw.trim().toDoubleOrNull()
                    if (parsed != null && parsed.isFinite()) {
                        val maxParsed = maxText.trim().toDoubleOrNull()
                        if (maxParsed != null && maxParsed.isFinite()) {
                            onRawError(if (parsed > maxParsed) "Min must be <= Max" else null)
                        } else {
                            onRawError("Enter a valid finite Max number")
                        }
                        onUpdate { it.copy(minValue = parsed) }
                    } else {
                        onRawError("Enter a valid finite Min number")
                    }
                },
                label = { Text("Min", fontSize = 9.sp) },
                singleLine = true,
                textStyle = TextStyle(color = PriText, fontSize = 11.sp, fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = maxText,
                onValueChange = { raw ->
                    maxText = raw
                    val parsed = raw.trim().toDoubleOrNull()
                    if (parsed != null && parsed.isFinite()) {
                        val minParsed = minText.trim().toDoubleOrNull()
                        if (minParsed != null && minParsed.isFinite()) {
                            onRawError(if (minParsed > parsed) "Min must be <= Max" else null)
                        } else {
                            onRawError("Enter a valid finite Min number")
                        }
                        onUpdate { it.copy(maxValue = parsed) }
                    } else {
                        onRawError("Enter a valid finite Max number")
                    }
                },
                label = { Text("Max", fontSize = 9.sp) },
                singleLine = true,
                textStyle = TextStyle(color = PriText, fontSize = 11.sp, fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )
        }
    } else {
        var text by remember(condition.id) { mutableStateOf(condition.numericValue?.let(::formatPlainNumber).orEmpty()) }
        LaunchedEffect(condition.numericValue) {
            val cur = text.trim().toDoubleOrNull()
            if (condition.numericValue != null && (cur == null || kotlin.math.abs(cur - condition.numericValue) > 1e-12)) {
                text = formatPlainNumber(condition.numericValue)
            }
        }
        val numVal = condition.numericValue ?: ((minHint + maxHint) / 2.0)
        val outOfSliderRange = numVal < minHint || numVal > maxHint
        val sliderPos = numVal.toFloat().coerceIn(safeMin, safeMax)

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Slider(
                value = sliderPos,
                onValueChange = { v ->
                    val rounded = roundForRange(v.toDouble(), maxHint - minHint)
                    text = formatPlainNumber(rounded)
                    onRawError(null)
                    onUpdate { it.copy(numericValue = rounded) }
                },
                valueRange = safeMin..safeMax,
                colors = SliderDefaults.colors(
                    thumbColor = if (outOfSliderRange) Amber else Cyan,
                    activeTrackColor = if (outOfSliderRange) Amber else Cyan
                ),
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = text,
                onValueChange = { raw ->
                    text = raw
                    val parsed = raw.trim().toDoubleOrNull()
                    if (parsed != null && parsed.isFinite()) {
                        onRawError(null)
                        onUpdate { it.copy(numericValue = parsed) } // Never silently clamped!
                    } else {
                        onRawError("Enter a valid finite number")
                    }
                },
                singleLine = true,
                textStyle = TextStyle(color = PriText, fontSize = 11.sp, fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.width(108.dp)
            )
        }
        if (outOfSliderRange) {
            Text(
                "Custom value preserved (outside slider hint ${formatPlainNumber(minHint)}..${formatPlainNumber(maxHint)})",
                color = Amber, fontSize = 9.sp
            )
        }
    }
}

private fun roundForRange(value: Double, span: Double): Double {
    val factor = when {
        span <= 2.0 -> 1000.0
        span <= 20.0 -> 100.0
        span <= 200.0 -> 10.0
        else -> 1.0
    }
    return kotlin.math.round(value * factor) / factor
}

@Composable
private fun EnumConditionControls(
    condition: RuleCondition,
    options: List<String>,
    onUpdate: ((RuleCondition) -> RuleCondition) -> Unit,
    onRawError: (String?) -> Unit
) {
    var showMenu by remember { mutableStateOf(false) }
    var showMultiDialog by remember { mutableStateOf(false) }

    if (condition.op == ConditionOp.IN) {
        val selected = condition.enumValues
        OutlinedButton(
            onClick = { showMultiDialog = true },
            modifier = Modifier.fillMaxWidth()
        ) {
            val summary = if (selected.isEmpty()) "Select enum values…" else selected.joinToString(", ")
            Text(summary, color = if (selected.isEmpty()) Amber else Cyan, fontSize = 10.sp, maxLines = 1)
        }
        if (showMultiDialog) {
            AlertDialog(
                containerColor = PanelBg,
                onDismissRequest = { showMultiDialog = false },
                title = { Text("Select Values (IN)", color = PriText, fontSize = 14.sp, fontWeight = FontWeight.Bold) },
                text = {
                    LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                        items(options) { opt ->
                            val checked = opt in selected
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().clickable {
                                    val next = if (checked) selected - opt else selected + opt
                                    onRawError(if (next.isEmpty()) "Select at least one enum value" else null)
                                    onUpdate { it.copy(enumValues = next) }
                                }.padding(vertical = 4.dp)
                            ) {
                                Checkbox(checked = checked, onCheckedChange = {
                                    val next = if (checked) selected - opt else selected + opt
                                    onRawError(if (next.isEmpty()) "Select at least one enum value" else null)
                                    onUpdate { it.copy(enumValues = next) }
                                })
                                Text(opt, color = PriText, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showMultiDialog = false }) { Text("Done", color = Cyan) }
                }
            )
        }
    } else {
        Box(modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = { showMenu = true }, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = condition.enumValue?.takeIf { it.isNotBlank() } ?: "Select value…",
                    color = if (condition.enumValue.isNullOrBlank()) Amber else PriText,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1
                )
            }
            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                val allOpts = if (!condition.enumValue.isNullOrBlank() && condition.enumValue !in options) {
                    listOf(condition.enumValue) + options
                } else options
                allOpts.forEach { opt ->
                    DropdownMenuItem(
                        text = { Text(opt, fontSize = 11.sp, fontFamily = FontFamily.Monospace) },
                        onClick = {
                            showMenu = false
                            onRawError(null)
                            onUpdate { it.copy(enumValue = opt) }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun BooleanConditionControls(
    condition: RuleCondition,
    onUpdate: ((RuleCondition) -> RuleCondition) -> Unit
) {
    val cur = condition.booleanValue ?: true
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
        listOf(true to "TRUE", false to "FALSE").forEach { (value, label) ->
            val sel = cur == value
            val accent = if (value) Green else Red
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = if (sel) accent.copy(alpha = 0.22f) else PanelBg,
                border = BorderStroke(1.dp, if (sel) accent else BorderCol),
                modifier = Modifier.clickable { onUpdate { it.copy(booleanValue = value) } }
            ) {
                Text(
                    text = label,
                    color = if (sel) accent else SecText,
                    fontSize = 10.sp,
                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp)
                )
            }
        }
    }
}
