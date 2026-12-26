package com.bydmate.app.perf

import com.bydmate.app.data.charging.AutoserviceChargingDetector
import com.bydmate.app.data.charging.CatchUpJournal
import com.bydmate.app.data.charging.ChargingStateStore
import com.bydmate.app.data.charging.ChargingTypeClassifier
import com.bydmate.app.data.charging.GunStateEdgeDetector
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.OdometerSampleDao
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.entity.OdometerSampleEntity
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.calculator.FakeOdometerSampleDao
import com.bydmate.app.domain.calculator.OdometerConsumptionBuffer
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class Wave1DbContractsTest {

    /**
     * In-memory [SettingsDao] that counts reads/writes and mimics Room's table-level
     * invalidation tracker: any [set] or [setAll] invalidates every active [observe] flow.
     */
    private class CountingSettingsDao(initial: Map<String, String> = emptyMap()) : SettingsDao {
        val map = mutableMapOf<String, String>().apply { putAll(initial) }
        private val invalidations = MutableStateFlow(0)
        private val getCounts = mutableMapOf<String, Int>()
        private val observeSubscriptions = mutableMapOf<String, Int>()
        private val observeQueryCounts = mutableMapOf<String, Int>()

        var setCalls = 0
            private set
        var setAllCalls = 0
            private set
        var getManyCalls = 0
            private set

        fun getCount(key: String): Int = getCounts[key] ?: 0
        fun observeSubscriptionCount(key: String): Int = observeSubscriptions[key] ?: 0
        fun observeQueryCount(key: String): Int = observeQueryCounts[key] ?: 0

        fun resetCounts() {
            getCounts.clear()
            observeSubscriptions.clear()
            observeQueryCounts.clear()
            setCalls = 0
            setAllCalls = 0
            getManyCalls = 0
        }

        override suspend fun get(key: String): String? {
            getCounts[key] = getCount(key) + 1
            return map[key]
        }

        override fun observe(key: String): Flow<String?> = flow {
            observeSubscriptions[key] = observeSubscriptionCount(key) + 1
            invalidations.collect {
                observeQueryCounts[key] = observeQueryCount(key) + 1
                emit(map[key])
            }
        }

        override suspend fun getMany(keys: List<String>): List<SettingEntity> {
            getManyCalls++
            return keys.mapNotNull { k -> map[k]?.let { SettingEntity(k, it) } }
        }

        override suspend fun set(setting: SettingEntity) {
            setCalls++
            map[setting.key] = setting.value ?: ""
            invalidations.value += 1
        }

        override suspend fun setAll(settings: List<SettingEntity>) {
            setAllCalls++
            settings.forEach { map[it.key] = it.value ?: "" }
            invalidations.value += 1
        }
    }

    private class CountingOdometerSampleDao(
        private val delegate: FakeOdometerSampleDao = FakeOdometerSampleDao(),
    ) : OdometerSampleDao {
        var insertCalls = 0
            private set
        var lastCalls = 0
            private set
        var windowFromCalls = 0
            private set
        var trimBelowCalls = 0
            private set
        var deleteOldestCalls = 0
            private set
        var countCalls = 0
            private set
        var clearCalls = 0
            private set

        fun resetCounts() {
            insertCalls = 0
            lastCalls = 0
            windowFromCalls = 0
            trimBelowCalls = 0
            deleteOldestCalls = 0
            countCalls = 0
            clearCalls = 0
        }

        override suspend fun insert(sample: OdometerSampleEntity): Long {
            insertCalls++
            return delegate.insert(sample)
        }

        override suspend fun last(): OdometerSampleEntity? {
            lastCalls++
            return delegate.last()
        }

        override suspend fun windowFrom(minMileage: Double): List<OdometerSampleEntity> {
            windowFromCalls++
            return delegate.windowFrom(minMileage)
        }

        override suspend fun trimBelow(cutoff: Double) {
            trimBelowCalls++
            delegate.trimBelow(cutoff)
        }

        override suspend fun deleteOldest(howMany: Int) {
            deleteOldestCalls++
            delegate.deleteOldest(howMany)
        }

        override suspend fun count(): Int {
            countCalls++
            return delegate.count()
        }

        override suspend fun clear() {
            clearCalls++
            delegate.clear()
        }

        fun snapshot(): List<OdometerSampleEntity> = delegate.snapshot()
    }

    private fun buildSettings(dao: CountingSettingsDao): SettingsRepository =
        SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))

    private fun buildDetector(
        settingsDao: CountingSettingsDao,
    ): Pair<AutoserviceChargingDetector, ChargingStateStore> {
        val settings = buildSettings(settingsDao)
        val stateStore = ChargingStateStore(settings)
        val journal = CatchUpJournal(settings)
        val detector = AutoserviceChargingDetector(
            client = mockk(relaxed = true),
            chargeRepo = mockk(relaxed = true),
            batteryHealthRepo = mockk(relaxed = true),
            stateStore = stateStore,
            classifier = ChargingTypeClassifier(),
            settings = settings,
            costCalculator = mockk(relaxed = true),
            parsReader = mockk(relaxed = true),
            journal = journal,
        )
        return detector to stateStore
    }

    @Suppress("LongParameterList")
    private fun seedDrivingWindow(
        buffer: OdometerConsumptionBuffer,
        startMileageKm: Double = 10_000.0,
        startTotalElecKwh: Double = 1_500.0,
        steps: Int = 20,
        kwhPerKm: Double = 0.20,
        sessionId: Long = 1L,
    ) = kotlinx.coroutines.runBlocking {
        buffer.onSample(startMileageKm, startTotalElecKwh, socPercent = 80, sessionId = sessionId)
        repeat(steps) { i ->
            val step = i + 1
            buffer.onSample(
                mileage = startMileageKm + step,
                totalElec = startTotalElecKwh + step * kwhPerKm,
                socPercent = 80,
                sessionId = sessionId,
            )
        }
    }

    // --- 1. SettingsRepository read cache & write consistency ---

    @Test
    fun `settingsRepository getString caches value after single dao get`() = runTest {
        val dao = CountingSettingsDao(mapOf("k1" to "v1"))
        val settings = buildSettings(dao)

        repeat(5) {
            assertEquals("v1", settings.getString("k1", "def"))
        }

        assertEquals(1, dao.getCount("k1"))
    }

    @Test
    fun `settingsRepository setString persists and serves updated value without extra dao get`() = runTest {
        val dao = CountingSettingsDao(mapOf("k1" to "v1"))
        val settings = buildSettings(dao)

        assertEquals("v1", settings.getString("k1", "def"))
        assertEquals(1, dao.getCount("k1"))

        settings.setString("k1", "v2")
        assertEquals("v2", dao.map["k1"])
        assertEquals(1, dao.setCalls)
        assertEquals("v2", settings.getString("k1", "def"))
        assertEquals(1, dao.getCount("k1"))

        // Writing a previously unread key also populates the cache.
        settings.setString("fresh", "val")
        assertEquals("val", dao.map["fresh"])
        assertEquals("val", settings.getString("fresh", "def"))
        assertEquals(0, dao.getCount("fresh"))
    }

    @Test
    fun `settingsRepository setStrings persists via setAll and updates cache immediately`() = runTest {
        val dao = CountingSettingsDao(mapOf("a" to "0", "b" to "0"))
        val settings = buildSettings(dao)

        assertEquals("0", settings.getString("a", "fallback"))
        assertEquals("0", settings.getString("b", "fallback"))
        dao.resetCounts()

        settings.setStrings(mapOf("a" to "1", "b" to "2"))

        assertEquals(1, dao.setAllCalls)
        assertEquals("1", dao.map["a"])
        assertEquals("2", dao.map["b"])
        assertEquals("1", settings.getString("a", "fallback"))
        assertEquals("2", settings.getString("b", "fallback"))
        assertEquals(0, dao.getCount("a"))
        assertEquals(0, dao.getCount("b"))
    }

    @Test
    fun `settingsRepository getString caches missing key without re-querying dao`() = runTest {
        val dao = CountingSettingsDao()
        val settings = buildSettings(dao)

        repeat(5) {
            assertEquals("fallback", settings.getString("missing", "fallback"))
        }

        assertEquals(1, dao.getCount("missing"))
        assertEquals("other", settings.getString("missing", "other"))
        assertEquals(1, dao.getCount("missing"))

        // Writing the previously missing key must replace the cached absence immediately.
        settings.setString("missing", "now_present")
        assertEquals("now_present", settings.getString("missing", "fallback"))
        assertEquals(1, dao.getCount("missing"))
    }

    // --- 2. SettingsRepository.observeString isolation ---

    @Test
    fun `settingsRepository observeString delivers updates and ignores unrelated key writes`() = runTest {
        val dao = CountingSettingsDao(mapOf("keyA" to "initialA"))
        val settings = buildSettings(dao)
        val emissions = mutableListOf<String?>()

        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            settings.observeString("keyA").collect { emissions += it }
        }
        runCurrent()

        assertEquals(listOf("initialA"), emissions)
        val getBefore = dao.getCount("keyA")
        val observeQueriesBefore = dao.observeQueryCount("keyA")

        repeat(10) {
            settings.setString("last_state_ts", "12345")
            runCurrent()
        }

        assertEquals("Unrelated writes must not emit duplicates for keyA", listOf("initialA"), emissions)
        assertEquals("Unrelated writes must not re-query dao.get(keyA)", getBefore, dao.getCount("keyA"))
        assertEquals(
            "Unrelated writes must not trigger table-level observe re-query for keyA",
            observeQueriesBefore,
            dao.observeQueryCount("keyA"),
        )

        settings.setString("keyA", "updatedA")
        runCurrent()

        assertEquals(listOf("initialA", "updatedA"), emissions)
    }

    // --- 3. AutoserviceChargingDetector.recordParkedAnchor throttle & guards ---

    @Test
    fun `recordParkedAnchor throttles unchanged anchor writes within 30 seconds and refreshes at 30 seconds`() = runTest {
        val dao = CountingSettingsDao()
        val (detector, stateStore) = buildDetector(dao)
        val sample = diParsData(
            soc = 50,
            mileage = 1_000.0,
            chargeGunState = GunStateEdgeDetector.GUN_STATE_NONE,
            power = 0.0,
        )

        assertFalse(detector.recordParkedAnchor(sample, now = 10_000L))
        assertEquals(1, dao.setAllCalls)

        for (t in 11_000L..39_000L step 1_000L) {
            assertFalse(detector.recordParkedAnchor(sample, now = t))
        }
        assertEquals("Unchanged anchor inside <30s window must not rewrite", 1, dao.setAllCalls)

        assertFalse(detector.recordParkedAnchor(sample, now = 40_000L))
        assertEquals("Anchor must refresh once >=30s elapsed", 2, dao.setAllCalls)
        assertEquals(40_000L, stateStore.load().ts)
    }

    @Test
    fun `recordParkedAnchor writes immediately when soc drops within throttle window`() = runTest {
        val dao = CountingSettingsDao()
        val (detector, stateStore) = buildDetector(dao)

        val seed = diParsData(
            soc = 50,
            mileage = 1_000.0,
            chargeGunState = GunStateEdgeDetector.GUN_STATE_NONE,
            power = 0.0,
        )
        assertFalse(detector.recordParkedAnchor(seed, now = 10_000L))
        assertEquals(1, dao.setAllCalls)

        val dropped = diParsData(
            soc = 49,
            mileage = 1_000.0,
            chargeGunState = GunStateEdgeDetector.GUN_STATE_NONE,
            power = 0.0,
        )
        assertFalse(detector.recordParkedAnchor(dropped, now = 11_000L))
        assertEquals(2, dao.setAllCalls)

        val state = stateStore.load()
        assertEquals(49, state.socPercent)
        assertEquals(1_000.0f, state.mileageKm ?: -1f, 0.001f)
        assertEquals(11_000L, state.ts)
    }

    @Test
    fun `recordParkedAnchor writes immediately when mileage advances within throttle window`() = runTest {
        val dao = CountingSettingsDao()
        val (detector, stateStore) = buildDetector(dao)

        val seed = diParsData(
            soc = 50,
            mileage = 1_000.0,
            chargeGunState = GunStateEdgeDetector.GUN_STATE_NONE,
            power = 0.0,
        )
        assertFalse(detector.recordParkedAnchor(seed, now = 10_000L))
        assertEquals(1, dao.setAllCalls)

        val moved = diParsData(
            soc = 50,
            mileage = 1_000.1,
            chargeGunState = GunStateEdgeDetector.GUN_STATE_NONE,
            power = 0.0,
        )
        assertFalse(detector.recordParkedAnchor(moved, now = 11_000L))
        assertEquals(2, dao.setAllCalls)

        val state = stateStore.load()
        assertEquals(50, state.socPercent)
        assertEquals(1_000.1f, state.mileageKm ?: -1f, 0.001f)
        assertEquals(11_000L, state.ts)
    }

    @Test
    fun `recordParkedAnchor re-arms without overwriting anchor when soc rises and gun is disconnected`() = runTest {
        val dao = CountingSettingsDao()
        val (detector, stateStore) = buildDetector(dao)

        val seed = diParsData(
            soc = 50,
            mileage = 1_000.0,
            chargeGunState = GunStateEdgeDetector.GUN_STATE_NONE,
            power = 0.0,
        )
        assertFalse(detector.recordParkedAnchor(seed, now = 10_000L))
        assertEquals(1, dao.setAllCalls)

        val risen = diParsData(
            soc = 55,
            mileage = 1_000.0,
            chargeGunState = GunStateEdgeDetector.GUN_STATE_NONE,
            power = 0.0,
        )
        assertTrue(detector.recordParkedAnchor(risen, now = 11_000L))
        assertEquals("SOC rise must not overwrite parked anchor", 1, dao.setAllCalls)

        val state = stateStore.load()
        assertEquals(50, state.socPercent)
        assertEquals(1_000.0f, state.mileageKm ?: -1f, 0.001f)
    }

    // --- 4. OdometerConsumptionBuffer in-memory window & parity ---

    @Test
    fun `odometerBuffer serves repeated averages from memory after seeding`() = runTest {
        val dao = CountingOdometerSampleDao()
        val buffer = OdometerConsumptionBuffer(dao = dao, fallbackEmaProvider = { 18.0 })
        seedDrivingWindow(buffer)
        dao.resetCounts()

        repeat(10) {
            assertEquals(20.0, buffer.recentAvgConsumption(), 0.1)
            val shortAvg = buffer.shortAvgConsumption()
            assertNotNull(shortAvg)
            assertEquals(20.0, shortAvg!!, 0.1)
        }

        assertEquals(0, dao.lastCalls)
        assertEquals(0, dao.windowFromCalls)
    }

    @Test
    fun `odometerBuffer skips unchanged mileage ticks without hitting dao`() = runTest {
        val dao = CountingOdometerSampleDao()
        val buffer = OdometerConsumptionBuffer(dao = dao, fallbackEmaProvider = { 18.0 })
        buffer.onSample(mileage = 10_000.0, totalElec = 1_500.0, socPercent = 80, sessionId = 1L)
        dao.resetCounts()

        repeat(20) { tick ->
            buffer.onSample(
                mileage = 10_000.0 + (tick % 2) * 0.01,
                totalElec = 1_500.0 + tick * 0.01,
                socPercent = 80,
                sessionId = 1L,
            )
        }

        assertEquals(0, dao.lastCalls)
        assertEquals(0, dao.insertCalls)
    }

    @Test
    fun `odometerBuffer persists valid samples and updates in-memory averages accurately`() = runTest {
        val dao = CountingOdometerSampleDao()
        val buffer = OdometerConsumptionBuffer(dao = dao, fallbackEmaProvider = { 18.0 })
        seedDrivingWindow(buffer)
        dao.resetCounts()

        // One more 20 kWh/100km km keeps both windows at 20.0.
        buffer.onSample(mileage = 10_021.0, totalElec = 1_504.20, socPercent = 79, sessionId = 1L)
        assertEquals(1, dao.insertCalls)
        assertEquals(20.0, buffer.recentAvgConsumption(), 0.1)
        assertEquals(20.0, buffer.shortAvgConsumption()!!, 0.1)

        // Five km at 30 kWh/100km:
        //   short window (3 km): 30.0 kWh/100km
        //   recent window (25 km: 20 km @ 20 + 5 km @ 30): 5.5 / 25 * 100 = 22.0 kWh/100km
        var mileage = 10_021.0
        var elec = 1_504.20
        repeat(5) {
            mileage += 1.0
            elec += 0.30
            buffer.onSample(mileage = mileage, totalElec = elec, socPercent = 78, sessionId = 1L)
        }

        assertEquals(6, dao.insertCalls)
        assertEquals(10_026.0, dao.snapshot().last().mileageKm, 0.001)
        assertEquals(30.0, buffer.shortAvgConsumption()!!, 0.1)
        assertEquals(22.0, buffer.recentAvgConsumption(), 0.1)
    }

    @Test
    fun `odometerBuffer cleanupCorruptStartupRows clears pre-existing sub-1km row and re-anchors`() = runTest {
        val rawDao = FakeOdometerSampleDao()
        val dao = CountingOdometerSampleDao(rawDao)
        rawDao.insert(
            OdometerSampleEntity(
                mileageKm = 0.0,
                totalElecKwh = 0.0,
                socPercent = 80,
                sessionId = 1L,
                timestamp = 1_000L,
            ),
        )
        val buffer = OdometerConsumptionBuffer(dao = dao, fallbackEmaProvider = { 18.0 })

        val cleared = buffer.cleanupCorruptStartupRows()
        assertEquals(1, cleared)
        assertEquals(0, rawDao.count())

        buffer.onSample(mileage = 10_000.0, totalElec = 1_500.0, socPercent = 80, sessionId = 1L)
        assertEquals(1, rawDao.count())
        assertEquals(10_000.0, rawDao.last()?.mileageKm ?: -1.0, 0.001)
        assertEquals(10_000.0, buffer.status().newestMileageKm ?: -1.0, 0.001)
    }
}
