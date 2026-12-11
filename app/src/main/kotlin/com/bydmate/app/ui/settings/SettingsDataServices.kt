package com.bydmate.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Webhook
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.bydmate.app.R
import com.bydmate.app.data.backup.AutoBackupPeriod
import com.bydmate.app.keypage.KeySlot
import com.bydmate.app.ui.components.BydSecondaryButton
import com.bydmate.app.ui.components.SectionBackRow
import com.bydmate.app.ui.components.SummaryTile
import com.bydmate.app.ui.setup.KeyEntryPanel
import com.bydmate.app.ui.setup.KeyEntryViewModel
import com.bydmate.app.ui.theme.BydTheme

/**
 * Settings -> Data & Services:
 * 4 [SummaryTile]s -> Telegram, ABRP, Webhook, and Backups & Presets subpages,
 * with inline phone QR token/URL intake ([KeyEntryPanel]) for Telegram, ABRP, and Webhook.
 */
@Composable
internal fun DataServicesSection(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    activeSubpage: String?,
    onSelectSubpage: (String?) -> Unit,
    keyEntryVm: KeyEntryViewModel = hiltViewModel(),
) {
    BackHandler(enabled = activeSubpage != null) {
        onSelectSubpage(null)
    }

    if (activeSubpage != null) {
        SectionBackRow(
            parentTitle = stringResource(R.string.settings_section_data_services_title),
            onBack = { onSelectSubpage(null) },
        )
        when (activeSubpage) {
            SettingsSearchIndex.SUBPAGE_TELEGRAM -> TelegramSubpage(
                state = state,
                viewModel = viewModel,
                keyEntryVm = keyEntryVm,
            )
            SettingsSearchIndex.SUBPAGE_ABRP -> AbrpSubpage(
                state = state,
                viewModel = viewModel,
                keyEntryVm = keyEntryVm,
            )
            SettingsSearchIndex.SUBPAGE_WEBHOOK -> WebhookSubpage(
                state = state,
                viewModel = viewModel,
                keyEntryVm = keyEntryVm,
            )
            SettingsSearchIndex.SUBPAGE_BACKUP -> BackupAndPresetsSubpage(
                state = state,
                viewModel = viewModel,
            )
            else -> DataServicesOverview(state = state, onSelectSubpage = onSelectSubpage)
        }
    } else {
        DataServicesOverview(state = state, onSelectSubpage = onSelectSubpage)
    }
}

@Composable
private fun DataServicesOverview(
    state: SettingsUiState,
    onSelectSubpage: (String?) -> Unit,
) {
    val onLabel = stringResource(R.string.settings_display_state_on)
    val offLabel = stringResource(R.string.settings_display_state_off)
    val openLabel = stringResource(R.string.settings_tile_open)

    val tgConnected = state.tgBackupBinding != null
    val tgValue = state.tgBackupBinding?.let { "@${it.botName}" }
        ?: stringResource(R.string.settings_data_not_connected)
    val tgSecondLine = if (tgConnected && state.tgReportOffEnabled) {
        stringResource(R.string.settings_tg_report_off_title)
    } else {
        null
    }

    val abrpSecondLine = stringResource(
        if (state.abrpUserToken.isNotBlank()) R.string.settings_data_token_set
        else R.string.settings_data_token_empty,
    )
    val webhookSecondLine = stringResource(
        if (state.webhookUrl.isNotBlank()) R.string.settings_data_url_set
        else R.string.settings_data_url_empty,
    )
    val backupPeriodLabel = when (state.autoBackupPeriod) {
        AutoBackupPeriod.OFF -> stringResource(R.string.settings_auto_backup_off)
        AutoBackupPeriod.DAILY -> stringResource(R.string.settings_auto_backup_daily)
        AutoBackupPeriod.WEEKLY -> stringResource(R.string.settings_auto_backup_weekly)
        AutoBackupPeriod.MONTHLY -> stringResource(R.string.settings_auto_backup_monthly)
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SummaryTile(
                label = stringResource(R.string.settings_data_tile_telegram),
                value = tgValue,
                secondLine = tgSecondLine,
                actionLabel = openLabel,
                icon = Icons.AutoMirrored.Outlined.Send,
                accentValue = tgConnected,
                onClick = { onSelectSubpage(SettingsSearchIndex.SUBPAGE_TELEGRAM) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            SummaryTile(
                label = stringResource(R.string.settings_data_tile_abrp),
                value = if (state.abrpTelemetryEnabled) onLabel else offLabel,
                secondLine = abrpSecondLine,
                actionLabel = openLabel,
                icon = Icons.Outlined.Route,
                accentValue = state.abrpTelemetryEnabled,
                onClick = { onSelectSubpage(SettingsSearchIndex.SUBPAGE_ABRP) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SummaryTile(
                label = stringResource(R.string.settings_data_tile_webhook),
                value = if (state.webhookEnabled) onLabel else offLabel,
                secondLine = webhookSecondLine,
                actionLabel = openLabel,
                icon = Icons.Outlined.Webhook,
                accentValue = state.webhookEnabled,
                onClick = { onSelectSubpage(SettingsSearchIndex.SUBPAGE_WEBHOOK) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            SummaryTile(
                label = stringResource(R.string.settings_data_tile_backup),
                value = backupPeriodLabel,
                secondLine = stringResource(R.string.settings_preset_header),
                actionLabel = openLabel,
                icon = Icons.Outlined.Backup,
                accentValue = state.autoBackupPeriod != AutoBackupPeriod.OFF,
                onClick = { onSelectSubpage(SettingsSearchIndex.SUBPAGE_BACKUP) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun TelegramSubpage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    keyEntryVm: KeyEntryViewModel,
) {
    TelegramSettingsBlocks(
        state = state,
        viewModel = viewModel,
        qrEntryContent = {
            QrSlotToggleBlock(
                slot = KeySlot.TELEGRAM_BOT,
                keyEntryVm = keyEntryVm,
                savedKey = state.tgBackupToken,
                isConfigured = state.tgBackupToken.isNotBlank(),
                onStored = { viewModel.reloadIntegrationTokens() },
            )
        },
    )
}

@Composable
private fun AbrpSubpage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    keyEntryVm: KeyEntryViewModel,
) {
    AbrpSettingsBlock(
        state = state,
        viewModel = viewModel,
        qrEntryContent = {
            QrSlotToggleBlock(
                slot = KeySlot.ABRP_TOKEN,
                keyEntryVm = keyEntryVm,
                savedKey = state.abrpUserToken,
                isConfigured = state.abrpUserToken.isNotBlank(),
                onStored = { viewModel.reloadIntegrationTokens() },
            )
        },
    )
}

@Composable
private fun WebhookSubpage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    keyEntryVm: KeyEntryViewModel,
) {
    WebhookSettingsBlock(
        state = state,
        viewModel = viewModel,
        qrEntryContent = {
            QrSlotToggleBlock(
                slot = KeySlot.WEBHOOK_URL,
                keyEntryVm = keyEntryVm,
                savedKey = state.webhookUrl,
                isConfigured = state.webhookUrl.isNotBlank(),
                onStored = { viewModel.reloadIntegrationTokens() },
            )
        },
    )
}

@Composable
private fun QrSlotToggleBlock(
    slot: KeySlot,
    keyEntryVm: KeyEntryViewModel,
    savedKey: String,
    isConfigured: Boolean,
    onStored: () -> Unit,
) {
    val colors = BydTheme.colors
    var expanded by remember(slot) { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BydSecondaryButton(
            text = stringResource(
                if (expanded) R.string.settings_data_qr_hide else R.string.settings_data_qr_toggle,
            ),
            icon = Icons.Outlined.QrCode2,
            onClick = { expanded = !expanded },
        )
        if (expanded) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = colors.cardSurface,
                border = BorderStroke(1.dp, colors.cardBorder),
                modifier = Modifier.fillMaxWidth(),
            ) {
                KeyEntryPanel(
                    slot = slot,
                    keyEntryVm = keyEntryVm,
                    savedKey = savedKey,
                    isConfigured = isConfigured,
                    savedModelLabel = null,
                    onStored = onStored,
                    showManualFallback = false,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }
    }
}
