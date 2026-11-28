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
import com.bydmate.app.voice.online.OnlineVoiceCatalog
import com.bydmate.app.voice.online.TtsRouter

/**
 * Reusable voice picker shared between the setup wizard's VOICE step and the manual Voice settings
 * page. Filters local voices by the top «Мужской / Женский» segmented switch and lists online
 * voices (Gemini, Seed, MiniMax) in the right column.
 */
@Composable
fun VoiceChooser(
    agentGender: String,
    selectedVoiceId: String,
    selectedSource: String,
    readyVoices: Set<String>,
    downloadProgress: Map<String, Int>,
    downloadFailed: Set<String>,
    minimaxKeySet: Boolean,
    onSelectGender: (String) -> Unit,
    onSelectOffline: (String) -> Unit,
    onSelectOnline: (String) -> Unit,
    onListenOffline: (String) -> Unit,
    onListenOnline: (String) -> Unit,
    modifier: Modifier = Modifier,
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
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SetupSectionCaption(stringResource(R.string.setup_voice_offline_heading))
                TtsVoiceCatalog.byGender(currentGender).forEach { voice ->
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
                        trailing = if (ready) {
                            {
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
                                    if (onDeleteOffline != null) {
                                        VoiceDeleteButton(
                                            onClick = {
                                                Trace.event(TraceArea.USER, "settings_voice_delete", "id" to voice.id)
                                                onDeleteOffline(voice.id)
                                            },
                                        )
                                    }
                                }
                            }
                        } else null,
                    )
                }
            }

            if (showOnline) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SetupSectionCaption(stringResource(R.string.setup_voice_online_heading))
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
                                enabled = true,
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
                            onlineVoiceSelection = onlineVoiceSelection,
                            onSelect = onSelectOnlineVoice,
                            onListen = onListenOnlineVoice,
                        )
                    }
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
                                enabled = true,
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
                            onlineVoiceSelection = onlineVoiceSelection,
                            onSelect = onSelectOnlineVoice,
                            onListen = onListenOnlineVoice,
                        )
                    }
                    SetupOptionCard(
                        title = "MiniMax",
                        description = stringResource(R.string.setup_voice_minimax_meta),
                        selected = selectedSource == "minimax",
                        enabled = minimaxKeySet,
                        centerVertically = true,
                        onClick = {
                            Trace.event(TraceArea.USER, "setup_voice_select", "id" to "minimax")
                            onSelectOnline("minimax")
                        },
                        trailing = {
                            VoicePlayButton(
                                enabled = minimaxKeySet,
                                onClick = {
                                    Trace.event(TraceArea.USER, "setup_voice_listen", "id" to "minimax")
                                    onListenOnline("minimax")
                                },
                            )
                        },
                    )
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

@Composable
private fun OnlineVoiceList(
    source: String,
    gender: TtsGender,
    onlineVoiceSelection: Map<String, String>,
    onSelect: (source: String, voiceId: String) -> Unit,
    onListen: (source: String, voiceId: String) -> Unit,
) {
    val voices = OnlineVoiceCatalog.voices(source, gender)
    val selectedId = OnlineVoiceCatalog.resolve(
        source,
        gender,
        onlineVoiceSelection[OnlineVoiceCatalog.prefKey(source, gender)],
    ).id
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
                        enabled = true,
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
