package com.bydmate.app.data.usage

import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.domain.usage.UsageSource
import org.junit.Assert.*
import org.junit.Test

class UsageObservationCollectorTest {
    private val leg = UsageLegIdentity("drive", "leg", 1, false)
    private fun sample(t: Long, km: Double = 0.0, soc: Int? = 80, rpm: Int? = 0, fuel: Double? = 0.0, wall: Long? = t + 100_000, gun: Int? = 1) =
        TimedSnapshot(diParsData(soc = soc, speed = 36, mileage = km, chargeGunState = gun, powerState = 2).copy(engineRpm = rpm, fuelTotalL = fuel, mileageHevKm = 0), t, wall)
    @Test fun replayAndDuplicateNeverCount() {
        val c = UsageObservationCollector(1000, "run", "profile") { "window" }
        assertFalse(c.accept(sample(999), 1001, 101001, leg).fresh)
        assertTrue(c.accept(sample(1000), 1001, 101001, leg).fresh)
        assertFalse(c.accept(sample(1000), 1001, 101001, leg).fresh)
        assertFalse(c.accept(sample(1001), 17002, 117002, leg).fresh)
        assertEquals(1, c.diagnostics.freshRpmCount)
    }
    @Test fun nullWallAndDisconnectResetContinuity() {
        val c = UsageObservationCollector(0, "run", "profile") { "window" }
        assertTrue(c.accept(sample(1000, wall = null), 1000, 101000, leg).fresh)
        assertNull(c.currentReading?.wallMs)
        c.disconnect()
        assertNull(c.currentReading)
        assertFalse(c.clock(17000, 117000).fresh)
    }
    @Test fun cityElectricProducesWindowWithProducerEdges() {
        var n = 0
        val c = UsageObservationCollector(0, "run", "profile") { "w${n++}" }
        val windows = (0..50).flatMap { i -> c.accept(sample(i * 10_000L, i / 10.0, 80 - i / 10), i * 10_000L, i * 10_000L + 100_000, leg).windows }
        assertEquals(1, windows.count { it.source == UsageSource.ELECTRIC })
        assertEquals(100_000L, windows.first().startWallMs)
        assertEquals(600_000L, windows.first().endWallMs)
        assertEquals(36.0, windows.first().meanMovingSpeedKmh!!, 0.001)
    }
    @Test fun wallDiscontinuityRejectsAndFreshnessExpires() {
        val c = UsageObservationCollector(0, "run", "profile") { "w" }
        assertTrue(c.accept(sample(1_000), 1_000, 101_000, leg).fresh)
        assertFalse(c.accept(sample(2_000, wall = 200_000), 2_000, 102_000, leg).fresh)
        assertNull(c.currentReading)
        assertTrue(c.accept(sample(3_000), 3_000, 103_000, leg).fresh)
        assertFalse(c.clock(18_001, 118_001).fresh)
        assertNull(c.currentReading)
    }
    @Test fun chargingAndNullRpmCannotProduceElectricWindows() {
        val c = UsageObservationCollector(0, "run", "profile") { "w" }
        val windows = (0..50).flatMap { i -> c.accept(sample(i * 10_000L, i / 10.0, 80 - i / 10, rpm = null, gun = if (i == 25) 2 else 1), i * 10_000L, i * 10_000L + 100_000, leg).windows }
        assertTrue(windows.none { it.source == UsageSource.ELECTRIC })
        assertEquals(0, c.diagnostics.freshRpmCount)
        assertTrue((c.diagnostics.rejectionCounts["CHARGING"] ?: 0) > 0)
    }
    @Test fun restartNeverJoinsCandidate() {
        fun collector() = UsageObservationCollector(0, "run", "profile") { "w" }
        var c = collector()
        (0..30).forEach { i -> c.accept(sample(i * 10_000L, i / 10.0, 80 - i / 10), i * 10_000L, i * 10_000L + 100_000, leg) }
        c = collector()
        val windows = (31..50).flatMap { i -> c.accept(sample(i * 10_000L, i / 10.0, 80 - i / 10), i * 10_000L, i * 10_000L + 100_000, leg).windows }
        assertTrue(windows.isEmpty())
    }
    @Test fun missingRequiredReadingCannotContributeToConditions() {
        val c = UsageObservationCollector(0, "run", "profile") { "w" }
        c.accept(sample(0), 0, 100_000, leg)
        c.accept(sample(10_000, 0.2, soc = null), 10_000, 110_000, leg)
        for (i in 2..7) c.accept(sample(i * 10_000L, i * 0.2), i * 10_000L, i * 10_000L + 100_000, leg)
        assertNull(c.currentCondition)
    }
    @Test fun fuelOnlyPetrolLearnsAndKeepsTransitionInterval() {
        var n = 0
        val c = UsageObservationCollector(0, "run", "profile") { "w${n++}" }
        val windows = mutableListOf<com.bydmate.app.domain.usage.DrivingUsageWindow>()
        for (i in 0..260) {
            val soc = if (i <= 50) 80 - i / 10 else 75
            val fuel = if (i <= 50) 0.0 else (i - 50) / 200.0
            windows += c.accept(sample(i * 10_000L, i / 10.0, soc, rpm = if (i <= 50) 0 else null, fuel = fuel), i * 10_000L, i * 10_000L + 100_000, leg).windows
        }
        val petrol = windows.single { it.source == UsageSource.PETROL }
        assertEquals(600_000L, petrol.startWallMs)
        assertTrue(petrol.fuelLitres >= 1.0)
    }
    @Test fun shortCityDrivesDoNotAccumulateAcrossLegs() {
        var windows = 0
        val c = UsageObservationCollector(0, "run", "profile") { "w" }
        for (i in 0..80) {
            val current = if (i <= 40) leg else leg.copy(legId = "second")
            val offset = if (i <= 40) i else i - 40
            windows += c.accept(sample(i * 10_000L, i / 10.0, 80 - offset / 10), i * 10_000L, i * 10_000L + 100_000, current).windows.size
        }
        assertEquals(0, windows)
    }
    @Test fun missingAndAmbiguousSignalValuesAreNotZero() {
        val c = UsageObservationCollector(0, "run", "profile") { "w" }
        c.accept(sample(1_000, soc = null, rpm = null, fuel = null), 1_000, 101_000, leg)
        assertEquals(0, c.diagnostics.freshSocCount)
        assertEquals(0, c.diagnostics.freshRpmCount)
        assertNull(c.currentReading!!.rpm)
        c.accept(sample(2_000, soc = 0, rpm = 0, fuel = 0.0), 2_000, 102_000, leg)
        assertEquals(1, c.diagnostics.freshSocCount)
        assertEquals(1, c.diagnostics.freshRpmCount)
        assertEquals(0, c.currentReading!!.rpm)
    }
    @Test fun gapAndCounterRollbackStopCandidates() {
        val c = UsageObservationCollector(0, "run", "profile") { "w" }
        var windows = emptyList<com.bydmate.app.domain.usage.DrivingUsageWindow>()
        for (i in 0..50) {
            val t = i * 10_000L + if (i >= 25) 20_000 else 0
            windows = windows + c.accept(sample(t, i / 10.0, 80 - i / 10, fuel = if (i < 40) 1.0 else 0.0), t, t + 100_000, leg).windows
        }
        assertTrue(windows.isEmpty())
        assertEquals(1, c.diagnostics.samplingGapCount)
        assertEquals(1, c.diagnostics.rejectionCounts["COUNTER_ROLLBACK"])
    }
    @Test fun disconnectDoesNotAllowDuplicateReplayToRestoreFreshness() {
        val c = UsageObservationCollector(0, "run", "profile") { "w" }
        assertTrue(c.accept(sample(1_000), 1_000, 101_000, leg).fresh)
        c.disconnect()
        assertFalse(c.accept(sample(1_000), 2_000, 102_000, leg).fresh)
        assertNull(c.currentReading)
    }
}
