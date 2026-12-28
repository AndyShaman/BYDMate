package com.bydmate.app.ui.trips

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.components.BydCapsuleTab
import com.bydmate.app.ui.components.BydCapsuleTray
import com.bydmate.app.ui.components.CapsuleTouchTargetMin
import com.bydmate.app.ui.components.bydGlassSurface
import com.bydmate.app.ui.components.bydRecessedWell
import androidx.compose.ui.semantics.Role
import com.bydmate.app.ui.theme.BydPolishColors
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.ui.components.consumptionColor
import com.bydmate.app.ui.components.formatTime
import com.bydmate.app.ui.theme.BydTheme
import android.graphics.Paint as AndroidPaint
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import java.text.SimpleDateFormat
import java.util.Date

internal fun visibleChartBars(state: TripsUiState): Pair<List<ChartBar>, Int?> =
    if (state.chartBarsMetric == state.chartMetric) {
        state.chartBars to state.selectedBarIndex
    } else {
        emptyList<ChartBar>() to null
    }

@Composable
fun TripsScreen(
    onOpenTemperature: () -> Unit = {},
    pendingPeriod: TripPeriod? = null,
    onConsumePendingPeriod: () -> Unit = {},
    pendingTrip: TripEntity? = null,
    onConsumePendingTrip: () -> Unit = {},
    viewModel: TripsViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = BydTheme.colors

    LaunchedEffect(pendingPeriod) {
        if (pendingPeriod != null) {
            viewModel.setPeriod(pendingPeriod)
            onConsumePendingPeriod()
        }
    }
    LaunchedEffect(pendingTrip) {
        if (pendingTrip != null) {
            viewModel.selectTrip(pendingTrip)
            onConsumePendingTrip()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        // Period & filter chips in recessed glass capsule trays
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BydCapsuleTray {
                BydCapsuleTab(stringResource(R.string.dashboard_period_day), state.period == TripPeriod.TODAY, { viewModel.setPeriod(TripPeriod.TODAY) })
                BydCapsuleTab(stringResource(R.string.dashboard_period_week), state.period == TripPeriod.WEEK, { viewModel.setPeriod(TripPeriod.WEEK) })
                BydCapsuleTab(stringResource(R.string.dashboard_period_month), state.period == TripPeriod.MONTH, { viewModel.setPeriod(TripPeriod.MONTH) })
                BydCapsuleTab(stringResource(R.string.dashboard_period_year), state.period == TripPeriod.YEAR, { viewModel.setPeriod(TripPeriod.YEAR) })
                BydCapsuleTab(stringResource(R.string.dashboard_period_all), state.period == TripPeriod.ALL, { viewModel.setPeriod(TripPeriod.ALL) })
            }
            BydCapsuleTray {
                BydCapsuleTab(stringResource(R.string.trips_filter_all), state.filter == TripFilter.ALL, { viewModel.setFilter(TripFilter.ALL) })
                BydCapsuleTab(stringResource(R.string.trips_filter_trips_only), state.filter == TripFilter.TRIPS_ONLY, { viewModel.setFilter(TripFilter.TRIPS_ONLY) })
                BydCapsuleTab(stringResource(R.string.trips_filter_stops_only), state.filter == TripFilter.STOPS_ONLY, { viewModel.setFilter(TripFilter.STOPS_ONLY) })
            }
            Spacer(modifier = Modifier.weight(1f))
            // Opens the «Расход и температура» screen; it is not a period, so it never latches.
            TemperatureChip(onOpenTemperature)
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(modifier = Modifier.fillMaxSize()) {
            // Left: trip list (65%)
            if (state.months.isEmpty()) {
                Column(
                    modifier = Modifier.weight(0.65f).fillMaxHeight(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        stringResource(emptyTripsStringRes(state.period, state.hasTripsBeforeFilter)),
                        color = colors.textSecondary,
                        fontSize = 16.sp,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                val timeColWidth = rememberTimeColumnWidth()
                LazyColumn(
                    modifier = Modifier.weight(0.65f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    for (month in state.months) {
                        item(key = "month_${month.yearMonth}", contentType = "month") {
                            MonthHeader(
                                month = month,
                                expanded = month.yearMonth in state.expandedMonths,
                                currencySymbol = state.currencySymbol,
                                hybrid = state.vehicleKind == VehicleKind.HYBRID,
                                onClick = { viewModel.toggleMonth(month.yearMonth) }
                            )
                        }
                        if (month.yearMonth in state.expandedMonths) {
                            for (day in month.days) {
                                item(key = "day_${month.yearMonth}_${day.key}", contentType = "day") {
                                    DayHeader(
                                        day = day,
                                        expanded = day.key in state.expandedDays,
                                        currencySymbol = state.currencySymbol,
                                        hybrid = state.vehicleKind == VehicleKind.HYBRID,
                                        onClick = { viewModel.toggleDay(day.key) }
                                    )
                                }
                                if (day.key in state.expandedDays) {
                                    item(key = "header_${month.yearMonth}_${day.key}", contentType = "header") {
                                        ColumnHeaders(currencySymbol = state.currencySymbol, timeColWidth = timeColWidth,
                                            kind = state.vehicleKind)
                                    }
                                    for (trip in day.trips) {
                                        item(key = "trip_${trip.id}", contentType = "trip") {
                                            TripRow(
                                                trip = trip,
                                                currencySymbol = state.currencySymbol,
                                                timeColWidth = timeColWidth,
                                                kind = state.vehicleKind,
                                                onClick = { viewModel.selectTrip(trip) },
                                                onLongClick = { viewModel.onLongPressTrip(trip) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Vertical divider
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(1.dp)
                    .background(colors.cardBorder.copy(alpha = 0.5f))
            )

            // Right: chart panel (35%)
            val (chartBars, chartSelectedIndex) = visibleChartBars(state)
            ChartPanel(
                // Never label bars with a newer metric than the one that produced them.
                bars = chartBars,
                metric = state.chartMetric,
                selectedIndex = chartSelectedIndex,
                currencySymbol = state.currencySymbol,
                stopsOnly = state.filter == TripFilter.STOPS_ONLY,
                onMetricChange = { viewModel.setChartMetric(it) },
                onBarSelect = { viewModel.selectBar(it) },
                modifier = Modifier.weight(0.35f).fillMaxHeight()
            )
        }
    }

    // Trip detail dialog
    state.selectedTrip?.let { trip ->
        TripDetailDialog(
            trip = trip,
            points = state.selectedTripPoints,
            currencySymbol = state.currencySymbol,
            tileSource = state.mapTileSource,
            hybrid = state.vehicleKind == VehicleKind.HYBRID,
            preparedDetail = state.selectedTripDetail,
            onDismiss = { viewModel.clearSelectedTrip() }
        )
    }

    // Long-press action dialog
    state.selectedTripForAction?.let { trip ->
        TripActionDialog(
            trip = trip,
            onDismiss = { viewModel.onDismissActionSheet() },
            onDeletePrompt = { viewModel.onConfirmDeletePrompt() },
        )
    }

    // Delete confirmation dialog
    state.deleteConfirmTrip?.let { trip ->
        AppAlertDialog(
            onDismissRequest = { viewModel.onDismissDeleteConfirm() },
            title = { Text(stringResource(R.string.trips_delete_dialog_title), color = colors.textPrimary) },
            text = {
                Text(
                    stringResource(R.string.trips_delete_dialog_text, trip.distanceKm?.let { "%.1f".format(it) } ?: "-"),
                    color = colors.textSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.onConfirmDelete() },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.charges_action_delete), color = colors.socRed)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { viewModel.onDismissDeleteConfirm() },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.settings_cancel_button), color = colors.textSecondary)
                }
            },
            containerColor = colors.cardSurface,
        )
    }
}

@Composable
private fun MonthHeader(month: MonthGroup, expanded: Boolean, currencySymbol: String, hybrid: Boolean, onClick: () -> Unit) {
    val colors = BydTheme.colors
    // Reading LocalConfiguration ties this to the app language, so the label
    // recomposes on an in-place locale switch instead of staying in the old language.
    val locale = LocalConfiguration.current.locales[0]
    val monthLabel = remember(month.yearMonth, locale) {
        SimpleDateFormat("LLLL yyyy", locale)
            .format(Date(month.days.first().trips.first().startTs))
            .replaceFirstChar { it.uppercase() }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.cardSurface.copy(alpha = 0.7f))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            Text(if (expanded) "▼" else "▶", color = colors.accentGreen, fontSize = 12.sp)
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                monthLabel,
                color = colors.textPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.trips_km_value, month.totalKm), color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                maxLines = 1, modifier = Modifier.widthIn(min = 64.dp))
            Text(stringResource(R.string.trips_kwh_value, month.totalKwh), color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                maxLines = 1, modifier = Modifier.widthIn(min = 84.dp))
            AggregatePer100(month.avgConsumption, month.kwhPer100, month.totalLiters, month.litersKm, hybrid)
            Text("%.2f %s".format(month.totalCost, currencySymbol), color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                maxLines = 1, modifier = Modifier.widthIn(min = 68.dp))
        }
    }
}

@Composable
private fun DayHeader(day: DayGroup, expanded: Boolean, currencySymbol: String, hybrid: Boolean, onClick: () -> Unit) {
    val colors = BydTheme.colors
    // See MonthHeader: format the weekday in the UI so it follows the app language.
    val locale = LocalConfiguration.current.locales[0]
    val weekday = remember(day.key, locale) {
        SimpleDateFormat("EEE", locale).format(Date(day.trips.first().startTs))
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(colors.cardSurface.copy(alpha = 0.4f))
            .clickable { onClick() }
            .padding(start = 20.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f),
        ) {
            Text(if (expanded) "▼" else "▶", color = colors.accentBlue, fontSize = 12.sp)
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                "${day.date} ($weekday)",
                color = colors.textPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.trips_km_decimal_value, day.totalKm), color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                maxLines = 1, modifier = Modifier.widthIn(min = 64.dp))
            Text(stringResource(R.string.trips_kwh_decimal_value, day.totalKwh), color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                maxLines = 1, modifier = Modifier.widthIn(min = 84.dp))
            AggregatePer100(day.avgConsumption, day.kwhPer100, day.totalLiters, day.litersKm, hybrid)
            Text("%.2f %s".format(day.totalCost, currencySymbol), color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                maxLines = 1, modifier = Modifier.widthIn(min = 68.dp))
        }
    }
}

/**
 * "/100" of a day or month header. On a hybrid, a period with fuel uses [periodPer100Cell] so
 * electric and fuel consumption show side by side uncoloured over [litersKm], or litres only when
 * no trip carries kWh (#458); without fuel, today's coloured kWh/100 stays.
 */
@Composable
private fun AggregatePer100(
    avgConsumption: Double,
    kwhPer100: Double?,
    totalLiters: Double?,
    litersKm: Double?,
    hybrid: Boolean,
) {
    val colors = BydTheme.colors
    if (hybrid) {
        val cell = periodPer100Cell(kwhPer100, totalLiters, litersKm, stringResource(R.string.dashboard_unit_liters))
        if (!cell.colored) {
            Text(
                if (cell.text == "—") cell.text else "${cell.text}/100",
                color = colors.textPrimary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
                fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(min = 72.dp),
            )
            return
        }
    }
    Text(
        "%.1f/100".format(avgConsumption),
        color = consumptionColor(avgConsumption), fontSize = 12.sp,
        fontFamily = FontFamily.Monospace, textAlign = TextAlign.End,
        fontWeight = FontWeight.Medium,
        maxLines = 1, modifier = Modifier.widthIn(min = 72.dp),
    )
}

private val TimeColumnStyle = TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace)

// The time cell must hold "HH:mm – HH:mm" on one line at every text size and font: a fixed
// dp width let the end time wrap onto a second line that maxLines = 1 dropped.
@Composable
private fun rememberTimeColumnWidth(): Dp {
    val measurer = rememberTextMeasurer()
    val style = LocalTextStyle.current.merge(TimeColumnStyle)
    val density = LocalDensity.current
    return remember(measurer, style, density) {
        val px = measurer.measure("00:00 – 00:00", style, softWrap = false).size.width
        with(density) { px.toDp() }.coerceAtLeast(96.dp)
    }
}

@Composable
private fun ColumnHeaders(currencySymbol: String, timeColWidth: Dp, kind: VehicleKind) {
    val colors = BydTheme.colors
    val w = tripsColumnWidthsDp(kind)
    val hybrid = kind == VehicleKind.HYBRID
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 12.dp, top = 4.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.trips_col_time), color = colors.textMuted, fontSize = 11.sp, maxLines = 1, softWrap = false, modifier = Modifier.width(timeColWidth))
        Text(stringResource(R.string.trips_col_duration), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false, modifier = Modifier.width(w[0].dp))
        Text(stringResource(R.string.trips_col_km), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false, modifier = Modifier.width(w[1].dp))
        Text(stringResource(R.string.trips_col_soc), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false, modifier = Modifier.width(w[2].dp))
        Text(stringResource(R.string.trips_col_kwh), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false, modifier = Modifier.width(w[3].dp))
        if (hybrid) {
            Text(stringResource(R.string.dashboard_unit_liters), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End,
                maxLines = 1, softWrap = false, modifier = Modifier.width(w[4].dp))
        }
        Text("/100", color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false, modifier = Modifier.width(w[w.size - 2].dp))
        Text(currencySymbol.lowercase(), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, maxLines = 1, softWrap = false, modifier = Modifier.width(w.last().dp))
    }
    HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.5f), thickness = 0.5.dp,
        modifier = Modifier.padding(start = 24.dp, end = 12.dp))
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TripRow(
    trip: TripEntity,
    currencySymbol: String,
    timeColWidth: Dp,
    kind: VehicleKind,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val colors = BydTheme.colors
    val w = tripsColumnWidthsDp(kind)
    val hybrid = kind == VehicleKind.HYBRID
    val isStop = (trip.distanceKm ?: 0.0) == 0.0
    val time = formatTime(trip.startTs)
    val endTime = trip.endTs?.let { formatTime(it) } ?: ""
    val dist = trip.distanceKm?.let { "%.1f".format(it) } ?: "—"
    val dur = if (trip.endTs != null) formatDurationHm(trip.startTs, trip.endTs) else "—"
    val kwh = trip.kwhConsumed?.let { "%.1f".format(it) } ?: "—"
    val per100 = trip.kwhPer100km?.let { "%.1f".format(it) } ?: "—"
    val cost = trip.cost?.let { "%.2f".format(it) } ?: "—"
    val consColor = trip.kwhPer100km?.let { consumptionColor(it) } ?: colors.textSecondary
    val hasSoc = !isStop && trip.socStart != null && trip.socEnd != null
    val socText = if (hasSoc) "${trip.socStart}→${trip.socEnd}" else "—"

    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(start = 24.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Time range
            Text(
                "$time – $endTime",
                color = if (isStop) colors.textMuted else colors.textSecondary,
                fontSize = TimeColumnStyle.fontSize, fontFamily = TimeColumnStyle.fontFamily,
                maxLines = 1,
                modifier = Modifier.width(timeColWidth)
            )
            // Duration (compact H:MM, language-neutral so it never wraps the cell)
            Text(dur, color = if (isStop) colors.textMuted else colors.textSecondary,
                fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                maxLines = 1,
                textAlign = TextAlign.End, modifier = Modifier.width(w[0].dp))
            // Distance
            Text(
                if (isStop) "0.0" else dist,
                color = if (isStop) colors.textMuted else colors.textPrimary,
                fontSize = 14.sp, fontFamily = FontFamily.Monospace,
                fontWeight = if (!isStop) FontWeight.Medium else FontWeight.Normal,
                textAlign = TextAlign.End,
                modifier = Modifier.width(w[1].dp)
            )
            // SOC start→end (— when no session bookmark matched, or this is a stop)
            Text(
                socText,
                color = if (hasSoc) colors.textSecondary else colors.textMuted,
                fontSize = 13.sp, fontFamily = FontFamily.Monospace,
                maxLines = 1,
                textAlign = TextAlign.End,
                modifier = Modifier.width(w[2].dp)
            )
            // kWh
            Text(kwh, color = if (isStop) colors.textMuted else colors.textSecondary,
                fontSize = 14.sp, fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End, modifier = Modifier.width(w[3].dp))
            if (hybrid) {
                HybridTripCells(trip, isStop, litersWidth = w[4].dp, per100Width = w[5].dp)
            } else {
                // /100
                Text(
                    if (isStop) "—" else per100,
                    color = if (isStop) colors.textMuted else consColor,
                    fontSize = 14.sp, fontFamily = FontFamily.Monospace,
                    fontWeight = if (!isStop) FontWeight.Medium else FontWeight.Normal,
                    textAlign = TextAlign.End,
                    modifier = Modifier.width(w[4].dp)
                )
            }
            // Cost (currency code is shown in day/month headers)
            Text(
                cost,
                color = if (isStop) colors.textMuted else colors.textSecondary,
                fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
                modifier = Modifier.width(w.last().dp)
            )
        }
        HorizontalDivider(color = colors.cardBorder.copy(alpha = 0.3f), thickness = 0.5.dp,
            modifier = Modifier.padding(start = 24.dp, end = 12.dp))
    }
}

/** DM-i: the «л» cell and the «/100» cell with the litre rule ([per100Cell]). */
@Composable
private fun HybridTripCells(trip: TripEntity, isStop: Boolean, litersWidth: Dp, per100Width: Dp) {
    val colors = BydTheme.colors
    val liters = trip.fuelLiters
    val burned = liters != null && liters > 0.0
    Text(
        litersCell(liters),
        color = if (burned) colors.accentOrange else colors.textMuted,
        fontSize = 14.sp, fontFamily = FontFamily.Monospace,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.End, modifier = Modifier.width(litersWidth)
    )
    val per100 = trip.kwhPer100km
    val cell = per100Cell(per100, liters, trip.distanceKm, stringResource(R.string.dashboard_unit_liters))
    Text(
        if (isStop) "—" else cell.text,
        color = when {
            isStop -> colors.textMuted
            cell.colored && per100 != null -> consumptionColor(per100)
            burned -> colors.textPrimary
            else -> colors.textSecondary
        },
        fontSize = 14.sp, fontFamily = FontFamily.Monospace,
        fontWeight = if (!isStop) FontWeight.Medium else FontWeight.Normal,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.End,
        modifier = Modifier.width(per100Width)
    )
}

@Composable
private fun TripActionDialog(
    trip: TripEntity,
    onDismiss: () -> Unit,
    onDeletePrompt: () -> Unit,
) {
    val colors = BydTheme.colors
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurface,
        title = {
            Text(
                "${formatTime(trip.startTs)} • ${trip.distanceKm?.let { "%.1f".format(it) } ?: "-"} ${stringResource(R.string.trips_col_km)}",
                color = colors.textPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onDeletePrompt)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.charges_action_delete), color = colors.socRed, fontSize = 16.sp)
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.settings_cancel_button), color = colors.textSecondary)
            }
        },
    )
}

// Trip-list duration as compact H:MM (e.g. 1:40, 0:34). Language-neutral and
// narrow enough to fit the "длит." column without wrapping; the trip detail
// dialog keeps the full localized "1 ч 40 мин" form via components.formatDuration.
private fun formatDurationHm(startTs: Long, endTs: Long): String {
    val totalMin = ((endTs - startTs) / 60_000L).coerceAtLeast(0L)
    val hours = totalMin / 60
    val minutes = totalMin % 60
    return "%d:%02d".format(hours, minutes)
}

/** Returns whether the `/100` consumption metric tab is meaningful for the current filter. */
internal fun isPer100MetricEnabled(stopsOnly: Boolean): Boolean = !stopsOnly

/**
 * Computes top and bottom bar gradient colors by multiplying each endpoint's own alpha by [alpha],
 * preserving vertical fade in Dark mode where both stops share the same green RGB.
 */
internal fun chartBarGradientColors(polish: BydPolishColors, alpha: Float): Pair<Color, Color> =
    polish.chartBarTop.copy(alpha = polish.chartBarTop.alpha * alpha) to
        polish.chartBarBottom.copy(alpha = polish.chartBarBottom.alpha * alpha)

/** Pill-shaped glass door chip outlined green so it reads as navigation, not a filter. */
@Composable
private fun TemperatureChip(onClick: () -> Unit) {
    val colors = BydTheme.colors
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .heightIn(min = CapsuleTouchTargetMin)
            .widthIn(min = CapsuleTouchTargetMin)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .heightIn(min = 36.dp)
                .bydGlassSurface(cornerRadius = 99.dp, borderOverride = colors.accentGreenBorder)
                .padding(horizontal = 14.dp, vertical = 6.dp),
        ) {
            Text(
                text = stringResource(R.string.trips_temp_chip),
                color = colors.accentGreen,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ChartPanel(
    bars: List<ChartBar>,
    metric: ChartMetric,
    selectedIndex: Int?,
    currencySymbol: String,
    stopsOnly: Boolean,
    onMetricChange: (ChartMetric) -> Unit,
    onBarSelect: (Int?) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = BydTheme.colors
    Column(
        modifier = modifier.padding(start = 12.dp, end = 8.dp, top = 4.dp, bottom = 8.dp)
    ) {
        // Metric chips in recessed capsule tray
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            BydCapsuleTray {
                BydCapsuleTab(
                    label = "/100",
                    selected = metric == ChartMetric.PER_100,
                    onClick = { onMetricChange(ChartMetric.PER_100) },
                    enabled = isPer100MetricEnabled(stopsOnly),
                    fontSize = 11.sp,
                )
                BydCapsuleTab(
                    label = stringResource(R.string.trips_chart_kwh_chip),
                    selected = metric == ChartMetric.KWH,
                    onClick = { onMetricChange(ChartMetric.KWH) },
                    fontSize = 11.sp,
                )
                BydCapsuleTab(
                    label = currencySymbol,
                    selected = metric == ChartMetric.COST,
                    onClick = { onMetricChange(ChartMetric.COST) },
                    fontSize = 11.sp,
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Box(
            modifier = Modifier
                .fillMaxSize()
                .bydRecessedWell(cornerRadius = 12.dp)
                .padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            if (bars.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(stringResource(R.string.trips_chart_no_data), color = colors.textMuted, fontSize = 13.sp)
                }
            } else {
                BarChart(
                    bars = bars,
                    metric = metric,
                    selectedIndex = selectedIndex,
                    currencySymbol = currencySymbol,
                    onBarSelect = onBarSelect,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

@Composable
private fun BarChart(
    bars: List<ChartBar>,
    metric: ChartMetric,
    selectedIndex: Int?,
    currencySymbol: String,
    onBarSelect: (Int?) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = BydTheme.colors
    val polish = BydTheme.polish
    val density = LocalDensity.current.density

    // Hoist localized strings for use inside Canvas (non-composable scope)
    val tooltipCountFormat = stringResource(R.string.trips_chart_tooltip_count)
    val kwhLabel = stringResource(R.string.trips_chart_kwh_chip)

    val yLabelPaint = remember(colors) {
        AndroidPaint().apply {
            color = colors.textMuted.toArgb()
            textSize = 26f
            textAlign = AndroidPaint.Align.RIGHT
            isAntiAlias = true
            typeface = android.graphics.Typeface.MONOSPACE
        }
    }
    val tooltipBgPaint = remember(colors) {
        AndroidPaint().apply {
            color = colors.cardSurfaceElevated.toArgb()
            isAntiAlias = true
        }
    }
    val tooltipTextPaint = remember(colors) {
        AndroidPaint().apply {
            color = colors.accentGreen.toArgb()
            textSize = 30f
            textAlign = AndroidPaint.Align.CENTER
            isAntiAlias = true
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
        }
    }
    val tooltipSubPaint = remember(colors) {
        AndroidPaint().apply {
            color = colors.textSecondary.toArgb()
            textSize = 24f
            textAlign = AndroidPaint.Align.CENTER
            isAntiAlias = true
        }
    }
    val tooltipBorderPaint = remember(colors) {
        AndroidPaint().apply {
            color = colors.cardBorder.toArgb()
            style = AndroidPaint.Style.STROKE
            strokeWidth = 2f
            isAntiAlias = true
        }
    }

    val niceMax = remember(bars) {
        val maxValue = bars.maxOfOrNull { it.value } ?: 1.0
        niceAxisMax(maxValue)
    }
    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(bars, selectedIndex) {
                    detectTapGestures { offset ->
                        val yAxisW = 48f * density
                        val chartLeft = yAxisW
                        val chartWidth = size.width - chartLeft
                        if (offset.x < chartLeft || bars.isEmpty()) {
                            onBarSelect(null)
                            return@detectTapGestures
                        }
                        val barTotalWidth = chartWidth / bars.size
                        val index = ((offset.x - chartLeft) / barTotalWidth).toInt()
                            .coerceIn(0, bars.size - 1)
                        onBarSelect(if (index == selectedIndex) null else index)
                    }
                }
        ) {
            val d = density
            val yAxisWidth = 48f * d
            val bottomPadding = 8f * d
            val topPadding = 52f * d
            val chartLeft = yAxisWidth
            val chartWidth = size.width - chartLeft
            val chartHeight = size.height - bottomPadding - topPadding

            if (chartHeight <= 0 || chartWidth <= 0) return@Canvas

            // Grid lines
            val gridSteps = 4
            for (i in 0..gridSteps) {
                val y = topPadding + chartHeight * (1f - i.toFloat() / gridSteps)
                drawLine(
                    color = colors.chartGrid,
                    start = Offset(chartLeft, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1f
                )
                val labelValue = niceMax * i / gridSteps
                val labelText = if (labelValue >= 10) "%.0f".format(labelValue) else "%.1f".format(labelValue)
                drawContext.canvas.nativeCanvas.drawText(
                    labelText,
                    yAxisWidth - 8f * d,
                    y + 4f * d,
                    yLabelPaint
                )
            }

            // Bars
            val barTotalWidth = chartWidth / bars.size
            val barGap = (2f * d).coerceAtMost(barTotalWidth * 0.15f)
            val barWidth = (barTotalWidth - barGap).coerceAtMost(40f * d)
            val barOffset = (barTotalWidth - barWidth) / 2f

            for ((i, bar) in bars.withIndex()) {
                val barH = if (niceMax > 0) (bar.value / niceMax * chartHeight).toFloat()
                    .coerceAtLeast(2f * d) else 2f * d
                val x = chartLeft + i * barTotalWidth + barOffset
                val y = topPadding + chartHeight - barH

                val alpha = if (selectedIndex == null) 0.90f
                else if (i == selectedIndex) 1.0f else 0.35f
                val (barTop, barBottom) = chartBarGradientColors(polish, alpha)

                drawRoundRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(barTop, barBottom),
                        startY = y,
                        endY = y + barH,
                    ),
                    topLeft = Offset(x, y),
                    size = Size(barWidth, barH),
                    cornerRadius = CornerRadius(6f * d, 6f * d)
                )

            }

            // Tooltip
            if (selectedIndex != null && selectedIndex in bars.indices) {
                val bar = bars[selectedIndex]
                val barCenterX = chartLeft + selectedIndex * barTotalWidth + barTotalWidth / 2f
                val barH = if (niceMax > 0) (bar.value / niceMax * chartHeight).toFloat() else 0f
                val barTopY = topPadding + chartHeight - barH

                val valueText = when (metric) {
                    ChartMetric.PER_100 -> "%.1f /100".format(bar.value)
                    ChartMetric.KWH -> "%.1f $kwhLabel".format(bar.value)
                    ChartMetric.COST -> "%.2f $currencySymbol".format(bar.value)
                }
                val countText = tooltipCountFormat.format(bar.label, bar.tripCount)

                val tooltipW = 150f * d
                val tooltipH = 48f * d
                val tooltipX = (barCenterX - tooltipW / 2f)
                    .coerceIn(chartLeft, size.width - tooltipW)
                val tooltipY = (barTopY - tooltipH - 8f * d)
                    .coerceAtLeast(4f * d)

                drawContext.canvas.nativeCanvas.drawRoundRect(
                    tooltipX, tooltipY,
                    tooltipX + tooltipW, tooltipY + tooltipH,
                    8f * d, 8f * d,
                    tooltipBgPaint
                )
                drawContext.canvas.nativeCanvas.drawRoundRect(
                    tooltipX, tooltipY,
                    tooltipX + tooltipW, tooltipY + tooltipH,
                    8f * d, 8f * d,
                    tooltipBorderPaint
                )
                drawContext.canvas.nativeCanvas.drawText(
                    valueText,
                    tooltipX + tooltipW / 2f,
                    tooltipY + 22f * d,
                    tooltipTextPaint
                )
                drawContext.canvas.nativeCanvas.drawText(
                    countText,
                    tooltipX + tooltipW / 2f,
                    tooltipY + 40f * d,
                    tooltipSubPaint
                )
            }
        }
    }
}

private fun niceAxisMax(value: Double): Double {
    if (value <= 0) return 1.0
    val magnitude = 10.0.pow(floor(log10(value)))
    val normalized = value / magnitude
    val nice = when {
        normalized <= 1.0 -> 1.0
        normalized <= 2.0 -> 2.0
        normalized <= 5.0 -> 5.0
        else -> 10.0
    }
    return nice * magnitude
}
