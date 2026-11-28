package com.bydmate.app.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.bydmate.app.R
import com.bydmate.app.agent.CheckStatus
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.cluster.DEFAULT_VOICE_KEYCODE
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.components.bydSwitchColors
import com.bydmate.app.ui.setup.SetupSecondaryButton
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.CardBorder
import com.bydmate.app.ui.theme.CardSurfaceElevated
import com.bydmate.app.ui.theme.NavyMid
import com.bydmate.app.ui.theme.SocYellow
import com.bydmate.app.ui.theme.TextMuted
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog

private enum class AssistantPage { MAIN, LANGUAGE, CONNECTION, VOICE, BUTTON, MORE }

private data class KeyPillSpec(
    val icon: ImageVector,
    val iconTint: Color,
    val text: String,
    val textColor: Color,
)

private fun primaryKeyBlank(state: SettingsUiState, primaryId: String): Boolean = when (primaryId) {
    LlmConnectionResolver.ID_GOOGLE -> state.googleApiKey.isBlank()
    LlmConnectionResolver.ID_CUSTOM -> state.customApiKey.isBlank()
    else -> state.openRouterApiKey.isBlank()
}

@Composable
internal fun VoiceSettingsContent(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onNavigateToVoiceJournal: () -> Unit,
    onNavigateToAgentChat: () -> Unit,
    onOpenAssistantSetup: () -> Unit = {},
    paneScrollState: ScrollState? = null,
) {
    val context = LocalContext.current
    var page by rememberSaveable { mutableStateOf(AssistantPage.MAIN) }

    val openPage: (AssistantPage) -> Unit = { target ->
        if (page != target) {
            Trace.event(TraceArea.USER, "assistant_page", "page" to target.name)
            page = target
        }
    }

    LaunchedEffect(page) {
        paneScrollState?.scrollTo(0)
    }

    BackHandler(enabled = page != AssistantPage.MAIN) {
        openPage(AssistantPage.MAIN)
    }

    // RECORD_AUDIO permission flow for the main assistant switch.
    var pendingVoiceEnable by remember { mutableStateOf(false) }
    val audioPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && pendingVoiceEnable) {
            viewModel.setVoiceEnabled(true)
        }
        pendingVoiceEnable = false
    }

    val toggleAssistant: (Boolean) -> Unit = { on ->
        Trace.event(TraceArea.USER, "assistant_switch", "on" to on)
        val hasPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (on && !hasPerm) {
            pendingVoiceEnable = true
            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            viewModel.setVoiceEnabled(on)
        }
    }

    when (page) {
        AssistantPage.MAIN -> {
            AssistantStatusCard(
                state = state,
                onToggleAssistant = toggleAssistant,
                onOpenWizard = {
                    Trace.event(TraceArea.USER, "settings_open_assistant_setup")
                    onOpenAssistantSetup()
                },
                onOpenPage = openPage,
            )
            SectionHeader(text = stringResource(R.string.settings_assistant_persona_header))
            AssistantPersonaAndMemory(state = state, viewModel = viewModel)
            AssistantMoreRow(onClick = { openPage(AssistantPage.MORE) })
        }
        AssistantPage.LANGUAGE -> AssistantLanguagePage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
            onOpenConnection = { openPage(AssistantPage.CONNECTION) },
        )
        AssistantPage.CONNECTION -> AssistantConnectionPage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
        )
        AssistantPage.VOICE -> AssistantVoicePage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
            onOpenConnection = { openPage(AssistantPage.CONNECTION) },
        )
        AssistantPage.BUTTON -> AssistantButtonPage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
        )
        AssistantPage.MORE -> AssistantMorePage(
            state = state,
            viewModel = viewModel,
            onBack = { openPage(AssistantPage.MAIN) },
            onNavigateToVoiceJournal = onNavigateToVoiceJournal,
            onNavigateToAgentChat = onNavigateToAgentChat,
        )
    }
}

@Composable
internal fun AssistantBackRow(onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onBack)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
            contentDescription = null,
            tint = TextSecondary,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = stringResource(R.string.settings_section_voice_agent),
            color = TextSecondary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun AssistantStatusCard(
    state: SettingsUiState,
    onToggleAssistant: (Boolean) -> Unit,
    onOpenWizard: () -> Unit,
    onOpenPage: (AssistantPage) -> Unit,
) {
    val borderColor = if (state.voiceEnabled) AccentGreen.copy(alpha = 0.3f) else CardBorder
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = CardSurfaceElevated,
        border = BorderStroke(1.5.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onToggleAssistant(!state.voiceEnabled) }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (state.voiceEnabled) AccentGreen else TextMuted),
                )
                Text(
                    text = stringResource(
                        if (state.voiceEnabled) R.string.settings_assistant_status_on
                        else R.string.settings_assistant_status_off,
                    ),
                    color = TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                SetupSecondaryButton(
                    text = stringResource(R.string.settings_assistant_setup_again),
                    icon = Icons.Outlined.RestartAlt,
                    onClick = onOpenWizard,
                )
                Switch(
                    checked = state.voiceEnabled,
                    onCheckedChange = onToggleAssistant,
                    colors = bydSwitchColors(),
                )
            }

            AssistantKeyStatusPill(
                state = state,
                onClick = { onOpenPage(AssistantPage.CONNECTION) },
            )

            AssistantSummaryTiles(
                state = state,
                onOpenPage = onOpenPage,
            )
        }
    }
}

@Composable
private fun AssistantKeyStatusPill(
    state: SettingsUiState,
    onClick: () -> Unit,
) {
    val locale = activeLocale()
    val primaryId = state.primaryConn.ifBlank { LlmConnectionResolver.ID_OPENROUTER }
    val pill = if (!state.agentEnabled) {
        KeyPillSpec(
            icon = Icons.Outlined.CloudOff,
            iconTint = TextSecondary,
            text = stringResource(R.string.settings_assistant_works_offline),
            textColor = TextSecondary,
        )
    } else if (primaryKeyBlank(state, primaryId)) {
        // A skipped key step must not read as "not checked": there is nothing to check yet.
        KeyPillSpec(
            icon = Icons.Outlined.ErrorOutline,
            iconTint = SocYellow,
            text = stringResource(R.string.settings_conn_key_not_set),
            textColor = SocYellow,
        )
    } else {
        val status = state.connChecks[primaryId] ?: CheckStatus.Unchecked
        when (val line = KeyCheckLine.of(status, locale = locale)) {
            is KeyCheckLine.Today -> KeyPillSpec(
                icon = Icons.Outlined.CheckCircle,
                iconTint = AccentGreen,
                text = stringResource(R.string.settings_assistant_key_checked_today, line.time),
                textColor = TextSecondary,
            )
            is KeyCheckLine.OnDate -> KeyPillSpec(
                icon = Icons.Outlined.CheckCircle,
                iconTint = AccentGreen,
                text = stringResource(R.string.settings_assistant_key_checked_date, line.date),
                textColor = TextSecondary,
            )
            KeyCheckLine.Failed -> KeyPillSpec(
                icon = Icons.Outlined.ErrorOutline,
                iconTint = SocYellow,
                text = stringResource(R.string.settings_assistant_key_failed),
                textColor = SocYellow,
            )
            KeyCheckLine.Unchecked -> KeyPillSpec(
                icon = Icons.Outlined.Info,
                iconTint = TextMuted,
                text = stringResource(R.string.settings_assistant_key_unchecked),
                textColor = TextSecondary,
            )
        }
    }

    Surface(
        shape = RoundedCornerShape(99.dp),
        color = NavyMid,
        border = BorderStroke(1.dp, CardBorder),
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(99.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = pill.icon,
                contentDescription = null,
                tint = pill.iconTint,
                modifier = Modifier.size(24.dp),
            )
            Text(
                text = pill.text,
                color = pill.textColor,
                fontSize = 14.sp,
                lineHeight = 19.sp,
            )
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = TextMuted,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}

@Composable
private fun AssistantSummaryTiles(
    state: SettingsUiState,
    onOpenPage: (AssistantPage) -> Unit,
) {
    val primaryId = state.primaryConn.ifBlank { LlmConnectionResolver.ID_OPENROUTER }
    val connValue = if (state.agentEnabled) {
        when (primaryId) {
            LlmConnectionResolver.ID_GOOGLE -> stringResource(R.string.setup_conn_google_title)
            LlmConnectionResolver.ID_CUSTOM -> state.customName.ifBlank {
                stringResource(R.string.settings_conn_custom_title)
            }
            else -> "OpenRouter"
        }
    } else {
        stringResource(R.string.settings_assistant_tile_offline)
    }
    val connSecondLine = if (state.agentEnabled) {
        when (primaryId) {
            LlmConnectionResolver.ID_GOOGLE -> state.googleModel.ifBlank { LlmConnectionResolver.DEFAULT_GOOGLE_MODEL }
            LlmConnectionResolver.ID_CUSTOM -> state.customModel.ifBlank { null }
            else -> state.openRouterModelName.ifBlank { state.openRouterModel }.ifBlank { null }
        }
    } else {
        null
    }

    val voiceLanguage = VoiceLanguage.fromCode(state.voiceLanguage)
    val langSecondLine = stringResource(
        if (voiceLanguage.offline) R.string.settings_assistant_lang_offline_and_online
        else R.string.settings_assistant_lang_online_only,
    )

    val currentGender = if (state.agentGender == "f") TtsGender.FEMALE else TtsGender.MALE
    val (voiceValue, voiceSecondLine) = if (!state.ttsEnabled) {
        stringResource(R.string.settings_assistant_voice_off) to null
    } else {
        when (state.ttsSource) {
            OnlineVoiceCatalog.GEMINI -> {
                val stored = state.onlineVoiceSelection[OnlineVoiceCatalog.prefKey(OnlineVoiceCatalog.GEMINI, currentGender)]
                val voice = OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.GEMINI, currentGender, stored, voiceLanguage)
                    ?: OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.GEMINI, currentGender, stored)
                val voiceName = voice.labelRes?.let { stringResource(it) } ?: voice.id
                "Gemini · $voiceName" to stringResource(R.string.settings_assistant_voice_online_sub)
            }
            OnlineVoiceCatalog.SEED -> {
                val stored = state.onlineVoiceSelection[OnlineVoiceCatalog.prefKey(OnlineVoiceCatalog.SEED, currentGender)]
                val voice = OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.SEED, currentGender, stored, voiceLanguage)
                    ?: OnlineVoiceCatalog.resolve(OnlineVoiceCatalog.SEED, currentGender, stored)
                val voiceName = voice.labelRes?.let { stringResource(it) } ?: voice.id
                "Seed · $voiceName" to stringResource(R.string.settings_assistant_voice_online_sub)
            }
            "minimax" -> "MiniMax" to stringResource(R.string.settings_assistant_voice_online_sub)
            else -> stringResource(TtsVoiceCatalog.byId(state.ttsVoice).labelRes) to
                stringResource(R.string.settings_assistant_voice_offline_sub)
        }
    }

    val buttonValue = steeringButtonLabel(
        if (state.voiceKeycode == 0) DEFAULT_VOICE_KEYCODE else state.voiceKeycode,
    )

    val langTile: @Composable (Modifier) -> Unit = { mod ->
        AssistantTile(
            label = stringResource(R.string.setup_step_language),
            value = voiceLanguage.nativeName,
            secondLine = langSecondLine,
            onClick = { onOpenPage(AssistantPage.LANGUAGE) },
            modifier = mod,
        )
    }
    val connTile: @Composable (Modifier) -> Unit = { mod ->
        AssistantTile(
            label = stringResource(R.string.setup_step_connection),
            value = connValue,
            secondLine = connSecondLine,
            onClick = { onOpenPage(AssistantPage.CONNECTION) },
            modifier = mod,
        )
    }
    val voiceTile: @Composable (Modifier) -> Unit = { mod ->
        AssistantTile(
            label = stringResource(R.string.setup_step_voice),
            value = voiceValue,
            secondLine = voiceSecondLine,
            onClick = { onOpenPage(AssistantPage.VOICE) },
            modifier = mod,
        )
    }
    val buttonTile: @Composable (Modifier) -> Unit = { mod ->
        AssistantTile(
            label = stringResource(R.string.setup_step_button),
            value = buttonValue,
            secondLine = null,
            onClick = { onOpenPage(AssistantPage.BUTTON) },
            modifier = mod,
        )
    }

    val wrapTiles = LocalDensity.current.fontScale >= 1.25f
    if (!wrapTiles) {
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            langTile(Modifier.weight(1f).fillMaxHeight())
            connTile(Modifier.weight(1f).fillMaxHeight())
            voiceTile(Modifier.weight(1f).fillMaxHeight())
            buttonTile(Modifier.weight(1f).fillMaxHeight())
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                langTile(Modifier.weight(1f).fillMaxHeight())
                connTile(Modifier.weight(1f).fillMaxHeight())
            }
            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                voiceTile(Modifier.weight(1f).fillMaxHeight())
                buttonTile(Modifier.weight(1f).fillMaxHeight())
            }
        }
    }
}

@Composable
private fun AssistantTile(
    label: String,
    value: String,
    secondLine: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = NavyMid,
        border = BorderStroke(1.dp, CardBorder),
        modifier = modifier
            .heightIn(min = 88.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = label,
                color = TextMuted,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                color = TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!secondLine.isNullOrBlank()) {
                Text(
                    text = secondLine,
                    color = TextSecondary,
                    fontSize = 13.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.weight(1f, fill = true))
            Text(
                text = stringResource(R.string.settings_assistant_tile_change),
                color = AccentGreen,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@Composable
private fun AssistantPersonaAndMemory(state: SettingsUiState, viewModel: SettingsViewModel) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsTextField(
                label = stringResource(R.string.settings_agent_name_label),
                value = state.agentName,
                onValueChange = { viewModel.setAgentName(it) },
                keyboardType = KeyboardType.Text,
            )
            SettingHint(stringResource(R.string.settings_agent_name_hint))
            SettingDivider()
            val personaIds = listOf(AgentPersona.SNARKY.id, AgentPersona.NAVIGATOR.id, AgentPersona.ENGINEER.id)
            SettingChipRow(
                title = stringResource(R.string.settings_agent_persona_label),
                options = listOf(
                    stringResource(R.string.settings_persona_snarky),
                    stringResource(R.string.settings_persona_navigator),
                    stringResource(R.string.settings_persona_engineer),
                ),
                selectedIndex = personaIds.indexOf(state.agentPersona).coerceAtLeast(0),
                onSelect = { viewModel.setAgentPersona(personaIds[it]) },
            )
            SettingDivider()
            val routeNavigatorIds = listOf(
                RouteNavigatorUris.YANDEX,
                RouteNavigatorUris.DGIS,
                RouteNavigatorUris.MAPS,
                RouteNavigatorUris.WAZE,
            )
            SettingChipRow(
                title = stringResource(R.string.settings_route_navigator_label),
                description = stringResource(R.string.settings_route_navigator_hint),
                options = listOf(
                    stringResource(R.string.settings_route_navigator_yandex),
                    stringResource(R.string.settings_route_navigator_dgis),
                    stringResource(R.string.settings_route_navigator_maps),
                    stringResource(R.string.settings_route_navigator_waze),
                ),
                selectedIndex = routeNavigatorIds.indexOf(state.routeNavigator).coerceAtLeast(0),
                onSelect = { viewModel.setRouteNavigator(routeNavigatorIds[it]) },
            )
        }
    }

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // Facts can appear or vanish while Settings is closed -- reload them on entry.
            LaunchedEffect(Unit) { viewModel.refreshAgentMemory() }
            SettingActionRow(
                title = stringResource(R.string.settings_agent_memory_title),
                description = stringResource(R.string.settings_agent_memory_hint),
                buttonLabel = stringResource(R.string.settings_agent_memory_forget_all),
                onClick = { viewModel.forgetAgentMemory() },
                enabled = state.agentMemoryFacts.isNotEmpty(),
            )
            if (state.agentMemoryFacts.isEmpty()) {
                Text(
                    stringResource(R.string.settings_agent_memory_empty),
                    color = TextSecondary,
                    fontSize = 12.sp,
                )
            } else {
                state.agentMemoryFacts.forEach { fact ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "\u2022 $fact",
                            color = TextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { viewModel.forgetAgentFact(fact) }) {
                            Text(stringResource(R.string.settings_agent_memory_forget_one), fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantMoreRow(onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = CardSurfaceElevated,
        border = BorderStroke(1.dp, CardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Tune,
                contentDescription = null,
                tint = TextSecondary,
                modifier = Modifier.size(24.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_assistant_more_title),
                    color = TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.settings_assistant_more_hint),
                    color = TextMuted,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = TextSecondary,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}
