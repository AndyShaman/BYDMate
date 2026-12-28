package com.bydmate.app.ui.settings

import com.bydmate.app.data.charging.ChargeConnector
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import com.bydmate.app.R
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.ui.theme.BydTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One-line description of the period in force today, shown under the «Тарифы и периоды»
 * button so the section stays compact but still tells the driver what is being charged.
 */
@Composable
private fun currentTariffPeriodSummary(state: SettingsUiState, hybrid: Boolean): String {
    val current = state.tariffPeriods.firstOrNull { it.startTs <= System.currentTimeMillis() }
        ?: state.tariffPeriods.lastOrNull()
        ?: return stringResource(R.string.settings_tariff_periods_empty)
    val date = remember(current.startTs) {
        if (current.startTs <= 0L) null
        else SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date(current.startTs))
    }
    val rates = stringResource(
        R.string.settings_tariff_periods_summary,
        "%.2f".format(current.homeRate), "%.2f".format(current.dcRate), state.currencySymbol,
        "%.0f".format(current.acLossPct), "%.0f".format(current.dcLossPct),
    ) + fuelPriceSuffix(current.fuelPricePerLiter, hybrid, stringResource(R.string.dashboard_unit_liters))
    return if (date == null) rates
    else stringResource(R.string.settings_tariff_periods_summary_since, date, rates)
}

@Composable
internal fun BatterySection(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onOpenTariffPeriods: () -> Unit,
) {
    val colors = BydTheme.colors
    val vehicleKind by viewModel.vehicleKind.collectAsStateWithLifecycle()
    val isHybrid = vehicleKind == com.bydmate.app.data.nativestack.VehicleKind.HYBRID
    SectionHeader(text = stringResource(R.string.settings_battery_section_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingsTextField(
                label = stringResource(R.string.settings_battery_capacity_label),
                value = state.batteryCapacity,
                onValueChange = { viewModel.saveBatteryCapacity(it) },
                keyboardType = KeyboardType.Decimal
            )
            SettingHint(stringResource(R.string.settings_battery_capacity_desc))
            if (isHybrid) {
                SettingDivider()
                SettingsTextField(
                    label = stringResource(R.string.settings_fuel_tank_liters_label),
                    value = state.fuelTankLiters,
                    onValueChange = { viewModel.saveFuelTankLiters(it) },
                    keyboardType = KeyboardType.Decimal
                )
                val tankInvalid = state.fuelTankLiters.isNotBlank() &&
                    com.bydmate.app.domain.calculator.FuelTankMath.parseTankLiters(state.fuelTankLiters) == null
                if (tankInvalid) {
                    Text(
                        text = stringResource(R.string.settings_fuel_tank_liters_invalid),
                        color = colors.socRed,
                        fontSize = 12.sp,
                    )
                } else {
                    SettingHint(stringResource(R.string.settings_fuel_tank_liters_desc))
                }
            }
            SettingDivider()
            SettingChipRow(
                title = stringResource(R.string.settings_charge_connector_label),
                description = stringResource(R.string.settings_charge_connector_desc),
                options = ChargeConnector.entries.map { it.label },
                selectedIndex = state.chargeConnector.ordinal,
                onSelect = { idx -> viewModel.saveChargeConnector(ChargeConnector.entries[idx]) },
            )
            SettingDivider()
            SettingActionRow(
                title = stringResource(R.string.settings_tariff_periods_title),
                description = currentTariffPeriodSummary(state, hybrid = isHybrid),
                buttonLabel = stringResource(R.string.settings_tariff_periods_button),
                onClick = { viewModel.showTariffPeriods(); onOpenTariffPeriods() },
                style = SettingButtonStyle.Primary
            )
            SettingHint(stringResource(R.string.settings_tariff_periods_hint))
            state.tariffRecalcStatus?.let {
                Text(it, color = colors.accentGreen, fontSize = 12.sp)
            }
        }
    }

    SectionHeader(text = stringResource(R.string.settings_consumption_section_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SettingsTextField(
                label = stringResource(R.string.settings_consumption_good_label),
                value = state.consumptionGood,
                onValueChange = { viewModel.saveConsumptionGood(it) },
                keyboardType = KeyboardType.Decimal
            )
            SettingHint(stringResource(R.string.settings_consumption_good_desc))
            SettingDivider()
            SettingsTextField(
                label = stringResource(R.string.settings_consumption_bad_label),
                value = state.consumptionBad,
                onValueChange = { viewModel.saveConsumptionBad(it) },
                keyboardType = KeyboardType.Decimal
            )
            SettingHint(stringResource(R.string.settings_consumption_bad_desc))
        }
    }

    if (!isHybrid) {
        SectionHeader(text = stringResource(R.string.settings_range_calc_section_header))
        Card(
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SettingChipRow(
                    title = stringResource(R.string.settings_range_calc_method_label),
                    description = stringResource(R.string.settings_range_calc_method_desc),
                    options = listOf(
                        stringResource(R.string.settings_range_calc_auto),
                        stringResource(R.string.settings_range_calc_manual),
                    ),
                    selectedIndex = if (state.rangeCalcMethod == SettingsRepository.RANGE_CALC_MANUAL) 1 else 0,
                    onSelect = { idx ->
                        viewModel.saveRangeCalcMethod(
                            if (idx == 1) SettingsRepository.RANGE_CALC_MANUAL else SettingsRepository.RANGE_CALC_AUTO
                        )
                    },
                )
                if (state.rangeCalcMethod == SettingsRepository.RANGE_CALC_MANUAL) {
                    SettingDivider()
                    SettingActionRow(
                        title = stringResource(R.string.settings_range_calc_edit_table_button),
                        description = stringResource(R.string.settings_range_calc_edit_table_desc),
                        buttonLabel = stringResource(R.string.settings_range_calc_edit_table_button),
                        onClick = { viewModel.showManualRangeTableDialog() },
                    )
                }
            }
        }
    }
}

@Composable
internal fun AbrpSettingsBlock(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    qrEntryContent: (@Composable () -> Unit)? = null,
) {
    val colors = BydTheme.colors
    SectionHeader(text = stringResource(R.string.settings_abrp_section_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SettingToggleRow(
                title = stringResource(R.string.settings_abrp_telemetry_label),
                traceId = "abrp_telemetry",
                description = stringResource(R.string.settings_abrp_telemetry_description),
                checked = state.abrpTelemetryEnabled,
                onCheckedChange = { viewModel.toggleAbrpTelemetry(it) },
            )
            SettingsTextField(
                label = stringResource(R.string.settings_abrp_token_label),
                value = state.abrpUserToken,
                onValueChange = { viewModel.updateAbrpUserToken(it) },
                keyboardType = KeyboardType.Password,
                secret = true
            )
            qrEntryContent?.invoke()
            SettingToggleRow(
                title = stringResource(R.string.settings_abrp_location_label),
                traceId = "abrp_location",
                description = stringResource(R.string.settings_abrp_location_description),
                checked = state.abrpSendLocation,
                onCheckedChange = { viewModel.toggleAbrpSendLocation(it) },
            )
            SettingActionRow(
                title = stringResource(R.string.settings_abrp_save_button),
                buttonLabel = stringResource(R.string.settings_abrp_save_button),
                onClick = { viewModel.saveAbrpSettings() },
                style = SettingButtonStyle.Primary,
            )
            state.abrpSaveStatus?.let {
                Text(it, color = colors.accentGreen, fontSize = 12.sp)
            }
        }
    }
}

@Composable
internal fun WebhookSettingsBlock(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    qrEntryContent: (@Composable () -> Unit)? = null,
) {
    val colors = BydTheme.colors
    SectionHeader(text = stringResource(R.string.settings_webhook_section_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SettingToggleRow(
                title = stringResource(R.string.settings_webhook_label),
                traceId = "webhook",
                description = stringResource(R.string.settings_webhook_description),
                checked = state.webhookEnabled,
                onCheckedChange = { viewModel.toggleWebhook(it) },
            )
            SettingsTextField(
                label = stringResource(R.string.settings_webhook_url_label),
                value = state.webhookUrl,
                onValueChange = { viewModel.updateWebhookUrl(it) },
                keyboardType = KeyboardType.Uri,
            )
            qrEntryContent?.invoke()
            SettingsTextField(
                label = stringResource(R.string.settings_webhook_secret_label),
                value = state.webhookSecret,
                onValueChange = { viewModel.updateWebhookSecret(it) },
                keyboardType = KeyboardType.Password,
                secret = true
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_webhook_location_label),
                traceId = "webhook_location",
                description = stringResource(R.string.settings_webhook_location_description),
                checked = state.webhookSendLocation,
                onCheckedChange = { viewModel.toggleWebhookSendLocation(it) },
            )
            SettingToggleRow(
                title = stringResource(R.string.settings_webhook_archive_label),
                traceId = "webhook_archive",
                description = stringResource(R.string.settings_webhook_archive_description),
                checked = state.webhookSendArchive,
                onCheckedChange = { viewModel.toggleWebhookSendArchive(it) },
            )
            SettingActionRow(
                title = stringResource(R.string.settings_webhook_save_button),
                buttonLabel = stringResource(R.string.settings_webhook_save_button),
                onClick = { viewModel.saveWebhookSettings() },
                style = SettingButtonStyle.Primary,
            )
            state.webhookSaveStatus?.let {
                Text(it, color = colors.accentGreen, fontSize = 12.sp)
            }
        }
    }
}
