package com.bydmate.app.ui.settings

import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.bydmate.app.cluster.ClusterEntryPoint
import com.bydmate.app.data.autoservice.AdbRestoreState
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.autoservice.CloudOverWifiState
import com.bydmate.app.data.backup.AutoBackupPeriod
import com.bydmate.app.data.backup.BackupPart
import com.bydmate.app.cluster.ClusterProjectionManager
import dagger.hilt.android.EntryPointAccessors
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.components.QrCode
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.rememberCoroutineScope
import com.bydmate.app.data.telegram.ReportField
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import com.bydmate.app.R
import com.bydmate.app.ui.components.AdbVerdictDialog
import com.bydmate.app.ui.components.adbVerdictColor
import com.bydmate.app.ui.components.adbVerdictText
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.hud.HudCheck
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun CarSystemAdbBlocks(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    val clusterPrefs = remember {
        context.getSharedPreferences(ClusterProjectionManager.PREFS_NAME, Context.MODE_PRIVATE)
    }
    val clusterEntryPoint = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, ClusterEntryPoint::class.java)
    }

    // Car system: settings that change the head unit itself, not the app.
    SectionHeader(text = stringResource(R.string.settings_car_system_header))

    // Volume-knob press → play/pause. The interception lives in the a11y key filter, so turning
    // the switch on self-enables it via the daemon, exactly like the projection card.
    var knobPlayPause by remember {
        mutableStateOf(clusterPrefs.getBoolean(ClusterProjectionManager.KEY_KNOB_PLAY_PAUSE, false))
    }
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingToggleRow(
                title = stringResource(R.string.settings_knob_play_pause_title),
                traceId = "knob_play_pause",
                description = stringResource(R.string.settings_knob_play_pause_desc),
                checked = knobPlayPause,
                onCheckedChange = {
                    knobPlayPause = it
                    clusterPrefs.edit().putBoolean(ClusterProjectionManager.KEY_KNOB_PLAY_PAUSE, it).apply()
                    if (it) {
                        ClusterProjectionManager.enableStarControl(
                            clusterEntryPoint.helperClient(), clusterEntryPoint.helperBootstrap())
                    }
                },
            )
        }
    }

    // ADB restore (firmwares that close port 5555 on every reboot). The toggle is shown on
    // every car: where the port survives a reboot the status line simply says so.
    val adbRestore = remember { clusterEntryPoint.adbRestoreManager() }
    var adbRestoreEnabled by remember { mutableStateOf(adbRestore.isEnabled()) }
    // Quiet foreground notification: hoisted so applying a setup preset refreshes all local toggles.
    var quietNotification by remember {
        mutableStateOf(
            clusterPrefs.getBoolean(com.bydmate.app.service.TrackingService.KEY_QUIET_NOTIFICATION, false),
        )
    }
    var skipNextAdbAttempt by remember { mutableStateOf(false) }
    LaunchedEffect(state.presetApplyEpoch) {
        if (state.presetApplyEpoch > 0) {
            knobPlayPause = clusterPrefs.getBoolean(ClusterProjectionManager.KEY_KNOB_PLAY_PAUSE, false)
            val nextAdb = adbRestore.isEnabled()
            if (nextAdb && !adbRestoreEnabled) skipNextAdbAttempt = true
            adbRestoreEnabled = nextAdb
            quietNotification = clusterPrefs.getBoolean(
                com.bydmate.app.service.TrackingService.KEY_QUIET_NOTIFICATION,
                false,
            )
        }
    }
    // Android 10: no switch, one line saying the restore is not available there.
    val adbRestoreSupported = remember { adbRestore.isSupported() }
    var adbRestoreHelpOpen by remember { mutableStateOf(false) }
    val adbRestoreState by adbRestore.state.collectAsStateWithLifecycle()
    val adbVerdict by viewModel.adbVerdict.collectAsStateWithLifecycle()
    val adbChecking by viewModel.adbChecking.collectAsStateWithLifecycle()
    // The verdict the dialog was opened for; cleared when the problem goes away.
    var openAdbVerdict by remember { mutableStateOf<AdbVerdict?>(null) }
    LaunchedEffect(adbVerdict) {
        if (adbVerdict == null || adbVerdict == AdbVerdict.OK) openAdbVerdict = null
    }
    LaunchedEffect(adbRestoreEnabled) {
        if (adbRestoreEnabled) {
            if (skipNextAdbAttempt) {
                skipNextAdbAttempt = false
            } else {
                adbRestore.requestAttempt("settings")
            }
        }
    }
    // BYD cloud over Wi-Fi (#310), same card. Every step goes through ADB to ourselves.
    val cloudOverWifi = remember { clusterEntryPoint.cloudOverWifiManager() }
    var cloudOverWifiEnabled by remember { mutableStateOf(cloudOverWifi.isEnabled()) }
    var cloudOverWifiHelpOpen by remember { mutableStateOf(false) }
    val cloudOverWifiState by cloudOverWifi.state.collectAsStateWithLifecycle()
    val cloudAdbReady = adbVerdict == AdbVerdict.OK || adbVerdict == AdbVerdict.HELPER_DOWN
    LaunchedEffect(cloudOverWifiEnabled) {
        if (cloudOverWifiEnabled) cloudOverWifi.requestAttempt("settings")
    }
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            if (adbRestoreSupported) {
                SettingToggleRow(
                    title = stringResource(R.string.settings_adb_restore_title),
                    traceId = "adb_restore",
                    description = stringResource(R.string.settings_adb_restore_desc),
                    checked = adbRestoreEnabled,
                    onCheckedChange = { enabled ->
                        adbRestoreEnabled = enabled
                        adbRestore.setEnabled(enabled)
                    },
                    onHelp = { adbRestoreHelpOpen = true },
                )
                adbRestoreStatusText(adbRestoreState)?.let { SettingHint(text = it) }
            } else {
                SettingInfoRow(
                    title = stringResource(R.string.settings_adb_restore_title),
                    description = stringResource(R.string.settings_adb_restore_status_unsupported),
                )
            }
            val verdict = adbVerdict
            if (adbChecking) {
                Text(
                    stringResource(R.string.adb_verdict_checking),
                    color = colors.textSecondary, fontSize = 12.5.sp,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            } else if (verdict != null && verdict != AdbVerdict.OK) {
                val link = stringResource(
                    if (verdict == AdbVerdict.NOT_ENABLED) R.string.adb_verdict_link_how
                    else R.string.adb_verdict_link_more
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable { openAdbVerdict = verdict }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        buildAnnotatedString {
                            withStyle(SpanStyle(color = adbVerdictColor(verdict))) { append(adbVerdictText(verdict)) }
                            append(" ")
                            withStyle(SpanStyle(color = colors.accentBlue, fontWeight = FontWeight.SemiBold)) { append(link) }
                        },
                        fontSize = 12.5.sp,
                    )
                }
            }
            SettingDivider()
            SettingToggleRow(
                title = stringResource(R.string.settings_cloud_wifi_title),
                traceId = "cloud_over_wifi",
                description = stringResource(R.string.settings_cloud_wifi_desc),
                checked = cloudOverWifiEnabled,
                onCheckedChange = { enabled ->
                    cloudOverWifiEnabled = enabled
                    cloudOverWifi.setEnabled(enabled)
                },
                enabled = cloudOverWifiSwitchEnabled(cloudOverWifiState, cloudOverWifiEnabled, cloudAdbReady),
                onHelp = { cloudOverWifiHelpOpen = true },
            )
            val cloudLockedNoAdb = adbVerdict != null && !cloudAdbReady
            val cloudStatus = if (!cloudOverWifiEnabled && cloudLockedNoAdb &&
                cloudOverWifiState == CloudOverWifiState.Disabled
            ) {
                stringResource(R.string.settings_cloud_wifi_status_no_adb)
            } else {
                cloudOverWifiStatusText(cloudOverWifiState)
            }
            cloudStatus?.let { SettingHint(text = it) }
        }
    }
    val dialogVerdict = adbVerdict
    if (openAdbVerdict != null && dialogVerdict != null && dialogVerdict != AdbVerdict.OK) {
        AdbVerdictDialog(
            verdict = dialogVerdict,
            restoreEnabled = adbRestoreEnabled,
            restoreSupported = adbRestoreSupported,
            onCheck = { viewModel.recheckAdb() },
            onEnableRestore = {
                adbRestoreEnabled = true
                viewModel.enableAdbRestore()
            },
            onOpenDiagnostics = null,
            onDismiss = { openAdbVerdict = null },
        )
    }
    if (adbRestoreHelpOpen) {
        AppAlertDialog(
            onDismissRequest = { adbRestoreHelpOpen = false },
            containerColor = colors.cardSurface,
            title = {
                Text(stringResource(R.string.settings_adb_restore_help_title), color = colors.textPrimary)
            },
            text = {
                Text(
                    stringResource(R.string.settings_adb_restore_help_body),
                    color = colors.textSecondary, fontSize = 14.sp, lineHeight = 19.sp,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { adbRestoreHelpOpen = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.nav_autostart_dialog_button), color = colors.accentGreen)
                }
            },
        )
    }
    if (cloudOverWifiHelpOpen) {
        AppAlertDialog(
            onDismissRequest = { cloudOverWifiHelpOpen = false },
            containerColor = colors.cardSurface,
            title = {
                Text(stringResource(R.string.settings_cloud_wifi_help_title), color = colors.textPrimary)
            },
            text = {
                Text(
                    stringResource(R.string.settings_cloud_wifi_help_body),
                    color = colors.textSecondary, fontSize = 14.sp, lineHeight = 19.sp,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { cloudOverWifiHelpOpen = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.nav_autostart_dialog_button), color = colors.accentGreen)
                }
            },
        )
    }

    // Hidden BYD language dialog (UI7 only). We never write the locale ourselves — the button just
    // opens the factory dialog, and the card stays hidden on firmwares that do not ship it.
    val localeIntent = remember { Intent("android.settings.LOCALE_SETTINGS1") }
    val localeDialogAvailable = remember {
        context.packageManager.resolveActivity(localeIntent, 0) != null
    }
    if (localeDialogAvailable) {
        val localeUnavailableToast = stringResource(R.string.settings_car_language_unavailable)
        Card(
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                SettingActionRow(
                    title = stringResource(R.string.settings_car_language_title),
                    description = stringResource(R.string.settings_car_language_desc),
                    buttonLabel = stringResource(R.string.settings_car_language_button),
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(localeIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }.onFailure {
                            Toast.makeText(context, localeUnavailableToast, Toast.LENGTH_LONG).show()
                        }
                    },
                )
            }
        }
    }

    // Time zone lock (#379) & quiet foreground notification
    var timezoneLock by remember { mutableStateOf(viewModel.isTimezoneLockOn()) }
    var timezoneLockFailed by remember { mutableStateOf(false) }
    var timezoneLockBusy by remember { mutableStateOf(false) }
    val timezoneScope = rememberCoroutineScope()
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingToggleRow(
                title = stringResource(R.string.settings_timezone_lock_title),
                traceId = "timezone_lock",
                description = stringResource(R.string.settings_timezone_lock_desc),
                checked = timezoneLock,
                onCheckedChange = { on ->
                    timezoneLockBusy = true
                    timezoneScope.launch {
                        val ok = viewModel.setTimezoneLock(on)
                        if (ok) timezoneLock = on
                        timezoneLockFailed = !ok
                        timezoneLockBusy = false
                    }
                },
                enabled = !timezoneLockBusy,
            )
            if (timezoneLockFailed) SettingHint(text = stringResource(R.string.settings_timezone_lock_failed))
            SettingDivider()
            SettingToggleRow(
                title = stringResource(R.string.settings_quiet_notification_title),
                traceId = "quiet_notification",
                description = stringResource(R.string.settings_quiet_notification_desc),
                checked = quietNotification,
                onCheckedChange = {
                    quietNotification = it
                    clusterPrefs.edit().putBoolean(com.bydmate.app.service.TrackingService.KEY_QUIET_NOTIFICATION, it).apply()
                },
            )
        }
    }

    // Autostart status card
    SectionHeader(text = stringResource(R.string.settings_autostart_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            SettingStatusRow(
                title = if (state.lastBootInfo != null) {
                    stringResource(R.string.settings_autostart_recorded, state.lastBootInfo!!)
                } else {
                    stringResource(R.string.settings_autostart_not_recorded)
                },
                description = stringResource(R.string.settings_autostart_desc),
                ok = state.lastBootInfo != null,
                buttonLabel = stringResource(R.string.settings_autostart_open_button),
                onClick = { com.bydmate.app.util.AutostartScreen.open(context) },
            )
        }
    }
}

@Composable
internal fun BackupAndPresetsSubpage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
) {
    val colors = BydTheme.colors
    var showSaveDialog by remember { mutableStateOf(false) }
    var showSavePresetDialog by remember { mutableStateOf(false) }

    if (showSavePresetDialog) {
        SavePresetNameDialog(
            onSave = { name ->
                showSavePresetDialog = false
                viewModel.saveSetupPreset(name)
            },
            onDismiss = { showSavePresetDialog = false },
        )
    }

    state.savedPresetFile?.let { file ->
        SavedPresetDialog(
            file = file,
            onShare = { viewModel.shareExportedPreset() },
            onDismiss = { viewModel.dismissExportedPreset() },
        )
    }

    state.presetCandidates?.let { files ->
        PresetPickerDialog(
            files = files,
            error = state.presetPickError,
            onPick = { viewModel.pickPresetFile(it) },
            onDismiss = { viewModel.closePresetPicker() },
        )
    }

    state.presetPreview?.let { preview ->
        PresetPreviewDialog(
            preview = preview,
            onApply = { viewModel.applySetupPreset() },
            onDismiss = { viewModel.dismissPresetPreview() },
        )
    }

    state.restoreCandidates?.let { files ->
        AppAlertDialog(
            onDismissRequest = { viewModel.closeRestorePicker() },
            title = {
                Text(
                    stringResource(R.string.settings_config_restore_pick_title),
                    color = colors.textPrimary,
                )
            },
            text = {
                if (files.isEmpty()) {
                    Text(
                        stringResource(R.string.settings_config_restore_pick_empty),
                        color = colors.textSecondary,
                    )
                } else {
                    val dateFormat = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        items(files) { file ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable { viewModel.pickRestoreFile(file) }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Text(file.name, color = colors.textPrimary, fontSize = 13.sp, maxLines = 1)
                                Text(
                                    dateFormat.format(Date(file.lastModified())),
                                    color = colors.textSecondary,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = { viewModel.closeRestorePicker() },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        stringResource(R.string.settings_config_restore_confirm_cancel),
                        color = colors.textSecondary,
                    )
                }
            },
            containerColor = colors.cardSurfaceElevated,
        )
    }

    state.restoreChoice?.let { choice ->
        BackupPartsDialog(
            title = stringResource(R.string.settings_config_restore_dialog_title),
            initial = choice.parts,
            available = choice.parts,
            confirmLabel = stringResource(R.string.settings_config_restore_confirm_ok),
            confirmColor = colors.socRed,
            warning = stringResource(R.string.settings_config_restore_warning),
            busy = state.restoreInProgress || state.presetInProgress,
            onConfirm = { viewModel.restoreConfig(choice.file, it) },
            onDismiss = { viewModel.dismissRestoreChoice() },
        )
    }

    if (showSaveDialog) {
        BackupPartsDialog(
            title = stringResource(R.string.settings_config_save_dialog_title),
            initial = state.manualBackupParts,
            available = BackupPart.ALL,
            confirmLabel = stringResource(R.string.settings_config_save_button),
            confirmColor = colors.accentGreen,
            warning = null,
            busy = state.restoreInProgress || state.presetInProgress,
            onConfirm = {
                showSaveDialog = false
                viewModel.saveConfiguration(it)
            },
            onDismiss = { showSaveDialog = false },
        )
    }

    state.savedBackup?.let { saved ->
        SavedBackupDialog(
            saved = saved,
            withKeys = BackupPart.KEYS in state.manualBackupParts,
            onShare = { viewModel.shareExportedBackup() },
            onDismiss = { viewModel.dismissExportedBackup() },
        )
    }

    SectionHeader(text = stringResource(R.string.settings_data_tile_backup))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            SettingSubhead(stringResource(R.string.settings_config_header))
            SettingActionRow(
                title = stringResource(R.string.settings_config_save_title),
                description = stringResource(R.string.settings_config_save_desc),
                buttonLabel = stringResource(R.string.settings_config_save_button),
                onClick = { showSaveDialog = true },
                style = SettingButtonStyle.Primary,
                enabled = !state.restoreInProgress && !state.presetInProgress,
            )
            SettingDivider()
            SettingActionRow(
                title = stringResource(R.string.settings_config_restore_button),
                description = stringResource(R.string.settings_config_restore_desc),
                buttonLabel = stringResource(R.string.settings_config_restore_pick_button),
                onClick = { viewModel.openRestorePicker() },
                enabled = !state.restoreInProgress && !state.presetInProgress,
            )
            if (state.configStatus != null) {
                SettingHint(text = state.configStatus!!)
            }
            AutoBackupScheduleRows(state, viewModel)
            SettingDivider()
            SettingSubhead(stringResource(R.string.settings_preset_header))
            SettingActionRow(
                title = stringResource(R.string.settings_preset_save_title),
                description = stringResource(R.string.settings_preset_save_desc),
                buttonLabel = stringResource(R.string.settings_config_save_button),
                onClick = { showSavePresetDialog = true },
                enabled = !state.presetInProgress && !state.restoreInProgress,
            )
            SettingDivider()
            SettingActionRow(
                title = stringResource(R.string.settings_preset_apply_title),
                description = stringResource(R.string.settings_preset_apply_desc),
                buttonLabel = stringResource(R.string.settings_preset_apply_button),
                onClick = { viewModel.openPresetPicker() },
                enabled = !state.presetInProgress && !state.restoreInProgress,
            )
            state.presetStatus?.let { SettingHint(text = it) }
        }
    }
}

@Composable
internal fun DiagnosticResetsCard(viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    SectionHeader(text = stringResource(R.string.settings_help_resets_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            SettingActionRow(
                title = stringResource(R.string.settings_reset_seat_channel),
                description = stringResource(R.string.settings_reset_seat_channel_hint),
                buttonLabel = stringResource(R.string.settings_reset_seat_channel),
                onClick = { viewModel.resetSeatChannel() },
                style = SettingButtonStyle.Warning,
            )
            SettingDivider()
            SettingActionRow(
                title = stringResource(R.string.settings_reset_trip_source),
                description = stringResource(R.string.settings_reset_trip_source_hint),
                buttonLabel = stringResource(R.string.settings_reset_trip_source),
                onClick = { viewModel.resetTripSourceDetection() },
                style = SettingButtonStyle.Warning,
            )
        }
    }
}

/**
 * Emulator group (the in-process car emulator): the enable toggle, the panel QR and the restart
 * ask. Hidden on vendor head units — emulation cannot engage where the BYD framework is present.
 */
@Composable
internal fun EmulatorCard() {
    val colors = BydTheme.colors
    SectionHeader(text = stringResource(R.string.settings_emulator_section))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            if (!com.bydmate.app.emulator.EmulatorPrefs.hasVendorFramework()) {
                val emulatorContext = LocalContext.current
                var emulatorEnabled by remember { mutableStateOf(com.bydmate.app.emulator.EmulatorPrefs.enabled(emulatorContext)) }
                var emulatorRestartAsk by remember { mutableStateOf(false) }
                SettingToggleRow(
                    title = stringResource(R.string.settings_emulator_title),
                    traceId = "emulator",
                    description = stringResource(R.string.settings_emulator_desc),
                    checked = emulatorEnabled,
                    onCheckedChange = { on ->
                        emulatorEnabled = on
                        com.bydmate.app.emulator.EmulatorPrefs.setEnabled(emulatorContext, on)
                        if (on) emulatorRestartAsk = true
                    },
                )
                if (emulatorEnabled) {
                    SettingDivider()
                    var emulatorPanelOpen by remember { mutableStateOf(false) }
                    SettingActionRow(
                        title = stringResource(R.string.settings_emulator_panel_title),
                        description = stringResource(R.string.settings_emulator_panel_desc),
                        buttonLabel = stringResource(R.string.settings_emulator_panel_button),
                        onClick = { emulatorPanelOpen = true },
                        style = SettingButtonStyle.Primary,
                    )
                    if (emulatorPanelOpen) {
                        AppAlertDialog(
                            onDismissRequest = { emulatorPanelOpen = false },
                            containerColor = colors.cardSurface,
                            title = {
                                Text(stringResource(R.string.settings_emulator_panel_title), color = colors.textPrimary)
                            },
                            text = {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    val url = remember { com.bydmate.app.emulator.EmulatorBridge.panelUrl() }
                                    if (url == null) {
                                        Text(
                                            stringResource(R.string.settings_emulator_panel_no_wifi),
                                            color = colors.textSecondary, fontSize = 14.sp,
                                        )
                                    } else {
                                        QrCode(text = url, modifier = Modifier.size(220.dp))
                                        Spacer(Modifier.height(10.dp))
                                        Text(url, color = colors.textSecondary, fontSize = 14.sp)
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = { emulatorPanelOpen = false }) {
                                    Text(stringResource(R.string.settings_backup_close), color = colors.accentGreen)
                                }
                            },
                        )
                    }
                }
                if (emulatorRestartAsk) {
                    AppAlertDialog(
                        onDismissRequest = { emulatorRestartAsk = false },
                        containerColor = colors.cardSurface,
                        title = {
                            Text(stringResource(R.string.settings_emulator_restart_title), color = colors.textPrimary)
                        },
                        text = {
                            Text(
                                stringResource(R.string.settings_emulator_restart_text),
                                color = colors.textSecondary, fontSize = 14.sp, lineHeight = 19.sp,
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                emulatorRestartAsk = false
                                restartApp(emulatorContext)
                            }) {
                                Text(stringResource(R.string.settings_emulator_restart_now), color = colors.accentGreen)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { emulatorRestartAsk = false }) {
                                Text(stringResource(R.string.settings_emulator_restart_later), color = colors.textSecondary)
                            }
                        },
                    )
                }
            }
        }
    }
}


/** Log recording (with optional QR download button), fid recorder (test builds), and fid catalog dump. */
@Composable
internal fun DiagnosticsRows(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    qrLogPath: String? = state.lastLogPath,
    onOpenQrLogDownload: (() -> Unit)? = null,
) {
    val colors = BydTheme.colors
    // Title and body of the open [?] dialog; null = closed.
    var help by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    help?.let { (title, body) ->
        AppAlertDialog(
            onDismissRequest = { help = null },
            containerColor = colors.cardSurface,
            title = { Text(stringResource(title), color = colors.textPrimary) },
            text = {
                Text(
                    stringResource(body),
                    color = colors.textSecondary, fontSize = 14.sp, lineHeight = 19.sp,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { help = null }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.nav_autostart_dialog_button), color = colors.accentGreen)
                }
            },
        )
    }
    SettingActionRow(
        title = stringResource(R.string.settings_log_recording_start_button),
        description = stringResource(R.string.settings_log_recording_desc),
        buttonLabel = if (state.isRecordingLogs) {
            stringResource(R.string.settings_log_recording_stop_button)
        } else {
            stringResource(R.string.settings_log_recording_start_button)
        },
        onClick = {
            if (state.isRecordingLogs) viewModel.stopLogRecording()
            else viewModel.startLogRecording()
        },
        secondButtonLabel = when {
            state.canSendLogToTelegram -> stringResource(R.string.settings_log_tg_send)
            state.canShareLog -> stringResource(R.string.settings_backup_share)
            else -> null
        },
        onSecondClick = { viewModel.sendLog() },
        secondButtonEnabled = !state.logSending,
        onHelp = { help = R.string.settings_log_recording_start_button to R.string.settings_log_recording_help },
    )
    if (qrLogPath != null && !state.isRecordingLogs && onOpenQrLogDownload != null) {
        OutlinedButton(
            onClick = onOpenQrLogDownload,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, colors.accentGreen),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.accentGreen),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .heightIn(min = 48.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_log_qr_button),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
    if (state.logSaveStatus != null) {
        SettingHint(
            text = state.logSaveStatus!!,
        )
    }
    // Diagnostic fid recorder (-test/debug builds only): the daemon owns the run, this row
    // only reflects and toggles it, so a reopened screen still shows a recording in force.
    if (state.fidRecorderVisible) {
        SettingDivider()
        SettingToggleRow(
            title = stringResource(R.string.settings_fid_recorder_title),
            traceId = "fid_recorder",
            description = stringResource(R.string.settings_fid_recorder_desc),
            checked = state.fidRecorderRunning,
            onCheckedChange = { viewModel.setFidRecorder(it) },
            onHelp = { help = R.string.settings_fid_recorder_title to R.string.settings_fid_recorder_help },
        )
        if (state.fidRecorderError != null) {
            SettingHint(
                text = stringResource(R.string.settings_fid_recorder_error, state.fidRecorderError!!),
            )
        }
        if (state.fidRecorderFile != null) {
            SettingHint(
                text = stringResource(R.string.settings_fid_recorder_file, state.fidRecorderFile!!),
            )
        }
    }
    SettingDivider()
    SettingActionRow(
        title = stringResource(R.string.settings_fid_dump_button),
        description = stringResource(R.string.settings_fid_dump_desc),
        buttonLabel = stringResource(R.string.settings_config_save_button),
        onClick = { viewModel.dumpFids() },
        onHelp = { help = R.string.settings_fid_dump_button to R.string.settings_fid_dump_help },
    )
    if (state.fidDumpStatus != null) {
        SettingHint(
            text = state.fidDumpStatus!!,
        )
    }
}

/** «Проверка HUD»: about 90 s of test hints on the glass; the recorded log and a video of the
 *  glass tell which channel draws on this car. The row only starts the check and shows where it is. */
@Composable
internal fun HudCheckRow(onWayChosen: (Int) -> Unit) {
    val context = LocalContext.current
    val hudCheck = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, ClusterEntryPoint::class.java).hudCheck()
    }
    val checkState by hudCheck.state.collectAsStateWithLifecycle()
    val askAnswer by hudCheck.askAnswer.collectAsStateWithLifecycle()
    val notice by hudCheck.notice.collectAsStateWithLifecycle()
    // After an answer: the way the check picked, 0 when the glass showed nothing.
    var answered by remember { mutableStateOf<Int?>(null) }
    if (askAnswer) {
        HudCheckQuestionDialog(
            onAnswer = { seen ->
                val way = hudCheck.answer(seen)
                way?.let(onWayChosen)
                answered = way ?: 0
            },
            onDismiss = { hudCheck.dismissAnswer() },
        )
    }
    answered?.let { way -> HudCheckAnswerDialog(way) { answered = null } }
    // The hint line under the row is easy to miss: a refusal or a route that ended the check is
    // also said once in a dialog.
    notice?.let { HudCheckNoticeDialog(it) { hudCheck.dismissNotice() } }
    val running = checkState is HudCheck.State.Preparing || checkState is HudCheck.State.Step ||
        checkState == HudCheck.State.Restoring
    SettingActionRow(
        title = stringResource(R.string.settings_hud_check_title),
        description = stringResource(R.string.settings_hud_check_desc),
        buttonLabel = stringResource(R.string.settings_hud_check_button),
        onClick = { hudCheck.start() },
        enabled = !running,
    )
    val hint = when (val s = checkState) {
        HudCheck.State.Idle -> null
        HudCheck.State.Preparing -> stringResource(R.string.settings_hud_check_preparing)
        is HudCheck.State.Step -> stringResource(R.string.settings_hud_check_step, s.number, HudCheck.STEPS)
        HudCheck.State.Restoring -> stringResource(R.string.settings_hud_check_restoring)
        HudCheck.State.Done -> stringResource(R.string.settings_hud_check_done)
        HudCheck.State.RouteStarted -> stringResource(R.string.settings_hud_check_route_started)
        is HudCheck.State.Refused -> stringResource(
            when (s.reason) {
                HudCheck.Refusal.GUIDANCE -> R.string.settings_hud_check_refused_guidance
                HudCheck.Refusal.MOVING -> R.string.settings_hud_check_refused_moving
                HudCheck.Refusal.NO_LINK -> R.string.settings_hud_check_refused_no_link
            }
        )
    }
    hint?.let { SettingHint(text = it) }
}

/** A hint line with a small orange tag after it (way 3 «пробный»). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun HudTrialHint(text: String, tag: String) {
    val colors = BydTheme.colors
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(text = text, color = colors.textMuted, fontSize = 12.sp, lineHeight = 16.sp)
        Text(
            text = tag,
            color = colors.accentOrange,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .border(1.dp, colors.accentOrange, RoundedCornerShape(4.dp))
                .padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}

/** The end of a finished HUD check: which number the glass showed; the smallest picks the way. */
@Composable
private fun HudCheckQuestionDialog(onAnswer: (Int?) -> Unit, onDismiss: () -> Unit) {
    val colors = BydTheme.colors
    AppAlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.settings_hud_answer_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.settings_hud_answer_text), color = colors.textSecondary, fontSize = 14.sp, lineHeight = 19.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HudCheck.MARKERS.forEach { marker ->
                        Button(
                            onClick = { onAnswer(marker) },
                            modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 4.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accentGreen, contentColor = colors.onAccent),
                        ) { Text(marker.toString(), fontSize = 20.sp, fontWeight = FontWeight.Medium, maxLines = 1) }
                    }
                }
                OutlinedButton(
                    onClick = { onAnswer(null) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, colors.cardBorder),
                ) { Text(stringResource(R.string.settings_hud_answer_none), color = colors.textPrimary, fontSize = 15.sp) }
            }
        },
        confirmButton = {},
    )
}

/** What the answer did: the way picked ([way] 1..3), or 0 = the glass showed nothing, way kept. */
@Composable
private fun HudCheckAnswerDialog(way: Int, onDone: () -> Unit) {
    val colors = BydTheme.colors
    AppAlertDialog(
        onDismissRequest = onDone,
        title = {
            Text(
                if (way > 0) stringResource(R.string.settings_hud_answer_chosen_title, way)
                else stringResource(R.string.settings_hud_answer_nothing_title)
            )
        },
        text = {
            Text(
                stringResource(
                    if (way > 0) R.string.settings_hud_answer_chosen_text else R.string.settings_hud_answer_nothing_text
                ),
                fontSize = 14.sp, lineHeight = 19.sp,
            )
        },
        confirmButton = {
            Button(
                onClick = onDone,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.accentGreen, contentColor = colors.onAccent),
            ) { Text(stringResource(R.string.settings_hud_answer_done), fontSize = 14.sp, fontWeight = FontWeight.Medium) }
        },
    )
}

/** Why the check did not run through, and what to do: [notice] is a refusal or a route that ended it. */
@Composable
private fun HudCheckNoticeDialog(notice: HudCheck.State, onDone: () -> Unit) {
    val colors = BydTheme.colors
    val text = when (notice) {
        HudCheck.State.RouteStarted -> R.string.settings_hud_check_notice_route_started
        is HudCheck.State.Refused -> when (notice.reason) {
            HudCheck.Refusal.GUIDANCE -> R.string.settings_hud_check_notice_guidance
            HudCheck.Refusal.MOVING -> R.string.settings_hud_check_notice_moving
            HudCheck.Refusal.NO_LINK -> R.string.settings_hud_check_refused_no_link
        }
        else -> return
    }
    AppAlertDialog(
        onDismissRequest = onDone,
        title = {
            Text(
                stringResource(
                    if (notice == HudCheck.State.RouteStarted) R.string.settings_hud_check_notice_interrupted_title
                    else R.string.settings_hud_check_notice_refused_title
                )
            )
        },
        text = { Text(stringResource(text), fontSize = 14.sp, lineHeight = 19.sp) },
        confirmButton = {
            Button(
                onClick = onDone,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.accentGreen, contentColor = colors.onAccent),
            ) { Text(stringResource(R.string.settings_hud_check_notice_ok), fontSize = 14.sp, fontWeight = FontWeight.Medium) }
        },
    )
}

/**
 * Automatic backup schedule (#237, #238): period and part chips with the last run.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AutoBackupScheduleRows(state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    val periods = AutoBackupPeriod.entries
    val locale = LocalConfiguration.current.locales[0]
    val dateFormat = remember(locale) { SimpleDateFormat("d MMM HH:mm", locale) }
    SettingDivider()
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                stringResource(R.string.settings_auto_backup_title),
                color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium,
            )
            Text(
                stringResource(R.string.settings_auto_backup_desc),
                color = colors.textSecondary, fontSize = 12.sp, lineHeight = 16.sp,
                modifier = Modifier.padding(top = 2.dp),
            )
            Text(
                text = when {
                    state.autoBackupLastTs > 0L -> stringResource(
                        R.string.settings_auto_backup_last,
                        dateFormat.format(Date(state.autoBackupLastTs)),
                        autoBackupResultText(context, state.autoBackupLastResult),
                    )
                    state.autoBackupLastResult.isNotEmpty() -> autoBackupResultText(context, state.autoBackupLastResult)
                    else -> stringResource(R.string.settings_auto_backup_never)
                },
                color = colors.textPrimary, fontSize = 13.sp, lineHeight = 17.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.End) {
            val periodLabels = listOf(
                stringResource(R.string.settings_auto_backup_off),
                stringResource(R.string.settings_auto_backup_daily),
                stringResource(R.string.settings_auto_backup_weekly),
                stringResource(R.string.settings_auto_backup_monthly),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                periods.forEachIndexed { index, period ->
                    UnitChip(
                        label = periodLabels[index],
                        selected = period == state.autoBackupPeriod,
                        onClick = { viewModel.setAutoBackupPeriod(period) },
                    )
                }
            }
            Text(
                stringResource(R.string.settings_auto_backup_parts_label),
                color = colors.textSecondary, fontSize = 12.sp, lineHeight = 16.sp, textAlign = TextAlign.End,
                modifier = Modifier.padding(top = 8.dp),
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                BackupPart.entries.forEach { part ->
                    val label = stringResource(
                        when (part) {
                            BackupPart.TABLES -> R.string.settings_backup_chip_tables
                            BackupPart.SETTINGS -> R.string.settings_backup_chip_settings
                            BackupPart.KEYS -> R.string.settings_backup_chip_keys
                        }
                    )
                    val selected = part in state.autoBackupParts
                    UnitChip(
                        label = if (selected) "✓ $label" else label,
                        selected = selected,
                        onClick = { viewModel.toggleAutoBackupPart(part) },
                    )
                }
            }
        }
    }
}

/** Telegram bot stepper, power-off report, and log auto-send rows for Data & Services -> Telegram. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun TelegramSettingsBlocks(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    qrEntryContent: (@Composable () -> Unit)? = null,
) {
    val colors = BydTheme.colors
    val tokenFocus = remember { FocusRequester() }
    val botBringer = remember { BringIntoViewRequester() }
    SectionHeader(text = stringResource(R.string.settings_data_tile_telegram))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            TelegramBotRows(state, viewModel, tokenFocus, botBringer, qrEntryContent)
            SettingDivider()
            PowerOffReportRows(state, viewModel, tokenFocus, botBringer)
            SettingDivider()
            val connected = state.tgBackupBinding != null
            SettingToggleRow(
                title = stringResource(R.string.settings_tg_log_auto_title),
                traceId = "tg_log_auto_send",
                description = stringResource(R.string.settings_tg_log_auto_hint),
                checked = connected && state.tgLogAutoSendEnabled,
                onCheckedChange = { viewModel.setTgLogAutoSendEnabled(it) },
                enabled = connected,
            )
        }
    }
}

/**
 * «Отчёт при выключении машины»: needs the bot above, so without it the switch is grey and a link
 * takes the driver to the token field. The items show only while the report is on.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun PowerOffReportRows(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    tokenFocus: FocusRequester,
    botBringer: BringIntoViewRequester,
) {
    val colors = BydTheme.colors
    val connected = state.tgBackupBinding != null
    val scope = rememberCoroutineScope()
    SettingToggleRow(
        title = stringResource(R.string.settings_tg_report_off_title),
        traceId = "tg_report_off",
        description = stringResource(R.string.settings_tg_report_off_hint),
        checked = connected && state.tgReportOffEnabled,
        onCheckedChange = { viewModel.setTgReportOffEnabled(it) },
        enabled = connected,
    )
    if (!connected) {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable {
                    scope.launch {
                        botBringer.bringIntoView()
                        // The token field exists only on the first step; on the code step the block is enough.
                        if (state.tgBackupCode == null) tokenFocus.requestFocus()
                    }
                }
                .padding(bottom = 4.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                stringResource(R.string.settings_tg_report_off_no_bot),
                color = colors.textSecondary, fontSize = 12.5.sp, lineHeight = 17.sp,
                modifier = Modifier.padding(end = 4.dp),
            )
            Text(
                stringResource(R.string.settings_tg_report_off_connect),
                color = colors.accentBlue, fontSize = 12.5.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold,
            )
        }
    } else if (state.tgReportOffEnabled) {
        Text(
            stringResource(R.string.settings_tg_report_items_label),
            color = colors.textSecondary, fontSize = 12.sp, lineHeight = 16.sp,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(bottom = 6.dp),
        ) {
            ReportField.entries.forEach { field ->
                val label = stringResource(field.labelRes)
                val selected = field in state.tgReportOffFields
                UnitChip(
                    label = if (selected) "✓ $label" else label,
                    selected = selected,
                    onClick = { viewModel.toggleTgReportOffField(field) },
                )
            }
        }
    }
}

/** Telegram bot as a three-step stepper: token, code sent to the bot, connected (#238). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TelegramBotRows(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    tokenFocus: FocusRequester,
    botBringer: BringIntoViewRequester,
    qrEntryContent: (@Composable () -> Unit)? = null,
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val copiedToast = stringResource(R.string.settings_tg_backup_code_copied)
    val binding = state.tgBackupBinding
    val code = state.tgBackupCode
    val step = when {
        binding != null -> 3
        code != null -> 2
        else -> 1
    }
    Column(
        modifier = Modifier.fillMaxWidth().bringIntoViewRequester(botBringer).padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            stringResource(R.string.settings_tg_backup_title),
            color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium,
        )
        TelegramStepper(step)
        when {
            binding != null -> {
                Text(
                    "✓ " + stringResource(R.string.settings_tg_backup_connected_chip),
                    color = colors.accentGreen, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .background(colors.accentGreen.copy(alpha = 0.15f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
                Text(
                    stringResource(R.string.settings_tg_backup_chat_line, binding.botName, binding.chatName),
                    color = colors.textPrimary, fontSize = 14.sp,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.settings_tg_backup_connected_note),
                        color = colors.textMuted, fontSize = 12.sp, lineHeight = 16.sp,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { viewModel.disconnectTelegramBackup() },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.settings_tg_backup_disconnect), color = colors.textSecondary, fontSize = 13.sp)
                    }
                }
            }
            code != null -> {
                Text(
                    code,
                    color = colors.textPrimary, fontSize = 30.sp, fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace, letterSpacing = 6.sp,
                    modifier = Modifier
                        .background(colors.navyDark, RoundedCornerShape(10.dp))
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                )
                Text(
                    stringResource(R.string.settings_tg_backup_code_instruction, state.tgBackupBotName),
                    color = colors.textSecondary, fontSize = 13.sp, lineHeight = 18.sp,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(code))
                            Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                        },
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, colors.cardBorder),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(stringResource(R.string.settings_tg_backup_copy_code), color = colors.textPrimary, fontSize = 13.sp) }
                    TelegramCheckButton(state, viewModel)
                    TextButton(
                        onClick = { viewModel.cancelTelegramCode() },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.settings_tg_backup_back), color = colors.textSecondary, fontSize = 13.sp)
                    }
                }
            }
            else -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(modifier = Modifier.weight(1f)) {
                        SettingsTextField(
                            label = stringResource(R.string.settings_tg_backup_token_label),
                            value = state.tgBackupToken,
                            onValueChange = { viewModel.updateTgBackupToken(it) },
                            keyboardType = KeyboardType.Password,
                            secret = true,
                            modifier = Modifier.focusRequester(tokenFocus),
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    TelegramCheckButton(state, viewModel)
                }
                qrEntryContent?.invoke()
                Text(
                    stringResource(R.string.settings_tg_backup_hint),
                    color = colors.textMuted, fontSize = 12.sp, lineHeight = 16.sp,
                )
            }
        }
        // Progress and errors right under the controls, in colour: easy to miss as a grey hint.
        state.tgBackupStatus?.takeIf { step != 3 }?.let { status ->
            Text(
                status,
                color = if (state.tgBackupChecking) colors.textSecondary else colors.accentOrange,
                fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun TelegramCheckButton(state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    Button(
        onClick = { viewModel.checkTelegramBackup() },
        enabled = !state.tgBackupChecking && state.tgBackupToken.isNotBlank(),
        shape = RoundedCornerShape(8.dp),
        colors = ButtonDefaults.buttonColors(containerColor = colors.accentGreen, contentColor = colors.onAccent),
        modifier = Modifier.heightIn(min = 48.dp),
    ) { Text(stringResource(R.string.settings_tg_backup_check), fontSize = 13.sp, fontWeight = FontWeight.Medium) }
}

/** «1 Токен — 2 Код — 3 Готово»; steps before [current] show a check mark. */
@Composable
private fun TelegramStepper(current: Int) {
    val colors = BydTheme.colors
    val labels = listOf(
        stringResource(R.string.settings_tg_backup_step_token),
        stringResource(R.string.settings_tg_backup_step_code),
        stringResource(R.string.settings_tg_backup_step_done),
    )
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        labels.forEachIndexed { index, label ->
            val step = index + 1
            val active = step == current
            val done = step < current || (active && step == labels.size)
            if (index > 0) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp)
                        .height(1.dp)
                        .background(if (step <= current) colors.accentGreen else colors.cardBorder),
                )
            }
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .background(if (active || done) colors.accentGreen else colors.cardBorder, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (done) "✓" else step.toString(),
                    color = if (active || done) colors.onAccent else colors.textSecondary,
                    fontSize = 12.sp, fontWeight = FontWeight.Bold,
                )
            }
            Text(
                label,
                color = if (active) colors.textPrimary else colors.textSecondary,
                fontSize = 13.sp, fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

/**
 * «Что сохранить» / «Что восстановить» (#238): a checkbox per part, [available] parts only; at least
 * one must stay checked. Scrolls, so the buttons stay reachable at the largest text size.
 * [busy] = a restore runs, the confirm button stays disabled.
 */
@Composable
private fun BackupPartsDialog(
    title: String,
    initial: Set<BackupPart>,
    available: Set<BackupPart>,
    confirmLabel: String,
    confirmColor: Color,
    warning: String?,
    busy: Boolean,
    onConfirm: (Set<BackupPart>) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
    var selected by remember { mutableStateOf(initial intersect available) }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurfaceElevated,
        title = { Text(title, color = colors.textPrimary) },
        text = {
            Box(modifier = Modifier.heightIn(max = 400.dp)) {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    BackupPart.entries.forEach { part ->
                        val enabled = part in available
                        val (titleRes, descRes) = when (part) {
                            BackupPart.TABLES -> R.string.settings_backup_part_tables to R.string.settings_backup_part_tables_desc
                            BackupPart.SETTINGS -> R.string.settings_backup_part_settings to R.string.settings_backup_part_settings_desc
                            BackupPart.KEYS -> R.string.settings_backup_part_keys to R.string.settings_backup_part_keys_desc
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(enabled = enabled) {
                                    selected = if (part in selected) selected - part else selected + part
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = part in selected,
                                onCheckedChange = null,
                                enabled = enabled,
                                colors = CheckboxDefaults.colors(
                                    checkedColor = colors.accentGreen,
                                    uncheckedColor = colors.cardBorder,
                                    checkmarkColor = colors.onAccent,
                                ),
                            )
                            Column(modifier = Modifier.padding(start = 10.dp)) {
                                Text(
                                    stringResource(titleRes),
                                    color = if (enabled) colors.textPrimary else colors.textMuted,
                                    fontSize = 14.sp, fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    stringResource(if (enabled) descRes else R.string.settings_backup_part_absent),
                                    color = if (enabled) colors.textSecondary else colors.textMuted,
                                    fontSize = 12.sp, lineHeight = 16.sp,
                                )
                            }
                        }
                    }
                    if (warning != null) {
                        Text(
                            warning,
                            color = colors.accentOrange, fontSize = 13.sp, lineHeight = 18.sp,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            val canConfirm = selected.isNotEmpty() && !busy
            TextButton(
                onClick = { onConfirm(selected) },
                enabled = canConfirm,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(confirmLabel, color = if (canConfirm) confirmColor else colors.textMuted)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_config_restore_confirm_cancel), color = colors.textSecondary)
            }
        },
    )
}

/** «Сохранено»: file name and size, the Telegram outcome, «Поделиться» and «Закрыть». */
@Composable
private fun SavedBackupDialog(saved: SavedBackup, withKeys: Boolean, onShare: () -> Unit, onDismiss: () -> Unit) {
    val colors = BydTheme.colors
    val locale = LocalConfiguration.current.locales[0]
    val sizeMb = remember(saved.file, locale) {
        String.format(locale, "%.1f", saved.file.length() / (1024.0 * 1024.0))
    }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurfaceElevated,
        title = { Text(stringResource(R.string.settings_config_saved_title), color = colors.textPrimary) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.settings_config_saved_file, saved.file.name, sizeMb), color = colors.textPrimary)
                if (saved.telegramStatus != null) {
                    Text(saved.telegramStatus, color = colors.textPrimary, fontSize = 14.sp)
                }
                if (withKeys) {
                    Text(stringResource(R.string.settings_backup_share_hint), color = colors.textSecondary, fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_backup_close), color = colors.accentGreen)
            }
        },
        dismissButton = {
            TextButton(onClick = onShare, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_backup_share), color = colors.textSecondary)
            }
        },
    )
}

/**
 * Full app restart, the ProcessPhoenix recipe: commit a launcher-task start to the system
 * first, then drop this process — Android recreates the app in a fresh process, where the
 * emulator gate and every other start-time binding are evaluated from scratch.
 */
private fun restartApp(context: Context) {
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
    if (launch != null) {
        context.startActivity(
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
    }
    android.os.Process.killProcess(android.os.Process.myPid())
    kotlin.system.exitProcess(0)
}
/** Status line under the ADB restore toggle; null while the feature is off. */
@Composable
internal fun adbRestoreStatusText(state: AdbRestoreState): String? = when (state) {
    AdbRestoreState.Disabled -> null
    AdbRestoreState.Unsupported -> stringResource(R.string.settings_adb_restore_status_unsupported)
    AdbRestoreState.NotNeeded -> stringResource(R.string.settings_adb_restore_status_not_needed)
    AdbRestoreState.NeedsActivation -> stringResource(R.string.settings_adb_restore_status_needs_activation)
    AdbRestoreState.WaitingWifi -> stringResource(R.string.settings_adb_restore_status_waiting_wifi)
    AdbRestoreState.NeedsDialog -> stringResource(R.string.settings_adb_restore_status_needs_dialog)
    AdbRestoreState.AuthRejected -> stringResource(R.string.settings_adb_restore_status_auth_rejected)
    AdbRestoreState.Connecting -> stringResource(R.string.settings_adb_restore_status_connecting)
    is AdbRestoreState.Restored -> stringResource(
        R.string.settings_adb_restore_status_restored,
        android.text.format.DateFormat.getTimeFormat(LocalContext.current)
            .format(Date(state.atMs)),
    )
    is AdbRestoreState.Failed -> stringResource(R.string.settings_adb_restore_status_failed, state.reason)
}

@Composable
internal fun cloudOverWifiStatusText(state: CloudOverWifiState): String? = when (state) {
    CloudOverWifiState.Disabled -> null
    CloudOverWifiState.NoAdb -> stringResource(R.string.settings_cloud_wifi_status_no_adb)
    CloudOverWifiState.OwnCellular -> stringResource(R.string.settings_cloud_wifi_status_own_cellular)
    CloudOverWifiState.WaitingInternet -> stringResource(R.string.settings_cloud_wifi_status_waiting)
    CloudOverWifiState.ProfileRejected -> stringResource(R.string.settings_cloud_wifi_status_rejected)
    CloudOverWifiState.CloudSilent -> stringResource(R.string.settings_cloud_wifi_status_silent)
    CloudOverWifiState.ServerRefused -> stringResource(R.string.settings_cloud_wifi_status_refused)
    CloudOverWifiState.Connected -> stringResource(R.string.settings_cloud_wifi_status_connected)
    CloudOverWifiState.ReturnPending -> stringResource(R.string.settings_cloud_wifi_status_return_pending)
    CloudOverWifiState.Unavailable -> stringResource(R.string.settings_cloud_wifi_status_unavailable)
}

/**
 * Whether the cloud switch can be pressed. Locked off without ADB; once on, switching off stays
 * possible so the return of the car's settings can wait for ADB to come back. On a firmware
 * without a data profile (#330) it can only go off.
 */
internal fun cloudOverWifiSwitchEnabled(state: CloudOverWifiState, enabled: Boolean, adbReady: Boolean): Boolean =
    if (state == CloudOverWifiState.Unavailable) enabled else enabled || adbReady
