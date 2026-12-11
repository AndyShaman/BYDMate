package com.bydmate.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bydmate.app.R
import com.bydmate.app.data.repository.SettingsRepository.ManualRangePoint
import com.bydmate.app.data.repository.parseNumericSetting
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ScaledDialogContent

/**
 * Editable temperature -> consumption table for RangeCalcMethod.MANUAL, ported from the
 * nordpool1hprices companion app's BatteryConsumptionSettingsDialog. Fixed rows at the same
 * five reference temperatures; consumption is required, the 100%-SOC range column is optional
 * but all-or-none (ManualRangeCalculator derives effective capacity from it only when every
 * row has it).
 */
@Composable
fun ManualRangeTableDialog(
    currentTable: List<ManualRangePoint>,
    onDismiss: () -> Unit,
    onSave: (List<ManualRangePoint>) -> Unit,
    onReset: () -> Unit,
) {
    val fixedTemperatures = listOf(20, 10, 0, -10, -20)
    val byTemp = remember(currentTable) { currentTable.associateBy { it.temperatureC } }
    val rows = remember(currentTable) {
        mutableStateListOf<EditableRow>().apply {
            fixedTemperatures.forEach { temp ->
                val p = byTemp[temp]
                add(
                    EditableRow(
                        temperature = temp,
                        consumption = p?.consumptionKwhPer100Km?.toString() ?: "",
                        range = p?.rangeKmAt100Soc?.toString() ?: "",
                    )
                )
            }
        }
    }

    val parsedPoints = rows.mapNotNull { row ->
        val consumption = row.consumption.parseNumericSetting()
        if (consumption == null || !consumption.isFinite() || consumption <= 0.0) return@mapNotNull null
        val rangeText = row.range.trim()
        val range = rangeText.parseNumericSetting()
        if (rangeText.isNotEmpty() && (range == null || !range.isFinite() || range <= 0.0)) return@mapNotNull null
        ManualRangePoint(
            temperatureC = row.temperature,
            consumptionKwhPer100Km = consumption,
            rangeKmAt100Soc = if (rangeText.isEmpty()) null else range,
        )
    }
    // ManualRangeCalculator ignores a half-filled range column, so saving one would silently
    // do nothing: require the column to be empty everywhere or filled everywhere.
    val filledRanges = parsedPoints.count { it.rangeKmAt100Soc != null }
    val canSave = parsedPoints.size == rows.size && (filledRanges == 0 || filledRanges == rows.size)

    val colors = BydTheme.colors
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ScaledDialogContent {
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BydModalHeader(
                        title = stringResource(R.string.range_table_dialog_title),
                        onClose = onDismiss,
                    )

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            stringResource(R.string.range_table_dialog_note1),
                            color = colors.textMuted,
                            fontSize = 12.sp,
                        )

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                stringResource(R.string.range_table_dialog_col_temp),
                                color = colors.textMuted, fontSize = 11.sp,
                                modifier = Modifier.widthIn(min = 48.dp),
                            )
                            Text(
                                stringResource(R.string.range_table_dialog_col_consumption),
                                color = colors.textMuted, fontSize = 11.sp,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                stringResource(R.string.range_table_dialog_col_range),
                                color = colors.textMuted, fontSize = 11.sp,
                                modifier = Modifier.weight(0.8f),
                            )
                        }

                        rows.forEachIndexed { index, row ->
                            RangeTableRow(
                                row = row,
                                onConsumptionChange = { rows[index] = row.copy(consumption = it) },
                                onRangeChange = { rows[index] = row.copy(range = it) },
                            )
                        }

                        OutlinedButton(
                            onClick = onReset,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.accentGreen),
                        ) { Text(stringResource(R.string.range_table_dialog_reset)) }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(
                            onClick = onDismiss,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.accentGreen),
                        ) { Text(stringResource(R.string.range_table_dialog_cancel)) }

                        Button(
                            onClick = { onSave(parsedPoints) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            enabled = canSave,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accentGreen,
                                contentColor = colors.onAccent,
                            ),
                        ) { Text(stringResource(R.string.range_table_dialog_save)) }
                    }
                }
            }
        }
    }
}

private data class EditableRow(val temperature: Int, val consumption: String, val range: String)

@Composable
private fun RangeTableRow(
    row: EditableRow,
    onConsumptionChange: (String) -> Unit,
    onRangeChange: (String) -> Unit,
) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("${row.temperature}°", color = colors.textPrimary, fontSize = 13.sp, modifier = Modifier.widthIn(min = 48.dp))
        OutlinedTextField(
            value = row.consumption,
            onValueChange = { if (it.isEmpty() || it.parseNumericSetting() != null) onConsumptionChange(it) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.weight(1f),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = colors.textPrimary,
                unfocusedTextColor = colors.textPrimary,
                focusedBorderColor = colors.accentGreen,
                unfocusedBorderColor = colors.cardBorder,
                cursorColor = colors.accentGreen,
            ),
        )
        OutlinedTextField(
            value = row.range,
            onValueChange = { if (it.isEmpty() || it.parseNumericSetting() != null) onRangeChange(it) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.weight(0.8f),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = colors.textPrimary,
                unfocusedTextColor = colors.textPrimary,
                focusedBorderColor = colors.accentGreen,
                unfocusedBorderColor = colors.cardBorder,
                cursorColor = colors.accentGreen,
            ),
        )
    }
}
