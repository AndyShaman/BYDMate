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
import com.bydmate.app.agent.DriverMemory
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.cluster.DEFAULT_VOICE_KEYCODE
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.components.BydPrimaryButton
import com.bydmate.app.ui.components.BydSecondaryButton
import com.bydmate.app.ui.components.BydSegmentedChip
import com.bydmate.app.ui.components.bydSwitchColors
import com.bydmate.app.ui.setup.SetupSecondaryButton
import com.bydmate.app.ui.theme.BydTheme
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
    val colors = BydTheme.colors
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
            tint = colors.textSecondary,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = stringResource(R.string.settings_section_voice_agent),
            color = colors.textSecondary,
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
    val colors = BydTheme.colors
    val borderColor = if (state.voiceEnabled) colors.accentGreen.copy(alpha = 0.3f) else colors.cardBorder
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.cardSurfaceElevated,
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
                    .heightIn(min = 48.dp)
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
                        .background(if (state.voiceEnabled) colors.accentGreen else colors.textMuted),
                )
                Text(
                    text = stringResource(
                        if (state.voiceEnabled) R.string.settings_assistant_status_on
                        else R.string.settings_assistant_status_off,
                    ),
                    color = colors.textPrimary,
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
    val colors = BydTheme.colors
    val locale = activeLocale()
    val primaryId = state.primaryConn.ifBlank { LlmConnectionResolver.ID_OPENROUTER }
    val pill = if (!state.agentEnabled) {
        KeyPillSpec(
            icon = Icons.Outlined.CloudOff,
            iconTint = colors.textSecondary,
            text = stringResource(R.string.settings_assistant_works_offline),
            textColor = colors.textSecondary,
        )
    } else if (primaryKeyBlank(state, primaryId)) {
        // A skipped key step must not read as "not checked": there is nothing to check yet.
        KeyPillSpec(
            icon = Icons.Outlined.ErrorOutline,
            iconTint = colors.socYellow,
            text = stringResource(R.string.settings_conn_key_not_set),
            textColor = colors.socYellow,
        )
    } else {
        val status = state.connChecks[primaryId] ?: CheckStatus.Unchecked
        when (val line = KeyCheckLine.of(status, locale = locale)) {
            is KeyCheckLine.Today -> KeyPillSpec(
                icon = Icons.Outlined.CheckCircle,
                iconTint = colors.accentGreen,
                text = stringResource(R.string.settings_assistant_key_checked_today, line.time),
                textColor = colors.textSecondary,
            )
            is KeyCheckLine.OnDate -> KeyPillSpec(
                icon = Icons.Outlined.CheckCircle,
                iconTint = colors.accentGreen,
                text = stringResource(R.string.settings_assistant_key_checked_date, line.date),
                textColor = colors.textSecondary,
            )
            KeyCheckLine.Failed -> KeyPillSpec(
                icon = Icons.Outlined.ErrorOutline,
                iconTint = colors.socYellow,
                text = stringResource(R.string.settings_assistant_key_failed),
                textColor = colors.socYellow,
            )
            KeyCheckLine.Unchecked -> KeyPillSpec(
                icon = Icons.Outlined.Info,
                iconTint = colors.textMuted,
                text = stringResource(R.string.settings_assistant_key_unchecked),
                textColor = colors.textSecondary,
            )
        }
    }

    Surface(
        shape = RoundedCornerShape(99.dp),
        color = colors.navyMid,
        border = BorderStroke(1.dp, colors.cardBorder),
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
                tint = colors.textMuted,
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
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.navyMid,
        border = BorderStroke(1.dp, colors.cardBorder),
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
                color = colors.textMuted,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                color = colors.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!secondLine.isNullOrBlank()) {
                Text(
                    text = secondLine,
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.weight(1f, fill = true))
            Text(
                text = stringResource(R.string.settings_assistant_tile_change),
                color = colors.accentGreen,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssistantPersonaAndMemory(state: SettingsUiState, viewModel: SettingsViewModel) {
    val colors = BydTheme.colors
    var memoryDialog by remember { mutableStateOf<DriverMemoryDialogState?>(null) }
    val hasMemory = state.agentMemorySlots.isNotEmpty() ||
        state.agentMemoryEntries.isNotEmpty() ||
        state.agentMemoryFacts.isNotEmpty()
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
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
            LaunchedEffect(Unit) { viewModel.refreshVoicePersonaState() }
            val visiblePersonas = com.bydmate.app.voice.SeasonalPersonaUnlock.visiblePersonas(
                unlocked = state.seasonalPersonasUnlocked,
                currentPersonaId = state.agentPersona,
            )
            val personaLabelRes = mapOf(
                AgentPersona.SNARKY to R.string.settings_persona_snarky,
                AgentPersona.NAVIGATOR to R.string.settings_persona_navigator,
                AgentPersona.ENGINEER to R.string.settings_persona_engineer,
                AgentPersona.BAD_SANTA to R.string.settings_persona_bad_santa,
                AgentPersona.KIND_REINDEER to R.string.settings_persona_kind_reindeer,
            )
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_agent_persona_label),
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    visiblePersonas.forEach { persona ->
                        UnitChip(
                            label = stringResource(personaLabelRes.getValue(persona)),
                            selected = state.agentPersona == persona.id,
                            onClick = { viewModel.setAgentPersona(persona.id) },
                        )
                    }
                }
            }
            SettingDivider()
            val routeNavigatorIds = listOf(
                RouteNavigatorUris.YANDEX,
                RouteNavigatorUris.DGIS,
                RouteNavigatorUris.MAPS,
                RouteNavigatorUris.WAZE,
                RouteNavigatorUris.MAPSME,
            )
            SettingChipRow(
                title = stringResource(R.string.settings_route_navigator_label),
                description = stringResource(R.string.settings_route_navigator_hint),
                options = listOf(
                    stringResource(R.string.settings_route_navigator_yandex),
                    stringResource(R.string.settings_route_navigator_dgis),
                    stringResource(R.string.settings_route_navigator_maps),
                    stringResource(R.string.settings_route_navigator_waze),
                    stringResource(R.string.settings_route_navigator_organic_maps_mapsme),
                ),
                selectedIndex = routeNavigatorIds.indexOf(state.routeNavigator).coerceAtLeast(0),
                onSelect = { viewModel.setRouteNavigator(routeNavigatorIds[it]) },
            )
            val context = LocalContext.current
            SettingHint(
                routeNavigatorStatusText(
                    chosen = state.routeNavigator,
                    isInstalled = { pkg ->
                        runCatching { context.packageManager.getLaunchIntentForPackage(pkg) != null }
                            .getOrDefault(false)
                    },
                ),
            )
        }
    }

    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Facts can appear or vanish while Settings is closed -- reload them on entry.
            LaunchedEffect(Unit) { viewModel.refreshAgentMemory() }
            SettingActionRow(
                title = stringResource(R.string.settings_agent_memory_title),
                description = stringResource(R.string.settings_agent_memory_hint),
                buttonLabel = stringResource(R.string.settings_agent_memory_add),
                onClick = { memoryDialog = DriverMemoryDialogState.Add() },
                enabled = true,
                secondButtonLabel = stringResource(R.string.settings_agent_memory_forget_all),
                onSecondClick = { viewModel.forgetAgentMemory() },
                secondButtonEnabled = hasMemory,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DriverMemory.Slot.entries.forEach { slot ->
                    val value = state.agentMemorySlots[slot]
                    val label = stringResource(DRIVER_MEMORY_SLOT_LABELS.getValue(slot))
                    val filled = !value.isNullOrBlank()
                    val chipShape = RoundedCornerShape(10.dp)
                    Surface(
                        shape = chipShape,
                        color = if (filled) colors.accentGreenBg else colors.navyMid,
                        border = BorderStroke(1.dp, if (filled) colors.accentGreenBorder else colors.cardBorder),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(chipShape)
                            .clickable { memoryDialog = DriverMemoryDialogState.EditSlot(slot, value.orEmpty()) },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (filled) "$label: $value" else label,
                                color = if (filled) colors.textPrimary else colors.textSecondary,
                                fontSize = 13.sp,
                                fontWeight = if (filled) FontWeight.Medium else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (!hasMemory) {
                Text(
                    stringResource(R.string.settings_agent_memory_empty),
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                )
            } else {
                state.agentMemoryEntries.forEach { entry ->
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { memoryDialog = DriverMemoryDialogState.EditFact(entry) }
                                .padding(horizontal = 4.dp, vertical = 8.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                "\u2022 ${entry.text}",
                                color = colors.textSecondary,
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                            )
                        }
                        TextButton(
                            onClick = { memoryDialog = DriverMemoryDialogState.EditFact(entry) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                stringResource(R.string.settings_agent_memory_edit),
                                color = colors.accentGreen,
                                fontSize = 12.sp,
                            )
                        }
                        TextButton(
                            onClick = { viewModel.forgetAgentFactById(entry.id) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                stringResource(R.string.settings_agent_memory_forget_one),
                                color = colors.textSecondary,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        }
    }

    memoryDialog?.let { active ->
        DriverMemoryEditDialog(
            state = active,
            onDismiss = { memoryDialog = null },
            viewModel = viewModel,
        )
    }
}

private sealed interface DriverMemoryDialogState {
    data class Add(val initialSlot: DriverMemory.Slot? = null) : DriverMemoryDialogState
    data class EditSlot(val slot: DriverMemory.Slot, val currentValue: String) : DriverMemoryDialogState
    data class EditFact(val entry: DriverMemory.FactEntry) : DriverMemoryDialogState
}

private val DRIVER_MEMORY_SLOT_LABELS = mapOf(
    DriverMemory.Slot.NAME to R.string.settings_agent_memory_slot_name,
    DriverMemory.Slot.CLIMATE_PREF to R.string.settings_agent_memory_slot_climate,
    DriverMemory.Slot.SEAT_PREF to R.string.settings_agent_memory_slot_seat,
    DriverMemory.Slot.CHARGE_PREF to R.string.settings_agent_memory_slot_charge,
    DriverMemory.Slot.NAV_PREF to R.string.settings_agent_memory_slot_nav,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DriverMemoryEditDialog(
    state: DriverMemoryDialogState,
    onDismiss: () -> Unit,
    viewModel: SettingsViewModel,
) {
    var selectedSlot by remember(state) {
        mutableStateOf(
            when (state) {
                is DriverMemoryDialogState.Add -> state.initialSlot
                is DriverMemoryDialogState.EditSlot -> state.slot
                is DriverMemoryDialogState.EditFact -> null
            },
        )
    }
    var value by remember(state) {
        mutableStateOf(
            when (state) {
                is DriverMemoryDialogState.Add -> ""
                is DriverMemoryDialogState.EditSlot -> state.currentValue
                is DriverMemoryDialogState.EditFact -> state.entry.text
            },
        )
    }
    val title = when (state) {
        is DriverMemoryDialogState.Add -> stringResource(R.string.settings_agent_memory_add_title)
        is DriverMemoryDialogState.EditSlot -> stringResource(DRIVER_MEMORY_SLOT_LABELS.getValue(state.slot))
        is DriverMemoryDialogState.EditFact -> stringResource(R.string.settings_agent_memory_edit_title)
    }
    val showClearAction = (state is DriverMemoryDialogState.EditSlot && state.currentValue.isNotBlank()) ||
        state is DriverMemoryDialogState.EditFact

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { BydModalHeader(title = title, onClose = onDismiss) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state is DriverMemoryDialogState.Add) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BydSegmentedChip(
                            label = stringResource(R.string.settings_agent_memory_slot_free),
                            selected = selectedSlot == null,
                            onClick = { selectedSlot = null },
                        )
                        DriverMemory.Slot.entries.forEach { slot ->
                            BydSegmentedChip(
                                label = stringResource(DRIVER_MEMORY_SLOT_LABELS.getValue(slot)),
                                selected = selectedSlot == slot,
                                onClick = { selectedSlot = slot },
                            )
                        }
                    }
                }
                SettingsTextField(
                    label = stringResource(R.string.settings_agent_memory_field_label),
                    value = value,
                    onValueChange = { value = it },
                    keyboardType = KeyboardType.Text,
                    singleLine = false,
                )
            }
        },
        confirmButton = {
            BydPrimaryButton(
                text = stringResource(R.string.settings_agent_memory_save),
                enabled = value.trim().isNotEmpty(),
                onClick = {
                    val trimmed = value.trim()
                    when (state) {
                        is DriverMemoryDialogState.Add -> viewModel.addAgentFact(trimmed, selectedSlot)
                        is DriverMemoryDialogState.EditSlot -> viewModel.addAgentFact(trimmed, state.slot)
                        is DriverMemoryDialogState.EditFact -> viewModel.updateAgentFact(state.entry.id, trimmed)
                    }
                    onDismiss()
                },
            )
        },
        dismissButton = if (showClearAction) {
            {
                BydSecondaryButton(
                    text = stringResource(R.string.settings_agent_memory_forget_one),
                    onClick = {
                        when (state) {
                            is DriverMemoryDialogState.EditSlot -> viewModel.clearAgentSlot(state.slot)
                            is DriverMemoryDialogState.EditFact -> viewModel.forgetAgentFactById(state.entry.id)
                            is DriverMemoryDialogState.Add -> Unit
                        }
                        onDismiss()
                    },
                )
            }
        } else null,
    )
}

@Composable
private fun AssistantMoreRow(onClick: () -> Unit) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.cardSurfaceElevated,
        border = BorderStroke(1.dp, colors.cardBorder),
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
                tint = colors.textSecondary,
                modifier = Modifier.size(24.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_assistant_more_title),
                    color = colors.textPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.settings_assistant_more_hint),
                    color = colors.textMuted,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(24.dp),
            )
        }
    }
}
