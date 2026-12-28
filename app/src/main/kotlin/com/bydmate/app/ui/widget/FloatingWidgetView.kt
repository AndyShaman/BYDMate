package com.bydmate.app.ui.widget

import android.content.Context
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Battery6Bar
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.LocalGasStation
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.TrendingDown
import androidx.compose.material.icons.outlined.TrendingFlat
import androidx.compose.material.icons.outlined.TrendingUp
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import com.bydmate.app.R
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.domain.BatteryThresholds
import com.bydmate.app.domain.calculator.Trend
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.tabularNumbers
import kotlinx.coroutines.delay

/**
 * v3.1 layout — 260 × 108 dp, 3 rows, SOC row vertically centered.
 *
 * Row 1 (top, service):
 *   left — trip duration (⏱), center — trip distance (🗺 route), right — range per 1% SOC (km/%). 13sp.
 * Row 2 (center, main): SOC% (18sp, status color) · range km (28sp bold white) · consumption + trend (18sp).
 * Row 3 (bottom, service): cabin temp (🚗), battery temperature (🔋), 12V (⚡) — 13sp.
 *
 * All three rows stay single-line; if any row overflows horizontally or the stack overflows
 * vertically (e.g. 100+ km trip, small widget scale, long locale strings or system font scale),
 * [WidgetFittedRows] shrinks all three rows symmetrically under a single uniform scale.
 *
 * Icons are muted gray, values are white in service rows. Km is always white
 * regardless of SOC status (only the border + SOC % + trend text colorize).
 *
 * The above describes [WidgetTheme.CLASSIC]; [theme] swaps colours, font and outline only, the
 * layout is shared (see [WidgetStyle]).
 *
 * DM-i hybrid (#184, [kind] HYBRID): the top right slot shows the tank level, the middle right
 * slot the car's range on fuel; [rangeKm] then carries the car's range on battery.
 */
@Composable
fun FloatingWidgetView(
    soc: Int?,
    rangeKm: Double?,
    consumption: Double?,
    trend: Trend,
    sessionStartedAt: Long?,
    tripDistanceKm: Double?,
    insideTemp: Int?,
    batTemp: Int?,
    voltage12v: Double?,
    alpha: Float,
    scaleFactor: Float = 1.0f,
    listening: Boolean = false,
    kind: VehicleKind = VehicleKind.EV,
    fuelPercent: Int? = null,
    fuelRangeKm: Int? = null,
    fuelTankLiters: Double? = null,
    fuelUnit: WidgetFuelUnit = WidgetFuelUnit.PERCENT,
    theme: WidgetTheme = WidgetTheme.CLASSIC,
) {
    val colors = BydTheme.colors
    val showFuel = widgetShowsFuel(kind)
    val status = widgetStatus(soc, voltage12v)
    // Animated, or a 12V hovering around its threshold would make the card flicker.
    val alphaFloor by animateFloatAsState(
        targetValue = widgetAlphaFloor(theme, status),
        animationSpec = tween(ALPHA_FLOOR_MS),
        label = "widgetAlphaFloor",
    )
    val cardAlpha = alpha.coerceIn(0.3f, 1.0f).coerceAtLeast(alphaFloor)
    val style = remember(theme, colors, cardAlpha) { widgetStyle(theme, colors, cardAlpha) }
    val borderColor = when (status) {
        Status.OK -> colors.accentGreen
        Status.WARN -> colors.socYellow
        Status.CRIT -> colors.socRed
        Status.NO_DATA -> colors.textMuted.copy(alpha = 0.4f)
    }

    val baseDensity = LocalDensity.current
    val scaledDensity = Density(
        density = baseDensity.density * scaleFactor,
        fontScale = baseDensity.fontScale,
    )

    val shape = RoundedCornerShape(style.cornerRadius)
    val borderModifier = when (widgetOutline(theme, status, listening)) {
        // Snake border while a continuous voice session (Wave B) is listening; unchanged static
        // border otherwise. Reading phase.value inside drawBehind keeps 60fps animation draw-only
        // so WidgetFittedRows never recomposes or re-measures while listening.
        WidgetOutline.STATUS_SNAKE -> {
            val phase = rememberSnakePhase()
            Modifier.drawBehind { drawSnakeBorder(color = borderColor, phase = phase.value) }
        }
        WidgetOutline.STATUS_STATIC -> Modifier.border(OUTLINE_WIDTH, borderColor, shape)
        WidgetOutline.CRITICAL ->
            Modifier.border(OUTLINE_WIDTH, style.crit.copy(alpha = CRITICAL_OUTLINE_ALPHA), shape)
        WidgetOutline.LISTENING_PULSE -> {
            val pulse = rememberPulseAlpha()
            Modifier.drawBehind { drawPulseOutline(style, pulse.value) }
        }
        WidgetOutline.NONE -> style.topHighlight?.let { color ->
            Modifier.drawBehind { drawTopHighlight(color = color, inset = style.cornerRadius.toPx()) }
        } ?: Modifier
    }

    val context = LocalContext.current
    val durationText by produceState(initialValue = formatDurationShort(context, sessionStartedAt), sessionStartedAt) {
        while (true) {
            value = formatDurationShort(context, sessionStartedAt)
            delay(15_000L)
        }
    }
    // First 300 m of an active session: the trend stat is still based on the
    // PREVIOUS trip's buffer (current trip hasn't moved enough to enter the
    // 2-km short window yet). A confident DOWN/UP arrow here would imply
    // "your driving right now is going green/red", which misleads the user
    // when they've just started or are idle. Suppress the trend until they've
    // actually driven 300 m — by then the buffer has fresh rows for this trip.
    // The numeric value still renders (Trend.NONE colors it muted gray) so
    // the user can still eyeball range, just without a confident verdict.
    val effectiveTrend = if (
        sessionStartedAt != null &&
        (tripDistanceKm ?: 0.0) < TRIP_DISTANCE_TREND_THRESHOLD_KM
    ) Trend.NONE else trend
    val rowData = WidgetRowData(
        durationText = durationText,
        tripKmText = formatTripKm(context, tripDistanceKm),
        topRightText = if (showFuel) {
            widgetFuelText(
                fuelPercent = fuelPercent,
                fuelTankLiters = fuelTankLiters,
                fuelUnit = fuelUnit,
                litersUnit = stringResource(R.string.dashboard_unit_liters),
            )
        } else {
            formatKmPerPercent(context, widgetKmPerPercent(rangeKm, soc))
        },
        showFuel = showFuel,
        socText = soc?.let { "$it%" } ?: "—",
        socColor = style.socColor(soc),
        rangeNumberText = rangeKm?.let { "~${"%.0f".format(it)}" } ?: "~—",
        unitKmText = stringResource(R.string.widget_unit_km),
        trend = effectiveTrend,
        midRightText = if (showFuel) {
            widgetFuelRangeText(fuelRangeKm)
        } else {
            consumption?.let { "%.1f".format(it) } ?: "—"
        },
        insideTempText = insideTemp?.let { "$it°" } ?: "—",
        batTempText = batTemp?.let { "$it°" } ?: "—",
        voltageText = voltage12v?.let { context.getString(R.string.widget_voltage_value, it) } ?: "—",
        voltageIconColor = style.v12IconColor(voltage12v),
        voltageColor = style.v12Color(voltage12v),
    )

    CompositionLocalProvider(LocalDensity provides scaledDensity) {
        Box(
            modifier = Modifier
                .alpha(style.contentAlpha)
                .size(width = WidgetButtonLayout.PANEL_WIDTH_DP.dp, height = WidgetButtonLayout.PANEL_HEIGHT_DP.dp)
                .shadow(elevation = style.elevation, shape = shape)
                .background(style.cardFill, shape)
                .then(borderModifier)
                .padding(horizontal = style.horizontalPadding, vertical = 8.dp),
        ) {
            WidgetFittedRows(
                style = style,
                data = rowData,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

internal const val TRIP_DISTANCE_TREND_THRESHOLD_KM = 0.3

private val OUTLINE_WIDTH = 1.5.dp
private const val ALPHA_FLOOR_MS = 600

// ---- Calm theme edge: top highlight, critical outline, listening pulse ----

private const val CRITICAL_OUTLINE_ALPHA = 0.95f
private const val PULSE_HALF_PERIOD_MS = 800
private const val PULSE_MIN_ALPHA = 0.25f
private const val PULSE_MAX_ALPHA = 0.9f
private const val HIGHLIGHT_FADE_START = 0.12f
private const val HIGHLIGHT_FADE_END = 0.88f

/** Returned as State so only the draw phase reads it: the pulse must not recompose the widget. */
@Composable
private fun rememberPulseAlpha(): State<Float> =
    rememberInfiniteTransition(label = "widgetPulse").animateFloat(
        initialValue = PULSE_MIN_ALPHA,
        targetValue = PULSE_MAX_ALPHA,
        animationSpec = infiniteRepeatable(animation = tween(PULSE_HALF_PERIOD_MS), repeatMode = RepeatMode.Reverse),
        label = "widgetPulseAlpha",
    )

private fun DrawScope.drawPulseOutline(style: WidgetStyle, alpha: Float) {
    val width = OUTLINE_WIDTH.toPx()
    // Inset by half the stroke, so it stays inside the card the way Modifier.border does.
    drawRoundRect(
        color = style.listening,
        topLeft = Offset(width / 2, width / 2),
        size = Size(size.width - width, size.height - width),
        cornerRadius = CornerRadius(style.cornerRadius.toPx() - width / 2),
        style = Stroke(width = width),
        alpha = alpha,
    )
}

/** A thin line of light on the top edge between the rounded corners, brightest in the middle. */
private fun DrawScope.drawTopHighlight(color: Color, inset: Float) {
    val clear = color.copy(alpha = 0f)
    drawRect(
        brush = Brush.horizontalGradient(
            HIGHLIGHT_FADE_START to clear,
            0.5f to color,
            HIGHLIGHT_FADE_END to clear,
            startX = inset,
            endX = size.width - inset,
        ),
        topLeft = Offset(inset, 0f),
        size = Size(size.width - 2 * inset, 1.dp.toPx()),
    )
}

internal const val WIDGET_FIT_SCALE_MIN = 0.45f
internal const val WIDGET_MIN_SLOT_GAP_DP = 6
internal const val WIDGET_MIN_ROW_GAP_DP = 2
private const val WIDGET_FIT_REFINEMENT_MARGIN = 0.97f
private const val WIDGET_FIT_MAX_REFINEMENTS = 4

internal data class WidgetContentMeasurement(
    val rowWidthsPx: List<Int>,
    val totalHeightPx: Int,
)

private data class WidgetRowData(
    val durationText: String,
    val tripKmText: String,
    val topRightText: String,
    val showFuel: Boolean,
    val socText: String,
    val socColor: Color,
    val rangeNumberText: String,
    val unitKmText: String,
    val trend: Trend,
    val midRightText: String,
    val insideTempText: String,
    val batTempText: String,
    val voltageText: String,
    val voltageIconColor: Color,
    val voltageColor: Color,
)

/**
 * Single-step uniform scale needed to fit [rowWidthsPx] and [totalContentHeightPx] inside
 * [availableWidthPx] × [availableHeightPx], clamped to [[minScale], 1f].
 */
internal fun computeWidgetFitScale(
    availableWidthPx: Int,
    availableHeightPx: Int,
    rowWidthsPx: List<Int>,
    totalContentHeightPx: Int,
    minScale: Float = WIDGET_FIT_SCALE_MIN,
): Float {
    if (availableWidthPx <= 0 || availableHeightPx <= 0) return 1f
    val maxRowWidth = rowWidthsPx.maxOrNull() ?: 0
    val widthRatio = if (maxRowWidth > availableWidthPx) {
        availableWidthPx.toFloat() / maxRowWidth.toFloat()
    } else {
        1f
    }
    val heightRatio = if (totalContentHeightPx > availableHeightPx) {
        availableHeightPx.toFloat() / totalContentHeightPx.toFloat()
    } else {
        1f
    }
    return minOf(1f, widthRatio, heightRatio).coerceIn(minScale, 1f)
}

/**
 * Resolves a single symmetric content scale in [[minScale], 1f] for all three widget rows.
 * Measures at 1f first; when shrinking is needed, verifies up to [maxRefinements] times so
 * integer glyph-hinting overshoot on small widget sizes cannot leave a row clipping.
 */
internal fun resolveWidgetFitScale(
    availableWidthPx: Int,
    availableHeightPx: Int,
    minScale: Float = WIDGET_FIT_SCALE_MIN,
    maxRefinements: Int = WIDGET_FIT_MAX_REFINEMENTS,
    measureAtScale: (scale: Float) -> WidgetContentMeasurement,
): Float {
    if (availableWidthPx <= 0 || availableHeightPx <= 0) return 1f
    val base = measureAtScale(1f)
    var scale = computeWidgetFitScale(
        availableWidthPx = availableWidthPx,
        availableHeightPx = availableHeightPx,
        rowWidthsPx = base.rowWidthsPx,
        totalContentHeightPx = base.totalHeightPx,
        minScale = minScale,
    )
    var step = 0
    while (scale < 1f && scale > minScale && step < maxRefinements) {
        val verified = measureAtScale(scale)
        val correction = computeWidgetFitScale(
            availableWidthPx = availableWidthPx,
            availableHeightPx = availableHeightPx,
            rowWidthsPx = verified.rowWidthsPx,
            totalContentHeightPx = verified.totalHeightPx,
            minScale = minScale,
        )
        val next = if (correction >= 1f) {
            scale
        } else {
            (scale * correction * WIDGET_FIT_REFINEMENT_MARGIN).coerceIn(minScale, scale)
        }
        if (next >= scale) break
        scale = next
        step++
    }
    return scale
}

private fun scaledContentDensity(outerDensity: Density, fitScale: Float): Density =
    if (fitScale >= 1f) outerDensity else Density(outerDensity.density * fitScale, outerDensity.fontScale)

private data class WidgetFitCacheKey(
    val availableW: Int,
    val availableH: Int,
    val density: Float,
    val fontScale: Float,
    val showFuel: Boolean,
    val hasTrendIcon: Boolean,
    val textLengthsKey: String,
)

private class WidgetFitScaleCache {
    var key: WidgetFitCacheKey? = null
    var scale: Float = 1f
}

private fun WidgetRowData.textLengthsKey(): String =
    "${durationText.length}:${tripKmText.length}:${topRightText.length}:" +
        "${socText.length}:${rangeNumberText.length}:${unitKmText.length}:" +
        "${midRightText.length}:${insideTempText.length}:${batTempText.length}:${voltageText.length}"

@Composable
private fun WidgetFittedRows(
    style: WidgetStyle,
    data: WidgetRowData,
    modifier: Modifier = Modifier,
) {
    val outerDensity = LocalDensity.current
    val fitCache = androidx.compose.runtime.remember { WidgetFitScaleCache() }
    SubcomposeLayout(modifier = modifier) { constraints ->
        val availableW = constraints.maxWidth
        val availableH = constraints.maxHeight
        val dividerHeightPx = 1.dp.roundToPx().coerceAtLeast(1)

        val fitScale = if (constraints.hasBoundedWidth && constraints.hasBoundedHeight) {
            val cacheKey = WidgetFitCacheKey(
                availableW = availableW,
                availableH = availableH,
                density = outerDensity.density,
                fontScale = outerDensity.fontScale,
                showFuel = data.showFuel,
                hasTrendIcon = data.trend != Trend.NONE,
                textLengthsKey = data.textLengthsKey(),
            )
            if (fitCache.key == cacheKey) {
                fitCache.scale
            } else {
                var probeIndex = 0
                resolveWidgetFitScale(
                    availableWidthPx = availableW,
                    availableHeightPx = availableH,
                ) { candidateScale ->
                    val candidateDensity = scaledContentDensity(outerDensity, candidateScale)
                    val rowGapPx = (WIDGET_MIN_ROW_GAP_DP * candidateDensity.density).roundToInt()
                    val measurables = subcompose("probe_${probeIndex++}") {
                        CompositionLocalProvider(LocalDensity provides candidateDensity) {
                            val probeArrangement = Arrangement.spacedBy(WIDGET_MIN_SLOT_GAP_DP.dp)
                            RowTrip(style = style, data = data, horizontalArrangement = probeArrangement)
                            RowEnergy(style = style, data = data, horizontalArrangement = probeArrangement)
                            RowService(style = style, data = data, horizontalArrangement = probeArrangement)
                        }
                    }
                    val placeables = measurables.map { it.measure(Constraints()) }
                    WidgetContentMeasurement(
                        rowWidthsPx = placeables.map { it.width },
                        totalHeightPx = placeables.sumOf { it.height } + 2 * dividerHeightPx + 4 * rowGapPx,
                    )
                }.also {
                    fitCache.key = cacheKey
                    fitCache.scale = it
                }
            }
        } else {
            1f
        }

        val contentDensity = scaledContentDensity(outerDensity, fitScale)
        val contentConstraints = if (constraints.hasBoundedWidth && constraints.hasBoundedHeight) {
            Constraints.fixed(availableW, availableH)
        } else {
            constraints
        }
        val contentPlaceables = subcompose("content") {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                CompositionLocalProvider(LocalDensity provides contentDensity) {
                    RowTrip(
                        style = style,
                        data = data,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                WidgetDivider(style.divider)
                CompositionLocalProvider(LocalDensity provides contentDensity) {
                    RowEnergy(
                        style = style,
                        data = data,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                WidgetDivider(style.divider)
                CompositionLocalProvider(LocalDensity provides contentDensity) {
                    RowService(
                        style = style,
                        data = data,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }.map { it.measure(contentConstraints) }

        val layoutW = contentPlaceables.maxOfOrNull { it.width } ?: availableW.coerceAtLeast(0)
        val layoutH = contentPlaceables.maxOfOrNull { it.height } ?: availableH.coerceAtLeast(0)
        layout(layoutW, layoutH) {
            contentPlaceables.forEach { it.placeRelative(0, 0) }
        }
    }
}

// ---- Snake border (Wave B listening indication) ----

private const val SNAKE_PERIOD_MS = 1200
private const val SNAKE_FRACTION = 0.35f
private val SNAKE_STROKE_WIDTH = 2.5.dp
private val SNAKE_CORNER_RADIUS = 14.dp

/** Loops phase 0f..1f every [SNAKE_PERIOD_MS] -- the moving segment's position along the border. */
@Composable
private fun rememberSnakePhase(): State<Float> {
    val transition = rememberInfiniteTransition(label = "widgetSnake")
    return transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(animation = tween(SNAKE_PERIOD_MS, easing = LinearEasing)),
        label = "widgetSnakePhase",
    )
}

/** Draws a dim full outline plus a brighter moving segment on top, tracing the same rounded-rect
 *  the static border() would have drawn. Pure DrawScope logic (no Compose state) so it only needs
 *  [phase] as input. */
private fun DrawScope.drawSnakeBorder(color: Color, phase: Float) {
    val strokeWidthPx = SNAKE_STROKE_WIDTH.toPx()
    val cornerPx = SNAKE_CORNER_RADIUS.toPx()
    val path = Path().apply {
        addRoundRect(RoundRect(Rect(Offset.Zero, size), CornerRadius(cornerPx)))
    }
    val measure = PathMeasure().apply { setPath(path, forceClosed = true) }
    val length = measure.length

    drawPath(path, color = color.copy(alpha = 0.25f), style = Stroke(width = strokeWidthPx))

    val (start, end) = snakeSegment(phase, length, SNAKE_FRACTION)
    val segment = Path()
    if (end >= start) {
        measure.getSegment(start, end, segment, true)
    } else {
        // Wrapped past the path's end -- draw tail then head so the segment stays visually
        // continuous across the 0-length seam instead of jumping.
        measure.getSegment(start, length, segment, true)
        measure.getSegment(0f, end, segment, true)
    }
    drawPath(segment, color = color, style = Stroke(width = strokeWidthPx, cap = StrokeCap.Round))
}

/** Pure fractional-position math, kept separate from DrawScope so it's unit-testable without a
 *  Compose runtime. Returns (start, end) offsets along a path of [length], both in [0, length];
 *  end < start signals the segment wrapped past the path's end (see drawSnakeBorder). */
internal fun snakeSegment(phase: Float, length: Float, fraction: Float): Pair<Float, Float> {
    if (length <= 0f) return 0f to 0f
    val start = phase.mod(1f) * length
    val segmentLength = fraction * length
    val rawEnd = start + segmentLength
    val end = if (rawEnd > length) rawEnd - length else rawEnd
    return start to end
}

/** Widget text in the theme's font; digits keep one width so live values never jitter. */
@Composable
private fun WidgetText(
    style: WidgetStyle,
    text: String,
    fontSize: TextUnit,
    fontWeight: FontWeight?,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val base = LocalTextStyle.current
    // Single-line: a row never wraps a unit onto a second line, WidgetFittedRows shrinks it instead.
    Text(
        text = text,
        fontSize = fontSize,
        fontWeight = fontWeight,
        fontFamily = style.fontFamily,
        color = color,
        modifier = modifier,
        maxLines = 1,
        softWrap = false,
        style = if (style.tabularDigits) base.tabularNumbers() else base,
    )
}

@Composable
private fun RowEnergy(
    style: WidgetStyle,
    data: WidgetRowData,
    horizontalArrangement: Arrangement.Horizontal,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val trendColor = when (data.trend) {
        Trend.DOWN -> colors.accentGreen
        Trend.UP -> colors.socYellow
        Trend.FLAT -> style.text
        Trend.NONE -> colors.textMuted
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = horizontalArrangement,
    ) {
        WidgetText(
            style = style,
            text = data.socText,
            fontSize = 18.sp,
            fontWeight = style.socWeight,
            color = data.socColor,
        )
        Row(verticalAlignment = Alignment.Bottom) {
            WidgetText(
                style = style,
                text = data.rangeNumberText,
                fontSize = 28.sp,
                fontWeight = style.rangeWeight,
                color = style.text,
            )
            Spacer(Modifier.width(3.dp))
            WidgetText(
                style = style,
                text = data.unitKmText,
                fontSize = 18.sp,
                fontWeight = style.unitWeight,
                color = style.unit,
                modifier = Modifier.padding(bottom = 2.dp),
            )
        }
        if (data.showFuel) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.LocalGasStation,
                    contentDescription = null,
                    tint = style.fuelIcon,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(3.dp))
                WidgetText(
                    style = style,
                    text = data.midRightText,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = style.text,
                )
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (data.trend != Trend.NONE) {
                    Icon(
                        imageVector = when (data.trend) {
                            Trend.DOWN -> Icons.Outlined.TrendingDown
                            Trend.UP -> Icons.Outlined.TrendingUp
                            else -> Icons.Outlined.TrendingFlat
                        },
                        contentDescription = null,
                        tint = trendColor,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(3.dp))
                }
                WidgetText(
                    style = style,
                    text = data.midRightText,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (style.trendColorsValue) trendColor else style.text,
                )
            }
        }
    }
}

@Composable
private fun RowTrip(
    style: WidgetStyle,
    data: WidgetRowData,
    horizontalArrangement: Arrangement.Horizontal,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconText(style = style, icon = Icons.Outlined.Schedule, text = data.durationText)
        IconText(style = style, icon = Icons.Outlined.Route, text = data.tripKmText)
        IconText(
            style = style,
            icon = if (data.showFuel) Icons.Outlined.LocalGasStation else Icons.Outlined.Speed,
            text = data.topRightText,
        )
    }
}

@Composable
private fun RowService(
    style: WidgetStyle,
    data: WidgetRowData,
    horizontalArrangement: Arrangement.Horizontal,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = horizontalArrangement,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconText(style = style, icon = Icons.Outlined.DirectionsCar, text = data.insideTempText)
        IconText(style = style, icon = Icons.Outlined.Battery6Bar, text = data.batTempText)
        IconText(
            style = style,
            icon = Icons.Outlined.Bolt,
            text = data.voltageText,
            iconColor = data.voltageIconColor,
            textColor = data.voltageColor,
        )
    }
}

/** Muted icon, primary value, 13sp. Single-line: never wraps units onto a second line. */
@Composable
private fun IconText(
    style: WidgetStyle,
    icon: ImageVector,
    text: String,
    iconColor: Color = style.icon,
    textColor: Color = style.text,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconColor,
            modifier = Modifier.size(13.dp),
        )
        Spacer(Modifier.width(5.dp))
        WidgetText(
            style = style,
            text = text,
            fontSize = 13.sp,
            fontWeight = style.serviceWeight,
            color = textColor,
        )
    }
}

@Composable
private fun WidgetDivider(color: Color) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(color),
    )
}

internal fun formatDurationShort(context: Context, sessionStartedAt: Long?): String {
    if (sessionStartedAt == null) return "—"
    val elapsed = System.currentTimeMillis() - sessionStartedAt
    val totalMin = (elapsed / 60_000L).toInt().coerceAtLeast(0)
    val hours = totalMin / 60
    val minutes = totalMin % 60
    // Compact form in hours mode ("1ч 25м") keeps label narrow enough to fit in
    // the top row's 1/3-width slot alongside trip distance and cabin temp.
    return if (hours > 0) {
        context.getString(R.string.widget_duration_hours, hours, minutes)
    } else {
        context.getString(R.string.widget_duration_minutes, minutes)
    }
}

internal fun formatTripKm(context: Context, km: Double?): String {
    if (km == null || km.isNaN() || km.isInfinite() || km < 0.0) return "—"
    return context.getString(R.string.widget_trip_km_value, km)
}

/**
 * Range-per-percent: how many km the current range estimate buys per 1% SOC.
 * Reuses the already-computed [rangeKm] (same trend-aware logic feeding the
 * big number) divided by [soc] — no separate recomputation. Returns null
 * (rendered as "—") for missing/zero SOC or a non-finite range.
 */
internal fun widgetKmPerPercent(rangeKm: Double?, soc: Int?): Double? {
    if (rangeKm == null || soc == null || soc <= 0) return null
    if (rangeKm.isNaN() || rangeKm.isInfinite() || rangeKm < 0.0) return null
    return rangeKm / soc
}

/** The fuel slots replace km/% and the consumption only on a confirmed hybrid. */
internal fun widgetShowsFuel(kind: VehicleKind): Boolean = kind == VehicleKind.HYBRID

/** Top right slot on a hybrid: tank % by default, or ~liters when the user chose liters and set tank capacity. */
internal fun widgetFuelText(
    fuelPercent: Int?,
    fuelTankLiters: Double?,
    fuelUnit: WidgetFuelUnit = WidgetFuelUnit.PERCENT,
    litersUnit: String = "л",
): String {
    if (fuelPercent == null) return "—"
    if (fuelUnit == WidgetFuelUnit.LITERS) {
        val est = com.bydmate.app.domain.calculator.FuelTankMath.estimate(fuelPercent, fuelTankLiters)
        if (est != null) return "~${est.remainingLiters}$litersUnit"
    }
    return "$fuelPercent%"
}

/** Top right slot on a hybrid: the tank level as the car reports it. */
internal fun widgetFuelPercentText(fuelPercent: Int?): String = fuelPercent?.let { "$it%" } ?: "—"

/** Middle right slot on a hybrid: the car's range on fuel, km without the unit. */
internal fun widgetFuelRangeText(fuelRangeKm: Int?): String = fuelRangeKm?.toString() ?: "—"

internal fun formatKmPerPercent(context: Context, value: Double?): String {
    if (value == null) return "—"
    return context.getString(R.string.widget_km_per_percent, value)
}

// ---- Status model (covered by WidgetStatusTest) ----

internal enum class Status { OK, WARN, CRIT, NO_DATA }

internal fun widgetStatus(soc: Int?, v12: Double?): Status {
    if (soc == null && v12 == null) return Status.NO_DATA
    return listOf(socStatus(soc), v12Status(v12)).maxBy { severity(it) }
}

internal fun socStatus(soc: Int?): Status = when {
    soc == null -> Status.NO_DATA
    soc < BatteryThresholds.SOC_CRIT -> Status.CRIT
    soc < BatteryThresholds.SOC_WARN -> Status.WARN
    else -> Status.OK
}

internal fun v12Status(v12: Double?): Status = when {
    v12 == null -> Status.NO_DATA
    v12 < BatteryThresholds.V12_CRIT -> Status.CRIT
    v12 < BatteryThresholds.V12_WARN -> Status.WARN
    else -> Status.OK
}

private fun severity(s: Status): Int = when (s) {
    Status.NO_DATA -> -1
    Status.OK -> 0
    Status.WARN -> 1
    Status.CRIT -> 2
}
