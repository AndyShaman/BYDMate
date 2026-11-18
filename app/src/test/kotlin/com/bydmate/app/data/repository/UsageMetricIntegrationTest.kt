package com.bydmate.app.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.usage.UsageMetric
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class UsageMetricIntegrationTest {
    @Test fun `native observations persist measured fuel at close`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var time = 1_000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { time }, { time + 100_000 }, backgroundScope)
            repo.startRun()
            val leg = repo.openNative(500, 101_000)
            val initial = diParsData(powerState = 2, mileage = 1000.0).copy(fuelTotalL = 10.0)
            repo.sample(TimedSnapshot(initial, time, time + 100_000))
            time += 1000
            repo.sample(TimedSnapshot(initial.copy(mileage = 1000.01, fuelTotalL = 10.1), time, time + 100_000))
            repo.closeNative(101_000, time + 100_000)
            assertEquals(0.1, db.usageCheckpointDao().get(leg.driveId, leg.legId)!!.fuelKnownSubtotal!!, 0.000001)
            repo.stopRun()
        } finally { db.close() }
    }
    @Test fun `missing fuel does not erase electric and drive contains separate legs`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var time = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { time }, { time + 100_000 }, backgroundScope)
            repo.startRun()
            val first = repo.openNative(500, 101_000)
            val data = diParsData(powerState = 2, mileage = 1000.0).copy(fuelTotalL = null, totalElecConsumption = 10.0)
            repo.sample(TimedSnapshot(data, time, time + 100_000))
            time += 1000
            repo.sample(TimedSnapshot(data.copy(mileage = 1000.01, totalElecConsumption = 10.2), time, time + 100_000))
            repo.closeNative(101_000, time + 100_000)
            time += 1000
            val second = repo.openNative(500, time + 100_000)
            repo.sample(TimedSnapshot(data.copy(totalElecConsumption = 10.2), time, time + 100_000))
            time += 1000
            repo.sample(TimedSnapshot(data.copy(mileage = 1000.01, totalElecConsumption = 10.5), time, time + 100_000))
            val live = repo.state.value.live!!
            assertEquals(setOf(first.legId, second.legId), live.legs.map { it.checkpoint.legId }.toSet())
            assertEquals(second.legId, live.currentLeg!!.legId)
            assertEquals(0.3, live.currentLeg!!.electricity.amount, 0.000001)
            assertEquals(0.5, live.drive.electricity.amount, 0.000001)
            assertEquals(false, live.drive.fuel.amountKnown)
            repo.stopRun()
            assertEquals(null, repo.state.value.live!!.currentLeg)
        } finally { db.close() }
    }

    @Test fun `restart keeps subtotal and does not bridge counter gap`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var time = 1000L
            val profiles = UsageProfileRepository(db)
            fun repository() = AdaptiveUsageRepository(db, profiles, { "install" }, { time }, { time + 100_000 }, backgroundScope)
            val data = diParsData(powerState = 2, mileage = 1000.0).copy(fuelTotalL = 10.0)
            val first = repository(); first.startRun()
            val leg = first.openNative(500, 101_000)
            first.sample(TimedSnapshot(data, time, time + 100_000))
            time += 1000
            first.sample(TimedSnapshot(data.copy(mileage = 1000.01, fuelTotalL = 10.1), time, time + 100_000))
            first.stopRun()
            time += 1000
            val second = repository(); second.startRun()
            assertEquals(leg.legId, second.openNative(500, 101_000, true).legId)
            second.sample(TimedSnapshot(data.copy(mileage = 1001.0, fuelTotalL = 12.0), time, time + 100_000))
            time += 1000
            second.sample(TimedSnapshot(data.copy(mileage = 1001.01, fuelTotalL = 12.2), time, time + 100_000))
            second.closeNative(101_000, time + 100_000)
            val row = db.usageCheckpointDao().get(leg.driveId, leg.legId)!!
            assertEquals(0.3, row.fuelKnownSubtotal!!, 0.000001)
            assertEquals(true, row.fuelMissingInterval)
            second.stopRun()
        } finally { db.close() }
    }

    @Test fun `missing wall time cannot bridge counters and diagnostics stay intact`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var time = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { time }, { time + 100_000 }, backgroundScope)
            repo.startRun(); val leg = repo.openNative(500, 101_000)
            val data = diParsData(powerState = 2, mileage = 1000.0).copy(fuelTotalL = 10.0, engineRpm = 0)
            repo.sample(TimedSnapshot(data, time, time + 100_000))
            time += 1000; repo.sample(TimedSnapshot(data.copy(fuelTotalL = 10.1), time, time + 100_000))
            time += 1000; repo.sample(TimedSnapshot(data.copy(fuelTotalL = 11.0), time, null))
            assertEquals(true, repo.state.value.live!!.drive.fuel.hasUnknown)
            assertEquals(true, repo.state.value.live!!.drive.distanceHasUnknown)
            time += 1000; repo.sample(TimedSnapshot(data.copy(fuelTotalL = 12.0), time, time + 100_000))
            time += 1000; repo.sample(TimedSnapshot(data.copy(fuelTotalL = 12.2), time, time + 100_000))
            repo.closeNative(101_000, time + 100_000)
            val row = db.usageCheckpointDao().get(leg.driveId, leg.legId)!!
            assertEquals(0.3, row.fuelKnownSubtotal!!, 0.000001)
            assertEquals(true, row.fuelMissingInterval)
            assertEquals(5, row.freshFuelCount)
            assertEquals(5, row.freshRpmCount)
            repo.stopRun()
        } finally { db.close() }
    }

    @Test fun `known zero and unmatched fuel remain distinct`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var time = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { time }, { time + 100_000 }, backgroundScope)
            repo.startRun(); val leg = repo.openNative(500, 101_000)
            val data = diParsData(powerState = 2, mileage = 1000.0).copy(fuelTotalL = 10.0)
            repo.sample(TimedSnapshot(data, time, time + 100_000))
            time += 1000; repo.sample(TimedSnapshot(data.copy(mileage = 1000.01), time, time + 100_000))
            assertEquals(true, repo.state.value.live!!.currentLeg!!.fuel.amountKnown)
            assertEquals(0.0, repo.state.value.live!!.currentLeg!!.fuel.amount, 0.0)
            time += 1000; repo.sample(TimedSnapshot(data.copy(mileage = null, fuelTotalL = 10.2), time, time + 100_000))
            repo.closeNative(101_000, time + 100_000)
            val row = db.usageCheckpointDao().get(leg.driveId, leg.legId)!!
            assertEquals(0.2, row.fuelKnownSubtotal!!, 0.000001)
            assertEquals(0.0, row.fuelDistanceMatchedAmount!!, 0.0)
            assertEquals(0.01, row.fuelCoveredKm!!, 0.000001)
            assertEquals(true, row.fuelMissingInterval)
            repo.stopRun()
        } finally { db.close() }
    }

    @Test fun `synthetic unsampled final leg has no measured drive end`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var time = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { time }, { time + 100_000 }, backgroundScope)
            val data = diParsData(powerState = 2, mileage = 1000.0).copy(fuelTotalL = 10.0)
            repo.startRun()
            repo.openNative(500, 101_000)
            repo.sample(TimedSnapshot(data, time, time + 100_000))
            time += 1000
            repo.sample(TimedSnapshot(data.copy(fuelTotalL = 10.1), time, time + 100_000))
            repo.closeNative(101_000, 102_000)
            repo.openNative(500, 103_000)
            repo.closeNative(103_000, 104_000)
            repo.closeDrive(500, 104_000)
            val current = HybridUsageRepository(db).currentDrive(repo.state.value.live!!, time)!!
            assertEquals(102_000L, current.observedThroughMs)
            assertEquals(104_000L, current.recordedThroughMs)
            assertEquals(null, current.completedAtMs)
            assertEquals(true, current.wholeDrive.metrics.getValue(UsageMetric.FUEL).hasUnknown)
            repo.stopRun()
        } finally { db.close() }
    }

    @Test fun `synthetic restart restores closed legs alongside recovered active leg cut`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var time = 1000L
            val profiles = UsageProfileRepository(db)
            fun repository() = AdaptiveUsageRepository(db, profiles, { "install" }, { time }, { time + 100_000 }, backgroundScope)
            val data = diParsData(powerState = 2, mileage = 1000.0).copy(fuelTotalL = 10.0)
            val first = repository(); first.startRun()
            val closed = first.openNative(500, 101_000)
            first.sample(TimedSnapshot(data, time, time + 100_000))
            time += 1000; first.sample(TimedSnapshot(data.copy(fuelTotalL = 10.1), time, time + 100_000))
            first.closeNative(101_000, time + 100_000)
            time += 1000; val active = first.openNative(500, time + 100_000)
            first.sample(TimedSnapshot(data.copy(fuelTotalL = 10.1), time, time + 100_000))
            time += 1000; first.sample(TimedSnapshot(data.copy(fuelTotalL = 10.3), time, time + 100_000))
            first.stopRun(); time += 1000
            val saved = db.usageCheckpointDao().get(active.driveId, active.legId)!!
            val resumed = repository(); resumed.startRun(); resumed.openNative(500, 103_000, true)
            assertEquals(null, HybridUsageRepository(db).currentDrive(resumed.state.value.live!!, time)!!.cut)
            resumed.sample(TimedSnapshot(data.copy(fuelTotalL = 12.0), time, time + 100_000))
            val live = resumed.state.value.live!!
            assertEquals(setOf(closed.legId, active.legId), live.legs.map { it.checkpoint.legId }.toSet())
            assertEquals(0.3, live.drive.fuel.amount, 0.000001)
            assertEquals(0.2, live.currentLeg!!.fuel.amount, 0.000001)
            val result = HybridUsageRepository(db).currentDrive(live, time)!!
            val cut = result.cut!!
            assertEquals(saved.frameWriterId, cut.checkpoint.frameBaseWriterId)
            assertEquals(saved.frameRevision, cut.checkpoint.frameBaseRevision)
            assertEquals(0.3, result.wholeDrive.metrics.getValue(UsageMetric.FUEL).amount, 0.000001)
            assertEquals(0.2, result.currentLeg!!.metrics.getValue(UsageMetric.FUEL).amount, 0.000001)
            assertEquals(true, result.currentLeg.metrics.getValue(UsageMetric.FUEL).hasUnknown)
            resumed.stopRun()
        } finally { db.close() }
    }

}
