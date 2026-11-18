package com.bydmate.app.data.trips

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.EnergyDataDeadDetector
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.AdaptiveUsageRepository
import com.bydmate.app.data.repository.UsageProfileRepository
import com.bydmate.app.data.usage.UsageLegIdentity
import com.bydmate.app.data.usage.UsageTripWriter
import io.mockk.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TripRecorderRoomHandoffTest {
    @Test fun `native finalization resolves a synthetic expired gap`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val profile = "00000000-0000-0000-0000-000000000001"
            UsageProfileRepository(db).save(com.bydmate.app.data.repository.UsageProfile(profile, "install", 1, true, null, null, null, null, null, null, com.bydmate.app.data.repository.UsageConditions.AUTO))
            db.usageCoverageGapDao().insert(com.bydmate.app.data.local.entity.UsageCoverageGapEntity("g", profile, "drive", 1000, 11000, 7, "checkpoint_expired", legId = "leg", recordingSource = "native", installationId = "install"))
            var now = 1000L
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
            val writer = UsageTripWriter(db) { "install" }
            val recorder = TripRecorder(db.tripDao(), state, mockk<EnergyDataReader> { every { isAvailable() } returns false },
                mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { now }, { VehicleKind.HYBRID }, { writer.insert(it) })
            val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60).copy(fuelTotalL = 10.0, mileageHevKm = 4)
            recorder.consume(on)
            now = 11000; recorder.consume(on.copy(mileage = 1010.0, fuelTotalL = 11.0, mileageHevKm = 6))
            now = 102000
            val off = on.copy(powerState = 0, mileage = 1010.0, fuelTotalL = 11.0, mileageHevKm = 6)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_expired_gap BEFORE UPDATE ON usage_coverage_gaps BEGIN SELECT RAISE(ABORT, 'injected'); END")
            try { recorder.consume(off); fail("expected failure") } catch (_: android.database.SQLException) { }
            assertTrue(db.tripDao().getAllSnapshot().isEmpty())
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_expired_gap")
            recorder.consume(off)
            assertEquals(2L, db.usageCoverageGapDao().forDrive("drive").single().affectedMetrics)
        } finally { db.close() }
    }
    @Test fun `native finalization transfers fuel after checkpoint close`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            var now = 1000L
            val repo = AdaptiveUsageRepository(db, UsageProfileRepository(db), { "install" }, { now }, { now }, backgroundScope)
            repo.startRun()
            val state = mockk<LastStateDao>(relaxed = true)
            coEvery { state.openTrip(any(), any(), any(), any(), any(), any()) } returns 1
            val writer = UsageTripWriter(db) { "install" }
            val recorder = TripRecorder(db.tripDao(), state, mockk<EnergyDataReader> { every { isAvailable() } returns false },
                mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { now }, { VehicleKind.HYBRID },
                writeHybridTrip = { writer.insert(it) })
            var leg: UsageLegIdentity? = null
            val hooks = object : TripRecorder.UsageHooks {
                override suspend fun open(startMs: Long, resumed: Boolean) = repo.openNative(500, startMs).also { leg = it }
                override suspend fun close(startMs: Long, endMs: Long) { repo.closeNative(startMs, endMs) }
            }
            val on = diParsData(powerState = 2, mileage = 1000.0, soc = 60).copy(fuelTotalL = 10.0)
            recorder.consume(on, hooks)
            now = 11_000; recorder.consume(on.copy(mileage = 1010.0, fuelTotalL = 11.0), hooks)
            now = 102_000
            val off = on.copy(powerState = 0, mileage = 1010.0, fuelTotalL = 11.0)
            db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_native_handoff BEFORE UPDATE ON usage_checkpoints WHEN NEW.fuel_ownership = 'TRIP' BEGIN SELECT RAISE(ABORT, 'injected'); END")
            try {
                recorder.consume(off, hooks)
                fail("handoff failure must propagate")
            } catch (_: android.database.sqlite.SQLiteException) { }
            assertTrue(db.tripDao().getAllSnapshot().isEmpty())
            val beforeRetry = db.usageCheckpointDao().get(leg!!.driveId, leg!!.legId)!!
            assertEquals("UNKNOWN", beforeRetry.fuelOwnership)
            assertNull(beforeRetry.fuelOwningTripId)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_native_handoff")
            recorder.consume(off, hooks)
            val row = db.tripDao().getAllSnapshot().single()
            val cp = db.usageCheckpointDao().get(leg!!.driveId, leg!!.legId)!!
            assertEquals(1.0, row.fuelLiters!!, 0.0)
            assertEquals(10.0, row.fuelCoveredKm!!, 0.0)
            assertEquals(1.0, row.fuelDistanceMatchedAmount!!, 0.0)
            assertEquals(10_000L, row.fuelCoveredMs)
            assertEquals("TRIP", cp.fuelOwnership)
            assertEquals(row.id, cp.fuelOwningTripId)
            repo.stopRun()
        } finally { db.close() }
    }
}
