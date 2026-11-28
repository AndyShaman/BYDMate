package com.bydmate.app.ui.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary

/**
 * Live voice test panel on the final step of the setup wizard. Displays the suggested phrase,
 * what the assistant heard, and whether the reply succeeded.
 */
@Composable
fun TestPanel(
    heard: String?,
    answer: String?,
    ok: Boolean?,
    reason: String?,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(28.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(116.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            AccentGreen.copy(alpha = 0.85f),
                            Color(0xFF16A34A),
                            Color(0xFF14532D),
                        ),
                        center = Offset(44f, 38f),
                        radius = 120f,
                    ),
                ),
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SetupSectionCaption(stringResource(R.string.setup_test_say_heading))
            Text(
                text = stringResource(R.string.setup_test_sample_phrase),
                color = TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 29.sp,
            )

            if (ok == null && heard.isNullOrBlank()) {
                Text(
                    text = stringResource(R.string.setup_test_waiting),
                    color = TextSecondary,
                    fontSize = 16.sp,
                    lineHeight = 23.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            } else {
                if (!heard.isNullOrBlank()) {
                    SetupSectionCaption(
                        text = stringResource(R.string.setup_test_heard_heading),
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    Text(
                        text = heard,
                        color = TextPrimary,
                        fontSize = 17.sp,
                        lineHeight = 24.sp,
                    )
                }

                when (ok) {
                    true -> SetupStatusBanner(
                        icon = Icons.Outlined.CheckCircle,
                        title = stringResource(R.string.setup_test_ok),
                        subtitle = answer?.takeIf { it.isNotBlank() }?.let {
                            stringResource(R.string.setup_test_answer_quoted, it)
                        },
                        tone = SetupBannerTone.Positive,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    false -> SetupStatusBanner(
                        icon = Icons.Outlined.ErrorOutline,
                        title = reason?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.setup_test_failed_generic),
                        tone = SetupBannerTone.Error,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    null -> Unit
                }
            }
        }
    }
}
