package com.bydmate.app.ui.charges

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.bydmate.app.domain.battery.BatteryState
import com.bydmate.app.ui.components.AppAlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.data.local.dao.ChargeSummary
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.domain.BatteryThresholds
import com.bydmate.app.ui.tech.voltage12vColor
import androidx.compose.ui.graphics.PathEffect
import kotlin.math.roundToInt
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

private val CHARGE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

@Composable
fun ChargesScreen(
    pendingPeriod: ChargesPeriod? = null,
    onConsumePendingPeriod: () -> Unit = {},
    viewModel: ChargesViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = BydTheme.colors

    LaunchedEffect(pendingPeriod) {
        if (pendingPeriod != null) {
            viewModel.setPeriod(pendingPeriod)
            onConsumePendingPeriod()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        if (!state.initialAutoserviceCheckDone) {
            Box(modifier = Modifier.fillMaxSize())
            return@Column
        }

        if (state.autoserviceAllSentinel) {
            SentinelEmptyState()
            return@Column
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                ChargesChip(stringResource(R.string.dashboard_period_day), state.period == ChargesPeriod.TODAY) { viewModel.setPeriod(ChargesPeriod.TODAY) }
                ChargesChip(stringResource(R.string.dashboard_period_week), state.period == ChargesPeriod.WEEK) { viewModel.setPeriod(ChargesPeriod.WEEK) }
                ChargesChip(stringResource(R.string.dashboard_period_month), state.period == ChargesPeriod.MONTH) { viewModel.setPeriod(ChargesPeriod.MONTH) }
                ChargesChip(stringResource(R.string.dashboard_period_year), state.period == ChargesPeriod.YEAR) { viewModel.setPeriod(ChargesPeriod.YEAR) }
                ChargesChip(stringResource(R.string.dashboard_period_all), state.period == ChargesPeriod.ALL) { viewModel.setPeriod(ChargesPeriod.ALL) }
                Spacer(modifier = Modifier.width(12.dp))
                ChargesChip(stringResource(R.string.charges_filter_all), state.typeFilter == ChargeTypeFilter.ALL) { viewModel.setTypeFilter(ChargeTypeFilter.ALL) }
                ChargesChip("AC", state.typeFilter == ChargeTypeFilter.AC) { viewModel.setTypeFilter(ChargeTypeFilter.AC) }
                ChargesChip("DC", state.typeFilter == ChargeTypeFilter.DC) { viewModel.setTypeFilter(ChargeTypeFilter.DC) }
            }
            Box(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.accentGreen)
                    .clickable { viewModel.onCreateNewCharge() }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    stringResource(R.string.charges_add_button),
                    color = colors.onAccent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(modifier = Modifier.fillMaxSize()) {
            if (state.months.isEmpty()) {
                Column(
                    modifier = Modifier.weight(0.65f).fillMaxHeight(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        stringResource(R.string.charges_empty),
                        color = colors.textSecondary,
                        fontSize = 14.sp
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(0.65f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    for (month in state.months) {
                        item(key = "month_${month.yearMonth}", contentType = "month") {
                            ChargesMonthHeader(
                                month = month,
                                expanded = month.yearMonth in state.expandedMonths,
                                currencySymbol = state.currencySymbol,
                                onClick = { viewModel.toggleMonth(month.yearMonth) }
                            )
                        }
                        if (month.yearMonth in state.expandedMonths) {
                            for (day in month.days) {
                                item(key = "day_${month.yearMonth}_${day.date}", contentType = "day") {
                                    ChargesDayHeader(
                                        day = day,
                                        expanded = day.date in state.expandedDays,
                                        currencySymbol = state.currencySymbol,
                                        onClick = { viewModel.toggleDay(day.date) }
                                    )
                                }
                                if (day.date in state.expandedDays) {
                                    item(key = "cheader_${month.yearMonth}_${day.date}", contentType = "header") {
                                        ChargesColumnHeaders(currencySymbol = state.currencySymbol)
                                    }
                                    for (charge in day.charges) {
                                        item(key = "charge_${charge.id}", contentType = "charge") {
                                            ChargeRow(
                                                charge = charge,
                                                currencySymbol = state.currencySymbol,
                                                onLongClick = { viewModel.onLongPressCharge(charge) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(1.dp)
                    .background(colors.cardBorder.copy(alpha = 0.5f))
            )

            ChargesStatsPanel(
                periodSummary = state.periodSummary,
                currencySymbol = state.currencySymbol,
                bmsLifetimeKm = state.bmsLifetimeKm,
                // After sleep the live counter is gone: the remembered one keeps the block and its cycles.
                bmsLifetimeKwh = state.bmsLifetimeKwh?.takeIf { it >= BatteryState.MIN_COUNTER_KWH } ?: state.bmsLifetimeKwhLastKnown,
                equivCycles = state.equivCycles,
                sohSeries = state.sohSeries,
                sohOdometerRange = state.sohOdometerRange,
                v12DailySeries = state.v12DailySeries,
                v12DateRange = state.v12DateRange,
                cellDeltaSeries = state.cellDeltaSeries,
                batTempSeries = state.batTempSeries,
                modifier = Modifier.weight(0.35f).fillMaxHeight()
            )
        }

        state.selectedChargeForAction?.let { charge ->
            ChargeActionDialog(
                charge = charge,
                onDismiss = { viewModel.onDismissActionSheet() },
                onEdit = { viewModel.onEditCharge() },
                onDeletePrompt = { viewModel.onConfirmDeletePrompt() },
            )
        }
        state.editingCharge?.let { charge ->
            ChargeEditDialog(
                charge = charge,
                schedule = state.tariffSchedule,
                batteryCapacityKwh = state.effectiveCapacityKwh,
                currencySymbol = state.currencySymbol,
                onDismiss = { viewModel.onDismissEdit() },
                onSave = { viewModel.onSaveEdit(it) },
            )
        }
        state.deleteConfirmCharge?.let { charge ->
            AppAlertDialog(
                onDismissRequest = { viewModel.onDismissDeleteConfirm() },
                title = { Text(stringResource(R.string.charges_delete_dialog_title), color = colors.textPrimary) },
                text = {
                    Text(
                        stringResource(R.string.charges_delete_dialog_text, charge.kwhCharged?.let { "%.1f".format(it) } ?: "-"),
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
}

@Composable
private fun ChargeActionDialog(
    charge: ChargeEntity,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onDeletePrompt: () -> Unit,
) {
    val colors = BydTheme.colors
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurface,
        title = {
            Text(
                "${charge.type ?: "—"} • ${charge.kwhCharged?.let { "%.1f".format(it) } ?: "—"} кВт·ч",
                color = colors.textPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onEdit)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.charges_action_edit), color = colors.textPrimary, fontSize = 16.sp)
                }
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

// ─── Fallback states ──────────────────────────────────────────────────────────

@Composable
private fun SentinelEmptyState() {
    val colors = BydTheme.colors
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .background(colors.cardSurface, RoundedCornerShape(12.dp))
                .border(1.dp, colors.cardBorder, RoundedCornerShape(12.dp))
                .padding(horizontal = 32.dp, vertical = 60.dp)
        ) {
            Text(
                text = stringResource(R.string.charges_sentinel_empty_text),
                color = colors.textSecondary,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                lineHeight = 20.sp
            )
        }
    }
}

// ─── List components ──────────────────────────────────────────────────────────

@Composable
private fun ChargesMonthHeader(
    month: ChargesMonthGroup,
    expanded: Boolean,
    currencySymbol: String,
    onClick: () -> Unit
) {
    val colors = BydTheme.colors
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
            Text(if (expanded) "▼" else "▶", color = colors.accentGreen, fontSize = 11.sp)
            Spacer(modifier = Modifier.width(6.dp))
            Text(month.label, color = colors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "${month.sessionCount}",
                color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(min = 36.dp)
            )
            Text(
                stringResource(R.string.trips_kwh_decimal_value, month.totalKwh),
                color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(min = 88.dp)
            )
            Text(
                "%.2f %s".format(month.totalCost, currencySymbol),
                color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(min = 72.dp)
            )
        }
    }
}

@Composable
private fun ChargesDayHeader(
    day: ChargesDayGroup,
    expanded: Boolean,
    currencySymbol: String,
    onClick: () -> Unit
) {
    val colors = BydTheme.colors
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
            Text(if (expanded) "▼" else "▶", color = colors.accentBlue, fontSize = 11.sp)
            Spacer(modifier = Modifier.width(6.dp))
            Text(day.label, color = colors.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "${day.sessionCount}",
                color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(min = 36.dp)
            )
            Text(
                stringResource(R.string.trips_kwh_decimal_value, day.totalKwh),
                color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(min = 88.dp)
            )
            Text(
                "%.2f %s".format(day.totalCost, currencySymbol),
                color = colors.textSecondary, fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
                modifier = Modifier.widthIn(min = 72.dp)
            )
        }
    }
}

@Composable
private fun ChargesColumnHeaders(currencySymbol: String) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 36.dp, end = 12.dp, top = 4.dp, bottom = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.charges_col_time), color = colors.textMuted, fontSize = 11.sp, modifier = Modifier.weight(1.25f))
        Text("SOC", color = colors.textMuted, fontSize = 11.sp, modifier = Modifier.weight(1.1f))
        Text(stringResource(R.string.charges_col_kwh), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, modifier = Modifier.weight(0.8f))
        Text(currencySymbol.lowercase(), color = colors.textMuted, fontSize = 11.sp, textAlign = TextAlign.End, modifier = Modifier.weight(0.85f))
    }
    HorizontalDivider(
        color = colors.cardBorder.copy(alpha = 0.5f),
        thickness = 0.5.dp,
        modifier = Modifier.padding(start = 36.dp, end = 12.dp)
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChargeRow(
    charge: ChargeEntity,
    currencySymbol: String,
    onLongClick: () -> Unit,
) {
    val colors = BydTheme.colors
    val startTime = remember(charge.startTs) {
        Instant.ofEpochMilli(charge.startTs)
            .atZone(ZoneId.systemDefault())
            .format(CHARGE_TIME_FORMATTER)
    }

    val socText = when {
        charge.socStart != null && charge.socEnd != null -> "${charge.socStart}% → ${charge.socEnd}%"
        charge.socStart != null -> "${charge.socStart}% → —"
        else -> "—"
    }

    val kwh = charge.kwhCharged?.let { "%.1f".format(it) } ?: "—"
    val cost = charge.cost?.let { "%.2f".format(it) } ?: "—"

    // `type` is authoritative (classifier + user override); gunState is the raw handshake
    // value, see chargeTypeLabel. The filter and the details header already use `type`.
    val typeLabel = chargeTypeLabel(type = charge.type, gunState = charge.gunState)
    val typeColor = when (typeLabel) {
        "DC" -> colors.accentOrange
        else -> colors.accentBlue
    }

    Column(
        modifier = Modifier.combinedClickable(
            onClick = { /* no-op for plain tap */ },
            onLongClick = onLongClick,
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .padding(start = 36.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Type badge + time
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1.25f)
            ) {
                Box(
                    modifier = Modifier
                        .background(colors.cardSurfaceElevated, RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                ) {
                    Text(
                        typeLabel,
                        color = typeColor,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    startTime,
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            Text(
                socText,
                color = colors.textMuted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1.1f)
            )
            Text(
                kwh,
                color = colors.accentGreen,
                fontSize = 14.sp,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(0.8f)
            )
            Text(
                cost,
                color = colors.textSecondary,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(0.85f)
            )
        }
        HorizontalDivider(
            color = colors.cardBorder.copy(alpha = 0.3f),
            thickness = 0.5.dp,
            modifier = Modifier.padding(start = 36.dp, end = 12.dp)
        )
    }
}

// ─── Stats panel ──────────────────────────────────────────────────────────────

@Composable
private fun ChargesStatsPanel(
    periodSummary: ChargeSummary,
    currencySymbol: String,
    bmsLifetimeKm: Double?,
    bmsLifetimeKwh: Double?,
    equivCycles: Double,
    sohSeries: List<Float>,
    sohOdometerRange: Pair<Double, Double>?,
    v12DailySeries: List<Float>,
    v12DateRange: Pair<Long, Long>?,
    cellDeltaSeries: List<Float>,
    batTempSeries: List<Float>,
    modifier: Modifier = Modifier
) {
    val colors = BydTheme.colors
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        SectionLabel(stringResource(R.string.charges_stats_period_label))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.cardSurface, RoundedCornerShape(10.dp))
                .border(1.dp, colors.cardBorder, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            StatRow(stringResource(R.string.charges_stats_sessions), "${periodSummary.sessionCount}", colors.textPrimary)
            Spacer(modifier = Modifier.height(4.dp))
            StatRow(stringResource(R.string.charges_col_kwh), "%.1f".format(periodSummary.totalKwh), colors.accentGreen)
            Spacer(modifier = Modifier.height(4.dp))
            StatRow(stringResource(R.string.charges_stats_cost), "%.2f %s".format(periodSummary.totalCost, currencySymbol), colors.textPrimary)
        }

        SectionLabel(stringResource(R.string.charges_stats_lifetime_label))
        if (bmsLifetimeKwh != null) {
            val avgPer100 = if (bmsLifetimeKm != null && bmsLifetimeKm > 0)
                bmsLifetimeKwh / bmsLifetimeKm * 100.0 else null
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.cardSurface, RoundedCornerShape(10.dp))
                    .border(1.dp, colors.cardBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                StatRow(stringResource(R.string.charges_stats_pumped_total), stringResource(R.string.charges_kwh_value, bmsLifetimeKwh), colors.accentGreen)
                Spacer(modifier = Modifier.height(4.dp))
                StatRow(stringResource(R.string.charges_stats_equiv_cycles), "%.1f".format(equivCycles), colors.textPrimary)
                Spacer(modifier = Modifier.height(4.dp))
                StatRow(
                    stringResource(R.string.charges_stats_bms_mileage),
                    bmsLifetimeKm?.let { stringResource(R.string.trips_km_decimal_value, it) } ?: "-",
                    colors.textPrimary
                )
                Spacer(modifier = Modifier.height(4.dp))
                StatRow(
                    stringResource(R.string.charges_stats_per100km),
                    avgPer100?.let { stringResource(R.string.trips_kwh_decimal_value, it) } ?: "-",
                    colors.accentBlue
                )
            }

            if (sohSeries.size >= 2) {
                MiniLineChart(
                    series = sohSeries,
                    title = "SoH (%)",
                    lineColor = colors.accentGreen,
                    valueFormat = { "%.0f".format(it) },
                    axisLabels = sohOdometerRange?.let { (from, to) ->
                        stringResource(R.string.charges_chart_axis_km, from.roundToInt()) to
                            stringResource(R.string.charges_chart_axis_km, to.roundToInt())
                    },
                )
            }
        } else {
            PlaceholderBlock(stringResource(R.string.charges_lifetime_waiting))
        }
        // The day's lowest 12 V: the resting voltage, before the DC-DC lifts it to 13.9 V.
        if (v12DailySeries.size >= 2) {
            val locale = Locale.getDefault()
            val v12AxisLabels = remember(v12DateRange, locale) {
                v12DateRange?.let { (from, to) ->
                    val dayFormat = SimpleDateFormat("dd MMM", locale)
                    dayFormat.format(Date(from)) to dayFormat.format(Date(to))
                }
            }
            MiniLineChart(
                series = v12DailySeries,
                title = stringResource(R.string.charges_chart_12v_title),
                lineColor = voltage12vColor(v12DailySeries.last().toDouble(), colors),
                valueFormat = { "%.1f".format(it) },
                axisLabels = v12AxisLabels,
                warnGuide = BatteryThresholds.V12_WARN.toFloat(),
                critGuide = BatteryThresholds.V12_CRIT.toFloat(),
                yMinOverride = minOf(v12DailySeries.min(), V12_CHART_FLOOR),
                yMaxOverride = maxOf(v12DailySeries.max(), V12_CHART_CEIL),
            )
        }

        SectionLabel(stringResource(R.string.charges_stats_dynamics_label))
        if (cellDeltaSeries.size >= 3) {
            MiniLineChart(
                series = cellDeltaSeries,
                title = stringResource(R.string.charges_chart_cell_delta_title),
                lineColor = colors.accentBlue,
                valueFormat = { "%.3f".format(it) }
            )
        } else {
            ChartPlaceholder(stringResource(R.string.charges_chart_cell_delta_placeholder, cellDeltaSeries.size))
        }
        if (batTempSeries.size >= 3) {
            MiniLineChart(
                series = batTempSeries,
                title = stringResource(R.string.charges_chart_bat_temp_title),
                lineColor = colors.accentOrange,
                valueFormat = { "%.1f".format(it) }
            )
        } else {
            ChartPlaceholder(stringResource(R.string.charges_chart_bat_temp_placeholder, batTempSeries.size))
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        color = BydTheme.colors.textMuted,
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp
    )
}

@Composable
private fun PlaceholderBlock(text: String) {
    val colors = BydTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.cardSurface, RoundedCornerShape(10.dp))
            .border(1.dp, colors.cardBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 10.dp)
    ) {
        Text(text, color = colors.textMuted, fontSize = 11.sp, lineHeight = 15.sp)
    }
}

@Composable
private fun ChartPlaceholder(text: String) {
    val colors = BydTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .background(colors.cardSurface, RoundedCornerShape(10.dp))
            .border(1.dp, colors.cardBorder, RoundedCornerShape(10.dp))
            .padding(10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text, color = colors.textMuted, fontSize = 11.sp)
    }
}

@Composable
private fun StatRow(label: String, value: String, valueColor: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = BydTheme.colors.textMuted, fontSize = 11.sp)
        Text(value, color = valueColor, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
    }
}

/** The 12 V chart always spans at least this band, so its guides at 12.0 and 12.5 V show. */
private const val V12_CHART_FLOOR = 12.0f
private const val V12_CHART_CEIL = 12.8f

/**
 * [axisLabels] are drawn under the line at its two ends (first and last point); [warnGuide] and
 * [critGuide] are dashed reference lines; the overrides widen the value range past the data.
 */
@Composable
private fun MiniLineChart(
    series: List<Float>,
    title: String,
    lineColor: Color,
    valueFormat: (Float) -> String = { "%.2f".format(it) },
    axisLabels: Pair<String, String>? = null,
    warnGuide: Float? = null,
    critGuide: Float? = null,
    yMinOverride: Float? = null,
    yMaxOverride: Float? = null,
) {
    val colors = BydTheme.colors
    val minVal = yMinOverride ?: series.min()
    val maxVal = yMaxOverride ?: series.max()
    val isFlat = maxVal - minVal < 0.005f
    val latest = series.last()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.cardSurface, RoundedCornerShape(10.dp))
            .border(1.dp, colors.cardBorder, RoundedCornerShape(10.dp))
            .padding(10.dp)
    ) {
        // Title + latest value on the right.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, color = colors.textSecondary, fontSize = 11.sp)
            Text(
                valueFormat(latest),
                color = lineColor,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Y-axis labels: max on top, min on bottom. For a flat series we
            // collapse to one row centered vertically next to the line.
            Column(
                modifier = Modifier
                    .widthIn(min = 36.dp)
                    .heightIn(min = 60.dp),
                verticalArrangement = if (isFlat) Arrangement.Center else Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End
            ) {
                if (isFlat) {
                    Text(
                        valueFormat(latest),
                        color = colors.textMuted,
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace
                    )
                } else {
                    Text(
                        valueFormat(maxVal),
                        color = colors.textMuted,
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        valueFormat(minVal),
                        color = colors.textMuted,
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            Spacer(modifier = Modifier.width(6.dp))
            Spacer(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .heightIn(min = 60.dp)
                    .drawWithCache {
                        val w = size.width
                        val h = size.height
                        val pad = 4.dp.toPx()
                        val gridStroke = 0.5.dp.toPx()
                        val guideStroke = 1.dp.toPx()
                        val lineStroke = Stroke(
                            width = 2.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        )
                        val range = maxVal - minVal
                        val lastIdx = (series.size - 1).coerceAtLeast(1)
                        val path = Path()
                        series.forEachIndexed { index, value ->
                            val x = pad + (index.toFloat() / lastIdx) * (w - pad * 2)
                            val y = if (isFlat) {
                                // Constant series: draw line at vertical center instead
                                // of pinning it to the bottom (range≈0 collapses y to h-pad).
                                h / 2f
                            } else {
                                pad + (1f - (value - minVal) / range) * (h - pad * 2)
                            }
                            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        val dash = if (!isFlat) {
                            PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
                        } else {
                            null
                        }
                        val guides = if (!isFlat) {
                            buildList {
                                warnGuide?.takeIf { it in minVal..maxVal }?.let { value ->
                                    val gy = pad + (1f - (value - minVal) / range) * (h - pad * 2)
                                    add(gy to colors.socYellow.copy(alpha = GUIDE_ALPHA))
                                }
                                critGuide?.takeIf { it in minVal..maxVal }?.let { value ->
                                    val gy = pad + (1f - (value - minVal) / range) * (h - pad * 2)
                                    add(gy to colors.socRed.copy(alpha = GUIDE_ALPHA))
                                }
                            }
                        } else {
                            emptyList()
                        }
                        onDrawBehind {
                            // Top + bottom grid lines so the chart has a clear frame.
                            drawLine(
                                color = colors.chartGrid,
                                start = Offset(pad, pad),
                                end = Offset(w - pad, pad),
                                strokeWidth = gridStroke,
                            )
                            drawLine(
                                color = colors.chartGrid,
                                start = Offset(pad, h - pad),
                                end = Offset(w - pad, h - pad),
                                strokeWidth = gridStroke,
                            )
                            if (dash != null) {
                                for ((gy, guideColor) in guides) {
                                    drawLine(
                                        color = guideColor,
                                        start = Offset(pad, gy),
                                        end = Offset(w - pad, gy),
                                        strokeWidth = guideStroke,
                                        pathEffect = dash,
                                    )
                                }
                            }
                            drawPath(path, lineColor, style = lineStroke)
                        }
                    }
            )
        }
        axisLabels?.let { (start, end) ->
            // Indented by the y-axis column (36 dp) plus its 6 dp gap, so the labels sit under the line.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 42.dp, top = 3.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(start, color = colors.textMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
                Text(end, color = colors.textMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
            }
        }
    }
}

private const val GUIDE_ALPHA = 0.45f

// ─── Chip ─────────────────────────────────────────────────────────────────────

@Composable
private fun ChargesChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = BydTheme.colors
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, fontSize = 12.sp) },
        shape = RoundedCornerShape(8.dp),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = colors.accentGreen,
            selectedLabelColor = colors.onAccent,
            containerColor = colors.cardSurface,
            labelColor = colors.textSecondary
        ),
        border = FilterChipDefaults.filterChipBorder(
            borderColor = Color.Transparent,
            selectedBorderColor = Color.Transparent,
            enabled = true,
            selected = selected
        )
    )
}
