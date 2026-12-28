package com.bydmate.app.ui.dashboard

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.TrendingDown
import androidx.compose.material.icons.outlined.TrendingFlat
import androidx.compose.material.icons.outlined.TrendingUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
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
import com.bydmate.app.data.car.ResolvedDashboardBg
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.domain.calculator.Trend
import com.bydmate.app.ui.components.AdbVerdictDialog
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.components.BydCapsuleTab
import com.bydmate.app.ui.components.BydCapsuleTray
import com.bydmate.app.ui.components.CardDetailDialog
import com.bydmate.app.ui.components.SocGauge
import com.bydmate.app.ui.components.TripCard
import com.bydmate.app.ui.components.adbVerdictColor
import com.bydmate.app.ui.components.adbVerdictText
import com.bydmate.app.ui.components.bydGlassSurface
import com.bydmate.app.ui.components.consumptionColor
import com.bydmate.app.ui.components.rememberSocGaugeMinSize
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.widget.TRIP_DISTANCE_TREND_THRESHOLD_KM
import com.bydmate.app.ui.widget.formatDurationShort
import com.bydmate.app.ui.widget.formatTripKm
import com.bydmate.app.ui.yearinreview.SeasonalSnowflakeButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.ceil

@Composable
fun DashboardScreen(
    onOpenTechPanel: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTariffPeriods: () -> Unit,
    onOpenTrips: (DashboardPeriod) -> Unit = {},
    onOpenTripDetail: (TripEntity) -> Unit = {},
    onOpenCharges: (DashboardPeriod) -> Unit = {},
    onOpenTemperature: () -> Unit = {},
    onOpenYearInReview: () -> Unit = {},
    viewModel: DashboardViewModel = hiltViewModel(),
) {
    val colors = BydTheme.colors
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // The verdict the dialog was opened for; cleared when the problem goes away so the dialog
    // cannot pop up by itself the next time a verdict appears.
    var openAdbVerdict by remember { mutableStateOf<AdbVerdict?>(null) }
    var fuelExpanded by remember { mutableStateOf(false) }
    var confirmResetTrip by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(state.adbVerdict) {
        if (state.adbVerdict == null || state.adbVerdict == AdbVerdict.OK) openAdbVerdict = null
    }
    LaunchedEffect(state.vehicleKind) {
        if (state.vehicleKind != VehicleKind.HYBRID) fuelExpanded = false
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.setScreenVisible(true)
                Lifecycle.Event.ON_STOP -> viewModel.setScreenVisible(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        viewModel.setScreenVisible(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setScreenVisible(false)
        }
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.refresh()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        TopBar(
            isServiceRunning = state.isServiceRunning,
            vehicleDataConnected = state.vehicleDataConnected,
            adbVerdict = state.adbVerdict,
            adbChecking = state.adbChecking,
            onAdbTap = { openAdbVerdict = state.adbVerdict },
            onStatusTap = onOpenSettings,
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
        confirmResetTrip?.let { tripNum ->
            TripResetConfirmDialog(
                tripNum = tripNum,
                onConfirm = {
                    viewModel.resetTripCounter(tripNum)
                    confirmResetTrip = null
                },
                onDismiss = { confirmResetTrip = null },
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
                // The scroll container reaches GaugeGlowRoom above the column so its clip leaves the
                // glow over the gauge alone; the content starts that much lower to stay in place.
                val density = LocalDensity.current
                val glowRoomPx = with(density) { GaugeGlowRoom.roundToPx() }
                val contentMinHeight = with(density) { (constraints.maxHeight + glowRoomPx).toDp() }
                // Car silhouette / custom photo background (Variant B: top-center behind 240° SOC gauge)
                DashboardCarBackground(state.dashboardBg)
                GaugeYieldingColumn(
                    gaugeMinSize = rememberSocGaugeMinSize(state.isCharging),
                    modifier = Modifier
                        .fillMaxWidth()
                        .layout { measurable, c ->
                            val p = measurable.measure(c.copy(maxHeight = c.maxHeight + glowRoomPx))
                            layout(p.width, c.constrainHeight(p.height - glowRoomPx)) { p.place(0, -glowRoomPx) }
                        }
                        .verticalScroll(scrollState)
                        .heightIn(min = contentMinHeight)
                        .padding(top = GaugeGlowRoom + 4.dp, bottom = 4.dp),
                ) {
                    // TOP: SOC gauge + 4 widget-style stats around it (mirrors FloatingWidgetView).
                    // Two symmetric rows wrap the gauge:
                    //   row mid    — duration | odometer | inside temp
                    //   row bottom — trip km | range km + label | consumption + trend
                    SocGauge(
                        soc = state.soc ?: 0,
                        modifier = Modifier.clickable(role = Role.Button, onClick = onOpenTechPanel),
                        isCharging = state.isCharging,
                    )
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // Live-ticking duration text (refresh every 15s, like in widget).
                        val durationText by produceState(
                            initialValue = formatDurationShort(context, state.sessionStartedAt),
                            state.sessionStartedAt
                        ) {
                            while (true) {
                                value = formatDurationShort(context, state.sessionStartedAt)
                                delay(15_000L)
                            }
                        }

                        // Row mid: schedule | odometer | inside temp
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                CornerStat(
                                    icon = Icons.Outlined.Schedule,
                                    text = durationText,
                                )
                            }
                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                val kmUnit = stringResource(R.string.dashboard_unit_km)
                                Text(
                                    text = if (state.odometer != null) "%.1f %s".format(state.odometer, kmUnit) else "— $kmUnit",
                                    color = colors.textSecondary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(role = Role.Button, onClick = onOpenTechPanel),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                CornerStat(
                                    icon = Icons.Outlined.DirectionsCar,
                                    text = formatCabinOutside(state.insideTemp, state.exteriorTemp),
                                    iconLast = true,
                                )
                            }
                        }

                        // Row bottom: trip km | range km + label | consumption + trend
                        // Trend logic mirrors widget: suppress arrow within first 300m of session.
                        val effectiveTrend = if (
                            state.sessionStartedAt != null &&
                            (state.tripDistanceKm ?: 0.0) < TRIP_DISTANCE_TREND_THRESHOLD_KM
                        ) Trend.NONE else state.consumptionTrend
                        val trendColor = when (effectiveTrend) {
                            Trend.DOWN -> colors.accentGreen
                            Trend.UP -> colors.socYellow
                            Trend.FLAT -> colors.textPrimary
                            Trend.NONE -> colors.textMuted
                        }
                        // DM-i: the car's own range on battery; our SOC-based estimate means nothing there.
                        val hybrid = state.vehicleKind == VehicleKind.HYBRID
                        val rangeText = if (hybrid) state.evRangeKm?.let { "~$it" } ?: "—"
                            else state.estimatedRangeKm?.let { "~${"%.0f".format(it)}" } ?: "—"
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                CornerStat(
                                    icon = Icons.Outlined.Route,
                                    text = formatTripKm(context, state.tripDistanceKm),
                                )
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Row(verticalAlignment = Alignment.Bottom) {
                                    Text(rangeText, color = colors.accentGreen, fontSize = 32.sp, fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.dashboard_unit_km), color = colors.accentGreen.copy(alpha = 0.7f), fontSize = 18.sp,
                                        fontWeight = FontWeight.Medium, modifier = Modifier.padding(bottom = 4.dp))
                                }
                                if (hybrid) {
                                    Text(stringResource(R.string.dashboard_range_label_battery), color = colors.textMuted, fontSize = 12.sp,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                } else {
                                    Text(stringResource(R.string.dashboard_range_label), color = colors.textMuted, fontSize = 12.sp)
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(role = Role.Button, onClick = onOpenTemperature),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (effectiveTrend != Trend.NONE) {
                                        Icon(
                                            imageVector = when (effectiveTrend) {
                                                Trend.DOWN -> Icons.Outlined.TrendingDown
                                                Trend.UP -> Icons.Outlined.TrendingUp
                                                else -> Icons.Outlined.TrendingFlat
                                            },
                                            contentDescription = null,
                                            tint = trendColor,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(4.dp))
                                    }
                                    Text(
                                        text = state.consumption?.let { "%.1f".format(it) } ?: "—",
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = FontFamily.Monospace,
                                        // Number colour is decoupled from the trend: it always reflects
                                        // the consumption magnitude (consumptionColor). Trend direction is
                                        // conveyed solely by the arrow above, which hides on Trend.NONE.
                                        // Fixes the mid-trip "grey number" report where a momentary
                                        // Trend.NONE greyed out a number that was still updating.
                                        color = state.consumption?.let { consumptionColor(it) } ?: colors.textMuted,
                                    )
                                }
                            }
                        }
                    }

                    // 3 compact cards: insight, battery, idle drain
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        // AI Insight card
                        val insightColor = when (state.effectiveInsightTone) {
                            "critical" -> colors.socRed
                            "warning" -> colors.socYellow
                            else -> colors.accentGreen
                        }
                        InsightCard(
                            title = state.insightTitle,
                            summary = state.insightSummary,
                            borderColor = insightColor,
                            onClick = { viewModel.toggleInsightExpanded() }
                        )
                        // Battery card — 3 значения: SoH | темп. батареи | бортовая сеть
                        val sohStatus = when {
                            (state.currentSoh ?: 100f) < 80f -> "critical"
                            (state.currentSoh ?: 100f) < 90f -> "warning"
                            else -> "ok"
                        }
                        val sohColor = when (sohStatus) {
                            "critical" -> colors.socRed; "warning" -> colors.socYellow; else -> colors.accentGreen
                        }
                        val tempColor = when (state.batteryHealthStatus) {
                            "critical" -> colors.socRed; "warning" -> colors.socYellow; else -> colors.accentGreen
                        }
                        val voltageColor = when (state.voltage12vStatus) {
                            "critical" -> colors.socRed; "warning" -> colors.socYellow; else -> colors.accentGreen
                        }
                        // МОм: ≥1 healthy, 0.5-1 watch, <0.5 the pack is leaking to the body.
                        val insulationMohm = state.insulationKohm?.let { it / 1000.0 }
                        val insulationStatus = when {
                            insulationMohm == null -> "ok"
                            insulationMohm >= 1.0 -> "ok"
                            insulationMohm >= 0.5 -> "warning"
                            else -> "critical"
                        }
                        val insulationColor = when (insulationStatus) {
                            "critical" -> colors.socRed; "warning" -> colors.socYellow
                            else -> if (insulationMohm == null) colors.textPrimary else colors.accentGreen
                        }
                        // batteryHealthStatus already folds in the cell delta (same 50/90 mV
                        // thresholds as the cell colour), so the border only gains insulation here.
                        val worstColor = when {
                            sohStatus == "critical" ||
                                state.batteryHealthStatus == "critical" ||
                                state.voltage12vStatus == "critical" ||
                                insulationStatus == "critical" -> colors.socRed
                            sohStatus == "warning" ||
                                state.batteryHealthStatus == "warning" ||
                                state.voltage12vStatus == "warning" ||
                                insulationStatus == "warning" -> colors.socYellow
                            else -> colors.accentGreen
                        }
                        BatteryCompactCard(
                            sohText = state.currentSoh?.let { "%.0f%%".format(it) } ?: "—",
                            sohColor = sohColor,
                            tempText = state.avgBatTemp?.let { "${it}°" } ?: "—",
                            tempColor = tempColor,
                            voltageText = state.voltage12v?.let { stringResource(R.string.dashboard_voltage_value, it) } ?: "—",
                            voltageColor = voltageColor,
                            cellDeltaText = state.cellVoltageDelta
                                ?.let { stringResource(R.string.tech_value_mv, Math.round(it * 1000.0).toInt()) } ?: "—",
                            cellDeltaColor = com.bydmate.app.ui.tech.cellDeltaColor(state.cellVoltageDelta, state.soc, colors),
                            insulationText = insulationMohm
                                ?.let { stringResource(R.string.tech_value_mohm, it) } ?: "—",
                            insulationColor = insulationColor,
                            borderColor = worstColor,
                            onClick = onOpenTechPanel
                        )
                        if (state.vehicleKind == VehicleKind.HYBRID) {
                            val fuelPct = state.fuelPercent
                            val tankEst = com.bydmate.app.domain.calculator.FuelTankMath.estimate(
                                fuelPct,
                                state.fuelTankLiters,
                            )
                            val tankText = when {
                                fuelPct == null -> "—"
                                tankEst != null -> stringResource(
                                    R.string.dashboard_fuel_compact_with_liters,
                                    fuelPct,
                                    tankEst.remainingLiters,
                                )
                                else -> "$fuelPct%"
                            }
                            FuelCompactCard(
                                tankText = tankText,
                                rangeText = state.fuelRangeKm
                                    ?.let { "$it ${stringResource(R.string.dashboard_unit_km)}" } ?: "—",
                                onClick = { fuelExpanded = true },
                            )
                        }
                        // TRIP 1 / TRIP 2 resettable counters row (long-press resets immediately without confirmation)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            TripCounterButton(stringResource(R.string.dashboard_trip1_label), state.trip1,
                                Modifier.weight(1f),
                                onClick = { viewModel.toggleTripExpanded(1) },
                                onLongClick = { viewModel.resetTripCounter(1) })
                            TripCounterButton(stringResource(R.string.dashboard_trip2_label), state.trip2,
                                Modifier.weight(1f),
                                onClick = { viewModel.toggleTripExpanded(2) },
                                onLongClick = { viewModel.resetTripCounter(2) })
                        }
                    }

                    // Pop-up dialogs
                    if (fuelExpanded && state.vehicleKind == VehicleKind.HYBRID) {
                        FuelDetailDialog(
                            state = state,
                            onEditPrice = { fuelExpanded = false; onOpenTariffPeriods() },
                            onDismiss = { fuelExpanded = false },
                        )
                    }
                    if (state.insightExpanded) {
                        val insightDialogColor = when (state.effectiveInsightTone) {
                            "critical" -> colors.socRed
                            "warning" -> colors.socYellow
                            else -> colors.accentGreen
                        }
                        CardDetailDialog(
                            title = null,
                            borderColor = insightDialogColor,
                            onDismiss = { viewModel.toggleInsightExpanded() }
                        ) {
                            val dynamics = state.insightDynamics
                            val insights = state.insightInsights
                            val hasContent = dynamics.isNotEmpty() || insights.isNotEmpty()
                            if (hasContent) {
                                BydCapsuleTray {
                                    BydCapsuleTab(
                                        label = stringResource(R.string.insight_period_week),
                                        selected = state.insightPeriodDays == 7,
                                        onClick = { viewModel.setInsightPeriod(7) },
                                    )
                                    BydCapsuleTab(
                                        label = stringResource(R.string.insight_period_month),
                                        selected = state.insightPeriodDays == 30,
                                        onClick = { viewModel.setInsightPeriod(30) },
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                // Dynamics table
                                if (dynamics.isNotEmpty()) {
                                    Column {
                                        dynamics.forEach { metric ->
                                            if (metric.section != null) {
                                                Text(
                                                    metric.section,
                                                    color = colors.textMuted,
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 2.dp)
                                                )
                                            }
                                            DynamicsRow(metric = metric)
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(10.dp))
                                }
                                // Divider
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(1.dp)
                                        .background(colors.cardBorder)
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                // Insights as bullet points
                                if (insights.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        insights.forEach { text ->
                                            Row(modifier = Modifier.fillMaxWidth()) {
                                                Box(
                                                    modifier = Modifier
                                                        .padding(top = 7.dp, end = 8.dp)
                                                        .size(5.dp)
                                                        .background(
                                                            insightDialogColor.copy(alpha = 0.5f),
                                                            shape = CircleShape
                                                        )
                                                )
                                                StyledInsightText(text = text, bulletColor = insightDialogColor)
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(8.dp))
                                }
                                // Footer
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    state.insightDate?.let {
                                        Text(it, color = colors.textMuted, fontSize = 11.sp)
                                    }
                                }
                            } else {
                                Text(stringResource(R.string.dashboard_insight_no_data), color = colors.textMuted, fontSize = 13.sp)
                            }
                        }
                    }
                    // TRIP 1 popup
                    state.trip1?.let { t ->
                        if (state.trip1Expanded) TripCounterDialog(
                            stringResource(R.string.dashboard_trip1_label), t, state.currencySymbol,
                            mode = state.trip1AutoReset,
                            onModeChange = { viewModel.setTripAutoReset(1, it) },
                            onResetClick = {
                                viewModel.toggleTripExpanded(1)
                                confirmResetTrip = 1
                            },
                        ) { viewModel.toggleTripExpanded(1) }
                    }
                    // TRIP 2 popup
                    state.trip2?.let { t ->
                        if (state.trip2Expanded) TripCounterDialog(
                            stringResource(R.string.dashboard_trip2_label), t, state.currencySymbol,
                            mode = state.trip2AutoReset,
                            onModeChange = { viewModel.setTripAutoReset(2, it) },
                            onResetClick = {
                                viewModel.toggleTripExpanded(2)
                                confirmResetTrip = 2
                            },
                        ) { viewModel.toggleTripExpanded(2) }
                    }
                }
                if (state.showSeasonal2026 && maxWidth >= 240.dp) {
                    SeasonalSnowflakeButton(
                        onClick = onOpenYearInReview,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(top = 6.dp, start = 4.dp),
                    )
                }
            }

            // RIGHT COLUMN — period filter + 4 cards + recent trips
            Column(
                modifier = Modifier.weight(0.6f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Period chips in recessed glass capsule tray
                BydCapsuleTray {
                    BydCapsuleTab(stringResource(R.string.dashboard_period_day), state.period == DashboardPeriod.TODAY, { viewModel.setPeriod(DashboardPeriod.TODAY) })
                    BydCapsuleTab(stringResource(R.string.dashboard_period_week), state.period == DashboardPeriod.WEEK, { viewModel.setPeriod(DashboardPeriod.WEEK) })
                    BydCapsuleTab(stringResource(R.string.dashboard_period_month), state.period == DashboardPeriod.MONTH, { viewModel.setPeriod(DashboardPeriod.MONTH) })
                    BydCapsuleTab(stringResource(R.string.dashboard_period_year), state.period == DashboardPeriod.YEAR, { viewModel.setPeriod(DashboardPeriod.YEAR) })
                    BydCapsuleTab(stringResource(R.string.dashboard_period_all), state.period == DashboardPeriod.ALL, { viewModel.setPeriod(DashboardPeriod.ALL) })
                }

                // 4 stat cards
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (state.vehicleKind == VehicleKind.HYBRID) {
                        HybridStatCards(
                            state = state,
                            onOpenTrips = { onOpenTrips(state.period) },
                            onOpenCharges = { onOpenCharges(state.period) },
                            onOpenTemperature = onOpenTemperature,
                            onOpenTariffPeriods = onOpenTariffPeriods,
                        )
                    } else {
                        StatCard(
                            stringResource(R.string.dashboard_stat_distance),
                            stringResource(R.string.dashboard_stat_km_value, state.totalKm),
                            stringResource(R.string.dashboard_trip_count, state.tripCount),
                            colors.textPrimary,
                            Modifier.weight(1f).fillMaxHeight(),
                            onClick = { onOpenTrips(state.period) },
                        )
                        StatCard(
                            stringResource(R.string.dashboard_stat_energy),
                            stringResource(R.string.dashboard_stat_kwh_value, state.totalKwh),
                            null,
                            colors.accentBlue,
                            Modifier.weight(1f).fillMaxHeight(),
                            onClick = { onOpenCharges(state.period) },
                        )
                        val consColor = if (state.avgConsumption > 0) consumptionColor(state.avgConsumption) else colors.textSecondary
                        StatCard(
                            stringResource(R.string.dashboard_stat_consumption),
                            if (state.avgConsumption > 0) "%.1f/100".format(state.avgConsumption) else "—",
                            null,
                            consColor,
                            Modifier.weight(1f).fillMaxHeight(),
                            onClick = onOpenTemperature,
                        )
                        StatCard(
                            stringResource(R.string.dashboard_stat_cost),
                            "%.2f %s".format(state.totalCost, state.currencySymbol),
                            null,
                            colors.accentGreen,
                            Modifier.weight(1f).fillMaxHeight(),
                            onClick = onOpenTariffPeriods,
                        )
                    }
                }

                SectionHeader(text = stringResource(R.string.dashboard_recent_trips_title))
                // DM-i adds the «л» column between kWh and /100; EV keeps today's six weights.
                val showFuel = state.vehicleKind == VehicleKind.HYBRID
                val weights = com.bydmate.app.ui.trips.columnWeights(state.vehicleKind)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(stringResource(R.string.dashboard_col_time), color = colors.textMuted, fontSize = 11.sp, modifier = Modifier.weight(weights[0]))
                    Text(stringResource(R.string.dashboard_col_duration), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, modifier = Modifier.weight(weights[1]))
                    Text(stringResource(R.string.dashboard_unit_km), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, modifier = Modifier.weight(weights[2]))
                    Text(stringResource(R.string.dashboard_unit_kwh), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, modifier = Modifier.weight(weights[3]))
                    if (showFuel) {
                        Text(stringResource(R.string.dashboard_unit_liters), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End,
                            maxLines = 1, modifier = Modifier.weight(weights[4]))
                    }
                    Text(stringResource(R.string.dashboard_col_per100), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, modifier = Modifier.weight(weights[weights.size - 2]))
                    Text(state.currencySymbol, color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, modifier = Modifier.weight(weights.last()))
                }
                if (state.recentTrips.isNotEmpty()) {
                    // The bottom padding matches the left column's, so the last row ends level
                    // with the TRIP cards.
                    WholeRowsColumn(
                        rowSpacing = 4.dp,
                        maxRows = DASHBOARD_TRIP_ROWS,
                        modifier = Modifier.weight(1f).padding(bottom = 4.dp),
                    ) {
                        state.recentTrips.forEach { trip ->
                            TripCard(
                                trip = trip,
                                onClick = { onOpenTripDetail(trip) },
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
    }
}

private val GaugeMaxSize = 180.dp

private const val DASHBOARD_TRIP_ROWS = 6

// The gauge glow reaches 10.5 dp above its square; the column's 4 dp top padding covers the rest.
private val GaugeGlowRoom = 8.dp
private val RowsToCardsGap = 8.dp

@Composable
private fun BoxScope.DashboardCarBackground(bg: ResolvedDashboardBg) {
    val colors = BydTheme.colors
    when (bg) {
        ResolvedDashboardBg.None -> Unit
        is ResolvedDashboardBg.Preset -> {
            val density = LocalDensity.current
            val lightColorFilter = remember {
                ColorFilter.colorMatrix(
                    ColorMatrix(
                        floatArrayOf(
                            0.45f, 0f, 0f, 0f, 0f,
                            0f, 0.45f, 0f, 0f, 0f,
                            0f, 0f, 0.45f, 0f, 0f,
                            0f, 0f, 0f, 1f, 0f,
                        )
                    )
                )
            }
            Image(
                painter = painterResource(bg.preset.drawableRes),
                contentDescription = null,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth(0.88f)
                    .graphicsLayer {
                        alpha = if (colors.isLight) 0.14f else 0.17f
                        translationY = with(density) { (-6).dp.toPx() }
                    },
                contentScale = ContentScale.Fit,
                colorFilter = if (colors.isLight) lightColorFilter else null,
            )
        }
        is ResolvedDashboardBg.CustomPhoto -> {
            var bitmap by remember(bg.path, bg.revision) { mutableStateOf<ImageBitmap?>(null) }
            LaunchedEffect(bg.path, bg.revision) {
                bitmap = withContext(Dispatchers.IO) {
                    decodeCustomBackground(bg.path)
                }
            }
            // The whole photo in the gauge's upper zone (#545): a crop over the full column
            // pushed a square car down and cut it.
            bitmap?.let { img ->
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .fillMaxHeight(0.62f),
                ) {
                    Image(
                        bitmap = img,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        alignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    0.0f to colors.navyDark.copy(alpha = if (colors.isLight) 0.76f else 0.68f),
                                    0.65f to colors.navyDark.copy(alpha = if (colors.isLight) 0.80f else 0.74f),
                                    1.0f to colors.navyDeep,
                                )
                            )
                    )
                }
            }
        }
    }
}

@Composable
private fun TripResetConfirmDialog(
    tripNum: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
    val tripLabel = stringResource(
        if (tripNum == 1) R.string.dashboard_trip1_label else R.string.dashboard_trip2_label
    )
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dashboard_trip_reset_confirm_title, tripLabel)) },
        text = { Text(stringResource(R.string.dashboard_trip_reset_confirm_body, tripLabel)) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    stringResource(R.string.dashboard_trip_reset_button),
                    color = colors.socRed,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    stringResource(R.string.settings_cancel_button),
                    color = colors.textSecondary,
                )
            }
        },
    )
}

internal data class LeftColumnPlacement(
    val gaugeSize: Int,
    val rowsY: Int,
    val cardsY: Int,
    val totalHeight: Int,
)

@Suppress("LongParameterList")
internal fun computeLeftColumnPlacement(
    width: Int,
    targetHeight: Int,
    minGaugePx: Int,
    maxGaugePx: Int,
    rowsHeight: Int,
    cardsHeight: Int,
    rowsToCardsGapPx: Int,
): LeftColumnPlacement {
    val gaugeSize = (targetHeight - rowsHeight - cardsHeight)
        .coerceIn(minGaugePx, maxOf(minGaugePx, maxGaugePx))
        .coerceAtMost(width)
    val needed = gaugeSize + rowsHeight + cardsHeight
    val totalHeight = maxOf(targetHeight, needed)
    val cardsY = totalHeight - cardsHeight
    val desiredRowsY = cardsY - rowsHeight - rowsToCardsGapPx
    val rowsY = desiredRowsY.coerceAtLeast(gaugeSize).coerceAtMost(cardsY - rowsHeight)
    return LeftColumnPlacement(
        gaugeSize = gaugeSize,
        rowsY = rowsY,
        cardsY = cardsY,
        totalHeight = totalHeight,
    )
}

/**
 * Left column of Главная. [content] emits the gauge, the rows under it and the card stack, in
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
        val placement = computeLeftColumnPlacement(
            width = width,
            targetHeight = constraints.minHeight,
            minGaugePx = ceil(gaugeMinSize.toPx()).toInt(),
            maxGaugePx = maxOf(gaugeMinSize, GaugeMaxSize).roundToPx(),
            rowsHeight = rows.height,
            cardsHeight = cards.height,
            rowsToCardsGapPx = RowsToCardsGap.roundToPx(),
        )
        val gauge = measurables[0].measure(Constraints.fixed(placement.gaugeSize, placement.gaugeSize))
        val height = constraints.constrainHeight(placement.totalHeight)
        layout(width, height) {
            gauge.place((width - placement.gaugeSize) / 2, 0)
            rows.place((width - rows.width) / 2, placement.rowsY)
            cards.place((width - cards.width) / 2, placement.cardsY)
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
    onStatusTap: () -> Unit,
) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "BYDMate",
            color = colors.textPrimary,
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
            // The ADB verdict sits beside the status chip when the helper channel needs attention.
            if (isServiceRunning && adbChecking) {
                Text(
                    stringResource(R.string.adb_verdict_checking),
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(modifier = Modifier.width(8.dp))
            } else if (isServiceRunning && adbVerdict != null && adbVerdict != AdbVerdict.OK) {
                Box(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClick = onAdbTap)
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = adbVerdictText(adbVerdict),
                        color = adbVerdictColor(adbVerdict, colors),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
            }
            val headerStatus = dashboardHeaderStatus(isServiceRunning, vehicleDataConnected)
            val statusDotColor = when (headerStatus) {
                DashboardHeaderStatus.ONLINE -> colors.accentGreen
                DashboardHeaderStatus.DATA_OFFLINE -> colors.socYellow
                DashboardHeaderStatus.OFFLINE -> colors.textMuted
            }
            val statusText = when (headerStatus) {
                DashboardHeaderStatus.ONLINE -> stringResource(R.string.dashboard_status_online)
                DashboardHeaderStatus.DATA_OFFLINE -> stringResource(R.string.dashboard_vehicle_data_offline)
                DashboardHeaderStatus.OFFLINE -> stringResource(R.string.dashboard_status_offline)
            }
            val statusTextColor = when (headerStatus) {
                DashboardHeaderStatus.DATA_OFFLINE -> colors.socYellow
                DashboardHeaderStatus.ONLINE -> colors.textPrimary
                DashboardHeaderStatus.OFFLINE -> colors.textSecondary
            }
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onStatusTap),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .bydGlassSurface(cornerRadius = 99.dp)
                        .padding(horizontal = 11.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(statusDotColor)
                    )
                    Text(
                        text = statusText,
                        color = statusTextColor,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Honest header status derived from service lifecycle and vehicle telemetry connectivity. */
internal enum class DashboardHeaderStatus {
    ONLINE,
    DATA_OFFLINE,
    OFFLINE,
}

internal fun dashboardHeaderStatus(
    isServiceRunning: Boolean,
    vehicleDataConnected: Boolean,
): DashboardHeaderStatus = when {
    !isServiceRunning -> DashboardHeaderStatus.OFFLINE
    vehicleDataConnected -> DashboardHeaderStatus.ONLINE
    else -> DashboardHeaderStatus.DATA_OFFLINE
}

private const val CUSTOM_BG_MAX_DIMENSION_PX = 1280

/** Power-of-two [BitmapFactory.Options.inSampleSize] capping the longest edge near [maxEdgePx]. */
internal fun computeBitmapSampleSize(width: Int, height: Int, maxEdgePx: Int = CUSTOM_BG_MAX_DIMENSION_PX): Int {
    if (width <= 0 || height <= 0 || maxEdgePx <= 0) return 1
    var sample = 1
    var halfW = width / 2
    var halfH = height / 2
    while (halfW >= maxEdgePx || halfH >= maxEdgePx) {
        sample *= 2
        halfW /= 2
        halfH /= 2
    }
    return sample
}

@Suppress("TooGenericExceptionCaught") // corrupted or huge files must degrade to null, never crash Dashboard
private fun decodeCustomBackground(path: String): ImageBitmap? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    val opts = BitmapFactory.Options().apply {
        inSampleSize = computeBitmapSampleSize(bounds.outWidth, bounds.outHeight)
    }
    BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
} catch (e: CancellationException) {
    throw e
} catch (_: OutOfMemoryError) {
    null
} catch (_: Throwable) {
    null
}

// ============================================================================
// Shared UI components
// ============================================================================

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        color = BydTheme.colors.textPrimary,
        fontSize = 18.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
internal fun StatCard(
    title: String,
    value: String,
    subtitle: String?,
    accentColor: Color,
    modifier: Modifier = Modifier,
    valueMaxLines: Int = Int.MAX_VALUE,
    onClick: (() -> Unit)? = null,
) {
    val colors = BydTheme.colors
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .bydGlassSurface(cornerRadius = 12.dp)
            .then(
                if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
            )
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(horizontal = 12.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(title, color = colors.textSecondary, fontSize = 11.sp)
            Text(
                value,
                color = accentColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                maxLines = valueMaxLines,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle ?: "",
                color = colors.textMuted,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PlaceholderText(text: String) {
    Text(
        text = text,
        color = BydTheme.colors.textSecondary,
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
    val colors = BydTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!iconLast) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text = text,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            color = colors.textPrimary,
        )
        if (iconLast) {
            Spacer(Modifier.width(5.dp))
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.textMuted,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}
