package com.bydmate.app.domain.usage

import org.junit.Assert.*
import org.junit.Test

class DrivingWindowAccumulatorTest {
    @Test fun syntheticShortTripDoesNotQualify() {
        assertFalse(UsagePolicy.electricQualifies(3.0, 5))
        assertTrue(UsagePolicy.electricQualifies(5.0, 5))
        assertFalse(UsagePolicy.petrolQualifies(20.0, 1.0, 50, 52, 50, 52))
        assertTrue(UsagePolicy.petrolQualifies(20.0, 1.0, 50, 50, 48, 52))
    }
    @Test fun syntheticGapDuplicateRollbackAndChargingTerminateCandidates() {
        var now = 0L
        val learner = DrivingWindowAccumulator("synthetic-drive", { now }, { "id" })
        fun sample(ms: Long, km: Double = 0.0, fuel: Double = 0.0, gun: Int = 0) =
            DrivingSample(ms, ms, km, 30.0, 80, fuel, 0.0, 0, 20.0, gun, true)
        learner.accept(sample(0))
        assertTrue(WindowRejection.TIME_ROLLBACK in learner.accept(sample(0)).rejected)
        learner.accept(sample(0))
        now = 16_000
        assertTrue(WindowRejection.GAP in learner.accept(sample(now, 0.1)).rejected)
        learner.accept(sample(now, 1.0))
        now += 10_000
        assertTrue(WindowRejection.COUNTER_ROLLBACK in learner.accept(sample(now, 0.9)).rejected)
        now += 10_000
        assertTrue(WindowRejection.CHARGING in learner.accept(sample(now, gun = 2)).rejected)
    }
    @Test fun syntheticNonFiniteAndStaleSamplesAreRejected() {
        val learner = DrivingWindowAccumulator("synthetic-drive", { 16_000 }, { "id" })
        val sample = DrivingSample(0, 0, 0.0, 30.0, 80, 0.0, 0.0, 0, null, 0, true)
        assertTrue(WindowRejection.STALE in learner.accept(sample).rejected)
        assertTrue(WindowRejection.OUT_OF_BOUNDS in learner.accept(sample.copy(wallMs = 16_000, monotonicMs = 16_000, speedKmh = Double.NaN)).rejected)
    }
    @Test fun syntheticPetrolCandidateDoesNotRequireElectricCorroboration() {
        var now = 0L
        val learner = DrivingWindowAccumulator("synthetic-petrol", { now }, { "petrol-window" })
        var windows = emptyList<DrivingUsageWindow>()
        for (i in 0..100) {
            now = i * 10_000L
            val result = learner.accept(DrivingSample(now, now, i * 0.2, 72.0, 50, i * 0.01, null, null, 20.0, 0, true))
            windows = windows + result.windows
        }
        assertEquals(1, windows.count { it.source == UsageSource.PETROL })
        assertEquals(0, windows.count { it.source == UsageSource.ELECTRIC })
    }
    @Test fun syntheticOversizedElectricCandidateCannotQualifyAfterLimit() {
        var clock = 0L
        val learner = DrivingWindowAccumulator("oversized", { clock }, { "window" })
        var windows = emptyList<DrivingUsageWindow>()
        for (i in 0..151) {
            clock = i * 10_000L
            windows += learner.accept(DrivingSample(clock, clock, i * 0.2, 72.0, if (i == 151) 75 else 80, 0.0, 0.0, 0, 20.0, 0, true)).windows
        }
        assertTrue(windows.none { it.source == UsageSource.ELECTRIC })
    }
    @Test fun syntheticCandidateFuelJumpLimitAppliesToWholeWindow() {
        var clock = 0L
        val learner = DrivingWindowAccumulator("fuel-jump", { clock }, { "window" })
        var windows = emptyList<DrivingUsageWindow>()
        for (i in 0..200) {
            clock = i * 10_000L
            windows += learner.accept(DrivingSample(clock, clock, i * 0.1, 36.0, 50, i * 0.5, null, 1000, null, 0, true)).windows
        }
        assertTrue(windows.none { it.source == UsageSource.PETROL })
    }
    @Test fun syntheticTemperatureNeedsEightyPercentTimeCoverage() {
        fun replay(missing: Int): DrivingUsageWindow {
            var clock = 0L
            val learner = DrivingWindowAccumulator("temperature", { clock }, { "window" })
            var result = emptyList<DrivingUsageWindow>()
            for (i in 0..25) {
                clock = i * 10_000L
                result += learner.accept(DrivingSample(clock, clock, i * 0.2, 30.0, 80 - i / 5, 0.0, 0.0, 0, if (i in 1..missing) null else 10.0, 0, true)).windows
            }
            return result.single { it.source == UsageSource.ELECTRIC }
        }
        assertEquals(10.0, replay(5).temperatureC!!, 1e-9)
        assertEquals(200_000L, replay(5).temperatureMs)
        assertEquals(2_000_000.0, replay(5).temperatureSumCMs, 1e-9)
        assertEquals(30.0, replay(5).meanMovingSpeedKmh!!, 1e-9)
        assertNull(replay(6).temperatureC)
    }
    @Test fun syntheticWindowsCarryVehicleIdentity() {
        var clock = 0L
        val learner = DrivingWindowAccumulator("drive", { clock }, { "window" }, profileId = "vehicle")
        var windows = emptyList<DrivingUsageWindow>()
        for (i in 0..25) {
            clock = i * 10_000L
            windows += learner.accept(DrivingSample(clock, clock, i * 0.2, 30.0, 80 - i / 5, 0.0, 0.0, 0, null, 0, true)).windows
        }
        assertEquals("vehicle", windows.single().profileId)
    }
}
