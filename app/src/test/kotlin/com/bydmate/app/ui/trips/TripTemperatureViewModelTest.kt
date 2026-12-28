package com.bydmate.app.ui.trips

import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.repository.TripRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class TripTemperatureViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun trip(start: Int?, end: Int?) =
        TripEntity(startTs = 0L, exteriorTemp = start, exteriorTempEnd = end)

    @Test
    fun `both ends known are averaged`() {
        assertEquals(-5.0, TripTemperatureViewModel.tripTemperature(trip(-7, -3))!!, 1e-9)
    }

    @Test
    fun `one known end is used on its own`() {
        assertEquals(-7.0, TripTemperatureViewModel.tripTemperature(trip(-7, null))!!, 1e-9)
        assertEquals(-3.0, TripTemperatureViewModel.tripTemperature(trip(null, -3))!!, 1e-9)
    }

    /** Trips recorded before the app collected temperature stay out of the chart. */
    @Test
    fun `a trip without any temperature drops out`() {
        assertNull(TripTemperatureViewModel.tripTemperature(trip(null, null)))
    }

    @Test
    fun `load computes TripTemperatureStats on injected computeDispatcher`() = runTest {
        val dispatches = AtomicInteger(0)
        val computeDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatches.incrementAndGet()
                testDispatcher.dispatch(context, block)
            }
        }
        val trips = List(10) { i ->
            TripEntity(
                id = i + 1L,
                startTs = i * 3_600_000L,
                distanceKm = 12.0,
                kwhPer100km = 16.0 + i * 0.5,
                exteriorTemp = -5 + i * 3,
                exteriorTempEnd = -5 + i * 3,
            )
        }
        val repo = mockk<TripRepository> {
            every { getAllTrips() } returns flowOf(trips)
        }

        val vm = TripTemperatureViewModel(repo, computeDispatcher = computeDispatcher)
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue("Expected stats computation to dispatch onto computeDispatcher", dispatches.get() >= 1)
        assertFalse(vm.uiState.value.loading)
        assertEquals(10, vm.uiState.value.stats.shown)
    }
}
