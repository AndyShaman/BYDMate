package com.bydmate.app.ui.setup

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.CardBorder
import com.bydmate.app.ui.theme.CardSurface
import com.bydmate.app.ui.theme.NavyDark
import com.bydmate.app.ui.theme.NavyMid
import com.bydmate.app.ui.theme.SocRed
import com.bydmate.app.ui.theme.TextMuted
import com.bydmate.app.ui.theme.TextSecondary
import com.bydmate.app.voice.TtsGender
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter

private const val MINIMAX_SOURCE = "minimax"

/** TTS source tiles available for [language] and [gender], in VoiceChooser display order. */
fun ttsSourcesFor(language: VoiceLanguage, gender: TtsGender): List<String> = buildList {
    if (TtsVoiceCatalog.byGender(gender, language).isNotEmpty()) {
        add(TtsRouter.OFFLINE)
    }
    if (OnlineVoiceCatalog.voices(OnlineVoiceCatalog.GEMINI, gender, language).isNotEmpty()) {
        add(OnlineVoiceCatalog.GEMINI)
    }
    if (OnlineVoiceCatalog.voices(OnlineVoiceCatalog.SEED, gender, language).isNotEmpty()) {
        add(OnlineVoiceCatalog.SEED)
    }
    if (OnlineVoiceCatalog.supports(MINIMAX_SOURCE, language)) {
        add(MINIMAX_SOURCE)
    }
}

/**
 * Whether the preview listen button for an online TTS [source] can play audio right now:
 * Gemini and Seed have packaged Russian samples (no key needed); other languages synthesize live
 * through OpenRouter. MiniMax always synthesizes live and requires the MiniMax key.
 */
fun onlinePreviewAvailable(
    source: String,
    language: VoiceLanguage,
    openRouterKeySet: Boolean,
    minimaxKeySet: Boolean,
): Boolean = when (source) {
    OnlineVoiceCatalog.GEMINI, OnlineVoiceCatalog.SEED ->
        language == VoiceLanguage.RU || openRouterKeySet
    MINIMAX_SOURCE -> minimaxKeySet
    else -> false
}

/**
 * Reusable voice picker shared between the setup wizard's VOICE step and the manual Voice settings
 * page. Filters local and online voices by [voiceLanguage] and the top «Мужской / Женский» switch.
 */
@Composable
fun VoiceChooser(
    agentGender: String,
    selectedVoiceId: String,
    selectedSource: String,
    readyVoices: Set<String>,
    downloadProgress: Map<String, Int>,
    downloadFailed: Set<String>,
    openRouterKeySet: Boolean,
    minimaxKeySet: Boolean,
    onSelectGender: (String) -> Unit,
    onSelectOffline: (String) -> Unit,
    onSelectOnline: (String) -> Unit,
    onListenOffline: (String) -> Unit,
    onListenOnline: (String) -> Unit,
    modifier: Modifier = Modifier,
    voiceLanguage: VoiceLanguage = VoiceLanguage.RU,
    // Settings pass this so a downloaded local voice can be removed; the wizard leaves it null.
    onDeleteOffline: ((String) -> Unit)? = null,
    // Wizard in OFFLINE mode hides the online column so the user stays on local voices.
    showOnline: Boolean = true,
    // Settings pass true so Gemini / Seed open their per-gender voice list below the selected tile.
    showOnlineVoicePicker: Boolean = false,
    onlineVoiceSelection: Map<String, String> = emptyMap(),
    onSelectOnlineVoice: (source: String, voiceId: String) -> Unit = { _, _ -> },
    onListenOnlineVoice: (source: String, voiceId: String) -> Unit = { _, _ -> },
) {
    val isFemale = agentGender == "f"
    val currentGender = if (isFemale) TtsGender.FEMALE else TtsGender.MALE
    val availableSources = ttsSourcesFor(voiceLanguage, currentGender)
    val offlineVoices = TtsVoiceCatalog.byGender(currentGender, voiceLanguage)
    val showOfflineCol = TtsRouter.OFFLINE in availableSources
    val showGemini = OnlineVoiceCatalog.GEMINI in availableSources
    val showSeed = OnlineVoiceCatalog.SEED in availableSources
    val showMinimax = MINIMAX_SOURCE in availableSources
    val showOnlineCol = showOnline && (showGemini || showSeed || showMinimax)
    val genderWord = stringResource(
        if (isFemale) R.string.setup_voice_gender_word_female
        else R.string.setup_voice_gender_word_male,
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        GenderSegmentedSwitch(
            selectedFemale = isFemale,
            onSelect = { female ->
                val code = if (female) "f" else "m"
                Trace.event(TraceArea.USER, "setup_voice_gender", "g" to code)
                onSelectGender(code)
            },
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.Top,
        ) {
            if (showOfflineCol) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SetupSectionCaption(stringResource(R.string.setup_voice_offline_heading))
                    offlineVoices.forEach { voice ->
                        val ready = voice.id in readyVoices
                        val progress = downloadProgress[voice.id]
                        val failed = voice.id in downloadFailed
                        SetupOptionCard(
                            title = stringResource(voice.labelRes),
                            description = stringResource(R.string.setup_voice_local_meta, genderWord, voice.sizeMb),
                            selected = selectedSource == TtsRouter.OFFLINE && selectedVoiceId == voice.id,
                            centerVertically = true,
                            onClick = {
                                Trace.event(TraceArea.USER, "setup_voice_select", "id" to voice.id)
                                onSelectOffline(voice.id)
                            },
                            extraContent = if (progress != null || failed) {
                                {
                                    if (progress != null) {
                                        LinearProgressIndicator(
                                            progress = { (progress / 100f).coerceIn(0f, 1f) },
                                            color = AccentGreen,
                                            trackColor = CardSurface,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 6.dp)
                                                .height(6.dp)
                                                .clip(RoundedCornerShape(3.dp)),
                                        )
                                        Text(
                                            text = stringResource(R.string.settings_voice_model_downloading, progress),
                                            color = TextSecondary,
                                            fontSize = 12.sp,
                                        )
                                    } else if (failed) {
                                        Text(
                                            text = stringResource(R.string.setup_voice_download_failed),
                                            color = SocRed,
                                            fontSize = 12.sp,
                                        )
                                    }
                                }
                            } else null,
                            trailing = {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    VoicePlayButton(
                                        enabled = true,
                                        onClick = {
                                            Trace.event(TraceArea.USER, "setup_voice_listen", "id" to voice.id)
                                            onListenOffline(voice.id)
                                        },
                                    )
                                    if (ready && onDeleteOffline != null) {
                                        VoiceDeleteButton(
                                            onClick = {
                                                Trace.event(TraceArea.USER, "settings_voice_delete", "id" to voice.id)
                                                onDeleteOffline(voice.id)
                                            },
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
            }

            if (showOnlineCol) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SetupSectionCaption(stringResource(R.string.setup_voice_online_heading))
                    if (showGemini) {
                        val geminiPreview = onlinePreviewAvailable(
                            OnlineVoiceCatalog.GEMINI,
                            voiceLanguage,
                            openRouterKeySet = openRouterKeySet,
                            minimaxKeySet = minimaxKeySet,
                        )
                        SetupOptionCard(
                            title = "Gemini",
                            description = stringResource(R.string.setup_voice_gemini_meta),
                            selected = selectedSource == OnlineVoiceCatalog.GEMINI,
                            centerVertically = true,
                            onClick = {
                                Trace.event(TraceArea.USER, "setup_voice_select", "id" to OnlineVoiceCatalog.GEMINI)
                                onSelectOnline(OnlineVoiceCatalog.GEMINI)
                            },
                            trailing = {
                                VoicePlayButton(
                                    enabled = geminiPreview,
                                    onClick = {
                                        Trace.event(TraceArea.USER, "setup_voice_listen", "id" to OnlineVoiceCatalog.GEMINI)
                                        onListenOnline(OnlineVoiceCatalog.GEMINI)
                                    },
                                )
                            },
                        )
                        if (showOnlineVoicePicker && selectedSource == OnlineVoiceCatalog.GEMINI) {
                            OnlineVoiceList(
                                source = OnlineVoiceCatalog.GEMINI,
                                gender = currentGender,
                                language = voiceLanguage,
                                onlineVoiceSelection = onlineVoiceSelection,
                                previewEnabled = geminiPreview,
                                onSelect = onSelectOnlineVoice,
                                onListen = onListenOnlineVoice,
                            )
                        }
                    }
                    if (showSeed) {
                        val seedPreview = onlinePreviewAvailable(
                            OnlineVoiceCatalog.SEED,
                            voiceLanguage,
                            openRouterKeySet = openRouterKeySet,
                            minimaxKeySet = minimaxKeySet,
                        )
                        SetupOptionCard(
                            title = "Seed",
                            description = stringResource(R.string.setup_voice_gemini_meta),
                            selected = selectedSource == OnlineVoiceCatalog.SEED,
                            centerVertically = true,
                            onClick = {
                                Trace.event(TraceArea.USER, "setup_voice_select", "id" to OnlineVoiceCatalog.SEED)
                                onSelectOnline(OnlineVoiceCatalog.SEED)
                            },
                            trailing = {
                                VoicePlayButton(
                                    enabled = seedPreview,
                                    onClick = {
                                        Trace.event(TraceArea.USER, "setup_voice_listen", "id" to OnlineVoiceCatalog.SEED)
                                        onListenOnline(OnlineVoiceCatalog.SEED)
                                    },
                                )
                            },
                        )
                        if (showOnlineVoicePicker && selectedSource == OnlineVoiceCatalog.SEED) {
                            OnlineVoiceList(
                                source = OnlineVoiceCatalog.SEED,
                                gender = currentGender,
                                language = voiceLanguage,
                                onlineVoiceSelection = onlineVoiceSelection,
                                previewEnabled = seedPreview,
                                onSelect = onSelectOnlineVoice,
                                onListen = onListenOnlineVoice,
                            )
                        }
                    }
                    if (showMinimax) {
                        val minimaxPreview = onlinePreviewAvailable(
                            MINIMAX_SOURCE,
                            voiceLanguage,
                            openRouterKeySet = openRouterKeySet,
                            minimaxKeySet = minimaxKeySet,
                        )
                        SetupOptionCard(
                            title = "MiniMax",
                            description = stringResource(R.string.setup_voice_minimax_meta),
                            selected = selectedSource == MINIMAX_SOURCE,
                            enabled = minimaxKeySet,
                            centerVertically = true,
                            onClick = {
                                Trace.event(TraceArea.USER, "setup_voice_select", "id" to MINIMAX_SOURCE)
                                onSelectOnline(MINIMAX_SOURCE)
                            },
                            trailing = {
                                VoicePlayButton(
                                    enabled = minimaxPreview,
                                    onClick = {
                                        Trace.event(TraceArea.USER, "setup_voice_listen", "id" to MINIMAX_SOURCE)
                                        onListenOnline(MINIMAX_SOURCE)
                                    },
                                )
                            },
                        )
                    }
                    if (showOfflineCol) {
                        Text(
                            text = stringResource(R.string.setup_voice_offline_fallback),
                            color = TextSecondary,
                            fontSize = 14.sp,
                            lineHeight = 19.sp,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OnlineVoiceList(
    source: String,
    gender: TtsGender,
    language: VoiceLanguage,
    onlineVoiceSelection: Map<String, String>,
    previewEnabled: Boolean,
    onSelect: (source: String, voiceId: String) -> Unit,
    onListen: (source: String, voiceId: String) -> Unit,
) {
    val voices = OnlineVoiceCatalog.voices(source, gender, language)
    val selectedId = OnlineVoiceCatalog.resolve(
        source,
        gender,
        onlineVoiceSelection[OnlineVoiceCatalog.prefKey(source, gender)],
        language,
    )?.id
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        voices.forEach { voice ->
            val label = voice.labelRes?.let { stringResource(it) } ?: voice.id
            SetupOptionCard(
                title = label,
                selected = voice.id == selectedId,
                centerVertically = true,
                onClick = {
                    Trace.event(TraceArea.USER, "settings_online_voice_select", "src" to source, "id" to voice.id)
                    onSelect(source, voice.id)
                },
                trailing = {
                    VoicePlayButton(
                        enabled = previewEnabled,
                        onClick = {
                            Trace.event(TraceArea.USER, "settings_online_voice_listen", "src" to source, "id" to voice.id)
                            onListen(source, voice.id)
                        },
                    )
                },
            )
        }
    }
}

@Composable
private fun GenderSegmentedSwitch(
    selectedFemale: Boolean,
    onSelect: (Boolean) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = NavyMid,
        border = BorderStroke(1.dp, CardBorder),
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            GenderSegment(
                label = stringResource(R.string.settings_agent_gender_male),
                selected = !selectedFemale,
                onClick = { onSelect(false) },
            )
            GenderSegment(
                label = stringResource(R.string.settings_agent_gender_female),
                selected = selectedFemale,
                onClick = { onSelect(true) },
            )
        }
    }
}

@Composable
private fun GenderSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) AccentGreen else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        Text(
            text = label,
            color = if (selected) NavyDark else TextSecondary,
            fontSize = 15.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun VoiceDeleteButton(onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(48.dp)
            .border(1.dp, CardBorder, CircleShape),
    ) {
        Icon(
            imageVector = Icons.Outlined.Delete,
            contentDescription = stringResource(R.string.setup_voice_delete_cd),
            tint = SocRed,
            modifier = Modifier.size(24.dp),
        )
    }
}

@Composable
private fun VoicePlayButton(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(48.dp)
            .border(1.dp, if (enabled) CardBorder else CardBorder.copy(alpha = 0.4f), CircleShape),
    ) {
        Icon(
            imageVector = Icons.Filled.PlayArrow,
            contentDescription = stringResource(R.string.setup_voice_listen_cd),
            tint = if (enabled) AccentGreen else TextMuted,
            modifier = Modifier.size(24.dp),
        )
    }
}
