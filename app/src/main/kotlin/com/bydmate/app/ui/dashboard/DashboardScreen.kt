package com.bydmate.app.ui.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.TrendingDown
import androidx.compose.material.icons.outlined.TrendingFlat
import androidx.compose.material.icons.outlined.TrendingUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.bydmate.app.R
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.domain.calculator.Trend
import com.bydmate.app.ui.components.AdbVerdictDialog
import com.bydmate.app.ui.components.SocGauge
import com.bydmate.app.ui.components.TripCard
import com.bydmate.app.ui.components.adbVerdictColor
import com.bydmate.app.ui.components.adbVerdictText
import com.bydmate.app.ui.components.consumptionColor
import com.bydmate.app.ui.components.rememberSocGaugeMinSize
import com.bydmate.app.ui.theme.*
import com.bydmate.app.ui.widget.TRIP_DISTANCE_TREND_THRESHOLD_KM
import com.bydmate.app.ui.widget.formatDurationShort
import com.bydmate.app.ui.widget.formatTripKm
import kotlinx.coroutines.delay
import kotlin.math.ceil

@Composable
fun DashboardScreen(
    onOpenTechPanel: () -> Unit,
    onOpenTrips: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTariffPeriods: () -> Unit,
    viewModel: DashboardViewModel = hiltViewModel(),
    openPetrolDetail: Boolean = false,
    onPetrolDetailOpened: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // The verdict the dialog was opened for; cleared when the problem goes away so the dialog
    // cannot pop up by itself the next time a verdict appears.
    var openAdbVerdict by remember { mutableStateOf<AdbVerdict?>(null) }
    var fuelExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(openPetrolDetail, state.vehicleKind) {
        if (openPetrolDetail && state.vehicleKind == VehicleKind.HYBRID) {
            fuelExpanded = true
            onPetrolDetailOpened()
        }
    }
    LaunchedEffect(state.adbVerdict) {
        if (state.adbVerdict == null || state.adbVerdict == AdbVerdict.OK) openAdbVerdict = null
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.refresh()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(NavyDark, NavyDeep)))
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        TopBar(
            isServiceRunning = state.isServiceRunning,
            vehicleDataConnected = state.vehicleDataConnected,
            adbVerdict = state.adbVerdict,
            adbChecking = state.adbChecking,
            onAdbTap = { openAdbVerdict = state.adbVerdict },
        )
        val adbVerdict = state.adbVerdict
        if (openAdbVerdict != null && adbVerdict != null && adbVerdict != AdbVerdict.OK) {
            AdbVerdictDialog(
                verdict = adbVerdict,
                restoreEnabled = viewModel.adbRestoreEnabled,
                restoreSupported = viewModel.adbRestoreSupported,
                onCheck = { viewModel.recheckAdb() },
                onEnableRestore = { viewModel.enableAdbRestore() },
                onOpenDiagnostics = onOpenSettings,
                onDismiss = { openAdbVerdict = null },
            )
        }
        Spacer(modifier = Modifier.height(4.dp))

        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // LEFT COLUMN: blocks keep their own height, only the gauge yields when space runs out
            BoxWithConstraints(modifier = Modifier.weight(0.4f)) {
                val scrollState = rememberScrollState()
                val contentMinHeight = with(LocalDensity.current) { constraints.maxHeight.toDp() }
                GaugeYieldingColumn(
                    gaugeMinSize = rememberSocGaugeMinSize(state.isCharging),
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .heightIn(min = contentMinHeight)
                        .padding(vertical = 4.dp),
                ) {
                    SocGauge(soc = state.soc, isCharging = state.isCharging)
                    LiveReadings(state)

                    // Battery summary and counters.
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        // Battery details remain reachable from the compact summary.
                        val sohStatus = when {
                            (state.currentSoh ?: 100f) < 80f -> "critical"
                            (state.currentSoh ?: 100f) < 90f -> "warning"
                            else -> "ok"
                        }
                        val sohColor = when {
                            state.currentSoh == null -> TextMuted
                            sohStatus == "critical" -> SocRed
                            sohStatus == "warning" -> SocYellow
                            else -> TextPrimary
                        }
                        val tempColor = if (state.avgBatTemp == null) TextMuted else when (state.batteryHealthStatus) {
                            "critical" -> SocRed; "warning" -> SocYellow; else -> TextPrimary
                        }
                        val voltageColor = if (state.voltage12v == null) TextMuted else when (state.voltage12vStatus) {
                            "critical" -> SocRed; "warning" -> SocYellow; else -> TextPrimary
                        }
                        // MΩ: ≥1 healthy, 0.5-1 watch, <0.5 the pack is leaking to the body.
                        val insulationMohm = state.insulationKohm?.let { it / 1000.0 }
                        val insulationStatus = when {
                            insulationMohm == null -> "ok"
                            insulationMohm >= 1.0 -> "ok"
                            insulationMohm >= 0.5 -> "warning"
                            else -> "critical"
                        }
                        val insulationColor = when (insulationStatus) {
                            "critical" -> SocRed; "warning" -> SocYellow
                            else -> TextPrimary
                        }
                        val summary = batterySummary(state)
                        val summaryColor = batterySummaryColor(summary)
                        BatteryCompactCard(
                            sohText = state.currentSoh?.let { "%.0f%%".format(it) } ?: "—",
                            sohColor = sohColor,
                            tempText = state.avgBatTemp?.let { "${it}°" } ?: "—",
                            tempColor = tempColor,
                            voltageText = state.voltage12v?.let { stringResource(R.string.dashboard_voltage_value, it) } ?: "—",
                            voltageColor = voltageColor,
                            cellDeltaText = state.cellVoltageDelta
                                ?.let { stringResource(R.string.tech_value_mv, Math.round(it * 1000.0).toInt()) } ?: "—",
                            cellDeltaColor = com.bydmate.app.ui.tech.cellDeltaColor(state.cellVoltageDelta, state.soc)
                                .let { if (it == AccentGreen) TextPrimary else it },
                            insulationText = insulationMohm
                                ?.let { stringResource(R.string.tech_value_mohm, it) } ?: "—",
                            insulationColor = insulationColor,
                            summary = summary,
                            borderColor = summaryColor,
                            onClick = onOpenTechPanel
                        )
                        if (state.vehicleKind == VehicleKind.HYBRID) {
                            FuelCompactCard(
                                petrol = state.currentPetrol,
                                tankText = state.fuelPercent?.let { "$it%" } ?: "—",
                                rangeText = state.fuelRangeKm
                                    ?.let { "$it ${stringResource(R.string.dashboard_unit_km)}" } ?: "—",
                                onClick = { fuelExpanded = true },
                            )
                        }
                        // TRIP 1 / TRIP 2 resettable counters row
                        TripCounterRow(
                            state = state,
                            onToggle = viewModel::toggleTripExpanded,
                            onRequestReset = viewModel::requestTripReset,
                        )
                    }

                    // Pop-up dialogs
                    if (fuelExpanded && state.vehicleKind == VehicleKind.HYBRID) {
                        FuelDetailDialog(
                            state = state,
                            onEditPrice = { fuelExpanded = false; onOpenTariffPeriods() },
                            onDismiss = { fuelExpanded = false },
                        )
                    }
                    state.pendingTripReset?.let { counter ->
                        TripResetConfirmation(counter, viewModel::cancelTripReset, viewModel::confirmTripReset)
                    }
                    // TRIP 1 popup
                    state.trip1?.let { t ->
                        if (state.trip1Expanded) TripCounterDialog(
                            stringResource(R.string.dashboard_trip1_label), t, state.currencySymbol,
                            mode = state.trip1AutoReset,
                            showPetrol = state.vehicleKind == VehicleKind.HYBRID,
                            onModeChange = { viewModel.setTripAutoReset(1, it) },
                            onRequestReset = { viewModel.requestTripReset(1) },
                        ) { viewModel.toggleTripExpanded(1) }
                    }
                    // TRIP 2 popup
                    state.trip2?.let { t ->
                        if (state.trip2Expanded) TripCounterDialog(
                            stringResource(R.string.dashboard_trip2_label), t, state.currencySymbol,
                            mode = state.trip2AutoReset,
                            showPetrol = state.vehicleKind == VehicleKind.HYBRID,
                            onModeChange = { viewModel.setTripAutoReset(2, it) },
                            onRequestReset = { viewModel.requestTripReset(2) },
                        ) { viewModel.toggleTripExpanded(2) }
                    }
                }
            }

            // RIGHT COLUMN — period filter + 4 cards + recent trips
            Column(
                modifier = Modifier.weight(0.6f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Period chips
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DashboardPeriodChip(stringResource(R.string.dashboard_period_day), state.period == DashboardPeriod.TODAY) { viewModel.setPeriod(DashboardPeriod.TODAY) }
                    DashboardPeriodChip(stringResource(R.string.dashboard_period_week), state.period == DashboardPeriod.WEEK) { viewModel.setPeriod(DashboardPeriod.WEEK) }
                    DashboardPeriodChip(stringResource(R.string.dashboard_period_month), state.period == DashboardPeriod.MONTH) { viewModel.setPeriod(DashboardPeriod.MONTH) }
                    DashboardPeriodChip(stringResource(R.string.dashboard_period_year), state.period == DashboardPeriod.YEAR) { viewModel.setPeriod(DashboardPeriod.YEAR) }
                    DashboardPeriodChip(stringResource(R.string.dashboard_period_all), state.period == DashboardPeriod.ALL) { viewModel.setPeriod(DashboardPeriod.ALL) }
                }

                // 4 stat cards
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (state.vehicleKind == VehicleKind.HYBRID) {
                        HybridStatCards(state)
                    } else {
                        StatCard(stringResource(R.string.dashboard_stat_distance), stringResource(R.string.dashboard_stat_km_value, state.totalKm), stringResource(R.string.dashboard_trip_count, state.tripCount), Color.White, Modifier.weight(1f))
                        StatCard(stringResource(R.string.dashboard_stat_energy), stringResource(R.string.dashboard_stat_kwh_value, state.totalKwh), null, TextPrimary, Modifier.weight(1f))
                        val consColor = if (state.avgConsumption > 0) consumptionColor(state.avgConsumption) else TextSecondary
                        StatCard(stringResource(R.string.dashboard_stat_consumption), if (state.avgConsumption > 0) "%.1f/100".format(state.avgConsumption) else "—", null, consColor, Modifier.weight(1f))
                        StatCard(stringResource(R.string.dashboard_stat_cost), "%.2f %s".format(state.totalCost, state.currencySymbol), null, TextPrimary, Modifier.weight(1f))
                    }
                }

                if (state.vehicleKind == VehicleKind.HYBRID) {
                    val petrol = if (state.period == DashboardPeriod.ALL) state.recordedPetrol else state.periodPetrol
                    PetrolPeriodCard(petrol)
                }
                RecentTripsSection(state, onOpenTrips = onOpenTrips, modifier = Modifier.weight(1f))
            }
        }
    }
}

/** Charge/range lead; current-trip readings stay grouped below. */
@Composable
private fun LiveReadings(state: DashboardUiState) {
    val context = LocalContext.current
    val durationText by produceState(formatDurationShort(context, state.sessionStartedAt), state.sessionStartedAt) {
        while (true) {
            value = formatDurationShort(context, state.sessionStartedAt)
            delay(15_000L)
        }
    }
    val hybrid = state.vehicleKind == VehicleKind.HYBRID
    val rangeText = if (hybrid) state.evRangeKm?.let { "~$it" } ?: "—"
        else state.estimatedRangeKm?.let { "~${"%.0f".format(it)}" } ?: "—"
    val effectiveTrend = if (state.sessionStartedAt != null &&
        (state.tripDistanceKm ?: 0.0) < TRIP_DISTANCE_TREND_THRESHOLD_KM) Trend.NONE else state.consumptionTrend
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(rangeText, color = TextPrimary, style = MaterialTheme.typography.headlineLarge,
                    fontFamily = FontFamily.Monospace)
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.dashboard_unit_km), color = TextSecondary,
                    style = MaterialTheme.typography.bodyLarge)
            }
            Text(stringResource(if (hybrid) R.string.dashboard_range_label_battery else R.string.dashboard_range_label),
                color = TextMuted, style = MaterialTheme.typography.labelMedium)
        }
        Text(stringResource(R.string.dashboard_current_trip), color = TextSecondary,
            style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            CornerStat(Icons.Outlined.Route, formatTripKm(context, state.tripDistanceKm))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (effectiveTrend != Trend.NONE) {
                    Icon(when (effectiveTrend) {
                        Trend.DOWN -> Icons.Outlined.TrendingDown
                        Trend.UP -> Icons.Outlined.TrendingUp
                        else -> Icons.Outlined.TrendingFlat
                    }, contentDescription = null,
                        tint = when (effectiveTrend) { Trend.DOWN -> AccentGreen; Trend.UP -> SocYellow; else -> TextSecondary },
                        modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(state.consumption?.let { "%.1f".format(it) } ?: "—",
                        color = state.consumption?.let { consumptionColor(it) } ?: TextMuted,
                        style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
                    Text(stringResource(R.string.summary_unit_kwh_per_100km), color = TextMuted,
                        style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { CornerStat(Icons.Outlined.Schedule, durationText) }
            Text(state.odometer?.let { "%.1f km".format(it) } ?: "— km", color = TextSecondary,
                style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                CornerStat(Icons.Outlined.DirectionsCar, formatCabinOutside(state.insideTemp, state.exteriorTemp), iconLast = true)
            }
        }
    }
}

@Composable
internal fun RecentTripsSection(
    state: DashboardUiState,
    onOpenTrips: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.dashboard_recent_trips_title), color = TextSecondary,
                style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = onOpenTrips) { Text(stringResource(R.string.dashboard_view_trips)) }
        }
        // DM-i adds the "l" column between kWh and /100; EV keeps today's six weights.
        val showFuel = state.vehicleKind == VehicleKind.HYBRID
        val weights = com.bydmate.app.ui.trips.columnWeights(state.vehicleKind)
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.dashboard_col_time), color = TextMuted, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(weights[0]))
            Text(stringResource(R.string.dashboard_col_duration), color = TextMuted, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End, modifier = Modifier.weight(weights[1]))
            Text(stringResource(R.string.dashboard_unit_km), color = TextMuted, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End, modifier = Modifier.weight(weights[2]))
            Text(stringResource(R.string.dashboard_unit_kwh), color = TextMuted, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End, modifier = Modifier.weight(weights[3]))
            if (showFuel) {
                Text(stringResource(R.string.dashboard_unit_liters), color = TextMuted, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End,
                    maxLines = 1, modifier = Modifier.weight(weights[4]))
            }
            Text(stringResource(R.string.dashboard_col_per100), color = TextMuted, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End, modifier = Modifier.weight(weights[weights.size - 2]))
            Text(state.currencySymbol, color = TextMuted, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End, modifier = Modifier.weight(weights.last()))
        }
        if (state.recentTrips.isNotEmpty()) {
            // The bottom padding matches the left column's, so the last row ends level
            // with the TRIP cards.
            WholeRowsColumn(
                rowSpacing = 4.dp,
                maxRows = DASHBOARD_TRIP_ROWS,
                modifier = Modifier.weight(1f).padding(bottom = 4.dp),
            ) {
                state.recentTrips.take(DASHBOARD_TRIP_ROWS).forEach { trip ->
                    TripCard(
                        trip = trip,
                        onClick = onOpenTrips,
                        currencySymbol = state.currencySymbol,
                        verticalPadding = 6.dp,
                        showFuel = showFuel,
                    )
                }
            }
        } else {
            PlaceholderText(text = stringResource(R.string.dashboard_empty_no_trips))
        }
    }
}

private val GaugeMaxSize = 180.dp

private const val DASHBOARD_TRIP_ROWS = 3

/**
 * Left column of Główna. [content] emits the gauge, the rows under it and the card stack, in
 * that order. Rows and cards keep their own height and the cards sit at the bottom; the gauge
 * takes what is left, between [gaugeMinSize] (its text still clear of the arc) and [GaugeMaxSize].
 * When even the smallest gauge does not fit the minimum height, the column grows taller than
 * it and the caller's scroll takes over.
 */
@Composable
private fun GaugeYieldingColumn(
    gaugeMinSize: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val width = constraints.maxWidth
        val free = Constraints(maxWidth = width)
        val rows = measurables[1].measure(free)
        val cards = measurables[2].measure(free)
        val target = constraints.minHeight
        val gaugeSize = (target - rows.height - cards.height)
            .coerceIn(ceil(gaugeMinSize.toPx()).toInt(), maxOf(gaugeMinSize, GaugeMaxSize).roundToPx())
            .coerceAtMost(width)
        val gauge = measurables[0].measure(Constraints.fixed(gaugeSize, gaugeSize))
        val needed = gaugeSize + rows.height + cards.height
        val height = constraints.constrainHeight(maxOf(target, needed))
        layout(width, height) {
            gauge.place((width - gaugeSize) / 2, 0)
            rows.place((width - rows.width) / 2, gaugeSize)
            cards.place((width - cards.width) / 2, height - cards.height)
        }
    }
}

/**
 * Vertical list of at most [maxRows] rows that only shows rows which fit completely within the
 * available height; a row cut in half by the bottom edge is never shown. When the list is full
 * (capped by [maxRows] or by the height), the height left over is shared out among the rows so
 * the last one ends exactly at the bottom edge. Rows keep [rowSpacing] between them.
 */
@Composable
private fun WholeRowsColumn(
    rowSpacing: Dp,
    maxRows: Int,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    // Rows are measured twice: once at their natural height to pick the count, then at the fitted
    // height. A measurable can be measured only once per pass, hence two subcompositions.
    SubcomposeLayout(modifier) { constraints ->
        val spacingPx = rowSpacing.roundToPx()
        val width = constraints.maxWidth
        val natural = subcompose(WholeRowsSlot.Natural, content)
            .take(maxRows)
            .map { it.measure(Constraints(maxWidth = width)).height }
        val heights = fitWholeRows(natural, spacingPx, constraints.maxHeight, maxRows)
        val placeables = subcompose(WholeRowsSlot.Fitted, content)
            .zip(heights) { measurable, h -> measurable.measure(Constraints(maxWidth = width, minHeight = h, maxHeight = h)) }
        val usedHeight = heights.sum() + spacingPx * (heights.size - 1).coerceAtLeast(0)
        layout(width, constraints.constrainHeight(usedHeight)) {
            var y = 0
            placeables.forEach { placeable ->
                placeable.place(0, y)
                y += placeable.height + spacingPx
            }
        }
    }
}

private enum class WholeRowsSlot { Natural, Fitted }

/**
 * Heights of the rows [WholeRowsColumn] shows, given their [naturalHeights], the [spacing] between
 * them and the [availableHeight] ([Constraints.Infinity] when unbounded). Takes as many whole rows
 * as fit, at most [maxRows]. When the list is full ([maxRows] rows, or fewer because the height
 * ran out), the leftover is spread over the shown rows so they fill [availableHeight] exactly; the
 * first rows take the remainder pixels. A list shorter than [maxRows] that fits entirely keeps its
 * natural heights, and so does an unbounded one.
 */
internal fun fitWholeRows(naturalHeights: List<Int>, spacing: Int, availableHeight: Int, maxRows: Int): List<Int> {
    val candidates = naturalHeights.take(maxRows)
    if (availableHeight == Constraints.Infinity) return candidates
    var count = 0
    var used = 0
    for (height in candidates) {
        val next = used + (if (count > 0) spacing else 0) + height
        if (next > availableHeight) break
        used = next
        count++
    }
    if (count == 0) return emptyList()
    if (count == candidates.size && count < maxRows) return candidates
    val leftover = availableHeight - used
    val extra = leftover / count
    val remainder = leftover % count
    return candidates.take(count).mapIndexed { i, height -> height + extra + if (i < remainder) 1 else 0 }
}

@Composable
private fun TopBar(
    isServiceRunning: Boolean,
    vehicleDataConnected: Boolean,
    adbVerdict: AdbVerdict?,
    adbChecking: Boolean,
    onAdbTap: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "BYDMate",
            color = TextPrimary,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )

        // Status side yields width to the brand: long verdict texts ellipsize instead of wrapping.
        Row(
            modifier = Modifier.weight(1f, fill = false),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // The ADB verdict takes the slot of «no vehicle data»: when both apply, only ADB shows.
            if (isServiceRunning && adbChecking) {
                Text(
                    stringResource(R.string.adb_verdict_checking),
                    color = TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(modifier = Modifier.width(8.dp))
            } else if (isServiceRunning && adbVerdict != null && adbVerdict != AdbVerdict.OK) {
                Text(
                    text = adbVerdictText(adbVerdict),
                    color = adbVerdictColor(adbVerdict),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).clickable { onAdbTap() }
                )
                Spacer(modifier = Modifier.width(8.dp))
            } else if (isServiceRunning && !vehicleDataConnected) {
                Text(
                    text = stringResource(R.string.dashboard_vehicle_data_offline),
                    color = SocYellow,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .clip(CircleShape)
                    .background(if (isServiceRunning) AccentGreen else TextMuted)
            )
            Text(
                text = if (isServiceRunning) stringResource(R.string.dashboard_status_online) else stringResource(R.string.dashboard_status_offline),
                color = TextSecondary,
                fontSize = 12.sp,
                maxLines = 1
            )
        }
    }
}

// ============================================================================
// AI Insight card — text-based, different from value-pair cards
// ============================================================================

// ============================================================================
// TRIP 1 / TRIP 2 counter button
// ============================================================================

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun BatteryCompactCard(
    sohText: String,
    sohColor: Color,
    tempText: String,
    tempColor: Color,
    voltageText: String,
    voltageColor: Color,
    cellDeltaText: String,
    cellDeltaColor: Color,
    insulationText: String,
    insulationColor: Color,
    summary: BatterySummary,
    borderColor: Color,
    onClick: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurface),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val statusIcon = when (summary) {
                BatterySummary.CRITICAL -> Icons.Outlined.ErrorOutline
                BatterySummary.WARNING -> Icons.Outlined.WarningAmber
                BatterySummary.UNAVAILABLE -> Icons.Outlined.HelpOutline
                BatterySummary.PARTIAL -> Icons.Outlined.Info
                BatterySummary.NO_WARNINGS -> Icons.Outlined.CheckCircle
            }
            val statusLabel = when (summary) {
                BatterySummary.CRITICAL -> R.string.dashboard_battery_status_critical
                BatterySummary.WARNING -> R.string.dashboard_battery_status_warning
                BatterySummary.UNAVAILABLE -> R.string.dashboard_battery_status_unavailable
                BatterySummary.PARTIAL -> R.string.dashboard_battery_status_partial
                BatterySummary.NO_WARNINGS -> R.string.dashboard_battery_status_clear
            }
            Icon(statusIcon, contentDescription = null, tint = borderColor, modifier = Modifier.size(20.dp))
            Text(stringResource(statusLabel), color = borderColor, style = MaterialTheme.typography.labelMedium)
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BatteryCell(value = sohText, label = "SoH", color = sohColor)
            BatteryCell(value = tempText, label = stringResource(R.string.dashboard_battery_temp_label), color = tempColor)
            BatteryCell(value = voltageText, label = stringResource(R.string.dashboard_battery_voltage_label), color = voltageColor)
            BatteryCell(value = cellDeltaText, label = stringResource(R.string.battery_health_cell_delta_label), color = cellDeltaColor)
            BatteryCell(value = insulationText, label = stringResource(R.string.dashboard_battery_insulation_label), color = insulationColor)
        }
    }
}

@Composable
internal fun FuelCompactCard(
    petrol: HybridPetrolPresentation?,
    tankText: String,
    rangeText: String,
    onClick: () -> Unit,
) {
    val actionLabel = stringResource(R.string.dashboard_petrol_open_detail)
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurface),
        modifier = Modifier.fillMaxWidth().clickable(onClickLabel = actionLabel, role = Role.Button, onClick = onClick)
    ) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PetrolUsageSection(stringResource(R.string.dashboard_petrol_this_drive), petrol)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PetrolCell(tankText, stringResource(R.string.dashboard_fuel_popup_tank), Modifier.weight(1f))
                PetrolCell(rangeText, stringResource(R.string.dashboard_petrol_car_range), Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun PetrolUsageSection(title: String, petrol: HybridPetrolPresentation?) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, color = TextPrimary, style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PetrolCell(petrol.petrolLitresText(context), stringResource(R.string.dashboard_petrol_measured), Modifier.weight(1f))
            PetrolCell(petrol.petrolRateText(context), stringResource(R.string.dashboard_petrol_rate), Modifier.weight(1f))
        }
    }
}

@Composable
internal fun PetrolCell(value: String, label: String, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.Start) {
        Text(label, color = TextSecondary, style = MaterialTheme.typography.labelMedium)
        Text(value, color = TextPrimary, style = MaterialTheme.typography.titleMedium,
            fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun PetrolPeriodCard(petrol: HybridPetrolPresentation?) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(Modifier.padding(8.dp)) {
            PetrolUsageSection(stringResource(R.string.dashboard_petrol_period), petrol)
        }
    }
}

@Composable
private fun RowScope.HybridStatCards(state: DashboardUiState) {
    val tripCount = stringResource(R.string.dashboard_trip_count, state.tripCount)
    StatCard(
        stringResource(R.string.dashboard_stat_distance),
        stringResource(R.string.dashboard_stat_km_value, state.totalKm),
        state.periodHevKm?.let { stringResource(R.string.dashboard_distance_hev_subtitle, tripCount, it) } ?: tripCount,
        TextPrimary, Modifier.weight(1f),
    )
    StatCard(
        stringResource(R.string.dashboard_stat_energy),
        stringResource(R.string.dashboard_stat_kwh_value, state.totalKwh),
        null, TextPrimary, Modifier.weight(1f),
    )
    StatCard(
        stringResource(R.string.dashboard_stat_consumption),
        if (state.avgConsumption > 0) stringResource(R.string.dashboard_consumption_elec_subtitle, state.avgConsumption) else "—",
        null, TextPrimary, Modifier.weight(1f),
    )
    StatCard(
        stringResource(R.string.dashboard_petrol_electricity_cost),
        state.periodElecCost?.let { "%.2f %s".format(it, state.currencySymbol) } ?: "—",
        null, TextPrimary, Modifier.weight(1f),
    )
}

@Composable
private fun BatteryCell(value: String, label: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = color, fontSize = 17.sp, fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace)
        Text(label, color = TextMuted, style = MaterialTheme.typography.labelMedium)
    }
}

// ============================================================================
// TRIP counter detail popup helpers
// ============================================================================

@Composable
private fun DetailRow(label: String, value: String, valueColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = TextSecondary, fontSize = 14.sp)
        Text(value, color = valueColor, fontSize = 14.sp, fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.Monospace)
    }
}

// ============================================================================
// Shared UI components
// ============================================================================

@Composable
private fun DashboardPeriodChip(label: String, selected: Boolean, onClick: () -> Unit) {
    androidx.compose.material3.FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, fontSize = 12.sp) },
        shape = RoundedCornerShape(8.dp),
        colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
            selectedContainerColor = AccentGreen,
            selectedLabelColor = NavyDark,
            containerColor = CardSurface,
            labelColor = TextSecondary
        ),
        border = androidx.compose.material3.FilterChipDefaults.filterChipBorder(
            borderColor = Color.Transparent,
            selectedBorderColor = Color.Transparent,
            enabled = true,
            selected = selected
        )
    )
}

@Composable
private fun StatCard(
    title: String,
    value: String,
    subtitle: String?,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CardSurface),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(title, color = TextSecondary, style = MaterialTheme.typography.labelMedium,
                textAlign = TextAlign.Center)
            Text(value, color = accentColor, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace)
            if (subtitle != null) Text(subtitle, color = TextMuted, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun PlaceholderText(text: String) {
    Text(
        text = text,
        color = TextSecondary,
        fontSize = 14.sp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        fontWeight = FontWeight.Medium
    )
}

/**
 * Compact widget-style stat used in the top section of the dashboard left column.
 * Mirrors the IconText composable in FloatingWidgetView (icon muted gray + monospace value).
 * Set iconLast=true for the right-aligned variant where the value comes before the icon.
 */
/**
 * Cabin and outside temperature in the one slot the car icon already owns (#210): «22° / 8°»,
 * cabin first. Without an outside reading the slot shows the cabin alone, exactly as before,
 * so a car that does not report it loses nothing. Numbers only — the row carries no words.
 */
internal fun formatCabinOutside(inside: Int?, outside: Int?): String = when {
    inside == null && outside == null -> "—"
    outside == null -> "$inside°"
    inside == null -> "— / $outside°"
    else -> "$inside° / $outside°"
}

@Composable
private fun CornerStat(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    iconLast: Boolean = false,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!iconLast) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = TextMuted,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text = text,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            color = TextPrimary,
        )
        if (iconLast) {
            Spacer(Modifier.width(5.dp))
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = TextMuted,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

private fun batterySummaryColor(summary: BatterySummary): Color = when (summary) {
    BatterySummary.CRITICAL -> SocRed
    BatterySummary.WARNING -> SocYellow
    BatterySummary.UNAVAILABLE, BatterySummary.PARTIAL -> TextSecondary
    BatterySummary.NO_WARNINGS -> AccentGreen
}
