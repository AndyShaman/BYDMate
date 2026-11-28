package com.bydmate.app.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.settings.SpaceShortfall
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.NavyMid
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary
import com.bydmate.app.voice.GigaAmModelManager

/**
 * Reusable speech-recognition download panel shared between the setup wizard's RECOGNITION step
 * and manual settings. Mirrors the existing GigaAM phase and space-shortfall reporting.
 */
@Composable
fun RecognitionPanel(
    ready: Boolean,
    downloadProgress: Int,
    downloadPhase: GigaAmModelManager.Phase?,
    downloadFailed: Boolean,
    spaceShortfall: SpaceShortfall?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val downloading = downloadProgress >= 0

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = stringResource(R.string.setup_asr_desc),
            color = TextPrimary,
            fontSize = 17.sp,
            lineHeight = 24.sp,
        )

        when {
            downloading -> {
                LinearProgressIndicator(
                    progress = { (downloadProgress / 100f).coerceIn(0f, 1f) },
                    color = AccentGreen,
                    trackColor = NavyMid,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp)),
                )
                val phaseRes = when (downloadPhase) {
                    GigaAmModelManager.Phase.UNPACK -> R.string.settings_voice_model_unpacking
                    else -> R.string.settings_voice_model_downloading
                }
                Text(
                    text = stringResource(phaseRes, downloadProgress),
                    color = TextSecondary,
                    fontSize = 15.sp,
                )
                SetupStatusBanner(
                    icon = Icons.Outlined.Info,
                    title = stringResource(R.string.setup_asr_background_hint),
                    tone = SetupBannerTone.Neutral,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            ready -> {
                SetupStatusBanner(
                    icon = Icons.Outlined.CheckCircle,
                    title = stringResource(R.string.setup_asr_done),
                    subtitle = stringResource(R.string.settings_asr_gigaam_ready),
                    tone = SetupBannerTone.Positive,
                )
            }
            downloadFailed -> {
                val errorText = if (spaceShortfall != null) {
                    stringResource(
                        R.string.settings_asr_gigaam_no_space,
                        spaceShortfall.requiredMb,
                        spaceShortfall.availableMb,
                    )
                } else {
                    stringResource(R.string.settings_asr_gigaam_download_failed)
                }
                SetupStatusBanner(
                    icon = Icons.Outlined.ErrorOutline,
                    title = errorText,
                    tone = SetupBannerTone.Error,
                    trailing = {
                        SetupSecondaryButton(
                            text = stringResource(R.string.setup_asr_retry),
                            onClick = {
                                Trace.event(TraceArea.USER, "setup_asr_retry")
                                onRetry()
                            },
                        )
                    },
                )
            }
            else -> {
                SetupSecondaryButton(
                    text = stringResource(R.string.setup_asr_retry),
                    onClick = {
                        Trace.event(TraceArea.USER, "setup_asr_retry")
                        onRetry()
                    },
                )
            }
        }
    }
}
