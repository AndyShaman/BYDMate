package com.bydmate.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripTombstoneEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.kindMonitor
import com.bydmate.app.data.repository.LastSessionRepository
import com.bydmate.app.data.repository.OdometerMarks
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.domain.cost.CostCalculator
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX03HistoryImporterPerfParityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var settings: SettingsRepository
    private lateinit var tripRepo: TripRepository
    private lateinit var energyReader: EnergyDataReader

    private val nowSec = System.currentTimeMillis() / 1000L
    private val baseSec = nowSec - 60L * 86_400L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        settings = SettingsRepository(db.settingsDao(), LocalePreferences(context))
        tripRepo = TripRepository(db.tripDao(), db.tripPointDao(), db.tripTombstoneDao(), db)
        energyReader = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun importer(odoMarks: OdometerMarks = OdometerMarks(context)): HistoryImporter =
        HistoryImporter(
            context = context,
            energyDataReader = energyReader,
            tripRepository = tripRepo,
            tripDao = db.tripDao(),
            tripPointDao = db.tripPointDao(),
            idleDrainDao = db.idleDrainDao(),
            settingsRepository = settings,
            lastSessionRepository = LastSessionRepository(context),
            tripTombstoneDao = db.tripTombstoneDao(),
            costCalculator = CostCalculator(db.tariffPeriodDao(), db.chargeDao(), db.tripDao(), settings, db),
            odometerMarks = odoMarks,
            vehicleKind = kindMonitor(VehicleKind.EV),
            counterSnapshotDao = db.counterSnapshotDao(),
            counterSnapshotWriter = mockk(relaxed = true),
            lastStateDao = db.lastStateDao(),
            appDatabase = db,
        )

    private fun rec(id: Long, startSec: Long, kwh: Double = 3.0) = BydTripRecord(
        id = id,
        startTimestamp = startSec,
        endTimestamp = startSec + 1200L,
        duration = 1200L,
        tripKm = 18.0,
        electricityKwh = kwh,
    )

    @Test
    fun `steady-state fast path avoids full readTripsSince(0) when source summary is monotonic`() = runBlocking {
        for (i in 1L..50L) {
            val s = baseSec + i * 3600L
            db.tripDao().insert(
                TripEntity(startTs = s * 1000L, endTs = (s + 1200L) * 1000L, distanceKm = 18.0, kwhConsumed = 3.0, source = "energydata", bydId = i)
            )
        }
        val watermark = baseSec + 50L * 3600L
        settings.setLastEnergyImportTs(watermark)
        val newRec = rec(51L, watermark + 3600L)

        every { energyReader.peekSourceChanged(any()) } returns true
        coEvery { energyReader.readSourceSummary() } returns EnergyDataSummary(
            count = 51,
            maxId = 51L,
            minStartTimestamp = baseSec + 3600L,
        )
        coEvery { energyReader.readTripsSince(watermark) } returns listOf(newRec)

        val res = importer().syncFromEnergyData()

        assertEquals(1, res.trips)
        assertFalse(settings.isEnergyIdsRecycled())
        coVerify(exactly = 0) { energyReader.readTripsSince(0L) }
        assertEquals(51, db.tripDao().getCount())
    }

    @Test
    fun `fast path falls back and catches #348 when MAX(_id) went backward`() = runBlocking {
        for (i in 1L..40L) {
            val s = baseSec - 100L * 86_400L + i * 3600L
            db.tripDao().insert(
                TripEntity(startTs = s * 1000L, endTs = (s + 1200L) * 1000L, distanceKm = 15.0, kwhConsumed = 2.5, source = "energydata", bydId = i)
            )
        }
        val recreated = (1L..10L).map { rec(it, baseSec + it * 3600L) }
        val watermark = recreated[8].startTimestamp
        settings.setLastEnergyImportTs(watermark)

        every { energyReader.peekSourceChanged(any()) } returns true
        coEvery { energyReader.readSourceSummary() } returns EnergyDataSummary(
            count = 10,
            maxId = 10L,
            minStartTimestamp = recreated.first().startTimestamp,
        )
        coEvery { energyReader.readTripsSince(0L) } returns recreated

        val res = importer().syncFromEnergyData()

        assertEquals(10, res.trips)
        assertTrue(settings.isEnergyIdsRecycled())
        coVerify(exactly = 1) { energyReader.readTripsSince(0L) }
        assertEquals(50, db.tripDao().getCount())
    }

    @Test
    fun `fast path falls back and catches #348 when minStartTimestamp jumped forward`() = runBlocking {
        // Old ids 1..10 from before reset + ids 11..25 already imported from recreated source.
        for (i in 1L..10L) {
            val s = baseSec - 100L * 86_400L + i * 3600L
            db.tripDao().insert(
                TripEntity(startTs = s * 1000L, endTs = (s + 1200L) * 1000L, distanceKm = 15.0, kwhConsumed = 2.5, source = "energydata", bydId = i)
            )
        }
        val recreated = (1L..26L).map { rec(it, baseSec + it * 3600L) }
        for (i in 11..25) {
            val r = recreated[i - 1]
            db.tripDao().insert(
                TripEntity(startTs = r.startTimestamp * 1000L, endTs = r.endTimestamp * 1000L, distanceKm = 18.0, kwhConsumed = 3.0, source = "energydata", bydId = r.id)
            )
        }
        val watermark = recreated[24].startTimestamp
        settings.setLastEnergyImportTs(watermark)

        every { energyReader.peekSourceChanged(any()) } returns true
        coEvery { energyReader.readSourceSummary() } returns EnergyDataSummary(
            count = 26,
            maxId = 26L,
            minStartTimestamp = recreated.first().startTimestamp,
        )
        coEvery { energyReader.readTripsSince(0L) } returns recreated

        val res = importer().syncFromEnergyData()

        // Must import missing 1..10 plus new 26 = 11 trips.
        assertEquals(11, res.trips)
        assertTrue(settings.isEnergyIdsRecycled())
        coVerify(exactly = 1) { energyReader.readTripsSince(0L) }
    }

    @Test
    fun `deduplicateWithExisting matches live trips once via binary search and inserts unmatched`() = runBlocking {
        val t1 = baseSec + 10_000L
        val t2 = baseSec + 50_000L
        val live1Id = db.tripDao().insert(TripEntity(startTs = t1 * 1000L + 60_000L, distanceKm = 10.0, kwhConsumed = 1.5, socStart = 80, socEnd = 70, source = "live"))
        db.tripTombstoneDao().insert(TripTombstoneEntity(bydId = 3L, startTs = t2 * 1000L))

        val records = listOf(
            rec(1L, t1, kwh = 3.2),
            rec(2L, t1 + 120L, kwh = 3.4), // within ±5 min of live1, must NOT overwrite live1 a second time
            rec(3L, t2, kwh = 2.9),        // tombstoned -> skipped
            rec(4L, t2 + 10_000L, kwh = 4.1),
        )
        coEvery { energyReader.readTrips() } returns records

        importer().deduplicateWithExisting()

        val all = db.tripDao().getAllSnapshot()
        assertEquals(3, all.size)
        val merged = db.tripDao().getById(live1Id)!!
        assertEquals(1L, merged.bydId)
        assertEquals(3.2, merged.kwhConsumed!!, 1e-9)
        assertEquals(80, merged.socStart)
        assertEquals(setOf(1L, 2L, 4L), all.mapNotNull { it.bydId }.toSet())
    }

    @Test
    fun `recalculateConsumptionFromEnergyData matches by id and time fallback in O(N log M)`() = runBlocking {
        val dir = tmp.newFolder("recalc_energydata")
        val t1 = baseSec + 10_000L
        val t2 = baseSec + 30_000L
        val byIdTrip = db.tripDao().insert(
            TripEntity(startTs = t1 * 1000L, distanceKm = 18.0, kwhConsumed = 1.0, cost = 5.0, source = "energydata", bydId = 10L)
        )
        val timeFallbackTrip = db.tripDao().insert(
            TripEntity(startTs = (t2 + 120L) * 1000L, distanceKm = 18.0, kwhConsumed = 1.0, cost = 5.0, source = "live", bydId = null)
        )
        val recycledTrip = db.tripDao().insert(
            TripEntity(startTs = (t1 - 50L * 86_400L) * 1000L, distanceKm = 18.0, kwhConsumed = 1.0, cost = 5.0, source = "energydata", bydId = 10L)
        )

        every { energyReader.energyDataDir() } returns dir
        coEvery { energyReader.readTrips() } returns listOf(
            rec(10L, t1, kwh = 3.6),
            rec(11L, t2, kwh = 4.2),
        )

        val updated = importer().recalculateConsumptionFromEnergyData()

        assertEquals(2, updated)
        assertEquals(3.6, db.tripDao().getById(byIdTrip)!!.kwhConsumed!!, 1e-9)
        assertNull(db.tripDao().getById(byIdTrip)!!.cost)
        assertEquals(4.2, db.tripDao().getById(timeFallbackTrip)!!.kwhConsumed!!, 1e-9)
        assertEquals(1.0, db.tripDao().getById(recycledTrip)!!.kwhConsumed!!, 1e-9)
    }
}
