package com.bydmate.app.ui.charges

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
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
import io.mockk.coEvery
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class ChargesHealthSeriesAndPerfTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun buildLocalizedContextMock(): Context {
        val mockLocaleList = mockk<LocaleList> { every { get(0) } returns Locale("ru") }
        val config = mockk<Configuration> { every { locales } returns mockLocaleList }
        val res = mockk<Resources>(relaxed = true) { every { configuration } returns config }
        val ctx = mockk<Context>(relaxed = true) {
            every { resources } returns res
            every { getString(any()) } returns ""
            every { getString(any(), any()) } returns ""
        }
        every { ctx.createConfigurationContext(any()) } returns ctx
        return ctx
    }

    private fun buildViewModel(
        charges: List<ChargeEntity> = emptyList(),
        snapshots: List<BatterySnapshotEntity> = emptyList(),
        computeDispatcher: CoroutineDispatcher = testDispatcher,
    ): ChargesViewModel {
        val chargeRepo = mockk<ChargeRepository>(relaxed = true) {
            every { getChargesByDateRange(any(), any()) } returns flowOf(charges)
            coEvery { hasLegacyCharges() } returns false
            coEvery { getLifetimeStats() } returns LifetimeChargingStats(0.0, 0.0, 0.0, 0)
        }
        val bsDao = mockk<BatterySnapshotDao>(relaxed = true) {
            every { getAll() } returns flowOf(snapshots)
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
            appContext = buildLocalizedContextMock(),
            chargeRepository = chargeRepo,
            batterySnapshotDao = bsDao,
            settingsRepository = settingsRepo,
            batteryStateRepository = bsRepo,
            costCalculator = costCalc,
            computeDispatcher = computeDispatcher,
        )
    }

    @Test
    fun `decimateSeries preserves first last and local extrema within bound`() {
        val exact = List(MAX_CHART_POINTS) { it.toFloat() }
        assertEquals(exact, decimateSeries(exact))

        val raw = MutableList(5_000) { i -> 20f + (i % 7) * 0.1f }
        raw[0] = 11.5f
        raw[1_234] = 99.9f
        raw[3_456] = -5.2f
        raw[raw.lastIndex] = 42.25f

        val decimated = decimateSeries(raw)
        assertTrue("Expected <= $MAX_CHART_POINTS points, got ${decimated.size}", decimated.size <= MAX_CHART_POINTS)
        assertEquals(raw.first(), decimated.first(), 0.0f)
        assertEquals(raw.last(), decimated.last(), 0.0f)
        assertEquals(99.9f, decimated.max(), 0.0f)
        assertEquals(-5.2f, decimated.min(), 0.0f)
        assertTrue("Global spike must appear before later dip", decimated.indexOf(99.9f) < decimated.indexOf(-5.2f))
    }

    @Test
    fun `publishHealthSeries keeps parity and decimates series to 180 points`() = runTest {
        val baseTs = 1_750_000_000_000L
        val snapshots = List(600) { i ->
            BatterySnapshotEntity(
                id = i + 1L,
                timestamp = baseTs + i * 6 * 3_600_000L,
                odometerKm = 10_000.0 + i * 10.0,
                socStart = 30,
                socEnd = 80,
                kwhCharged = 35.0,
                calculatedCapacityKwh = 72.0 - i * 0.001,
                sohPercent = 99.0 - (i / 100.0),
                cellDeltaV = if (i == 250) 0.095 else 0.012 + (i % 5) * 0.002,
                batTempAvg = if (i == 400) 41.5 else 20.0 + (i % 6),
                voltage12v = 12.6 + (i % 4) * 0.1 - (if (i % 4 == 2) 0.2 else 0.0),
            )
        }
        val vm = buildViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.publishHealthSeries(snapshots)
        val state = vm.uiState.value

        assertTrue(state.sohSeries.size in 2..MAX_CHART_POINTS)
        assertEquals(99.0f, state.sohSeries.first(), 0.001f)
        assertEquals((99.0 - 599.0 / 100.0).toFloat(), state.sohSeries.last(), 0.001f)
        assertEquals(10_000.0 to (10_000.0 + 599 * 10.0), state.sohOdometerRange)

        assertEquals(60, state.v12DailySeries.size)
        assertTrue(state.v12DateRange != null)
        assertEquals(12.6f, state.v12DailySeries.min(), 0.001f)

        assertTrue(state.cellDeltaSeries.size <= MAX_CHART_POINTS)
        assertEquals(0.095f, state.cellDeltaSeries.max(), 0.0001f)
        assertTrue(state.batTempSeries.size <= MAX_CHART_POINTS)
        assertEquals(41.5f, state.batTempSeries.max(), 0.001f)

        // Out-of-order timestamps must yield identical v12DailySeries (fallback HashMap path).
        val orderedV12 = state.v12DailySeries
        vm.publishHealthSeries(snapshots.reversed())
        assertEquals(orderedV12, vm.uiState.value.v12DailySeries)
    }

    @Test
    fun `epochDay matches SimpleDateFormat across timezone and DST boundaries`() {
        val zones = listOf(
            "UTC",
            "Europe/Minsk",
            "America/New_York",
            "Asia/Kolkata",
        )
        val sampleInstants = listOf(
            Instant.parse("2025-03-08T23:59:59.999Z"),
            Instant.parse("2025-03-09T04:59:59.999Z"),
            Instant.parse("2025-03-09T05:00:00.000Z"),
            Instant.parse("2025-03-09T06:59:59.999Z"),
            Instant.parse("2025-03-09T07:00:00.000Z"),
            Instant.parse("2025-11-02T03:59:59.999Z"),
            Instant.parse("2025-11-02T04:00:00.000Z"),
            Instant.parse("2025-11-02T05:00:00.000Z"),
            Instant.parse("2025-12-31T18:29:59.999Z"),
            Instant.parse("2025-12-31T18:30:00.000Z"),
            Instant.parse("1969-12-31T23:59:59.999Z"),
        )
        for (zoneName in zones) {
            val zone = ZoneId.of(zoneName)
            val cache = ZoneOffsetCache(zone.rules)
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = TimeZone.getTimeZone(zoneName)
            }
            // Exercise both forward and reverse order across DST transitions to verify cache window bounds.
            for (inst in sampleInstants + sampleInstants.reversed()) {
                val ts = inst.toEpochMilli()
                val expectedDate = sdf.format(Date(ts))
                val actualDate = LocalDate.ofEpochDay(epochDay(ts, zone)).toString()
                val cachedDate = LocalDate.ofEpochDay(cache.epochDay(ts)).toString()
                assertEquals("Mismatch for $zoneName @ $inst", expectedDate, actualDate)
                assertEquals("Cache mismatch for $zoneName @ $inst", expectedDate, cachedDate)
            }
        }
    }

    @Test
    fun `loadAll and loadHealthSeries dispatch computation onto computeDispatcher`() = runTest {
        val dispatches = AtomicInteger(0)
        val trackingDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatches.incrementAndGet()
                testDispatcher.dispatch(context, block)
            }
        }
        val now = System.currentTimeMillis()
        buildViewModel(
            charges = listOf(
                ChargeEntity(id = 1, startTs = now, endTs = now + 3_600_000L, kwhCharged = 15.0, type = "AC"),
            ),
            snapshots = listOf(
                BatterySnapshotEntity(
                    id = 1,
                    timestamp = now,
                    socStart = 20,
                    socEnd = 80,
                    kwhCharged = 40.0,
                    sohPercent = 98.0,
                )
            ),
            computeDispatcher = trackingDispatcher,
        )
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue("Expected both loadAll and loadHealthSeries to use computeDispatcher", dispatches.get() >= 2)
    }
}
