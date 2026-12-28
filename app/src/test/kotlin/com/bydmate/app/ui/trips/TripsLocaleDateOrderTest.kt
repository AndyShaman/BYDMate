package com.bydmate.app.ui.trips

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Calendar

/**
 * Failing (RED) unit tests for PR #518 Codex Round 1 review findings Y9 & Y10:
 * - Y9: live in-place language switch reformats day row dates and chart bar labels.
 * - Y10: `expandedDays` uses a locale-independent ISO day key (`DayGroup.key`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class TripsLocaleDateOrderTest {

    private val testDispatcher = StandardTestDispatcher()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun localTimestamp(year: Int, month: Int, day: Int, hour: Int = 10): Long =
        Calendar.getInstance().apply {
            set(year, month, day, hour, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun buildViewModel(trips: List<TripEntity>): TripsViewModel {
        val tripRepository = mockk<TripRepository> {
            every { getTripsByDateRange(any(), any()) } returns flowOf(trips)
        }
        val tripPointDao = mockk<TripPointDao>(relaxed = true)
        val settingsRepository = mockk<SettingsRepository> {
            coEvery { getCurrencySymbol() } returns "BYN"
            coEvery { getMapTileSource() } returns SettingsRepository.DEFAULT_MAP_TILE_SOURCE
        }
        val vehicleKindMonitor = mockk<VehicleKindMonitor> {
            every { kind } returns MutableStateFlow(VehicleKind.EV)
        }
        return TripsViewModel(
            ctx,
            tripRepository,
            tripPointDao,
            settingsRepository,
            vehicleKindMonitor,
            testDispatcher,
        )
    }

    private fun twoDateTrips(): List<TripEntity> = listOf(
        TripEntity(
            id = 1L,
            startTs = localTimestamp(2026, Calendar.DECEMBER, 5, 10),
            distanceKm = 15.0,
            kwhConsumed = 3.0,
            cost = 1.5,
        ),
        TripEntity(
            id = 2L,
            startTs = localTimestamp(2026, Calendar.MAY, 12, 10),
            distanceKm = 10.0,
            kwhConsumed = 2.0,
            cost = 1.0,
        ),
    )

    private fun tripsScreenSource(): String {
        val relative = "ui/trips/TripsScreen.kt"
        val candidates = listOf(
            File("src/main/kotlin/com/bydmate/app/$relative"),
            File("app/src/main/kotlin/com/bydmate/app/$relative"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relative from ${File("").absolutePath}")
        return file.readText()
    }

    @Test
    fun `Y9 in-place language switch reformats day row dates and chart bar labels without reload`() = runTest(testDispatcher) {
        LocalePreferences(ctx).setLanguage("zh")
        val vm = buildViewModel(twoDateTrips())
        advanceUntilIdle()

        val zhState = vm.uiState.value
        assertEquals("12.05", zhState.months.first { it.yearMonth == "2026-12" }.days.single().date)
        assertEquals("05.12", zhState.months.first { it.yearMonth == "2026-05" }.days.single().date)
        assertEquals(listOf("05.12", "12.05"), zhState.chartBars.map { it.label })

        // Switch language in-place: NO setPeriod, NO DB re-emission.
        LocalePreferences(ctx).setLanguage("en")
        advanceUntilIdle()

        val enState = vm.uiState.value
        assertEquals(
            "Dec 5 day date must reformat to 05.12 after switching to en",
            "05.12",
            enState.months.first { it.yearMonth == "2026-12" }.days.single().date,
        )
        assertEquals(
            "May 12 day date must reformat to 12.05 after switching to en",
            "12.05",
            enState.months.first { it.yearMonth == "2026-05" }.days.single().date,
        )
        assertEquals(
            "Chart bar labels must reformat in chronological order after switching to en",
            listOf("12.05", "05.12"),
            enState.chartBars.map { it.label },
        )
    }

    @Test
    fun `Y10 expandedDays uses locale-independent ISO day key across language switch`() = runTest(testDispatcher) {
        LocalePreferences(ctx).setLanguage("zh")
        val vm = buildViewModel(twoDateTrips())
        advanceUntilIdle()

        val zhState = vm.uiState.value
        assertEquals("12.05", zhState.months.first { it.yearMonth == "2026-12" }.days.single().date)
        assertEquals("05.12", zhState.months.first { it.yearMonth == "2026-05" }.days.single().date)
        assertEquals(listOf("05.12", "12.05"), zhState.chartBars.map { it.label })

        assertTrue(
            "DayGroup must declare a locale-independent key field",
            DayGroup::class.java.declaredFields.any { it.name == "key" },
        )
        assertEquals(
            "expandedDays must hold ISO day key rather than formatted date",
            setOf("2026-12-05"),
            zhState.expandedDays,
        )

        LocalePreferences(ctx).setLanguage("en")
        advanceUntilIdle()

        assertEquals(setOf("2026-12-05"), vm.uiState.value.expandedDays)
    }

    @Test
    fun `Y10 TripsScreen keys expandedDays by day key rather than formatted day date`() {
        val source = tripsScreenSource()

        assertFalse(
            "TripsScreen.kt must not check day.date in state.expandedDays",
            source.contains("day.date in state.expandedDays"),
        )
        assertFalse(
            "TripsScreen.kt must not call toggleDay(day.date)",
            source.contains("toggleDay(day.date)"),
        )
        assertTrue(
            "TripsScreen.kt must check day.key in state.expandedDays",
            source.contains("day.key in state.expandedDays"),
        )
        assertTrue(
            "TripsScreen.kt must call toggleDay(day.key)",
            source.contains("toggleDay(day.key)"),
        )
    }

    @Test
    fun `switching chartMetric while loadTrips computes never leaves stale metric bars`() = runTest(testDispatcher) {
        LocalePreferences(ctx).setLanguage("en")
        val pendingTasks = mutableListOf<Runnable>()
        var holdFirstDispatch = true
        val pausingCompute = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (holdFirstDispatch) {
                    holdFirstDispatch = false
                    pendingTasks += block
                } else {
                    testDispatcher.dispatch(context, block)
                }
            }
        }
        val tripRepository = mockk<TripRepository> {
            every { getTripsByDateRange(any(), any()) } returns flowOf(twoDateTrips())
        }
        val vm = TripsViewModel(
            appContext = ctx,
            tripRepository = tripRepository,
            tripPointDao = mockk(relaxed = true),
            settingsRepository = mockk {
                coEvery { getCurrencySymbol() } returns "BYN"
                coEvery { getMapTileSource() } returns SettingsRepository.DEFAULT_MAP_TILE_SOURCE
            },
            vehicleKindMonitor = mockk { every { kind } returns MutableStateFlow(VehicleKind.EV) },
            computeDispatcher = pausingCompute,
        )
        // Let loadTrips start and pause inside its background compute (for initial PER_100 metric).
        advanceUntilIdle()
        assertEquals("loadTrips compute should be paused mid-flight", 1, pendingTasks.size)

        // User switches metric to COST while loadTrips is still computing PER_100 bars.
        vm.setChartMetric(ChartMetric.COST)
        advanceUntilIdle()

        // Now let the earlier loadTrips computation finish.
        pendingTasks.removeAt(0).run()
        advanceUntilIdle()

        assertEquals(ChartMetric.COST, vm.uiState.value.chartMetric)
        assertEquals(
            "bars must reflect COST (1.0, 1.5), not stale PER_100 (20.0, 20.0)",
            listOf(1.0, 1.5),
            vm.uiState.value.chartBars.map { it.value },
        )
    }

    @Test
    fun `switching chartMetric hides old bars until the new metric is computed`() = runTest(testDispatcher) {
        LocalePreferences(ctx).setLanguage("en")
        val pendingTasks = mutableListOf<Runnable>()
        var pauseNextDispatch = false
        val pausingCompute = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (pauseNextDispatch) {
                    pauseNextDispatch = false
                    pendingTasks += block
                } else {
                    testDispatcher.dispatch(context, block)
                }
            }
        }
        val vm = TripsViewModel(
            appContext = ctx,
            tripRepository = mockk<TripRepository> {
                every { getTripsByDateRange(any(), any()) } returns flowOf(twoDateTrips())
            },
            tripPointDao = mockk(relaxed = true),
            settingsRepository = mockk {
                coEvery { getCurrencySymbol() } returns "BYN"
                coEvery { getMapTileSource() } returns SettingsRepository.DEFAULT_MAP_TILE_SOURCE
            },
            vehicleKindMonitor = mockk { every { kind } returns MutableStateFlow(VehicleKind.EV) },
            computeDispatcher = pausingCompute,
        )
        advanceUntilIdle()
        assertEquals(ChartMetric.PER_100, vm.uiState.value.chartBarsMetric)
        assertEquals(listOf(20.0, 20.0), vm.uiState.value.chartBars.map { it.value })

        pauseNextDispatch = true
        vm.setChartMetric(ChartMetric.COST)
        advanceUntilIdle()

        assertEquals(ChartMetric.COST, vm.uiState.value.chartMetric)
        assertEquals(null, vm.uiState.value.chartBarsMetric)
        assertTrue("old metric bars must not remain visible", vm.uiState.value.chartBars.isNotEmpty())
        val (staleBars, staleSelected) = visibleChartBars(vm.uiState.value.copy(selectedBarIndex = 0))
        assertTrue("UI projection must hide stale metric bars", staleBars.isEmpty())
        assertEquals(null, staleSelected)

        pendingTasks.removeAt(0).run()
        advanceUntilIdle()
        assertEquals(ChartMetric.COST, vm.uiState.value.chartBarsMetric)
        assertEquals(listOf(1.0, 1.5), vm.uiState.value.chartBars.map { it.value })
        val (freshBars, freshSelected) = visibleChartBars(vm.uiState.value.copy(selectedBarIndex = 1))
        assertEquals(listOf(1.0, 1.5), freshBars.map { it.value })
        assertEquals(1, freshSelected)
    }

    @Test
    fun `switching chartMetric does not cancel in-flight locale refresh so list and chart stay in the same language`() = runTest(testDispatcher) {
        LocalePreferences(ctx).setLanguage("zh")
        val vm = buildViewModel(twoDateTrips())
        advanceUntilIdle()
        assertEquals("12.05", vm.uiState.value.months.first { it.yearMonth == "2026-12" }.days.single().date)

        // Trigger locale change (schedules localeJob + rebuildChart), then immediately switch chart metric.
        LocalePreferences(ctx).setLanguage("en")
        vm.setChartMetric(ChartMetric.COST)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(ChartMetric.COST, state.chartMetric)
        assertEquals("05.12", state.months.first { it.yearMonth == "2026-12" }.days.single().date)
        assertEquals(listOf("12.05", "05.12"), state.chartBars.map { it.label })
        assertEquals(listOf(1.0, 1.5), state.chartBars.map { it.value })
    }

    @Test
    fun `switching period then metric before Room emits hides stale bars until fresh trips arrive`() = runTest(testDispatcher) {
        LocalePreferences(ctx).setLanguage("en")
        val todayFlow = MutableSharedFlow<List<TripEntity>>(replay = 0)
        var callCount = 0
        val tripRepository = mockk<TripRepository> {
            every { getTripsByDateRange(any(), any()) } answers {
                if (callCount++ == 0) flowOf(twoDateTrips()) else todayFlow
            }
        }
        val vm = TripsViewModel(
            appContext = ctx,
            tripRepository = tripRepository,
            tripPointDao = mockk(relaxed = true),
            settingsRepository = mockk {
                coEvery { getCurrencySymbol() } returns "BYN"
                coEvery { getMapTileSource() } returns SettingsRepository.DEFAULT_MAP_TILE_SOURCE
            },
            vehicleKindMonitor = mockk { every { kind } returns MutableStateFlow(VehicleKind.EV) },
            computeDispatcher = testDispatcher,
        )
        advanceUntilIdle()
        assertEquals(ChartMetric.PER_100, vm.uiState.value.chartBarsMetric)

        // Switch period while TODAY Room query has not emitted yet: stale MONTH bars must be hidden immediately.
        vm.setPeriod(TripPeriod.TODAY)
        assertEquals(null, vm.uiState.value.chartBarsMetric)
        assertTrue(visibleChartBars(vm.uiState.value).first.isEmpty())

        // Switching metric before TODAY emits must NOT rebuild bars from the previous MONTH trips.
        vm.setChartMetric(ChartMetric.COST)
        advanceUntilIdle()
        assertEquals(ChartMetric.COST, vm.uiState.value.chartMetric)
        assertEquals(null, vm.uiState.value.chartBarsMetric)
        assertTrue("stale MONTH bars must stay hidden until TODAY loads", visibleChartBars(vm.uiState.value).first.isEmpty())

        todayFlow.emit(
            listOf(
                TripEntity(
                    id = 10L,
                    startTs = localTimestamp(2026, Calendar.DECEMBER, 28, 12),
                    distanceKm = 20.0,
                    kwhConsumed = 4.5,
                    cost = 9.0,
                ),
            ),
        )
        advanceUntilIdle()
        assertEquals(ChartMetric.COST, vm.uiState.value.chartBarsMetric)
        assertEquals(listOf(9.0), visibleChartBars(vm.uiState.value).first.map { it.value })
    }

    @Test
    fun `switching filter then metric before Room emits hides stale bars until filtered trips arrive`() = runTest(testDispatcher) {
        LocalePreferences(ctx).setLanguage("en")
        val stopsFlow = MutableSharedFlow<List<TripEntity>>(replay = 0)
        var callCount = 0
        val tripRepository = mockk<TripRepository> {
            every { getTripsByDateRange(any(), any()) } answers {
                if (callCount++ == 0) flowOf(twoDateTrips()) else stopsFlow
            }
        }
        val vm = TripsViewModel(
            appContext = ctx,
            tripRepository = tripRepository,
            tripPointDao = mockk(relaxed = true),
            settingsRepository = mockk {
                coEvery { getCurrencySymbol() } returns "BYN"
                coEvery { getMapTileSource() } returns SettingsRepository.DEFAULT_MAP_TILE_SOURCE
            },
            vehicleKindMonitor = mockk { every { kind } returns MutableStateFlow(VehicleKind.EV) },
            computeDispatcher = testDispatcher,
        )
        advanceUntilIdle()

        vm.setFilter(TripFilter.STOPS_ONLY)
        assertEquals(null, vm.uiState.value.chartBarsMetric)
        vm.setChartMetric(ChartMetric.KWH)
        advanceUntilIdle()
        assertEquals(null, vm.uiState.value.chartBarsMetric)
        assertTrue(visibleChartBars(vm.uiState.value).first.isEmpty())

        val driveTrip = TripEntity(
            id = 10L,
            startTs = localTimestamp(2026, Calendar.DECEMBER, 28, 12),
            distanceKm = 20.0,
            kwhConsumed = 4.5,
            cost = 9.0,
        )
        val stopTrip = TripEntity(
            id = 11L,
            startTs = localTimestamp(2026, Calendar.DECEMBER, 28, 14),
            distanceKm = 0.0,
            kwhConsumed = 1.2,
            cost = 0.5,
        )
        stopsFlow.emit(listOf(driveTrip, stopTrip))
        advanceUntilIdle()
        assertEquals(ChartMetric.KWH, vm.uiState.value.chartBarsMetric)
        assertEquals(listOf(1.2), visibleChartBars(vm.uiState.value).first.map { it.value })
    }
}
