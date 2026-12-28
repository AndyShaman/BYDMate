package com.bydmate.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.RadioButtonChecked
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.bydmate.app.R
import com.bydmate.app.cluster.DEFAULT_VOICE_KEYCODE
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.keypage.KeySlot
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.setup.ButtonLearnPanel
import com.bydmate.app.ui.setup.KeyEntryViewModel
import com.bydmate.app.ui.setup.SetupBannerTone
import com.bydmate.app.ui.setup.SetupGhostButton
import com.bydmate.app.ui.setup.SetupSecondaryButton
import com.bydmate.app.ui.setup.SetupStatusBanner
import com.bydmate.app.ui.setup.VoiceChooser
import com.bydmate.app.ui.setup.VoiceLanguageGrid
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.GigaAmModelManager
import com.bydmate.app.voice.VoiceLanguage
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun AssistantLanguagePage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onOpenConnection: () -> Unit,
) {
    val selectedLang = VoiceLanguage.fromCode(state.voiceLanguage)
    val needs = languageNeeds(
        language = selectedLang,
        openRouterKeySet = state.openRouterApiKey.isNotBlank(),
        asrReady = state.asrReady,
        vadReady = state.vadReady,
        ttsSource = state.ttsSource,
        ttsVoice = state.ttsVoice,
        ttsReady = state.ttsReadyVoices,
        agentConnConfigured = state.anyAgentConnConfigured,
        ttsEnabled = state.ttsEnabled,
    )

    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.settings_assistant_lang_page_title))

    VoiceLanguageGrid(
        selectedCode = state.voiceLanguage,
        onChoose = { code ->
            Trace.event(TraceArea.USER, "settings_voice_language", "lang" to code)
            viewModel.setVoiceLanguage(code)
        },
    )

    if (needs.isEmpty()) {
        SetupStatusBanner(
            icon = Icons.Outlined.CheckCircle,
            title = stringResource(R.string.settings_lang_ready),
            tone = SetupBannerTone.Positive,
        )
    } else {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            needs.forEach { need ->
                LanguageNeedRow(
                    need = need,
                    language = selectedLang,
                    state = state,
                    viewModel = viewModel,
                    onOpenConnection = onOpenConnection,
                )
            }
        }
    }
}

@Composable
private fun LanguageNeedRow(
    need: LanguageNeed,
    language: VoiceLanguage,
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onOpenConnection: () -> Unit,
) {
    when (need) {
        LanguageNeed.RECOGNITION_MODEL -> {
            val spec = AsrModelSpec.forLanguage(language)
            val progress = state.asrDownloadProgress[spec.id] ?: -1
            val phase = state.asrDownloadPhase[spec.id]
            val failed = spec.id in state.asrDownloadFailed
            val shortfall = state.asrSpaceShortfall[spec.id]
            val errorText = when {
                !failed -> null
                shortfall != null -> stringResource(
                    R.string.settings_asr_gigaam_no_space,
                    shortfall.requiredMb,
                    shortfall.availableMb,
                )
                else -> stringResource(R.string.settings_asr_gigaam_download_failed)
            }
            LanguageNeedCard(
                text = stringResource(R.string.settings_lang_need_recognition, spec.sizeMb),
                buttonLabel = stringResource(R.string.settings_lang_action_download),
                progress = progress.takeIf { it >= 0 },
                phase = phase,
                errorText = errorText,
                onAction = {
                    Trace.event(TraceArea.USER, "settings_lang_download_asr", "id" to spec.id)
                    viewModel.downloadAsrModel(spec)
                },
            )
        }
        LanguageNeed.SPEECH_DETECTOR -> {
            LanguageNeedCard(
                text = stringResource(R.string.settings_lang_need_vad),
                buttonLabel = stringResource(R.string.settings_lang_action_download),
                progress = state.vadDownloadProgress.takeIf { it >= 0 },
                phase = null,
                errorText = if (state.vadDownloadFailed) stringResource(R.string.setup_asr_vad_failed) else null,
                onAction = {
                    Trace.event(TraceArea.USER, "settings_lang_download_vad")
                    viewModel.downloadVad()
                },
            )
        }
        LanguageNeed.LLM_CONNECTION -> {
            LanguageNeedCard(
                text = stringResource(R.string.settings_lang_need_llm_connection),
                buttonLabel = stringResource(R.string.settings_conn_open_connection),
                progress = null,
                phase = null,
                errorText = null,
                onAction = {
                    Trace.event(TraceArea.USER, "settings_lang_open_connection")
                    onOpenConnection()
                },
            )
        }
        LanguageNeed.OPENROUTER_KEY -> {
            LanguageNeedCard(
                text = stringResource(R.string.settings_lang_need_openrouter),
                buttonLabel = stringResource(R.string.settings_conn_enter_key),
                progress = null,
                phase = null,
                errorText = null,
                onAction = {
                    Trace.event(TraceArea.USER, "settings_lang_open_connection")
                    onOpenConnection()
                },
            )
        }
        LanguageNeed.VOICE -> {
            val voiceId = state.ttsVoice
            LanguageNeedCard(
                text = stringResource(R.string.settings_lang_need_voice),
                buttonLabel = stringResource(R.string.settings_lang_action_download),
                progress = state.ttsDownloadProgress[voiceId],
                phase = null,
                errorText = if (voiceId in state.ttsDownloadFailed) {
                    stringResource(R.string.setup_voice_download_failed)
                } else {
                    null
                },
                onAction = {
                    Trace.event(TraceArea.USER, "settings_lang_download_voice", "id" to voiceId)
                    viewModel.downloadTtsVoice(voiceId)
                },
            )
        }
    }
}

@Composable
private fun LanguageNeedCard(
    text: String,
    buttonLabel: String,
    progress: Int?,
    phase: GigaAmModelManager.Phase?,
    errorText: String?,
    onAction: () -> Unit,
) {
    val colors = BydTheme.colors
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = text,
                    color = colors.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 20.sp,
                )
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { (progress / 100f).coerceIn(0f, 1f) },
                        color = colors.accentGreen,
                        trackColor = colors.cardSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                    )
                    val phaseRes = when (phase) {
                        GigaAmModelManager.Phase.UNPACK -> R.string.settings_voice_model_unpacking
                        else -> R.string.settings_voice_model_downloading
                    }
                    Text(
                        text = stringResource(phaseRes, progress),
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                    )
                } else if (errorText != null) {
                    Text(
                        text = errorText,
                        color = colors.socRed,
                        fontSize = 13.sp,
                    )
                }
            }
            if (progress == null) {
                SetupSecondaryButton(
                    text = buttonLabel,
                    onClick = onAction,
                )
            }
        }
    }
}

@Composable
internal fun AssistantVoicePage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onOpenConnection: () -> Unit,
    keyEntryVm: KeyEntryViewModel = hiltViewModel(),
) {
    val colors = BydTheme.colors
    var minimaxKeyOpen by remember { mutableStateOf(false) }

    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.setup_step_voice))

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingToggleRow(
                title = stringResource(R.string.settings_tts_toggle),
                traceId = "tts_toggle",
                description = stringResource(R.string.settings_tts_subtitle),
                checked = state.ttsEnabled,
                onCheckedChange = { viewModel.setTtsEnabled(it) },
            )
        }
    }

    val voiceLanguage = VoiceLanguage.fromCode(state.voiceLanguage)

    VoiceChooser(
        agentGender = state.agentGender,
        selectedVoiceId = state.ttsVoice,
        selectedSource = state.ttsSource,
        readyVoices = state.ttsReadyVoices,
        downloadProgress = state.ttsDownloadProgress,
        downloadFailed = state.ttsDownloadFailed,
        openRouterKeySet = state.openRouterApiKey.isNotBlank(),
        minimaxKeySet = state.minimaxKeySet,
        onSelectGender = viewModel::setAgentGender,
        onSelectOffline = viewModel::chooseOfflineVoice,
        onSelectOnline = viewModel::setTtsSource,
        onListenOffline = viewModel::listenOfflineVoice,
        onListenOnline = viewModel::listenOnlineVoice,
        voiceLanguage = voiceLanguage,
        onDeleteOffline = viewModel::deleteTtsVoice,
        showOnlineVoicePicker = true,
        onlineVoiceSelection = state.onlineVoiceSelection,
        onSelectOnlineVoice = viewModel::selectOnlineVoice,
        onListenOnlineVoice = viewModel::listenOnlineVoice,
    )

    if (state.openRouterApiKey.isBlank()) {
        SetupStatusBanner(
            icon = Icons.Outlined.Info,
            title = stringResource(R.string.settings_tts_keys_openrouter_hint),
            tone = SetupBannerTone.Neutral,
            trailing = {
                SetupSecondaryButton(
                    text = stringResource(R.string.settings_conn_open_connection),
                    onClick = onOpenConnection,
                )
            },
        )
    }

    VoiceTuningCard(state = state, viewModel = viewModel)
    SettingHint(stringResource(R.string.settings_voice_volume_hint))

    if (voiceLanguage == VoiceLanguage.RU) {
        MiniMaxSettingsCard(
            state = state,
            keyPanelOpen = minimaxKeyOpen,
            keyEntryVm = keyEntryVm,
            onSelectProvider = viewModel::setMinimaxProvider,
            onToggleKeyPanel = {
                minimaxKeyOpen = !minimaxKeyOpen
                Trace.event(TraceArea.USER, "settings_key_panel", "slot" to KeySlot.MINIMAX.name, "open" to minimaxKeyOpen)
            },
            onDeleteKey = {
                Trace.event(TraceArea.USER, "settings_conn_delete_key", "slot" to KeySlot.MINIMAX.name)
                minimaxKeyOpen = false
                viewModel.setMinimaxKey("")
            },
            onStored = { viewModel.reloadConnections() },
            onCloseKeyPanel = { minimaxKeyOpen = false },
        )
    }
}

@Composable
private fun VoiceTuningCard(state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            var ratePct by remember(state.ttsRate) { mutableStateOf((state.ttsRate * 100).roundToInt()) }
            SettingSliderRow(
                title = stringResource(R.string.settings_tts_rate_label),
                description = stringResource(R.string.settings_tts_rate_hint),
                value = ratePct.toFloat(),
                onValueChange = { ratePct = it.roundToInt() },
                valueRange = 70f..140f,
                valueLabel = String.format(Locale.US, "%.2f", ratePct / 100f),
                steps = 13,
                onValueChangeFinished = { viewModel.setTtsRate(ratePct / 100f) },
            )
            SettingDivider()
            var liveliness by remember(state.ttsLiveliness) { mutableStateOf(state.ttsLiveliness) }
            SettingSliderRow(
                title = stringResource(R.string.settings_tts_liveliness_label),
                description = stringResource(R.string.settings_tts_liveliness_hint),
                value = liveliness.toFloat(),
                onValueChange = { liveliness = it.roundToInt() },
                valueRange = 0f..100f,
                valueLabel = "$liveliness%",
                steps = 49,
                onValueChangeFinished = { viewModel.setTtsLiveliness(liveliness) },
            )
            SettingDivider()
            SettingActionRow(
                title = stringResource(R.string.settings_tts_preview_button),
                buttonLabel = stringResource(R.string.settings_tts_preview_button),
                onClick = { viewModel.previewVoice() },
                style = SettingButtonStyle.Secondary,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MiniMaxSettingsCard(
    state: SettingsUiState,
    keyPanelOpen: Boolean,
    keyEntryVm: KeyEntryViewModel,
    onSelectProvider: (String) -> Unit,
    onToggleKeyPanel: () -> Unit,
    onDeleteKey: () -> Unit,
    onStored: () -> Unit,
    onCloseKeyPanel: () -> Unit,
) {
    val colors = BydTheme.colors
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("MiniMax", color = colors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            val providerIds = listOf("official", "fal", "replicate")
            SettingChipRow(
                title = stringResource(R.string.settings_minimax_provider_label),
                options = listOf(
                    stringResource(R.string.settings_minimax_provider_official),
                    stringResource(R.string.settings_minimax_provider_fal),
                    stringResource(R.string.settings_minimax_provider_replicate),
                ),
                selectedIndex = providerIds.indexOf(state.minimaxProvider).coerceAtLeast(0),
                onSelect = { onSelectProvider(providerIds[it]) },
            )
            SettingHint(stringResource(R.string.settings_minimax_price_hint))
            SettingDivider()
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.settings_conn_api_key_label),
                        color = colors.textPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = stringResource(
                            if (state.minimaxKeySet) R.string.setup_key_saved
                            else R.string.settings_conn_key_not_set,
                        ),
                        color = if (state.minimaxKeySet) colors.accentGreen else colors.textSecondary,
                        fontSize = 13.sp,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SetupSecondaryButton(
                        text = stringResource(
                            if (state.minimaxKeySet) R.string.settings_conn_from_phone
                            else R.string.settings_conn_enter_key,
                        ),
                        icon = Icons.Outlined.QrCode2,
                        onClick = onToggleKeyPanel,
                    )
                    if (state.minimaxKeySet) {
                        SetupGhostButton(
                            text = stringResource(R.string.settings_conn_delete_key),
                            onClick = onDeleteKey,
                        )
                    }
                }
            }
            if (keyPanelOpen) {
                ExpandableKeyPanelCard(
                    title = "MiniMax",
                    slot = KeySlot.MINIMAX,
                    keyEntryVm = keyEntryVm,
                    savedKey = "",
                    isConfigured = state.minimaxKeySet,
                    savedModelLabel = null,
                    onStored = onStored,
                    onClose = onCloseKeyPanel,
                )
            }
        }
    }
}

@Composable
internal fun AssistantButtonPage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    var learning by remember { mutableStateOf(false) }
    var savedInSession by remember(learning) { mutableStateOf(false) }
    val effectiveKeycode = if (state.voiceKeycode == 0) DEFAULT_VOICE_KEYCODE else state.voiceKeycode

    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.setup_btn_q))

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.setup_btn_current_label),
                    color = colors.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = stringResource(R.string.setup_btn_hint),
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                )
            }
            Text(
                text = steeringButtonLabel(effectiveKeycode),
                color = colors.textPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (learning) {
                SetupGhostButton(
                    text = stringResource(
                        if (savedInSession) R.string.setup_done else R.string.settings_cancel_button,
                    ),
                    onClick = {
                        Trace.event(TraceArea.USER, "settings_btn_learn_close", "saved" to savedInSession)
                        learning = false
                    },
                )
            } else {
                SetupSecondaryButton(
                    text = stringResource(R.string.settings_btn_assign_other),
                    onClick = {
                        Trace.event(TraceArea.USER, "settings_btn_learn_open")
                        learning = true
                    },
                )
            }
        }
    }

    if (learning) {
        ButtonLearnPanel(
            currentKeycode = state.voiceKeycode,
            occupiedReason = remember(context) { splitKeyOccupiedReason(context) },
            onSaveKey = { code, companions ->
                savedInSession = true
                viewModel.saveVoiceKeycode(code, companions)
            },
            active = true,
        )
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.RadioButtonChecked,
                contentDescription = null,
                tint = colors.accentGreen,
                modifier = Modifier.size(24.dp),
            )
            Text(
                text = stringResource(R.string.settings_btn_assign_hint),
                color = colors.textSecondary,
                fontSize = 15.sp,
                lineHeight = 21.sp,
            )
        }
        SettingHint(stringResource(R.string.settings_voice_a11y_hint))
    }
}

@Composable
internal fun AssistantMorePage(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onNavigateToVoiceJournal: () -> Unit,
    onNavigateToAgentChat: () -> Unit,
) {
    val colors = BydTheme.colors
    AssistantBackRow(onBack = onBack)
    SectionHeader(text = stringResource(R.string.settings_assistant_more_title))

    val asrSpec = AsrModelSpec.runnableForLanguage(VoiceLanguage.fromCode(state.voiceLanguage)) {
        it.id in state.asrReady
    }
    SectionHeader(text = stringResource(R.string.settings_asr_gigaam_title))
    GigaAmModelCard(spec = asrSpec, state = state, viewModel = viewModel)

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingToggleRow(
                title = stringResource(R.string.settings_voice_close_after_command_label),
                traceId = "close_after_command",
                description = stringResource(R.string.settings_voice_close_after_command_description),
                checked = state.closeAfterCommand,
                onCheckedChange = { viewModel.setCloseAfterCommand(it) },
            )
            SettingDivider()
            SettingActionRow(
                title = stringResource(R.string.settings_voice_journal_entry_title),
                description = stringResource(R.string.settings_voice_journal_entry_description),
                buttonLabel = stringResource(R.string.settings_voice_journal_entry_title),
                onClick = onNavigateToVoiceJournal,
                style = SettingButtonStyle.Secondary,
            )
            SettingDivider()
            SettingActionRow(
                title = stringResource(R.string.settings_agent_debug_row_title),
                description = stringResource(R.string.settings_agent_debug_row_desc),
                buttonLabel = if (state.modelTestRunning)
                    stringResource(R.string.agent_test_model_running)
                else
                    stringResource(R.string.agent_test_model_button),
                onClick = { viewModel.testAgentModel() },
                enabled = state.anyAgentConnConfigured && !state.modelTestRunning,
                secondButtonLabel = stringResource(R.string.agent_chat_open),
                onSecondClick = onNavigateToAgentChat,
                secondButtonEnabled = state.agentEnabled,
            )
            state.modelTestResult?.let {
                Text(it, color = colors.textSecondary, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
            SettingDivider()
            SettingHint(stringResource(R.string.agent_model_shared_caption))
        }
    }

    SectionHeader(text = stringResource(R.string.settings_voice_native_assistant_header))
    NativeAssistantCard(state = state, viewModel = viewModel)
}

@Composable
private fun GigaAmModelCard(spec: AsrModelSpec, state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    val ready = spec.id in state.asrReady
    val progress = state.asrDownloadProgress[spec.id] ?: -1
    val phase = state.asrDownloadPhase[spec.id]
    val failed = spec.id in state.asrDownloadFailed
    val shortfall = state.asrSpaceShortfall[spec.id]
    val title = when {
        spec == AsrModelSpec.GIGAAM_V3_RU -> "GigaAM v3"
        spec == AsrModelSpec.CANARY_ES -> "Canary 180M"
        spec.isTinyAsr -> "TinyASR"
        else -> "GigaAM v4"
    }
    val sizeLabel = stringResource(R.string.settings_asr_size_mb, spec.sizeMb)
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            if (progress >= 0) {
                val phaseLabel = when (phase) {
                    GigaAmModelManager.Phase.UNPACK -> R.string.settings_voice_model_unpacking
                    else -> R.string.settings_voice_model_downloading
                }
                Text(
                    stringResource(phaseLabel, progress),
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = colors.accentGreen,
                )
            } else {
                SettingStatusRow(
                    title = title,
                    ok = ready,
                )
                SettingDivider()
                if (ready) {
                    SettingActionRow(
                        title = stringResource(R.string.settings_asr_gigaam_ready),
                        buttonLabel = stringResource(R.string.settings_asr_gigaam_delete),
                        onClick = { viewModel.deleteLanguageAsrModel() },
                        style = SettingButtonStyle.Warning,
                    )
                } else {
                    if (failed) {
                        Text(
                            if (shortfall != null) {
                                stringResource(
                                    R.string.settings_asr_gigaam_no_space,
                                    shortfall.requiredMb,
                                    shortfall.availableMb,
                                )
                            } else {
                                stringResource(R.string.settings_asr_gigaam_download_failed)
                            },
                            color = colors.socRed,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                    SettingActionRow(
                        title = title,
                        buttonLabel = stringResource(R.string.settings_asr_gigaam_download, sizeLabel),
                        onClick = { viewModel.downloadLanguageAsrModel() },
                        style = SettingButtonStyle.Primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun NativeAssistantCard(state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp)) {
            SettingToggleRow(
                title = stringResource(R.string.settings_voice_disable_native_label),
                traceId = "voice_disable_native",
                description = stringResource(R.string.settings_voice_disable_native_description),
                checked = state.disableNativeAssistant,
                onCheckedChange = { viewModel.toggleDisableNativeAssistant(it) },
            )
            SettingHint(stringResource(R.string.settings_voice_native_assistant_reboot_note))
        }
    }
    if (state.showDisableNativeAssistantDialog) {
        AppAlertDialog(
            onDismissRequest = { viewModel.dismissDisableNativeAssistantDialog() },
            containerColor = colors.cardSurface,
            title = {
                Text(stringResource(R.string.settings_voice_disable_native_confirm_title), color = colors.textPrimary)
            },
            text = {
                Text(
                    stringResource(R.string.settings_voice_disable_native_confirm_body),
                    color = colors.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.confirmDisableNativeAssistant() },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.settings_voice_disable_native_confirm_button), color = colors.accentGreen)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { viewModel.dismissDisableNativeAssistantDialog() },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.settings_cancel_button), color = colors.textSecondary)
                }
            },
        )
    }
}
