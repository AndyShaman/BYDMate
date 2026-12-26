package com.bydmate.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.domain.BatteryThresholds
import com.bydmate.app.ui.theme.BydColors
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.DarkBydColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

// -- Helper functions --

fun socColor(soc: Int, colors: BydColors = DarkBydColors): Color = when {
    soc < BatteryThresholds.SOC_CRIT -> colors.socRed
    soc < BatteryThresholds.SOC_WARN -> colors.socYellow
    else -> colors.socGreen
}

data class ConsumptionThresholds(val good: Double, val bad: Double) {
    companion object {
        val Default = ConsumptionThresholds(good = 20.0, bad = 30.0)
    }
}

// Provided by MainActivity / WidgetController from SettingsRepository so user-edited
// thresholds in Settings actually recolor every screen and the floating widget.
val LocalConsumptionThresholds = compositionLocalOf { ConsumptionThresholds.Default }

// Pure helper — testable without Compose runtime.
fun consumptionColor(
    kwhPer100km: Double,
    good: Double,
    bad: Double,
    colors: BydColors = DarkBydColors,
): Color = when {
    kwhPer100km < good -> colors.consumptionGood
    kwhPer100km <= bad -> colors.consumptionMid
    else -> colors.consumptionBad
}

// Composable overload — reads thresholds and theme colors from CompositionLocals so existing
// `consumptionColor(value)` callsites pick up user-configured thresholds and active theme.
@Composable
@ReadOnlyComposable
fun consumptionColor(kwhPer100km: Double): Color {
    val t = LocalConsumptionThresholds.current
    return consumptionColor(kwhPer100km, t.good, t.bad, BydTheme.colors)
}

fun formatTime(ts: Long): String {
    val sdf = SimpleDateFormat("HH:mm", Locale.getDefault())
    return sdf.format(Date(ts))
}

/** [datePattern] is the per-locale short date (see `trip_row_date_pattern`), e.g. `dd.MM`. */
fun formatDateTime(ts: Long, datePattern: String = "dd.MM"): String {
    val sdf = SimpleDateFormat("$datePattern  HH:mm", Locale.getDefault())
    return sdf.format(Date(ts))
}

fun formatDuration(context: android.content.Context, startTs: Long, endTs: Long): String {
    val durationMs = endTs - startTs
    val hours = TimeUnit.MILLISECONDS.toHours(durationMs)
    val minutes = TimeUnit.MILLISECONDS.toMinutes(durationMs) % 60
    return if (hours > 0) context.getString(R.string.common_duration_hours_minutes, hours.toInt(), minutes.toInt())
    else context.getString(R.string.common_duration_minutes, minutes.toInt())
}

// Language-neutral h:mm form (1:32, 0:05) for cells too narrow for formatDuration's words.
fun formatDurationCompact(startTs: Long, endTs: Long): String {
    val totalMin = ((endTs - startTs) / 60_000L).coerceAtLeast(0L)
    return "%d:%02d".format(totalMin / 60, totalMin % 60)
}

// Unified Switch style across the app, contrast-safe in both Dark and Light themes.
@Composable
fun bydSwitchColors(): SwitchColors {
    val colors = BydTheme.colors
    return SwitchDefaults.colors(
        checkedThumbColor = colors.onAccent,
        checkedTrackColor = colors.accentGreen,
        checkedBorderColor = Color.Transparent,
        uncheckedThumbColor = colors.cardSurface,
        uncheckedTrackColor = colors.cardBorder,
        uncheckedBorderColor = colors.textMuted,
    )
}

// ============================================================================
// SocGauge - Premium circular arc gauge with gradient and glow
// ============================================================================

internal val SocGaugeStroke = 14.dp
internal val SocGaugeTrackStroke = SocGaugeStroke
internal val SocGaugeArcStroke = 12.dp
private val SocGaugeIconSize = 18.dp
private val SocGaugeNumberSize = 32.sp
private val SocGaugeLabelSize = 12.sp
private const val SOC_GAUGE_LABEL = "SOC %"

/** Healthy SOC (>= warning threshold) renders with the teal-green gradient; warn/crit stay pure semantic color. */
internal fun socUsesHealthyGradient(soc: Int): Boolean =
    soc.coerceIn(0, 100) >= BatteryThresholds.SOC_WARN

@Composable
fun SocGauge(
    soc: Int,
    modifier: Modifier = Modifier,
    isCharging: Boolean = false,
) {
    val colors = BydTheme.colors
    val polish = BydTheme.polish
    val clampedSoc = soc.coerceIn(0, 100)
    val color = socColor(clampedSoc, colors)
    val isHealthy = socUsesHealthyGradient(clampedSoc)
    val startAngle = 150f
    val totalSweep = 240f
    val animatedSoc by animateFloatAsState(
        targetValue = clampedSoc / 100f,
        animationSpec = tween(durationMillis = 800, easing = FastOutSlowInEasing),
        label = "socSweep"
    )
    val socSweep = totalSweep * animatedSoc

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(120.dp)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val trackPx = SocGaugeTrackStroke.toPx()
            val arcPx = SocGaugeArcStroke.toPx()
            val stroke = Stroke(width = arcPx, cap = StrokeCap.Round)
            val trackStroke = Stroke(width = trackPx, cap = StrokeCap.Round)
            val rimStroke = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round)
            val padding = trackPx / 2f
            val arcSize = Size(
                width = size.width - trackPx,
                height = size.height - trackPx
            )
            val topLeft = Offset(padding, padding)
            val center = Offset(size.width / 2f, size.height / 2f)
            val lensRadius = (minOf(size.width, size.height) / 2f - 2.dp.toPx()).coerceAtLeast(0f)

            // 2.5D translucent circular glass lens backdrop separating the ring from the car background
            if (lensRadius > 0f) {
                drawCircle(
                    brush = Brush.radialGradient(
                        0f to polish.gaugeLensCenter,
                        0.62f to polish.gaugeLensMid,
                        1f to polish.gaugeLensEdge,
                        center = center,
                        radius = lensRadius,
                    ),
                    radius = lensRadius,
                    center = center,
                )
                drawCircle(
                    color = polish.glassBorder,
                    radius = lensRadius,
                    center = center,
                    style = rimStroke,
                )
                drawArc(
                    color = polish.glassHighlight,
                    startAngle = 215f,
                    sweepAngle = 110f,
                    useCenter = false,
                    topLeft = Offset(center.x - lensRadius, center.y - lensRadius),
                    size = Size(lensRadius * 2f, lensRadius * 2f),
                    style = rimStroke,
                )
            }

            // Subtle glow behind arc
            if (clampedSoc > 0) {
                val glowStroke = Stroke(width = trackPx * 2.4f, cap = StrokeCap.Round)
                drawArc(
                    color = color.copy(alpha = if (colors.isLight) 0.14f else 0.15f),
                    startAngle = startAngle,
                    sweepAngle = socSweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = glowStroke
                )
            }

            // Recessed background track arc (keeps exact SocGaugeTrackStroke clearance from center text)
            drawArc(
                color = polish.gaugeTrack,
                startAngle = startAngle,
                sweepAngle = totalSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = trackStroke
            )
            drawArc(
                color = polish.glassHighlight.copy(alpha = if (colors.isLight) 0.65f else 0.16f),
                startAngle = startAngle,
                sweepAngle = totalSweep,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = rimStroke
            )

            // Foreground SOC arc recessed inside the track groove
            if (clampedSoc > 0) {
                if (isHealthy) {
                    drawArc(
                        brush = Brush.linearGradient(
                            0f to colors.accentTeal,
                            0.55f to color,
                            1f to polish.gaugeArcHighlight,
                            start = Offset(0f, size.height),
                            end = Offset(size.width, 0f),
                        ),
                        startAngle = startAngle,
                        sweepAngle = socSweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = stroke
                    )
                } else {
                    drawArc(
                        color = color,
                        startAngle = startAngle,
                        sweepAngle = socSweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = stroke
                    )
                }
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (isCharging) {
                Icon(
                    imageVector = Icons.Outlined.Bolt,
                    contentDescription = stringResource(R.string.battery_health_charging_cd),
                    tint = colors.accentGreen,
                    modifier = Modifier.size(SocGaugeIconSize)
                )
            }
            Text(
                text = "$clampedSoc",
                color = colors.textPrimary,
                fontSize = SocGaugeNumberSize,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                style = TextStyle(fontFeatureSettings = "tnum"),
                textAlign = TextAlign.Center
            )
            Text(
                text = SOC_GAUGE_LABEL,
                color = colors.textMuted,
                fontSize = SocGaugeLabelSize,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center
            )
        }
    }
}

/** One row of SocGauge's centred content, px: layout height, ink top and bottom within it, width. */
internal data class GaugeContentRow(val height: Float, val inkTop: Float, val inkBottom: Float, val width: Float)

/**
 * Smallest square SocGauge can take before any row of its centred content reaches the arc's
 * inner edge, which lies [strokePx] inside half the square. Pure geometry, px in and out.
 */
internal fun socGaugeMinSizePx(rows: List<GaugeContentRow>, strokePx: Float): Float {
    var top = -rows.sumOf { it.height.toDouble() }.toFloat() / 2f
    var radius = 0f
    for (row in rows) {
        val reach = maxOf(kotlin.math.abs(top + row.inkTop), kotlin.math.abs(top + row.inkBottom))
        radius = maxOf(radius, kotlin.math.hypot(row.width / 2f, reach))
        top += row.height
    }
    return 2f * (radius + strokePx)
}

/**
 * Smallest SocGauge size that keeps «100», «SOC %» and, while charging, the bolt clear of the
 * arc at the current text scale (app setting times system font scale). Glyphs of the 32 sp
 * number are taller than the theme line height, so the ink comes from the platform paint.
 */
@Composable
fun rememberSocGaugeMinSize(isCharging: Boolean): Dp {
    val measurer = rememberTextMeasurer()
    val baseStyle = LocalTextStyle.current
    val density = LocalDensity.current
    return remember(measurer, baseStyle, density, isCharging) {
        with(density) {
            val rows = buildList {
                if (isCharging) {
                    val icon = SocGaugeIconSize.toPx()
                    add(GaugeContentRow(icon, 0f, icon, icon))
                }
                add(gaugeTextRow(measurer, "100",
                    baseStyle.merge(TextStyle(fontSize = SocGaugeNumberSize, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)),
                    android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD),
                    SocGaugeNumberSize.toPx()))
                add(gaugeTextRow(measurer, SOC_GAUGE_LABEL,
                    baseStyle.merge(TextStyle(fontSize = SocGaugeLabelSize, fontWeight = FontWeight.Medium)),
                    android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, FontWeight.Medium.weight, false),
                    SocGaugeLabelSize.toPx()))
            }
            // A lower bound: round up, or the arc could still touch the ink by a fraction of a px.
            kotlin.math.ceil(socGaugeMinSizePx(rows, SocGaugeStroke.toPx())).toDp()
        }
    }
}

// Row height and width as Compose lays the text out; ink bounds from the paint, on that baseline.
private fun gaugeTextRow(
    measurer: TextMeasurer,
    text: String,
    style: TextStyle,
    typeface: android.graphics.Typeface,
    textSizePx: Float,
): GaugeContentRow {
    val layout = measurer.measure(text, style, softWrap = false, maxLines = 1)
    val ink = android.graphics.Rect()
    android.graphics.Paint().apply {
        this.typeface = typeface
        textSize = textSizePx
    }.getTextBounds(text, 0, text.length, ink)
    return GaugeContentRow(
        height = layout.size.height.toFloat(),
        inkTop = layout.firstBaseline + ink.top,
        inkBottom = layout.firstBaseline + ink.bottom,
        width = layout.size.width.toFloat(),
    )
}

// ============================================================================
// TripCard
// ============================================================================

@Composable
fun TripCard(
    trip: TripEntity,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    currencySymbol: String = "BYN",
    verticalPadding: Dp = 8.dp,
    // DM-i (#184): adds the «л» column and the litre rule of «/100»; off draws today's row.
    showFuel: Boolean = false,
) {
    val colors = BydTheme.colors
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val tabularStyle = TextStyle(fontFeatureSettings = "tnum")
    // Separate rounded trip row with subtle glass finish (each row stays an individual tappable tile)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .bydGlassSurface(cornerRadius = 10.dp, subtle = true)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Time range. The date follows the app language: zh reads month-day (12.05),
        // the rest of the app's languages read day-month (05.12).
        val rowDatePattern = stringResource(R.string.trip_row_date_pattern)
        val timeRange = buildString {
            append(formatDateTime(trip.startTs, rowDatePattern))
            append(" – ")
            append(trip.endTs?.let { formatTime(it) } ?: "…")
        }
        Text(text = timeRange, color = colors.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.Monospace, style = tabularStyle, modifier = Modifier.weight(2.5f))

        // Duration (2nd column): always one line. The worded form while the cell fits it,
        // h:mm once a large text size leaves the cell too narrow, ellipsized if even that is
        // too wide so a cut «24:00» never reads as a shorter time.
        val durationStyle = LocalTextStyle.current.merge(
            TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum")
        )
        val measurer = rememberTextMeasurer()
        BoxWithConstraints(modifier = Modifier.weight(1f)) {
            val durationText = if (trip.endTs != null) {
                val full = formatDuration(ctx, trip.startTs, trip.endTs)
                val fullWidth = measurer.measure(full, durationStyle, softWrap = false, maxLines = 1).size.width
                if (fullWidth <= constraints.maxWidth) full else formatDurationCompact(trip.startTs, trip.endTs)
            } else "…"
            Text(
                text = durationText,
                color = colors.textMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                style = tabularStyle,
                textAlign = TextAlign.End, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Distance
        Text(
            text = trip.distanceKm?.let { "%.1f".format(it) } ?: "—",
            color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.Monospace, style = tabularStyle,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f)
        )

        // kWh
        Text(
            text = trip.kwhConsumed?.let { "%.1f".format(it) } ?: "—",
            color = colors.accentBlue, fontSize = 14.sp, fontFamily = FontFamily.Monospace,
            style = tabularStyle,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f)
        )

        if (showFuel) {
            val liters = trip.fuelLiters
            Text(
                text = com.bydmate.app.ui.trips.litersCell(liters),
                color = if (liters != null && liters > 0.0) colors.accentOrange else colors.textMuted,
                fontSize = 14.sp, fontFamily = FontFamily.Monospace, style = tabularStyle,
                textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            val per100 = trip.kwhPer100km
            val cell = com.bydmate.app.ui.trips.per100Cell(per100, liters, trip.distanceKm,
                stringResource(R.string.dashboard_unit_liters))
            Text(
                text = cell.text,
                color = when {
                    cell.colored && per100 != null -> consumptionColor(per100)
                    per100 == null && cell.text == "—" -> colors.textSecondary
                    else -> colors.textPrimary
                },
                fontSize = 14.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                style = tabularStyle,
                textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        } else {
            // Consumption — color-coded
            val consumptionText = trip.kwhPer100km?.let { "%.1f".format(it) } ?: "—"
            val consumptionClr = trip.kwhPer100km?.let { consumptionColor(it) } ?: colors.textSecondary
            Text(
                text = consumptionText, color = consumptionClr, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace, style = tabularStyle,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1f)
            )
        }

        // Cost
        Text(
            text = trip.cost?.let { "${"%.1f".format(it)}" } ?: "",
            color = colors.accentGreen, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
            style = tabularStyle,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f)
        )
    }
}
