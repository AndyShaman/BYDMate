package com.bydmate.app.ui.charges

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bydmate.app.R
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.domain.cost.TariffSchedule
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.theme.BydColors
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ScaledDialogContent
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Edit dialog for a charge row (long-press → bottom sheet → "Изменить").
 *
 * Inputs: type (AC/DC), socStart, socEnd, kWh, meter reading, tariff per kWh.
 * Existing BMS-measured kWh is preserved when editing unrelated fields (date, type, meter,
 * tariff). kWh switches to the SOC-derived estimate (socEnd - socStart) / 100 × batteryCapacityKwh
 * (rendered read-only) only when SOC was edited or the row had no kWh yet; otherwise kWh stays
 * editable as a manual override.
 * Cost = paid energy × tariff, where paid energy is the meter reading when one is typed
 * in, otherwise the pack intake grossed up by the period's losses. Touching the tariff or
 * the meter marks the row as priced by hand, and a recalculation then skips it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChargeEditDialog(
    charge: ChargeEntity,
    schedule: TariffSchedule,
    batteryCapacityKwh: Double,
    currencySymbol: String,
    onDismiss: () -> Unit,
    onSave: (ChargeEntity) -> Unit,
) {
    var type by remember(charge.id) { mutableStateOf(charge.type ?: "AC") }
    var socStartText by remember(charge.id) { mutableStateOf(charge.socStart?.toString() ?: "") }
    var socEndText by remember(charge.id) { mutableStateOf(charge.socEnd?.toString() ?: "") }
    var kwhText by remember(charge.id) {
        mutableStateOf(charge.kwhCharged?.let { "%.2f".format(it) } ?: "")
    }
    var kwhEdited by remember(charge.id) { mutableStateOf(false) }
    var meterText by remember(charge.id) {
        mutableStateOf(charge.meterKwh?.let { "%.2f".format(it) } ?: "")
    }
    var startTs by remember(charge.id) { mutableStateOf(charge.startTs) }
    var showDatePicker by remember(charge.id) { mutableStateOf(false) }

    // Rates follow the period covering the edited date, so backdating a session re-reads
    // the price that was in force then.
    val period = schedule.periodAt(startTs)
    val periodRate = period?.let { TariffSchedule.rateFor(it, type) } ?: 0.0
    val lossPct = period?.let { TariffSchedule.lossPctFor(it, type) } ?: 0.0

    // tariff_per_kwh = cost / paid energy (hand-priced record), or the period rate
    var tariffText by remember(charge.id) {
        val paidKwh = period?.let {
            TariffSchedule.energyPaid(it, charge.type, charge.kwhCharged, charge.meterKwh)
        }
        val existing = if (charge.costManual && charge.cost != null && (paidKwh ?: 0.0) > 0.01)
            charge.cost / paidKwh!! else null
        mutableStateOf("%.3f".format(existing ?: periodRate))
    }
    var costManual by remember(charge.id) { mutableStateOf(charge.costManual) }

    // Auto-fill tariff on AC↔DC switch and on a date change — only while the row still
    // follows its period.
    LaunchedEffect(type, startTs) {
        if (!costManual) tariffText = "%.3f".format(periodRate)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        ScaledDialogContent {
            val colors = BydTheme.colors
            val largeFont = LocalDensity.current.fontScale >= LARGE_FONT_SCALE
            val fieldColors = chargeFieldColors(colors)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() }
                    ) { onDismiss() },
                contentAlignment = Alignment.CenterStart
            ) {
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
                    border = BorderStroke(1.dp, colors.cardBorder),
                    modifier = Modifier
                        .padding(start = 22.dp, end = 16.dp)
                        .fillMaxWidth(if (largeFont) 0.6f else 0.5f)
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() }
                        ) { /* absorb clicks so scrim dismissal doesn't fire — form has inputs */ }
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        BydModalHeader(
                            title = stringResource(R.string.charges_edit_dialog_title),
                            onClose = onDismiss,
                        )

                        Column(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            // Date (start_ts) — editable so manual entries can be backdated
                            ChargeFieldRow(
                                label = stringResource(R.string.charges_edit_date_label),
                                stacked = largeFont,
                                colors = colors,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { showDatePicker = true }
                                        .padding(horizontal = 8.dp),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    Text(
                                        remember(startTs) {
                                            SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(startTs))
                                        },
                                        color = colors.textPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }

                            // Type radio
                            ChargeFieldRow(
                                label = stringResource(R.string.charges_edit_type_label),
                                stacked = largeFont,
                                colors = colors,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TypeRadio("AC", type == "AC", colors) { type = "AC" }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    TypeRadio("DC", type == "DC", colors) { type = "DC" }
                                }
                            }

                            // Derived values — SOC drives kWh only when edited or missing;
                            // existing BMS-measured kWh is preserved otherwise.
                            val socStart = socStartText.toIntOrNull()
                            val socEnd = socEndText.toIntOrNull()
                            val enteredKwh = kwhText.replace(',', '.').toDoubleOrNull()
                            val resolution = ChargeEditResolution.resolve(
                                original = charge,
                                socStart = socStart,
                                socEnd = socEnd,
                                enteredKwh = enteredKwh,
                                kwhEdited = kwhEdited,
                                batteryCapacityKwh = batteryCapacityKwh,
                            )
                            val kwhEditable = !resolution.usingSocEstimate
                            val kwhDisplay = if (resolution.usingSocEstimate) {
                                resolution.kwhCharged?.let { "%.2f".format(it) } ?: ""
                            } else {
                                kwhText
                            }
                            val tariff = tariffText.replace(',', '.').toDoubleOrNull()
                            val finalKwh = resolution.kwhCharged
                            val meterKwh = meterText.replace(',', '.').toDoubleOrNull()?.takeIf { it > 0.0 }
                            // Paid energy: the meter beats the estimate, the estimate grosses the pack
                            // intake up by the period's losses.
                            val paidKwh = meterKwh ?: finalKwh?.let { it / (1.0 - lossPct / 100.0) }
                            val computedCost = if (paidKwh != null && tariff != null) paidKwh * tariff else null

                            // SOC start / end
                            ChargeFieldRow(
                                label = "SOC %:",
                                stacked = largeFont,
                                colors = colors,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    OutlinedTextField(
                                        value = socStartText,
                                        onValueChange = {
                                            socStartText = it.filter { ch -> ch.isDigit() }.take(3)
                                            val reset = ChargeEditResolution.onSocFieldChanged(charge, kwhText)
                                            kwhText = reset.kwhText
                                            kwhEdited = reset.kwhEdited
                                        },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier.weight(1f).widthIn(min = 72.dp),
                                        colors = fieldColors,
                                        singleLine = true,
                                    )
                                    Text(
                                        " → ",
                                        color = colors.textMuted,
                                        fontSize = 13.sp,
                                        modifier = Modifier.padding(horizontal = 4.dp)
                                    )
                                    OutlinedTextField(
                                        value = socEndText,
                                        onValueChange = {
                                            socEndText = it.filter { ch -> ch.isDigit() }.take(3)
                                            val reset = ChargeEditResolution.onSocFieldChanged(charge, kwhText)
                                            kwhText = reset.kwhText
                                            kwhEdited = reset.kwhEdited
                                        },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier.weight(1f).widthIn(min = 72.dp),
                                        colors = fieldColors,
                                        singleLine = true,
                                    )
                                }
                            }

                            // kWh — computed from SOC × battery capacity when SOC was edited or kWh
                            // was absent; otherwise editable (preserves BMS reading until edited).
                            ChargeFieldRow(
                                label = stringResource(R.string.charges_edit_kwh_label),
                                stacked = largeFont,
                                colors = colors,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    OutlinedTextField(
                                        value = kwhDisplay,
                                        onValueChange = {
                                            if (kwhEditable) {
                                                kwhText = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' }
                                                kwhEdited = true
                                            }
                                        },
                                        enabled = kwhEditable,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                        modifier = Modifier.weight(1f).widthIn(min = 100.dp),
                                        colors = fieldColors,
                                        singleLine = true,
                                    )
                                    if (resolution.usingSocEstimate) {
                                        Text(
                                            stringResource(R.string.charges_edit_kwh_from_soc, batteryCapacityKwh),
                                            color = colors.textMuted,
                                            fontSize = 11.sp,
                                            modifier = Modifier.padding(start = 8.dp)
                                        )
                                    }
                                }
                            }

                            // Meter reading — optional; what the wall socket actually billed.
                            ChargeFieldRow(
                                label = stringResource(R.string.charges_edit_meter_label),
                                stacked = largeFont,
                                colors = colors,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    OutlinedTextField(
                                        value = meterText,
                                        onValueChange = {
                                            meterText = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' }
                                            if (meterText.isNotBlank()) costManual = true
                                        },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                        modifier = Modifier.weight(1f).widthIn(min = 100.dp),
                                        colors = fieldColors,
                                        singleLine = true,
                                    )
                                    Text(
                                        if (meterKwh != null) stringResource(R.string.charges_edit_meter_used)
                                        else stringResource(R.string.charges_edit_loss_estimate, lossPct),
                                        color = colors.textMuted,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(start = 8.dp)
                                    )
                                }
                            }

                            // Tariff per kWh
                            ChargeFieldRow(
                                label = stringResource(R.string.charges_edit_tariff_label, currencySymbol),
                                stacked = largeFont,
                                colors = colors,
                            ) {
                                OutlinedTextField(
                                    value = tariffText,
                                    onValueChange = {
                                        tariffText = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' }
                                        costManual = true
                                    },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                    modifier = Modifier.fillMaxWidth().widthIn(min = 120.dp),
                                    colors = fieldColors,
                                    singleLine = true,
                                )
                            }

                            // Cost — computed read-only preview
                            ChargeFieldRow(
                                label = stringResource(R.string.charges_edit_cost_label),
                                stacked = largeFont,
                                colors = colors,
                            ) {
                                Text(
                                    computedCost?.let { "%.2f $currencySymbol".format(it) } ?: "—",
                                    color = colors.textPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            // Action buttons
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (costManual) {
                                    TextButton(
                                        onClick = {
                                            costManual = false
                                            meterText = ""
                                            tariffText = "%.3f".format(periodRate)
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(
                                            stringResource(R.string.charges_edit_follow_period),
                                            color = colors.accentGreen,
                                            fontSize = 14.sp
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                }
                                TextButton(
                                    onClick = onDismiss,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(stringResource(R.string.settings_cancel_button), color = colors.textSecondary, fontSize = 14.sp)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Button(
                                    onClick = {
                                        onSave(
                                            charge.copy(
                                                startTs = startTs,
                                                endTs = charge.endTs?.plus(startTs - charge.startTs),
                                                type = type,
                                                socStart = socStart,
                                                socEnd = socEnd,
                                                kwhCharged = resolution.kwhCharged,
                                                kwhChargedSoc = resolution.kwhChargedSoc,
                                                cost = computedCost,
                                                meterKwh = meterKwh,
                                                costManual = costManual,
                                                detectionSource = resolution.detectionSource,
                                            )
                                        )
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = colors.accentGreen,
                                        contentColor = colors.onAccent,
                                    ),
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(
                                        stringResource(R.string.charges_edit_save_button),
                                        color = colors.onAccent,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDatePicker) {
        val colors = BydTheme.colors
        val dpState = rememberDatePickerState(initialSelectedDateMillis = localDateAsUtcMidnight(startTs))
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                ScaledDialogContent {
                    TextButton(
                        onClick = {
                            dpState.selectedDateMillis?.let { picked ->
                                startTs = combineDateKeepingTime(picked, startTs)
                            }
                            showDatePicker = false
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.charges_edit_save_button), color = colors.accentGreen, fontSize = 14.sp)
                    }
                }
            },
            dismissButton = {
                ScaledDialogContent {
                    TextButton(
                        onClick = { showDatePicker = false },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.settings_cancel_button), color = colors.textSecondary, fontSize = 14.sp)
                    }
                }
            }
        ) {
            ScaledDialogContent {
                DatePicker(state = dpState)
            }
        }
    }
}

@Composable
private fun ChargeFieldRow(
    label: String,
    stacked: Boolean,
    colors: BydColors,
    content: @Composable () -> Unit,
) {
    if (stacked) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(label, color = colors.textSecondary, fontSize = 13.sp)
            content()
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                label,
                color = colors.textSecondary,
                fontSize = 13.sp,
                modifier = Modifier.widthIn(min = 80.dp),
            )
            Box(modifier = Modifier.weight(1f)) {
                content()
            }
        }
    }
}

/**
 * Material3 DatePicker reads/writes its selection in UTC, so seed it with the UTC
 * midnight of [ts]'s LOCAL calendar day. Without this, in UTC+ zones an early-morning
 * timestamp preselects the previous day. Mirror of [combineDateKeepingTime] on the way in.
 */
private fun localDateAsUtcMidnight(ts: Long): Long {
    val local = Calendar.getInstance().apply { timeInMillis = ts }
    return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        clear()
        set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH))
    }.timeInMillis
}

/**
 * Apply the picked day (DatePicker returns UTC midnight) onto [originalTs] while
 * keeping its local time-of-day, so editing the date never zeroes the clock.
 */
private fun combineDateKeepingTime(pickedUtcMidnightMs: Long, originalTs: Long): Long {
    val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = pickedUtcMidnightMs }
    return Calendar.getInstance().apply {
        timeInMillis = originalTs
        set(Calendar.YEAR, utc.get(Calendar.YEAR))
        set(Calendar.MONTH, utc.get(Calendar.MONTH))
        set(Calendar.DAY_OF_MONTH, utc.get(Calendar.DAY_OF_MONTH))
    }.timeInMillis
}

@Composable
private fun TypeRadio(label: String, selected: Boolean, colors: BydColors, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(end = 8.dp)
    ) {
        RadioButton(
            selected = selected,
            onClick = onClick,
            colors = RadioButtonDefaults.colors(
                selectedColor = colors.accentGreen,
                unselectedColor = colors.textMuted
            ),
        )
        Text(label, color = colors.textPrimary, fontSize = 13.sp)
    }
}

@Composable
private fun chargeFieldColors(colors: BydColors) = OutlinedTextFieldDefaults.colors(
    focusedTextColor = colors.textPrimary,
    unfocusedTextColor = colors.textPrimary,
    disabledTextColor = colors.textMuted,
    focusedBorderColor = colors.accentGreen,
    unfocusedBorderColor = colors.cardBorder,
    disabledBorderColor = colors.cardBorder,
    cursorColor = colors.accentGreen,
)

private const val LARGE_FONT_SCALE = 1.25f
