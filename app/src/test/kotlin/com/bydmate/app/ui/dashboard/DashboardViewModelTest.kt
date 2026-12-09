package com.bydmate.app.ui.dashboard

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.autoservice.BatteryReading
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
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.repository.BatteryHealthRepository
import com.bydmate.app.data.repository.CurrentDriveUsage
import com.bydmate.app.data.repository.HybridUsageRepository
import com.bydmate.app.data.repository.HybridUsageSnapshot
import com.bydmate.app.data.repository.RangeSetupRepository
import com.bydmate.app.data.repository.RangeSetupValues
import com.bydmate.app.data.repository.RealRangeRatesStore
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.UsageLiveBridge
import com.bydmate.app.domain.usage.LastKnownPart
import com.bydmate.app.domain.usage.LastKnownRange
import com.bydmate.app.domain.usage.RateBasis
import com.bydmate.app.domain.usage.RealRange
import com.bydmate.app.domain.usage.RealRangeEstimates
import com.bydmate.app.domain.usage.RealRangeEvidence
import com.bydmate.app.domain.usage.RealRangePart
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.RealRangeStatus
import com.bydmate.app.domain.usage.initial
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.trips.TripCounterUi
import com.bydmate.app.data.usage.UsageMetric
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.usage.MetricCoverage
import com.bydmate.app.domain.usage.UsageScopeResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
import io.mockk.spyk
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
        override fun getAll(): Flow<List<SettingEntity>> = flowOf(emptyList())
    }

    // --- Stub DAOs ---

    private class StubTripDao : TripDao {
        override suspend fun countOtherTripsWithUsageIdentity(driveId: String, legId: String, tripId: Long): Int = 0
        override suspend fun attachUsageCoverage(id: Long, driveId: String, legId: String, fuelKm: Double?, fuelMs: Long?, electricKm: Double?, electricMs: Long?, flags: Long?): Int = 0
        override suspend fun insert(trip: TripEntity): Long = 0L
        override suspend fun update(trip: TripEntity) {}
        override suspend fun setFuelCoverageIfCountersMatch(id: Long, fuelStart: Double?, fuelEnd: Double?, coveredMs: Long) = 0
        override suspend fun attachCountersIfUnchanged(id: Long, startTs: Long, endTs: Long, distanceKm: Double?, liters: Double?, hevKm: Double?, fuelStart: Double?, fuelEnd: Double?, hevStart: Double?, hevEnd: Double?) = 0
        override suspend fun updatePricesIfUnchanged(id: Long, startTs: Long, kwh: Double?, liters: Double?, oldCost: Double?, oldFuelCost: Double?, cost: Double?, fuelCost: Double?) = 0
        override fun getAll(): Flow<List<TripEntity>> = flowOf(emptyList())
        override suspend fun getById(id: Long): TripEntity? = null
        override fun getByDateRange(from: Long, to: Long): Flow<List<TripEntity>> = flowOf(emptyList())
        override suspend fun getTodaySummary(dayStart: Long, dayEnd: Long): TripSummary = TripSummary(0.0, 0.0)
        override fun getLastTrip(): Flow<TripEntity?> = flowOf(null)
        override fun getRecent(limit: Int): Flow<List<TripEntity>> = flowOf(emptyList())
        override suspend fun getCount(): Int = 0
        override suspend fun getByBydId(bydId: Long): TripEntity? = null
        override suspend fun getTripsWithoutSoc(): List<TripEntity> = emptyList()
        override suspend fun getTripsWithoutCost(): List<TripEntity> = emptyList()
        override suspend fun getEnergyDataTripsWithoutCounters(sinceTs: Long): List<TripEntity> = emptyList()
        override suspend fun getHybridTripsWithoutCost(): List<TripEntity> = emptyList()
        override suspend fun getPeriodSummary(from: Long, to: Long): TripSummary = TripSummary(0.0, 0.0)
        override suspend fun getLiveTrips(): List<TripEntity> = emptyList()
        override suspend fun getByStartTsRange(minTs: Long, maxTs: Long): TripEntity? = null
        override suspend fun getAllSnapshot(): List<TripEntity> = emptyList()
        override suspend fun getWithEnergyInRange(from: Long, to: Long): List<com.bydmate.app.data.local.entity.TripEntity> = emptyList()
        override suspend fun deleteById(id: Long) {}
        override suspend fun deleteZeroKmTrips(): Int = 0
        override suspend fun fillOdometerIfEmpty(id: Long, startKm: Double?, endKm: Double?): Int = 0
        override suspend fun getTripsForCapacityEstimate(minSocDelta: Int, limit: Int): List<TripEntity> = emptyList()
        override suspend fun getRecentSummary(maxTrips: Int): TripSummary = TripSummary(0.0, 0.0)
        override suspend fun getRecentForEma(limit: Int): List<TripEntity> = emptyList()
        override suspend fun getForEmaSince(fromTs: Long): List<TripEntity> = emptyList()
        override suspend fun getRecentForEmaFiltered(minKm: Double, limit: Int): List<TripEntity> = emptyList()
        override fun observeCounterStats(from: Long, landedFrom: Long): Flow<TripCounterStats> = flowOf(TripCounterStats(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L))
    }

    private class StubTripPointDao : TripPointDao {
        override suspend fun insertAll(points: List<TripPointEntity>) {}
        override suspend fun getByTripId(tripId: Long): List<TripPointEntity> = emptyList()
        override suspend fun getByTripIds(tripIds: List<Long>): List<TripPointEntity> = emptyList()
        override suspend fun getCount(): Int = 0
        override suspend fun getAll(): List<TripPointEntity> = emptyList()
        override suspend fun thinOldPoints(cutoff: Long, intervalMs: Long): Int = 0
        override suspend fun getByTimeRange(from: Long, to: Long): List<TripPointEntity> = emptyList()
        override suspend fun attachToTrip(tripId: Long, from: Long, to: Long): Int = 0
        override suspend fun insert(point: TripPointEntity): Long = 0L
        override suspend fun deleteByTripId(tripId: Long): Int = 0
    }

    private class StubIdleDrainDao : IdleDrainDao {
        override suspend fun insert(drain: IdleDrainEntity): Long = 0L
        override suspend fun update(drain: IdleDrainEntity) {}
        override fun getByDateRange(from: Long, to: Long): Flow<List<IdleDrainEntity>> = flowOf(emptyList())
        override suspend fun getTodayDrainKwh(dayStart: Long, dayEnd: Long): Double = 0.0
        override suspend fun getCount(): Int = 0
        override suspend fun getAll(): List<IdleDrainEntity> = emptyList()
        override suspend fun getTotalKwh(): Double = 0.0
        override suspend fun deleteAll() {}
        override suspend fun getTodayDrainHours(dayStart: Long, dayEnd: Long): Double = 0.0
        override suspend fun getKwhSince(since: Long): Double = 0.0
        override suspend fun getHoursSince(since: Long): Double = 0.0
        override suspend fun getKwhBetween(from: Long, to: Long): Double = 0.0
        override suspend fun getSince(since: Long): List<IdleDrainEntity> = emptyList()
    }

    private class StubChargeDao : com.bydmate.app.data.local.dao.ChargeDao {
        override suspend fun insert(charge: com.bydmate.app.data.local.entity.ChargeEntity): Long = 0L
        override suspend fun update(charge: com.bydmate.app.data.local.entity.ChargeEntity) {}
        override fun getAll(): Flow<List<com.bydmate.app.data.local.entity.ChargeEntity>> = flowOf(emptyList())
        override suspend fun getById(id: Long): com.bydmate.app.data.local.entity.ChargeEntity? = null
        override fun getByDateRange(from: Long, to: Long): Flow<List<com.bydmate.app.data.local.entity.ChargeEntity>> = flowOf(emptyList())
        override suspend fun getPeriodSummary(from: Long, to: Long): com.bydmate.app.data.local.dao.ChargeSummary =
            com.bydmate.app.data.local.dao.ChargeSummary(0, 0.0, 0.0)
        override fun getLastCharge(): Flow<com.bydmate.app.data.local.entity.ChargeEntity?> = flowOf(null)
        override suspend fun getLastSuspendedCharge(): com.bydmate.app.data.local.entity.ChargeEntity? = null
        override suspend fun getStaleSessions(cutoffTs: Long): List<com.bydmate.app.data.local.entity.ChargeEntity> = emptyList()
        override suspend fun getLastChargeSync(): com.bydmate.app.data.local.entity.ChargeEntity? = null
        override suspend fun getRecentChargesWithBatteryData(): List<com.bydmate.app.data.local.entity.ChargeEntity> = emptyList()
        override suspend fun getMaxLifetimeKwhAtFinish(): Double? = null
        override suspend fun getAllAutoserviceCharges(): List<com.bydmate.app.data.local.entity.ChargeEntity> = emptyList()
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
    }

    private class StubChargeDaoWithCharges(
        private val charges: List<com.bydmate.app.data.local.entity.ChargeEntity>
    ) : com.bydmate.app.data.local.dao.ChargeDao by StubChargeDao() {
        override fun getAll(): Flow<List<com.bydmate.app.data.local.entity.ChargeEntity>> = flowOf(charges)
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
        override fun getRecent(limit: Int): Flow<List<BatterySnapshotEntity>> = flowOf(emptyList())
        override suspend fun insert(snapshot: BatterySnapshotEntity): Long = 0L
        override suspend fun getLast(): BatterySnapshotEntity? = null
        override suspend fun getCount(): Int = 0
    }

    // --- Fake AutoserviceClient ---

    private class FakeAutoservice(
        private val battery: BatteryReading?,
        private val available: Boolean = true
    ) : VehicleApi {
        override suspend fun isAvailable(): Boolean = available
        override suspend fun readBatterySnapshot(): BatteryReading? = battery
        override suspend fun readSnapshot(): com.bydmate.app.data.remote.DiParsData? = null
        override suspend fun readSoc(): Float? = null
        override suspend fun readSpeed(): Float? = null
        override suspend fun readMileageKm(): Float? = null
        override suspend fun readPowerKw(): Int? = null
        override suspend fun readAcStatus(): Int? = null
        override suspend fun readAcTemp(): Int? = null
        override suspend fun readInsideTemp(): Int? = null
        override suspend fun readExteriorTemp(): Int? = null
        override suspend fun readFanLevel(): Int? = null
        override suspend fun readWindowDriver(): Int? = null
        override suspend fun readWindowPassenger(): Int? = null
        override suspend fun readWindowRearLeft(): Int? = null
        override suspend fun readWindowRearRight(): Int? = null
        override suspend fun dispatch(commandString: String): Result<Unit> = Result.success(Unit)
        override suspend fun writeAcOn(): Result<Unit> = Result.success(Unit)
        override suspend fun writeAcOff(): Result<Unit> = Result.success(Unit)
        override suspend fun writeSetDriverTemp(celsius: Int): Result<Unit> = Result.success(Unit)
        override suspend fun writeWindowDriver(percent: Int): Result<Unit> = Result.success(Unit)
        override suspend fun writeWindowPassenger(percent: Int): Result<Unit> = Result.success(Unit)
        override suspend fun writeWindowRearLeft(percent: Int): Result<Unit> = Result.success(Unit)
        override suspend fun writeWindowRearRight(percent: Int): Result<Unit> = Result.success(Unit)
        override suspend fun writeLockDoors(): Result<Unit> = Result.success(Unit)
        override suspend fun writeUnlockDoors(): Result<Unit> = Result.success(Unit)
        override suspend fun writeSunroof(mode: com.bydmate.app.data.vehicle.SunroofMode): Result<Unit> = Result.success(Unit)
        override suspend fun writeSunshade(open: Boolean): Result<Unit> = Result.success(Unit)
    }

    // --- Factory ---

    @Suppress("LongParameterList") // test factory: every override is optional
    private fun buildViewModel(
        fakeAutoservice: VehicleApi,
        trips: List<TripEntity> = emptyList(),
        charges: List<com.bydmate.app.data.local.entity.ChargeEntity> = emptyList(),
        settingsRepositoryOverride: SettingsRepository? = null,
        tripDaoOverride: TripDao? = null,
        vehicleKind: VehicleKind = VehicleKind.EV,
        hybridUsage: HybridUsageRepository = hybridUsageFixture(),
        bridge: UsageLiveBridge = UsageLiveBridge(),
        ratesStore: RealRangeRatesStore = mockk { coEvery { get() } returns null },
        rangeSetup: RangeSetupRepository = defaultRangeSetup(),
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

        val batteryHealthRepo = BatteryHealthRepository(StubBatterySnapshotDao())
        val batteryStateRepo = BatteryStateRepository(fakeAutoservice, batteryHealthRepo)

        return DashboardViewModel(
            appContext = ctx,
            tripRepository = tripRepo,
            settingsRepository = settingsRepo,
            idleDrainDao = idleDrainDao,
            batteryStateRepository = batteryStateRepo,
            adbVerdictMonitor = adbVerdictMonitor,
            tripCounterResets = TripCounterResets(settingsRepo).also { lastTripCounterResets = it },
            vehicleKindMonitor = com.bydmate.app.data.nativestack.kindMonitor(vehicleKind),
            hybridUsageRepository = hybridUsage,
            usageLiveBridge = bridge,
            ratesStore = ratesStore,
            rangeSetup = rangeSetup,
            tariffPeriodDao = mockk<com.bydmate.app.data.local.dao.TariffPeriodDao> {
                io.mockk.coEvery { getAllAsc() } returns tariffPeriods
            },
        )
    }

    private fun defaultRangeSetup(prompt: Boolean = false, done: Boolean = true): RangeSetupRepository = mockk(relaxed = true) {
        every { observePromptNeeded() } returns flowOf(prompt)
        every { observeSetupDone() } returns flowOf(done)
        coEvery { currentValues() } returns RangeSetupValues(30, 83.0, 80.0, 800.0)
    }

    private fun sampleRates(lastKnownAtMs: Long?): RealRangeRates =
        RealRangeRates.initial("p1", RealRangeEstimates(80.0, 800.0), 30, 83.0, 3, 1L).copy(
            lastKnown = lastKnownAtMs?.let {
                LastKnownRange(LastKnownPart(40.0, 35.0, 45.0, false), LastKnownPart(500.0, 450.0, 550.0, false), it)
            },
        )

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

    private fun petrolSnapshot(metrics: Map<UsageMetric, MetricCoverage> = emptyMap()): HybridUsageSnapshot =
        HybridUsageSnapshot(UsageScopeResult(metrics, emptyList(), emptyMap(), emptyMap(), emptySet()), null)

    private fun hybridUsageFixture(): HybridUsageRepository = mockk {
        every { observe(any(), any()) } returns flowOf(petrolSnapshot())
        every { observeTripCounter(any()) } answers {
            TripCounterUi(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0L, firstArg<com.bydmate.app.data.trips.TripResetState>().resetTs)
                .let { flowOf(it) }
        }
    }

    @Test
    fun `hybrid period follows the selected calendar scope and active drive can expire independently`() = runTest {
        val partial = petrolSnapshot(mapOf(UsageMetric.FUEL to MetricCoverage(
            3.0, 40.0, 30_000L, hasUnknown = true, distanceMatchedAmount = 2.0)))
        val zero = petrolSnapshot(mapOf(UsageMetric.FUEL to MetricCoverage(0.0, 25.0, 20_000L, hasUnknown = false)))
        val current = CurrentDriveUsage(
            "drive", 1L, 2L, 2L, null, partial.recorded, null, null, mockk(),
        )
        val history = MutableStateFlow(partial.copy(currentDrive = current))
        val week = MutableStateFlow(partial)
        val month = MutableStateFlow(zero)
        val usage = hybridUsageFixture().apply {
            val today = System.currentTimeMillis()
            val weekFrom = com.bydmate.app.util.CalendarPeriods.startOfWeek(today)
            val monthFrom = com.bydmate.app.util.CalendarPeriods.startOfMonth(today)
            every { observe(Long.MIN_VALUE, Long.MAX_VALUE) } returns history
            every { observe(weekFrom, match { it > today && it - weekFrom <= 8 * 86_400_000L }) } returns week
            every { observe(monthFrom, match { it - monthFrom >= 27 * 86_400_000L }) } returns month
        }
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(battery = null, available = false),
            tripDaoOverride = daoWithPeriodTrips(fuelTrips),
            vehicleKind = VehicleKind.HYBRID,
            hybridUsage = usage,
        )
        testDispatcher.scheduler.advanceUntilIdle()

        val initial = vm.uiState.value
        assertEquals(VehicleKind.HYBRID, initial.vehicleKind)
        assertEquals(3.0, initial.periodPetrol!!.litres, 0.0)
        assertEquals(5.0, initial.periodPetrol.litresPer100Km!!, 0.0)
        assertTrue(initial.periodPetrol.litresPartial)
        assertTrue(initial.periodPetrol.ratePartial)
        assertEquals(initial.periodPetrol, initial.currentPetrol)
        assertEquals(2.0, initial.periodElecCost!!, 1e-9)

        vm.setPeriod(DashboardPeriod.MONTH)
        assertNull(vm.uiState.value.periodPetrol)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(0.0, vm.uiState.value.periodPetrol!!.litres, 0.0)
        month.value = partial
        history.value = partial.copy(currentDrive = current.copy(cut = null))
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.uiState.value.currentPetrol)
        assertEquals(3.0, vm.uiState.value.periodPetrol!!.litres, 0.0)
        assertEquals(3.0, vm.uiState.value.recordedPetrol!!.litres, 0.0)
    }

    @Test
    fun `hybrid reset changes only its own factual petrol scope and keeps the battery counter`() = runTest {
        val usage = hybridUsageFixture().apply {
            every { observeTripCounter(any()) } answers {
                val reset = firstArg<com.bydmate.app.data.trips.TripResetState>()
                val litres = if (reset.resetTs == 0L) 3.0 else 0.0
                flowOf(TripCounterUi(200.0, 30.0, 30.0, 0.0, 0.0, 1, 1000L, reset.resetTs,
                    usageMetrics = mapOf(UsageMetric.FUEL to MetricCoverage(litres, 40.0, 1000L, false)),
                    fuelCost = litres * 2))
            }
        }
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(battery = null, available = false),
            vehicleKind = VehicleKind.HYBRID,
            hybridUsage = usage,
        )
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(3.0, vm.uiState.value.trip1!!.fuelLitres!!, 0.0)
        assertEquals(3.0, vm.uiState.value.trip2!!.fuelLitres!!, 0.0)
        val before = vm.uiState.value.trip1!!
        lastTripCounterResets!!.reset(1, 20_000L)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(0.0, vm.uiState.value.trip1!!.fuelLitres!!, 0.0)
        assertEquals(0.0, vm.uiState.value.trip1!!.fuelCost!!, 0.0)
        assertEquals(3.0, vm.uiState.value.trip2!!.fuelLitres!!, 0.0)
        assertEquals(before.kwh, vm.uiState.value.trip1!!.kwh, 0.0)
        assertEquals(0.0, before.kwh, 0.0)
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
            assertNull(state.currentPetrol)
            assertNull(state.periodPetrol)
        } finally {
            live.value = null
        }
    }

    @Test
    fun `an EV never reads fuel sums even when trips carry litres`() = runTest {
        val usage = hybridUsageFixture()
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(battery = null, available = false),
            tripDaoOverride = daoWithPeriodTrips(fuelTrips),
            vehicleKind = VehicleKind.EV,
            hybridUsage = usage,
        )
        testDispatcher.scheduler.advanceUntilIdle()

        val state = vm.uiState.value
        assertNull(state.currentPetrol)
        assertNull(state.periodPetrol)
        assertNull(state.recordedPetrol)
        verify(exactly = 0) { usage.observe(any(), any()) }
        verify(exactly = 0) { usage.observeTripCounter(any()) }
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
    fun `hybrid state takes real range from the bridge`() = runTest {
        val bridge = UsageLiveBridge()
        val vm = buildViewModel(FakeAutoservice(null, false), vehicleKind = VehicleKind.HYBRID, bridge = bridge)
        testDispatcher.scheduler.advanceUntilIdle()
        val part = RealRangePart(30.0, 25.0, 35.0, false, RealRangeEvidence.LEARNED, 200.0, RateBasis.BAND, 70)
        val range = RealRange(RealRangeStatus.LIVE, part, part, 60.0, 50.0, 70.0, null, null, null)
        val run = bridge.newServiceRun().also { it.start() }
        run.publishRange(range)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(range, vm.uiState.value.realRange)
        assertEquals(30, vm.uiState.value.rangeEngineStartPercent)
        assertEquals(83.0, vm.uiState.value.rangeTankLitres!!, 0.0)
    }

    @Test
    fun `with no service run a hybrid shows the persisted last known range`() = runTest {
        val rates = sampleRates(lastKnownAtMs = 5_000L)
        val vm = buildViewModel(
            FakeAutoservice(null, false), vehicleKind = VehicleKind.HYBRID,
            ratesStore = mockk { coEvery { get() } returns rates },
        )
        testDispatcher.scheduler.advanceUntilIdle()

        val range = vm.uiState.value.realRange!!
        assertEquals(RealRangeStatus.LAST_KNOWN, range.status)
        assertEquals(40.0, range.electric!!.km, 0.0)
        assertEquals(5_000L, range.lastKnownAtWallMs)
    }

    @Test
    fun `with no service run and nothing persisted a hybrid waits for car data`() = runTest {
        val vm = buildViewModel(FakeAutoservice(null, false), vehicleKind = VehicleKind.HYBRID)
        testDispatcher.scheduler.advanceUntilIdle()

        val range = vm.uiState.value.realRange!!
        assertEquals(RealRangeStatus.WAITING, range.status)
        assertNull(range.combinedKm)
    }

    @Test
    fun `range setup prompt shows only for a hybrid without a confirmed setup`() = runTest {
        val hybridPrompt = buildViewModel(FakeAutoservice(null, false), vehicleKind = VehicleKind.HYBRID,
            rangeSetup = defaultRangeSetup(prompt = true, done = false))
        val hybridDone = buildViewModel(FakeAutoservice(null, false), vehicleKind = VehicleKind.HYBRID,
            rangeSetup = defaultRangeSetup(prompt = false, done = true))
        val evPrompt = buildViewModel(FakeAutoservice(null, false), vehicleKind = VehicleKind.EV,
            rangeSetup = defaultRangeSetup(prompt = true, done = false))
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(hybridPrompt.uiState.value.rangeSetupPromptNeeded)
        assertFalse(hybridPrompt.uiState.value.rangeSetupDone)
        assertFalse(hybridDone.uiState.value.rangeSetupPromptNeeded)
        assertTrue(hybridDone.uiState.value.rangeSetupDone)
        assertFalse(evPrompt.uiState.value.rangeSetupPromptNeeded)
        assertNull(evPrompt.uiState.value.realRange)
    }

    @Test
    fun `request preserves both anchors and totals until confirmation`() = runTest {
        val settings = spyk(SettingsRepository(FakeSettingsDao(), mockk<LocalePreferences>(relaxed = true)))
        val vm = buildViewModel(FakeAutoservice(null, false), settingsRepositoryOverride = settings,
            tripDaoOverride = StubTripDaoForResetBehavior())
        testDispatcher.scheduler.advanceUntilIdle()
        val before = vm.uiState.value.trip1
        val anchor1 = settings.getTripResetState(1)
        val anchor2 = settings.getTripResetState(2)
        vm.requestTripReset(1)
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(anchor1, settings.getTripResetState(1))
        assertEquals(anchor2, settings.getTripResetState(2))
        assertEquals(before, vm.uiState.value.trip1)
        assertEquals(1, vm.uiState.value.pendingTripReset)
        coVerify(exactly = 0) { settings.setTripResetState(any(), any()) }
    }

    @Test
    fun `cancel preserves totals and confirmation after cancel does nothing`() = runTest {
        val vm = buildViewModel(FakeAutoservice(null, false), tripDaoOverride = StubTripDaoForResetBehavior())
        testDispatcher.scheduler.advanceUntilIdle()
        val before = vm.uiState.value.trip2
        val anchor = lastTripCounterResets!!.state(2).value
        vm.requestTripReset(2)
        vm.cancelTripReset()
        vm.confirmTripReset()
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.uiState.value.pendingTripReset)
        assertEquals(anchor, lastTripCounterResets!!.state(2).value)
        assertEquals(before, vm.uiState.value.trip2)
    }

    @Test
    fun `confirm resets requested counter exactly once and leaves other counter alone`() = runTest {
        val settings = spyk(SettingsRepository(FakeSettingsDao(), mockk<LocalePreferences>(relaxed = true)))
        val vm = buildViewModel(FakeAutoservice(null, false), settingsRepositoryOverride = settings,
            tripDaoOverride = StubTripDaoForResetBehavior())
        testDispatcher.scheduler.advanceUntilIdle()
        val other = vm.uiState.value.trip1
        vm.requestTripReset(2)
        assertEquals(2, vm.uiState.value.pendingTripReset)
        vm.confirmTripReset()
        vm.confirmTripReset()
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.uiState.value.pendingTripReset)
        assertEquals(other, vm.uiState.value.trip1)
        assertEquals(0.0, vm.uiState.value.trip2!!.km, 0.001)
        coVerify(exactly = 1) { settings.setTripResetState(2, any()) }
        coVerify(exactly = 0) { settings.setTripResetState(1, any()) }
    }

    @Test
    fun `confirm without request never writes an anchor`() = runTest {
        val settings = spyk(SettingsRepository(FakeSettingsDao(), mockk<LocalePreferences>(relaxed = true)))
        val vm = buildViewModel(FakeAutoservice(null, false), settingsRepositoryOverride = settings)
        testDispatcher.scheduler.advanceUntilIdle()
        vm.confirmTripReset()
        testDispatcher.scheduler.advanceUntilIdle()
        assertNull(vm.uiState.value.pendingTripReset)
        coVerify(exactly = 0) { settings.setTripResetState(any(), any()) }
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

    @Test
    fun reset_persists_anchor_and_recollects() = runTest {
        val realSettingsRepo = SettingsRepository(FakeSettingsDao(), mockk<LocalePreferences>(relaxed = true))
        val spySettings = spyk(realSettingsRepo)
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            settingsRepositoryOverride = spySettings,
            tripDaoOverride = StubTripDaoWithCounterStats(
                TripCounterStats(40.0, 9.5, 1.9, 8.0, 1.5, 2, 3_000L, 0.0, 0.0, 0L, 0, 0.0, 0.0, 0L)
            ),
        )
        testDispatcher.scheduler.advanceUntilIdle()
        vm.requestTripReset(1)
        vm.confirmTripReset()
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify { spySettings.setTripResetState(1, any()) }
    }

    /**
     * After a confirmed manual reset the DAO is re-queried with the new resetTs (≫ 1).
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

        vm.requestTripReset(1)
        vm.confirmTripReset()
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
        vm.requestTripReset(1)
        vm.confirmTripReset()
        testDispatcher.scheduler.advanceUntilIdle()

        val loaded = settingsRepo.getTripResetState(1)
        assertTrue("resetTs must be >= before", loaded.resetTs >= before)
        assertTrue("excludeStraddling must be true when no active session", loaded.excludeStraddling)
        assertEquals(0.0, loaded.corrKm, 0.0001)
        assertEquals(0.0, loaded.corrKwh, 0.0001)
    }

    /**
     * Codex round-5: reset_persists_anchor_and_recollects still works (regression guard).
     * spyk verifies setTripResetState is still called after the refactor.
     */
    @Test
    fun `degraded reset persists anchor via setTripResetState`() = runTest {
        val realSettingsRepo = SettingsRepository(FakeSettingsDao(), mockk<LocalePreferences>(relaxed = true))
        val spySettings = spyk(realSettingsRepo)
        val vm = buildViewModel(
            fakeAutoservice = FakeAutoservice(null, available = false),
            settingsRepositoryOverride = spySettings,
        )
        testDispatcher.scheduler.advanceUntilIdle()

        vm.requestTripReset(1)
        vm.confirmTripReset()
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify { spySettings.setTripResetState(1, any()) }
    }

    /**
     * The compact battery card now also shows insulation and the cell delta. With no
     * autoservice both stay null, which the card renders as «—» rather than a zero.
     */
    @Test
    fun `compact card state exposes insulation and cell delta as null without live data`() = runTest {
        val vm = buildViewModel(fakeAutoservice = FakeAutoservice(null, available = false))
        testDispatcher.scheduler.advanceUntilIdle()

        val state = vm.uiState.value
        assertNull(state.insulationKohm)
        assertNull(state.cellVoltageDelta)
    }
}
