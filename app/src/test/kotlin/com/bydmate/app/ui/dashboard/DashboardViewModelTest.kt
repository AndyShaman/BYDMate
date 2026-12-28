package com.bydmate.app.ui.dashboard

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.autoservice.BatteryReading
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.car.ResolvedDashboardBg
import com.bydmate.app.data.vehicle.VehicleApi
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.BatterySnapshotDao
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.dao.TripCounterStats
import com.bydmate.app.data.local.dao.TripSummary
import com.bydmate.app.data.local.dao.TripTombstoneDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.BatterySnapshotEntity
import com.bydmate.app.data.local.entity.IdleDrainEntity
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripPointEntity
import com.bydmate.app.data.remote.DynamicMetric
import com.bydmate.app.data.remote.InsightData
import com.bydmate.app.data.remote.InsightsManager
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.BatteryHealthRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.domain.battery.BatteryStateRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.verify
import io.mockk.mockk
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DashboardViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // --- Fake SettingsDao ---

    private class FakeSettingsDao : SettingsDao {
        val map = mutableMapOf<String, String>()
        override suspend fun get(key: String): String? = map[key]
        override suspend fun getMany(keys: List<String>): List<SettingEntity> =
            keys.mapNotNull { k -> map[k]?.let { SettingEntity(k, it) } }
        override fun observe(key: String): Flow<String?> = flowOf(map[key])
        override suspend fun set(entity: SettingEntity) { map[entity.key] = entity.value ?: "" }
        override suspend fun setAll(settings: List<SettingEntity>) { settings.forEach { set(it) } }
    }

    // --- Stub DAOs ---

    private class StubTripDao : TripDao {
        override suspend fun insert(trip: TripEntity): Long = 0L
        override suspend fun update(trip: TripEntity) {}
        override suspend fun updateCost(id: Long, cost: Double?, fuelCost: Double?) = Unit
        override fun getAll(): Flow<List<TripEntity>> = flowOf(emptyList())
        override suspend fun getById(id: Long): TripEntity? = null
        override fun getByDateRange(from: Long, to: Long): Flow<List<TripEntity>> = flowOf(emptyList())
        override fun getRecent(limit: Int): Flow<List<TripEntity>> = flowOf(emptyList())
        override suspend fun getCount(): Int = 0
        override suspend fun getByBydId(bydId: Long): TripEntity? = null
        override suspend fun getTripsWithoutCost(): List<TripEntity> = emptyList()
        override suspend fun getEnergyDataTripsWithoutCounters(sinceTs: Long): List<TripEntity> = emptyList()
        override suspend fun getHybridTripsWithoutCost(): List<TripEntity> = emptyList()
        override suspend fun getPeriodSummary(from: Long, to: Long): TripSummary = TripSummary(0.0, 0.0)
        override suspend fun getLiveTrips(): List<TripEntity> = emptyList()
        override suspend fun getSameTripByTime(startTs: Long, windowMs: Long): TripEntity? = null
        override suspend fun getAllSnapshot(): List<TripEntity> = emptyList()
        override suspend fun getInRangeSnapshot(from: Long, to: Long): List<TripEntity> = emptyList()
        override suspend fun getLinkedTripsProjection(): List<com.bydmate.app.data.local.dao.LinkedTripRef> = emptyList()
        override suspend fun getLinkedTripStats(): com.bydmate.app.data.local.dao.LinkedTripStats =
            com.bydmate.app.data.local.dao.LinkedTripStats(null, null, null, 0)
        override suspend fun getEnergyDataTripsWithoutOdometer(since: Long, sinceStart: Long): List<TripEntity> = emptyList()
        override suspend fun getSocSpans(): List<com.bydmate.app.data.local.dao.TripSocSpan> = emptyList()
        override suspend fun unlinkBydId(id: Long, bydId: Long): Int = 0
        override suspend fun getWithEnergyInRange(from: Long, to: Long): List<com.bydmate.app.data.local.entity.TripEntity> = emptyList()
        override suspend fun deleteById(id: Long) {}
        override suspend fun deleteZeroKmTrips(): Int = 0
        override suspend fun fillOdometerIfEmpty(id: Long, startKm: Double?, endKm: Double?): Int = 0
        override suspend fun getRecentForEma(limit: Int): List<TripEntity> = emptyList()
        override suspend fun getRecentForEmaFiltered(minKm: Double, limit: Int): List<TripEntity> = emptyList()
        override fun observeCounterStats(from: Long, landedFrom: Long): Flow<TripCounterStats> = flowOf(TripCounterStats(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L))
        override suspend fun getLandedSessionTotals(sessionStart: Long): com.bydmate.app.data.local.dao.LandedSessionTotals =
            com.bydmate.app.data.local.dao.LandedSessionTotals(0.0, 0.0, 0L)
        override suspend fun getTripWindowsInRange(minTs: Long, maxTs: Long): List<com.bydmate.app.data.local.dao.TripWindow> = emptyList()
        override fun observeHasDrivingTripInRange(from: Long, to: Long, minKm: Double, maxKm: Double): Flow<Boolean> = flowOf(false)
    }

    private class StubTripPointDao : TripPointDao {
        override suspend fun insertAll(points: List<TripPointEntity>) {}
        override suspend fun getByTripId(tripId: Long): List<TripPointEntity> = emptyList()
        override suspend fun getCount(): Int = 0
        override suspend fun unattachedRange(): com.bydmate.app.data.local.dao.UnattachedPointRange? = null
        override suspend fun getUnattachedTimestamps(): List<Long> = emptyList()
        override suspend fun thinOldPoints(cutoff: Long, intervalMs: Long): Int = 0
        override suspend fun thinOldPointsInRange(fromTs: Long, cutoffTs: Long, intervalMs: Long): Int = 0
        override suspend fun attachToTrip(tripId: Long, from: Long, to: Long): Int = 0
        override suspend fun deleteByTripId(tripId: Long): Int = 0
    }

    private class StubIdleDrainDao : IdleDrainDao {
        override suspend fun insert(drain: IdleDrainEntity): Long = 0L
        override suspend fun update(drain: IdleDrainEntity) {}
        override suspend fun getCount(): Int = 0
        override suspend fun getAll(): List<IdleDrainEntity> = emptyList()
        override suspend fun deleteAll() {}
        override suspend fun getKwhSince(since: Long): Double = 0.0
        override suspend fun getHoursSince(since: Long): Double = 0.0
        override suspend fun getKwhBetween(from: Long, to: Long): Double = 0.0
        override suspend fun getSince(since: Long): List<IdleDrainEntity> = emptyList()
    }

    private class StubChargeDao : com.bydmate.app.data.local.dao.ChargeDao {
        override suspend fun insert(charge: com.bydmate.app.data.local.entity.ChargeEntity): Long = 0L
        override suspend fun update(charge: com.bydmate.app.data.local.entity.ChargeEntity) {}
        override suspend fun updateCost(id: Long, cost: Double?) = Unit
        override fun getAll(): Flow<List<com.bydmate.app.data.local.entity.ChargeEntity>> = flowOf(emptyList())
        override suspend fun getById(id: Long): com.bydmate.app.data.local.entity.ChargeEntity? = null
        override fun getByDateRange(from: Long, to: Long): Flow<List<com.bydmate.app.data.local.entity.ChargeEntity>> = flowOf(emptyList())
        override suspend fun getPeriodSummary(from: Long, to: Long): com.bydmate.app.data.local.dao.ChargeSummary =
            com.bydmate.app.data.local.dao.ChargeSummary(0, 0.0, 0.0)
        override suspend fun getAllAutoserviceCharges(): List<com.bydmate.app.data.local.entity.ChargeEntity> = emptyList()
        override suspend fun getAutoserviceLifetimeAggregate(): com.bydmate.app.data.local.dao.AutoserviceLifetimeAggregate =
            com.bydmate.app.data.local.dao.AutoserviceLifetimeAggregate(0.0, 0.0, 0)
        override suspend fun getSocSpans(): List<com.bydmate.app.data.local.dao.ChargeSocSpan> = emptyList()
        override suspend fun hasLegacyCharges(): Boolean = false
        override suspend fun deleteEmpty(): Int = 0
        override suspend fun getCompletedSince(since: Long): List<com.bydmate.app.data.local.entity.ChargeEntity> = emptyList()
        override suspend fun getInRangeAsc(from: Long, to: Long): List<com.bydmate.app.data.local.entity.ChargeEntity> = emptyList()
        override suspend fun getCompletedForPricing(until: Long): List<com.bydmate.app.data.local.entity.ChargeEntity> = emptyList()
        override suspend fun getWithMeterReading(): List<com.bydmate.app.data.local.entity.ChargeEntity> = emptyList()
        override suspend fun deletePhantomAutoserviceRows(): Int = 0
        override suspend fun delete(charge: com.bydmate.app.data.local.entity.ChargeEntity) {}
    }

    // Delegates to the fixed StubTripDao/StubChargeDao for everything except
    // getAll(), which returns the trips/charges the test wants #93's average-SOC
    // computation to see.
    private class StubTripDaoWithTrips(private val trips: List<TripEntity>) : TripDao by StubTripDao() {
        override fun getAll(): Flow<List<TripEntity>> = flowOf(trips)
        override suspend fun getSocSpans(): List<com.bydmate.app.data.local.dao.TripSocSpan> =
            trips.filter { it.socStart != null || it.socEnd != null }
                .map { com.bydmate.app.data.local.dao.TripSocSpan(it.startTs, it.endTs, it.socStart, it.socEnd) }
    }

    private class StubChargeDaoWithCharges(
        private val charges: List<com.bydmate.app.data.local.entity.ChargeEntity>
    ) : com.bydmate.app.data.local.dao.ChargeDao by StubChargeDao() {
        override fun getAll(): Flow<List<com.bydmate.app.data.local.entity.ChargeEntity>> = flowOf(charges)
        override suspend fun getSocSpans(): List<com.bydmate.app.data.local.dao.ChargeSocSpan> =
            charges.filter { it.socStart != null || it.socEnd != null }
                .map { com.bydmate.app.data.local.dao.ChargeSocSpan(it.startTs, it.endTs, it.socStart, it.socEnd, it.status) }
    }

    /** Overrides observeCounterStats to return a fixed stats value for counter tests. */
    private class StubTripDaoWithCounterStats(
        private val stats: TripCounterStats
    ) : TripDao by StubTripDao() {
        override fun observeCounterStats(from: Long, sessionStart: Long): Flow<TripCounterStats> = flowOf(stats)
    }

    /**
     * Returns empty stats when from > 1 (i.e. after any real reset timestamp),
     * and populated stats when from <= 1 (initial load with resetTs=0).
     * Used to verify that the counter recollects ~zero after a reset.
     */
    private class StubTripDaoForResetBehavior : TripDao by StubTripDao() {
        override fun observeCounterStats(from: Long, sessionStart: Long): Flow<TripCounterStats> = flowOf(
            if (from <= 1L)
                TripCounterStats(40.0, 9.5, 1.9, 8.0, 1.5, 2, 3_000L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L)
            else
                TripCounterStats(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L)
        )
    }

    /**
     * Recording stub: captures the sessionStart argument passed to observeCounterStats.
     * Used to verify that DashboardViewModel forwards the correct window boundary.
     */
    private class RecordingTripDao : TripDao by StubTripDao() {
        var capturedSessionStart: Long? = null
        override fun observeCounterStats(from: Long, sessionStart: Long): Flow<TripCounterStats> {
            capturedSessionStart = sessionStart
            return flowOf(TripCounterStats(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L))
        }
    }

    private class StubBatterySnapshotDao : BatterySnapshotDao {
        override fun getAll(): Flow<List<BatterySnapshotEntity>> = flowOf(emptyList())
        override suspend fun insert(snapshot: BatterySnapshotEntity): Long = 0L
        override suspend fun getLast(): BatterySnapshotEntity? = null
    }

    // --- Fake AutoserviceClient ---

    private class FakeAutoservice(
        private val battery: BatteryReading?,
        private val available: Boolean = true
    ) : VehicleApi {
        override suspend fun isAvailable(): Boolean = available
        override suspend fun readBatterySnapshot(): BatteryReading? = battery
        override suspend fun dispatch(commandString: String): Result<Unit> = Result.success(Unit)
    }

    // --- Factory ---

    @Suppress("LongParameterList") // test factory: every override is optional
    private fun buildViewModel(
        fakeAutoservice: VehicleApi,
        insightsManager: InsightsManager? = null,
        trips: List<TripEntity> = emptyList(),
        charges: List<com.bydmate.app.data.local.entity.ChargeEntity> = emptyList(),
        settingsRepositoryOverride: SettingsRepository? = null,
        tripDaoOverride: TripDao? = null,
        vehicleKind: com.bydmate.app.data.nativestack.VehicleKind = com.bydmate.app.data.nativestack.VehicleKind.EV,
        costCalculatorOverride: com.bydmate.app.domain.cost.CostCalculator? = null,
        dashboardBackgroundStoreOverride: DashboardBackgroundStore? = null,
    ): DashboardViewModel {
        val ctx: Context = ApplicationProvider.getApplicationContext()

        val settingsDao = FakeSettingsDao()
        val settingsRepo = settingsRepositoryOverride
            ?: SettingsRepository(settingsDao, mockk<LocalePreferences>(relaxed = true))

        val tripDao = tripDaoOverride ?: StubTripDaoWithTrips(trips)
        val tripPointDao = StubTripPointDao()
        val tripRepo = TripRepository(tripDao, tripPointDao, mockk<TripTombstoneDao>(relaxed = true), mockk<AppDatabase>(relaxed = true))

        val idleDrainDao = StubIdleDrainDao()
        val chargeDao = StubChargeDaoWithCharges(charges)

        val httpClient = OkHttpClient()
        val resolvedInsightsManager = insightsManager
            ?: InsightsManager(ctx, OpenRouterClient(httpClient), tripDao, idleDrainDao, chargeDao, settingsRepo)

        val batteryHealthRepo = BatteryHealthRepository(StubBatterySnapshotDao())
        val batteryStateRepo = BatteryStateRepository(fakeAutoservice, batteryHealthRepo, settingsRepo)

        return DashboardViewModel(
            appContext = ctx,
            tripRepository = tripRepo,
            settingsRepository = settingsRepo,
            idleDrainDao = idleDrainDao,
            insightsManager = resolvedInsightsManager,
            batteryStateRepository = batteryStateRepo,
            adbVerdictMonitor = adbVerdictMonitor,
            tripCounterResets = TripCounterResets(settingsRepo).also { lastTripCounterResets = it },
            vehicleKindMonitor = com.bydmate.app.data.nativestack.kindMonitor(vehicleKind),
            tariffPeriodDao = mockk<com.bydmate.app.data.local.dao.TariffPeriodDao> {
                io.mockk.coEvery { getAllAsc() } returns tariffPeriods
            },
            costCalculator = costCalculatorOverride
                ?: mockk(relaxed = true) { every { pricingVersion } returns MutableStateFlow(0L) },
            dashboardBackgroundStore = dashboardBackgroundStoreOverride ?: DashboardBackgroundStore(ctx),
        )
    }

    // Tariff periods handed to the next built VM.
    private var tariffPeriods: List<com.bydmate.app.data.local.entity.TariffPeriodEntity> = emptyList()

    // The shared reset owner handed to the last built VM, for resets from outside it.
    private var lastTripCounterResets: TripCounterResets? = null

    // The monitor's two flows, driven directly by the tests.
    private val adbVerdictFlow = MutableStateFlow<AdbVerdict?>(null)
    private val adbCheckingFlow = MutableStateFlow(false)
    private val adbVerdictMonitor: AdbVerdictMonitor = mockk(relaxed = true) {
        every { verdict } returns adbVerdictFlow
        every { checking } returns adbCheckingFlow
    }

    // --- Tests ---

    private val sampleReading = BatteryReading(
        sohPercent = 100f,
        socPercent = 91f,
        lifetimeKwh = 602f,
        lifetimeMileageKm = 2091f,
        voltage12v = 14f,
        readAtMs = 0L
    )

    @Test
    fun `adbVerdict and adbChecking mirror the monitor`() = runTest {
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(battery = null, available = false)
        )
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.uiState.value.adbVerdict)
        assertFalse(vm.uiState.value.adbChecking)

        adbVerdictFlow.value = AdbVerdict.NOT_ENABLED
        adbCheckingFlow.value = true
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(AdbVerdict.NOT_ENABLED, vm.uiState.value.adbVerdict)
        assertTrue(vm.uiState.value.adbChecking)

        adbVerdictFlow.value = null
        adbCheckingFlow.value = false
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.uiState.value.adbVerdict)
        assertFalse(vm.uiState.value.adbChecking)
    }

    @Test
    fun `recheckAdb and enableAdbRestore go through the monitor`() = runTest {
        val vm = buildViewModel(fakeAutoservice = FakeAutoservice(sampleReading, available = true))

        vm.recheckAdb()
        vm.enableAdbRestore()

        verify { adbVerdictMonitor.recheck("dashboard") }
        verify { adbVerdictMonitor.enableRestoreAndRecheck() }
    }

    // --- DM-i hybrid period sums (#184) ---

    private val fuelTrips = listOf(
        TripEntity(startTs = 1L, distanceKm = 64.0, kwhConsumed = 4.1, cost = 3.0,
            fuelLiters = 2.8, hevKm = 38.0, fuelCost = 2.0),
        TripEntity(startTs = 2L, distanceKm = 21.3, kwhConsumed = 3.2, cost = 1.0),
    )

    private fun daoWithPeriodTrips(trips: List<TripEntity>): TripDao = object : TripDao by StubTripDao() {
        override fun getByDateRange(from: Long, to: Long): Flow<List<TripEntity>> = flowOf(trips)
    }

    @Test
    fun `on a hybrid the period cards carry the fuel sums of the period trips`() = runTest {
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(battery = null, available = false),
            tripDaoOverride = daoWithPeriodTrips(fuelTrips),
            vehicleKind = com.bydmate.app.data.nativestack.VehicleKind.HYBRID,
        )
        testDispatcher.scheduler.advanceUntilIdle()

        val state = vm.uiState.value
        assertEquals(com.bydmate.app.data.nativestack.VehicleKind.HYBRID, state.vehicleKind)
        assertEquals(2.8, state.periodLiters!!, 1e-9)
        assertEquals("only the km of the trip with litres", 64.0, state.periodLitersKm!!, 1e-9)
        assertEquals(38.0, state.periodHevKm!!, 1e-9)
        assertEquals(2.0, state.periodFuelCost!!, 1e-9)
        // 3.0 − 2.0 from the fuel trip plus the plain 1.0 of the electric one.
        assertEquals(2.0, state.periodElecCost!!, 1e-9)
    }

    @Test
    fun `on a hybrid the litre price is the one of the period in force today`() = runTest {
        val now = System.currentTimeMillis()
        val day = 24 * 60 * 60_000L
        tariffPeriods = listOf(
            com.bydmate.app.data.local.entity.TariffPeriodEntity(
                startTs = 0L, homeRate = 0.2, dcRate = 0.7, fuelPricePerLiter = 2.0),
            com.bydmate.app.data.local.entity.TariffPeriodEntity(
                startTs = now - day, homeRate = 0.2, dcRate = 0.7, fuelPricePerLiter = 2.5),
            com.bydmate.app.data.local.entity.TariffPeriodEntity(
                startTs = now + 10 * day, homeRate = 0.2, dcRate = 0.7, fuelPricePerLiter = 3.0),
        )
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(battery = null, available = false),
            tripDaoOverride = daoWithPeriodTrips(fuelTrips),
            vehicleKind = com.bydmate.app.data.nativestack.VehicleKind.HYBRID,
        )
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(2.5, vm.uiState.value.fuelPricePerLiter!!, 0.0)
    }

    private fun liveDataFlow(): MutableStateFlow<com.bydmate.app.data.remote.DiParsData?> {
        @Suppress("UNCHECKED_CAST")
        return com.bydmate.app.service.TrackingService::class.java
            .getDeclaredField("_lastData")
            .apply { isAccessible = true }
            .get(null) as MutableStateFlow<com.bydmate.app.data.remote.DiParsData?>
    }

    @Test
    fun `hybrid live fields follow the newest snapshot, a missing reading included`() = runTest {
        val live = liveDataFlow()
        try {
            val vm = buildViewModel(
                fakeAutoservice = FakeAutoservice(battery = null, available = false),
                tripDaoOverride = daoWithPeriodTrips(fuelTrips),
                vehicleKind = com.bydmate.app.data.nativestack.VehicleKind.HYBRID,
            )
            live.value = com.bydmate.app.data.remote.diParsData(soc = 60).copy(
                fuelPercent = 64, fuelRangeKm = 512, evRangeKm = 46, engineRpm = 1450,
                mileageHevKm = 3120, mileageEvKm = 8400, fuelTotalL = 302.4,
            )
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(1450, vm.uiState.value.engineRpm)
            assertEquals(64, vm.uiState.value.fuelPercent)

            live.value = com.bydmate.app.data.remote.diParsData(soc = 60)
            testDispatcher.scheduler.advanceUntilIdle()

            val state = vm.uiState.value
            assertNull(state.fuelPercent)
            assertNull(state.fuelRangeKm)
            assertNull(state.evRangeKm)
            assertNull("an unread rpm is not the last one seen", state.engineRpm)
            assertNull(state.mileageHevKm)
            assertNull(state.mileageEvKm)
            assertNull(state.fuelTotalL)
            // The period sums come from the trips, not from the live snapshot.
            assertEquals(2.8, state.periodLiters!!, 1e-9)
            assertEquals(38.0, state.periodHevKm!!, 1e-9)
        } finally {
            live.value = null
        }
    }

    @Test
    fun `12v status is warning below 12 5 and critical below 12 0`() = runTest {
        val live = liveDataFlow()
        try {
            val vm = buildViewModel(fakeAutoservice = FakeAutoservice(battery = null, available = false))
            live.value = com.bydmate.app.data.remote.diParsData(soc = 60)
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals("no reading", "ok", vm.uiState.value.voltage12vStatus)

            for ((v, expected) in listOf(12.5 to "ok", 12.49 to "warning", 12.0 to "warning", 11.99 to "critical")) {
                live.value = com.bydmate.app.data.remote.diParsData(soc = 60, voltage12v = v)
                testDispatcher.scheduler.advanceUntilIdle()
                assertEquals("$v V", expected, vm.uiState.value.voltage12vStatus)
            }
        } finally {
            live.value = null
        }
    }

    @Test
    fun `an EV never reads fuel sums even when trips carry litres`() = runTest {
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(battery = null, available = false),
            tripDaoOverride = daoWithPeriodTrips(fuelTrips),
            vehicleKind = com.bydmate.app.data.nativestack.VehicleKind.EV,
        )
        testDispatcher.scheduler.advanceUntilIdle()

        val state = vm.uiState.value
        assertNull(state.periodLiters)
        assertNull(state.periodLitersKm)
        assertNull(state.periodHevKm)
        assertNull(state.periodFuelCost)
        assertNull(state.periodElecCost)
        assertNull(state.fuelPricePerLiter)
    }

    @Test
    fun `currentSoh is populated from autoservice snapshot`() = runTest {
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(sampleReading, available = true)
        )
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(100f, vm.uiState.value.currentSoh!!, 0.01f)
    }

    @Test
    fun setInsightPeriod_reloads_dynamics_for_month() = runTest {
        val mockInsightsManager = mockk<InsightsManager>(relaxed = true)
        coEvery { mockInsightsManager.getDisplayInsight(30) } returns InsightData(
            title = "Расход за месяц", summary = "Средний 18.0 кВт·ч/100 за месяц",
            dynamics = listOf(
                DynamicMetric(label = "Расход", current = "18.0", previous = null,
                    changePct = null, sentiment = "neutral", section = null, kind = "consumption")
            ),
            insights = emptyList(), tone = "good"
        )
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(sampleReading, available = true),
            insightsManager = mockInsightsManager
        )
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setInsightPeriod(30)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(30, vm.uiState.value.insightPeriodDays)
        assertEquals("Расход", vm.uiState.value.insightDynamics.single().label)
    }

    @Test
    fun `setInsightPeriod leaves state unchanged when getDisplayInsight throws`() = runTest {
        val mockInsightsManager = mockk<InsightsManager>(relaxed = true)
        coEvery { mockInsightsManager.getDisplayInsight(30) } throws RuntimeException("DAO failure")
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(sampleReading, available = true),
            insightsManager = mockInsightsManager
        )
        testDispatcher.scheduler.advanceUntilIdle()
        val before = vm.uiState.value

        vm.setInsightPeriod(30)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(before.insightPeriodDays, vm.uiState.value.insightPeriodDays)
        assertEquals(before.insightDynamics, vm.uiState.value.insightDynamics)
    }

    @Test
    fun `refresh after setInsightPeriod resets period back to 7`() = runTest {
        val mockInsightsManager = mockk<InsightsManager>(relaxed = true)
        coEvery { mockInsightsManager.getDisplayInsight(30) } returns InsightData(
            title = "Расход за месяц", summary = "Средний 18.0 кВт·ч/100 за месяц",
            dynamics = listOf(
                DynamicMetric(label = "Расход", current = "18.0", previous = null,
                    changePct = null, sentiment = "neutral", section = null, kind = "consumption")
            ),
            insights = emptyList(), tone = "good"
        )
        coEvery { mockInsightsManager.getDisplayInsight(7) } returns InsightData(
            title = "Title", summary = "Summary",
            dynamics = listOf(
                DynamicMetric(label = "Расход", current = "20.0", previous = null,
                    changePct = null, sentiment = "neutral", section = null, kind = "consumption")
            ),
            insights = emptyList(), tone = "good"
        )
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(sampleReading, available = true),
            insightsManager = mockInsightsManager
        )
        testDispatcher.scheduler.advanceUntilIdle()

        vm.setInsightPeriod(30)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(30, vm.uiState.value.insightPeriodDays)

        // loadInsight() (run by refresh()) always assigns the cached 7-day insight —
        // the period chip must snap back to 7 to match, no stale Месяц label over weekly data.
        vm.refresh()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(7, vm.uiState.value.insightPeriodDays)
    }

    @Test
    fun trip_counters_load_from_room_stats() = runTest {
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            tripDaoOverride = StubTripDaoWithCounterStats(
                TripCounterStats(40.0, 9.5, 1.9, 8.0, 1.5, 2, 3_000L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L)
            ),
        )
        testDispatcher.scheduler.advanceUntilIdle()
        val t1 = vm.uiState.value.trip1
        assertNotNull(t1)
        assertEquals(40.0, t1!!.km, 0.001)
        assertEquals(9.5, t1.kwh, 0.001)
        assertEquals(2, t1.tripCount)
    }

    /**
     * After resetTripCounter the DAO is re-queried with the new resetTs (≫ 1).
     * StubTripDaoForResetBehavior returns empty stats for any from > 1, so trip1.km
     * must drop to ~0 after the reset completes.
     *
     * Closes Minor-b from the audit: verifies the recollect actually lands.
     */
    @Test
    fun reset_recollects_and_shows_zero_when_no_trips_after_anchor() = runTest {
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            tripDaoOverride = StubTripDaoForResetBehavior(),
        )
        testDispatcher.scheduler.advanceUntilIdle()
        // Initial state: resetTs=0 → DAO returns 40km.
        assertEquals(40.0, vm.uiState.value.trip1!!.km, 0.001)

        vm.resetTripCounter(1)
        testDispatcher.scheduler.advanceUntilIdle()

        // After reset: resetTs = System.currentTimeMillis() >> 1 → DAO returns 0.
        assertEquals(0.0, vm.uiState.value.trip1!!.km, 0.001)
    }

    /** Auto-reset after charging (#235) runs in the service through the shared
     *  TripCounterResets; the dashboard counter must follow it without its own reset call. */
    @Test
    fun `reset on shared TripCounterResets from outside the VM reaches trip1`() = runTest {
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            tripDaoOverride = StubTripDaoForResetBehavior(),
        )
        val resets = lastTripCounterResets!!
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(40.0, vm.uiState.value.trip1!!.km, 0.001)

        resets.reset(1)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(0.0, vm.uiState.value.trip1!!.km, 0.001)
        assertTrue(vm.uiState.value.trip1!!.resetTs > 1L)
        // TRIP 2 untouched.
        assertEquals(40.0, vm.uiState.value.trip2!!.km, 0.001)
    }

    private fun trackingFlow(name: String): MutableStateFlow<Any?> {
        @Suppress("UNCHECKED_CAST")
        return com.bydmate.app.service.TrackingService::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(null) as MutableStateFlow<Any?>
    }

    private val zeroStats = TripCounterStats(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L)

    @Test
    fun `the live trip rate follows the session start, re-read when a new session begins`() = runTest {
        val session = trackingFlow("_sessionStartedAt")
        val kwh = trackingFlow("_tripKwhConsumed")
        val km = trackingFlow("_tripDistanceKm")
        val calc = mockk<com.bydmate.app.domain.cost.CostCalculator> {
            coEvery { tripRateAt(any()) } returns 0.9
            coEvery { tripRateAt(1000L) } returns 0.5
            coEvery { tripRateAt(5000L) } returns 0.7
            every { pricingVersion } returns MutableStateFlow(0L)
        }
        try {
            session.value = 1000L
            kwh.value = 10.0
            km.value = 50.0
            val vm = buildViewModel(
                fakeAutoservice = FakeAutoservice(null, available = false),
                tripDaoOverride = StubTripDaoWithCounterStats(zeroStats),
                costCalculatorOverride = calc,
            )
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(5.0, vm.uiState.value.trip1!!.cost, 1e-9)

            session.value = 5000L
            testDispatcher.scheduler.advanceUntilIdle()

            coVerify { calc.tripRateAt(5000L) }
            assertEquals(7.0, vm.uiState.value.trip1!!.cost, 1e-9)
        } finally {
            session.value = null
            kwh.value = null
            km.value = null
        }
    }

    @Test
    fun `the live trip rate is re-read when a re-pricing finishes mid-session`() = runTest {
        val session = trackingFlow("_sessionStartedAt")
        val kwh = trackingFlow("_tripKwhConsumed")
        val km = trackingFlow("_tripDistanceKm")
        val version = MutableStateFlow(0L)
        var rate = 1.0
        val calc = mockk<com.bydmate.app.domain.cost.CostCalculator> {
            coEvery { tripRateAt(any()) } returns 0.9
            coEvery { tripRateAt(1000L) } answers { rate }
            every { pricingVersion } returns version
        }
        try {
            session.value = 1000L
            kwh.value = 10.0
            km.value = 50.0
            val vm = buildViewModel(
                fakeAutoservice = FakeAutoservice(null, available = false),
                tripDaoOverride = StubTripDaoWithCounterStats(zeroStats),
                costCalculatorOverride = calc,
            )
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(10.0, vm.uiState.value.trip1!!.cost, 1e-9)

            rate = 2.0
            version.value = 1L
            testDispatcher.scheduler.advanceUntilIdle()

            assertEquals(20.0, vm.uiState.value.trip1!!.cost, 1e-9)
        } finally {
            session.value = null
            kwh.value = null
            km.value = null
        }
    }

    @Test
    fun `with no session the live trip rate is the one at now`() = runTest {
        val calc = mockk<com.bydmate.app.domain.cost.CostCalculator> {
            coEvery { tripRateAt(any()) } returns 0.9
            every { pricingVersion } returns MutableStateFlow(0L)
        }
        val before = System.currentTimeMillis()
        buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            tripDaoOverride = StubTripDaoWithCounterStats(zeroStats),
            costCalculatorOverride = calc,
        )
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify { calc.tripRateAt(match { it >= before }) }
    }

    @Test
    fun toggle_trip_expanded_is_mutually_exclusive() = runTest {
        val vm = buildViewModel(fakeAutoservice = FakeAutoservice(null, available = false))
        testDispatcher.scheduler.advanceUntilIdle()
        vm.toggleTripExpanded(1)
        assertTrue(vm.uiState.value.trip1Expanded)
        vm.toggleTripExpanded(2)
        assertTrue(vm.uiState.value.trip2Expanded)
        assertFalse(vm.uiState.value.trip1Expanded)
    }

    /**
     * Recording-stub test: when the VM starts with no active session
     * (TrackingService.sessionStartedAt = null), the DAO must be called
     * with sessionStart = Long.MAX_VALUE so all landed-session buckets return zero.
     * Window integrity is guaranteed by liveWholeSession; its initial value (true)
     * is immaterial here since live km/kWh are zero anyway (no active session).
     */
    @Test
    fun `DAO receives sessionStart MAX_VALUE when no active session`() = runTest {
        val recordingDao = RecordingTripDao()
        buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            tripDaoOverride = recordingDao,
        )
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(Long.MAX_VALUE, recordingDao.capturedSessionStart)
    }

    /**
     * Codex round-5 Major-1: reset with no active session (sessionStartedAt=null in companion).
     * continuous = liveWholeSession.value && sessionStartedAt != null = false (no session).
     * DashboardViewModel must write excludeStraddling=true, corrKm=0, corrKwh=0.
     */
    @Test
    fun `reset with no active session sets excludeStraddling true and zero corrections`() = runTest {
        val fakeDao = FakeSettingsDao()
        val settingsRepo = SettingsRepository(fakeDao, mockk<LocalePreferences>(relaxed = true))
        val before = System.currentTimeMillis()

        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            settingsRepositoryOverride = settingsRepo,
        )
        testDispatcher.scheduler.advanceUntilIdle()

        // TrackingService.sessionStartedAt is null in tests (no running service).
        // continuous = false -> excludeStraddling = true, corrections = 0.
        vm.resetTripCounter(1)
        testDispatcher.scheduler.advanceUntilIdle()

        val loaded = settingsRepo.getTripResetState(1)
        assertTrue("resetTs must be >= before", loaded.resetTs >= before)
        assertTrue("excludeStraddling must be true when no active session", loaded.excludeStraddling)
        assertEquals(0.0, loaded.corrKm, 0.0001)
        assertEquals(0.0, loaded.corrKwh, 0.0001)
    }

    @Test
    fun `dashboardBg reflects detected AutoType and manual preset changes live`() = runTest {
        val bgStore = DashboardBackgroundStore(ApplicationProvider.getApplicationContext())
        bgStore.setAutoMode()
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            dashboardBackgroundStoreOverride = bgStore,
        )
        testDispatcher.scheduler.advanceUntilIdle()

        bgStore.onAutoTypeDetected(260)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_3), vm.uiState.value.dashboardBg)

        bgStore.onAutoTypeDetected(153)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_5), vm.uiState.value.dashboardBg)

        bgStore.setManualPreset(CarPresetId.SEAL)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(ResolvedDashboardBg.Preset(CarPresetId.SEAL), vm.uiState.value.dashboardBg)

        bgStore.setAutoMode()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_5), vm.uiState.value.dashboardBg)
    }

    @Test
    fun `dashboardBg switches to None when user selects no background`() = runTest {
        val bgStore = DashboardBackgroundStore(ApplicationProvider.getApplicationContext())
        bgStore.onAutoTypeDetected(260)
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            dashboardBackgroundStoreOverride = bgStore,
        )
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_3), vm.uiState.value.dashboardBg)

        bgStore.setNoneMode()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(ResolvedDashboardBg.None, vm.uiState.value.dashboardBg)
    }

    @Test
    fun `resetTripCounter 2 resets only trip2 and leaves trip1 intact`() = runTest {
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            tripDaoOverride = StubTripDaoForResetBehavior(),
        )
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(40.0, vm.uiState.value.trip1!!.km, 0.001)
        assertEquals(40.0, vm.uiState.value.trip2!!.km, 0.001)

        vm.resetTripCounter(2)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(40.0, vm.uiState.value.trip1!!.km, 0.001)
        assertEquals(0.0, vm.uiState.value.trip2!!.km, 0.001)
    }

    @Test
    fun `setScreenVisible false pauses TRIP 1 and TRIP 2 counter collectors until dashboard returns`() = runTest {
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            tripDaoOverride = StubTripDaoForResetBehavior(),
        )
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(40.0, vm.uiState.value.trip2!!.km, 0.001)

        // Dashboard goes to background (ON_STOP): TRIP counter updates must pause.
        vm.setScreenVisible(false)
        testDispatcher.scheduler.advanceUntilIdle()
        vm.resetTripCounter(2)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(
            "TRIP 2 must not re-collect while dashboard is hidden",
            40.0,
            vm.uiState.value.trip2!!.km,
            0.001,
        )

        // Returning to foreground (ON_START) resumes collection with the latest reset state.
        vm.setScreenVisible(true)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(0.0, vm.uiState.value.trip2!!.km, 0.001)
    }

    @Test
    fun `DashboardScreen wires TRIP 1 and TRIP 2 long-press to immediate reset without confirmation`() {
        val screenFile = listOf(
            File("src/main/kotlin/com/bydmate/app/ui/dashboard/DashboardScreen.kt"),
            File("app/src/main/kotlin/com/bydmate/app/ui/dashboard/DashboardScreen.kt"),
        ).firstOrNull { it.isFile } ?: error("DashboardScreen.kt not found from ${System.getProperty("user.dir")}")
        val src = screenFile.readText()

        val trip1Call = Regex(
            """TripCounterButton\s*\(\s*stringResource\s*\(\s*R\.string\.dashboard_trip1_label\s*\)[\s\S]*?onLongClick\s*=\s*\{([^}]*)\}"""
        ).find(src) ?: error("TripCounterButton for TRIP 1 not found")
        val trip2Call = Regex(
            """TripCounterButton\s*\(\s*stringResource\s*\(\s*R\.string\.dashboard_trip2_label\s*\)[\s\S]*?onLongClick\s*=\s*\{([^}]*)\}"""
        ).find(src) ?: error("TripCounterButton for TRIP 2 not found")

        assertFalse(trip1Call.value.drop(1).contains("TripCounterButton"))
        assertFalse(trip2Call.value.drop(1).contains("TripCounterButton"))

        val trip1LongClick = trip1Call.groupValues[1].trim()
        val trip2LongClick = trip2Call.groupValues[1].trim()
        assertTrue(
            "TRIP 1 long-press must call resetTripCounter(1), got: $trip1LongClick",
            trip1LongClick.contains("viewModel.resetTripCounter(1)"),
        )
        assertFalse(
            "TRIP 1 long-press must not ask for confirmation, got: $trip1LongClick",
            trip1LongClick.contains("confirmResetTrip"),
        )
        assertTrue(
            "TRIP 2 long-press must call resetTripCounter(2), got: $trip2LongClick",
            trip2LongClick.contains("viewModel.resetTripCounter(2)"),
        )
        assertFalse(
            "TRIP 2 long-press must not ask for confirmation, got: $trip2LongClick",
            trip2LongClick.contains("confirmResetTrip"),
        )

        val dialog1Reset = Regex(
            """trip1Expanded[\s\S]*?TripCounterDialog\([\s\S]*?onResetClick\s*=\s*\{([^}]*)\}"""
        ).find(src)?.groupValues?.get(1) ?: error("TripCounterDialog for TRIP 1 not found")
        val dialog2Reset = Regex(
            """trip2Expanded[\s\S]*?TripCounterDialog\([\s\S]*?onResetClick\s*=\s*\{([^}]*)\}"""
        ).find(src)?.groupValues?.get(1) ?: error("TripCounterDialog for TRIP 2 not found")
        assertTrue(dialog1Reset.contains("confirmResetTrip = 1"))
        assertTrue(dialog2Reset.contains("confirmResetTrip = 2"))
    }
}
