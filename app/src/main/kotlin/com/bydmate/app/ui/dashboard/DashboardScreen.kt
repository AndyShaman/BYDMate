package com.bydmate.app.ui.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.bydmate.app.R
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.domain.usage.RealRangeEvidence
import com.bydmate.app.ui.components.AdbVerdictDialog
import com.bydmate.app.ui.components.adbVerdictColor
import com.bydmate.app.ui.components.adbVerdictText
import com.bydmate.app.ui.range.RangeSetupSheet
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.AccentOrange
import com.bydmate.app.ui.theme.CardSurface
import com.bydmate.app.ui.theme.CardSurfaceElevated
import com.bydmate.app.ui.theme.ChartGrid
import com.bydmate.app.ui.theme.NavyDeep
import com.bydmate.app.ui.theme.RedesignPx
import com.bydmate.app.ui.theme.SocGreen
import com.bydmate.app.ui.theme.SocYellow
import com.bydmate.app.ui.theme.TabularNumbers
import com.bydmate.app.ui.theme.TextMuted
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary
import com.bydmate.app.ui.theme.mockPx
import com.bydmate.app.ui.theme.mockSp
import kotlinx.coroutines.delay

// Mockup px values of Main.dc.html / HomeLearning.dc.html that are not shared tokens.
private const val RIGHT_COLUMN_PX = 640
private const val HERO_GROUP_GAP_PX = 32
private const val INNER_GAP_PX = 16
private const val SMALL_GAP_PX = 4
private const val HERO_UNIT_PX = 56
private const val SOURCE_KM_PX = 44
private const val SOURCE_TITLE_COLUMN_PX = 220
private const val SOURCE_KM_COLUMN_PX = 200
private const val BAR_HEIGHT_PX = 16
private const val BAR_MARKER_WIDTH_PX = 4
private const val BAR_MARKER_OVERHANG_PX = 8
private const val PILL_PADDING_V_PX = 8
private const val PILL_PADDING_H_PX = 16
private const val INSET_RADIUS_PX = 16
private const val ICON_PX = 32
private const val STATUS_DOT_PX = 12
private const val STATUS_ROW_PITCH_PX = 48
private const val CLOCK_TICK_MS = 15_000L

// Every tappable row stays at least this tall, whatever the screen density.
private val MinTouch = 48.dp

private val Hybrid = VehicleKind.HYBRID

// onOpenTrips and onOpenStats stay for source compatibility with AppNavigation; Trips and Stats
// open from the navigation rail and the Stats screen now (Steps 11 and 15).
@Suppress("UnusedParameter")
@Composable
fun DashboardScreen(
    onOpenTechPanel: () -> Unit,
    onOpenTrips: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTariffPeriods: () -> Unit,
    viewModel: DashboardViewModel = hiltViewModel(),
    openPetrolDetail: Boolean = false,
    onPetrolDetailOpened: () -> Unit = {},
    onOpenStats: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // The verdict the dialog was opened for; cleared when the problem goes away so the dialog
    // cannot pop up by itself the next time a verdict appears.
    var openAdbVerdict by remember { mutableStateOf<AdbVerdict?>(null) }
    var fuelExpanded by remember { mutableStateOf(false) }
    var setupOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(openPetrolDetail, state.vehicleKind) {
        if (openPetrolDetail && state.vehicleKind == Hybrid) {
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

    // Drive duration and "Last known · N min ago" age with the clock, not only with new car data.
    val nowMs by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(CLOCK_TICK_MS)
            value = System.currentTimeMillis()
        }
    }
    val context = LocalContext.current
    HomeContent(
        state = state,
        hero = homeHero(context, state, nowMs),
        drive = homeDrive(context, state, nowMs),
        onOpenCarData = { openAdbVerdict = state.adbVerdict },
        onOpenTechPanel = onOpenTechPanel,
        onOpenPetrolDetail = { fuelExpanded = true },
        onOpenRangeSetup = { setupOpen = true },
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
    if (fuelExpanded && state.vehicleKind == Hybrid) {
        FuelDetailDialog(
            state = state,
            onEditPrice = { fuelExpanded = false; onOpenTariffPeriods() },
            onDismiss = { fuelExpanded = false },
        )
    }
    // First launch opens the sheet by itself (decision 1); after "Not now" only the Home row opens it.
    if (state.vehicleKind == Hybrid && (state.rangeSetupPromptNeeded || setupOpen)) {
        RangeSetupSheet(onDismissed = { setupOpen = false })
    }
}

/**
 * Home: the real range on the left, the drive and status on the right (Main.dc.html). Stateless,
 * so previews and capture tests can mount it with a fixed state. Nothing here is needed while
 * driving: every tap opens optional detail.
 */
@Composable
fun HomeContent(
    state: DashboardUiState,
    hero: HomeHero,
    drive: HomeDrive,
    onOpenCarData: () -> Unit,
    onOpenTechPanel: () -> Unit,
    onOpenPetrolDetail: () -> Unit,
    onOpenRangeSetup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val gap = mockPx(RedesignPx.GAP)
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(NavyDeep)
            .padding(mockPx(RedesignPx.CARD_PADDING)),
    ) {
        // Each column fills the screen height and scrolls only when its content is taller.
        val columnHeight = maxHeight
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                RangeCard(
                    state = state,
                    hero = hero,
                    showSetupRow = state.vehicleKind == Hybrid && !state.rangeSetupPromptNeeded && !state.rangeSetupDone,
                    onOpenPetrolDetail = onOpenPetrolDetail,
                    onOpenRangeSetup = onOpenRangeSetup,
                    modifier = Modifier.heightIn(min = columnHeight),
                )
            }
            Box(Modifier.width(mockPx(RIGHT_COLUMN_PX)).fillMaxHeight().verticalScroll(rememberScrollState())) {
                FillFirstColumn(gap = gap, modifier = Modifier.heightIn(min = columnHeight)) {
                    DriveCard(drive)
                    StatusCard(state, hero, onOpenCarData, onOpenTechPanel)
                }
            }
        }
    }
}

/**
 * Column whose first child takes the height the others leave, like CSS `flex: 1`, but never less
 * than its own content, so a tall first child makes the column grow (and the caller scroll)
 * instead of being clipped.
 */
@Composable
private fun FillFirstColumn(gap: Dp, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val width = constraints.maxWidth
        val gapPx = gap.roundToPx()
        val rest = measurables.drop(1).map { it.measure(Constraints(minWidth = width, maxWidth = width)) }
        val restHeight = rest.sumOf { it.height + gapPx }
        val firstHeight = maxOf(measurables[0].minIntrinsicHeight(width), constraints.minHeight - restHeight)
        val first = measurables[0].measure(Constraints.fixed(width, firstHeight))
        layout(width, firstHeight + restHeight) {
            first.place(0, 0)
            var y = firstHeight + gapPx
            rest.forEach {
                it.place(0, y)
                y += it.height + gapPx
            }
        }
    }
}

@Composable
private fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(CardSurface, RoundedCornerShape(mockPx(RedesignPx.CARD_RADIUS)))
            .padding(mockPx(RedesignPx.CARD_PADDING)),
        content = content,
    )
}

@Composable
private fun CardTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        color = TextSecondary,
        fontSize = mockSp(RedesignPx.TITLE),
        lineHeight = mockSp(RedesignPx.TITLE) * 1.2f,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.semantics { heading() },
    )
}

// ---------------------------------------------------------------------------------------------
// Range card
// ---------------------------------------------------------------------------------------------

@Composable
private fun RangeCard(
    state: DashboardUiState,
    hero: HomeHero,
    showSetupRow: Boolean,
    onOpenPetrolDetail: () -> Unit,
    onOpenRangeSetup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hybrid = state.vehicleKind == Hybrid
    Card(modifier) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(mockPx(INNER_GAP_PX)),
        ) {
            CardTitle(
                stringResource(if (hybrid) R.string.home_range_title else R.string.home_range_title_ev),
                Modifier.weight(1f),
            )
            hero.evidenceLabel?.let { EvidencePill(it) }
        }
        GroupSpacer()

        Column(verticalArrangement = Arrangement.spacedBy(mockPx(INNER_GAP_PX))) {
            if (hero.heroText != null) HeroNumber(hero.heroText) else hero.statusText?.let { WaitingText(it) }
            hero.bandText?.let { BandLine(it) }
            if (hero.heroText != null) hero.statusText?.let { LastKnownLine(it) }
        }

        val live = hero.statusText == null
        if (hero.electric != null || hero.petrol != null) {
            GroupSpacer()
            Column(verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP))) {
                hero.electric?.let { line ->
                    SourceRow(
                        line = line,
                        color = AccentGreen,
                        level = state.soc.takeIf { live },
                        marker = state.rangeEngineStartPercent.takeIf { live },
                    )
                }
                hero.petrol?.let { line ->
                    SourceRow(
                        line = line,
                        color = AccentOrange,
                        level = state.fuelPercent.takeIf { live },
                        marker = null,
                        onClickLabel = stringResource(R.string.home_petrol_open_detail),
                        onClick = onOpenPetrolDetail,
                    )
                }
            }
        }

        if (hero.temperatureText != null || showSetupRow) {
            GroupSpacer()
            Column(verticalArrangement = Arrangement.spacedBy(mockPx(INNER_GAP_PX))) {
                hero.temperatureText?.let { TemperatureNote(it) }
                if (showSetupRow) SetupRow(onOpenRangeSetup)
            }
        }
    }
}

/** At least the mockup's 32 px between groups; extra height is shared out, as `space-between` does. */
@Composable
private fun ColumnScope.GroupSpacer() {
    Spacer(Modifier.height(mockPx(HERO_GROUP_GAP_PX)))
    Spacer(Modifier.weight(1f))
}

@Composable
private fun EvidencePill(text: String) {
    Text(
        text,
        color = TextSecondary,
        fontSize = mockSp(RedesignPx.TEXT_MIN),
        lineHeight = mockSp(RedesignPx.TEXT_MIN) * 1.3f,
        fontWeight = FontWeight.Medium,
        style = TabularNumbers,
        maxLines = 1,
        modifier = Modifier
            .background(CardSurfaceElevated, CircleShape)
            .padding(horizontal = mockPx(PILL_PADDING_H_PX), vertical = mockPx(PILL_PADDING_V_PX)),
    )
}

/** "663 km": the number at hero size, the unit after the last space smaller and dimmer. */
@Composable
private fun HeroNumber(text: String) {
    val split = text.lastIndexOf(' ')
    val number = if (split > 0) text.substring(0, split) else text
    val unit = if (split > 0) text.substring(split) else ""
    val heroSize = mockSp(RedesignPx.HERO)
    Text(
        buildAnnotatedString {
            append(number)
            withStyle(
                SpanStyle(
                    fontSize = mockSp(HERO_UNIT_PX),
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.sp,
                    color = TextSecondary,
                ),
            ) { append(unit) }
        },
        color = TextPrimary,
        fontSize = heroSize,
        lineHeight = heroSize * 0.95f,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.02).em,
        style = TabularNumbers,
        maxLines = 1,
    )
}

@Composable
private fun WaitingText(text: String) {
    Text(
        text,
        color = TextSecondary,
        fontSize = mockSp(RedesignPx.PAGE_TITLE),
        lineHeight = mockSp(RedesignPx.PAGE_TITLE) * 1.2f,
        fontWeight = FontWeight.SemiBold,
    )
}

/** "Likely 630–700 km · car shows 934 km": the car's figure is dimmer, as in the mockup. */
@Composable
private fun BandLine(text: String) {
    val split = text.indexOf(" · ")
    Text(
        buildAnnotatedString {
            if (split < 0) {
                append(text)
            } else {
                append(text.substring(0, split))
                withStyle(SpanStyle(color = TextMuted)) { append(text.substring(split)) }
            }
        },
        color = TextSecondary,
        fontSize = mockSp(RedesignPx.TITLE),
        lineHeight = mockSp(RedesignPx.TITLE) * 1.3f,
        style = TabularNumbers,
    )
}

@Composable
private fun LastKnownLine(text: String) {
    Text(
        text,
        color = SocYellow,
        fontSize = mockSp(RedesignPx.BODY),
        lineHeight = mockSp(RedesignPx.BODY) * 1.35f,
        fontWeight = FontWeight.Medium,
        style = TabularNumbers,
    )
}

/** One energy source: name and level on the leading edge, a level bar, its km and the car's km. */
@Composable
private fun SourceRow(
    line: HomeSourceLine,
    color: Color,
    level: Int?,
    marker: Int?,
    onClickLabel: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val rowModifier = if (onClick != null) {
        Modifier.clickable(onClickLabel = onClickLabel, role = Role.Button, onClick = onClick)
    } else Modifier
    Row(
        modifier = rowModifier.fillMaxWidth().heightIn(min = MinTouch),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
    ) {
        Column(Modifier.width(mockPx(SOURCE_TITLE_COLUMN_PX)), verticalArrangement = Arrangement.spacedBy(mockPx(SMALL_GAP_PX))) {
            Text(
                line.title,
                color = color,
                fontSize = mockSp(RedesignPx.LABEL),
                lineHeight = mockSp(RedesignPx.LABEL) * 1.3f,
                fontWeight = FontWeight.SemiBold,
            )
            line.detail?.let { SmallMuted(it) }
        }
        Box(Modifier.weight(1f)) {
            if (level != null) LevelBar(level, marker, color)
        }
        Column(Modifier.width(mockPx(SOURCE_KM_COLUMN_PX)), horizontalAlignment = Alignment.End) {
            Text(
                line.kmText,
                color = TextPrimary,
                fontSize = mockSp(SOURCE_KM_PX),
                lineHeight = mockSp(SOURCE_KM_PX) * 1.1f,
                fontWeight = FontWeight.SemiBold,
                style = TabularNumbers,
                maxLines = 1,
            )
            line.carText?.let { SmallMuted(it, TextAlign.End) }
        }
    }
}

@Composable
private fun SmallMuted(text: String, align: TextAlign = TextAlign.Start) {
    Text(
        text,
        color = TextMuted,
        fontSize = mockSp(RedesignPx.TEXT_MIN),
        lineHeight = mockSp(RedesignPx.TEXT_MIN) * 1.3f,
        style = TabularNumbers,
        textAlign = align,
    )
}

/**
 * Level bar. Decorative: the text beside it already says the level and the engine start level, so
 * it adds nothing for a screen reader. The marker shows where the engine starts.
 */
@Composable
private fun LevelBar(level: Int, marker: Int?, color: Color) {
    val barHeight = mockPx(BAR_HEIGHT_PX)
    val overhang = mockPx(BAR_MARKER_OVERHANG_PX)
    val markerWidth = mockPx(BAR_MARKER_WIDTH_PX)
    BoxWithConstraints(Modifier.fillMaxWidth().height(barHeight + overhang * 2)) {
        val shape = RoundedCornerShape(barHeight / 2)
        // ChartGrid (#34373D) is the mockup's bar track colour.
        Box(
            Modifier.align(Alignment.CenterStart).fillMaxWidth().height(barHeight).clip(shape).background(ChartGrid),
        ) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(level.coerceIn(0, 100) / 100f).clip(shape).background(color))
        }
        if (marker != null) {
            val x = maxWidth * (marker.coerceIn(0, 100) / 100f)
            Box(
                Modifier
                    .offset(x = x - markerWidth / 2)
                    .width(markerWidth)
                    .fillMaxHeight()
                    .background(TextPrimary, RoundedCornerShape(markerWidth / 2)),
            )
        }
    }
}

/** "3 °C. Your battery range is …": the temperature lead is bright, the rest secondary. */
@Composable
private fun TemperatureNote(text: String) {
    val split = text.indexOf(". ")
    InsetRow {
        Icon(
            Icons.Outlined.Thermostat,
            contentDescription = null,
            tint = TextSecondary,
            modifier = Modifier.size(mockPx(ICON_PX)),
        )
        Text(
            buildAnnotatedString {
                if (split < 0) {
                    append(text)
                } else {
                    withStyle(SpanStyle(color = TextPrimary, fontWeight = FontWeight.SemiBold)) {
                        append(text.substring(0, split + 1))
                    }
                    append(text.substring(split + 1))
                }
            },
            color = TextSecondary,
            fontSize = mockSp(RedesignPx.BODY),
            lineHeight = mockSp(RedesignPx.BODY) * 1.35f,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Compact entry to Range setup after "Not now"; shown until the first Save (decision 4). */
@Composable
private fun SetupRow(onClick: () -> Unit) {
    InsetRow(Modifier.clickable(role = Role.Button, onClick = onClick)) {
        Text(
            stringResource(R.string.home_setup_row),
            color = TextPrimary,
            fontSize = mockSp(RedesignPx.BODY),
            lineHeight = mockSp(RedesignPx.BODY) * 1.35f,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        Icon(
            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = TextSecondary,
            modifier = Modifier.size(mockPx(ICON_PX)),
        )
    }
}

@Composable
private fun InsetRow(modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    val shape = RoundedCornerShape(mockPx(INSET_RADIUS_PX))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MinTouch)
            .clip(shape)
            .background(CardSurfaceElevated, shape)
            .then(modifier)
            .padding(horizontal = mockPx(RedesignPx.GAP), vertical = mockPx(INNER_GAP_PX)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(mockPx(INNER_GAP_PX)),
        content = content,
    )
}

// ---------------------------------------------------------------------------------------------
// Drive card
// ---------------------------------------------------------------------------------------------

@Composable
private fun DriveCard(drive: HomeDrive, modifier: Modifier = Modifier) {
    Card(modifier) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(mockPx(INNER_GAP_PX)),
        ) {
            CardTitle(
                drive.title ?: stringResource(R.string.home_drive_this),
                Modifier.weight(1f).alignByBaseline(),
            )
            drive.durationText?.let {
                Text(
                    it,
                    color = TextMuted,
                    fontSize = mockSp(RedesignPx.TEXT_MIN),
                    lineHeight = mockSp(RedesignPx.TEXT_MIN) * 1.3f,
                    style = TabularNumbers,
                    modifier = Modifier.alignByBaseline(),
                )
            }
        }
        Spacer(Modifier.height(mockPx(RedesignPx.GAP)))
        if (drive.kind == HomeDriveKind.NONE) {
            Text(
                stringResource(R.string.home_drive_none),
                color = TextSecondary,
                fontSize = mockSp(RedesignPx.BODY),
                lineHeight = mockSp(RedesignPx.BODY) * 1.35f,
            )
            return@Card
        }
        Text(
            drive.distanceText ?: "—",
            color = TextPrimary,
            fontSize = mockSp(RedesignPx.DRIVE_VALUE),
            lineHeight = mockSp(RedesignPx.DRIVE_VALUE) * 1.05f,
            fontWeight = FontWeight.SemiBold,
            style = TabularNumbers,
        )
        Spacer(Modifier.height(mockPx(RedesignPx.GAP)))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP))) {
            if (drive.consumptionText != null) {
                DriveFact(stringResource(R.string.home_drive_consumption_label), drive.consumptionText, TextPrimary, Modifier.weight(1f))
            } else {
                DriveFact(stringResource(R.string.home_drive_on_battery), drive.batteryText ?: "—", AccentGreen, Modifier.weight(1f))
                DriveFact(stringResource(R.string.home_drive_on_petrol), drive.petrolText ?: "—", AccentOrange, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun DriveFact(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Column(modifier) {
        SmallMuted(label)
        Text(
            value,
            color = color,
            fontSize = mockSp(RedesignPx.TITLE),
            lineHeight = mockSp(RedesignPx.TITLE) * 1.3f,
            fontWeight = FontWeight.SemiBold,
            style = TabularNumbers,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// Status card
// ---------------------------------------------------------------------------------------------

@Composable
private fun StatusCard(
    state: DashboardUiState,
    hero: HomeHero,
    onOpenCarData: () -> Unit,
    onOpenTechPanel: () -> Unit,
) {
    Card {
        CardTitle(stringResource(R.string.home_status_title))
        Spacer(Modifier.height(mockPx(INNER_GAP_PX)))

        val verdict = state.adbVerdict
        val verdictProblem = state.isServiceRunning && !state.adbChecking && verdict != null && verdict != AdbVerdict.OK
        val (carDot, carValue) = when {
            !state.isServiceRunning -> TextMuted to stringResource(R.string.home_status_service_off)
            state.adbChecking -> TextMuted to stringResource(R.string.adb_verdict_checking)
            verdictProblem && verdict != null -> adbVerdictColor(verdict) to adbVerdictText(verdict)
            !state.vehicleDataConnected -> SocYellow to stringResource(R.string.home_status_no_data)
            else -> SocGreen to stringResource(R.string.home_status_live)
        }
        StatusRow(
            label = stringResource(R.string.home_status_car_data),
            value = carValue,
            dot = carDot,
            onClickLabel = stringResource(R.string.home_status_car_data_open),
            onClick = onOpenCarData.takeIf { verdictProblem },
        )

        // homeHero sets the evidence label only for a hybrid with both sources known.
        val learning = hero.evidenceLabel
        if (learning != null) {
            StatusRow(
                label = stringResource(R.string.home_status_range_learning),
                value = learning,
                dot = if (weakerEvidence(state) == RealRangeEvidence.LEARNED) SocGreen else SocYellow,
            )
        }

        StatusRow(
            label = stringResource(R.string.home_status_car_details),
            value = null,
            dot = null,
            onClick = onOpenTechPanel,
        )
    }
}

private fun weakerEvidence(state: DashboardUiState): RealRangeEvidence? {
    val electric = state.realRange?.electric?.evidence ?: return null
    val petrol = state.realRange.petrol?.evidence ?: return null
    return minOf(electric, petrol)
}

/**
 * Status line: a dot, the name and its state. The dot repeats the state's colour; the words carry
 * the meaning. Tappable rows end in a chevron so they read as controls.
 */
@Composable
private fun StatusRow(
    label: String,
    value: String?,
    dot: Color?,
    onClickLabel: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val rowModifier = if (onClick != null) {
        Modifier.clickable(onClickLabel = onClickLabel, role = Role.Button, onClick = onClick)
    } else Modifier
    Row(
        modifier = rowModifier.fillMaxWidth().heightIn(min = maxOf(mockPx(STATUS_ROW_PITCH_PX), MinTouch)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(mockPx(INNER_GAP_PX)),
    ) {
        // An empty slot keeps every label on the same leading edge.
        Box(
            Modifier
                .size(mockPx(STATUS_DOT_PX))
                .then(if (dot != null) Modifier.background(dot, CircleShape) else Modifier),
        )
        Text(
            label,
            color = TextPrimary,
            fontSize = mockSp(RedesignPx.BODY),
            lineHeight = mockSp(RedesignPx.BODY) * 1.35f,
            modifier = Modifier.weight(1f),
        )
        if (value != null) {
            Text(
                value,
                color = TextSecondary,
                fontSize = mockSp(RedesignPx.BODY),
                lineHeight = mockSp(RedesignPx.BODY) * 1.35f,
                style = TabularNumbers,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        if (onClick != null) {
            Icon(
                Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = TextSecondary,
                modifier = Modifier.size(mockPx(ICON_PX)),
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Petrol detail parts, shared with FuelDetailDialog and the trip counters (TripCounterViews.kt)
// ---------------------------------------------------------------------------------------------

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
