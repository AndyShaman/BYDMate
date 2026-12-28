package com.bydmate.app.ui.trips

import android.graphics.Paint as AndroidPaint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.domain.trips.TripTemperatureStats
import com.bydmate.app.ui.components.BydBackButton
import com.bydmate.app.ui.components.LocalConsumptionThresholds
import com.bydmate.app.ui.components.consumptionColor
import com.bydmate.app.ui.tech.SectionHeader
import com.bydmate.app.ui.tech.TechCard
import com.bydmate.app.ui.tech.TechRow
import com.bydmate.app.ui.theme.BydTheme

private const val DASH = "—"

/** Card header, paddings and the narrow-range note under the chart. */
private val CARD_CHROME_HEIGHT = 56.dp

/**
 * «Расход и температура» — the full-screen picture behind the «Температура» chip on «Поездки»,
 * built like the «Техника» panel: same back circle, same cards, closed the same way. The chart
 * is on the left at full height, the numbers in a card on the right; every number comes out of
 * [TripTemperatureStats], this file only formats them.
 */
@Composable
fun TripTemperatureScreen(
    onBack: () -> Unit,
    viewModel: TripTemperatureViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val stats = state.stats
    val colors = BydTheme.colors

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Header(onBack = onBack)

        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            BoxWithConstraints(modifier = Modifier.weight(0.68f).fillMaxHeight()) {
                // The card's own header and padding eat a fixed slice; the canvas takes the
                // rest, because the card content column cannot hand it a weight.
                ChartCard(stats, chartHeight = (maxHeight - CARD_CHROME_HEIGHT).coerceAtLeast(120.dp))
            }
            Box(modifier = Modifier.weight(0.32f)) {
                StatsCard(stats)
            }
        }
    }
}

/** Same shape as the «Техника» header: back button, title, and the sample count on the right. */
@Composable
private fun Header(onBack: () -> Unit) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BydBackButton(onClick = onBack)
        Text(
            stringResource(R.string.trips_temp_title),
            color = colors.textPrimary,
            style = MaterialTheme.typography.headlineLarge,
            modifier = Modifier.padding(start = 12.dp)
        )
        Box(modifier = Modifier.weight(1f))
        Text(
            stringResource(R.string.trips_temp_period_all),
            color = colors.textMuted,
            fontSize = 11.sp
        )
    }
}

@Composable
private fun ChartCard(stats: TripTemperatureStats, chartHeight: Dp) {
    val colors = BydTheme.colors
    TechCard(stringResource(R.string.trips_temp_card_chart), modifier = Modifier.fillMaxHeight()) {
        if (stats.state == TripTemperatureStats.State.NOT_ENOUGH) {
            Text(
                stringResource(
                    R.string.trips_temp_not_enough,
                    TripTemperatureStats.MIN_TRIPS,
                    stats.tripsWithTemp,
                ),
                color = colors.textSecondary,
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 12.dp),
            )
            return@TechCard
        }
        Box(modifier = Modifier.fillMaxWidth().height(chartHeight).padding(top = 8.dp)) {
            ScatterChart(stats)
        }
        if (stats.state == TripTemperatureStats.State.NARROW_RANGE) {
            stats.observedRange?.let { (lo, hi) ->
                Text(
                    stringResource(R.string.trips_temp_narrow_note, signed(lo), signed(hi)),
                    color = colors.textMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

internal const val SCATTER_CELL_PX = 2f
private const val SCATTER_DOT_ALPHA = 0.85f

internal data class ScatterPlotBounds(
    val leftPad: Float,
    val topPad: Float,
    val plotWidth: Float,
    val plotHeight: Float,
)

internal data class CachedScatterDot(
    val x: Float,
    val y: Float,
    val color: Color,
    val big: Boolean,
)

/**
 * Deduplicates overlapping scatter points onto a [cellSizePx] pixel grid while preserving
 * `big = true` whenever any long trip falls inside a cell.
 */
internal fun deduplicateScatterDots(
    stats: TripTemperatureStats,
    pointColors: List<Color>,
    bounds: ScatterPlotBounds,
    cellSizePx: Float = SCATTER_CELL_PX,
): List<CachedScatterDot> {
    val points = stats.points
    if (points.isEmpty() || bounds.plotWidth <= 0f || bounds.plotHeight <= 0f) return emptyList()
    val xRange = stats.tempAxis
    val yRange = stats.consumptionAxis
    val xSpan = xRange.max - xRange.min
    val ySpan = yRange.max - yRange.min
    if (xSpan <= 0.0 || ySpan <= 0.0) return emptyList()

    val xScale = bounds.plotWidth / xSpan
    val yScale = bounds.plotHeight / ySpan
    val initialCap = minOf(points.size, 1024)
    val cellIndex = HashMap<Long, Int>(initialCap)
    val result = ArrayList<CachedScatterDot>(initialCap)

    for (i in points.indices) {
        val p = points[i]
        val x = bounds.leftPad + ((p.tempC - xRange.min) * xScale).toFloat()
        val y = bounds.topPad + bounds.plotHeight - ((p.kwhPer100km - yRange.min) * yScale).toFloat()
        val cx = (x / cellSizePx).toInt()
        val cy = (y / cellSizePx).toInt()
        val key = (cx.toLong() shl 32) or (cy.toLong() and 0xFFFF_FFFFL)
        val existingIdx = cellIndex[key]
        if (existingIdx == null) {
            cellIndex[key] = result.size
            result.add(
                CachedScatterDot(
                    x = x,
                    y = y,
                    color = pointColors[i].copy(alpha = SCATTER_DOT_ALPHA),
                    big = p.big,
                )
            )
        } else if (p.big && !result[existingIdx].big) {
            val prev = result[existingIdx]
            result[existingIdx] = prev.copy(
                color = pointColors[i].copy(alpha = SCATTER_DOT_ALPHA),
                big = true,
            )
        }
    }
    return result
}

/**
 * Scatter of trip consumption against outside temperature, on the same grid as the trips
 * bar chart: monospace axis labels, one dot per trip, a median line only when the data is wide
 * enough to carry one.
 */
@Composable
private fun ScatterChart(stats: TripTemperatureStats) {
    val colors = BydTheme.colors
    val thresholds = LocalConsumptionThresholds.current
    val density = LocalDensity.current.density
    val pointColors = remember(stats.points, thresholds, colors) {
        stats.points.map { consumptionColor(it.kwhPer100km, thresholds.good, thresholds.bad, colors) }
    }
    val trendColor = colors.accentBlue
    val gridColor = colors.chartGrid
    val axisPaint = remember(colors, density) {
        AndroidPaint().apply {
            color = colors.textMuted.toArgb()
            textSize = 11f * density
            isAntiAlias = true
            typeface = android.graphics.Typeface.MONOSPACE
        }
    }

    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .drawWithCache {
                val leftPad = 40f * density
                val bottomPad = 22f * density
                val topPad = 6f * density
                val plotWidth = size.width - leftPad
                val plotHeight = size.height - bottomPad - topPad
                if (plotWidth <= 0f || plotHeight <= 0f) {
                    return@drawWithCache onDrawBehind {}
                }

                val xRange = stats.tempAxis
                val yRange = stats.consumptionAxis
                fun xOf(tempC: Double): Float =
                    leftPad + (((tempC - xRange.min) / (xRange.max - xRange.min)) * plotWidth).toFloat()
                fun yOf(kwh: Double): Float =
                    topPad + plotHeight - (((kwh - yRange.min) / (yRange.max - yRange.min)) * plotHeight).toFloat()

                val gridRows = buildList {
                    var kwh = yRange.min
                    while (kwh <= yRange.max + 0.001) {
                        add(yOf(kwh) to "%.0f".format(kwh))
                        kwh += 5.0
                    }
                }
                val tempTicks = buildList {
                    var temp = xRange.min
                    while (temp <= xRange.max + 0.001) {
                        add(xOf(temp) to "%.0f".format(temp))
                        temp += 10.0
                    }
                }
                val dots = deduplicateScatterDots(
                    stats = stats,
                    pointColors = pointColors,
                    bounds = ScatterPlotBounds(leftPad, topPad, plotWidth, plotHeight),
                )
                val trendSegments = stats.trend.zipWithNext { a, b ->
                    Offset(xOf(a.tempC), yOf(a.kwhPer100km)) to Offset(xOf(b.tempC), yOf(b.kwhPer100km))
                }
                val smallRadius = 3.2f * density
                val bigRadius = 5f * density
                val trendStroke = 2f * density
                val yLabelX = leftPad - 6f * density
                val yLabelOffset = 4f * density
                val xLabelY = size.height - 6f * density

                onDrawBehind {
                    // Horizontal grid every 5 kWh/100 km, labelled on the left.
                    axisPaint.textAlign = AndroidPaint.Align.RIGHT
                    for ((y, label) in gridRows) {
                        drawLine(gridColor, Offset(leftPad, y), Offset(size.width, y), strokeWidth = 1f)
                        drawContext.canvas.nativeCanvas.drawText(label, yLabelX, y + yLabelOffset, axisPaint)
                    }

                    // Temperature ticks every 10 °C along the bottom.
                    axisPaint.textAlign = AndroidPaint.Align.CENTER
                    for ((x, label) in tempTicks) {
                        drawContext.canvas.nativeCanvas.drawText(label, x, xLabelY, axisPaint)
                    }

                    // Deduplicated trip dots; a long drive gets the bigger dot.
                    for (dot in dots) {
                        drawCircle(
                            color = dot.color,
                            radius = if (dot.big) bigRadius else smallRadius,
                            center = Offset(dot.x, dot.y),
                        )
                    }

                    // Median per 5 °C bin.
                    for ((start, end) in trendSegments) {
                        drawLine(
                            color = trendColor,
                            start = start,
                            end = end,
                            strokeWidth = trendStroke,
                        )
                    }
                }
            }
    )
}

@Composable
private fun StatsCard(stats: TripTemperatureStats) {
    val colors = BydTheme.colors
    TechCard(stringResource(R.string.trips_temp_card_stats)) {
        TechRow(stringResource(R.string.trips_temp_count), "${stats.tripsWithTemp}")
        MedianRow(R.string.trips_temp_median_cold, stats.medianCold)
        MedianRow(R.string.trips_temp_median_mild, stats.medianMild)
        MedianRow(R.string.trips_temp_median_warm, stats.medianWarm)
        TechRow(
            stringResource(R.string.trips_temp_winter_diff),
            stats.winterHigherPercent?.let { stringResource(R.string.trips_temp_percent, signed(it)) } ?: DASH,
            valueColor = if (stats.winterHigherPercent != null) colors.accentGreen else colors.textPrimary,
        )
        Box(modifier = Modifier.padding(top = 10.dp)) {
            SectionHeader(stringResource(R.string.trips_temp_verdict_header))
        }
        Text(verdictText(stats), color = colors.textSecondary, fontSize = 12.sp)
    }
}

@Composable
private fun MedianRow(labelRes: Int, median: Double?) {
    TechRow(
        stringResource(labelRes),
        median?.let { stringResource(R.string.trips_temp_kwh_per_100, it) } ?: DASH,
        valueColor = median?.let { consumptionColor(it) } ?: BydTheme.colors.textPrimary,
    )
}

@Composable
private fun verdictText(stats: TripTemperatureStats): String = when (stats.verdict) {
    TripTemperatureStats.Verdict.WINTER_HIGHER ->
        stringResource(R.string.trips_temp_verdict_winter, stats.winterHigherPercent ?: 0)
    TripTemperatureStats.Verdict.WINTER_NOT_HIGHER ->
        stringResource(R.string.trips_temp_verdict_not_higher, signed(stats.winterHigherPercent ?: 0))
    TripTemperatureStats.Verdict.NARROW_RANGE -> {
        val range = stats.observedRange
        if (range == null) stringResource(R.string.trips_temp_verdict_none)
        else stringResource(R.string.trips_temp_verdict_narrow, signed(range.first), signed(range.second))
    }
    TripTemperatureStats.Verdict.NONE -> stringResource(R.string.trips_temp_verdict_none)
}

/** «+10» / «−5» — the sign is part of the sentence, so it is written out. */
private fun signed(temp: Int): String = if (temp > 0) "+$temp" else "$temp"
