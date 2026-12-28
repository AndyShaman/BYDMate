package com.bydmate.app.data.remote

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.IdleDrainEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX03InsightsParityTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var settings: SettingsRepository

    private class QueryCountingTripDao(private val delegate: TripDao) : TripDao by delegate {
        val getAllSnapshotCalls = AtomicInteger(0)
        val getInRangeCalls = AtomicInteger(0)
        val rowsReturned = AtomicInteger(0)

        override suspend fun getAllSnapshot(): List<TripEntity> {
            getAllSnapshotCalls.incrementAndGet()
            return delegate.getAllSnapshot().also { rowsReturned.addAndGet(it.size) }
        }

        override suspend fun getInRangeSnapshot(from: Long, to: Long): List<TripEntity> {
            getInRangeCalls.incrementAndGet()
            return delegate.getInRangeSnapshot(from, to).also { rowsReturned.addAndGet(it.size) }
        }
    }

    private class QueryCountingIdleDrainDao(private val delegate: IdleDrainDao) : IdleDrainDao by delegate {
        val getSinceCalls = AtomicInteger(0)
        val aggregateCalls = AtomicInteger(0)

        override suspend fun getSince(since: Long): List<IdleDrainEntity> {
            getSinceCalls.incrementAndGet()
            return delegate.getSince(since)
        }

        override suspend fun getKwhSince(since: Long): Double {
            aggregateCalls.incrementAndGet()
            return delegate.getKwhSince(since)
        }

        override suspend fun getHoursSince(since: Long): Double {
            aggregateCalls.incrementAndGet()
            return delegate.getHoursSince(since)
        }

        override suspend fun getKwhBetween(from: Long, to: Long): Double {
            aggregateCalls.incrementAndGet()
            return delegate.getKwhBetween(from, to)
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        LocalePreferences(context).setLanguage("ru")
        context.getSharedPreferences("insights_cache", Context.MODE_PRIVATE).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        settings = SettingsRepository(db.settingsDao(), LocalePreferences(context))
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `refresh(7) runs single range trip query and single idleDrain query with exact metric parity`() = runBlocking {
        val now = System.currentTimeMillis()
        val hour = 3_600_000L
        val day = 24L * hour

        // 100 old trips (outside 14-day window) — must never be loaded by refresh(7).
        for (i in 1..100) {
            db.tripDao().insert(
                TripEntity(startTs = now - (30 + i) * day, distanceKm = 25.0, kwhConsumed = 4.5, kwhPer100km = 18.0, cost = 1.0)
            )
        }
        // 6 recent trips (within last 7 days) + 6 previous trips (days 8..13).
        for (i in 1..6) {
            db.tripDao().insert(
                TripEntity(startTs = now - i * 12 * hour, distanceKm = if (i == 1) 3.0 else 20.0, kwhConsumed = if (i == 1) 0.6 else 3.2, kwhPer100km = if (i == 1) 20.0 else 16.0, cost = 0.8, avgSpeedKmh = 40.0)
            )
            db.tripDao().insert(
                TripEntity(startTs = now - 7 * day - i * 12 * hour, distanceKm = 20.0, kwhConsumed = 3.6, kwhPer100km = 18.0, cost = 0.9, avgSpeedKmh = 35.0)
            )
        }
        // Idle drains in both current and previous windows.
        db.idleDrainDao().insert(IdleDrainEntity(startTs = now - 2 * day, endTs = now - 2 * day + 2 * hour, kwhConsumed = 1.2))
        db.idleDrainDao().insert(IdleDrainEntity(startTs = now - 9 * day, endTs = now - 9 * day + 2 * hour, kwhConsumed = 0.8))
        db.chargeDao().insert(ChargeEntity(startTs = now - 3 * day, endTs = now - 3 * day + hour, type = "AC", kwhCharged = 25.0, cost = 6.25, status = "COMPLETED"))

        val tripDao = QueryCountingTripDao(db.tripDao())
        val idleDao = QueryCountingIdleDrainDao(db.idleDrainDao())
        val manager = InsightsManager(
            context = context,
            openRouterClient = mockk(relaxed = true),
            tripDao = tripDao,
            idleDrainDao = idleDao,
            chargeDao = db.chargeDao(),
            settingsRepository = settings,
            localePreferences = LocalePreferences(context),
        )

        val insight = manager.refresh(7)
        assertNotNull(insight)
        assertEquals("Must not call full-table getAllSnapshot()", 0, tripDao.getAllSnapshotCalls.get())
        assertEquals("Must query trip range exactly once", 1, tripDao.getInRangeCalls.get())
        assertEquals("Only the 12 in-range trips should be materialized", 12, tripDao.rowsReturned.get())
        assertEquals("Must query idle drains exactly once", 1, idleDao.getSinceCalls.get())
        assertEquals("Must not issue redundant idle aggregate queries", 0, idleDao.aggregateCalls.get())

        val byKind = insight!!.dynamics.associateBy { it.kind }
        assertTrue(byKind.containsKey("consumption"))
        assertTrue(byKind.containsKey("trips"))
        assertTrue(byKind.containsKey("short_trips"))
        assertTrue(byKind.containsKey("avg_distance"))
        assertTrue(byKind.containsKey("idle"))
        assertTrue(byKind.containsKey("night_idle"))
        // Idle changePct: (1.2 - 0.8) / 0.8 * 100 = +50.0%
        assertEquals(50.0, byKind["idle"]!!.changePct!!, 1e-6)
        // Recent avg cons: (0.6 + 5*3.2) / (3.0 + 5*20.0) * 100 = 16.6 / 103 * 100; prev = 18.0
        val expectedRecentCons = 16.6 / 103.0 * 100.0
        val expectedConsPct = (expectedRecentCons - 18.0) / 18.0 * 100.0
        assertEquals(expectedConsPct, byKind["consumption"]!!.changePct!!, 1e-6)
    }
}
