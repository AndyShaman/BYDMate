package com.bydmate.app.ui.setup

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.RadioButtonChecked
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.cluster.DEFAULT_VOICE_KEYCODE
import com.bydmate.app.cluster.isFirmwareMediaTrackKey
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.automation.steeringKeyLabel
import com.bydmate.app.ui.settings.LearnUiState
import com.bydmate.app.ui.settings.rememberSteeringKeyLearner
import com.bydmate.app.ui.theme.BydTheme

/**
 * Reusable inline steering-wheel button learning panel backed by [rememberSteeringKeyLearner].
 * Also handles the microphone permission prompt when [micNeeded] is true.
 */
@Composable
fun ButtonLearnPanel(
    currentKeycode: Int,
    occupiedReason: (Int) -> String?,
    onSaveKey: (Int, Set<Int>) -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    micNeeded: Boolean = false,
    onMicPermission: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val colors = BydTheme.colors
    val learner = rememberSteeringKeyLearner(
        active = active,
        continuous = true,
        captureCompanions = true,
        timeoutMs = null,
        occupiedReason = occupiedReason,
        onCaptured = { code, companions ->
            Trace.event(TraceArea.USER, "setup_btn_capture", "code" to code)
            onSaveKey(code, companions)
        },
    )

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        Trace.event(TraceArea.USER, "setup_mic_perm", "granted" to granted)
        onMicPermission(granted)
    }

    var askedMicOnce by remember { mutableStateOf(false) }
    LaunchedEffect(micNeeded) {
        if (micNeeded && !askedMicOnce) {
            askedMicOnce = true
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(28.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DashedLearnRing(modifier = Modifier.size(136.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = stringResource(R.string.setup_btn_prompt),
                    color = colors.textPrimary,
                    fontSize = 17.sp,
                    lineHeight = 24.sp,
                )

                when (val s = learner.state) {
                    is LearnUiState.Captured -> {
                        val name = steeringKeyLabel(context, s.keyCode)
                        val note = if (isFirmwareMediaTrackKey(s.keyCode)) {
                            "${stringResource(R.string.setup_btn_remembered)} ${stringResource(R.string.learn_button_media_track_hint)}"
                        } else {
                            stringResource(R.string.setup_btn_remembered)
                        }
                        SetupStatusBanner(
                            icon = Icons.Outlined.CheckCircle,
                            title = name,
                            subtitle = note,
                            tone = SetupBannerTone.Positive,
                        )
                    }
                    is LearnUiState.Rejected -> {
                        SetupStatusBanner(
                            icon = Icons.Outlined.ErrorOutline,
                            title = stringResource(R.string.learn_button_rejected),
                            subtitle = steeringKeyLabel(context, s.keyCode),
                            tone = SetupBannerTone.Error,
                        )
                    }
                    is LearnUiState.Occupied -> {
                        SetupStatusBanner(
                            icon = Icons.Outlined.ErrorOutline,
                            title = s.reason,
                            subtitle = "${steeringKeyLabel(context, s.keyCode)} (${s.keyCode})",
                            tone = SetupBannerTone.Warning,
                        )
                    }
                    LearnUiState.Waiting, LearnUiState.TimedOut -> {
                        val effectiveCode = if (currentKeycode == 0) DEFAULT_VOICE_KEYCODE else currentKeycode
                        SetupStatusBanner(
                            icon = Icons.Outlined.RadioButtonChecked,
                            title = steeringKeyLabel(context, effectiveCode),
                            subtitle = stringResource(R.string.setup_btn_current_label),
                            tone = SetupBannerTone.Neutral,
                        )
                    }
                }
            }
        }

        if (micNeeded) {
            SetupStatusBanner(
                icon = Icons.Outlined.MicOff,
                title = stringResource(R.string.setup_btn_mic_needed),
                tone = SetupBannerTone.Warning,
                trailing = {
                    SetupPrimaryButton(
                        text = stringResource(R.string.setup_btn_mic_allow),
                        onClick = {
                            Trace.event(TraceArea.USER, "setup_mic_retry")
                            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        },
                    )
                },
            )
        }
    }
}

@Composable
private fun DashedLearnRing(modifier: Modifier = Modifier) {
    val colors = BydTheme.colors
    val ringColor = colors.accentGreen.copy(alpha = 0.6f)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = 3.dp.toPx()
            drawCircle(
                color = ringColor,
                radius = (minOf(size.width, size.height) - strokePx) / 2f,
                style = Stroke(
                    width = strokePx,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f),
                ),
            )
        }
        Icon(
            imageVector = Icons.Outlined.RadioButtonChecked,
            contentDescription = null,
            tint = colors.accentGreen,
            modifier = Modifier.size(24.dp),
        )
    }
}
