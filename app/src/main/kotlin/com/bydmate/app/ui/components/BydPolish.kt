package com.bydmate.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.ui.theme.BydTheme

private val AccentBarWidth = 3.dp
private val AccentBarVerticalInset = 7.dp
private val WellShadowBandHeight = 4.dp
private val SpecularStrokeWidth = 1.dp
internal val CapsuleTouchTargetMin = 48.dp
private val CapsuleVisualPillMinHeight = 32.dp
private val CapsuleVisualPillMinWidth = 42.dp
private val CapsuleTrayVisualMinHeight = 38.dp
private val CapsuleTrayHorizontalPad = 3.dp

/**
 * Calm top-lit glass surface (Design System v5.2): vertical gradient, subtle neutral border,
 * crisp 1 dp top specular highlight, and optional left inner status bar / wash.
 * Uses pure canvas gradients (no blur RenderEffect), so frame times stay flat on Android 10 DiLink.
 */
fun Modifier.bydGlassSurface(
    cornerRadius: Dp = 12.dp,
    subtle: Boolean = false,
    accentBarColor: Color? = null,
    accentWash: Color? = null,
    borderOverride: Color? = null,
): Modifier = composed {
    val polish = BydTheme.polish
    val shape = RoundedCornerShape(cornerRadius)
    val topColor = if (subtle) polish.rowGlassTop else polish.glassTop
    val bottomColor = if (subtle) polish.rowGlassBottom else polish.glassBottom
    val borderColor = borderOverride ?: if (subtle) polish.rowGlassBorder else polish.glassBorder
    val highlightColor = if (subtle) polish.rowGlassHighlight else polish.glassHighlight

    this
        .clip(shape)
        .background(Brush.verticalGradient(listOf(topColor, bottomColor)), shape)
        .then(
            if (accentWash != null) {
                Modifier.background(
                    Brush.horizontalGradient(
                        0f to accentWash,
                        0.36f to Color.Transparent,
                    ),
                    shape,
                )
            } else {
                Modifier
            },
        )
        .border(1.dp, borderColor, shape)
        .drawWithContent {
            drawContent()
            val insetX = cornerRadius.toPx().coerceAtMost(size.width * 0.25f)
            val strokePx = SpecularStrokeWidth.toPx()
            if (size.width > insetX * 2f) {
                drawLine(
                    color = highlightColor,
                    start = Offset(insetX, strokePx * 0.5f),
                    end = Offset(size.width - insetX, strokePx * 0.5f),
                    strokeWidth = strokePx,
                )
            }
            if (accentBarColor != null) {
                val barW = AccentBarWidth.toPx()
                val vInset = AccentBarVerticalInset.toPx().coerceAtMost(size.height * 0.25f)
                val barH = (size.height - vInset * 2f).coerceAtLeast(0f)
                if (barH > 0f) {
                    drawRoundRect(
                        color = accentBarColor,
                        topLeft = Offset(0f, vInset),
                        size = Size(barW, barH),
                        cornerRadius = CornerRadius(barW, barW),
                    )
                }
            }
        }
}

/**
 * Recessed well surface for bars, cell voltage strips, inset blocks, and charts.
 * Draws the inset rim and subtle top inner shadow behind children so thin progress fills keep
 * their full visual height and contrast.
 */
fun Modifier.bydRecessedWell(
    cornerRadius: Dp = 10.dp,
    deep: Boolean = false,
): Modifier = composed {
    val polish = BydTheme.polish
    val shape = RoundedCornerShape(cornerRadius)
    val bgColor = if (deep) polish.wellTrack else polish.wellBackground

    this
        .clip(shape)
        .background(bgColor, shape)
        .drawWithContent {
            val radiusPx = cornerRadius.toPx().coerceAtMost(minOf(size.width, size.height) / 2f)
            val corner = CornerRadius(radiusPx, radiusPx)
            val strokePx = SpecularStrokeWidth.toPx()
            val halfStroke = strokePx * 0.5f
            drawRoundRect(
                color = polish.wellInnerHighlight,
                topLeft = Offset(halfStroke, halfStroke),
                size = Size(
                    (size.width - strokePx).coerceAtLeast(0f),
                    (size.height - strokePx).coerceAtLeast(0f),
                ),
                cornerRadius = corner,
                style = Stroke(strokePx),
            )
            val shadowH = WellShadowBandHeight.toPx().coerceAtMost(size.height * 0.45f)
            if (shadowH > 0f) {
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(polish.wellInnerShadow, Color.Transparent),
                        startY = 0f,
                        endY = shadowH,
                    ),
                    topLeft = Offset.Zero,
                    size = Size(size.width, shadowH),
                )
            }
            drawContent()
        }
}

/**
 * Recessed glass capsule tray grouping segmented filter or metric tabs.
 * Reserves a 48 dp vertical touch band (matching M3 FilterChip) while drawing a sleek 38 dp
 * visual capsule centered vertically so list/chart height stays unchanged.
 */
@Composable
fun BydCapsuleTray(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    val polish = BydTheme.polish
    Row(
        modifier = modifier
            .heightIn(min = CapsuleTouchTargetMin)
            .drawWithContent {
                val trayH = maxOf(
                    CapsuleTrayVisualMinHeight.toPx(),
                    size.height - (CapsuleTouchTargetMin - CapsuleTrayVisualMinHeight).toPx(),
                ).coerceAtMost(size.height)
                val topY = (size.height - trayH) / 2f
                val corner = CornerRadius(trayH / 2f, trayH / 2f)
                drawRoundRect(
                    color = polish.pillTray,
                    topLeft = Offset(0f, topY),
                    size = Size(size.width, trayH),
                    cornerRadius = corner,
                )
                val shadowH = WellShadowBandHeight.toPx().coerceAtMost(trayH * 0.35f)
                if (shadowH > 0f && trayH > 0f) {
                    val stop = (shadowH / trayH).coerceIn(0.01f, 0.35f)
                    drawRoundRect(
                        brush = Brush.verticalGradient(
                            0f to polish.wellInnerShadow,
                            stop to Color.Transparent,
                            1f to Color.Transparent,
                            startY = topY,
                            endY = topY + trayH,
                        ),
                        topLeft = Offset(0f, topY),
                        size = Size(size.width, trayH),
                        cornerRadius = corner,
                    )
                }
                drawRoundRect(
                    color = polish.wellInnerHighlight,
                    topLeft = Offset(0.5f, topY + 0.5f),
                    size = Size((size.width - 1f).coerceAtLeast(0f), (trayH - 1f).coerceAtLeast(0f)),
                    cornerRadius = corner,
                    style = Stroke(SpecularStrokeWidth.toPx()),
                )
                drawContent()
            }
            .padding(horizontal = CapsuleTrayHorizontalPad),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/**
 * Raised glass pill tab inside [BydCapsuleTray].
 * Reserves a 48x48 dp circular touch target while rendering a compact 32 dp visual pill.
 */
@Composable
fun BydCapsuleTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fontSize: TextUnit = 12.sp,
) {
    val colors = BydTheme.colors
    val polish = BydTheme.polish
    val textColor = when {
        !enabled -> colors.textMuted.copy(alpha = 0.4f)
        selected -> colors.accentGreen
        else -> colors.textSecondary
    }
    val visualPillModifier = if (selected && enabled) {
        Modifier
            .clip(CircleShape)
            .background(Brush.verticalGradient(listOf(polish.pillActiveTop, polish.pillActiveBottom)), CircleShape)
            .border(1.dp, polish.glassBorder, CircleShape)
            .drawWithContent {
                drawContent()
                val insetX = size.height * 0.35f
                val strokePx = SpecularStrokeWidth.toPx()
                if (size.width > insetX * 2f) {
                    drawLine(
                        color = polish.glassHighlight,
                        start = Offset(insetX, strokePx * 0.5f),
                        end = Offset(size.width - insetX, strokePx * 0.5f),
                        strokeWidth = strokePx,
                    )
                }
            }
    } else {
        Modifier.clip(CircleShape)
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .heightIn(min = CapsuleTouchTargetMin)
            .widthIn(min = CapsuleTouchTargetMin)
            .clip(CircleShape)
            .semantics { this.selected = selected }
            .clickable(enabled = enabled, role = Role.Tab, onClick = onClick),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = visualPillModifier
                .heightIn(min = CapsuleVisualPillMinHeight)
                .widthIn(min = CapsuleVisualPillMinWidth)
                .padding(horizontal = 13.dp, vertical = 4.dp),
        ) {
            Text(
                text = label,
                color = textColor,
                fontSize = fontSize,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
