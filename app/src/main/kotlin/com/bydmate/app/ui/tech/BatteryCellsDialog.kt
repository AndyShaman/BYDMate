package com.bydmate.app.ui.tech

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.bydmate.app.R
import com.bydmate.app.domain.battery.CellAnalyzer
import com.bydmate.app.domain.battery.CellTileLevel
import com.bydmate.app.domain.battery.PackEvaluation
import com.bydmate.app.domain.battery.PackVerdictKind
import com.bydmate.app.helper.cells.CellStreamProtocol
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.theme.BydColors
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ScaledDialogContent
import kotlinx.coroutines.awaitCancellation
import kotlin.math.abs

private const val CELL_COLUMNS = 14
private const val CELL_COLUMNS_LARGE_FONT = 10
private const val CELL_LARGE_FONT_SCALE = 1.25f

/** Minimum spread between the coolest and warmest sensor that gets the two tinted. */
private const val TEMP_TINT_MIN_SPREAD_C = 2

/** Up to this many sensors share the width evenly; more scroll sideways. */
private const val TEMP_PILLS_FIT = 16

/**
 * «Ячейки батареи»: every cell of the pack as a colour tile with its voltage, live while the
 * window is open (the stream stops when it closes). Colours only where the reading is honest:
 * parked, off the charger, 20..80 % SOC; otherwise the tiles stay neutral and the header says why.
 * A tap on a cell shows its course across the stored snapshots, a second tap hides it.
 */
@Composable
internal fun BatteryCellsDialog(onDismiss: () -> Unit, viewModel: BatteryCellsViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // The stream runs only while the app is on screen: going to the background stops it.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, viewModel) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.open()
            try {
                awaitCancellation()
            } finally {
                viewModel.close()
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        ScaledDialogContent {
            val colors = BydTheme.colors
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
                border = BorderStroke(1.dp, colors.cardBorder),
                modifier = Modifier
                    .systemBarsPadding()
                    .widthIn(max = 1216.dp)
                    .fillMaxWidth()
                    .padding(24.dp),
            ) {
                Column(modifier = Modifier.padding(start = 14.dp, end = 18.dp, top = 8.dp, bottom = 14.dp)) {
                    val (verdict, verdictColor) = verdictLine(state, colors)
                    val eval = state.evaluation
                    BydModalHeader(
                        title = stringResource(R.string.cells_title),
                        onClose = onDismiss,
                        subtitle = verdict,
                        subtitleColor = verdictColor,
                        trailing = if (eval != null) {
                            { HeaderSummary(eval, state.tempsC) }
                        } else {
                            null
                        },
                    )
                    when (state.phase) {
                        CellsPhase.UNAVAILABLE -> Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 160.dp)
                                .padding(horizontal = 48.dp, vertical = 24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                stringResource(R.string.cells_unavailable),
                                color = colors.textSecondary,
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                textAlign = TextAlign.Center,
                            )
                        }
                        CellsPhase.COLLECTING, CellsPhase.LIVE -> Body(state, viewModel::toggleCell)
                    }
                }
            }
        }
    }
}

@Composable
private fun Body(state: BatteryCellsUiState, onCell: (Int) -> Unit) {
    val colors = BydTheme.colors
    if (state.phase == CellsPhase.COLLECTING) {
        LinearProgressIndicator(
            color = colors.accentBlue,
            trackColor = colors.barTrack,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 8.dp)
                .height(2.dp),
        )
    }
    Column(modifier = Modifier.padding(top = 4.dp)) {
        CellGrid(state, onCell, Modifier.weight(1f, fill = false))
        state.detail?.let { CellDetailStrip(it, state.evaluation, state.batTempMinC) }
        if (state.tempsC.any { it != CellStreamProtocol.TEMP_MISSING }) TemperatureStrip(state.tempsC)
    }
}

@Composable
private fun CellGrid(state: BatteryCellsUiState, onCell: (Int) -> Unit, modifier: Modifier) {
    val columns = if (LocalDensity.current.fontScale >= CELL_LARGE_FONT_SCALE) CELL_COLUMNS_LARGE_FONT else CELL_COLUMNS
    val eval = state.evaluation
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        itemsIndexed(state.cellsMv) { i, mv ->
            val index1 = i + 1
            CellTile(
                index1Based = index1,
                mv = mv,
                level = eval?.tileLevels?.getOrNull(i) ?: CellTileLevel.NEUTRAL,
                marker = when (index1) {
                    eval?.minCellIndex1Based -> Marker.MIN
                    eval?.maxCellIndex1Based -> Marker.MAX
                    else -> null
                },
                selected = state.detail?.cellIndex1Based == index1,
                onClick = { if (mv > 0) onCell(index1) },
            )
        }
    }
}

private enum class Marker { MIN, MAX }

@Composable
private fun CellTile(
    index1Based: Int,
    mv: Int,
    level: CellTileLevel,
    marker: Marker?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(7.dp)
    val (bg, border, valueColor) = when (level) {
        CellTileLevel.OK -> Triple(colors.accentGreenBg, colors.accentGreenBorder, colors.textPrimary)
        CellTileLevel.WARN -> Triple(colors.socYellowBg, colors.socYellowBorder, colors.socYellow)
        CellTileLevel.CRIT -> Triple(colors.socRedBg, colors.socRedBorder, colors.socRed)
        CellTileLevel.NEUTRAL -> Triple(colors.navyMid, colors.cardBorder, colors.textPrimary)
    }
    Column(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(if (selected) 2.dp else 1.dp, if (selected) colors.accentBlue else border, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            MonoText("#$index1Based", colors.textMuted, 9.sp, Modifier.weight(1f))
            when (marker) {
                Marker.MIN -> MonoText("▼", if (level == CellTileLevel.CRIT) colors.socRed else colors.accentBlue, 9.sp, bold = true)
                Marker.MAX -> MonoText("▲", colors.accentGreen, 9.sp, bold = true)
                null -> Unit
            }
        }
        MonoText(if (mv > 0) "%.3f".format(mv / 1000.0) else DASH, valueColor, 12.sp, bold = true)
    }
}

@Composable
private fun RowScope.HeaderSummary(eval: PackEvaluation, tempsC: List<Int>) {
    val colors = BydTheme.colors
    val honest = eval.honestConditions
    val deltaColor = when {
        !honest -> colors.textPrimary
        eval.deltaMv >= CellAnalyzer.SPREAD_CRIT_MV -> colors.socRed
        eval.deltaMv >= CellAnalyzer.SPREAD_WARN_MV -> colors.socYellow
        else -> colors.accentGreen
    }
    val minColor = when (eval.tileLevels.getOrNull(eval.minCellIndex1Based - 1)) {
        CellTileLevel.CRIT -> colors.socRed
        CellTileLevel.WARN -> colors.socYellow
        else -> colors.accentBlue
    }
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
        SummaryItem("min", stringResource(R.string.battery_health_cell_voltage_value, eval.minMv / 1000.0), minColor, "#${eval.minCellIndex1Based}")
        SummaryItem("max", stringResource(R.string.battery_health_cell_voltage_value, eval.maxMv / 1000.0), colors.textPrimary, "#${eval.maxCellIndex1Based}")
        SummaryItem("Δ", stringResource(R.string.tech_value_mv, eval.deltaMv), deltaColor, null)
        val sensors = tempsC.filter { it != CellStreamProtocol.TEMP_MISSING }
        if (sensors.isNotEmpty()) {
            MonoText(stringResource(R.string.cells_temp_range, sensors.min(), sensors.max()), colors.textPrimary, 13.sp, bold = true)
        }
    }
}

@Composable
private fun SummaryItem(label: String, value: String, valueColor: Color, cell: String?) {
    val colors = BydTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.Bottom) {
        Text(label, color = colors.textMuted, fontSize = 11.sp, maxLines = 1, softWrap = false)
        MonoText(value, valueColor, 13.sp, bold = true)
        cell?.let { MonoText(it, colors.textMuted, 11.sp) }
    }
}

@Composable
private fun CellDetailStrip(detail: CellDetail, eval: PackEvaluation?, batTempMinC: Int?) {
    val colors = BydTheme.colors
    val warnMv = CellAnalyzer.tileWarnMv(batTempMinC)
    val lineColor = when {
        eval?.honestConditions != true -> colors.accentBlue
        abs(detail.deviationMv) > CellAnalyzer.TILE_CRIT_MV -> colors.socRed
        abs(detail.deviationMv) >= warnMv -> colors.socYellow
        else -> colors.accentGreen
    }
    val points = detail.series
    val trend = when {
        points.size < 2 -> stringResource(R.string.cells_trend_none)
        detail.laggard != null -> stringResource(R.string.cells_trend_low, detail.laggard.timesLow, detail.laggard.snapshots)
        else -> {
            val off = points.count { abs(it.deviationMv) >= warnMv }
            if (off == 0) {
                stringResource(R.string.cells_trend_steady, points.size)
            } else {
                stringResource(R.string.cells_trend_varied, off, points.size)
            }
        }
    }
    Row(
        modifier = Modifier
            .padding(top = 8.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(colors.cardSurfaceElevated)
            .border(1.dp, colors.cardBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.widthIn(min = 220.dp, max = 420.dp)) {
            MonoText(
                stringResource(R.string.cells_cell_detail, detail.cellIndex1Based, detail.voltageMv / 1000.0, detail.deviationMv),
                colors.textPrimary,
                13.sp,
                bold = true,
            )
            Text(trend, color = colors.textSecondary, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (points.size < 2) {
            Spacer(modifier = Modifier.weight(1f))
            return@Row
        }
        // The cell's distance from the pack median per snapshot, around a dashed zero line.
        val values = points.map { it.deviationMv }
        Canvas(modifier = Modifier.weight(1f).height(30.dp)) {
            val pad = 4.dp.toPx()
            val lo = minOf(values.min(), -SPARK_MIN_SPAN_MV).toFloat()
            val hi = maxOf(values.max(), SPARK_MIN_SPAN_MV / 2).toFloat()
            val yOf = { v: Float -> pad + (1f - (v - lo) / (hi - lo)) * (size.height - pad * 2) }
            val xOf = { i: Int -> pad + i.toFloat() / (values.size - 1) * (size.width - pad * 2) }
            drawLine(
                color = colors.chartGrid,
                start = Offset(pad, yOf(0f)),
                end = Offset(size.width - pad, yOf(0f)),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())),
            )
            val path = Path()
            values.forEachIndexed { i, v ->
                if (i == 0) path.moveTo(xOf(i), yOf(v.toFloat())) else path.lineTo(xOf(i), yOf(v.toFloat()))
            }
            drawPath(path, lineColor, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            values.forEachIndexed { i, v -> drawCircle(lineColor, radius = 2.5.dp.toPx(), center = Offset(xOf(i), yOf(v.toFloat()))) }
        }
    }
}

/** Smallest range the sparkline spans below zero, so a steady cell does not look like a cliff. */
private const val SPARK_MIN_SPAN_MV = 10

@Composable
private fun TemperatureStrip(tempsC: List<Int>) {
    val colors = BydTheme.colors
    val present = tempsC.filter { it != CellStreamProtocol.TEMP_MISSING }
    val min = present.min()
    val max = present.max()
    val tinted = max - min >= TEMP_TINT_MIN_SPREAD_C
    // A usual pack (12..16 sensors) spreads its pills over the width; a larger one scrolls.
    val fits = tempsC.size <= TEMP_PILLS_FIT
    Column(modifier = Modifier.padding(top = 8.dp)) {
        Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(colors.divider))
        Row(
            modifier = Modifier.padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Outlined.Thermostat, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(18.dp))
            Row(
                modifier = if (fits) Modifier.weight(1f) else Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                tempsC.forEachIndexed { i, t ->
                    val missing = t == CellStreamProtocol.TEMP_MISSING
                    val (bg, border, valueColor) = when {
                        missing -> Triple(colors.navyMid, colors.cardBorder, colors.textMuted)
                        tinted && t == min -> Triple(colors.accentBlueBg, colors.accentBlue, colors.accentBlue)
                        tinted && t == max -> Triple(colors.socYellowBg, colors.socYellowBorder, colors.accentOrange)
                        else -> Triple(colors.navyMid, colors.cardBorder, colors.textPrimary)
                    }
                    Row(
                        modifier = (if (fits) Modifier.weight(1f) else Modifier)
                            .clip(RoundedCornerShape(7.dp))
                            .background(bg)
                            .border(1.dp, border, RoundedCornerShape(7.dp))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        MonoText("#${i + 1}", colors.textMuted, 9.sp)
                        MonoText(if (missing) DASH else "$t°", valueColor, 12.sp, bold = true)
                    }
                }
            }
        }
    }
}

@Composable
private fun MonoText(text: String, color: Color, size: TextUnit, modifier: Modifier = Modifier, bold: Boolean = false) {
    Text(
        text,
        color = color,
        fontSize = size,
        fontFamily = FontFamily.Monospace,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Clip,
        modifier = modifier,
    )
}

/** The header's verdict line and its colour; null while there is nothing to judge. */
@Composable
private fun verdictLine(state: BatteryCellsUiState, colors: BydColors): Pair<String?, Color> {
    if (state.phase == CellsPhase.COLLECTING) return stringResource(R.string.cells_verdict_collecting) to colors.textSecondary
    val eval = state.evaluation ?: return null to colors.textSecondary
    return when (eval.verdict) {
        PackVerdictKind.OK -> stringResource(R.string.cells_verdict_ok) to colors.accentGreen
        PackVerdictKind.WARN_SPREAD -> stringResource(R.string.cells_verdict_warn_spread, eval.deltaMv) to colors.socYellow
        PackVerdictKind.CRIT_SPREAD -> stringResource(R.string.cells_verdict_crit_spread, eval.deltaMv) to colors.socRed
        PackVerdictKind.PERSISTENT_LAGGARD -> {
            val lag = eval.topLaggard
            if (lag == null) {
                stringResource(R.string.cells_verdict_ok) to colors.accentGreen
            } else {
                stringResource(R.string.cells_verdict_laggard, lag.cellIndex1Based, lag.timesLow, lag.snapshots) to colors.socYellow
            }
        }
        PackVerdictKind.CHARGING -> stringResource(R.string.cells_verdict_charging) to colors.textSecondary
        PackVerdictKind.DRIVING -> stringResource(R.string.cells_verdict_driving) to colors.textSecondary
        PackVerdictKind.HIGH_CURRENT -> stringResource(R.string.cells_verdict_high_current) to colors.textSecondary
        // No live SOC at all (the service is not running): numbers only, nothing to say about them.
        PackVerdictKind.OUTSIDE_SOC_BAND ->
            state.soc?.let { stringResource(R.string.cells_verdict_soc_band, it) } to colors.textSecondary
    }
}
