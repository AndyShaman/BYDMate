package com.bydmate.app.perf

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.dao.BatterySnapshotDao
import com.bydmate.app.data.local.entity.BatterySnapshotEntity
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.repository.ChargeRepository
import com.bydmate.app.data.repository.LifetimeChargingStats
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.BatteryState
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.cost.CostCalculator
import com.bydmate.app.domain.cost.TariffSchedule
import com.bydmate.app.domain.trips.TripTemperatureStats
import com.bydmate.app.ui.charges.ChargesViewModel
import com.bydmate.app.ui.charges.MAX_CHART_POINTS
import com.bydmate.app.ui.components.LaunchableAppsCache
import com.bydmate.app.ui.components.consumptionColor
import com.bydmate.app.ui.components.queryLaunchableApps
import com.bydmate.app.ui.theme.DarkBydColors
import com.bydmate.app.ui.trips.ScatterPlotBounds
import com.bydmate.app.ui.trips.deduplicateScatterDots
import com.bydmate.app.ui.widget.WidgetPreferences
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX07UiMainThreadStallsBenchTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val testMainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testMainDispatcher)
        LaunchableAppsCache.clearForTest()
    }

    @After
    fun tearDown() {
        LaunchableAppsCache.clearForTest()
        Dispatchers.resetMain()
    }

    @Test
    fun b07_uiMainThreadStalls_after() = runBlocking {
        val chargesVm = buildChargesViewModel()
        benchChargesGrouping(chargesVm)
        benchChargesHealthSeries(chargesVm)
        benchTripTemperatureAndScatter()
        benchWidgetPreferencesRemembered(this)
        benchAppLaunchPickerCache()
    }

    private fun benchChargesGrouping(chargesVm: ChargesViewModel) {
        val nowMs = 1_760_000_000_000L
        val yearMs = 365L * 86_400_000L
        val charges1000 = List(1000) { i ->
            val start = nowMs - (i * (yearMs / 1000L))
            ChargeEntity(
                id = i + 1L,
                startTs = start,
                endTs = start + 3_600_000L,
                type = if (i % 4 == 0) "DC" else "AC",
                socStart = 30,
                socEnd = 90,
                kwhCharged = 38.0 + (i % 15),
                cost = 12.5,
            )
        }

        // Warmup JVM / Robolectric locale & date classes (in BaselineUiAndEngineBenchTest, b05/b06 ran first).
        repeat(10) { chargesVm.groupChargesByMonthDay(charges1000) }

        val groupTimes = ArrayList<Double>(5)
        var groupAllocMb = 0.0
        repeat(5) {
            val allocGrp0 = BaselineMetrics.threadAllocatedBytes()
            val tGrp0 = System.nanoTime()
            val grouped = chargesVm.groupChargesByMonthDay(charges1000)
            groupTimes.add((System.nanoTime() - tGrp0) / 1_000_000.0)
            groupAllocMb = (BaselineMetrics.threadAllocatedBytes() - allocGrp0) / (1024.0 * 1024.0)
            assertTrue(grouped.isNotEmpty())
        }
        val groupMs = BaselineMetrics.median(groupTimes)

        BaselineMetrics.emit("B07_CHARGES_AFTER", "groupChargesByMonthDay_1000_ms", BaselineMetrics.fmt2(groupMs))
        BaselineMetrics.emit("B07_CHARGES_AFTER", "groupChargesByMonthDay_1000_alloc_mb", BaselineMetrics.fmt2(groupAllocMb))
    }

    private fun benchChargesHealthSeries(chargesVm: ChargesViewModel) {
        val nowMs = 1_760_000_000_000L
        val yearMs = 365L * 86_400_000L
        val snapshots5000 = List(5000) { i ->
            BatterySnapshotEntity(
                id = i + 1L,
                timestamp = nowMs - (5000 - i) * (yearMs / 5000L),
                odometerKm = 10_000.0 + i * 5.0,
                socStart = 35,
                socEnd = 85,
                kwhCharged = 35.0,
                calculatedCapacityKwh = 71.5,
                sohPercent = if (i % 5 == 0) 97.0 - (i / 2500.0) else null,
                cellDeltaV = 0.015,
                batTempAvg = 22.0,
                voltage12v = 12.7 + (i % 5) * 0.05,
            )
        }

        repeat(15) { chargesVm.publishHealthSeries(snapshots5000) }

        val publishTimes = ArrayList<Double>(7)
        var publishAllocMb = 0.0
        repeat(7) {
            val allocPub0 = BaselineMetrics.threadAllocatedBytes()
            val tPub0 = System.nanoTime()
            chargesVm.publishHealthSeries(snapshots5000)
            publishTimes.add((System.nanoTime() - tPub0) / 1_000_000.0)
            publishAllocMb = (BaselineMetrics.threadAllocatedBytes() - allocPub0) / (1024.0 * 1024.0)
        }
        val publishMs = BaselineMetrics.median(publishTimes)
        val state = chargesVm.uiState.value
        assertTrue(state.sohSeries.isNotEmpty())
        assertTrue(state.sohSeries.size <= MAX_CHART_POINTS)
        assertTrue(state.cellDeltaSeries.size <= MAX_CHART_POINTS)
        assertTrue(state.batTempSeries.size <= MAX_CHART_POINTS)

        BaselineMetrics.emit("B07_CHARGES_AFTER", "publishHealthSeries_5000_ms", BaselineMetrics.fmt2(publishMs))
        BaselineMetrics.emit("B07_CHARGES_AFTER", "publishHealthSeries_5000_alloc_mb", BaselineMetrics.fmt2(publishAllocMb))
        BaselineMetrics.emit("B07_CHARGES_AFTER", "sohSeries_points", state.sohSeries.size)
        BaselineMetrics.emit("B07_CHARGES_AFTER", "cellDeltaSeries_points", state.cellDeltaSeries.size)
        BaselineMetrics.emit("B07_CHARGES_AFTER", "batTempSeries_points", state.batTempSeries.size)
    }

    private fun buildChargesViewModel(): ChargesViewModel {
        val chargeRepo = mockk<ChargeRepository>(relaxed = true) {
            every { getChargesByDateRange(any(), any()) } returns emptyFlow()
            coEvery { hasLegacyCharges() } returns false
            coEvery { getLifetimeStats() } returns LifetimeChargingStats(0.0, 0.0, 0.0, 0)
        }
        val bsDao = mockk<BatterySnapshotDao>(relaxed = true) {
            every { getAll() } returns MutableStateFlow(emptyList())
        }
        val settingsRepo = mockk<SettingsRepository>(relaxed = true) {
            coEvery { getCurrencySymbol() } returns "BYN"
            coEvery { getBatteryCapacity() } returns 72.9
        }
        val bsRepo = mockk<BatteryStateRepository>(relaxed = true) {
            coEvery { refresh() } returns BatteryState(
                socNow = null,
                sohPercent = null,
                lifetimeKm = null,
                lifetimeKwh = null,
                autoserviceAvailable = false,
            )
        }
        val costCalc = mockk<CostCalculator>(relaxed = true) {
            coEvery { schedule() } returns TariffSchedule(emptyList())
        }
        return ChargesViewModel(
            appContext = context,
            chargeRepository = chargeRepo,
            batterySnapshotDao = bsDao,
            settingsRepository = settingsRepo,
            batteryStateRepository = bsRepo,
            costCalculator = costCalc,
            computeDispatcher = testMainDispatcher,
        )
    }

    private fun benchTripTemperatureAndScatter() {
        val tempTrips5000 = List(5000) { i ->
            TripTemperatureStats.Trip(
                tempC = -15.0 + (i % 50),
                kwhPer100km = 14.0 + (i % 18) * 0.7,
                km = 6.0 + (i % 45),
            )
        }
        val allocTemp0 = BaselineMetrics.threadAllocatedBytes()
        val tTemp0 = System.nanoTime()
        val stats = TripTemperatureStats(tempTrips5000)
        val tempStatsMs = (System.nanoTime() - tTemp0) / 1_000_000.0
        val tempStatsAllocMb = (BaselineMetrics.threadAllocatedBytes() - allocTemp0) / (1024.0 * 1024.0)
        assertEquals(5000, stats.shown)

        val pointColors = stats.points.map { consumptionColor(it.kwhPer100km, 17.0, 22.0, DarkBydColors) }
        val bounds = ScatterPlotBounds(leftPad = 60f, topPad = 9f, plotWidth = 820f, plotHeight = 460f)
        val tDedup0 = System.nanoTime()
        val dedupedDots = deduplicateScatterDots(stats, pointColors, bounds)
        val dedupMs = (System.nanoTime() - tDedup0) / 1_000_000.0
        val reductionRatio = stats.points.size.toDouble() / dedupedDots.size.toDouble()
        assertTrue("Expected >= 5x drawCircle reduction, got ${dedupedDots.size}", reductionRatio >= 5.0)
        assertTrue("Expected <= 800 dots, got ${dedupedDots.size}", dedupedDots.size <= 800)

        BaselineMetrics.emit("B07_TEMPSTATS_AFTER", "tripTemperatureStats_5000_ms", BaselineMetrics.fmt2(tempStatsMs))
        BaselineMetrics.emit("B07_TEMPSTATS_AFTER", "tripTemperatureStats_5000_alloc_mb", BaselineMetrics.fmt2(tempStatsAllocMb))
        BaselineMetrics.emit("B07_TEMPSTATS_AFTER", "scatter_points_raw", stats.points.size)
        BaselineMetrics.emit("B07_TEMPSTATS_AFTER", "scatter_drawCircle_deduped", dedupedDots.size)
        BaselineMetrics.emit("B07_TEMPSTATS_AFTER", "scatter_dedup_reduction_x", BaselineMetrics.fmt2(reductionRatio))
        BaselineMetrics.emit("B07_TEMPSTATS_AFTER", "scatter_dedup_ms", BaselineMetrics.fmt2(dedupMs))
    }

    private fun benchWidgetPreferencesRemembered(scope: CoroutineScope) {
        val regCount = AtomicInteger(0)
        val unregCount = AtomicInteger(0)
        val backingPrefs = context.getSharedPreferences("b07_widget_bench_after", Context.MODE_PRIVATE)
        val countingPrefs = object : SharedPreferences by backingPrefs {
            override fun registerOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?,
            ) {
                regCount.incrementAndGet()
                backingPrefs.registerOnSharedPreferenceChangeListener(listener)
            }

            override fun unregisterOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?,
            ) {
                unregCount.incrementAndGet()
                backingPrefs.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
        val widgetPrefs = WidgetPreferences(countingPrefs)

        // Warmup coroutines/SharedPreferences before timing.
        val warmJob = scope.launch(Dispatchers.Unconfined) { widgetPrefs.enabledFlow().collect {} }
        widgetPrefs.setAlpha(0.5f)
        warmJob.cancel()
        regCount.set(0)
        unregCount.set(0)

        val tWid0 = System.nanoTime()
        val rememberedFlows = listOf(
            widgetPrefs.enabledFlow(),
            widgetPrefs.lookFlow(),
            widgetPrefs.scaleFlow(),
            widgetPrefs.fuelUnitFlow(),
            widgetPrefs.leftTapAppFlow(),
            widgetPrefs.buttonsEnabledFlow(),
            widgetPrefs.hideOnYoutubeFlow(),
            widgetPrefs.homeOnlyFlow(),
            widgetPrefs.hideInAppsFlow(),
            widgetPrefs.visibilityModeFlow(),
        )
        val jobs = rememberedFlows.map { f -> scope.launch(Dispatchers.Unconfined) { f.collect {} } }
        for (tick in 0 until 20) {
            widgetPrefs.setAlpha(0.35f + tick * 0.03f)
        }
        val regDuringDrag = regCount.get()
        val unregDuringDrag = unregCount.get()
        val widgetMs = (System.nanoTime() - tWid0) / 1_000_000.0
        jobs.forEach { it.cancel() }

        assertEquals(10, regDuringDrag)
        assertEquals(0, unregDuringDrag)

        BaselineMetrics.emit("B07_WIDGET_AFTER", "flows_per_tick", 10)
        BaselineMetrics.emit("B07_WIDGET_AFTER", "slider_ticks", 20)
        BaselineMetrics.emit("B07_WIDGET_AFTER", "registerListener_calls", regDuringDrag)
        BaselineMetrics.emit("B07_WIDGET_AFTER", "unregisterListener_calls", unregDuringDrag)
        BaselineMetrics.emit("B07_WIDGET_AFTER", "total_ms", BaselineMetrics.fmt2(widgetMs))
    }

    private fun benchAppLaunchPickerCache() {
        val pmCalls = AtomicInteger(0)
        val fakePm = mockk<PackageManager>()
        val resolved150 = List(150) { i ->
            val info = mockk<ResolveInfo>()
            info.activityInfo = ActivityInfo().apply { packageName = "com.example.app$i" }
            every { info.loadLabel(fakePm) } returns "App ${150 - i}"
            info
        }
        every { fakePm.queryIntentActivities(any(), any<Int>()) } answers {
            pmCalls.incrementAndGet()
            resolved150
        }
        val fakeCtx = mockk<Context> {
            every { packageManager } returns fakePm
            every { packageName } returns "com.bydmate.app"
        }

        val tMiss0 = System.nanoTime()
        val coldList = queryLaunchableApps(fakeCtx)
        val missMs = (System.nanoTime() - tMiss0) / 1_000_000.0
        assertEquals(150, coldList.size)
        assertEquals(1, pmCalls.get())

        val tHit0 = System.nanoTime()
        val warmList = queryLaunchableApps(fakeCtx)
        val hitMs = (System.nanoTime() - tHit0) / 1_000_000.0
        assertEquals(150, warmList.size)
        assertEquals(1, pmCalls.get())
        val cacheSpeedup = missMs / hitMs.coerceAtLeast(0.0001)
        assertTrue("Expected cache hit < 1 ms, got $hitMs ms", hitMs < 1.0)
        assertTrue("Expected cache hit >= 100x faster, got ${cacheSpeedup}x", cacheSpeedup >= 100.0)

        BaselineMetrics.emit("B07_APPPICKER_AFTER", "cold_miss_ms", BaselineMetrics.fmt3(missMs))
        BaselineMetrics.emit("B07_APPPICKER_AFTER", "cache_hit_ms", BaselineMetrics.fmt4(hitMs))
        BaselineMetrics.emit("B07_APPPICKER_AFTER", "cache_speedup_x", BaselineMetrics.fmt1(cacheSpeedup))
        BaselineMetrics.emit("B07_APPPICKER_AFTER", "pm_calls_on_reopen", pmCalls.get() - 1)
    }
}
