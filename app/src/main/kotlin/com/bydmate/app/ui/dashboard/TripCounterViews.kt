package com.bydmate.app.ui.dashboard

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.data.trips.TripAutoResetMode
import com.bydmate.app.data.trips.TripCounterUi
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.components.CardDetailDialog
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.CardBorder
import com.bydmate.app.ui.theme.CardSurface
import com.bydmate.app.ui.theme.CardSurfaceElevated
import com.bydmate.app.ui.theme.NavyDark
import com.bydmate.app.ui.theme.TextMuted
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary

@OptIn(ExperimentalFoundationApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun TripCounterButton(
    label: String,
    ui: TripCounterUi?,
    modifier: Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurface),
        modifier = modifier.combinedClickable(
            onClick = onClick,
            onLongClickLabel = stringResource(R.string.dashboard_trip_reset_action),
            onLongClick = onLongClick,
        )
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(label, color = TextSecondary, style = MaterialTheme.typography.labelMedium)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("%.0f".format(ui?.km ?: 0.0), color = TextPrimary,
                        fontSize = 18.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    Text(stringResource(R.string.dashboard_unit_km), color = TextMuted, style = MaterialTheme.typography.labelMedium)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("%.1f".format(ui?.kwh ?: 0.0), color = TextPrimary,
                        fontSize = 18.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    Text(stringResource(R.string.dashboard_unit_kwh), color = TextMuted, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
internal fun FuelDetailDialog(state: DashboardUiState, onEditPrice: () -> Unit, onDismiss: () -> Unit) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dashboard_petrol_title)) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.trip_detail_close)) } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                PetrolUsageSection(stringResource(R.string.dashboard_petrol_this_drive), state.currentPetrol)
                PetrolUsageSection(stringResource(R.string.dashboard_petrol_recorded_history), state.recordedPetrol)
                FuelCarReadings(state, onEditPrice)
            }
        },
    )
}

@Composable
private fun FuelCarReadings(state: DashboardUiState, onEditPrice: () -> Unit) {
    val km = stringResource(R.string.dashboard_unit_km)
    Text(stringResource(R.string.dashboard_fuel_footer), color = TextPrimary, style = MaterialTheme.typography.labelLarge)
    TripDetailRow(stringResource(R.string.dashboard_fuel_popup_tank),
        state.fuelPercent?.let { stringResource(R.string.dashboard_fuel_percent_value, it) } ?: "—")
    TripDetailRow(stringResource(R.string.dashboard_petrol_car_range), state.fuelRangeKm?.let { "$it $km" } ?: "—")
    TripDetailRow(stringResource(R.string.dashboard_fuel_popup_ev_range), state.evRangeKm?.let { "$it $km" } ?: "—")
    val rpm = state.engineRpm
    when {
        rpm == null -> TripDetailRow(stringResource(R.string.dashboard_fuel_popup_engine_rpm), "—")
        rpm > 0 -> TripDetailRow(stringResource(R.string.dashboard_fuel_popup_engine_rpm),
            stringResource(R.string.dashboard_fuel_rpm_value, rpm))
        else -> TripDetailRow(stringResource(R.string.dashboard_fuel_popup_engine_rpm),
            stringResource(R.string.dashboard_fuel_engine_off))
    }
    TripDetailRow(stringResource(R.string.dashboard_fuel_popup_mileage_hev), state.mileageHevKm?.let { "$it $km" } ?: "—")
    TripDetailRow(stringResource(R.string.dashboard_fuel_popup_mileage_ev), state.mileageEvKm?.let { "$it $km" } ?: "—")
    TripDetailRow(stringResource(R.string.dashboard_fuel_popup_fuel_total),
        state.fuelTotalL?.let { stringResource(R.string.dashboard_fuel_liters_value, it) } ?: "—")
    TripDetailRow(stringResource(R.string.dashboard_fuel_popup_price),
        state.fuelPricePerLiter?.let { "%.2f %s".format(it, state.currencySymbol) } ?: "—")
    TextButton(onClick = onEditPrice) { Text(stringResource(R.string.dashboard_fuel_price_edit)) }
}

@Composable
private fun TripDetailRow(
    label: String,
    value: String,
    valueColor: Color = TextPrimary,
    labelColor: Color = TextSecondary,
    indent: Boolean = false,
    small: Boolean = false,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = labelColor, fontSize = if (small) 12.sp else 13.sp,
            modifier = if (indent) Modifier.padding(start = 14.dp) else Modifier)
        Text(value, color = valueColor, fontSize = if (small) 12.sp else 13.sp,
            fontWeight = if (small) FontWeight.Normal else FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace)
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun TripCounterDialog(
    label: String,
    ui: TripCounterUi,
    currencySymbol: String,
    mode: TripAutoResetMode,
    onModeChange: (TripAutoResetMode) -> Unit,
    onRequestReset: () -> Unit,
    showPetrol: Boolean = false,
    onDismiss: () -> Unit,
) {
    CardDetailDialog(title = null, borderColor = AccentGreen, onDismiss = onDismiss, dismissOnCardTap = false) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom) {
            Text(label, color = AccentGreen, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text(
                if (ui.resetTs == 0L) stringResource(R.string.dashboard_trip_since_all_time)
                else stringResource(R.string.dashboard_trip_since,
                    java.text.SimpleDateFormat("d MMMM", java.util.Locale.getDefault())
                        .format(java.util.Date(ui.resetTs)),
                    ((System.currentTimeMillis() - ui.resetTs) / 86_400_000L)),
                color = TextMuted, fontSize = 11.sp)
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text("%.1f".format(ui.km), color = TextPrimary, fontSize = 30.sp,
                fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.dashboard_unit_km), color = TextSecondary, fontSize = 14.sp)
        }
        val totalMin = ui.drivingMs / 60_000L
        val timeStr = if (totalMin >= 60)
            stringResource(R.string.dashboard_trip_time_hours_min, totalMin / 60, totalMin % 60)
        else stringResource(R.string.dashboard_trip_time_min, totalMin)
        TripDetailRow(stringResource(R.string.dashboard_trip_count_label), ui.tripCount.toString())
        TripDetailRow(stringResource(R.string.dashboard_trip_driving_time_label), timeStr)
        HorizontalDivider(color = CardBorder)
        TripDetailRow(stringResource(R.string.dashboard_trip_kwh_total_label),
            stringResource(R.string.dashboard_trip_kwh_value, "%.1f".format(ui.kwh)), valueColor = AccentGreen)
        TripDetailRow(stringResource(R.string.dashboard_trip_kwh_driving_label),
            stringResource(R.string.dashboard_trip_kwh_value, "%.1f".format(ui.drivingKwh)),
            labelColor = TextMuted, indent = true, small = true)
        TripDetailRow(stringResource(R.string.dashboard_trip_kwh_idle_label),
            stringResource(R.string.dashboard_trip_kwh_value, "%.1f".format(ui.idleKwh)),
            labelColor = TextMuted, indent = true, small = true)
        if (ui.km > 0.0) TripDetailRow(stringResource(R.string.dashboard_trip_avg_label),
            stringResource(R.string.dashboard_trip_avg_value, "%.1f".format(ui.kwh / ui.km * 100.0)))
        HorizontalDivider(color = CardBorder)
        TripDetailRow(stringResource(R.string.dashboard_trip_cost_label),
            "%.2f %s".format(ui.cost, currencySymbol))
        HorizontalDivider(color = CardBorder)
        if (showPetrol) {
            PetrolUsageSection(stringResource(R.string.dashboard_petrol_title), ui.usageMetrics.petrolPresentation())
            val context = LocalContext.current
            ui.fuelCost?.let {
                TripDetailRow(stringResource(R.string.dashboard_petrol_cost),
                    context.qualifyPetrol("%.2f %s".format(it, currencySymbol), ui.fuelCostPartial))
            }
            HorizontalDivider(color = CardBorder)
        }
        Text(stringResource(R.string.dashboard_trip_auto_reset_label), color = TextSecondary, fontSize = 12.sp)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TripAutoResetMode.entries.forEach { m ->
                val chipLabel = when (m) {
                    TripAutoResetMode.OFF -> R.string.dashboard_trip_auto_reset_off
                    TripAutoResetMode.ANY -> R.string.dashboard_trip_auto_reset_any
                    TripAutoResetMode.AC -> R.string.dashboard_trip_auto_reset_ac
                    TripAutoResetMode.DC -> R.string.dashboard_trip_auto_reset_dc
                    TripAutoResetMode.FULL -> R.string.dashboard_trip_auto_reset_full
                }
                TripAutoResetChip(stringResource(chipLabel), selected = m == mode) { onModeChange(m) }
            }
        }
        TextButton(onClick = onRequestReset, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.dashboard_trip_reset_action))
        }
    }
}

// DashboardPeriodChip on an elevated container: the TRIP popup itself is CardSurface.
@Composable
private fun TripAutoResetChip(label: String, selected: Boolean, onClick: () -> Unit) {
    androidx.compose.material3.FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, fontSize = 12.sp) },
        shape = RoundedCornerShape(8.dp),
        colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
            selectedContainerColor = AccentGreen,
            selectedLabelColor = NavyDark,
            containerColor = CardSurfaceElevated,
            labelColor = TextSecondary
        ),
        border = androidx.compose.material3.FilterChipDefaults.filterChipBorder(
            borderColor = Color.Transparent,
            selectedBorderColor = Color.Transparent,
            enabled = true,
            selected = selected
        )
    )
}

/** Presentation entry point for the pending manual reset. */
@Composable
internal fun TripResetConfirmation(counter: Int, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val label = stringResource(if (counter == 1) R.string.dashboard_trip1_label else R.string.dashboard_trip2_label)
    AppAlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.dashboard_trip_reset_title, label)) },
        text = { Text(stringResource(R.string.dashboard_trip_reset_body)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.dashboard_trip_reset_action)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.dashboard_trip_reset_cancel)) } },
    )
}

@Composable
internal fun TripCounterRow(state: DashboardUiState, onToggle: (Int) -> Unit, onRequestReset: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TripCounterButton(stringResource(R.string.dashboard_trip1_label), state.trip1, Modifier.weight(1f),
            onClick = { onToggle(1) }, onLongClick = { onRequestReset(1) })
        TripCounterButton(stringResource(R.string.dashboard_trip2_label), state.trip2, Modifier.weight(1f),
            onClick = { onToggle(2) }, onLongClick = { onRequestReset(2) })
    }
}
