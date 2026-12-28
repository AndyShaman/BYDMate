package com.bydmate.app.ui.trips

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripPointEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.util.Gcj02Converter
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en")
class TripsViewModelSelectTripTest {

    private val mainDispatcher = StandardTestDispatcher()
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun makeTrip(id: Long) = TripEntity(
        id = id,
        startTs = 1_000_000L,
        endTs = 1_600_000L,
        distanceKm = 12.0,
        kwhConsumed = 2.0,
    )

    private fun makePoints(tripId: Long, baseLat: Double = 31.23, baseLon: Double = 121.47, maxSpeed: Double = 72.0): List<TripPointEntity> =
        List(10) { i ->
            TripPointEntity(
                id = tripId * 100 + i,
                tripId = tripId,
                timestamp = 1_000_000L + i * 10_000L,
                lat = baseLat + i * 0.001,
                lon = baseLon + i * 0.001,
                speedKmh = if (i == 5) maxSpeed else 40.0,
                batteryPowerW = 12_000.0,
                batteryEnergyWh = i * 33.0,
                energyRun = 1L,
            )
        }

    @Test
    fun `selectTrip computes ScrubData, geoPoints, movingTimeMs, and maxSpeed off-main on computeDispatcher`() = runTest(mainDispatcher) {
        val pendingCompute = mutableListOf<Runnable>()
        var pauseSelectCompute = false
        val pausingCompute = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (pauseSelectCompute) pendingCompute += block
                else mainDispatcher.dispatch(context, block)
            }
        }
        val trip = makeTrip(1L)
        val points = makePoints(1L, maxSpeed = 88.5)
        val vm = TripsViewModel(
            appContext = ctx,
            tripRepository = mockk { every { getTripsByDateRange(any(), any()) } returns flowOf(listOf(trip)) },
            tripPointDao = mockk { coEvery { getByTripId(1L) } returns points },
            settingsRepository = mockk {
                coEvery { getCurrencySymbol() } returns "BYN"
                coEvery { getMapTileSource() } returns "osm"
            },
            vehicleKindMonitor = mockk { every { kind } returns MutableStateFlow(VehicleKind.EV) },
            computeDispatcher = pausingCompute,
        )
        advanceUntilIdle()

        pauseSelectCompute = true
        vm.selectTrip(trip)
        advanceUntilIdle()

        // Must be queued on computeDispatcher, NOT computed synchronously on Main
        assertEquals(trip, vm.uiState.value.selectedTrip)
        assertNull("Prepared detail must stay null until computeDispatcher runs", vm.uiState.value.selectedTripDetail)
        assertEquals(1, pendingCompute.size)

        pendingCompute.removeAt(0).run()
        advanceUntilIdle()

        val detail = vm.uiState.value.selectedTripDetail
        assertNotNull(detail)
        assertEquals(1L, detail!!.tripId)
        assertEquals("osm", detail.tileSource)
        assertNotNull(detail.scrubData)
        assertEquals(points.size, detail.geoPoints.size)
        assertEquals(points[0].lat, detail.geoPoints[0].latitude, 1e-9)
        assertEquals(90_000L, detail.movingTimeMs)
        assertEquals(88.5, detail.maxSpeedKmh, 1e-6)
    }

    @Test
    fun `selectTrip cancels stale in-flight trip selection and never overwrites newer selection`() = runTest(mainDispatcher) {
        val pendingCompute = mutableListOf<Runnable>()
        var pauseCompute = false
        val pausingCompute = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (pauseCompute) pendingCompute += block
                else mainDispatcher.dispatch(context, block)
            }
        }
        val tripA = makeTrip(1L)
        val tripB = makeTrip(2L)
        val pointsA = makePoints(1L, maxSpeed = 55.0)
        val pointsB = makePoints(2L, maxSpeed = 111.0)
        val vm = TripsViewModel(
            appContext = ctx,
            tripRepository = mockk { every { getTripsByDateRange(any(), any()) } returns flowOf(listOf(tripA, tripB)) },
            tripPointDao = mockk {
                coEvery { getByTripId(1L) } returns pointsA
                coEvery { getByTripId(2L) } returns pointsB
            },
            settingsRepository = mockk {
                coEvery { getCurrencySymbol() } returns "BYN"
                coEvery { getMapTileSource() } returns "osm"
            },
            vehicleKindMonitor = mockk { every { kind } returns MutableStateFlow(VehicleKind.EV) },
            computeDispatcher = pausingCompute,
        )
        advanceUntilIdle()

        pauseCompute = true
        vm.selectTrip(tripA)
        advanceUntilIdle()
        assertEquals(1, pendingCompute.size)

        // User switches to tripB before tripA's off-main work finishes
        pauseCompute = false
        vm.selectTrip(tripB)
        advanceUntilIdle()
        assertEquals(2L, vm.uiState.value.selectedTripDetail?.tripId)
        assertEquals(111.0, vm.uiState.value.selectedTripDetail!!.maxSpeedKmh, 1e-6)

        // Running tripA's queued runnable must not overwrite tripB
        pendingCompute.removeAt(0).run()
        advanceUntilIdle()
        assertEquals(2L, vm.uiState.value.selectedTrip?.id)
        assertEquals(2L, vm.uiState.value.selectedTripDetail?.tripId)
        assertEquals(111.0, vm.uiState.value.selectedTripDetail!!.maxSpeedKmh, 1e-6)
    }

    @Test
    fun `clearSelectedTrip cancels in-flight preparation and clears state`() = runTest(mainDispatcher) {
        val pendingCompute = mutableListOf<Runnable>()
        var pauseCompute = false
        val pausingCompute = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (pauseCompute) pendingCompute += block
                else mainDispatcher.dispatch(context, block)
            }
        }
        val trip = makeTrip(1L)
        val vm = TripsViewModel(
            appContext = ctx,
            tripRepository = mockk { every { getTripsByDateRange(any(), any()) } returns flowOf(listOf(trip)) },
            tripPointDao = mockk { coEvery { getByTripId(1L) } returns makePoints(1L) },
            settingsRepository = mockk {
                coEvery { getCurrencySymbol() } returns "BYN"
                coEvery { getMapTileSource() } returns "osm"
            },
            vehicleKindMonitor = mockk { every { kind } returns MutableStateFlow(VehicleKind.EV) },
            computeDispatcher = pausingCompute,
        )
        advanceUntilIdle()

        pauseCompute = true
        vm.selectTrip(trip)
        advanceUntilIdle()
        assertEquals(1, pendingCompute.size)

        vm.clearSelectedTrip()
        pendingCompute.removeAt(0).run()
        advanceUntilIdle()

        assertNull(vm.uiState.value.selectedTrip)
        assertTrue(vm.uiState.value.selectedTripPoints.isEmpty())
        assertNull(vm.uiState.value.selectedTripDetail)
    }

    @Test
    fun `updateMapTileSource converts geoPoints to GCJ-02 off-main while reusing ScrubData`() = runTest(mainDispatcher) {
        val trip = makeTrip(1L)
        val points = makePoints(1L, baseLat = 31.2304, baseLon = 121.4737) // Shanghai (inside China -> GCJ-02 shifts)
        val vm = TripsViewModel(
            appContext = ctx,
            tripRepository = mockk { every { getTripsByDateRange(any(), any()) } returns flowOf(listOf(trip)) },
            tripPointDao = mockk { coEvery { getByTripId(1L) } returns points },
            settingsRepository = mockk {
                coEvery { getCurrencySymbol() } returns "BYN"
                coEvery { getMapTileSource() } returns "osm"
            },
            vehicleKindMonitor = mockk { every { kind } returns MutableStateFlow(VehicleKind.EV) },
            computeDispatcher = mainDispatcher,
        )
        advanceUntilIdle()

        vm.selectTrip(trip)
        advanceUntilIdle()
        val osmDetail = vm.uiState.value.selectedTripDetail!!
        assertEquals("osm", osmDetail.tileSource)
        assertEquals(points[0].lat, osmDetail.geoPoints[0].latitude, 1e-9)

        vm.updateMapTileSource("amap")
        advanceUntilIdle()
        val amapDetail = vm.uiState.value.selectedTripDetail!!
        assertEquals("amap", amapDetail.tileSource)
        assertSame("Switching tileSource must reuse precomputed ScrubData", osmDetail.scrubData, amapDetail.scrubData)
        val (expectedLat, expectedLon) = Gcj02Converter.wgs84ToGcj02(points[0].lat, points[0].lon)
        assertEquals(expectedLat, amapDetail.geoPoints[0].latitude, 1e-9)
        assertEquals(expectedLon, amapDetail.geoPoints[0].longitude, 1e-9)
        assertNotEquals(points[0].lat, amapDetail.geoPoints[0].latitude, 1e-5)
    }
}
