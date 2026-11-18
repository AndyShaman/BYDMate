package com.bydmate.app.domain.usage

import org.junit.Assert.*
import org.junit.Test

class AdaptiveRangeReplayTest {
    @Test fun syntheticInvalidValuesAreRejected() {
        assertNull(UsageMath.electricKmPerSoc(listOf(10.0 to 5.0, Double.NaN to 5.0)))
        assertNull(UsageMath.petrolLitresPerKm(listOf(20.0 to 2.0, 20.0 to Double.POSITIVE_INFINITY)))
        assertEquals(0.1, UsageMath.petrolLitresPerKm(listOf(20.0 to 2.0))!!, 1e-9)
    }
    @Test fun syntheticHighSpeedPetrolUsesPetrolHistoryOnly() {
        val now = 1_000_000_000L
        val low = SpeedVector(1.0, 0.0, 0.0)
        val high = SpeedVector(0.0, 0.0, 1.0)
        fun window(id: String, source: UsageSource, speed: SpeedVector, km: Double, fuel: Double, endSoc: Int) =
            DrivingUsageWindow(id, id, source, now - 1000, now, km, 1_000_000, speed, 0.0, 20.0, 60, endSoc, fuel, endSoc, 60, driveCompleted = true)
        val electric = (1..3).map { window("electric$it", UsageSource.ELECTRIC, low, 10.0, 0.0, 55) }
        val petrol = listOf(2.0, 3.0, 2.5).mapIndexed { i, litres -> window("petrol$i", UsageSource.PETROL, high, 20.0, litres, 60) }
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.PETROL, electric + petrol, PredictionConditions(high, temperatureC = 20.0), null, null, 50, 10, 80.0, readingAgeMs = 0)
        assertEquals(0.125, result.consumption!!, 1e-9)
        assertEquals(260.0, result.kilometres!!, 1e-9)
        assertEquals(ConditionsBasis.MATCHED, result.evidence!!.basis)
    }
    @Test fun syntheticThreeElectricDrivesAndThreePetrolDrivesStayIndependent() {
        var clock = 0L
        val all = mutableListOf<DrivingUsageWindow>()
        repeat(3) { drive ->
            val learner = DrivingWindowAccumulator("electric$drive", { clock }, { "electric-window$drive" })
            for (i in 0..25) {
                clock = i * 10_000L
                val soc = 80 - (i / 5)
                val result = learner.accept(DrivingSample(clock, clock, i * 0.2, 30.0, soc, 10.0, 5.0, 0, 20.0, 0, true))
                all += result.windows
            }
        }
        repeat(3) { drive ->
            val learner = DrivingWindowAccumulator("petrol$drive", { clock }, { "petrol-window$drive" })
            for (i in 0..100) {
                clock = i * 10_000L
                val result = learner.accept(DrivingSample(clock, clock, i * 0.2, 72.0, 50, 10.0 + (i / 10) * 0.1, i * 0.2, 1200, 20.0, 0, true))
                all += result.windows
            }
        }
        assertEquals(3, all.count { it.source == UsageSource.ELECTRIC })
        assertEquals(3, all.count { it.source == UsageSource.PETROL })
        assertEquals(6, all.map { it.driveId }.distinct().size)
    }
    @Test fun syntheticRegenerationAndStationaryFuelAreRetained() {
        var clock = 0L
        val electric = DrivingWindowAccumulator("regen", { clock }, { "electric" })
        var output = emptyList<DrivingUsageWindow>()
        for (i in 0..25) {
            clock = i * 10_000L
            val soc = if (i == 10) 79 else 80 - i / 5
            output = output + electric.accept(DrivingSample(clock, clock, i * 0.2, 30.0, soc, 0.0, 0.0, 0, null, 0, true)).windows
        }
        assertEquals(1, output.count { it.source == UsageSource.ELECTRIC })
        val petrol = DrivingWindowAccumulator("idle", { clock }, { "petrol" })
        output = emptyList()
        for (i in 0..102) {
            clock = i * 10_000L
            val km = ((i - 2).coerceAtLeast(0)) * 0.2
            val litres = if (i == 0) 0.0 else 0.1 + ((i - 1).coerceAtLeast(0) / 10) * 0.1
            output = output + petrol.accept(DrivingSample(clock, clock, km, if (i <= 2) 0.0 else 72.0, 50, litres, km, 900, null, 0, true)).windows
        }
        val window = output.single { it.source == UsageSource.PETROL }
        assertTrue(window.fuelLitres > 1.0)
        assertTrue(window.stationaryFraction > 0.0)
    }
    @Test fun syntheticElectricToPetrolTransitionKeepsWindowsSeparate() {
        var clock = 0L
        val learner = DrivingWindowAccumulator("transition", { clock }, { "window-$clock" })
        var output = emptyList<DrivingUsageWindow>()
        for (i in 0..125) {
            clock = i * 10_000L
            val soc = if (i <= 25) 80 - i / 5 else 75
            val fuel = if (i <= 25) 0.0 else ((i - 25) / 10) * 0.1
            val engine = if (i <= 25) 0.0 else (i - 25) * 0.2
            output += learner.accept(DrivingSample(clock, clock, i * 0.2, 72.0, soc, fuel, engine, if (i <= 25) 0 else 1000, 20.0, 0, true)).windows
        }
        assertEquals(1, output.count { it.source == UsageSource.ELECTRIC })
        assertTrue(output.none { it.source == UsageSource.ELECTRIC && it.fuelLitres > 0 })
        val petrol = output.single { it.source == UsageSource.PETROL }
        assertEquals(250_000L, petrol.startWallMs)
        assertEquals(1.0, petrol.fuelLitres, 1e-9)
    }
    @Test fun syntheticShortCityTripsRemainLearning() {
        var clock = 0L
        val windows = mutableListOf<DrivingUsageWindow>()
        repeat(3) { drive ->
            val learner = DrivingWindowAccumulator("short$drive", { clock }, { "short-window$drive" })
            for (i in 0..15) {
                clock = i * 10_000L
                windows += learner.accept(DrivingSample(clock, clock, i * 0.2, 30.0, 80 - i / 3, 0.0, 0.0, 0, 20.0, 0, true)).windows
            }
        }
        assertTrue(windows.isEmpty())
        val result = AdaptiveRangeEstimator { 150_000 }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(SpeedVector(1.0, 0.0, 0.0)), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(WithholdingReason.LEARNING, result.reason)
    }
    @Test fun syntheticFuelTriggerWorksWithMissingRpmAndKeepsTriggerInterval() {
        var clock = 0L
        val learner = DrivingWindowAccumulator("fuel-transition", { clock }, { "window-$clock" })
        var windows = emptyList<DrivingUsageWindow>()
        for (i in 0..125) {
            clock = i * 10_000L
            val soc = if (i <= 25) 80 - i / 5 else 75
            val fuel = if (i <= 25) 0.0 else (1 + (i - 26) / 10) * 0.1
            windows += learner.accept(DrivingSample(clock, clock, i * 0.2, 72.0, soc, fuel, if (i <= 25) 0.0 else null, if (i <= 25) 0 else null, 20.0, 0, true)).windows
        }
        val petrol = windows.single { it.source == UsageSource.PETROL }
        assertEquals(250_000L, petrol.startWallMs)
        assertEquals(1.0, petrol.fuelLitres, 1e-9)
    }
    @Test fun syntheticGapOrMissingBoundaryCannotBeReusedForTransition() {
        for (missing in listOf(false, true)) {
            var clock = 0L
            val learner = DrivingWindowAccumulator("broken-boundary", { clock }, { "window-$clock" })
            for (i in 0..25) {
                clock = i * 10_000L
                learner.accept(DrivingSample(clock, clock, i * 0.2, 72.0, 80 - i / 5, 0.0, 0.0, 0, 20.0, 0, true))
            }
            clock += if (missing) 10_000 else 16_000
            val invalid = learner.accept(DrivingSample(clock, clock, 5.2, 72.0, if (missing) null else 75, 0.1, null, null, 20.0, 0, true))
            assertTrue((if (missing) WindowRejection.MISSING else WindowRejection.GAP) in invalid.rejected)
            var windows = emptyList<DrivingUsageWindow>()
            for (i in 0..99) {
                clock += 10_000
                windows += learner.accept(DrivingSample(clock, clock, 5.4 + i * 0.2, 72.0, 75, 0.1 + (i / 10) * 0.1, null, null, 20.0, 0, true)).windows
            }
            assertTrue(windows.none { it.source == UsageSource.PETROL })
        }
    }
}
