package com.bydmate.app.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BrightnessAuto
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.CarVisualCatalog
import com.bydmate.app.data.car.DashboardBgMode
import com.bydmate.app.data.car.DashboardBgState
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.ui.components.BydDropdownField
import com.bydmate.app.ui.components.BydSecondaryButton
import com.bydmate.app.ui.components.BydSegmentedChip
import com.bydmate.app.ui.tech.TyrePressureUnit
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ThemeMode
import com.bydmate.app.util.APP_LANGUAGES

private sealed interface CarDropdownOption {
    data object Auto : CarDropdownOption
    data class Preset(val preset: CarPresetId) : CarDropdownOption
    data object None : CarDropdownOption
}

/**
 * Settings -> Appearance:
 * 3-mode theme selector, text-only Car dropdown (ZERO mini-car picture cards) + custom photo,
 * language, font scale, distance/pressure units, currency, and map tiles.
 */
@Composable
internal fun AppearanceSection(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    appearanceVm: AppearanceViewModel = hiltViewModel(),
) {
    val themeMode by appearanceVm.themeMode.collectAsStateWithLifecycle()
    val isDark by appearanceVm.isDark.collectAsStateWithLifecycle()
    val bgState by appearanceVm.bgState.collectAsStateWithLifecycle()
    val photoStatus by appearanceVm.photoImportStatus.collectAsStateWithLifecycle()

    ThemeModeCard(
        themeMode = themeMode,
        isDark = isDark,
        onSelectMode = appearanceVm::setThemeMode,
    )

    DashboardCarTextPickerCard(
        bgState = bgState,
        photoStatus = photoStatus,
        onSelectAuto = appearanceVm::setCarAutoMode,
        onSelectPreset = appearanceVm::setCarManualPreset,
        onSelectNone = appearanceVm::setCarNoneMode,
        onImportPhoto = appearanceVm::importCustomPhoto,
        onClearPhoto = appearanceVm::clearCustomPhoto,
    )

    val lang by viewModel.appLanguage.collectAsState()
    AppearanceLanguageCard(currentLang = lang, onLanguageChange = viewModel::setAppLanguage)

    val fontScale by viewModel.fontScale.collectAsState()
    AppearanceFontScaleCard(current = fontScale, onChange = viewModel::setFontScale)

    AppearanceUnitsCard(state = state, viewModel = viewModel)
}

@Composable
private fun ThemeModeCard(
    themeMode: ThemeMode,
    isDark: Boolean,
    onSelectMode: (ThemeMode) -> Unit,
) {
    val colors = BydTheme.colors
    SectionHeader(text = stringResource(R.string.settings_theme_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BydSegmentedChip(
                    label = stringResource(R.string.settings_theme_auto),
                    icon = Icons.Outlined.BrightnessAuto,
                    selected = themeMode == ThemeMode.AUTO,
                    onClick = { onSelectMode(ThemeMode.AUTO) },
                    modifier = Modifier.weight(1f),
                )
                BydSegmentedChip(
                    label = stringResource(R.string.settings_theme_dark),
                    icon = Icons.Outlined.DarkMode,
                    selected = themeMode == ThemeMode.DARK,
                    onClick = { onSelectMode(ThemeMode.DARK) },
                    modifier = Modifier.weight(1f),
                )
                BydSegmentedChip(
                    label = stringResource(R.string.settings_theme_light),
                    icon = Icons.Outlined.LightMode,
                    selected = themeMode == ThemeMode.LIGHT,
                    onClick = { onSelectMode(ThemeMode.LIGHT) },
                    modifier = Modifier.weight(1f),
                )
            }
            if (themeMode == ThemeMode.AUTO) {
                SettingHint(
                    text = stringResource(
                        if (isDark) R.string.settings_theme_auto_now_dark
                        else R.string.settings_theme_auto_now_light,
                    ),
                )
            }
        }
    }
}

@Composable
private fun DashboardCarTextPickerCard(
    bgState: DashboardBgState,
    photoStatus: PhotoImportStatus,
    onSelectAuto: () -> Unit,
    onSelectPreset: (CarPresetId) -> Unit,
    onSelectNone: () -> Unit,
    onImportPhoto: (android.net.Uri) -> Unit,
    onClearPhoto: () -> Unit,
) {
    val colors = BydTheme.colors
    val photoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) onImportPhoto(uri)
    }

    val detectedName = CarVisualCatalog.presetForAutoType(bgState.detectedAutoType).displayName
    val autoLabel = stringResource(R.string.settings_car_auto_detected, detectedName)
    val noneLabel = stringResource(R.string.settings_car_bg_none)
    val customActiveLabel = stringResource(R.string.settings_car_bg_custom_active)

    val options: List<CarDropdownOption> = buildList {
        add(CarDropdownOption.Auto)
        CarPresetId.entries.forEach { add(CarDropdownOption.Preset(it)) }
        add(CarDropdownOption.None)
    }
    val selectedLabel = when (bgState.mode) {
        DashboardBgMode.AUTO -> autoLabel
        DashboardBgMode.PRESET -> (bgState.manualPreset ?: CarVisualCatalog.presetForAutoType(bgState.detectedAutoType)).displayName
        DashboardBgMode.CUSTOM_PHOTO -> customActiveLabel
        DashboardBgMode.NONE -> noneLabel
    }

    SectionHeader(text = stringResource(R.string.settings_car_visual_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                BydDropdownField(
                    label = stringResource(R.string.settings_car_visual_label),
                    selectedLabel = selectedLabel,
                    options = options,
                    optionLabel = { option ->
                        when (option) {
                            CarDropdownOption.Auto -> autoLabel
                            is CarDropdownOption.Preset -> option.preset.displayName
                            CarDropdownOption.None -> noneLabel
                        }
                    },
                    isSelected = { option ->
                        when (option) {
                            CarDropdownOption.Auto -> bgState.mode == DashboardBgMode.AUTO
                            is CarDropdownOption.Preset ->
                                bgState.mode == DashboardBgMode.PRESET && bgState.manualPreset == option.preset
                            CarDropdownOption.None -> bgState.mode == DashboardBgMode.NONE
                        }
                    },
                    onSelect = { option ->
                        when (option) {
                            CarDropdownOption.Auto -> onSelectAuto()
                            is CarDropdownOption.Preset -> onSelectPreset(option.preset)
                            CarDropdownOption.None -> onSelectNone()
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                BydSecondaryButton(
                    text = stringResource(R.string.settings_car_custom_photo_button),
                    icon = Icons.Outlined.PhotoLibrary,
                    enabled = photoStatus != PhotoImportStatus.Importing,
                    onClick = { photoLauncher.launch("image/*") },
                )
            }

            Text(
                text = stringResource(R.string.settings_car_custom_photo_hint),
                color = colors.textSecondary,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )

            if (bgState.customPhotoPath != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.settings_car_custom_photo_saved),
                        color = colors.accentGreen,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f),
                    )
                    BydSecondaryButton(
                        text = stringResource(R.string.settings_car_custom_photo_clear),
                        icon = Icons.Outlined.DeleteOutline,
                        onClick = onClearPhoto,
                    )
                }
            }

            if (photoStatus == PhotoImportStatus.Failed) {
                Text(
                    text = stringResource(R.string.settings_car_custom_photo_error),
                    color = colors.socRed,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun AppearanceLanguageCard(
    currentLang: String,
    onLanguageChange: (String) -> Unit,
) {
    val colors = BydTheme.colors
    val langCodes = APP_LANGUAGES.map { it.first }
    val langLabels = APP_LANGUAGES.map { it.second }
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingChipRow(
                title = stringResource(R.string.settings_language_title),
                options = langLabels,
                selectedIndex = langCodes.indexOf(currentLang).coerceAtLeast(0),
                onSelect = { idx -> if (langCodes[idx] != currentLang) onLanguageChange(langCodes[idx]) },
            )
        }
    }
}

@Composable
private fun AppearanceFontScaleCard(
    current: Float,
    onChange: (Float) -> Unit,
) {
    val colors = BydTheme.colors
    val scales = LocalePreferences.FONT_SCALES
    val labels = listOf(
        stringResource(R.string.settings_font_scale_normal),
        stringResource(R.string.settings_font_scale_large),
        stringResource(R.string.settings_font_scale_xlarge),
    )
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingChipRow(
                title = stringResource(R.string.settings_font_scale_title),
                description = stringResource(R.string.settings_font_scale_desc),
                options = labels,
                selectedIndex = scales.indexOf(current).coerceAtLeast(0),
                onSelect = { idx -> if (scales[idx] != current) onChange(scales[idx]) },
            )
        }
    }
}

@Composable
private fun AppearanceUnitsCard(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
) {
    val colors = BydTheme.colors
    SectionHeader(text = stringResource(R.string.settings_app_units_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingChipRow(
                title = stringResource(R.string.settings_app_distance_label),
                options = listOf(
                    stringResource(R.string.settings_unit_km),
                    stringResource(R.string.settings_unit_miles),
                ),
                selectedIndex = if (state.units == "km") 0 else 1,
                onSelect = { idx -> viewModel.saveUnits(if (idx == 0) "km" else "miles") },
            )
            SettingDivider()
            SettingChipRow(
                title = stringResource(R.string.settings_app_pressure_unit_label),
                options = listOf(
                    stringResource(R.string.settings_unit_bar),
                    stringResource(R.string.settings_unit_psi),
                ),
                selectedIndex = if (TyrePressureUnit.fromSetting(state.pressureUnit) == TyrePressureUnit.Unit.PSI) {
                    1
                } else {
                    0
                },
                onSelect = { idx ->
                    viewModel.savePressureUnit(
                        if (idx == 1) TyrePressureUnit.SETTING_PSI else TyrePressureUnit.SETTING_BAR,
                    )
                },
            )
            SettingDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_app_currency_label),
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                CurrencyPicker(
                    currencyCode = state.currency,
                    currencySymbol = state.currencySymbol,
                    onSelectCurrency = { viewModel.saveCurrency(it) },
                    onSaveCustomCurrency = { viewModel.saveCustomCurrency(it) },
                    modifier = Modifier.widthIn(min = 260.dp, max = 380.dp),
                )
            }
            SettingDivider()
            SettingChipRow(
                title = stringResource(R.string.settings_map_tile_source_label),
                options = listOf("OpenStreetMap", "Amap"),
                selectedIndex = if (state.mapTileSource == "osm") 0 else 1,
                onSelect = { idx -> viewModel.saveMapTileSource(if (idx == 0) "osm" else "amap") },
            )
        }
    }
}
