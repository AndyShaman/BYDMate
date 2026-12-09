package com.bydmate.app.ui

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.font.FontWeight
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bydmate.app.R
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.repository.ProfileCase
import com.bydmate.app.data.repository.RangeSetupValues
import com.bydmate.app.domain.calculator.Trend
import com.bydmate.app.domain.usage.CarFullSnapshot
import com.bydmate.app.domain.usage.LearnedRate
import com.bydmate.app.domain.usage.RangeSetup
import com.bydmate.app.domain.usage.RealRange
import com.bydmate.app.domain.usage.RealRangeEstimates
import com.bydmate.app.domain.usage.RealRangeEvidence
import com.bydmate.app.domain.usage.RealRangePart
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.RealRangeStatus
import com.bydmate.app.domain.usage.RateBasis
import com.bydmate.app.domain.usage.SourceRates
import com.bydmate.app.domain.usage.TemperatureBand
import com.bydmate.app.domain.usage.initial
import com.bydmate.app.ui.dashboard.DashboardPeriod
import com.bydmate.app.ui.dashboard.DashboardUiState
import com.bydmate.app.ui.dashboard.HomeContent
import com.bydmate.app.ui.dashboard.HybridPetrolPresentation
import com.bydmate.app.ui.dashboard.homeDrive
import com.bydmate.app.ui.dashboard.homeHero
import com.bydmate.app.ui.range.LearnedSoFar
import com.bydmate.app.ui.range.LearnedSoFarUiState
import com.bydmate.app.ui.range.RangeFormCallbacks
import com.bydmate.app.ui.range.RangeSettingsCallbacks
import com.bydmate.app.ui.range.RangeSettingsSectionContent
import com.bydmate.app.ui.range.RangeSetupFormContent
import com.bydmate.app.ui.range.RangeSetupUiState
import com.bydmate.app.ui.stats.StatsContent
import com.bydmate.app.ui.stats.StatsUiState
import com.bydmate.app.ui.theme.BYDMateTheme
import com.bydmate.app.ui.theme.CardSurface
import com.bydmate.app.ui.theme.NavyDeep
import com.bydmate.app.ui.theme.RedesignPx
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary
import com.bydmate.app.ui.theme.mockPx
import com.bydmate.app.ui.theme.mockSp
import com.bydmate.app.ui.widget.FloatingWidgetView
import com.bydmate.app.ui.widget.WidgetPreviewActivity
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Read-only visual evidence for the real-range redesign. An emulator has no car data, so every
 * screen is mounted through its stateless `...Content` composable with a fixed state: no Hilt,
 * no vehicle reads, no actions. PNGs stay in externalCacheDir/real-range-preview so the
 * operator can pull them and compare them with the mockups.
 */
@RunWith(AndroidJUnit4::class)
class RealRangePreviewCaptureTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val targetContext = instrumentation.targetContext
    private val outputDir = File(targetContext.externalCacheDir, OUTPUT_DIRECTORY)

    private class Case(
        val name: String,
        /** When set, the case crops its PNG to the bounds of the marked node (plus padding). */
        val cropToMarked: Boolean = false,
        /** Text of a clickable node to activate before the capture (expands a collapsed block). */
        val clickText: String? = null,
        val content: @Composable (onMarked: (ComposeRect) -> Unit) -> Unit,
    )

    @Test
    fun capturesRealRangePreviewMatrix() {
        outputDir.mkdirs()
        require(outputDir.isDirectory) { "Could not create preview directory: $outputDir" }
        outputDir.listFiles { file -> file.extension == "png" }?.forEach { file ->
            check(file.delete()) { "Could not remove previous preview: $file" }
        }

        val cases = cases()
        assertTrue("Capture matrix changed: ${cases.size}", cases.size == EXPECTED_CAPTURE_COUNT)
        assertTrue("Duplicate capture names", cases.map { it.name }.distinct().size == cases.size)

        ActivityScenario.launch(WidgetPreviewActivity::class.java).use { scenario ->
            cases.forEach { capture(scenario, it) }
        }

        val files = outputDir.listFiles { file -> file.extension == "png" }.orEmpty()
        assertTrue("Expected $EXPECTED_CAPTURE_COUNT PNGs, found ${files.size} in $outputDir", files.size == EXPECTED_CAPTURE_COUNT)
    }

    private fun capture(scenario: ActivityScenario<WidgetPreviewActivity>, case: Case) {
        val marked = AtomicReference<ComposeRect?>(null)
        scenario.onActivity { activity ->
            activity.setContent { BYDMateTheme { case.content { marked.set(it) } } }
        }
        instrumentation.waitForIdleSync()
        if (case.clickText != null) {
            click(scenario, case.clickText)
        }
        // Let layout, fonts and any one-frame effect settle before the screenshot.
        Thread.sleep(SETTLE_MS)
        instrumentation.waitForIdleSync()

        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "No screenshot for ${case.name}" }
        try {
            if (case.cropToMarked) {
                val bounds = requireNotNull(marked.get()) { "${case.name} reported no bounds" }
                val location = IntArray(2)
                scenario.onActivity { it.findViewById<View>(android.R.id.content).getLocationOnScreen(location) }
                val crop = Rect(
                    (location[0] + bounds.left.roundToInt() - CROP_PAD).coerceAtLeast(0),
                    (location[1] + bounds.top.roundToInt() - CROP_PAD).coerceAtLeast(0),
                    (location[0] + bounds.right.roundToInt() + CROP_PAD).coerceAtMost(bitmap.width),
                    (location[1] + bounds.bottom.roundToInt() + CROP_PAD).coerceAtMost(bitmap.height),
                )
                assertTrue("${case.name} has empty crop $crop", crop.width() > 0 && crop.height() > 0)
                val cropped = Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width(), crop.height())
                try {
                    writePng(cropped, File(outputDir, "${case.name}.png"))
                } finally {
                    cropped.recycle()
                }
            } else {
                writePng(bitmap, File(outputDir, "${case.name}.png"))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun writePng(bitmap: Bitmap, file: File) {
        FileOutputStream(file).use { stream ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) { "Could not write $file" }
        }
        check(file.length() > 0) { "Wrote an empty PNG: $file" }
    }

    // --- Semantics click, same approach as DashboardInteractionsTest ---

    private fun click(scenario: ActivityScenario<WidgetPreviewActivity>, text: String) {
        var x = 0f
        var y = 0f
        scenario.onActivity {
            val roots = android.view.inspector.WindowInspector.getGlobalWindowViews().mapNotNull(::findComposeRoot)
            val nodes = roots.flatMap { descendants(it.semanticsOwner.unmergedRootSemanticsNode).toList() }
            val target = nodes.filter { node ->
                node.config.contains(SemanticsActions.OnClick) && descendants(node).any {
                    it.config.contains(SemanticsProperties.Text) &&
                        it.config[SemanticsProperties.Text].joinToString("") { value -> value.text } == text
                }
            }.minByOrNull { descendants(it).count() } ?: error("Expected one clickable '$text'")
            val origin = IntArray(2)
            (roots.first() as View).getLocationOnScreen(origin)
            x = origin[0] + target.boundsInRoot.center.x
            y = origin[1] + target.boundsInRoot.center.y
        }
        // A real touch, so the node reacts the way it does for a user.
        val down = android.os.SystemClock.uptimeMillis()
        instrumentation.sendPointerSync(android.view.MotionEvent.obtain(down, down, android.view.MotionEvent.ACTION_DOWN, x, y, 0))
        instrumentation.sendPointerSync(android.view.MotionEvent.obtain(down, down + 60, android.view.MotionEvent.ACTION_UP, x, y, 0))
        instrumentation.waitForIdleSync()
    }

    private fun descendants(node: SemanticsNode): Sequence<SemanticsNode> = sequence {
        yield(node)
        node.children.forEach { yieldAll(descendants(it)) }
    }

    private fun findComposeRoot(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is ViewGroup) repeat(view.childCount) { index ->
            findComposeRoot(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    // --- Fixed states ---

    private val now = System.currentTimeMillis()

    private fun part(
        km: Double, low: Double, high: Double, rough: Boolean, evidence: RealRangeEvidence,
        learnedKm: Double, carKm: Int?,
    ) = RealRangePart(km, low, high, rough, evidence, learnedKm, RateBasis.BAND, carKm)

    private fun learnedRange(status: RealRangeStatus = RealRangeStatus.LIVE) = RealRange(
        status = status,
        electric = part(41.0, 36.0, 47.0, false, RealRangeEvidence.LEARNED, 412.0, 52),
        petrol = part(622.0, 560.0, 690.0, false, RealRangeEvidence.LEARNED, 1180.0, 700),
        combinedKm = 663.0, combinedLowKm = 600.0, combinedHighKm = 730.0,
        band = TemperatureBand.ZERO_TO_10,
        temperatureEffectPercent = 8,
        lastKnownAtWallMs = if (status == RealRangeStatus.LAST_KNOWN) now - 40 * 60_000L else null,
    )

    private fun estimateRange() = RealRange(
        status = RealRangeStatus.LIVE,
        electric = part(46.0, 37.0, 55.0, true, RealRangeEvidence.YOUR_ESTIMATE, 0.0, 52),
        petrol = part(640.0, 512.0, 768.0, true, RealRangeEvidence.YOUR_ESTIMATE, 0.0, 700),
        combinedKm = 686.0, combinedLowKm = 549.0, combinedHighKm = 823.0,
        band = null, temperatureEffectPercent = null, lastKnownAtWallMs = null,
    )

    private val waitingRange = RealRange(
        status = RealRangeStatus.WAITING, electric = null, petrol = null,
        combinedKm = null, combinedLowKm = null, combinedHighKm = null,
        band = null, temperatureEffectPercent = null, lastKnownAtWallMs = null,
    )

    private val hybridBase = DashboardUiState(
        vehicleKind = VehicleKind.HYBRID,
        soc = 62, fuelPercent = 70, fuelRangeKm = 560, evRangeKm = 38,
        exteriorTemp = 4, insideTemp = 22, voltage12v = 12.4, avgBatTemp = 25,
        isServiceRunning = true,
        rangeEngineStartPercent = 30, rangeTankLitres = 83.0,
    )

    private val drivingState = hybridBase.copy(
        realRange = learnedRange(), rangeSetupDone = true,
        sessionStartedAt = now - 24 * 60_000L, tripDistanceKm = 18.4, currentEngineKm = 3.0,
        currentPetrol = HybridPetrolPresentation(0.2, 6.5, litresPartial = false, ratePartial = false),
    )

    private val firstDaysState = hybridBase.copy(
        realRange = estimateRange(), rangeSetupDone = false, rangeSetupPromptNeeded = false,
        sessionStartedAt = now - 9 * 60_000L, tripDistanceKm = 6.2, currentEngineKm = 0.0,
        currentPetrol = HybridPetrolPresentation(0.0, null, litresPartial = false, ratePartial = false),
    )

    private val lastKnownState = hybridBase.copy(
        realRange = learnedRange(RealRangeStatus.LAST_KNOWN), rangeSetupDone = true, sessionStartedAt = null,
        lastTrip = TripEntity(
            startTs = now - 3 * 3_600_000L, endTs = now - 2 * 3_600_000L, distanceKm = 54.0,
            socStart = 80, socEnd = 41, hevKm = 12.0, fuelLiters = 0.9,
        ),
    )

    private val waitingState = hybridBase.copy(realRange = waitingRange, rangeSetupDone = true, sessionStartedAt = null)

    private val evState = DashboardUiState(
        vehicleKind = VehicleKind.EV, soc = 74, estimatedRangeKm = 318.0, exteriorTemp = 11, insideTemp = 22,
        sessionStartedAt = now - 24 * 60_000L, tripDistanceKm = 18.4, consumption = 16.2,
        consumptionTrend = Trend.FLAT, isServiceRunning = true,
    )

    private fun rates(learned: Boolean): RealRangeRates {
        val base = RealRangeRates.initial(
            profileId = "preview", estimates = RealRangeEstimates(80.0, 800.0),
            engineStartPercent = 30, tankLitres = 83.0, petrolReservePercent = 3, nowMs = now,
        )
        if (!learned) return base
        fun bar(rate: Double, km: Double) = LearnedRate(rate, 0.0004, km, 6, 6)
        return base.copy(
            electric = SourceRates(
                bar(0.96, 412.0),
                mapOf(
                    TemperatureBand.MINUS_10_TO_0 to bar(1.25, 60.0),
                    TemperatureBand.ZERO_TO_10 to bar(1.05, 110.0),
                    TemperatureBand.TEN_TO_20 to bar(0.92, 140.0),
                    TemperatureBand.ABOVE_20 to bar(0.84, 102.0),
                ),
            ),
            petrol = SourceRates(
                bar(0.115, 1180.0),
                mapOf(
                    TemperatureBand.ZERO_TO_10 to bar(0.125, 320.0),
                    TemperatureBand.TEN_TO_20 to bar(0.112, 540.0),
                    TemperatureBand.ABOVE_20 to bar(0.108, 320.0),
                ),
            ),
            learnedDrives = 14,
            carFull = CarFullSnapshot(evFullKm = 90, fuelFullKm = 900),
        )
    }

    private val statsDashboard = hybridBase.copy(
        period = DashboardPeriod.WEEK, totalKm = 412.0, totalKwh = 61.0, avgConsumption = 14.8,
        totalCost = 38.5, tripCount = 23, periodHevKm = 96.0,
        periodPetrol = HybridPetrolPresentation(7.4, 7.7, litresPartial = false, ratePartial = false),
    )

    private val setup = RangeSetup(engineStartPercent = 30, tankLitres = 83.0, petrolReservePercent = 3)

    private val formState = RangeSetupUiState(values = RangeSetupValues(30, 83.0, 80.0, 800.0))
    private val sameCarState = formState.copy(case = ProfileCase.OTHER_INSTALLATION, askSameCar = true)

    private val learnedSoFar = LearnedSoFarUiState(
        learned = LearnedSoFar(
            km = 1592, drives = 14, sinceMs = now - 20 * 86_400_000L,
            batteryKmPerPercent = 1.02, petrolLitresPer100Km = 6.1,
        ),
        seedTrips = 9,
    )

    private val diagnosticsLines = listOf(
        "Profile: confirmed on this installation",
        "Windows: electric 14, petrol 11",
        "Seed: 9 electric trips, 3 petrol trips, 2 skipped",
        "Screen: 1920x1080, density 1.5, font scale 1.0",
    )

    private fun settingsCallbacks() = RangeSettingsCallbacks(
        form = RangeFormCallbacks({}, {}, {}, {}, {}),
        onSameCar = {}, onResetLearning = {}, onCopyDiagnostics = {},
    )

    @Composable
    private fun SettingsPage(form: RangeSetupUiState, scrollToEnd: Boolean = false) {
        val scroll = rememberScrollState()
        // Re-runs when the content grows (diagnostics expand), so the end stays in view.
        if (scrollToEnd) LaunchedEffect(scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
        Box(Modifier.fillMaxSize().background(NavyDeep).verticalScroll(scroll).padding(mockPx(RedesignPx.CARD_PADDING))) {
            RangeSettingsSectionContent(form, learnedSoFar, diagnosticsLines, settingsCallbacks())
        }
    }

    /** The sheet's own layout (RangeSetupSheet) on a dimmed page, without the Hilt ViewModel. */
    @Composable
    private fun SheetLayout() {
        Box(Modifier.fillMaxSize().background(NavyDeep), contentAlignment = Alignment.BottomCenter) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CardSurface)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = mockPx(RedesignPx.CARD_PADDING), vertical = mockPx(RedesignPx.GAP)),
                verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
            ) {
                Text(
                    stringResource(R.string.range_setup_title), color = TextPrimary,
                    fontSize = mockSp(RedesignPx.TITLE), fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.range_setup_intro), color = TextSecondary,
                    fontSize = mockSp(RedesignPx.BODY), lineHeight = mockSp(RedesignPx.BODY) * 1.35f,
                )
                RangeSetupFormContent(formState, {}, {}, {}, {}, {})
            }
        }
    }

    @Composable
    private fun Home(state: DashboardUiState) {
        val context = androidx.compose.ui.platform.LocalContext.current
        HomeContent(
            state = state, hero = homeHero(context, state, now), drive = homeDrive(context, state, now),
            onOpenCarData = {}, onOpenTechPanel = {}, onOpenPetrolDetail = {}, onOpenRangeSetup = {},
        )
    }

    @Composable
    private fun Stats(dashboard: DashboardUiState, stats: StatsUiState) {
        StatsContent(
            dashboard = dashboard, stats = stats, onSetPeriod = {}, onOpenDrives = {}, onOpenCharges = {},
            onToggleTrip = {}, onRequestTripReset = {}, onOpenRangeSetup = {},
        )
    }

    @Composable
    private fun WidgetOnBackdrop(range: RealRange?, scaleFactor: Float, onMarked: (ComposeRect) -> Unit) {
        Box(
            Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF344E6B)),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.onGloballyPositioned { onMarked(it.boundsInRoot()) }) {
                FloatingWidgetView(
                    soc = 62, rangeKm = 38.0, consumption = 16.2, trend = Trend.FLAT,
                    sessionStartedAt = now - 24 * 60_000L, tripDistanceKm = 18.4,
                    insideTemp = 22, batTemp = 25, voltage12v = 13.1, alpha = 1f,
                    scaleFactor = scaleFactor,
                    kind = VehicleKind.HYBRID, fuelPercent = 70, fuelRangeKm = 560,
                    petrol = HybridPetrolPresentation(0.2, 6.5, litresPartial = false, ratePartial = false),
                    realRange = range,
                )
            }
        }
    }

    private fun cases(): List<Case> = listOf(
        Case("home_hybrid_driving_learned") { Home(drivingState) },
        Case("home_hybrid_first_days_estimate") { Home(firstDaysState) },
        Case("home_hybrid_last_known") { Home(lastKnownState) },
        Case("home_hybrid_waiting") { Home(waitingState) },
        Case("home_ev") { Home(evState) },
        Case("range_setup_sheet") { SheetLayout() },
        Case("settings_range_same_car_question") { SettingsPage(sameCarState) },
        Case("stats_hybrid_after_save") {
            Stats(statsDashboard, StatsUiState(VehicleKind.HYBRID, true, rates(true), setup, TemperatureBand.ZERO_TO_10))
        },
        Case("stats_hybrid_before_save") {
            Stats(statsDashboard, StatsUiState(VehicleKind.HYBRID, false, null, null, null))
        },
        Case("stats_ev") {
            Stats(evState.copy(totalKm = 412.0, totalKwh = 61.0, avgConsumption = 14.8, tripCount = 23),
                StatsUiState(VehicleKind.EV))
        },
        Case("settings_range_learned_so_far") { SettingsPage(formState) },
        Case("settings_range_learned_diagnostics_open", clickText = "Diagnostics") { SettingsPage(formState, scrollToEnd = true) },
        Case("widget_hybrid_live_1_0", cropToMarked = true) { WidgetOnBackdrop(learnedRange(), 1f, it) },
        Case("widget_hybrid_live_1_5", cropToMarked = true) { WidgetOnBackdrop(learnedRange(), 1.5f, it) },
        Case("widget_hybrid_last_known_1_0", cropToMarked = true) {
            WidgetOnBackdrop(learnedRange(RealRangeStatus.LAST_KNOWN), 1f, it)
        },
        Case("widget_hybrid_waiting_1_0", cropToMarked = true) { WidgetOnBackdrop(waitingRange, 1f, it) },
    )

    private companion object {
        const val OUTPUT_DIRECTORY = "real-range-preview"
        const val EXPECTED_CAPTURE_COUNT = 16
        const val SETTLE_MS = 600L
        const val CROP_PAD = 24
    }
}
