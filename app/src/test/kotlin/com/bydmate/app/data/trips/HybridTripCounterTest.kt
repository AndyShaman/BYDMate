package com.bydmate.app.data.trips

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.DrivingUsageWindowEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity
import com.bydmate.app.data.usage.UsageExpiry
import com.bydmate.app.data.usage.UsageRoomReconciler
import com.bydmate.app.data.usage.UsageTripWriter
import com.bydmate.app.data.usage.UsageMetric
import com.bydmate.app.data.repository.HybridUsageRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.usage.UsageCheckpointResult
import com.bydmate.app.data.usage.UsageCheckpointWriter
import com.bydmate.app.data.repository.UsageLiveBridge
import com.bydmate.app.data.repository.UsageLiveLeg
import com.bydmate.app.data.repository.UsageLiveMetrics
import com.bydmate.app.data.usage.UsageObservationFrame
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HybridTripCounterTest {
    private val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
    private val settings = SettingsRepository(db.settingsDao(), mockk<LocalePreferences>(relaxed = true))
    private val bridge = UsageLiveBridge()
    private val publisher = bridge.newServiceRun().also { it.start() }
    private var elapsed = 0L
    private val usage = HybridUsageRepository(db, bridge) { elapsed }
    private val start = 100_000L

    @After fun close() = db.close()

    @Test fun `manual A reset keeps the real leg cut through import and recreation`() = runBlocking {
        val resets = hybridResets()
        val writer = writer()
        val initial = sample(writer, 0)
        db.usageCheckpointDao().insertOpen(initial.checkpoint)
        val atReset = sample(writer, 20)
        val window = DrivingUsageWindowEntity("window", "profile", "older-drive", "electric", 1_000, 61_000,
            distanceKm = 1.0, observedMs = 60_000, lowKm = 1.0, mediumKm = 0.0, highKm = 0.0,
            stationaryMs = 0, movingMs = 60_000, temperatureSumCMs = null, temperatureMs = 0, electricKwh = 0.2,
            energyProvenance = "CONTINUOUS", qualityFlags = 0, policyVersion = 1)
        assertTrue(db.drivingUsageWindowDao().insert(window))
        resets.reset(1, start + elapsed)

        val anchor = settings.getTripResetState(1)
        assertEquals(10.0, anchor.corrKm, 0.000001)
        assertEquals(2.0, anchor.corrKwh, 0.000001)
        assertEquals(atReset.checkpoint.frameRevision, anchor.hybridCut?.frame?.revision)
        assertEquals(anchor, resets.state(1).value)
        assertEquals(0L, settings.getTripResetState(2).resetTs)
        assertEquals(listOf(window), db.drivingUsageWindowDao().all())
        assertEquals(atReset.checkpoint.frameRevision, db.usageCheckpointDao().get("drive", "leg")?.frameRevision)

        val after = sample(writer, 30, from = 21)
        val liveFuel = assertUsage(1, 5.0, 1.0, 0.5).usageMetrics.getValue(UsageMetric.FUEL)
        assertEquals(10.0, liveFuel.per100Km()!!, 0.000001)
        assertEquals(100_000L, liveFuel.coveredMs)
        assertFalse(liveFuel.hasUnknown)
        assertUsage(2, 15.0, 3.0, 1.5)

        // A delayed car row owns the raw fuel and distance. Pending electricity remains on the leg.
        val checkpoint = finish(after)
        val id = db.tripDao().insert(TripEntity(startTs = start, endTs = checkpoint.endTs,
            source = TripSource.ENERGYDATA, distanceKm = 15.0, odometerStartKm = 100.0, odometerEndKm = 115.0,
            odometerStartProvenance = "observed", odometerEndProvenance = "observed",
            fuelLiters = 1.5, fuelTotalStart = 40.0, fuelTotalEnd = 41.5, fuelCoveredMs = 300_000,
            fuelCoveredKm = 15.0, fuelDistanceMatchedAmount = 1.5))
        val bound = UsageRoomReconciler(db).reconcileTrip(id, "installation")
        assertEquals("leg", bound?.trip?.usageLegId)
        assertEquals("TRIP", bound?.checkpoint?.fuelOwnership)
        val recreated = TripCounterResets(settings, HybridUsageRepository(db))
        recreated.load()
        assertEquals(anchor, recreated.state(1).value)
        assertEquals(liveFuel, assertUsage(1, 5.0, 1.0, 0.5).usageMetrics[UsageMetric.FUEL])
        assertUsage(2, 15.0, 3.0, 1.5)
        Unit
    }

    @Test fun `broader car totals never inherit checkpoint corrections without source proof`() = runBlocking {
        val resets = hybridResets()
        val writer = writer()
        db.usageCheckpointDao().insertOpen(sample(writer, 0).checkpoint)
        sample(writer, 20)
        resets.reset(1, start + elapsed)

        val end = finish(sample(writer, 30, from = 21)).endTs!!
        val id = db.tripDao().insert(TripEntity(startTs = start - 10_000, endTs = end, source = TripSource.ENERGYDATA,
            distanceKm = 16.0, kwhConsumed = 9.0, fuelLiters = 8.0, usageDriveId = "drive", usageLegId = "leg",
            odometerStartKm = 99.0, odometerEndKm = 115.0, odometerStartProvenance = "observed", odometerEndProvenance = "observed"))

        val actual = usage.tripCounter(settings.getTripResetState(1))
        assertEquals(5.0, actual.km, 0.000001)
        assertNull(actual.fuelLitres)
        assertFalse(actual.usageMetrics.getValue(UsageMetric.ELECTRICITY).amountKnown)
        assertTrue(actual.usageMetrics.getValue(UsageMetric.FUEL).hasUnknown)

        val row = db.tripDao().getById(id)!!
        db.tripDao().update(row.copy(fuelTotalStart = 33.5, fuelTotalEnd = 41.5))
        val raw = usage.tripCounter(settings.getTripResetState(1)).usageMetrics.getValue(UsageMetric.FUEL)
        assertEquals(0.5, raw.amount, 0.000001)
        assertEquals(10.0, raw.per100Km()!!, 0.000001)
        assertEquals(0L, raw.coveredMs)
        assertTrue(raw.hasUnknown)
    }

    @Test fun `second leg reset does not subtract the first leg or a later unrelated row`() = runBlocking {
        val resets = hybridResets()
        val first = writer("first")
        db.usageCheckpointDao().insertOpen(sample(first, 0).checkpoint)
        val firstClosed = finish(sample(first, 10))
        saveNative(firstClosed)
        val second = writer("second", firstClosed.endTs!!)
        db.usageCheckpointDao().insertOpen(sample(second, 10, from = 10).checkpoint)
        sample(second, 20, from = 11)
        resets.reset(1, start + elapsed)
        assertEquals(5.0, settings.getTripResetState(1).corrKm, 0.000001)
        val final = finish(sample(second, 30, from = 21))
        saveNative(final)
        val lateStart = final.endTs!! + 10_000
        db.tripDao().insert(TripEntity(startTs = lateStart, endTs = lateStart + 10_000,
            distanceKm = 1.0, kwhConsumed = 0.2, fuelLiters = 0.1))

        assertUsage(1, 6.0, 1.2, 0.6)
        assertUsage(2, 16.0, 3.2, 1.6)

        // Both native rows retire from the checkpoint table. The copied evidence retains source proof.
        UsageExpiry(db).expire(lateStart + 3 * 86_400_000L)
        assertTrue(db.usageCheckpointDao().all().isEmpty())
        assertUsage(1, 6.0, 1.2, 0.6)
        assertUsage(2, 16.0, 3.2, 1.6)
        Unit
    }

    @Test fun `missing fuel at reset affects fuel alone and a later repeated reset recovers it`() = runBlocking {
        val resets = hybridResets()
        val writer = writer()
        val fuel: (Int) -> Double? = { i -> if (i == 20) null else 40 + i * 0.05 }
        db.usageCheckpointDao().insertOpen(sample(writer, 0, fuel = fuel).checkpoint)
        sample(writer, 20, fuel = fuel)
        resets.reset(1, start + elapsed)
        sample(writer, 25, from = 21, fuel = fuel)
        val partial = usage.tripCounter(settings.getTripResetState(1))
        assertNull(partial.fuelLitres)
        assertTrue(partial.usageMetrics.getValue(UsageMetric.FUEL).hasUnknown)
        assertFalse(partial.usageMetrics.getValue(UsageMetric.ELECTRICITY).hasUnknown)
        assertEquals(2.5, partial.km, 0.000001)
        assertEquals(0.5, partial.kwh, 0.000001)

        resets.reset(1, start + elapsed)
        sample(writer, 30, from = 26, fuel = fuel)
        assertUsage(1, 2.5, 0.5, 0.25)
        val b = usage.tripCounter(settings.getTripResetState(2))
        assertEquals(15.0, b.km, 0.000001)
        assertEquals(1.4, b.fuelLitres!!, 0.000001)
        assertTrue(b.usageMetrics.getValue(UsageMetric.FUEL).hasUnknown)
    }

    @Test fun `old keys keep their EV corrections and hybrid crossing is unknown without identity`() = runBlocking {
        settings.setStrings(mapOf("trip1_reset_ts" to "200000", "trip1_corr_km" to "5", "trip1_corr_kwh" to "1"))
        db.tripDao().insert(TripEntity(startTs = start, endTs = start + 200_000, distanceKm = 10.0,
            kwhConsumed = 2.0, fuelLiters = 1.5))
        db.tripDao().insert(TripEntity(startTs = start + 200_000, endTs = start + 300_000,
            distanceKm = 3.0, kwhConsumed = 0.4, fuelLiters = 0.0))
        val resets = hybridResets()
        resets.load()
        val anchor = resets.state(1).value!!
        assertEquals(5.0, anchor.corrKm, 0.0)
        assertEquals(1.0, anchor.corrKwh, 0.0)
        assertNull(anchor.hybridCut)
        val a = assertUsage(1, 3.0, 0.4, 0.0)
        assertTrue(a.usageMetrics.getValue(UsageMetric.FUEL).hasUnknown)
        assertUsage(2, 13.0, 2.4, 1.5)
        Unit
    }

    @Test fun `stationary fuel is priced with undefined rate and continuous zero stays known`() = runBlocking {
        val resets = hybridResets()
        db.tariffPeriodDao().insert(TariffPeriodEntity(startTs = start, homeRate = 1.0, dcRate = 2.0, fuelPricePerLiter = 3.0))
        val writer = writer()
        val odo: (Int) -> Double = { 100.0 }
        db.usageCheckpointDao().insertOpen(sample(writer, 0, odometer = odo).checkpoint)
        sample(writer, 10, odometer = odo)
        resets.reset(1, start + elapsed)
        sample(writer, 20, from = 11, odometer = odo)
        val idle = assertUsage(1, 0.0, 1.0, 0.5)
        assertNull(idle.usageMetrics.getValue(UsageMetric.FUEL).per100Km())
        assertEquals(100_000L, idle.usageMetrics.getValue(UsageMetric.FUEL).coveredMs)
        assertEquals(1.5, idle.fuelCost!!, 0.000001)
        assertFalse(idle.fuelCostPartial)
        assertEquals(0.0, idle.cost, 0.0)

        resets.reset(1, start + elapsed)
        sample(writer, 30, from = 21, fuel = { 41.0 }, odometer = { 100 + (it - 20) * 0.5 })
        val zero = assertUsage(1, 5.0, 1.0, 0.0).usageMetrics.getValue(UsageMetric.FUEL)
        assertFalse(zero.hasUnknown)
        assertEquals(0.0, zero.per100Km()!!, 0.0)
    }

    @Test fun `rate excludes known litres with no matching distance after the cut`() = runBlocking {
        val resets = hybridResets()
        val writer = writer()
        db.usageCheckpointDao().insertOpen(sample(writer, 0).checkpoint)
        sample(writer, 20)
        resets.reset(1, start + elapsed)
        sample(writer, 24, from = 21, odometer = { if (it == 22) null else 100 + it * 0.5 })
        val fuel = usage.tripCounter(settings.getTripResetState(1)).usageMetrics.getValue(UsageMetric.FUEL)
        assertEquals(0.2, fuel.amount, 0.000001)
        assertEquals(0.1, fuel.distanceMatchedAmount!!, 0.000001)
        assertEquals(1.0, fuel.coveredKm, 0.000001)
        assertEquals(40_000L, fuel.coveredMs)
        assertEquals(10.0, fuel.per100Km()!!, 0.000001)
        assertTrue(fuel.hasUnknown)
    }

    @Test fun `process restart from the pinned frame counts later samples and marks the unobserved tail`() = runBlocking {
        val resets = hybridResets()
        val writer = writer()
        db.usageCheckpointDao().insertOpen(sample(writer, 0).checkpoint)
        sample(writer, 20)
        resets.reset(1, start + elapsed)
        val stored = db.usageCheckpointDao().get("drive", "leg")!!
        val restarted = UsageCheckpointWriter(stored.copy(generation = stored.generation + 1))
        sample(restarted, 30, from = 21, run = "recreated")
        val fuel = assertUsage(1, 4.5, 0.9, 0.45).usageMetrics.getValue(UsageMetric.FUEL)
        assertTrue(fuel.hasUnknown)
        assertEquals(9 * 10_000L, fuel.coveredMs)
        assertEquals(10.0, fuel.per100Km()!!, 0.000001)
    }

    @Test fun `charge live edge and catch-up use their own hybrid reset boundaries`() = runBlocking {
        val resets = hybridResets()
        settings.setTripAutoResetMode(1, TripAutoResetMode.ANY)
        settings.setTripAutoResetMode(2, TripAutoResetMode.DC)
        val writer = writer()
        db.usageCheckpointDao().insertOpen(sample(writer, 0).checkpoint)
        sample(writer, 20)
        val end = start + elapsed
        val charge = ChargeEntity(id = 9, startTs = end - 1000, endTs = end, type = "AC")
        resets.applyAfterCharge(charge, wholeSession = false, now = end)
        val live = settings.getTripResetState(1)
        assertNotNull(live.hybridCut)
        val recreated = TripCounterResets(settings, usage)
        recreated.applyAfterCharge(charge, wholeSession = true, now = end + 1)
        assertEquals(live, settings.getTripResetState(1))
        assertEquals(0L, settings.getTripResetState(2).resetTs)
        sample(writer, 30, from = 21)

        val discovery = start + elapsed
        db.tripDao().insert(TripEntity(startTs = start - 20_000, endTs = start - 10_000,
            distanceKm = 4.0, kwhConsumed = 3.0, fuelLiters = 1.0, usageDriveId = "previous", usageLegId = "leg"))
        val caught = ChargeEntity(id = 10, startTs = discovery, endTs = discovery, type = "DC",
            detectionSource = "autoservice_soc_estimate")
        recreated.applyAfterCharge(caught, wholeSession = true, now = discovery)
        assertEquals("drive", settings.getTripResetState(1).usageWholeDriveId)
        assertUsage(1, 15.0, 3.0, 1.5)
        assertUsage(2, 15.0, 3.0, 1.5)
        recreated.reset(2, discovery + 100)
        val manual = settings.getTripResetState(2)
        recreated.applyAfterCharge(caught.copy(id = 11), wholeSession = true, now = discovery + 200)
        assertEquals(manual, settings.getTripResetState(2))
    }

    @Test fun `one completed charge uses one producer cut when both modes match`() = runBlocking {
        hybridResets()
        settings.setTripAutoResetMode(1, TripAutoResetMode.ANY)
        settings.setTripAutoResetMode(2, TripAutoResetMode.ANY)
        val writer = writer()
        db.usageCheckpointDao().insertOpen(sample(writer, 0).checkpoint)
        val cut = sample(writer, 20)
        val dao = db.settingsDao()
        val publishingDao = object : SettingsDao by dao {
            override suspend fun setAll(settings: List<SettingEntity>) {
                dao.setAll(settings)
                if (settings.any { it.key == "trip1_reset_ts" }) sample(writer, 21, from = 21)
            }
        }
        val publishingSettings = SettingsRepository(publishingDao, mockk<LocalePreferences>(relaxed = true))
        val now = start + elapsed
        TripCounterResets(publishingSettings, usage).applyAfterCharge(
            ChargeEntity(id = 12, startTs = now - 1000, endTs = now), wholeSession = false, now = now,
        )
        assertEquals(cut.checkpoint.frameRevision, settings.getTripResetState(1).hybridCut?.frame?.revision)
        assertEquals(settings.getTripResetState(1), settings.getTripResetState(2))
    }

    @Test fun `counter flow refreshes when later fuel and tariff rows arrive`() = runBlocking {
        val reset = settings.getTripResetState(1)
        val stream = usage.observeTripCounter(reset)
        val priced = async { withTimeout(5_000) { stream.first { it.fuelCost != null } } }
        val initial = withTimeout(5_000) { stream.first() }
        assertNull(initial.fuelLitres)
        db.tripDao().insert(TripEntity(startTs = start, endTs = start + 1000, distanceKm = 4.0,
            fuelLiters = 1.0, fuelCoveredKm = 4.0))
        val unpriced = withTimeout(5_000) { stream.first { it.fuelLitres != null } }
        assertNull(unpriced.usageMetrics.getValue(UsageMetric.FUEL).per100Km())
        db.tariffPeriodDao().insert(TariffPeriodEntity(startTs = start, homeRate = 1.0, dcRate = 2.0, fuelPricePerLiter = 2.5))
        assertEquals(2.5, priced.await().fuelCost!!, 0.0)
    }

    private suspend fun saveNative(frame: UsageCheckpointEntity) {
        UsageTripWriter(db) { "installation" }.insert(TripEntity(
            startTs = frame.startTs, endTs = frame.endTs, source = TripSource.NATIVE_POLLING,
            usageDriveId = frame.driveId, usageLegId = frame.legId, distanceKm = frame.distanceKnownSubtotal,
            kwhConsumed = frame.electricKnownSubtotal, fuelLiters = frame.fuelKnownSubtotal,
            fuelTotalStart = frame.fuelFirstCounter, fuelTotalEnd = frame.fuelLastCounter,
            odometerStartKm = frame.odometerStartKm, odometerEndKm = frame.odometerEndKm,
            odometerStartProvenance = "observed", odometerEndProvenance = "observed",
        ))
    }

    private suspend fun hybridResets(): TripCounterResets {
        settings.setString(SettingsRepository.KEY_VEHICLE_KIND, "HYBRID")
        return TripCounterResets(settings, usage)
    }

    private suspend fun assertUsage(n: Int, km: Double, kwh: Double, fuel: Double): TripCounterUi {
        val counter = usage.tripCounter(settings.getTripResetState(n))
        assertEquals("Trip $n distance", km, counter.km, 0.000001)
        assertEquals("Trip $n electricity", kwh, counter.kwh, 0.000001)
        assertEquals("Trip $n fuel", fuel, counter.fuelLitres!!, 0.000001)
        return counter
    }

    private suspend fun finish(frame: UsageCheckpointResult): UsageCheckpointEntity {
        val closed = frame.checkpoint.copy(status = "CLOSED", endTs = frame.checkpoint.lastWallTs)
        db.usageCheckpointDao().upsert(closed)
        publisher.publish(null)
        return closed
    }

    private fun writer(leg: String = "leg", began: Long = start) = UsageCheckpointWriter(
        UsageCheckpointEntity(driveId = "drive", legId = leg, installationId = "installation", generation = 1,
            startTs = began, odometerStartProvenance = "MISSING", odometerEndProvenance = "MISSING",
            status = "ACTIVE", recordingSource = "native", fuelOwnership = "CHECKPOINT",
            electricOwnership = "CHECKPOINT", engineDistanceProvenance = "MISSING"),
    )

    private fun sample(writer: UsageCheckpointWriter, through: Int, from: Int = if (through == 0) 0 else 1,
                       fuel: (Int) -> Double? = { 40 + it * 0.05 },
                       odometer: (Int) -> Double? = { 100 + it * 0.5 },
                       run: String = "run"): UsageCheckpointResult {
        var result: UsageCheckpointResult? = null
        for (i in from..through) {
            elapsed = i * 10_000L
            val observation = UsageObservationFrame(run, elapsed, start + elapsed, odometer(i),
                fuel(i), 200 + i * 0.1, 300 + i * 0.25)
            val frame = writer.observe(observation)
            publisher.publish(UsageLiveMetrics(frame.snapshot.copy(legId = null), frame.snapshot,
                listOf(UsageLiveLeg(frame.checkpoint, frame.snapshot)), observation = observation))
            result = frame
        }
        return checkNotNull(result)
    }
}
