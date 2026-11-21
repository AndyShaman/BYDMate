package com.bydmate.app.data.repository

import com.bydmate.app.diagnostics.awaitIdle
import android.content.Context
import com.bydmate.app.diagnostics.DiagnosticLogCapture
import com.bydmate.app.diagnostics.DiagnosticUploadQueue
import io.mockk.mockk
import org.json.JSONObject
import java.io.File
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.*
import com.bydmate.app.data.usage.*
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.remote.diParsData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import com.bydmate.app.ui.dashboard.livePetrolPresentation
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HybridUsageRepositoryTest {
    @Test fun `observed drive clears at the producer expiry without new samples`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val bridge = UsageLiveBridge()
            val service = bridge.newServiceRun().also { it.start() }
            val clock = AtomicLong(1_000)
            val expiry = Channel<Long>()
            val wake = Channel<Unit>()
            val profiles = UsageProfileRepository(db)
            profiles.save(UsageProfile("00000000-0000-0000-0000-000000000001", "install", 1,
                true, 10, null, null, null, null, null, UsageConditions.LOW))
            val producer = AdaptiveUsageRepository(db, profiles, { "install" }, clock::get,
                { 100_000 + clock.get() }, scope, tick = { awaitCancellation() },
                delayExpiry = { delayMs -> expiry.send(delayMs); wake.receive() }, onLive = service::publish)
            val repo = HybridUsageRepository(db, bridge, clock::get)
            producer.startRun()
            producer.openNative(500, 100_000)
            suspend fun sample(litres: Double) {
                val time = clock.get()
                val data = diParsData(soc = 80, speed = 36, mileage = 0.0, chargeGunState = 1, powerState = 2)
                    .copy(engineRpm = 0, fuelTotalL = litres, mileageHevKm = 0)
                producer.sample(TimedSnapshot(data, time, 100_000 + time))
            }
            sample(10.0)
            clock.addAndGet(1_000)
            sample(11.0)
            withTimeout(5_000) {
                val delayMs = expiry.receive()
                assertEquals(15_001L, delayMs)
                val drive = repo.observe().first { it.currentDrive?.cut != null }.currentDrive!!
                assertEquals(1.0, drive.wholeDrive.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
                // Keep a subscriber across expiry. No new sample, Room insert, or retry is needed.
                coroutineScope {
                    val observed = Channel<HybridUsageSnapshot>()
                    val reader = launch { repo.observe().collect { observed.send(it) } }
                    assertNotNull(observed.receive().currentDrive.livePetrolPresentation())
                    clock.addAndGet(delayMs)
                    wake.send(Unit)
                    val expired = observed.receive()
                    assertNull(expired.currentDrive.livePetrolPresentation())
                    assertEquals(1.0, expired.recorded.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
                    reader.cancel()
                }
                sample(11.0)
                assertNotNull(repo.observe().first().currentDrive.livePetrolPresentation())
                producer.disconnect()
                assertNull(repo.observe().first().currentDrive.livePetrolPresentation())
                clock.addAndGet(1_000)
                sample(11.0)
                assertNotNull(repo.observe().first().currentDrive.livePetrolPresentation())
                producer.closeNative(100_000, 100_000 + clock.get())
                assertNull(repo.observe().first().currentDrive.livePetrolPresentation())
            }
            producer.stopRun()
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test fun `trip owned finalized fuel wins over checkpoint and observed candidates`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, usageDriveId = "d", usageLegId = "l",
                fuelLiters = 3.0, observedEvidence = ObservedTripEvidence(fuelKnownSubtotal = 2.0)))
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelOwnership = "TRIP", fuelOwningTripId = id, fuelKnownSubtotal = 1.0))
            assertEquals(3.0, HybridUsageRepository(db).recordedOverall().metrics.getValue(UsageMetric.FUEL).amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `checkpoint known zero wins over observed fuel`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, usageDriveId = "d", usageLegId = "l",
                observedEvidence = ObservedTripEvidence(fuelKnownSubtotal = 2.0)))
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelKnownSubtotal = 0.0))
            val fuel = HybridUsageRepository(db).recordedOverall().metrics.getValue(UsageMetric.FUEL)
            assertTrue(fuel.amountKnown)
            assertEquals(0.0, fuel.amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `observed fuel survives checkpoint electricity without double counting`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, usageDriveId = "d", usageLegId = "l",
                observedEvidence = ObservedTripEvidence(fuelKnownSubtotal = 1.5, fuelCoveredKm = 5.0,
                    fuelCoveredMs = 500, fuelDistanceMatchedAmount = 1.0, fuelMissingInterval = true)))
            db.usageCheckpointDao().upsert(checkpoint().copy(electricKnownSubtotal = 2.0))
            val result = HybridUsageRepository(db).recordedOverall()
            val fuel = result.metrics.getValue(UsageMetric.FUEL)
            assertTrue(fuel.amountKnown)
            assertEquals(1.5, fuel.amount, 0.0)
            assertEquals(20.0, fuel.per100Km()!!, 0.0)
            assertTrue(fuel.hasUnknown)
            assertEquals(2.0, result.metrics.getValue(UsageMetric.ELECTRICITY).amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `recorded history returns measured zero fuel`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, fuelLiters = 0.0))
            val fuel = HybridUsageRepository(db).recordedOverall().metrics.getValue(UsageMetric.FUEL)
            assertTrue(fuel.amountKnown)
            assertEquals(0.0, fuel.amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `pending checkpoint fuel survives finalized car distance and electricity`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, source = "energydata", distanceKm = 10.0, kwhConsumed = 2.0, usageDriveId = "d", usageLegId = "l"))
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelKnownSubtotal = 1.0, fuelCoveredKm = 10.0, fuelCoveredMs = 1000, fuelDistanceMatchedAmount = 1.0))
            val result = HybridUsageRepository(db).recordedOverall()
            assertEquals(1.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            assertEquals(10.0, result.metrics.getValue(UsageMetric.DISTANCE).amount, 0.0)
            assertEquals(2.0, result.metrics.getValue(UsageMetric.ELECTRICITY).amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `stored matched numerator controls rate and raw and observed are alternatives`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, fuelLiters = 4.0, fuelCoveredKm = 10.0,
                fuelDistanceMatchedAmount = 1.0, observedEvidence = ObservedTripEvidence(fuelKnownSubtotal = 3.0)))
            val fuel = HybridUsageRepository(db).recordedOverall().metrics.getValue(UsageMetric.FUEL)
            assertEquals(4.0, fuel.amount, 0.0)
            assertEquals(10.0, fuel.per100Km()!!, 0.0)
        } finally { db.close() }
    }
    @Test fun `crossing row is partial and touching row is excluded`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, fuelLiters = 1.0))
            db.tripDao().insert(TripEntity(startTs = 2000, endTs = 3000, fuelLiters = 2.0))
            val fuel = HybridUsageRepository(db).recorded(1500, 2000).metrics.getValue(UsageMetric.FUEL)
            assertFalse(fuel.amountKnown)
            assertTrue(fuel.hasUnknown)
        } finally { db.close() }
    }
    @Test fun `expired evidence remains and gap affects only its metric`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, observedEvidence = ObservedTripEvidence(
                fuelKnownSubtotal = 0.0, fuelCoveredMs = 1000, fuelMissingInterval = false,
                engineDistanceAmount = 2.0, engineDistanceProvenance = "CONTINUOUS")))
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity("g", null, "d", 1000, 2000, 2, "checkpoint_expired"))
            val result = HybridUsageRepository(db).recordedOverall()
            assertTrue(result.metrics.getValue(UsageMetric.FUEL).amountKnown)
            assertEquals(0.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            assertEquals(2.0, result.metrics.getValue(UsageMetric.ENGINE_DISTANCE).amount, 0.0)
            assertTrue(result.metrics.getValue(UsageMetric.ELECTRICITY).hasUnknown)
        } finally { db.close() }
    }
    @Test fun `deleted guard and terminal checkpoints cannot resurrect fuel`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelKnownSubtotal = 1.0))
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity("g", null, "d", 1000, 2000, 0, "trip_deleted", legId = "l"))
            val result = HybridUsageRepository(db).recordedOverall()
            assertFalse(result.metrics.containsKey(UsageMetric.FUEL))
        } finally { db.close() }
    }
    @Test fun `missing owning trip remains unknown`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelOwnership = "TRIP", fuelOwningTripId = 99))
            val fuel = HybridUsageRepository(db).recordedOverall().metrics.getValue(UsageMetric.FUEL)
            assertFalse(fuel.amountKnown)
            assertTrue(fuel.hasUnknown)
        } finally { db.close() }
    }
    @Test fun `idle fuel keeps matched zero distance while missing electricity stays unknown`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.usageCheckpointDao().upsert(checkpoint().copy(fuelKnownSubtotal = 0.4, fuelCoveredKm = 0.0,
                fuelCoveredMs = 1000, fuelDistanceMatchedAmount = 0.4))
            val result = HybridUsageRepository(db).recordedOverall()
            val fuel = result.metrics.getValue(UsageMetric.FUEL)
            assertEquals(0.4, fuel.amount, 0.0)
            assertNull(fuel.per100Km())
            assertFalse(result.metrics.getValue(UsageMetric.ELECTRICITY).amountKnown)
        } finally { db.close() }
    }
    @Test fun `suppressed checkpoints do not contribute`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.usageCheckpointDao().upsert(checkpoint().copy(status = "SUPPRESSED", fuelKnownSubtotal = 1.0))
            assertFalse(HybridUsageRepository(db).recordedOverall().metrics.containsKey(UsageMetric.FUEL))
        } finally { db.close() }
    }
    @Test fun `engine distance is independent of fuel ownership`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, fuelLiters = 1.0,
                usageDriveId = "d", usageLegId = "l"))
            db.usageCheckpointDao().upsert(checkpoint().copy(engineDistanceAmount = 3.0,
                engineDistanceProvenance = "CONTINUOUS"))
            val result = HybridUsageRepository(db).recordedOverall()
            assertEquals(1.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            assertEquals(3.0, result.metrics.getValue(UsageMetric.ENGINE_DISTANCE).amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `final native metrics and checkpoint are counted once`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, source = "native_polling", distanceKm = 10.0,
                kwhConsumed = 2.0, usageDriveId = "d", usageLegId = "l"))
            db.usageCheckpointDao().upsert(checkpoint().copy(distanceKnownSubtotal = 10.0,
                electricKnownSubtotal = 2.0, fuelKnownSubtotal = 1.0))
            val result = HybridUsageRepository(db).recordedOverall()
            assertEquals(10.0, result.metrics.getValue(UsageMetric.DISTANCE).amount, 0.0)
            assertEquals(2.0, result.metrics.getValue(UsageMetric.ELECTRICITY).amount, 0.0)
            assertEquals(1.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `live descendant replaces stored cumulative frame`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val writer = UsageCheckpointWriter(checkpoint().copy(status = "ACTIVE", endTs = null))
            writer.observe(UsageObservationFrame("run", 0, 1000, 0.0, 0.0, null, null))
            val stored = writer.observe(UsageObservationFrame("run", 1000, 2000, 0.1, 1.0, null, null))
            val live = writer.observe(UsageObservationFrame("run", 2000, 3000, 0.2, 2.0, null, null))
            db.usageCheckpointDao().upsert(stored.checkpoint)
            val metrics = UsageLiveMetrics(live.snapshot, live.snapshot, listOf(UsageLiveLeg(live.checkpoint, live.snapshot)))
            val result = HybridUsageRepository(db).recordedOverall(metrics)
            assertEquals(2.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
        } finally { db.close() }
    }
    @Test fun `restored writer retains subtotal and marks unknown tail`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val w = UsageCheckpointWriter(checkpoint().copy(status = "ACTIVE", endTs = null))
            w.observe(UsageObservationFrame("a", 0, 1000, 0.0, 0.0, null, null))
            val saved = w.observe(UsageObservationFrame("a", 1000, 2000, 0.1, 1.0, null, null))
            db.usageCheckpointDao().upsert(saved.checkpoint)
            val resumed = UsageCheckpointWriter(saved.checkpoint).observe(UsageObservationFrame("b", 0, 3000, 0.2, 3.0, null, null))
            val result = HybridUsageRepository(db).recordedOverall(UsageLiveMetrics(resumed.snapshot, resumed.snapshot, listOf(UsageLiveLeg(resumed.checkpoint, resumed.snapshot))))
            assertEquals(1.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            assertTrue(result.metrics.getValue(UsageMetric.FUEL).hasUnknown)
        } finally { db.close() }
    }
    @Test fun `stale and unrelated frames cannot replace stored frame`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val w = UsageCheckpointWriter(checkpoint().copy(status = "ACTIVE", endTs = null))
            val first = w.observe(UsageObservationFrame("a", 0, 1000, 0.0, 0.0, null, null))
            val saved = w.observe(UsageObservationFrame("a", 1000, 2000, 0.1, 1.0, null, null))
            db.usageCheckpointDao().upsert(saved.checkpoint)
            val branch = UsageCheckpointWriter(first.checkpoint).observe(UsageObservationFrame("b", 0, 3000, 0.2, 4.0, null, null))
            for (frame in listOf(first, branch)) {
                val result = HybridUsageRepository(db).recordedOverall(UsageLiveMetrics(frame.snapshot, frame.snapshot, listOf(UsageLiveLeg(frame.checkpoint, frame.snapshot))))
                assertEquals(1.0, result.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            }
        } finally { db.close() }
    }
    @Test fun `stored owner and deletion guard win over live frame`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val w = UsageCheckpointWriter(checkpoint().copy(status = "ACTIVE", endTs = null))
            w.observe(UsageObservationFrame("a", 0, 1000, 0.0, 0.0, null, null))
            val saved = w.observe(UsageObservationFrame("a", 1000, 2000, 0.1, 1.0, null, null))
            val live = w.observe(UsageObservationFrame("a", 2000, 3000, 0.2, 2.0, null, null))
            val id = db.tripDao().insert(TripEntity(startTs = 1000, endTs = 3000, usageDriveId = "d", usageLegId = "l", fuelLiters = 4.0))
            db.usageCheckpointDao().upsert(saved.checkpoint.copy(fuelOwnership = "TRIP", fuelOwningTripId = id))
            val input = UsageLiveMetrics(live.snapshot, live.snapshot, listOf(UsageLiveLeg(live.checkpoint, live.snapshot)))
            val repo = HybridUsageRepository(db)
            assertEquals(4.0, repo.recordedOverall(input).metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity("g", null, "d", 1000, 3000, 0, "trip_deleted", legId = "l"))
            assertTrue(repo.recordedSnapshot(0, 4000, input).checkpoints.isEmpty())
        } finally { db.close() }
    }
    @Test fun `observed fuel survives live electricity and period crossing stays partial`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 3000, usageDriveId = "d", usageLegId = "l", observedEvidence = ObservedTripEvidence(fuelKnownSubtotal = 1.5)))
            val w = UsageCheckpointWriter(checkpoint().copy(status = "ACTIVE", endTs = null))
            val saved = w.observe(UsageObservationFrame("a", 0, 1000, 0.0, null, 0.0, null))
            val live = w.observe(UsageObservationFrame("a", 1000, 2000, 0.1, null, 1.0, null))
            db.usageCheckpointDao().upsert(saved.checkpoint)
            val input = UsageLiveMetrics(live.snapshot, live.snapshot, listOf(UsageLiveLeg(live.checkpoint, live.snapshot)))
            val repo = HybridUsageRepository(db)
            assertEquals(1.5, repo.recordedOverall(input).metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            assertTrue(repo.recorded(1500, 3000, input).metrics.getValue(UsageMetric.FUEL).hasUnknown)
        } finally { db.close() }
    }
    @Test fun reconciliationCountsOnlyNewDecisionsAcrossReads() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences(DiagnosticLogCapture.PREFS, 0)
        prefs.edit().putBoolean(DiagnosticLogCapture.AUTOMATIC, true)
            .putInt(DiagnosticLogCapture.CONSENT_VERSION, DiagnosticLogCapture.EXPANDED_VERSION).commit()
        val directory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "reconciliation-diag").toFile()
        val capture = DiagnosticLogCapture(context, DiagnosticUploadQueue(directory), mockk(relaxed = true))
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        var elapsed = 1_000L
        capture.start()
        try {
            val base = checkpoint().copy(status = "ACTIVE", endTs = null)
            val firstWriter = UsageCheckpointWriter(base)
            firstWriter.observe(UsageObservationFrame("synthetic-run", 0, 1000, 0.0, 10.0, null, null))
            val first = firstWriter.observe(UsageObservationFrame("synthetic-run", 1000, 2000, 0.0, 11.0, null, null))
            val other = UsageCheckpointWriter(base)
                .observe(UsageObservationFrame("synthetic-other", 0, 1000, 0.0, 838.125, null, null))
            val leg = UsageLiveLeg(first.checkpoint, first.snapshot)
            val branch = UsageLiveLeg(other.checkpoint, other.snapshot)
            val input = UsageLiveMetrics(first.snapshot, first.snapshot, listOf(leg))
            val repo = HybridUsageRepository(db, elapsed = { elapsed }, diagnosticCapture = capture)
            repeat(2) { repo.recordedOverall(input) }
            val conflict = input.copy(legs = listOf(leg, branch))
            repeat(2) { repo.recordedOverall(conflict) }
            elapsed += 120_000
            repeat(2) { repo.recordedOverall(conflict) }
            capture.awaitIdle()
            val active = File(context.noBackupFilesDir, "diagnostic-active/active")
            val summaries = active.takeIf { it.exists() }?.readLines().orEmpty()
                .filter { it.startsWith("e{") }.map { JSONObject(it.drop(1)) }
                .filter { it.getString("type") == "hybrid.summary" }
            fun count(category: String) = summaries.filter { it.getString("category") == category }.sumOf { it.getInt("count") }
            assertEquals(1, count("live_frame_admitted"))
            assertEquals(1, count("conflicting_live_frames"))
            assertFalse(summaries.any { "838.125" in it.toString() || "synthetic-" in it.toString() })
        } finally {
            capture.stop()
            prefs.edit().clear().commit()
            db.close()
        }
    }

    @Test fun `synthetic duplicate live frames dedupe and conflicting point frames are partial`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val writer = UsageCheckpointWriter(checkpoint().copy(status = "ACTIVE", endTs = null))
            val first = writer.observe(UsageObservationFrame("run", 0, 1000, 0.0, 10.0, null, null))
            val second = writer.observe(UsageObservationFrame("run", 1000, 2000, 0.0, 11.0, null, null))
            val leg = UsageLiveLeg(second.checkpoint, second.snapshot)
            val input = UsageLiveMetrics(second.snapshot, second.snapshot, listOf(leg, leg.copy()))
            val repo = HybridUsageRepository(db)
            val deduped = repo.recordedOverall(input).metrics.getValue(UsageMetric.FUEL)
            assertEquals(1.0, deduped.amount, 0.0)
            assertNull(deduped.per100Km())
            val point = UsageLiveLeg(first.checkpoint, first.snapshot)
            val branch = UsageCheckpointWriter(checkpoint().copy(status = "ACTIVE", endTs = null))
                .observe(UsageObservationFrame("other", 0, 1000, 0.0, 20.0, null, null))
            val conflict = repo.recordedOverall(input.copy(legs = listOf(point, UsageLiveLeg(branch.checkpoint, branch.snapshot))))
            assertTrue(conflict.metrics.getValue(UsageMetric.FUEL).hasUnknown)
            assertFalse(conflict.metrics.getValue(UsageMetric.FUEL).amountKnown)
            assertTrue(ReconciliationReason.CONFLICTING_LIVE_FRAMES in conflict.reasons.getValue(UsageMetric.FUEL))
        } finally { db.close() }
    }

    @Test fun `synthetic whole drive and active leg share the producer cut and require proof for broader imports`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val prior = checkpoint().copy(fuelKnownSubtotal = 2.0)
            db.usageCheckpointDao().upsert(prior)
            val writer = UsageCheckpointWriter(checkpoint().copy(legId = "next", startTs = 31_000, endTs = null, status = "ACTIVE"))
            writer.observe(UsageObservationFrame("run", 30_000, 31_000, 10.0, 10.0, 3.0, null))
            val saved = writer.observe(UsageObservationFrame("run", 31_000, 32_000, 10.1, 11.0, 3.0, null))
            db.usageCheckpointDao().upsert(saved.checkpoint)
            for (tick in listOf(41_000L, 51_000L)) {
                writer.observe(UsageObservationFrame("run", tick, tick + 1000, 10.1, 11.0, 3.0, null))
            }
            val observation = UsageObservationFrame("run", 61_000, 62_000, 10.2, 12.0, 3.0, null)
            val live = writer.observe(observation)
            val input = UsageLiveMetrics(live.snapshot.copy(legId = null), live.snapshot,
                listOf(UsageLiveLeg(prior.copy(fuelKnownSubtotal = 99.0), saved.snapshot), UsageLiveLeg(live.checkpoint, live.snapshot)),
                observation = observation)
            val repo = HybridUsageRepository(db)
            val current = repo.currentDrive(input, 61_100)!!
            assertEquals(4.0, current.wholeDrive.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            assertEquals(2.0, current.currentLeg!!.metrics.getValue(UsageMetric.FUEL).amount, 0.0)
            val cut = current.cut!!
            assertEquals(live.checkpoint.frameRevision, cut.checkpoint.frameRevision)
            assertEquals(observation, cut.observation)
            assertEquals(UsageCutBaseline.CHECKPOINT, cut.baselines.getValue(UsageMetric.FUEL))
            assertEquals(UsageCutBaseline.UNAVAILABLE, cut.baselines.getValue(UsageMetric.ENGINE_DISTANCE))
            assertNull(repo.currentDrive(input, 76_001)!!.cut)
            assertNull(repo.currentDrive(input.copy(observation = null), 61_100)!!.cut)
            assertNull(repo.currentDrive(input.copy(observation = observation.copy(fuelLitres = 99.0)), 61_100)!!.cut)

            db.tripDao().insert(TripEntity(startTs = 1000, endTs = 2000, usageDriveId = "d", usageLegId = "l",
                observedEvidence = prior.toObservedTripEvidence()))
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity("retired", null, "d", 1000, 2000, 0, "checkpoint_expired", legId = "l"))
            db.usageCheckpointDao().delete("d", "l")
            val retired = repo.currentDrive(input, 61_100)!!.wholeDrive.metrics.getValue(UsageMetric.FUEL)
            assertEquals(4.0, retired.amount, 0.0)
            assertFalse(retired.hasUnknown)

            val importedId = db.tripDao().insert(TripEntity(startTs = 30_000, endTs = 63_000, usageDriveId = "d",
                usageLegId = "next", source = com.bydmate.app.data.trips.TripSource.ENERGYDATA, fuelLiters = 8.0))
            db.usageCheckpointDao().upsert(saved.checkpoint.copy(fuelOwnership = "TRIP", fuelOwningTripId = importedId))
            val crossing = repo.currentDrive(input, 61_100)!!
            assertFalse(crossing.currentLeg!!.metrics.getValue(UsageMetric.FUEL).amountKnown)
            assertEquals(UsageCutBaseline.REQUIRES_SOURCE_PROOF, crossing.cut!!.baselines.getValue(UsageMetric.FUEL))
            assertEquals(UsageCutBaseline.CHECKPOINT, crossing.cut.baselines.getValue(UsageMetric.ELECTRICITY))
            val imported = db.tripDao().getById(importedId)!!
            db.tripDao().update(imported.copy(endTs = observation.wallMs))
            val crossingStart = repo.currentDrive(input, 61_100)!!
            assertEquals(UsageCutBaseline.REQUIRES_SOURCE_PROOF, crossingStart.cut!!.baselines.getValue(UsageMetric.FUEL))
            db.tripDao().deleteById(importedId)
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity("delete", null, "d", 31_000, 62_000, 7, "trip_deleted", legId = "next"))
            val deleted = repo.currentDrive(input, 61_100)!!
            assertNull(deleted.cut)
            val remainingFuel = deleted.wholeDrive.metrics.getValue(UsageMetric.FUEL)
            assertEquals(2.0, remainingFuel.amount, 0.0)
            assertFalse(remainingFuel.hasUnknown)
        } finally { db.close() }
    }

    @Test fun `a delayed old service start and publication cannot replace a newer lease`() {
        val bridge = UsageLiveBridge()
        val delayed = bridge.newServiceRun()
        val active = bridge.newServiceRun()
        active.start()
        delayed.start()
        assertSame(active, bridge.publications.value!!.owner)
        val pending = bridge.newServiceRun()
        bridge.invalidate()
        pending.start()
        active.publish(null)
        assertNull(bridge.publications.value)
        val restarted = bridge.newServiceRun()
        restarted.start()
        active.close()
        assertSame(restarted, bridge.publications.value!!.owner)
    }

    @Test fun `synthetic equal frame keeps fresh cut after diagnostic-only Room update`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).build()
        try {
            val writer = UsageCheckpointWriter(checkpoint().copy(status = "ACTIVE", endTs = null))
            writer.observe(UsageObservationFrame("run", 0, 1000, 0.0, 10.0, null, null))
            val observation = UsageObservationFrame("run", 1000, 2000, 0.0, 10.0, null, null)
            val frame = writer.observe(observation)
            db.usageCheckpointDao().upsert(frame.checkpoint.copy(lastRejectionReason = "EXPIRED"))
            val live = UsageLiveMetrics(frame.snapshot, frame.snapshot, listOf(UsageLiveLeg(frame.checkpoint, frame.snapshot)),
                observation = observation)
            val current = HybridUsageRepository(db).currentDrive(live, 1000)!!
            assertEquals(observation, current.cut?.observation)
            assertFalse(current.currentLeg!!.metrics.getValue(UsageMetric.FUEL).hasUnknown)
        } finally { db.close() }
    }

    private fun checkpoint() = UsageCheckpointEntity(driveId = "d", legId = "l", installationId = "i", generation = 1,
        startTs = 1000, endTs = 2000, odometerStartProvenance = "missing", odometerEndProvenance = "missing",
        status = "CLOSED", recordingSource = "native", fuelOwnership = "CHECKPOINT", electricOwnership = "CHECKPOINT", engineDistanceProvenance = "unknown")
}
