package com.bydmate.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.CounterSnapshotEntity
import com.bydmate.app.data.local.entity.LastStateEntity
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity.Companion.TRIP_RULE_HOME
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.kindMonitor
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.cost.CostCalculator
import io.mockk.mockk
import io.mockk.coEvery
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** DM-i (#184): energydata trips get litres only from a snapshot pair at their own edges. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HistoryImporterCountersTest {

    private lateinit var db: AppDatabase
    private lateinit var settings: SettingsRepository

    private val start = System.currentTimeMillis() - 2 * 60 * 60_000L
    private val end = start + 40 * 60_000L

    @Before fun setup() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
                .allowMainThreadQueries().build()
            settings = SettingsRepository(db.settingsDao(), LocalePreferences(context))
            db.settingsDao().set(SettingEntity(SettingsRepository.KEY_BATTERY_CAPACITY, "72.9"))
            db.tariffPeriodDao().insert(
                TariffPeriodEntity(
                    startTs = 0L, homeRate = 0.10, dcRate = 0.50,
                    acLossPct = 0.0, dcLossPct = 0.0, tripRule = TRIP_RULE_HOME,
                )
            )
        }
    }

    @After fun teardown() {
        db.close()
    }

    private fun importer(kind: VehicleKind, counters: com.bydmate.app.data.local.dao.CounterSnapshotDao = db.counterSnapshotDao(),
        reader: EnergyDataReader = mockk(relaxed = true),
        repository: com.bydmate.app.data.repository.TripRepository = mockk(relaxed = true),
        marks: com.bydmate.app.data.repository.OdometerMarks = mockk(relaxed = true)) = HistoryImporter(
        context = ApplicationProvider.getApplicationContext(),
        energyDataReader = reader,
        tripRepository = repository,
        tripDao = db.tripDao(),
        tripPointDao = mockk(relaxed = true),
        idleDrainDao = mockk(relaxed = true),
        settingsRepository = settings,
        lastSessionRepository = mockk(relaxed = true),
        tripTombstoneDao = mockk(relaxed = true),
        costCalculator = CostCalculator(db.tariffPeriodDao(), db.chargeDao(), db.tripDao(), settings),
        odometerMarks = marks,
        vehicleKind = kindMonitor(kind),
        counterSnapshotDao = counters,
        counterSnapshotWriter = com.bydmate.app.data.trips.CounterSnapshotWriter(db.counterSnapshotDao()),
        lastStateDao = db.lastStateDao(),
        db = db,
    )

    private suspend fun insertTrip(kwh: Double? = 6.0, source: String = "energydata"): Long =
        db.tripDao().insert(
            TripEntity(startTs = start, endTs = end, distanceKm = 40.0, kwhConsumed = kwh, source = source)
        )

    private suspend fun snapshot(ts: Long, fuel: Double, hev: Double) {
        db.counterSnapshotDao().insert(
            CounterSnapshotEntity(
                ts = ts, fuelTotal = fuel, mileageHev = hev, mileageEv = 9240.0,
                odometer = null, reason = CounterSnapshotEntity.REASON_PERIODIC,
            )
        )
    }

    private suspend fun trip(id: Long): TripEntity = db.tripDao().getById(id)!!

    /** Puts a litre price into the one period the setup created. */
    private suspend fun setFuelPrice(price: Double) {
        db.tariffPeriodDao().update(db.tariffPeriodDao().getAllAsc().single().copy(fuelPricePerLiter = price))
    }

    @Test fun `late counters with inferred imported edge do not clear expired gap`() = runBlocking {
        val installation = com.bydmate.app.data.repository.AdaptiveUsageRepository.installationId(ApplicationProvider.getApplicationContext())
        val profile = "00000000-0000-0000-0000-000000000001"
        com.bydmate.app.data.repository.UsageProfileRepository(db).save(com.bydmate.app.data.repository.UsageProfile(
            profile, installation, 1, true, null, null, null, null, null, null, com.bydmate.app.data.repository.UsageConditions.AUTO))
        // Synthetic observed gap edges; the imported start is inferred and has no prior binding.
        db.usageCoverageGapDao().insert(com.bydmate.app.data.local.entity.UsageCoverageGapEntity("gap", profile, "drive", start, end, 7,
            "checkpoint_expired", legId = "leg", recordingSource = "passive", installationId = installation,
            odometerStartKm = 100.0, odometerEndKm = 140.0, odometerStartProvenance = "observed", odometerEndProvenance = "observed"))
        val id = db.tripDao().insert(TripEntity(startTs = start, endTs = end, source = "energydata", distanceKm = 40.0,
            odometerStartKm = 100.0, odometerEndKm = 140.0, odometerStartProvenance = "inferred", odometerEndProvenance = "observed"))
        snapshot(start, 302.4, 3812.0); snapshot(end, 305.2, 3850.0)
        importer(VehicleKind.HYBRID).attachCounters()
        assertEquals(2.8, trip(id).fuelLiters!!, 1e-9)
        assertEquals(7L, db.usageCoverageGapDao().forDrive("drive").single().affectedMetrics)
    }
    @Test fun `late counters retry expired bound gap atomically`() = runBlocking {
        val installation = com.bydmate.app.data.repository.AdaptiveUsageRepository.installationId(ApplicationProvider.getApplicationContext())
        val profile = "00000000-0000-0000-0000-000000000001"
        com.bydmate.app.data.repository.UsageProfileRepository(db).save(com.bydmate.app.data.repository.UsageProfile(
            profile, installation, 1, true, null, null, null, null, null, null, com.bydmate.app.data.repository.UsageConditions.AUTO))
        // Synthetic already-bound row represents an earlier verified binding before checkpoint expiry.
        db.usageCoverageGapDao().insert(com.bydmate.app.data.local.entity.UsageCoverageGapEntity(
            "gap", profile, "drive", start, end, 7, "checkpoint_expired", legId = "leg", recordingSource = "passive", installationId = installation))
        val id = db.tripDao().insert(TripEntity(startTs = start, endTs = end, source = "energydata", distanceKm = 40.0, usageDriveId = "drive", usageLegId = "leg"))
        snapshot(start, 302.4, 3812.0); snapshot(end, 305.2, 3850.0)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_gap BEFORE UPDATE ON usage_coverage_gaps BEGIN SELECT RAISE(ABORT, 'injected'); END")
        importer(VehicleKind.HYBRID).attachCounters()
        assertNull(trip(id).fuelLiters)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_gap")
        importer(VehicleKind.HYBRID).attachCounters()
        assertEquals(2.8, trip(id).fuelLiters!!, 1e-9)
        assertEquals(2L, db.usageCoverageGapDao().forDrive("drive").single().affectedMetrics)
    }
    @Test fun `late counters transfer fuel ownership to a bound imported trip`() = runBlocking {
        val installation = com.bydmate.app.data.repository.AdaptiveUsageRepository.installationId(ApplicationProvider.getApplicationContext())
        db.usageCheckpointDao().upsert(com.bydmate.app.data.local.entity.UsageCheckpointEntity(
            driveId = "drive", legId = "leg", installationId = installation, generation = 0,
            startTs = start, endTs = end, odometerStartProvenance = "observed", odometerEndProvenance = "observed",
            status = "CLOSED", recordingSource = "native", fuelOwnership = "CHECKPOINT", electricOwnership = "CHECKPOINT", engineDistanceProvenance = "CONTINUOUS"))
        val id = db.tripDao().insert(TripEntity(startTs = start, endTs = end, distanceKm = 40.0, source = "energydata",
            usageDriveId = "drive", usageLegId = "leg"))
        snapshot(start, 302.4, 3812.0); snapshot(end, 305.2, 3850.0)
        importer(VehicleKind.HYBRID).attachCounters()
        assertEquals(id, db.usageCheckpointDao().get("drive", "leg")!!.fuelOwningTripId)
    }
    @Test fun `failed late counter handoff rolls back and next attachment retries`() = runBlocking {
        val installation = com.bydmate.app.data.repository.AdaptiveUsageRepository.installationId(ApplicationProvider.getApplicationContext())
        db.usageCheckpointDao().upsert(com.bydmate.app.data.local.entity.UsageCheckpointEntity(
            driveId = "drive", legId = "leg", installationId = installation, generation = 0,
            startTs = start, endTs = end, odometerStartProvenance = "observed", odometerEndProvenance = "observed",
            status = "CLOSED", recordingSource = "native", fuelOwnership = "CHECKPOINT", electricOwnership = "CHECKPOINT", engineDistanceProvenance = "CONTINUOUS"))
        val id = db.tripDao().insert(TripEntity(startTs = start, endTs = end, distanceKm = 40.0, source = "energydata",
            usageDriveId = "drive", usageLegId = "leg"))
        snapshot(start, 302.4, 3812.0); snapshot(end, 305.2, 3850.0)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_handoff BEFORE UPDATE ON usage_checkpoints WHEN NEW.fuel_ownership = 'TRIP' BEGIN SELECT RAISE(ABORT, 'injected'); END")
        importer(VehicleKind.HYBRID).attachCounters()
        assertNull(trip(id).fuelLiters)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_handoff")
        importer(VehicleKind.HYBRID).attachCounters()
        assertEquals(2.8, trip(id).fuelLiters!!, 1e-9)
        assertEquals(id, db.usageCheckpointDao().get("drive", "leg")!!.fuelOwningTripId)
    }
    @Test fun `a snapshot pair inside the window gives the trip its litres`() = runBlocking {
        val id = insertTrip()
        snapshot(start - 60_000L, 302.4, 3812.0)
        snapshot(start - 200_000L, 290.0, 3700.0)
        snapshot(end + 30_000L, 305.2, 3850.0)

        importer(VehicleKind.HYBRID).attachCounters()

        val t = trip(id)
        assertEquals(2.8, t.fuelLiters!!, 1e-9)
        assertEquals(38.0, t.hevKm!!, 1e-9)
        assertEquals(302.4, t.fuelTotalStart!!, 1e-9)
        assertEquals(305.2, t.fuelTotalEnd!!, 1e-9)
        assertEquals(3812.0, t.mileageHevStart!!, 1e-9)
        assertEquals(3850.0, t.mileageHevEnd!!, 1e-9)
    }

    @Test fun `late counter attachment preserves concurrent electric identity and coverage`() = runBlocking {
        val id = insertTrip()
        snapshot(start, 302.4, 3812.0)
        snapshot(end, 305.2, 3850.0)
        val counters = mockk<com.bydmate.app.data.local.dao.CounterSnapshotDao>()
        var first = true
        coEvery { counters.nearest(any(), any()) } coAnswers {
            if (first) {
                first = false
                val current = trip(id)
                db.tripDao().update(current.copy(kwhConsumed = 9.0, usageDriveId = "drive", usageLegId = "leg", electricCoveredKm = 30.0))
            }
            db.counterSnapshotDao().nearest(firstArg(), secondArg())
        }

        importer(VehicleKind.HYBRID, counters).attachCounters()

        val current = trip(id)
        assertEquals(2.8, current.fuelLiters!!, 1e-9)
        assertEquals(9.0, current.kwhConsumed!!, 1e-9)
        assertEquals("drive", current.usageDriveId)
        assertEquals("leg", current.usageLegId)
        assertEquals(30.0, current.electricCoveredKm!!, 1e-9)
    }

    @Test fun `odometer fill records derived start and observed finish provenance`() = runBlocking {
        val id = insertTrip()
        db.tripDao().fillOdometerIfEmpty(id, 100.0, 140.0)
        val current = trip(id)
        assertEquals("inferred", current.odometerStartProvenance)
        assertEquals("observed", current.odometerEndProvenance)
    }

    @Test fun `hybrid import does not promote a live row with only a matching start`() = runBlocking {
        val id = db.tripDao().insert(TripEntity(startTs = start, endTs = end + 300_000L, source = "live",
            odometerStartKm = 100.0, odometerEndKm = 140.0, odometerStartProvenance = "observed",
            odometerEndProvenance = "observed", usageDriveId = "drive", usageLegId = "leg"))
        val reader = mockk<EnergyDataReader>()
        coEvery { reader.readTrips() } returns listOf(BydTripRecord(77, start / 1000, end / 1000, 2400, 40.0, 6.0))
        val repo = com.bydmate.app.data.repository.TripRepository(db.tripDao(), db.tripPointDao(), db.tripTombstoneDao(), db)

        importer(VehicleKind.HYBRID, reader = reader, repository = repo).deduplicateWithExisting()

        assertEquals("live", trip(id).source)
        assertEquals("drive", trip(id).usageDriveId)
        assertEquals(77L, db.tripDao().getByBydId(77)!!.bydId)
        assertEquals(2, db.tripDao().getCount())
    }

    @Test fun `importer rewrite preserves late fuel identity and coverage`() = runBlocking {
        val id = insertTrip()
        val stale = trip(id)
        db.tripDao().update(stale.copy(fuelLiters = 2.5, usageDriveId = "drive", usageLegId = "leg", fuelCoveredKm = 20.0))
        val repo = com.bydmate.app.data.repository.TripRepository(db.tripDao(), db.tripPointDao(), db.tripTombstoneDao(), db)

        repo.updateImportedTrip(stale, stale.copy(kwhConsumed = 5.0, kwhPer100km = 12.5, cost = null))

        val current = trip(id)
        assertEquals(5.0, current.kwhConsumed!!, 1e-9)
        assertEquals(2.5, current.fuelLiters!!, 1e-9)
        assertEquals("drive", current.usageDriveId)
        assertEquals("leg", current.usageLegId)
        assertEquals(20.0, current.fuelCoveredKm!!, 1e-9)
    }

    @Test fun `inferred start and multiple nearby live rows remain separate in hybrid import and cleanup`() = runBlocking {
        repeat(2) {
            db.tripDao().insert(TripEntity(startTs = start, endTs = end, source = "live",
                odometerStartKm = 100.0, odometerEndKm = 140.0, odometerStartProvenance = "observed",
                odometerEndProvenance = "observed", usageDriveId = "drive$it", usageLegId = "leg$it",
                fuelCoveredKm = 12.0))
        }
        val reader = mockk<EnergyDataReader>()
        coEvery { reader.readTrips() } returns listOf(BydTripRecord(78, start / 1000, end / 1000, 2400, 40.0, 6.0))
        val marks = mockk<com.bydmate.app.data.repository.OdometerMarks>()
        io.mockk.every { marks.snapshot() } returns listOf(com.bydmate.app.data.repository.OdometerMarks.Mark(
            start - 1000, start, 100.0, end + 1000, 140.0, end))
        val repo = com.bydmate.app.data.repository.TripRepository(db.tripDao(), db.tripPointDao(), db.tripTombstoneDao(), db)
        val importer = importer(VehicleKind.HYBRID, reader = reader, repository = repo, marks = marks)

        importer.deduplicateWithExisting()
        importer.cleanupDuplicates()

        assertEquals(3, db.tripDao().getCount())
        assertEquals(2, db.tripDao().getLiveTrips().size)
        assertEquals(12.0, db.tripDao().getLiveTrips().first().fuelCoveredKm!!, 1e-9)
        assertNull(db.tripDao().getByBydId(78)!!.usageDriveId)
    }

    @Test fun `finalized import with inferred start withholds ownership and retries atomically`() = runBlocking {
        val installation = com.bydmate.app.data.repository.AdaptiveUsageRepository.installationId(ApplicationProvider.getApplicationContext())
        // Synthetic checkpoint edges are observed; the imported start remains inferred.
        val checkpoint = com.bydmate.app.data.local.entity.UsageCheckpointEntity(
            driveId = "drive", legId = "leg", installationId = installation, generation = 0,
            startTs = start / 1000 * 1000, endTs = end / 1000 * 1000,
            odometerStartKm = 100.0, odometerEndKm = 140.0,
            odometerStartProvenance = "observed", odometerEndProvenance = "observed",
            status = "CLOSED", recordingSource = "native", fuelOwnership = "CHECKPOINT", electricOwnership = "CHECKPOINT", engineDistanceProvenance = "CONTINUOUS")
        db.usageCheckpointDao().upsert(checkpoint)
        val reader = mockk<EnergyDataReader>(relaxed = true)
        io.mockk.every { reader.peekSourceChanged(any()) } returns true
        coEvery { reader.readTripsSince(any()) } returns listOf(BydTripRecord(80, start / 1000, end / 1000, 2400, 40.0, 6.0))
        val marks = mockk<com.bydmate.app.data.repository.OdometerMarks>()
        io.mockk.every { marks.snapshot() } returns listOf(com.bydmate.app.data.repository.OdometerMarks.Mark(
            start - 1000, start, 100.0, end + 1000, 140.0, end))
        val repo = com.bydmate.app.data.repository.TripRepository(db.tripDao(), db.tripPointDao(), db.tripTombstoneDao(), db)
        val importer = importer(VehicleKind.HYBRID, reader = reader, repository = repo, marks = marks)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_import AFTER INSERT ON trips WHEN NEW.byd_id = 80 BEGIN SELECT RAISE(ABORT, 'injected'); END")
        importer.syncFromEnergyData()
        assertNull(db.tripDao().getByBydId(80))
        assertEquals(checkpoint, db.usageCheckpointDao().get("drive", "leg"))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_import")
        importer.syncFromEnergyData()
        val row = db.tripDao().getByBydId(80)!!
        assertEquals("inferred", row.odometerStartProvenance)
        assertEquals("observed", row.odometerEndProvenance)
        assertEquals(40.0, row.distanceKm!!, 0.0)
        assertEquals(6.0, row.kwhConsumed!!, 0.0)
        assertNull(row.usageDriveId)
        assertEquals(checkpoint, db.usageCheckpointDao().get("drive", "leg"))
    }

    @Test fun `normal hybrid sync keeps inferred car row separate from live coverage`() = runBlocking {
        val id = db.tripDao().insert(TripEntity(startTs = start, endTs = end, source = "native_polling",
            odometerStartKm = 100.0, odometerEndKm = 140.0, odometerStartProvenance = "observed",
            odometerEndProvenance = "observed", usageDriveId = "drive", usageLegId = "leg", fuelCoveredKm = 10.0))
        val reader = mockk<EnergyDataReader>(relaxed = true)
        io.mockk.every { reader.peekSourceChanged(any()) } returns true
        coEvery { reader.readTripsSince(any()) } returns listOf(BydTripRecord(79, start / 1000, end / 1000, 2400, 40.0, 6.0))
        val marks = mockk<com.bydmate.app.data.repository.OdometerMarks>()
        io.mockk.every { marks.snapshot() } returns listOf(com.bydmate.app.data.repository.OdometerMarks.Mark(
            start - 1000, start, 100.0, end + 1000, 140.0, end))
        val repo = com.bydmate.app.data.repository.TripRepository(db.tripDao(), db.tripPointDao(), db.tripTombstoneDao(), db)

        importer(VehicleKind.HYBRID, reader = reader, repository = repo, marks = marks).syncFromEnergyData()

        assertEquals("native_polling", trip(id).source)
        assertEquals(10.0, trip(id).fuelCoveredKm!!, 1e-9)
        val car = db.tripDao().getByBydId(79)!!
        assertEquals("inferred", car.odometerStartProvenance)
        assertEquals("observed", car.odometerEndProvenance)
        assertNull(car.usageDriveId)
        assertEquals(2, db.tripDao().getCount())
    }

    @Test fun `late full counters preserve separate observed evidence`() = runBlocking {
        val id = insertTrip()
        val evidence = com.bydmate.app.data.local.entity.ObservedTripEvidence(fuelKnownSubtotal = 0.0,
            fuelCoveredKm = 0.0, fuelCoveredMs = 1000, fuelDistanceMatchedAmount = 0.0, fuelMissingInterval = true)
        db.tripDao().update(trip(id).copy(observedEvidence = evidence, usageDriveId = "drive", usageLegId = "leg"))
        snapshot(start, 302.4, 3812.0)
        snapshot(end, 305.2, 3850.0)
        importer(VehicleKind.HYBRID).attachCounters()
        assertEquals(2.8, trip(id).fuelLiters!!, 1e-9)
        assertEquals(evidence, trip(id).observedEvidence)
        assertEquals("drive", trip(id).usageDriveId)
        assertEquals("leg", trip(id).usageLegId)
    }

    @Test fun `existing fuel without baseline survives while missing engine distance attaches`() = runBlocking {
        val id = insertTrip()
        db.tripDao().update(trip(id).copy(fuelLiters = 7.0))
        snapshot(start, 302.4, 3812.0)
        snapshot(end, 305.2, 3850.0)

        importer(VehicleKind.HYBRID).attachCounters()

        assertEquals(7.0, trip(id).fuelLiters!!, 1e-9)
        assertNull(trip(id).fuelTotalStart)
        assertEquals(38.0, trip(id).hevKm!!, 1e-9)
    }

    @Test fun `one side missing leaves the trip without litres`() = runBlocking {
        val id = insertTrip()
        snapshot(start + 10_000L, 302.4, 3812.0)

        importer(VehicleKind.HYBRID).attachCounters()

        val t = trip(id)
        assertNull(t.fuelLiters)
        assertNull(t.hevKm)
        assertNull(t.fuelTotalStart)
        assertNull(t.fuelTotalEnd)
    }

    @Test fun `a snapshot 100 s away is not used`() = runBlocking {
        val id = insertTrip()
        snapshot(start - 100_000L, 302.4, 3812.0)
        snapshot(end, 305.2, 3850.0)

        importer(VehicleKind.HYBRID).attachCounters()

        assertNull(trip(id).fuelLiters)
        assertNull(trip(id).fuelTotalStart)
    }

    @Test fun `a trip older than 7 days is not offered counters`() = runBlocking {
        val oldStart = System.currentTimeMillis() - 8 * 24 * 60 * 60_000L
        val oldEnd = oldStart + 40 * 60_000L
        val id = db.tripDao().insert(
            TripEntity(startTs = oldStart, endTs = oldEnd, distanceKm = 40.0, kwhConsumed = 6.0, source = "energydata")
        )
        snapshot(oldStart, 302.4, 3812.0)
        snapshot(oldEnd, 305.2, 3850.0)

        val since = System.currentTimeMillis() - HistoryImporter.COUNTER_ATTACH_LOOKBACK_MS
        assertEquals(emptyList<TripEntity>(), db.tripDao().getEnergyDataTripsWithoutCounters(since))
        importer(VehicleKind.HYBRID).attachCounters()

        assertNull(trip(id).fuelLiters)
        assertNull(trip(id).fuelTotalStart)
    }

    @Test fun `a hybrid trip with litres but no kWh is priced by its fuel alone`() = runBlocking {
        setFuelPrice(2.55)
        val id = insertTrip(kwh = null)
        snapshot(start, 302.4, 3812.0)
        snapshot(end, 305.2, 3850.0)

        val importer = importer(VehicleKind.HYBRID)
        importer.attachCounters()
        importer.calculateMissingCosts()

        val t = trip(id)
        assertEquals(7.14, t.fuelCost!!, 1e-9)
        assertEquals(7.14, t.cost!!, 1e-9)
        assertNull(t.kwhConsumed)
    }

    @Test fun `the EV query still skips trips without kWh, litres or not`() = runBlocking {
        val withKwh = insertTrip(kwh = 6.0)
        val fuelOnly = db.tripDao().insert(
            TripEntity(startTs = start, endTs = end, distanceKm = 40.0, fuelLiters = 2.8, source = "energydata")
        )
        insertTrip(kwh = null)

        assertEquals(listOf(withKwh), db.tripDao().getTripsWithoutCost().map { it.id })
        assertEquals(setOf(withKwh, fuelOnly), db.tripDao().getHybridTripsWithoutCost().map { it.id }.toSet())

        setFuelPrice(2.55)
        importer(VehicleKind.EV).calculateMissingCosts()
        assertNull("an EV never prices a litres-only row", trip(fuelOnly).cost)
        assertEquals(0.6, trip(withKwh).cost!!, 1e-9)
    }

    @Test fun `one runSync writes the cold_start row before it attaches the counters`() = runBlocking {
        val id = insertTrip()
        snapshot(start, 302.4, 3812.0)
        // The process died with the car: no ignition_off row, only the last ON tick in last_state.
        db.lastStateDao().upsert(
            LastStateEntity(id = 1, ts = end + 30_000L, onTs = end, onFuelTotal = 305.2, onMileageHev = 3850.0)
        )

        importer(VehicleKind.HYBRID).runSync()

        assertEquals(CounterSnapshotEntity.REASON_COLD_START, db.counterSnapshotDao().nearest(end, 0L)!!.reason)
        assertEquals(2.8, trip(id).fuelLiters!!, 1e-9)
        assertEquals(305.2, trip(id).fuelTotalEnd!!, 1e-9)
    }

    @Test fun `a null ignition_on row at the start is no reason to take the previous trip's row`() = runBlocking {
        val id = insertTrip()
        snapshot(start - 70_000L, 302.4, 3812.0)   // the previous trip's tail
        db.counterSnapshotDao().insert(
            CounterSnapshotEntity(
                ts = start, fuelTotal = null, mileageHev = null, mileageEv = null,
                odometer = null, reason = CounterSnapshotEntity.REASON_IGNITION_ON,
            )
        )
        db.counterSnapshotDao().insert(
            CounterSnapshotEntity(
                ts = end, fuelTotal = 305.2, mileageHev = 3850.0, mileageEv = null,
                odometer = null, reason = CounterSnapshotEntity.REASON_IGNITION_OFF,
            )
        )

        importer(VehicleKind.HYBRID).attachCounters()

        assertNull(trip(id).fuelLiters)
        assertNull("stays retryable", trip(id).fuelTotalStart)
    }

    @Test fun `an EV car skips the step and writes nothing`() = runBlocking {
        val id = insertTrip()
        snapshot(start, 302.4, 3812.0)
        snapshot(end, 305.2, 3850.0)
        val before = trip(id)

        importer(VehicleKind.EV).attachCounters()
        importer(VehicleKind.UNKNOWN).attachCounters()

        assertEquals(before, trip(id))
    }

    @Test fun `with a price the trip cost is electricity plus fuel`() = runBlocking {
        setFuelPrice(2.55)
        val id = insertTrip(kwh = 6.0)
        snapshot(start, 302.4, 3812.0)
        snapshot(end, 305.2, 3850.0)

        val importer = importer(VehicleKind.HYBRID)
        importer.attachCounters()
        importer.calculateMissingCosts()

        val t = trip(id)
        assertEquals(7.14, t.fuelCost!!, 1e-9)            // 2.8 L × 2.55
        assertEquals(0.6 + 7.14, t.cost!!, 1e-9)          // 6 kWh × 0.10 + fuel
    }

    @Test fun `litres attached after the first sync are priced from the trip's own period`() = runBlocking {
        setFuelPrice(2.55)
        // A period starting after the trip: its price must not reach it.
        db.tariffPeriodDao().insert(
            TariffPeriodEntity(
                startTs = end + 60 * 60_000L, homeRate = 0.10, dcRate = 0.50,
                acLossPct = 0.0, dcLossPct = 0.0, tripRule = TRIP_RULE_HOME, fuelPricePerLiter = 9.99,
            )
        )
        val id = insertTrip(kwh = 6.0)
        val importer = importer(VehicleKind.HYBRID)

        // First sync: no snapshot pair yet, the trip is priced by its electricity alone.
        importer.attachCounters()
        importer.calculateMissingCosts()
        assertEquals(0.6, trip(id).cost!!, 1e-9)
        assertNull(trip(id).fuelCost)

        // Second sync: the pair is there now, the litres land and get their price.
        snapshot(start, 302.4, 3812.0)
        snapshot(end, 305.2, 3850.0)
        importer.attachCounters()
        importer.calculateMissingCosts()

        val t = trip(id)
        assertEquals(2.8, t.fuelLiters!!, 1e-9)
        assertEquals(7.14, t.fuelCost!!, 1e-9)
        assertEquals(0.6 + 7.14, t.cost!!, 1e-9)

        // A third sync leaves a fully priced trip as it is.
        importer.calculateMissingCosts()
        assertEquals(t, trip(id))
    }

    @Test fun `pricing a stale snapshot does not overwrite later fuel or store stale cost`() = runBlocking {
        setFuelPrice(2.55)
        val id = insertTrip(kwh = 6.0)
        val stale = trip(id)
        db.tripDao().update(stale.copy(fuelLiters = 2.8, usageDriveId = "drive", fuelCoveredKm = 20.0))
        val calculator = CostCalculator(db.tariffPeriodDao(), db.chargeDao(), db.tripDao(), settings)

        calculator.priceUncostedTrips(listOf(stale))

        val current = trip(id)
        assertEquals(2.8, current.fuelLiters!!, 1e-9)
        assertEquals("drive", current.usageDriveId)
        assertEquals(20.0, current.fuelCoveredKm!!, 1e-9)
        assertNull("stale inputs must not be priced", current.cost)
    }

    @Test fun `a trip that already has both cost parts is not offered again`() = runBlocking {
        db.tripDao().insert(
            TripEntity(startTs = start, endTs = end, distanceKm = 40.0, kwhConsumed = 6.0, fuelLiters = 2.8,
                cost = 7.74, fuelCost = 7.14, source = "energydata")
        )
        val pending = db.tripDao().insert(
            TripEntity(startTs = start, endTs = end, distanceKm = 40.0, kwhConsumed = 6.0, fuelLiters = 2.8,
                cost = 0.6, source = "energydata")
        )
        val zeroLitres = db.tripDao().insert(
            TripEntity(startTs = start, endTs = end, distanceKm = 40.0, kwhConsumed = 6.0, fuelLiters = 0.0,
                cost = 0.6, source = "energydata")
        )

        val offered = db.tripDao().getHybridTripsWithoutCost().map { it.id }.toSet()
        assertEquals(setOf(pending), offered)
        assertNull(trip(zeroLitres).fuelCost)
    }

    @Test fun `without a price the cost is electricity only`() = runBlocking {
        val id = insertTrip(kwh = 6.0)
        snapshot(start, 302.4, 3812.0)
        snapshot(end, 305.2, 3850.0)

        val importer = importer(VehicleKind.HYBRID)
        importer.attachCounters()
        importer.calculateMissingCosts()

        val t = trip(id)
        assertNull(t.fuelCost)
        assertEquals(0.6, t.cost!!, 1e-9)
    }

    @Test fun `an EV trip costs exactly what it cost before, period price set or not`() = runBlocking {
        setFuelPrice(2.55)
        val ev = insertTrip(kwh = 6.0)
        importer(VehicleKind.EV).calculateMissingCosts()

        val t = trip(ev)
        assertEquals(6.0 * 0.10, t.cost!!, 0.0)
        assertNull(t.fuelCost)
    }
}
