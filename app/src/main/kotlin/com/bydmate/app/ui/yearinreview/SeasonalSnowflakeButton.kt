@file:Suppress("MatchingDeclarationName") // SeasonalBadgeConfig paired with the SeasonalSnowflakeButton composable

package com.bydmate.app.ui.yearinreview

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.seasonalBadgeColors
import kotlin.math.cos
import kotlin.math.sin

/** Pluggable display configuration for the seasonal Dashboard entry badge. */
@Immutable
data class SeasonalBadgeConfig(
    val label: String = "2026",
    val isVisible: Boolean = true,
)

private const val SHIMMER_DURATION_MS = 2800
private const val SNOWFLAKE_BRANCHES = 6
private const val BRANCH_STEP_DEG = 60.0
private const val BRANCH_START_DEG = -90.0
private const val BARB_ANGLE_OFFSET_DEG = 42.0
private const val OUTER_RADIUS_FRACTION = 0.46f
private const val INNER_HEX_RADIUS_FRACTION = 0.23f
private const val BARB_ORIGIN_FRACTION = 0.62f
private const val BARB_LENGTH_FRACTION = 0.27f

/**
 * Approved Variant 2B seasonal snowflake button pinned to top-left of the Dashboard hero column.
 * Shimmer pulse is read strictly inside cached draw scopes so animation causes zero recompositions
 * and zero per-frame Brush/Path allocations.
 */
@Composable
fun SeasonalSnowflakeButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    config: SeasonalBadgeConfig = SeasonalBadgeConfig(),
) {
    if (!config.isVisible) return

    val badgeColors = seasonalBadgeColors(BydTheme.colors.isLight)
    val baseCd = stringResource(R.string.yir_badge_cd)
    val cd = if (config.label.isNotBlank() && !baseCd.contains(config.label, ignoreCase = true)) {
        "$baseCd (${config.label})"
    } else {
        baseCd
    }

    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val pulseState = if (lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) {
        val infiniteTransition = rememberInfiniteTransition(label = "seasonal_badge_shimmer")
        infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = SHIMMER_DURATION_MS, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "seasonal_badge_pulse",
        )
    } else {
        remember { mutableFloatStateOf(0.5f) }
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .widthIn(min = 48.dp)
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(14.dp))
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = cd
            }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 4.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(40.dp)
                .drawWithCache {
                    val radius = size.minDimension / 2f
                    val strokePx = 1.dp.toPx()
                    val haloRadius = radius * 1.12f
                    val circleRadius = radius - strokePx * 0.5f
                    val centerOffset = Offset(size.width / 2f, size.height / 2f)
                    val haloBrush = Brush.radialGradient(
                        colors = listOf(badgeColors.halo, Color.Transparent),
                        center = centerOffset,
                        radius = haloRadius,
                    )
                    val borderStroke = Stroke(width = strokePx)
                    onDrawBehind {
                        val pulse = pulseState.value
                        drawCircle(
                            brush = haloBrush,
                            radius = haloRadius,
                            center = centerOffset,
                            alpha = (0.45f + 0.55f * pulse).coerceIn(0f, 1f),
                        )
                        drawCircle(
                            color = badgeColors.circleFill,
                            radius = circleRadius,
                            center = centerOffset,
                        )
                        val borderAlpha = (badgeColors.circleBorder.alpha * (0.78f + 0.22f * pulse)).coerceIn(0f, 1f)
                        drawCircle(
                            color = badgeColors.circleBorder.copy(alpha = borderAlpha),
                            radius = circleRadius,
                            center = centerOffset,
                            style = borderStroke,
                        )
                    }
                },
        ) {
            Spacer(
                modifier = Modifier
                    .size(22.dp)
                    .drawWithCache {
                        val geometry = buildSnowflakeGeometry(size = size, strokePx = 1.45.dp.toPx())
                        onDrawBehind {
                            val pulse = pulseState.value
                            val branchColor = badgeColors.snowflake.copy(
                                alpha = (0.86f + 0.14f * pulse).coerceIn(0f, 1f),
                            )
                            geometry.mainLines.forEach { (start, end) ->
                                drawLine(
                                    color = branchColor,
                                    start = start,
                                    end = end,
                                    strokeWidth = geometry.mainStrokePx,
                                    cap = StrokeCap.Round,
                                )
                            }
                            geometry.barbLines.forEach { (start, end) ->
                                drawLine(
                                    color = branchColor,
                                    start = start,
                                    end = end,
                                    strokeWidth = geometry.barbStrokePx,
                                    cap = StrokeCap.Round,
                                )
                            }
                            drawPath(
                                path = geometry.hexPath,
                                color = branchColor,
                                style = geometry.hexStroke,
                            )
                        }
                    },
            )
        }
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = config.label,
            color = badgeColors.label,
            fontSize = 11.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.4.sp,
            maxLines = 1,
        )
    }
}

private class SnowflakeGeometry(
    val hexPath: Path,
    val mainLines: List<Pair<Offset, Offset>>,
    val barbLines: List<Pair<Offset, Offset>>,
    val mainStrokePx: Float,
    val barbStrokePx: Float,
    val hexStroke: Stroke,
)

private fun buildSnowflakeGeometry(size: Size, strokePx: Float): SnowflakeGeometry {
    val centerX = size.width / 2f
    val centerY = size.height / 2f
    val outerR = size.minDimension * OUTER_RADIUS_FRACTION
    val innerR = outerR * INNER_HEX_RADIUS_FRACTION
    val barbOriginR = outerR * BARB_ORIGIN_FRACTION
    val barbLen = outerR * BARB_LENGTH_FRACTION

    val hexPath = Path()
    val mainLines = ArrayList<Pair<Offset, Offset>>(SNOWFLAKE_BRANCHES)
    val barbLines = ArrayList<Pair<Offset, Offset>>(SNOWFLAKE_BRANCHES * 2)

    for (i in 0 until SNOWFLAKE_BRANCHES) {
        val deg = BRANCH_START_DEG + i * BRANCH_STEP_DEG
        val rad = Math.toRadians(deg)
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()

        val inner = Offset(centerX + cosA * innerR, centerY + sinA * innerR)
        val outer = Offset(centerX + cosA * outerR, centerY + sinA * outerR)
        if (i == 0) hexPath.moveTo(inner.x, inner.y) else hexPath.lineTo(inner.x, inner.y)
        mainLines += inner to outer

        val barbStart = Offset(centerX + cosA * barbOriginR, centerY + sinA * barbOriginR)
        barbLines += barbStart to offsetAt(barbStart, deg - BARB_ANGLE_OFFSET_DEG, barbLen)
        barbLines += barbStart to offsetAt(barbStart, deg + BARB_ANGLE_OFFSET_DEG, barbLen)
    }
    hexPath.close()

    return SnowflakeGeometry(
        hexPath = hexPath,
        mainLines = mainLines,
        barbLines = barbLines,
        mainStrokePx = strokePx,
        barbStrokePx = strokePx * 0.9f,
        hexStroke = Stroke(width = strokePx * 0.85f),
    )
}

private fun offsetAt(start: Offset, angleDeg: Double, length: Float): Offset {
    val rad = Math.toRadians(angleDeg)
    return Offset(
        x = start.x + cos(rad).toFloat() * length,
        y = start.y + sin(rad).toFloat() * length,
    )
}
