package com.bydmate.app.ui.setup

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.voice.VoiceLanguage

/** Uppercase section caption matching the assistant setup mock. */
@Composable
fun SetupSectionCaption(
    text: String,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    Text(
        text = text.uppercase(),
        color = colors.textMuted,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.5.sp,
        modifier = modifier,
    )
}

/** Pill badge attached to an option card (e.g. «без интернета» or «рекомендуем»). */
@Composable
fun SetupBadge(
    text: String,
    highlighted: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val borderColor = if (highlighted) colors.accentGreen.copy(alpha = 0.5f) else colors.cardBorder
    val textColor = if (highlighted) colors.accentGreen else colors.textSecondary
    Text(
        text = text,
        color = textColor,
        fontSize = 12.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .border(1.dp, borderColor, RoundedCornerShape(99.dp))
            .padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

/** Radio-style selectable card used across the setup wizard and assistant settings pages. */
@Composable
fun SetupOptionCard(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    warning: String? = null,
    badge: String? = null,
    badgeHighlighted: Boolean = false,
    enabled: Boolean = true,
    disabledReason: String? = null,
    centerVertically: Boolean = false,
    extraContent: (@Composable ColumnScope.() -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = BydTheme.colors
    val borderColor = if (selected) colors.accentGreen else colors.cardBorder
    val bgColor = if (selected) colors.accentGreenBg else colors.navyMid
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = bgColor,
        border = BorderStroke(1.5.dp, borderColor),
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = if (centerVertically) Alignment.CenterVertically else Alignment.Top,
        ) {
            SetupRadioDot(
                selected = selected,
                modifier = if (centerVertically) Modifier else Modifier.padding(top = 2.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        color = colors.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (badge != null) {
                        SetupBadge(text = badge, highlighted = badgeHighlighted)
                    }
                }
                if (!enabled && disabledReason != null) {
                    Text(
                        text = disabledReason,
                        color = colors.textSecondary,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                    )
                } else {
                    if (description != null) {
                        Text(
                            text = description,
                            color = colors.textSecondary,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                        )
                    }
                    if (warning != null) {
                        Text(
                            text = warning,
                            color = colors.socYellow,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                        )
                    }
                }
                if (extraContent != null) {
                    extraContent()
                }
            }
            if (trailing != null) {
                trailing()
            }
        }
    }
}

@Composable
private fun SetupRadioDot(
    selected: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    Box(
        modifier = modifier
            .size(22.dp)
            .border(
                width = if (selected) 7.dp else 2.dp,
                color = if (selected) colors.accentGreen else colors.textMuted,
                shape = CircleShape,
            ),
    )
}

enum class SetupBannerTone { Positive, Neutral, Warning, Error }

/** Compact status banner matching the mock's highlighted result/info cards. */
@Composable
fun SetupStatusBanner(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    tone: SetupBannerTone = SetupBannerTone.Positive,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = BydTheme.colors
    val (border, bg, tint) = when (tone) {
        SetupBannerTone.Positive -> Triple(colors.accentGreen, colors.accentGreenBg, colors.accentGreen)
        SetupBannerTone.Neutral -> Triple(colors.cardBorder, colors.navyMid, colors.textSecondary)
        SetupBannerTone.Warning -> Triple(colors.socYellowBorder, colors.socYellowBg, colors.socYellow)
        SetupBannerTone.Error -> Triple(colors.socRedBorder, colors.socRedBg, colors.socRed)
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = bg,
        border = BorderStroke(1.5.dp, border),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    color = colors.textPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        color = colors.textSecondary,
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                    )
                }
            }
            if (trailing != null) {
                trailing()
            }
        }
    }
}

@Composable
fun SetupPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = BydTheme.colors
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.accentGreen,
            contentColor = colors.onAccent,
            disabledContainerColor = colors.accentGreen.copy(alpha = 0.3f),
            disabledContentColor = colors.onAccent.copy(alpha = 0.6f),
        ),
        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 12.dp),
        modifier = modifier.heightIn(min = 52.dp),
    ) {
        Text(
            text = text,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SetupSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val colors = BydTheme.colors
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.cardSurfaceElevated,
            contentColor = colors.textPrimary,
            disabledContainerColor = colors.cardSurfaceElevated.copy(alpha = 0.5f),
            disabledContentColor = colors.textMuted,
        ),
        border = BorderStroke(1.dp, colors.cardBorder),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.padding(end = 8.dp).size(24.dp),
            )
        }
        Text(
            text = text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SetupGhostButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = BydTheme.colors
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, colors.cardBorder),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = colors.textSecondary,
            disabledContentColor = colors.textMuted,
        ),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
        modifier = modifier.heightIn(min = 48.dp),
    ) {
        Text(
            text = text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 10-language option grid shared between the wizard's LANGUAGE step and the manual Assistant
 * language page. Uses 3 columns by default and wraps to 2 columns at font scale >= 1.25.
 */
@Composable
fun VoiceLanguageGrid(
    selectedCode: String,
    onChoose: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val columns = if (LocalDensity.current.fontScale >= 1.25f) 2 else 3
    val offlineBadge = stringResource(R.string.setup_mode_offline_badge)
    val onlineBadge = stringResource(R.string.setup_lang_online_badge)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        VoiceLanguage.entries.chunked(columns).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                row.forEach { lang ->
                    SetupOptionCard(
                        title = lang.nativeName,
                        badge = if (lang.offline) offlineBadge else onlineBadge,
                        badgeHighlighted = lang.offline,
                        selected = lang.code == selectedCode,
                        centerVertically = true,
                        onClick = { onChoose(lang.code) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
                repeat(columns - row.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

/** Masks an API key keeping the first 8 and last 4 characters visible when long enough. */
internal fun maskApiKey(key: String): String {
    val trimmed = key.trim()
    return when {
        trimmed.length > 14 -> "${trimmed.take(8)}••••${trimmed.takeLast(4)}"
        trimmed.length > 6 -> "${trimmed.take(4)}••••"
        trimmed.isNotEmpty() -> "••••"
        else -> ""
    }
}
