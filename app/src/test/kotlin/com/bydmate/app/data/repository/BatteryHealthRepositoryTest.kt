package com.bydmate.app.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.BatterySnapshotEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BatteryHealthRepositoryTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `getLastSoh recovers last valid in-range SoH on cold start past null and out-of-range snapshots`() = runBlocking {
        val dao = db.batterySnapshotDao()
        dao.insert(
            BatterySnapshotEntity(
                timestamp = 1_000L,
                socStart = 20,
                socEnd = 80,
                kwhCharged = 40.0,
                sohPercent = 90.0,
            )
        )
        dao.insert(
            BatterySnapshotEntity(
                timestamp = 2_000L,
                socStart = 25,
                socEnd = 85,
                kwhCharged = 40.0,
                sohPercent = null,
            )
        )

        val coldStartRepo = BatteryHealthRepository(dao)
        val recovered = coldStartRepo.getLastSoh()
        assertNotNull("getLastSoh must recover 90.0 past newer null snapshot", recovered)
        assertEquals(90.0, recovered!!, 1e-6)

        dao.insert(
            BatterySnapshotEntity(
                timestamp = 3_000L,
                socStart = 30,
                socEnd = 90,
                kwhCharged = 40.0,
                sohPercent = 12.0,
            )
        )
        dao.insert(
            BatterySnapshotEntity(
                timestamp = 4_000L,
                socStart = 30,
                socEnd = 90,
                kwhCharged = 40.0,
                sohPercent = 150.0,
            )
        )

        val afterOutOfRangeRepo = BatteryHealthRepository(dao)
        val stillValid = afterOutOfRangeRepo.getLastSoh()
        assertNotNull(stillValid)
        assertEquals(90.0, stillValid!!, 1e-6)
    }

    @Test
    fun `resolveSohPercent rejects out-of-range live SoH and falls back to getLastSoh`() = runBlocking {
        val dao = db.batterySnapshotDao()
        dao.insert(
            BatterySnapshotEntity(
                timestamp = 1_000L,
                socStart = 20,
                socEnd = 80,
                kwhCharged = 40.0,
                sohPercent = 90.0,
            )
        )
        val repo = BatteryHealthRepository(dao)

        assertEquals(90.0, repo.resolveSohPercent(liveSohPercent = 12.0)!!, 1e-6)
        assertEquals(90.0, repo.resolveSohPercent(liveSohPercent = 150.0)!!, 1e-6)
        assertEquals(90.0, repo.resolveSohPercent(liveSohPercent = null)!!, 1e-6)
        assertEquals(94.5, repo.resolveSohPercent(liveSohPercent = 94.5)!!, 1e-6)
    }
}
