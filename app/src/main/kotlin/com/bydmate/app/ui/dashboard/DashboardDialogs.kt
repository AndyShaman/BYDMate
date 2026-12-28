package com.bydmate.app.ui.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.data.trips.TripAutoResetMode
import com.bydmate.app.data.trips.TripCounterUi
import com.bydmate.app.ui.components.CardDetailDialog
import com.bydmate.app.ui.theme.BydTheme

/** Popup of the «Топливо» card: the car's own readings only, nothing computed by the app. */
@Composable
internal fun FuelDetailDialog(state: DashboardUiState, onEditPrice: () -> Unit, onDismiss: () -> Unit) {
    val colors = BydTheme.colors
    val km = stringResource(R.string.dashboard_unit_km)
    val tankEst = com.bydmate.app.domain.calculator.FuelTankMath.estimate(state.fuelPercent, state.fuelTankLiters)
    val tankValue = when {
        state.fuelPercent == null -> "—"
        tankEst != null -> stringResource(
            R.string.dashboard_fuel_tank_with_liters,
            state.fuelPercent,
            tankEst.remainingLiters,
        )
        else -> stringResource(R.string.dashboard_fuel_percent_value, state.fuelPercent)
    }
    CardDetailDialog(title = null, borderColor = colors.accentOrange, onDismiss = onDismiss) {
        TripDetailRow(stringResource(R.string.dashboard_fuel_popup_tank), tankValue)
        if (tankEst != null) {
            TripDetailRow(
                stringResource(R.string.dashboard_fuel_popup_to_full),
                stringResource(R.string.dashboard_fuel_approx_liters, tankEst.toFullLiters),
            )
        }
        TripDetailRow(stringResource(R.string.dashboard_fuel_popup_fuel_range), state.fuelRangeKm?.let { "$it $km" } ?: "—")
        TripDetailRow(stringResource(R.string.dashboard_fuel_popup_ev_range), state.evRangeKm?.let { "$it $km" } ?: "—")
        val rpm = state.engineRpm
        when {
            rpm == null -> TripDetailRow(stringResource(R.string.dashboard_fuel_popup_engine_rpm), "—")
            rpm > 0 -> TripDetailRow(stringResource(R.string.dashboard_fuel_popup_engine_rpm),
                stringResource(R.string.dashboard_fuel_rpm_value, rpm), valueColor = colors.accentOrange)
            else -> TripDetailRow(stringResource(R.string.dashboard_fuel_popup_engine_rpm),
                stringResource(R.string.dashboard_fuel_engine_off), valueColor = colors.textMuted)
        }
        TripDetailRow(stringResource(R.string.dashboard_fuel_popup_mileage_hev), state.mileageHevKm?.let { "$it $km" } ?: "—")
        TripDetailRow(stringResource(R.string.dashboard_fuel_popup_mileage_ev), state.mileageEvKm?.let { "$it $km" } ?: "—")
        TripDetailRow(stringResource(R.string.dashboard_fuel_popup_fuel_total),
            state.fuelTotalL?.let { stringResource(R.string.dashboard_fuel_liters_value, it) } ?: "—")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.dashboard_fuel_popup_price), color = colors.textSecondary, fontSize = 13.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(state.fuelPricePerLiter?.let { "%.2f %s".format(it, state.currencySymbol) } ?: "—",
                    color = colors.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace)
                Spacer(Modifier.width(4.dp))
                TextButton(
                    onClick = onEditPrice,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.dashboard_fuel_price_edit), color = colors.accentGreen, fontSize = 13.sp)
                }
            }
        }
        Text(stringResource(R.string.dashboard_fuel_footer), color = colors.textMuted, fontSize = 11.sp)
    }
}

// ============================================================================
// TRIP counter detail popup helpers
// ============================================================================

@Composable
private fun TripDetailRow(
    label: String,
    value: String,
    valueColor: Color = BydTheme.colors.textPrimary,
    labelColor: Color = BydTheme.colors.textSecondary,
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
    onResetClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
    CardDetailDialog(title = null, borderColor = colors.accentGreen, onDismiss = onDismiss) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom) {
            Text(label, color = colors.accentGreen, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text(
                if (ui.resetTs == 0L) stringResource(R.string.dashboard_trip_since_all_time)
                else stringResource(R.string.dashboard_trip_since,
                    java.text.SimpleDateFormat("d MMMM", java.util.Locale.getDefault())
                        .format(java.util.Date(ui.resetTs)),
                    ((System.currentTimeMillis() - ui.resetTs) / 86_400_000L)),
                color = colors.textMuted, fontSize = 11.sp)
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text("%.1f".format(ui.km), color = colors.textPrimary, fontSize = 30.sp,
                fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.dashboard_unit_km), color = colors.textSecondary, fontSize = 14.sp)
        }
        val totalMin = ui.drivingMs / 60_000L
        val timeStr = if (totalMin >= 60)
            stringResource(R.string.dashboard_trip_time_hours_min, totalMin / 60, totalMin % 60)
        else stringResource(R.string.dashboard_trip_time_min, totalMin)
        TripDetailRow(stringResource(R.string.dashboard_trip_count_label), ui.tripCount.toString())
        TripDetailRow(stringResource(R.string.dashboard_trip_driving_time_label), timeStr)
        HorizontalDivider(color = colors.cardBorder)
        TripDetailRow(stringResource(R.string.dashboard_trip_kwh_total_label),
            stringResource(R.string.dashboard_trip_kwh_value, "%.1f".format(ui.kwh)), valueColor = colors.accentGreen)
        TripDetailRow(stringResource(R.string.dashboard_trip_kwh_driving_label),
            stringResource(R.string.dashboard_trip_kwh_value, "%.1f".format(ui.drivingKwh)),
            labelColor = colors.textMuted, indent = true, small = true)
        TripDetailRow(stringResource(R.string.dashboard_trip_kwh_idle_label),
            stringResource(R.string.dashboard_trip_kwh_value, "%.1f".format(ui.idleKwh)),
            labelColor = colors.textMuted, indent = true, small = true)
        if (ui.consumptionKm > 0.0) TripDetailRow(stringResource(R.string.dashboard_trip_avg_label),
            stringResource(R.string.dashboard_trip_avg_value, "%.1f".format(ui.consumptionKwh / ui.consumptionKm * 100.0)))
        HorizontalDivider(color = colors.cardBorder)
        TripDetailRow(stringResource(R.string.dashboard_trip_cost_label),
            "%.2f %s".format(ui.cost, currencySymbol))
        HorizontalDivider(color = colors.cardBorder)
        Text(stringResource(R.string.dashboard_trip_auto_reset_label), color = colors.textSecondary, fontSize = 12.sp)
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
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.dashboard_trip_reset_hint),
                color = colors.textMuted,
                fontSize = 11.sp,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            TextButton(
                onClick = onResetClick,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    stringResource(R.string.dashboard_trip_reset_button),
                    color = colors.socRed,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

// Compact chip inside the TRIP popup where the card surface is already elevated glass.
@Composable
private fun TripAutoResetChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = BydTheme.colors
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, fontSize = 12.sp) },
        shape = RoundedCornerShape(8.dp),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = colors.accentGreen,
            selectedLabelColor = colors.onAccent,
            containerColor = colors.cardSurfaceElevated,
            labelColor = colors.textSecondary
        ),
        border = FilterChipDefaults.filterChipBorder(
            borderColor = Color.Transparent,
            selectedBorderColor = Color.Transparent,
            enabled = true,
            selected = selected
        )
    )
}
