package com.bydmate.app.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.bydmate.app.R
import com.bydmate.app.agent.CheckStatus
import com.bydmate.app.agent.LlmAgentBackend
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.keypage.KeySlot
import com.bydmate.app.ui.setup.KeyEntryPanel
import com.bydmate.app.ui.setup.KeyEntryViewModel
import com.bydmate.app.ui.setup.SetupGhostButton
import com.bydmate.app.ui.setup.SetupSecondaryButton
import com.bydmate.app.ui.setup.maskApiKey
import com.bydmate.app.ui.theme.BydTheme
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos

private enum class ConnectionPanel { NONE, OPENROUTER_KEY, GOOGLE_KEY, CUSTOM_FORM, EXA_KEY }

@Composable
internal fun AssistantConnectionPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    keyEntryVm: KeyEntryViewModel = hiltViewModel(),
) {
    val colors = BydTheme.colors
    var openPanel by remember { mutableStateOf(ConnectionPanel.NONE) }
    var promoteOnStore by remember { mutableStateOf<String?>(null) }

    fun togglePanel(target: ConnectionPanel) {
        val next = if (openPanel == target) ConnectionPanel.NONE else target
        Trace.event(TraceArea.USER, "settings_conn_panel", "panel" to target.name, "open" to (next != ConnectionPanel.NONE))
        openPanel = next
        if (next == ConnectionPanel.NONE) promoteOnStore = null
    }

    fun openPanelForCardTap(connId: String, target: ConnectionPanel) {
        promoteOnStore = connId
        if (openPanel != target) {
            Trace.event(TraceArea.USER, "settings_conn_panel", "panel" to target.name, "open" to true)
            openPanel = target
        }
    }

    LaunchedEffect(state.customConfigured, promoteOnStore) {
        if (state.customConfigured && promoteOnStore == LlmConnectionResolver.ID_CUSTOM) {
            Trace.event(TraceArea.USER, "settings_conn_primary", "id" to LlmConnectionResolver.ID_CUSTOM)
            viewModel.selectPrimaryConn(LlmConnectionResolver.ID_CUSTOM)
            promoteOnStore = null
        }
    }

    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.setup_step_connection))

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingToggleRow(
                title = stringResource(R.string.setup_mode_smart_title),
                traceId = "agent_enable",
                description = stringResource(
                    if (state.agentLocked) R.string.settings_agent_locked_desc
                    else R.string.agent_enable_desc,
                ),
                checked = state.agentEnabled || state.agentLocked,
                onCheckedChange = { viewModel.setAgentEnabled(it) },
                enabled = !state.agentLocked,
            )
        }
    }

    ConnectionSlotCards(
        state = state,
        onSelectPrimary = { id ->
            Trace.event(TraceArea.USER, "settings_conn_primary", "id" to id)
            viewModel.selectPrimaryConn(id)
        },
        onTapUnconfiguredCard = ::openPanelForCardTap,
        onOpenPanel = ::togglePanel,
        onTest = { id ->
            Trace.event(TraceArea.USER, "settings_conn_test", "id" to id)
            viewModel.testConnection(id)
        },
        onDeleteKey = { id ->
            Trace.event(TraceArea.USER, "settings_conn_delete_key", "slot" to id)
            val panelForSlot = when (id) {
                LlmConnectionResolver.ID_OPENROUTER -> ConnectionPanel.OPENROUTER_KEY
                LlmConnectionResolver.ID_GOOGLE -> ConnectionPanel.GOOGLE_KEY
                else -> null
            }
            if (openPanel == panelForSlot) {
                openPanel = ConnectionPanel.NONE
                promoteOnStore = null
            }
            viewModel.deleteConnKey(id)
        },
    )

    when (openPanel) {
        ConnectionPanel.OPENROUTER_KEY -> ExpandableKeyPanelCard(
            title = stringResource(R.string.setup_key_q_openrouter),
            slot = KeySlot.OPENROUTER,
            keyEntryVm = keyEntryVm,
            savedKey = state.openRouterApiKey,
            isConfigured = state.openRouterConfigured,
            savedModelLabel = state.openRouterModelName.ifBlank { state.openRouterModel },
            connTestRunning = state.connTestRunning == LlmConnectionResolver.ID_OPENROUTER,
            connTestResult = state.connTestResults[LlmConnectionResolver.ID_OPENROUTER],
            onTestSaved = {
                Trace.event(TraceArea.USER, "settings_conn_test", "id" to LlmConnectionResolver.ID_OPENROUTER)
                viewModel.testConnection(LlmConnectionResolver.ID_OPENROUTER)
            },
            onStored = {
                if (promoteOnStore == LlmConnectionResolver.ID_OPENROUTER || !state.openRouterConfigured) {
                    promoteOnStore = null
                    viewModel.reloadConnectionsAndSelectPrimary(LlmConnectionResolver.ID_OPENROUTER)
                } else {
                    viewModel.reloadConnections()
                }
            },
            onClose = {
                openPanel = ConnectionPanel.NONE
                promoteOnStore = null
            },
        )
        ConnectionPanel.GOOGLE_KEY -> ExpandableKeyPanelCard(
            title = stringResource(R.string.setup_key_q_google),
            slot = KeySlot.GOOGLE,
            keyEntryVm = keyEntryVm,
            savedKey = state.googleApiKey,
            isConfigured = state.googleConfigured,
            savedModelLabel = state.googleModel.ifBlank { LlmConnectionResolver.DEFAULT_GOOGLE_MODEL },
            connTestRunning = state.connTestRunning == LlmConnectionResolver.ID_GOOGLE,
            connTestResult = state.connTestResults[LlmConnectionResolver.ID_GOOGLE],
            onTestSaved = {
                Trace.event(TraceArea.USER, "settings_conn_test", "id" to LlmConnectionResolver.ID_GOOGLE)
                viewModel.testConnection(LlmConnectionResolver.ID_GOOGLE)
            },
            onStored = {
                if (promoteOnStore == LlmConnectionResolver.ID_GOOGLE || !state.googleConfigured) {
                    promoteOnStore = null
                    viewModel.reloadConnectionsAndSelectPrimary(LlmConnectionResolver.ID_GOOGLE)
                } else {
                    viewModel.reloadConnections()
                }
            },
            onClose = {
                openPanel = ConnectionPanel.NONE
                promoteOnStore = null
            },
        )
        ConnectionPanel.CUSTOM_FORM -> CustomConnectionFormCard(
            state = state,
            viewModel = viewModel,
            onClose = {
                openPanel = ConnectionPanel.NONE
                promoteOnStore = null
            },
        )
        ConnectionPanel.NONE, ConnectionPanel.EXA_KEY -> Unit
    }

    SectionHeader(text = stringResource(R.string.settings_conn_model_section))
    ModelSelectionCard(state = state, viewModel = viewModel)

    SectionHeader(text = stringResource(R.string.settings_search_status_title))
    SearchStatusCard(state = state)
    ExaKeyCard(
        state = state,
        panelOpen = openPanel == ConnectionPanel.EXA_KEY,
        keyEntryVm = keyEntryVm,
        onTogglePanel = { togglePanel(ConnectionPanel.EXA_KEY) },
        onDeleteKey = {
            Trace.event(TraceArea.USER, "settings_conn_delete_key", "slot" to KeySlot.EXA.name)
            if (openPanel == ConnectionPanel.EXA_KEY) openPanel = ConnectionPanel.NONE
            viewModel.saveExaApiKey("")
        },
        onStored = { viewModel.reloadConnections() },
        onClosePanel = { openPanel = ConnectionPanel.NONE },
    )

    if (state.showModelPicker) {
        ModelPickerDialog(
            models = state.availableModels,
            loading = state.modelsLoading,
            selectedId = state.openRouterModel,
            onSelect = { viewModel.selectModel(it) },
            onDismiss = { viewModel.hideModelPicker() },
        )
    }

    if (state.showCustomModelPicker) {
        CustomModelPickerDialog(
            models = state.customModelList,
            loading = state.customModelsLoading,
            selectedId = state.customModel,
            onSelect = { id ->
                viewModel.saveCustomModel(id)
                viewModel.hideCustomModelPickerDialog()
            },
            onDismiss = { viewModel.hideCustomModelPickerDialog() },
        )
    }
}

@Composable
private fun ConnectionSlotCards(
    state: SettingsUiState,
    onSelectPrimary: (String) -> Unit,
    onTapUnconfiguredCard: (String, ConnectionPanel) -> Unit,
    onOpenPanel: (ConnectionPanel) -> Unit,
    onTest: (String) -> Unit,
    onDeleteKey: (String) -> Unit,
) {
    val colors = BydTheme.colors
    val primaryId = state.primaryConn.ifBlank { LlmConnectionResolver.ID_OPENROUTER }
    val wrap = LocalDensity.current.fontScale >= 1.25f

    val openRouterCard: @Composable (Modifier) -> Unit = { mod ->
        val hasKey = state.openRouterApiKey.isNotBlank()
        val (checkText, checkColor) = connCheckSummary(state.connChecks[LlmConnectionResolver.ID_OPENROUTER])
        val statusText = if (hasKey) {
            "${maskApiKey(state.openRouterApiKey)} · $checkText"
        } else {
            stringResource(R.string.settings_conn_key_not_set)
        }
        ConnectionSlotCard(
            title = "OpenRouter",
            statusText = statusText,
            statusColor = if (hasKey) checkColor else colors.textMuted,
            warningText = null,
            testResult = state.connTestResults[LlmConnectionResolver.ID_OPENROUTER],
            selected = primaryId == LlmConnectionResolver.ID_OPENROUTER,
            onSelect = {
                if (state.openRouterConfigured) {
                    onSelectPrimary(LlmConnectionResolver.ID_OPENROUTER)
                } else {
                    onTapUnconfiguredCard(LlmConnectionResolver.ID_OPENROUTER, ConnectionPanel.OPENROUTER_KEY)
                }
            },
            primaryButtonLabel = stringResource(
                if (hasKey) R.string.settings_conn_from_phone else R.string.settings_conn_enter_key,
            ),
            primaryButtonIcon = Icons.Outlined.QrCode2,
            onPrimaryAction = { onOpenPanel(ConnectionPanel.OPENROUTER_KEY) },
            showCheckButton = state.openRouterConfigured,
            checking = state.connTestRunning == LlmConnectionResolver.ID_OPENROUTER,
            checkEnabled = state.connTestRunning == null,
            onCheck = { onTest(LlmConnectionResolver.ID_OPENROUTER) },
            onDeleteKey = if (hasKey) {
                { onDeleteKey(LlmConnectionResolver.ID_OPENROUTER) }
            } else null,
            modifier = mod,
        )
    }

    val googleCard: @Composable (Modifier) -> Unit = { mod ->
        val hasKey = state.googleApiKey.isNotBlank()
        val (checkText, checkColor) = connCheckSummary(state.connChecks[LlmConnectionResolver.ID_GOOGLE])
        val statusText = if (hasKey) {
            "${maskApiKey(state.googleApiKey)} · $checkText"
        } else {
            stringResource(R.string.settings_conn_key_not_set)
        }
        ConnectionSlotCard(
            title = stringResource(R.string.setup_conn_google_title),
            statusText = statusText,
            statusColor = if (hasKey) checkColor else colors.textMuted,
            warningText = stringResource(R.string.setup_conn_google_warn),
            testResult = state.connTestResults[LlmConnectionResolver.ID_GOOGLE],
            selected = primaryId == LlmConnectionResolver.ID_GOOGLE,
            onSelect = {
                if (state.googleConfigured) {
                    onSelectPrimary(LlmConnectionResolver.ID_GOOGLE)
                } else {
                    onTapUnconfiguredCard(LlmConnectionResolver.ID_GOOGLE, ConnectionPanel.GOOGLE_KEY)
                }
            },
            primaryButtonLabel = stringResource(
                if (hasKey) R.string.settings_conn_from_phone else R.string.settings_conn_enter_key,
            ),
            primaryButtonIcon = Icons.Outlined.QrCode2,
            onPrimaryAction = { onOpenPanel(ConnectionPanel.GOOGLE_KEY) },
            showCheckButton = state.googleConfigured,
            checking = state.connTestRunning == LlmConnectionResolver.ID_GOOGLE,
            checkEnabled = state.connTestRunning == null,
            onCheck = { onTest(LlmConnectionResolver.ID_GOOGLE) },
            onDeleteKey = if (hasKey) {
                { onDeleteKey(LlmConnectionResolver.ID_GOOGLE) }
            } else null,
            modifier = mod,
        )
    }

    val customCard: @Composable (Modifier) -> Unit = { mod ->
        val configured = state.customConfigured
        val (checkText, checkColor) = connCheckSummary(state.connChecks[LlmConnectionResolver.ID_CUSTOM])
        val statusText = if (configured) {
            "${maskApiKey(state.customApiKey)} · $checkText"
        } else {
            stringResource(R.string.settings_conn_custom_empty)
        }
        ConnectionSlotCard(
            title = state.customName.ifBlank { stringResource(R.string.settings_conn_custom_title) },
            statusText = statusText,
            statusColor = if (configured) checkColor else colors.textMuted,
            warningText = null,
            testResult = state.connTestResults[LlmConnectionResolver.ID_CUSTOM],
            selected = primaryId == LlmConnectionResolver.ID_CUSTOM,
            onSelect = {
                if (configured) {
                    onSelectPrimary(LlmConnectionResolver.ID_CUSTOM)
                } else {
                    onTapUnconfiguredCard(LlmConnectionResolver.ID_CUSTOM, ConnectionPanel.CUSTOM_FORM)
                }
            },
            primaryButtonLabel = stringResource(R.string.settings_conn_configure),
            primaryButtonIcon = null,
            onPrimaryAction = { onOpenPanel(ConnectionPanel.CUSTOM_FORM) },
            showCheckButton = configured,
            checking = state.connTestRunning == LlmConnectionResolver.ID_CUSTOM,
            checkEnabled = state.connTestRunning == null,
            onCheck = { onTest(LlmConnectionResolver.ID_CUSTOM) },
            onDeleteKey = null,
            modifier = mod,
        )
    }

    if (!wrap) {
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            openRouterCard(Modifier.weight(1f).fillMaxHeight())
            googleCard(Modifier.weight(1f).fillMaxHeight())
            customCard(Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            openRouterCard(Modifier.fillMaxWidth())
            googleCard(Modifier.fillMaxWidth())
            customCard(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun connCheckSummary(status: CheckStatus?): Pair<String, Color> {
    val colors = BydTheme.colors
    val locale = activeLocale()
    return when (val line = KeyCheckLine.of(status ?: CheckStatus.Unchecked, locale = locale)) {
        is KeyCheckLine.Today -> stringResource(R.string.settings_conn_status_ok_today, line.time) to colors.accentGreen
        is KeyCheckLine.OnDate -> stringResource(R.string.settings_conn_status_ok_date, line.date) to colors.accentGreen
        KeyCheckLine.Failed -> stringResource(R.string.settings_conn_status_failed) to colors.socYellow
        KeyCheckLine.Unchecked -> stringResource(R.string.settings_conn_status_unchecked) to colors.textSecondary
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConnectionSlotCard(
    title: String,
    statusText: String,
    statusColor: Color,
    warningText: String?,
    testResult: String?,
    selected: Boolean,
    onSelect: () -> Unit,
    primaryButtonLabel: String,
    primaryButtonIcon: androidx.compose.ui.graphics.vector.ImageVector?,
    onPrimaryAction: () -> Unit,
    showCheckButton: Boolean,
    checking: Boolean,
    checkEnabled: Boolean,
    onCheck: () -> Unit,
    onDeleteKey: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val borderColor = if (selected) colors.accentGreen else colors.cardBorder
    val bgColor = if (selected) colors.accentGreen.copy(alpha = 0.07f) else colors.navyMid
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = bgColor,
        border = BorderStroke(1.5.dp, borderColor),
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onSelect),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .border(
                            width = if (selected) 6.dp else 2.dp,
                            color = if (selected) colors.accentGreen else colors.textMuted,
                            shape = CircleShape,
                        ),
                )
                Text(
                    text = title,
                    color = colors.textPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                text = statusText,
                color = statusColor,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
            if (!warningText.isNullOrBlank()) {
                Text(
                    text = warningText,
                    color = colors.socYellow,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
            if (!testResult.isNullOrBlank()) {
                Text(
                    text = testResult,
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
            Spacer(modifier = Modifier.weight(1f, fill = true))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SetupSecondaryButton(
                    text = primaryButtonLabel,
                    icon = primaryButtonIcon,
                    onClick = onPrimaryAction,
                )
                if (showCheckButton) {
                    SetupGhostButton(
                        text = stringResource(
                            if (checking) R.string.settings_conn_checking else R.string.settings_conn_check,
                        ),
                        enabled = checkEnabled,
                        onClick = onCheck,
                    )
                }
                if (onDeleteKey != null) {
                    SetupGhostButton(
                        text = stringResource(R.string.settings_conn_delete_key),
                        onClick = onDeleteKey,
                    )
                }
            }
        }
    }
}

/**
 * Scrolls a panel into view right after it opens: with the connection cards stacked at large
 * text, a panel opened below them would otherwise appear off screen and the tap would look dead.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.revealWhenOpened(): Modifier {
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(requester) {
        withFrameNanos { } // let the panel get its first layout before asking to show it
        requester.bringIntoView()
    }
    return bringIntoViewRequester(requester)
}

@Composable
internal fun ExpandableKeyPanelCard(
    title: String,
    slot: KeySlot,
    keyEntryVm: KeyEntryViewModel,
    savedKey: String,
    isConfigured: Boolean,
    savedModelLabel: String?,
    onStored: () -> Unit,
    onClose: () -> Unit,
    connTestRunning: Boolean = false,
    connTestResult: String? = null,
    onTestSaved: (() -> Unit)? = null,
) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.cardSurfaceElevated,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = Modifier.fillMaxWidth().revealWhenOpened(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    color = colors.textPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.setup_close_cd),
                        tint = colors.textSecondary,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            KeyEntryPanel(
                slot = slot,
                keyEntryVm = keyEntryVm,
                savedKey = savedKey,
                isConfigured = isConfigured,
                savedModelLabel = savedModelLabel,
                connTestRunning = connTestRunning,
                connTestResult = connTestResult,
                onTestSaved = onTestSaved,
                onStored = onStored,
            )
        }
    }
}

@Composable
private fun CustomConnectionFormCard(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onClose: () -> Unit,
) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.cardSurfaceElevated,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = Modifier.fillMaxWidth().revealWhenOpened(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.settings_conn_custom_title),
                    color = colors.textPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.setup_close_cd),
                        tint = colors.textSecondary,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            var presetHint by remember { mutableStateOf<Int?>(null) }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                CUSTOM_PRESETS.forEach { preset ->
                    UnitChip(
                        label = preset.name,
                        selected = state.customPreset == preset.name,
                        onClick = {
                            viewModel.applyCustomPreset(preset.name, preset.baseUrl, preset.model)
                            presetHint = preset.hintRes
                        },
                    )
                }
            }
            SettingHint(stringResource(presetHint ?: R.string.settings_custom_hint))
            SettingsTextField(
                label = stringResource(R.string.settings_conn_name_label),
                value = state.customName,
                onValueChange = { viewModel.saveCustomName(it) },
                keyboardType = KeyboardType.Text,
            )
            SettingsTextField(
                label = stringResource(R.string.settings_conn_base_url_label),
                value = state.customBaseUrl,
                onValueChange = { viewModel.saveCustomBaseUrl(it) },
                keyboardType = KeyboardType.Uri,
            )
            SettingsTextField(
                label = stringResource(R.string.settings_conn_api_key_label),
                value = state.customApiKey,
                onValueChange = { viewModel.saveCustomApiKey(it) },
                keyboardType = KeyboardType.Password,
                secret = true,
            )
            SettingsTextField(
                label = stringResource(R.string.settings_conn_model_label),
                value = state.customModel,
                onValueChange = { viewModel.saveCustomModel(it) },
                keyboardType = KeyboardType.Text,
            )
            SettingActionRow(
                title = stringResource(R.string.settings_custom_list_models),
                buttonLabel = stringResource(R.string.settings_custom_list_models),
                onClick = { viewModel.loadCustomModels() },
                enabled = state.customBaseUrl.isNotBlank() && state.customApiKey.isNotBlank(),
            )
            state.customModelsError?.let {
                Text(it, color = colors.socRed, fontSize = 12.sp, lineHeight = 16.sp)
            }
            SettingsTextField(
                label = stringResource(R.string.settings_custom_extra_headers_label),
                value = state.customExtraHeaders,
                onValueChange = { viewModel.saveCustomExtraHeaders(it) },
                keyboardType = KeyboardType.Text,
                singleLine = false,
            )
            SettingHint(stringResource(R.string.settings_custom_extra_headers_hint))
            SettingsTextField(
                label = stringResource(R.string.settings_custom_extra_json_label),
                value = state.customExtraJson,
                onValueChange = { viewModel.saveCustomExtraJson(it) },
                keyboardType = KeyboardType.Text,
                singleLine = false,
            )
            SettingHint(stringResource(R.string.settings_custom_extra_json_hint))
            if (state.customExtraJson.isNotBlank() &&
                LlmAgentBackend.parseExtraJson(state.customExtraJson) == null
            ) {
                Text(
                    stringResource(R.string.settings_custom_extra_json_invalid),
                    color = colors.socRed,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExaKeyCard(
    state: SettingsUiState,
    panelOpen: Boolean,
    keyEntryVm: KeyEntryViewModel,
    onTogglePanel: () -> Unit,
    onDeleteKey: () -> Unit,
    onStored: () -> Unit,
    onClosePanel: () -> Unit,
) {
    val colors = BydTheme.colors
    val hasKey = state.exaApiKey.isNotBlank()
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
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.settings_exa_section_header),
                        color = colors.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = if (hasKey) maskApiKey(state.exaApiKey)
                        else stringResource(R.string.settings_exa_search_hint),
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SetupSecondaryButton(
                        text = stringResource(
                            if (hasKey) R.string.settings_conn_from_phone else R.string.settings_conn_enter_key,
                        ),
                        icon = Icons.Outlined.QrCode2,
                        onClick = onTogglePanel,
                    )
                    if (hasKey) {
                        SetupGhostButton(
                            text = stringResource(R.string.settings_conn_delete_key),
                            onClick = onDeleteKey,
                        )
                    }
                }
            }
            if (panelOpen) {
                ExpandableKeyPanelCard(
                    title = stringResource(R.string.agent_exa_api_key_label),
                    slot = KeySlot.EXA,
                    keyEntryVm = keyEntryVm,
                    savedKey = state.exaApiKey,
                    isConfigured = hasKey,
                    savedModelLabel = null,
                    onStored = onStored,
                    onClose = onClosePanel,
                )
            }
        }
    }
}
