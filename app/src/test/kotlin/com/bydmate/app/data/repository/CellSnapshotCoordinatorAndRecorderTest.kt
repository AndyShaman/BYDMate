package com.bydmate.app.data.repository

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.autoservice.BatteryReading
import com.bydmate.app.data.local.dao.BatterySnapshotDao
import com.bydmate.app.data.local.dao.CellSnapshotDao
import com.bydmate.app.data.local.dao.DailyBatterySnapshotDao
import com.bydmate.app.data.local.entity.BatterySnapshotEntity
import com.bydmate.app.data.local.entity.CellSnapshotEntity
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.data.vehicle.VehicleApi
import com.bydmate.app.domain.battery.AutoSnapshotSlot
import com.bydmate.app.domain.battery.BatteryState
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.cost.CostCalculator
import com.bydmate.app.domain.cost.TariffSchedule
import com.bydmate.app.helper.cells.CellListenResult
import com.bydmate.app.helper.cells.CellStreamProtocol
import com.bydmate.app.helper.cells.CellStreamSnapshot
import com.bydmate.app.ui.charges.ChargesViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CellSnapshotCoordinatorAndRecorderTest {

    private class FakeCellSnapshotDao : CellSnapshotDao {
        val inserted = mutableListOf<CellSnapshotEntity>()

        override suspend fun insert(snapshot: CellSnapshotEntity): Long {
            inserted += snapshot
            return inserted.size.toLong()
        }

        override suspend fun getRecent(limit: Int): List<CellSnapshotEntity> =
            inserted.sortedByDescending { it.timestamp }.take(limit)

        override suspend fun getRecentHonest(limit: Int): List<CellSnapshotEntity> =
            inserted.filter { it.honest }.sortedByDescending { it.timestamp }.take(limit)

        override suspend fun getForDay(dayKey: String): List<CellSnapshotEntity> =
            inserted.filter { it.dayKey == dayKey }.sortedBy { it.timestamp }

        override fun observeRecentHonest(limit: Int): Flow<List<CellSnapshotEntity>> =
            flowOf(inserted.filter { it.honest }.sortedByDescending { it.timestamp }.take(limit))
    }

    private class FakeReactiveBatterySnapshotDao(
        initial: List<BatterySnapshotEntity> = emptyList(),
    ) : BatterySnapshotDao {
        val snapshotsFlow = MutableStateFlow(initial)

        override suspend fun insert(snapshot: BatterySnapshotEntity): Long {
            val nextId = (snapshotsFlow.value.maxOfOrNull { it.id } ?: 0L) + 1L
            snapshotsFlow.value = listOf(snapshot.copy(id = nextId)) + snapshotsFlow.value
            return nextId
        }

        override fun getAll(): Flow<List<BatterySnapshotEntity>> = snapshotsFlow

        override suspend fun getLast(): BatterySnapshotEntity? = snapshotsFlow.value.firstOrNull()
    }

    private class FakeDailyBatterySnapshotDao(
        private val batteryDao: FakeReactiveBatterySnapshotDao,
    ) : DailyBatterySnapshotDao {
        override suspend fun getDailyBetween(startMs: Long, endMs: Long): BatterySnapshotEntity? =
            batteryDao.snapshotsFlow.value.firstOrNull {
                it.chargeId == null && it.kwhCharged == 0.0 && it.timestamp in startMs until endMs
            }

        override suspend fun updateDaily(
            id: Long,
            voltage12v: Double?,
            sohPercent: Double?,
            odometerKm: Double?,
            extTemp: Int?,
        ) {
            batteryDao.snapshotsFlow.value = batteryDao.snapshotsFlow.value.map { row ->
                if (row.id == id) {
                    row.copy(
                        voltage12v = voltage12v,
                        sohPercent = sohPercent,
                        odometerKm = odometerKm,
                        extTemp = extTemp,
                    )
                } else {
                    row
                }
            }
        }

        override suspend fun getRecentWith12v(limit: Int): List<BatterySnapshotEntity> =
            batteryDao.snapshotsFlow.value.filter { it.voltage12v != null }.take(limit)

        override suspend fun getLastValidSoh(): Double? =
            batteryDao.snapshotsFlow.value
                .sortedByDescending { it.timestamp }
                .firstOrNull { it.sohPercent != null && it.sohPercent in 50.0..100.0 }
                ?.sohPercent

        override suspend fun getLatestSohInRange(from: Long, to: Long): Double? =
            batteryDao.snapshotsFlow.value
                .sortedByDescending { it.timestamp }
                .firstOrNull { it.timestamp in from..to && it.sohPercent != null }
                ?.sohPercent
    }

    private class FakeVehicleApi(private val reading: BatteryReading? = null) : VehicleApi {
        override suspend fun isAvailable(): Boolean = reading != null
        override suspend fun readBatterySnapshot(): BatteryReading? = reading
        override suspend fun dispatch(commandString: String): Result<Unit> = Result.success(Unit)
    }

    private fun parkedData(
        batTemp: Int = 15,
        hvVoltage: Int = 33,
        speed: Int = 0,
        gear: Int = 1,
    ): DiParsData = diParsData(
        soc = 50,
        speed = speed,
        gear = gear,
        avgBatTemp = batTemp,
        minBatTemp = batTemp,
        maxBatTemp = batTemp,
    ).copy(
        hvCurrent = -1.0,
        hvVoltage = hvVoltage,
    )

    private fun TestScope.newCoordinator(
        helperClient: HelperClient,
        dao: FakeCellSnapshotDao = FakeCellSnapshotDao(),
        freshConditionReader: suspend () -> DiParsData? = { parkedData() },
        clock: () -> Long = { testScheduler.currentTime + 1_000L },
    ): CellSnapshotCoordinator = CellSnapshotCoordinator(
        helperClient = helperClient,
        cellSnapshotDao = dao,
        freshConditionReader = freshConditionReader,
        clock = clock,
        wallClock = { 1_766_050_000_000L },
        ioScope = backgroundScope,
        roundDelayMs = 10L,
        livePollMs = 10L,
        noFramesGiveUpMs = 50L,
    )

    @Test
    fun `B1 capture aborts when freshConditionReader reports driving despite stale lastSample`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        var poll = 0
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns 10L
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 4L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } answers {
            poll++
            CellStreamSnapshot(
                framesReceived = poll * 10,
                updatedAtElapsedMs = poll * 100L,
                cellsMv = IntArray(10) { 3300 },
                tempsC = IntArray(4) { 15 },
                voltageFrames = poll * 8,
                voltageUpdatedAtElapsedMs = poll * 100L,
            )
        }

        val dao = FakeCellSnapshotDao()
        val coordinator = newCoordinator(
            helperClient = helperClient,
            dao = dao,
            freshConditionReader = { parkedData(speed = 18, gear = 4) },
        )

        coordinator.onLiveSample(parkedData())
        advanceUntilIdle()
        coordinator.onLiveSample(parkedData())
        advanceUntilIdle()

        assertEquals(0, dao.inserted.size)
        coVerify(atLeast = 1) { helperClient.cellStreamListen(false) }
    }

    @Test
    fun `B2 openWindow still calls listen false when listen true is cancelled mid-flight`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        val listenEntered = CompletableDeferred<Unit>()
        val listenGate = CompletableDeferred<CellListenResult?>()
        coEvery { helperClient.cellStreamListen(true) } coAnswers {
            listenEntered.complete(Unit)
            listenGate.await()
        }
        coEvery { helperClient.cellStreamListen(false) } returns CellListenResult(CellListenResult.STATUS_OK)

        val coordinator = newCoordinator(helperClient)
        coordinator.openWindow()
        runCurrent()
        listenEntered.await()

        coordinator.closeWindow()
        advanceUntilIdle()

        coVerify(exactly = 1) { helperClient.cellStreamListen(false) }
    }

    @Test
    fun `I2 capture rejects stalled stream with unchanged framesReceived and updatedAt`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        val frozen = CellStreamSnapshot(
            framesReceived = 50,
            updatedAtElapsedMs = 1_000L,
            cellsMv = IntArray(10) { 3300 },
            tempsC = IntArray(4) { 20 },
            voltageFrames = 40,
            voltageUpdatedAtElapsedMs = 1_000L,
        )
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns 10L
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 4L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } returns frozen

        val dao = FakeCellSnapshotDao()
        val coordinator = newCoordinator(helperClient, dao)

        coordinator.onLiveSample(parkedData())
        advanceUntilIdle()
        coordinator.onLiveSample(parkedData())
        advanceUntilIdle()

        assertEquals(0, dao.inserted.size)
        coVerify(atLeast = 1) { helperClient.cellStreamListen(false) }
    }

    @Test
    fun `I2 openWindow marks stalled stream Unavailable past noFramesGiveUpMs and stops listen`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        val frozen = CellStreamSnapshot(
            framesReceived = 50,
            updatedAtElapsedMs = 1_000L,
            cellsMv = IntArray(10) { 3300 },
            tempsC = IntArray(4) { 20 },
            voltageFrames = 40,
            voltageUpdatedAtElapsedMs = 1_000L,
        )
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns 10L
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 4L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } returns frozen

        val coordinator = newCoordinator(helperClient)
        coordinator.openWindow()
        runCurrent()
        assertTrue(coordinator.live.value is CellLiveState.Live)

        advanceTimeBy(100L)
        runCurrent()
        assertEquals(CellLiveState.Unavailable, coordinator.live.value)
        coVerify(atLeast = 1) { helperClient.cellStreamListen(false) }
    }

    @Test
    fun `I2 temperature-only frames do not mask stalled voltages in openWindow or capture`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        var poll = 0
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns 10L
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 4L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } answers {
            poll++
            CellStreamSnapshot(
                framesReceived = poll * 10,
                updatedAtElapsedMs = poll * 100L,
                cellsMv = IntArray(10) { 3300 },
                tempsC = IntArray(4) { 20 },
                voltageFrames = 8,
                voltageUpdatedAtElapsedMs = 100L,
            )
        }

        val liveCoordinator = newCoordinator(helperClient)
        liveCoordinator.openWindow()
        runCurrent()
        assertTrue(liveCoordinator.live.value is CellLiveState.Live)

        advanceTimeBy(100L)
        runCurrent()
        assertEquals(CellLiveState.Unavailable, liveCoordinator.live.value)
        liveCoordinator.closeWindow()
        runCurrent()

        poll = 0
        val dao = FakeCellSnapshotDao()
        val captureCoordinator = newCoordinator(helperClient, dao)
        captureCoordinator.onLiveSample(parkedData())
        advanceUntilIdle()
        captureCoordinator.onLiveSample(parkedData())
        advanceUntilIdle()

        assertEquals(0, dao.inserted.size)
        coVerify(atLeast = 2) { helperClient.cellStreamListen(false) }
    }

    @Test
    fun `I3 saturated 255 count stays Collecting for partial 30-cell pack then becomes Live at 264`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        val partialPack = IntArray(30) { 3300 }
        val fullPack = IntArray(264) { 3300 }
        var fullReady = false
        var poll = 0
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns 255L
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 14L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } answers {
            poll++
            CellStreamSnapshot(
                framesReceived = poll * 10,
                updatedAtElapsedMs = poll * 10L,
                cellsMv = if (fullReady) fullPack else partialPack,
                tempsC = IntArray(14) { 20 },
                voltageFrames = poll * 8,
                voltageUpdatedAtElapsedMs = poll * 10L,
            )
        }

        val hanParked = parkedData(hvVoltage = 870)
        val coordinator = newCoordinator(helperClient, freshConditionReader = { hanParked })
        coordinator.onLiveSample(hanParked)
        advanceUntilIdle()

        coordinator.openWindow()
        advanceTimeBy(15L)
        runCurrent()
        assertTrue(
            "expected Collecting while only 30 cells (99V) vs 870V, got ${coordinator.live.value}",
            coordinator.live.value is CellLiveState.Collecting,
        )

        fullReady = true
        advanceTimeBy(15L)
        runCurrent()
        assertTrue(
            "expected Live once all 264 cells (871.2V) arrived, got ${coordinator.live.value}",
            coordinator.live.value is CellLiveState.Live,
        )

        coordinator.closeWindow()
        runCurrent()
    }

    @Test
    fun `I3 saturated 255 count stays Collecting when 252 cells are within 3 percent of 842V`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        var poll = 0
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns 255L
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 14L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } answers {
            poll++
            CellStreamSnapshot(
                framesReceived = poll * 10,
                updatedAtElapsedMs = poll * 10L,
                cellsMv = IntArray(252) { 3300 },
                tempsC = IntArray(14) { 20 },
                voltageFrames = poll * 8,
                voltageUpdatedAtElapsedMs = poll * 10L,
            )
        }

        val hanParked = parkedData(hvVoltage = 842)
        val coordinator = newCoordinator(helperClient, freshConditionReader = { hanParked })
        coordinator.onLiveSample(hanParked)
        advanceUntilIdle()

        coordinator.openWindow()
        advanceTimeBy(25L)
        runCurrent()

        assertTrue(
            "expected Collecting while only 252 cells (< 255 saturated) at 842V, got ${coordinator.live.value}",
            coordinator.live.value is CellLiveState.Collecting,
        )

        coordinator.closeWindow()
        runCurrent()
    }

    @Test
    fun `R3-1 auto capture rejects 252 cells when FID_CELL_COUNT is 255 and FID_TEMP_COUNT is null`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        var poll = 0
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns 255L
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns null
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } answers {
            poll++
            CellStreamSnapshot(
                framesReceived = poll * 10,
                updatedAtElapsedMs = poll * 100L,
                cellsMv = IntArray(252) { 3300 },
                tempsC = IntArray(0),
                voltageFrames = poll * 8,
                voltageUpdatedAtElapsedMs = poll * 100L,
            )
        }

        val hanParked = parkedData(hvVoltage = 842)
        val dao = FakeCellSnapshotDao()
        val coordinator = newCoordinator(
            helperClient = helperClient,
            dao = dao,
            freshConditionReader = { hanParked },
        )

        coordinator.onLiveSample(hanParked)
        advanceUntilIdle()
        coordinator.onLiveSample(hanParked)
        advanceUntilIdle()

        assertEquals(0, dao.inserted.size)
    }

    @Test
    fun `auto capture waits for a slow stream to pass the whole pack before each reading`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        var poll = 0
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns 178L
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 12L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } answers {
            poll++
            val filled = (poll * 36).coerceAtMost(178)
            CellStreamSnapshot(
                framesReceived = poll * 14,
                updatedAtElapsedMs = poll * 100L,
                cellsMv = IntArray(178) { if (it < filled) 3327 else 0 },
                tempsC = IntArray(12) { 16 },
                voltageFrames = poll * 12,
                voltageUpdatedAtElapsedMs = poll * 100L,
            )
        }

        val parked = parkedData(hvVoltage = 592)
        val dao = FakeCellSnapshotDao()
        val coordinator = newCoordinator(helperClient, dao, freshConditionReader = { parked })

        coordinator.onLiveSample(parked)
        advanceUntilIdle()
        coordinator.onLiveSample(parked)
        advanceUntilIdle()

        assertEquals(1, dao.inserted.size)
        assertEquals(15, poll)
        coVerify(atLeast = 1) { helperClient.cellStreamListen(false) }
    }

    @Test
    fun `auto capture gives up when the pack never completes`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        var poll = 0
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns 178L
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 12L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } answers {
            poll++
            CellStreamSnapshot(
                framesReceived = poll * 14,
                updatedAtElapsedMs = poll * 100L,
                cellsMv = IntArray(178) { if (it < 36) 3327 else 0 },
                tempsC = IntArray(12) { 16 },
                voltageFrames = poll * 12,
                voltageUpdatedAtElapsedMs = poll * 100L,
            )
        }

        val parked = parkedData(hvVoltage = 592)
        val dao = FakeCellSnapshotDao()
        val coordinator = newCoordinator(helperClient, dao, freshConditionReader = { parked })

        coordinator.onLiveSample(parked)
        advanceUntilIdle()
        coordinator.onLiveSample(parked)
        advanceUntilIdle()

        assertEquals(0, dao.inserted.size)
        assertEquals(12, poll)
        coVerify(atLeast = 1) { helperClient.cellStreamListen(false) }
    }

    @Test
    fun `auto capture with unknown declared count waits for whole pack sum before first reading`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        var poll = 0
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns null
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 12L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } answers {
            poll++
            val count = if (poll == 1) 36 else 178
            CellStreamSnapshot(
                framesReceived = poll * 14,
                updatedAtElapsedMs = poll * 100L,
                cellsMv = IntArray(count) { 3327 },
                tempsC = IntArray(12) { 16 },
                voltageFrames = poll * 12,
                voltageUpdatedAtElapsedMs = poll * 100L,
            )
        }

        val parked = parkedData(hvVoltage = 592)
        val dao = FakeCellSnapshotDao()
        val coordinator = newCoordinator(helperClient, dao, freshConditionReader = { parked })

        coordinator.onLiveSample(parked)
        advanceUntilIdle()
        coordinator.onLiveSample(parked)
        advanceUntilIdle()

        assertEquals(1, dao.inserted.size)
        assertEquals(178, dao.inserted.single().cellCount)
        assertEquals(6, poll)
    }

    @Test
    fun `auto capture with unknown declared count waits for hvVoltage before counting a pass`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        val initial = parkedData().copy(hvVoltage = null)
        val withHv = parkedData(hvVoltage = 592)
        val dao = FakeCellSnapshotDao()
        val coordinator = newCoordinator(helperClient, dao, freshConditionReader = { withHv })
        var poll = 0
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns null
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 12L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } answers {
            poll++
            // Deliver hvVoltage on poll 3 once the full pack has arrived.
            if (poll == 3) coordinator.onLiveSample(withHv)
            val count = when (poll) { 1 -> 36; 2 -> 72; else -> 178 }
            CellStreamSnapshot(
                framesReceived = poll * 14,
                updatedAtElapsedMs = poll * 100L,
                cellsMv = IntArray(count) { 3327 },
                tempsC = IntArray(12) { 16 },
                voltageFrames = poll * 12,
                voltageUpdatedAtElapsedMs = poll * 100L,
            )
        }

        coordinator.onLiveSample(initial)
        advanceUntilIdle()
        coordinator.onLiveSample(initial)
        advanceUntilIdle()

        assertEquals(1, dao.inserted.size)
        assertEquals(178, dao.inserted.single().cellCount)
        assertEquals(9, poll)
    }

    @Test
    fun `I4 honestSinceMs resets while window is open so WARM does not trigger immediately on park`() = runTest {
        var elapsedMs = 1_000L
        var poll = 0
        var latestCondition = parkedData(batTemp = 2)
        val helperClient = mockk<HelperClient>(relaxed = true)
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns 10L
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 4L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } answers {
            poll++
            CellStreamSnapshot(
                framesReceived = poll * 10,
                updatedAtElapsedMs = elapsedMs + poll,
                cellsMv = IntArray(10) { 3300 },
                tempsC = IntArray(4) { 10 },
                voltageFrames = poll * 8,
                voltageUpdatedAtElapsedMs = elapsedMs + poll,
            )
        }

        val dao = FakeCellSnapshotDao()
        val coordinator = newCoordinator(
            helperClient = helperClient,
            dao = dao,
            freshConditionReader = { latestCondition },
            clock = { elapsedMs },
        )

        coordinator.onLiveSample(latestCondition)
        advanceUntilIdle()
        coordinator.onLiveSample(latestCondition)
        advanceUntilIdle()
        assertEquals(1, dao.inserted.count { it.slot == AutoSnapshotSlot.REST.name })

        coordinator.openWindow()
        runCurrent()

        elapsedMs += 600_000L
        val driving = parkedData(batTemp = 6, speed = 40, gear = 4)
        latestCondition = driving
        coordinator.onLiveSample(driving)
        runCurrent()

        elapsedMs += 1_000L
        val parkedWarm = parkedData(batTemp = 10, speed = 0, gear = 1)
        latestCondition = parkedWarm
        coordinator.onLiveSample(parkedWarm)
        runCurrent()
        coordinator.closeWindow()
        runCurrent()

        coordinator.onLiveSample(parkedWarm)
        advanceTimeBy(100L)
        runCurrent()

        assertEquals(0, dao.inserted.count { it.slot == AutoSnapshotSlot.WARM.name })
    }

    @Test
    fun `manual snapshot aborts when freshConditionReader reports driving before closeWindow`() = runTest {
        val helperClient = mockk<HelperClient>(relaxed = true)
        var poll = 0
        coEvery { helperClient.cellStreamListen(any()) } returns CellListenResult(CellListenResult.STATUS_OK)
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5) } returns 10L
        coEvery { helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5) } returns 4L
        coEvery { helperClient.cellStreamSnapshot(any(), any()) } answers {
            poll++
            CellStreamSnapshot(
                framesReceived = poll * 10,
                updatedAtElapsedMs = poll * 100L,
                cellsMv = IntArray(10) { 3300 },
                tempsC = IntArray(4) { 15 },
                voltageFrames = poll * 8,
                voltageUpdatedAtElapsedMs = poll * 100L,
            )
        }

        val dao = FakeCellSnapshotDao()
        var freshCondition = parkedData()
        val coordinator = newCoordinator(
            helperClient = helperClient,
            dao = dao,
            freshConditionReader = { freshCondition },
        )

        coordinator.onLiveSample(parkedData())
        advanceUntilIdle()

        coordinator.openWindow()
        runCurrent()
        assertTrue(coordinator.live.value is CellLiveState.Live)

        freshCondition = parkedData(speed = 20, gear = 4)
        coordinator.closeWindow()
        advanceUntilIdle()

        assertEquals(0, dao.inserted.size)
    }

    @Test
    fun `I5 DailyBatteryRecorder updates BatteryHealthRepository SoH cache`() = runTest {
        val batteryDao = FakeReactiveBatterySnapshotDao()
        val dailyDao = FakeDailyBatterySnapshotDao(batteryDao)
        val healthRepo = BatteryHealthRepository(batteryDao)
        assertNull(healthRepo.getLastSoh())

        val nowMs = 1_766_050_000_000L
        val vehicleApi = FakeVehicleApi(
            BatteryReading(
                sohPercent = 96.0f,
                socPercent = 60f,
                lifetimeKwh = 1000f,
                lifetimeMileageKm = 5000f,
                voltage12v = 12.7f,
                readAtMs = nowMs,
            ),
        )
        val recorder = DailyBatteryRecorder(
            batterySnapshotDao = batteryDao,
            dailyDao = dailyDao,
            vehicleApi = vehicleApi,
            batteryHealthRepository = healthRepo,
            ioScope = backgroundScope,
        )

        recorder.onSample(diParsData(soc = 60, voltage12v = 12.7, mileage = 5000.0), nowMs = nowMs)
        advanceUntilIdle()

        assertEquals(96.0, healthRepo.getLastSoh() ?: Double.NaN, 1e-6)
    }

    @Test
    fun `N2 ChargesViewModel updates v12DailySeries reactively when new snapshot is emitted`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)
        try {
            val day1 = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 16, 12, 0, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
            val day2 = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 17, 12, 0, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
            val day3 = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 18, 12, 0, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis

            val batteryDao = FakeReactiveBatterySnapshotDao(
                listOf(
                    BatterySnapshotEntity(id = 2, timestamp = day2, socStart = 50, socEnd = 50, kwhCharged = 0.0, voltage12v = 12.6),
                    BatterySnapshotEntity(id = 1, timestamp = day1, socStart = 50, socEnd = 50, kwhCharged = 0.0, voltage12v = 12.7),
                ),
            )
            val chargeRepo = mockk<ChargeRepository>(relaxed = true) {
                coEvery { getChargesByDateRange(any(), any()) } returns flowOf(emptyList())
                coEvery { hasLegacyCharges() } returns false
            }
            val settingsRepo = mockk<SettingsRepository>(relaxed = true) {
                coEvery { getCurrencySymbol() } returns "BYN"
                coEvery { getBatteryCapacity() } returns 72.9
            }
            val batteryStateRepo = mockk<BatteryStateRepository>(relaxed = true) {
                coEvery { refresh() } returns BatteryState(null, null, null, null, autoserviceAvailable = false)
            }
            val costCalc = mockk<CostCalculator>(relaxed = true) {
                coEvery { schedule() } returns TariffSchedule(emptyList())
            }

            val vm = ChargesViewModel(
                appContext = ApplicationProvider.getApplicationContext<Context>(),
                chargeRepository = chargeRepo,
                batterySnapshotDao = batteryDao,
                settingsRepository = settingsRepo,
                batteryStateRepository = batteryStateRepo,
                costCalculator = costCalc,
                computeDispatcher = testDispatcher,
            )
            advanceUntilIdle()
            assertEquals(listOf(12.7f, 12.6f), vm.uiState.value.v12DailySeries)

            batteryDao.snapshotsFlow.value = listOf(
                BatterySnapshotEntity(id = 3, timestamp = day3, socStart = 50, socEnd = 50, kwhCharged = 0.0, voltage12v = 12.2),
            ) + batteryDao.snapshotsFlow.value
            advanceUntilIdle()

            assertEquals(listOf(12.7f, 12.6f, 12.2f), vm.uiState.value.v12DailySeries)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `R3-M1 ChargesViewModel omits sohOdometerRange when edge SoH point lacks odometer`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)
        try {
            val day1 = noonMs(2026, Calendar.DECEMBER, 16)
            val day2 = noonMs(2026, Calendar.DECEMBER, 17)
            val day3 = noonMs(2026, Calendar.DECEMBER, 18)

            val batteryDao = FakeReactiveBatterySnapshotDao(
                listOf(
                    sohRow(id = 3, timestamp = day3, soh = 95.0, odometerKm = 15_000.0),
                    sohRow(id = 2, timestamp = day2, soh = 95.5, odometerKm = 12_000.0),
                    sohRow(id = 1, timestamp = day1, soh = 96.0, odometerKm = null),
                ),
            )
            val vm = newChargesViewModel(batteryDao, testDispatcher)
            advanceUntilIdle()

            assertEquals(listOf(96.0f, 95.5f, 95.0f), vm.uiState.value.sohSeries)
            assertNull(vm.uiState.value.sohOdometerRange)

            batteryDao.snapshotsFlow.value = listOf(
                sohRow(id = 3, timestamp = day3, soh = 95.0, odometerKm = 15_000.0),
                sohRow(id = 2, timestamp = day2, soh = 95.5, odometerKm = null),
                sohRow(id = 1, timestamp = day1, soh = 96.0, odometerKm = 10_000.0),
            )
            advanceUntilIdle()

            assertEquals(listOf(96.0f, 95.5f, 95.0f), vm.uiState.value.sohSeries)
            assertEquals(10_000.0 to 15_000.0, vm.uiState.value.sohOdometerRange)
        } finally {
            Dispatchers.resetMain()
        }
    }

}

private fun noonMs(year: Int, month: Int, day: Int): Long = Calendar.getInstance().apply {
    set(year, month, day, 12, 0, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis

private fun sohRow(id: Long, timestamp: Long, soh: Double, odometerKm: Double?): BatterySnapshotEntity =
    BatterySnapshotEntity(
        id = id,
        timestamp = timestamp,
        socStart = 50,
        socEnd = 50,
        kwhCharged = 0.0,
        sohPercent = soh,
        odometerKm = odometerKm,
    )

private fun newChargesViewModel(
    batteryDao: BatterySnapshotDao,
    computeDispatcher: CoroutineDispatcher,
): ChargesViewModel {
    val chargeRepo = mockk<ChargeRepository>(relaxed = true) {
        coEvery { getChargesByDateRange(any(), any()) } returns flowOf(emptyList())
        coEvery { hasLegacyCharges() } returns false
    }
    val settingsRepo = mockk<SettingsRepository>(relaxed = true) {
        coEvery { getCurrencySymbol() } returns "BYN"
        coEvery { getBatteryCapacity() } returns 72.9
    }
    val batteryStateRepo = mockk<BatteryStateRepository>(relaxed = true) {
        coEvery { refresh() } returns BatteryState(null, null, null, null, autoserviceAvailable = false)
    }
    val costCalc = mockk<CostCalculator>(relaxed = true) {
        coEvery { schedule() } returns TariffSchedule(emptyList())
    }
    return ChargesViewModel(
        appContext = ApplicationProvider.getApplicationContext<Context>(),
        chargeRepository = chargeRepo,
        batterySnapshotDao = batteryDao,
        settingsRepository = settingsRepo,
        batteryStateRepository = batteryStateRepo,
        costCalculator = costCalc,
        computeDispatcher = computeDispatcher,
    )
}
