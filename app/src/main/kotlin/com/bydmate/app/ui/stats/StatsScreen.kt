@file:Suppress("TooManyFunctions") // one small composable per Stats card part

package com.bydmate.app.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.bydmate.app.R
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.domain.usage.RangeSetup
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.TemperatureBand
import com.bydmate.app.ui.dashboard.DashboardPeriod
import com.bydmate.app.ui.dashboard.DashboardUiState
import com.bydmate.app.ui.dashboard.DashboardViewModel
import com.bydmate.app.ui.dashboard.TripCounterDialog
import com.bydmate.app.ui.dashboard.TripCounterRow
import com.bydmate.app.ui.dashboard.TripResetConfirmation
import com.bydmate.app.ui.range.RangeSetupSheet
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.AccentOrange
import com.bydmate.app.ui.theme.CardSurface
import com.bydmate.app.ui.theme.CardSurfaceElevated
import com.bydmate.app.ui.theme.NavyDeep
import com.bydmate.app.ui.theme.RedesignPx
import com.bydmate.app.ui.theme.TabularNumbers
import com.bydmate.app.ui.theme.TextMuted
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary
import com.bydmate.app.ui.theme.mockPx
import com.bydmate.app.ui.theme.mockSp
import java.text.NumberFormat
import kotlin.math.max
import kotlin.math.roundToInt

// Stats.dc.html colours that have no token in Color.kt.
private val SelectedSegment = Color(0xFF3A3E44)
private val CarLineColor = Color(0xFF6B7078)
/**
 * Bars of the bands that are not current: the source colour at 58 % over CardSurface. That keeps them at
 * least 3:1 against the card (graphics contrast; 3.69:1 battery, 3.27:1 petrol) and still about 2.2:1
 * dimmer than the current-band bar.
 */
internal object StatsChartColors {
    val batteryBarMuted = Color(0xFF598273)
    val petrolBarMuted = Color(0xFF9F6333)
}

private const val PLOT_PX = 288
private const val BARS_PX = 240
private const val CAR_LABEL_GAP_PX = 16
private const val PIXELS_PER_LINE_UNIT = 1.3f
private const val MAX_PERCENT = 100.0

@Composable
fun StatsScreen(
    onOpenDrives: () -> Unit,
    onOpenCharges: () -> Unit,
    dashboardViewModel: DashboardViewModel,
    statsViewModel: StatsViewModel = hiltViewModel(),
) {
    val dashboard by dashboardViewModel.uiState.collectAsState()
    val stats by statsViewModel.uiState.collectAsState()
    var setupOpen by rememberSaveable { mutableStateOf(false) }

    StatsContent(
        dashboard = dashboard,
        stats = stats,
        onSetPeriod = dashboardViewModel::setPeriod,
        onOpenDrives = onOpenDrives,
        onOpenCharges = onOpenCharges,
        onToggleTrip = dashboardViewModel::toggleTripExpanded,
        onRequestTripReset = dashboardViewModel::requestTripReset,
        onOpenRangeSetup = { setupOpen = true },
    )

    dashboard.pendingTripReset?.let { counter ->
        TripResetConfirmation(counter, dashboardViewModel::cancelTripReset, dashboardViewModel::confirmTripReset)
    }
    dashboard.trip1?.let { t ->
        if (dashboard.trip1Expanded) TripCounterDialog(
            stringResource(R.string.dashboard_trip1_label), t, dashboard.currencySymbol,
            mode = dashboard.trip1AutoReset,
            showPetrol = dashboard.vehicleKind == VehicleKind.HYBRID,
            onModeChange = { dashboardViewModel.setTripAutoReset(1, it) },
            onRequestReset = { dashboardViewModel.requestTripReset(1) },
        ) { dashboardViewModel.toggleTripExpanded(1) }
    }
    dashboard.trip2?.let { t ->
        if (dashboard.trip2Expanded) TripCounterDialog(
            stringResource(R.string.dashboard_trip2_label), t, dashboard.currencySymbol,
            mode = dashboard.trip2AutoReset,
            showPetrol = dashboard.vehicleKind == VehicleKind.HYBRID,
            onModeChange = { dashboardViewModel.setTripAutoReset(2, it) },
            onRequestReset = { dashboardViewModel.requestTripReset(2) },
        ) { dashboardViewModel.toggleTripExpanded(2) }
    }
    if (setupOpen) RangeSetupSheet(onDismissed = { setupOpen = false })
}

/** Stats (Stats.dc.html). Stateless, so previews and capture tests can mount it with a fixed state. */
@Composable
fun StatsContent(
    dashboard: DashboardUiState,
    stats: StatsUiState,
    onSetPeriod: (DashboardPeriod) -> Unit,
    onOpenDrives: () -> Unit,
    onOpenCharges: () -> Unit,
    onToggleTrip: (Int) -> Unit,
    onRequestTripReset: (Int) -> Unit,
    onOpenRangeSetup: () -> Unit,
) {
    val sections = statsSections(stats.kind, stats.setupDone)
    val rates = stats.rates
    val setup = stats.setup
    var tripsShown by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxSize()
            .background(NavyDeep)
            .verticalScroll(rememberScrollState())
            .padding(mockPx(RedesignPx.CARD_PADDING)),
        verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
    ) {
        StatsHeader(dashboard.period, onSetPeriod)
        if (StatsSection.SETUP_PROMPT in sections) SetupPromptCard(onOpenRangeSetup)
        if (StatsSection.CAR_VS_REALITY in sections && rates != null && setup != null) {
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
            ) {
                CarVsRealityCard(carVsReality(rates, setup), Modifier.weight(CVR_WEIGHT).fillMaxHeight())
                TemperatureCard(rates, setup, stats.currentBand, Modifier.weight(TEMP_WEIGHT).fillMaxHeight())
            }
        }
        if (StatsSection.SUMMARY in sections) {
            SummaryCard(
                state = dashboard,
                showLinks = StatsSection.LINKS in sections,
                onOpenDrives = onOpenDrives,
                onOpenCharges = onOpenCharges,
                tripsShown = tripsShown,
                onToggleTrips = { tripsShown = !tripsShown },
            )
        }
        if (tripsShown) {
            TripCounterRow(dashboard, onToggle = onToggleTrip, onRequestReset = onRequestTripReset)
        }
    }
}

private const val CVR_WEIGHT = 5f
private const val TEMP_WEIGHT = 7f

@Composable
private fun StatsHeader(period: DashboardPeriod, onSetPeriod: (DashboardPeriod) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        StatText(
            stringResource(R.string.stats_title), RedesignPx.PAGE_TITLE, TextPrimary, FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() }, lineHeight = 1.2f,
        )
        val options = listOf(
            DashboardPeriod.WEEK to stringResource(R.string.stats_period_week),
            DashboardPeriod.MONTH to stringResource(R.string.stats_period_month),
            DashboardPeriod.YEAR to stringResource(R.string.stats_period_year),
            DashboardPeriod.ALL to stringResource(R.string.stats_period_all),
        )
        // TODAY has no chip here; it shows as no selection.
        SegmentedControl(
            options = options, selected = period, onSelect = onSetPeriod,
            groupLabel = stringResource(R.string.stats_period_group),
            outerRadiusPx = 20, buttonHeightPx = 56, sidePaddingPx = 24, textPx = RedesignPx.BODY,
            trackColor = CardSurface,
        )
    }
}

@Composable
private fun <T> SegmentedControl(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    groupLabel: String,
    outerRadiusPx: Int,
    buttonHeightPx: Int,
    sidePaddingPx: Int,
    textPx: Int,
    trackColor: Color,
) {
    val inset = RedesignPx.GRID
    Row(
        Modifier
            .clip(RoundedCornerShape(mockPx(outerRadiusPx)))
            .background(trackColor)
            .padding(mockPx(inset))
            .semantics { contentDescription = groupLabel },
        horizontalArrangement = Arrangement.spacedBy(mockPx(inset)),
    ) {
        options.forEach { (value, label) ->
            val isSelected = value == selected
            Box(
                Modifier
                    .height(mockPx(buttonHeightPx))
                    .clip(RoundedCornerShape(mockPx(outerRadiusPx - inset)))
                    .background(if (isSelected) SelectedSegment else Color.Transparent)
                    .clickable(role = Role.RadioButton) { onSelect(value) }
                    .semantics { this.selected = isSelected }
                    .padding(horizontal = mockPx(sidePaddingPx)),
                contentAlignment = Alignment.Center,
            ) {
                StatText(
                    label, textPx, if (isSelected) TextPrimary else TextSecondary,
                    if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun StatsCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .clip(RoundedCornerShape(mockPx(RedesignPx.CARD_RADIUS)))
            .background(CardSurface)
            .padding(mockPx(RedesignPx.CARD_PADDING)),
        verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
    ) { content() }
}

@Composable
private fun CardTitle(text: String, modifier: Modifier = Modifier) {
    StatText(text, RedesignPx.TITLE, TextSecondary, FontWeight.SemiBold, modifier = modifier.semantics { heading() }, lineHeight = 1.2f)
}

@Composable
private fun SetupPromptCard(onOpen: () -> Unit) {
    StatsCard(Modifier.fillMaxWidth()) {
        CardTitle(stringResource(R.string.stats_setup_title))
        StatText(stringResource(R.string.stats_setup_body), RedesignPx.BODY, TextSecondary, lineHeight = 1.35f)
        LinkButton(stringResource(R.string.stats_setup_action), onOpen, filled = true)
    }
}

@Composable
private fun CarVsRealityCard(cvr: CarVsReality, modifier: Modifier) {
    StatsCard(modifier) {
        CardTitle(stringResource(R.string.stats_cvr_title))
        cvr.battery?.let {
            CvrPart(stringResource(R.string.stats_cvr_battery), AccentGreen, it, R.string.stats_cvr_battery_detail)
        }
        cvr.petrol?.let {
            CvrPart(stringResource(R.string.stats_cvr_petrol), AccentOrange, it, R.string.stats_cvr_petrol_detail)
        }
    }
}

@Composable
private fun CvrPart(label: String, color: Color, part: CarVsRealityPart, detailRes: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(mockPx(8))) {
        StatText(label, RedesignPx.LABEL, color, FontWeight.SemiBold)
        Row(verticalAlignment = Alignment.Bottom) {
            StatText(stringResource(R.string.stats_cvr_percent, part.percent), RedesignPx.DRIVE_VALUE, TextPrimary, FontWeight.SemiBold, lineHeight = 1.05f)
            StatText(stringResource(R.string.stats_cvr_of_car), RedesignPx.LABEL, TextSecondary, lineHeight = PIXELS_PER_LINE_UNIT)
        }
        StatText(
            stringResource(detailRes, formatKm(part.carFullKm.toDouble()), formatKm(part.realFullKm)),
            RedesignPx.BODY, TextSecondary, lineHeight = 1.35f,
        )
    }
}

@Composable
private fun TemperatureCard(rates: RealRangeRates, setup: RangeSetup, currentBand: TemperatureBand?, modifier: Modifier) {
    var source by rememberSaveable { mutableStateOf(RangeSource.BATTERY) }
    val bars = remember(rates, setup, source, currentBand) { bandBars(rates, setup, source, currentBand) }
    val car = if (source == RangeSource.BATTERY) rates.carFull.evFullKm else rates.carFull.fuelFullKm
    val color = if (source == RangeSource.BATTERY) AccentGreen else AccentOrange
    val muted = if (source == RangeSource.BATTERY) StatsChartColors.batteryBarMuted else StatsChartColors.petrolBarMuted
    StatsCard(modifier) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            CardTitle(
                stringResource(
                    if (source == RangeSource.BATTERY) R.string.stats_temp_title_battery else R.string.stats_temp_title_petrol,
                ),
                Modifier.weight(1f),
            )
            Box(Modifier.padding(start = mockPx(16))) {
                SegmentedControl(
                    options = listOf(
                        RangeSource.BATTERY to stringResource(R.string.stats_cvr_battery),
                        RangeSource.PETROL to stringResource(R.string.stats_cvr_petrol),
                    ),
                    selected = source, onSelect = { source = it },
                    groupLabel = stringResource(R.string.stats_energy_group),
                    outerRadiusPx = 16, buttonHeightPx = 48, sidePaddingPx = 16, textPx = RedesignPx.TEXT_MIN,
                    trackColor = CardSurfaceElevated,
                )
            }
        }
        TemperatureChart(bars, car, source, color, muted)
    }
}

@Composable
private fun TemperatureChart(bars: List<BandBar>, carKm: Int?, source: RangeSource, color: Color, muted: Color) {
    val gap = mockPx(RedesignPx.GAP)
    val maxKm = max(carKm?.toDouble() ?: 0.0, bars.mapNotNull { if (it.notEnough) null else it.fullKm }.maxOrNull() ?: 0.0)
    val perKm: Dp = if (maxKm > 0.0) mockPx(BARS_PX) / maxKm.toFloat() else 0.dp
    val description = chartDescription(bars, carKm, source)
    val lineY = if (carKm != null && maxKm > 0.0) perKm * carKm.toFloat() else null
    Row(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = description; role = Role.Image }) {
        // The car label sits in its own column left of the bars, centred on the dashed line, so it can never
        // cover a bar's value label whatever the bar heights are.
        if (carKm != null && lineY != null) {
            CarLineLabel(
                stringResource(R.string.stats_car_line, formatKm(carKm.toDouble())), lineY,
                Modifier.height(mockPx(PLOT_PX)).padding(end = mockPx(CAR_LABEL_GAP_PX)),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(mockPx(16))) {
            Box(Modifier.fillMaxWidth().height(mockPx(PLOT_PX))) {
                // The car line goes behind the bars and their value labels, so it never strikes through a value.
                if (lineY != null) {
                    Box(
                        Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .offset(y = -lineY)
                            .height(mockPx(2))
                            .drawBehind {
                                drawLine(
                                    CarLineColor, Offset(0f, size.height / 2), Offset(size.width, size.height / 2),
                                    strokeWidth = size.height, pathEffect = PathEffect.dashPathEffect(floatArrayOf(size.height * 4, size.height * 3)),
                                )
                            },
                    )
                }
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.Bottom) {
                    bars.forEach { bar -> BandBarColumn(bar, perKm, color, muted, Modifier.weight(1f)) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                bars.forEach { bar ->
                    StatText(
                        bandLabel(bar.band), RedesignPx.TEXT_MIN, if (bar.isCurrent) TextPrimary else TextSecondary,
                        modifier = Modifier.weight(1f), textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun BandBarColumn(bar: BandBar, perKm: Dp, color: Color, muted: Color, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(mockPx(8))) {
        val km = bar.fullKm
        if (bar.notEnough || km == null) {
            StatText(
                stringResource(R.string.stats_band_not_enough), RedesignPx.TEXT_MIN, TextMuted,
                textAlign = TextAlign.Center,
            )
        } else {
            val valueText = formatKm(km)
            StatText(
                if (bar.isCurrent) stringResource(R.string.stats_bar_now, valueText) else valueText,
                RedesignPx.LABEL, if (bar.isCurrent) color else TextPrimary, FontWeight.SemiBold,
                modifier = Modifier.background(CardSurface).padding(horizontal = mockPx(RedesignPx.GRID)),
                textAlign = TextAlign.Center,
            )
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(perKm * km.toFloat())
                    .clip(RoundedCornerShape(topStart = mockPx(12), topEnd = mockPx(12), bottomStart = mockPx(4), bottomEnd = mockPx(4)))
                    .background(if (bar.isCurrent) color else muted),
            )
        }
    }
}

/** The car's figure, vertically centred on the dashed line [lineY] above the plot bottom, kept inside the plot. */
@Composable
private fun CarLineLabel(text: String, lineY: Dp, modifier: Modifier) {
    Layout(content = { StatText(text, RedesignPx.TEXT_MIN, TextSecondary) }, modifier = modifier) { measurables, constraints ->
        val label = measurables.single().measure(constraints.copy(minWidth = 0, minHeight = 0))
        // Intrinsic-size queries from the card row arrive with an unbounded height.
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else label.height
        val top = height - lineY.roundToPx() - label.height / 2
        layout(label.width, height) { label.place(0, top.coerceIn(0, max(0, height - label.height))) }
    }
}

@Composable
private fun chartDescription(bars: List<BandBar>, carKm: Int?, source: RangeSource): String {
    val parts = bars.map { bar ->
        val label = bandLabel(bar.band)
        val km = bar.fullKm
        if (bar.notEnough || km == null) stringResource(R.string.stats_chart_band_missing, label)
        else stringResource(R.string.stats_chart_band_value, label, formatKm(km))
    }
    val res = if (source == RangeSource.BATTERY) R.string.stats_chart_description_battery else R.string.stats_chart_description_petrol
    return stringResource(res, carKm?.let { formatKm(it.toDouble()) } ?: stringResource(R.string.stats_unknown), parts.joinToString("; "))
}

@Composable
private fun bandLabel(band: TemperatureBand): String = stringResource(
    when (band) {
        TemperatureBand.BELOW_MINUS_10 -> R.string.stats_band_label_below_minus_10
        TemperatureBand.MINUS_10_TO_0 -> R.string.stats_band_label_minus_10_to_0
        TemperatureBand.ZERO_TO_10 -> R.string.stats_band_label_0_to_10
        TemperatureBand.TEN_TO_20 -> R.string.stats_band_label_10_to_20
        TemperatureBand.ABOVE_20 -> R.string.stats_band_label_above_20
    },
)

@Composable
private fun SummaryCard(
    state: DashboardUiState,
    showLinks: Boolean,
    onOpenDrives: () -> Unit,
    onOpenCharges: () -> Unit,
    tripsShown: Boolean,
    onToggleTrips: () -> Unit,
) {
    val hybrid = state.vehicleKind == VehicleKind.HYBRID
    StatsCard(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            CardTitle(
                stringResource(
                    when (state.period) {
                        DashboardPeriod.MONTH -> R.string.stats_summary_title_month
                        DashboardPeriod.YEAR -> R.string.stats_summary_title_year
                        DashboardPeriod.ALL -> R.string.stats_summary_title_all
                        else -> R.string.stats_summary_title_week
                    },
                ),
                Modifier.weight(1f),
            )
            if (showLinks) {
                Row(horizontalArrangement = Arrangement.spacedBy(mockPx(12))) {
                    LinkButton(stringResource(R.string.stats_link_drives, state.tripCount), onOpenDrives)
                    LinkButton(stringResource(R.string.stats_link_charges), onOpenCharges)
                    LinkButton(stringResource(R.string.stats_link_trips), onToggleTrips, expanded = tripsShown)
                }
            }
        }
        val unknown = stringResource(R.string.stats_unknown)
        val cells = buildList {
            add(StatCell(stringResource(R.string.stats_summary_distance), stringResource(R.string.stats_summary_km, formatKm(state.totalKm)), TextPrimary))
            if (hybrid) {
                add(StatCell(stringResource(R.string.stats_summary_on_battery), onBatteryPercent(state)?.let { stringResource(R.string.stats_summary_percent, it) } ?: unknown, AccentGreen))
                add(StatCell(stringResource(R.string.stats_summary_petrol), state.periodPetrol?.litresPer100Km?.let { stringResource(R.string.stats_summary_l_per_100, it) } ?: unknown, AccentOrange))
            }
            add(StatCell(stringResource(R.string.stats_summary_electricity), stringResource(R.string.stats_summary_kwh, formatKm(state.totalKwh)), TextPrimary))
            add(StatCell(stringResource(R.string.stats_summary_cost), stringResource(R.string.stats_summary_money, formatKm(state.totalCost), state.currencySymbol), TextPrimary))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP))) {
            cells.forEach { cell ->
                Column(Modifier.weight(1f)) {
                    StatText(cell.label, RedesignPx.TEXT_MIN, TextMuted)
                    StatText(cell.value, RedesignPx.PAGE_TITLE, cell.color, FontWeight.SemiBold, lineHeight = 1.2f)
                }
            }
        }
    }
}

private data class StatCell(val label: String, val value: String, val color: Color)

/** Share of the period distance driven without the engine; null when the engine distance is unknown. */
private fun onBatteryPercent(state: DashboardUiState): Int? {
    val engine = state.periodHevKm ?: return null
    if (state.totalKm <= 0.0) return null
    return ((state.totalKm - engine) / state.totalKm * MAX_PERCENT).coerceIn(0.0, MAX_PERCENT).roundToInt()
}

@Composable
private fun LinkButton(label: String, onClick: () -> Unit, filled: Boolean = false, expanded: Boolean? = null) {
    Box(
        Modifier
            .heightIn(min = mockPx(56))
            .clip(RoundedCornerShape(mockPx(16)))
            .background(if (filled) SelectedSegment else CardSurfaceElevated)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { if (expanded != null) this.selected = expanded }
            .padding(horizontal = mockPx(24)),
        contentAlignment = Alignment.Center,
    ) {
        StatText(label, RedesignPx.BODY, TextPrimary, FontWeight.Medium)
    }
}

@Composable
private fun StatText(
    text: String,
    px: Int,
    color: Color,
    weight: FontWeight = FontWeight.Normal,
    modifier: Modifier = Modifier,
    lineHeight: Float = PIXELS_PER_LINE_UNIT,
    textAlign: TextAlign? = null,
) {
    Text(
        text, modifier, color = color, fontSize = mockSp(px), lineHeight = mockSp((px * lineHeight).roundToInt()),
        fontWeight = weight, textAlign = textAlign, style = TabularNumbers,
    )
}

private fun formatKm(value: Double): String = NumberFormat.getIntegerInstance().format(value.roundToInt())
