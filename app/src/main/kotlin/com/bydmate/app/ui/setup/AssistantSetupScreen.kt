package com.bydmate.app.ui.setup

import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.keypage.KeySlot
import com.bydmate.app.ui.components.QrCode
import com.bydmate.app.ui.settings.SettingsUiState
import com.bydmate.app.ui.settings.SettingsViewModel
import com.bydmate.app.ui.settings.splitKeyOccupiedReason
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.CardBorder
import com.bydmate.app.ui.theme.CardSurface
import com.bydmate.app.ui.theme.NavyDark
import com.bydmate.app.ui.theme.NavyMid
import com.bydmate.app.ui.theme.TextMuted
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.TtsRouter

private const val LOG_TAG = "AssistantSetupVM"
private const val OPENROUTER_KEYS_URL = "https://openrouter.ai/keys"
private const val GOOGLE_KEYS_URL = "https://aistudio.google.com/apikey"

/**
 * Full-screen assistant setup wizard opened on top of the Settings tab (or offered after Welcome).
 * Reads and writes assistant settings through [settingsVm] and drives step progression via [setupVm].
 */
@Composable
fun AssistantSetupScreen(
    settingsVm: SettingsViewModel,
    onClose: () -> Unit,
    setupVm: AssistantSetupViewModel = hiltViewModel(),
    keyEntryVm: KeyEntryViewModel = hiltViewModel(),
) {
    val state by setupVm.state.collectAsStateWithLifecycle()
    val settings by settingsVm.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(setupVm, settingsVm) {
        setupVm.attach(settingsVm)
    }

    LaunchedEffect(Unit) {
        Log.i(LOG_TAG, "wizard open")
        Trace.event(TraceArea.USER, "setup_open")
    }

    val currentIdx = state.steps.indexOf(state.step).coerceAtLeast(0)
    val isFirst = currentIdx == 0
    val isLast = currentIdx == state.steps.lastIndex

    fun closeWizard(how: String) {
        Log.i(LOG_TAG, "wizard close how=$how step=${state.step}")
        Trace.event(TraceArea.USER, "setup_close", "how" to how, "step" to state.step.name)
        onClose()
    }

    BackHandler {
        if (isFirst) {
            closeWizard("back")
        } else {
            Trace.event(TraceArea.USER, "setup_back", "step" to state.step.name)
            setupVm.back()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CardSurface),
    ) {
        WizardHeader(
            stepNumber = currentIdx + 1,
            stepCount = state.steps.size,
            onClose = { closeWizard("close") },
        )
        HorizontalDivider(color = CardBorder, thickness = 1.dp)

        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            WizardStepRail(
                steps = state.steps,
                currentIndex = currentIdx,
                modifier = Modifier.width(260.dp).fillMaxHeight(),
            )
            VerticalDivider(color = CardBorder, thickness = 1.dp)

            Column(
                modifier = Modifier.weight(1f).fillMaxHeight(),
            ) {
                val contentScroll = rememberScrollState()
                LaunchedEffect(state.step) { contentScroll.scrollTo(0) }

                val selectedLanguage = VoiceLanguage.fromCode(state.language)
                val (question, hint) = stepQuestionAndHint(
                    step = state.step,
                    connection = state.connection,
                    onlineOnly = state.isOnlineOnlyLanguage,
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                ) {
                    Text(
                        text = question,
                        color = TextPrimary,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 28.sp,
                    )
                    Text(
                        text = hint,
                        color = TextSecondary,
                        fontSize = 15.sp,
                        lineHeight = 21.sp,
                        modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(contentScroll),
                    ) {
                        when (state.step) {
                            SetupStep.LANGUAGE -> VoiceLanguageGrid(
                                selectedCode = state.language,
                                onChoose = { code ->
                                    Trace.event(TraceArea.USER, "setup_language", "lang" to code)
                                    setupVm.chooseLanguage(code)
                                },
                            )
                            SetupStep.MODE -> ModeStepContent(
                                selected = state.mode,
                                onlineOnly = state.isOnlineOnlyLanguage,
                                onChoose = { mode ->
                                    Trace.event(TraceArea.USER, "setup_mode", "mode" to mode.name)
                                    setupVm.chooseMode(mode)
                                },
                            )
                            SetupStep.CONNECTION -> ConnectionStepContent(
                                selected = state.connection,
                                onlineOnly = state.isOnlineOnlyLanguage,
                                onChoose = { conn ->
                                    Trace.event(TraceArea.USER, "setup_connection", "conn" to conn)
                                    setupVm.chooseConnection(conn)
                                },
                            )
                            SetupStep.KEY -> KeyStepContent(
                                connection = state.connection,
                                settings = settings,
                                keyEntryVm = keyEntryVm,
                                onTestSaved = { settingsVm.testConnection(state.connection) },
                                onStored = { settingsVm.reloadConnections() },
                            )
                            SetupStep.VOICE -> VoiceChooser(
                                agentGender = settings.agentGender,
                                selectedVoiceId = settings.ttsVoice,
                                selectedSource = settings.ttsSource,
                                readyVoices = settings.ttsReadyVoices,
                                downloadProgress = settings.ttsDownloadProgress,
                                downloadFailed = settings.ttsDownloadFailed,
                                openRouterKeySet = settings.openRouterApiKey.isNotBlank(),
                                minimaxKeySet = settings.minimaxKeySet,
                                onSelectGender = settingsVm::setAgentGender,
                                onSelectOffline = { voiceId ->
                                    settingsVm.setTtsVoice(voiceId)
                                    settingsVm.setTtsSource(TtsRouter.OFFLINE)
                                },
                                onSelectOnline = settingsVm::setTtsSource,
                                onListenOffline = settingsVm::listenOfflineVoice,
                                onListenOnline = settingsVm::listenOnlineVoice,
                                voiceLanguage = selectedLanguage,
                                showOnline = state.mode != SetupMode.OFFLINE,
                            )
                            SetupStep.RECOGNITION -> LanguageRecognitionPanel(
                                language = selectedLanguage,
                                settings = settings,
                                settingsVm = settingsVm,
                            )
                            SetupStep.BUTTON -> ButtonLearnPanel(
                                currentKeycode = settings.voiceKeycode,
                                occupiedReason = remember(context) { splitKeyOccupiedReason(context) },
                                onSaveKey = settingsVm::saveVoiceKeycode,
                                micNeeded = state.micNeeded,
                                onMicPermission = setupVm::onMicPermission,
                            )
                            SetupStep.TEST -> TestPanel(
                                samplePhrase = selectedLanguage.testPhrase,
                                heard = state.testHeard,
                                answer = state.testAnswer,
                                ok = state.testOk,
                                reason = state.testReason,
                            )
                        }
                    }
                }

                HorizontalDivider(color = CardBorder, thickness = 1.dp)
                WizardFooter(
                    showBack = !isFirst,
                    showSkip = state.step == SetupStep.KEY && !state.isOnlineOnlyLanguage,
                    isLast = isLast,
                    canAdvance = state.canAdvance,
                    onBack = {
                        Trace.event(TraceArea.USER, "setup_back", "step" to state.step.name)
                        setupVm.back()
                    },
                    onSkip = {
                        Trace.event(TraceArea.USER, "setup_skip_key")
                        setupVm.skipKey()
                    },
                    onNext = {
                        if (isLast) {
                            setupVm.finish()
                            closeWizard("finish")
                        } else {
                            Trace.event(TraceArea.USER, "setup_next", "step" to state.step.name)
                            setupVm.next()
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun WizardHeader(
    stepNumber: Int,
    stepCount: Int,
    onClose: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(start = 6.dp, end = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        IconButton(
            onClick = onClose,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.setup_close_cd),
                tint = TextSecondary,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(
            text = stringResource(R.string.setup_title),
            color = TextPrimary,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = stringResource(R.string.setup_step_counter, stepNumber, stepCount),
            color = TextMuted,
            fontSize = 14.sp,
            maxLines = 1,
        )
    }
}

@Composable
private fun WizardStepRail(
    steps: List<SetupStep>,
    currentIndex: Int,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        steps.forEachIndexed { idx, step ->
            val done = idx < currentIndex
            val active = idx == currentIndex
            val rowBg = if (active) AccentGreen.copy(alpha = 0.13f) else Color.Transparent
            val labelColor = when {
                active -> AccentGreen
                done -> TextSecondary
                else -> TextMuted
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(rowBg)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(if (done) AccentGreen else Color.Transparent)
                        .border(
                            width = 1.5.dp,
                            color = if (done || active) AccentGreen else TextMuted,
                            shape = CircleShape,
                        ),
                ) {
                    if (done) {
                        Icon(
                            imageVector = Icons.Outlined.Check,
                            contentDescription = null,
                            tint = NavyDark,
                            modifier = Modifier.size(16.dp),
                        )
                    } else {
                        Text(
                            text = "${idx + 1}",
                            color = if (active) AccentGreen else TextMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                Text(
                    text = stringResource(stepRailLabelRes(step)),
                    color = labelColor,
                    fontSize = 15.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun WizardFooter(
    showBack: Boolean,
    showSkip: Boolean,
    isLast: Boolean,
    canAdvance: Boolean,
    onBack: () -> Unit,
    onSkip: () -> Unit,
    onNext: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (showBack) {
            SetupGhostButton(
                text = stringResource(R.string.setup_back),
                onClick = onBack,
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        if (showSkip) {
            SetupGhostButton(
                text = stringResource(R.string.setup_skip),
                onClick = onSkip,
            )
        }
        SetupPrimaryButton(
            text = stringResource(if (isLast) R.string.setup_done else R.string.setup_next),
            enabled = canAdvance,
            onClick = onNext,
        )
    }
}

@Composable
private fun ModeStepContent(
    selected: SetupMode,
    onlineOnly: Boolean,
    onChoose: (SetupMode) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SetupOptionCard(
            title = stringResource(R.string.setup_mode_offline_title),
            description = stringResource(R.string.setup_mode_offline_desc),
            badge = stringResource(R.string.setup_mode_offline_badge),
            badgeHighlighted = !onlineOnly,
            selected = selected == SetupMode.OFFLINE,
            enabled = !onlineOnly,
            disabledReason = if (onlineOnly) stringResource(R.string.setup_mode_offline_disabled_lang) else null,
            onClick = { onChoose(SetupMode.OFFLINE) },
            modifier = Modifier.weight(1f),
        )
        SetupOptionCard(
            title = stringResource(R.string.setup_mode_smart_title),
            description = stringResource(R.string.setup_mode_smart_desc),
            badge = stringResource(R.string.setup_mode_smart_badge),
            selected = selected == SetupMode.SMART,
            onClick = { onChoose(SetupMode.SMART) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ConnectionStepContent(
    selected: String,
    onlineOnly: Boolean,
    onChoose: (String) -> Unit,
) {
    var showGetKeyQr by remember { mutableStateOf(false) }
    val getKeyUrl = when (selected) {
        LlmConnectionResolver.ID_OPENROUTER -> OPENROUTER_KEYS_URL
        LlmConnectionResolver.ID_GOOGLE -> GOOGLE_KEYS_URL
        else -> null
    }
    LaunchedEffect(selected) {
        if (getKeyUrl == null) showGetKeyQr = false
    }

    val onlineDisabledReason = if (onlineOnly) {
        stringResource(R.string.setup_conn_disabled_online_lang)
    } else {
        null
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SetupOptionCard(
            title = "OpenRouter",
            description = stringResource(R.string.setup_conn_openrouter_desc),
            badge = stringResource(R.string.setup_mode_smart_badge),
            selected = selected == LlmConnectionResolver.ID_OPENROUTER,
            onClick = { onChoose(LlmConnectionResolver.ID_OPENROUTER) },
        )
        SetupOptionCard(
            title = stringResource(R.string.setup_conn_google_title),
            description = stringResource(R.string.setup_conn_google_desc),
            warning = stringResource(R.string.setup_conn_google_warn),
            selected = selected == LlmConnectionResolver.ID_GOOGLE,
            enabled = !onlineOnly,
            disabledReason = onlineDisabledReason,
            onClick = { onChoose(LlmConnectionResolver.ID_GOOGLE) },
        )
        SetupOptionCard(
            title = stringResource(R.string.setup_conn_custom_title),
            description = stringResource(R.string.setup_conn_custom_desc),
            selected = selected == LlmConnectionResolver.ID_CUSTOM,
            enabled = !onlineOnly,
            disabledReason = onlineDisabledReason,
            onClick = { onChoose(LlmConnectionResolver.ID_CUSTOM) },
        )

        if (getKeyUrl != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable {
                        showGetKeyQr = !showGetKeyQr
                        Trace.event(TraceArea.USER, "setup_conn_get_key_qr", "open" to showGetKeyQr)
                    }
                    .padding(horizontal = 6.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.QrCode2,
                    contentDescription = null,
                    tint = AccentGreen,
                    modifier = Modifier.size(24.dp),
                )
                Text(
                    text = stringResource(R.string.setup_conn_no_key_prompt),
                    color = TextSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                )
            }

            if (showGetKeyQr) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = NavyMid,
                    border = BorderStroke(1.dp, CardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QrCode(
                            text = getKeyUrl,
                            modifier = Modifier.size(200.dp),
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.setup_conn_no_key_qr_hint),
                                color = TextPrimary,
                                fontSize = 16.sp,
                                lineHeight = 22.sp,
                            )
                            Text(
                                text = getKeyUrl,
                                color = TextMuted,
                                fontSize = 13.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyStepContent(
    connection: String,
    settings: SettingsUiState,
    keyEntryVm: KeyEntryViewModel,
    onTestSaved: () -> Unit,
    onStored: () -> Unit,
) {
    val slot = when (connection) {
        LlmConnectionResolver.ID_GOOGLE -> KeySlot.GOOGLE
        LlmConnectionResolver.ID_CUSTOM -> KeySlot.CUSTOM
        else -> KeySlot.OPENROUTER
    }
    val savedKey = when (connection) {
        LlmConnectionResolver.ID_GOOGLE -> settings.googleApiKey
        LlmConnectionResolver.ID_CUSTOM -> settings.customApiKey
        else -> settings.openRouterApiKey
    }
    val savedModelLabel = when (connection) {
        LlmConnectionResolver.ID_GOOGLE -> settings.googleModel.ifBlank { LlmConnectionResolver.DEFAULT_GOOGLE_MODEL }
        LlmConnectionResolver.ID_CUSTOM -> settings.customModel
        else -> settings.openRouterModelName.ifBlank { settings.openRouterModel }
    }
    KeyEntryPanel(
        slot = slot,
        keyEntryVm = keyEntryVm,
        savedKey = savedKey,
        isConfigured = isConnectionFilled(connection, settings),
        savedModelLabel = savedModelLabel,
        savedBaseUrl = if (slot == KeySlot.CUSTOM) settings.customBaseUrl else "",
        savedModel = if (slot == KeySlot.CUSTOM) settings.customModel else "",
        connTestRunning = settings.connTestRunning == connection,
        connTestResult = settings.connTestResults[connection],
        onTestSaved = onTestSaved,
        onStored = onStored,
    )
}

private fun stepRailLabelRes(step: SetupStep): Int = when (step) {
    SetupStep.LANGUAGE -> R.string.setup_step_language
    SetupStep.MODE -> R.string.setup_step_mode
    SetupStep.CONNECTION -> R.string.setup_step_connection
    SetupStep.KEY -> R.string.setup_step_key
    SetupStep.VOICE -> R.string.setup_step_voice
    SetupStep.RECOGNITION -> R.string.setup_step_recognition
    SetupStep.BUTTON -> R.string.setup_step_button
    SetupStep.TEST -> R.string.setup_step_test
}

@Composable
private fun stepQuestionAndHint(
    step: SetupStep,
    connection: String,
    onlineOnly: Boolean,
): Pair<String, String> = when (step) {
    SetupStep.LANGUAGE -> stringResource(R.string.setup_lang_q) to stringResource(R.string.setup_lang_hint)
    SetupStep.MODE -> stringResource(R.string.setup_mode_q) to stringResource(R.string.setup_mode_hint)
    SetupStep.CONNECTION -> stringResource(R.string.setup_conn_q) to stringResource(R.string.setup_conn_hint)
    SetupStep.KEY -> {
        val titleRes = when (connection) {
            LlmConnectionResolver.ID_GOOGLE -> R.string.setup_key_q_google
            LlmConnectionResolver.ID_CUSTOM -> R.string.setup_key_q_custom
            else -> R.string.setup_key_q_openrouter
        }
        stringResource(titleRes) to stringResource(R.string.setup_key_hint)
    }
    SetupStep.VOICE -> stringResource(R.string.setup_voice_q) to stringResource(R.string.setup_voice_hint)
    SetupStep.RECOGNITION -> stringResource(R.string.setup_asr_q) to stringResource(
        if (onlineOnly) R.string.setup_asr_hint_online else R.string.setup_asr_hint,
    )
    SetupStep.BUTTON -> stringResource(R.string.setup_btn_q) to stringResource(R.string.setup_btn_hint)
    SetupStep.TEST -> stringResource(R.string.setup_test_q) to stringResource(R.string.setup_test_hint)
}
