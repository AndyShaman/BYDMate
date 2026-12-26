package com.bydmate.app.ui.trips

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class TripsConsumptionAggregationTest {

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

    private fun localTimestamp(year: Int, month: Int, day: Int, hour: Int): Long =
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

    @Test
    fun `null kwh trip keeps totalKm honest but does not dilute period, month, day, or chart avgConsumption`() = runTest(testDispatcher) {
        val trips = listOf(
            TripEntity(
                id = 1L,
                startTs = localTimestamp(2026, Calendar.DECEMBER, 5, 10),
                distanceKm = 100.0,
                kwhConsumed = 25.0,
            ),
            TripEntity(
                id = 2L,
                startTs = localTimestamp(2026, Calendar.DECEMBER, 5, 12),
                distanceKm = 10.0,
                kwhConsumed = null,
            ),
        )
        val vm = buildViewModel(trips)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(ChartMetric.PER_100, state.chartMetric)
        assertEquals(110.0, state.totalKm, 0.001)
        assertEquals(25.0, state.totalKwh, 0.001)
        assertEquals(25.0, state.avgConsumption, 0.001)
        assertEquals(25.0, state.months.first().avgConsumption, 0.001)
        assertEquals(25.0, state.months.first().days.first().avgConsumption, 0.001)
        assertEquals(25.0, state.chartBars.first().value, 0.001)
    }

    @Test
    fun `STOPS_ONLY filter includes confirmed zero-km trips and excludes null-distance trips`() = runTest(testDispatcher) {
        val trips = listOf(
            TripEntity(
                id = 1L,
                startTs = localTimestamp(2026, Calendar.DECEMBER, 5, 10),
                distanceKm = 0.0,
                kwhConsumed = 1.5,
            ),
            TripEntity(
                id = 2L,
                startTs = localTimestamp(2026, Calendar.DECEMBER, 5, 11),
                distanceKm = null,
                kwhConsumed = 2.0,
            ),
            TripEntity(
                id = 3L,
                startTs = localTimestamp(2026, Calendar.DECEMBER, 5, 12),
                distanceKm = 15.0,
                kwhConsumed = 3.0,
            ),
        )
        val vm = buildViewModel(trips)
        advanceUntilIdle()

        vm.setFilter(TripFilter.STOPS_ONLY)
        advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(1, state.trips.size)
        assertEquals(0.0, state.trips.first().distanceKm!!, 0.001)
    }
}
