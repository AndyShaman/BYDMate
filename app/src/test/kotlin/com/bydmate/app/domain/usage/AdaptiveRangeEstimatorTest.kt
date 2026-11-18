package com.bydmate.app.domain.usage

import org.junit.Assert.*
import org.junit.Test

class AdaptiveRangeEstimatorTest {
    private val now = 1_000_000_000L
    private val low = SpeedVector(1.0, 0.0, 0.0)
    private fun electric(id: String, drive: String, drop: Int = 5) = DrivingUsageWindow(id, drive, UsageSource.ELECTRIC, now - 1000 - (id.hashCode().toLong() and 0xffff), now, 10.0, 600_000, low, 0.0, 20.0, 60, 60-drop, 0.0, 60-drop, 60, driveCompleted = true)
    @Test fun syntheticWeightedRatioUsesTotals() {
        val windows = listOf(electric("1", "a"), electric("2", "b", 10), electric("3", "c"))
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low, temperatureC = 20.0), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(1.5, result.consumption!!, 1e-9)
        assertEquals(60.0, result.kilometres!!, 1e-9)
    }
    @Test fun syntheticPetrolNeverBorrowsElectric() {
        val windows = listOf(electric("1", "a"), electric("2", "b"), electric("3", "c"))
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.PETROL, windows, PredictionConditions(low), null, null, 60, 20, 80.0, readingAgeMs = 0)
        assertNull(result.kilometres)
        assertEquals(WithholdingReason.LEARNING, result.reason)
    }
    @Test fun syntheticCurrentCannotMeetHistoryFloor() {
        val windows = listOf(electric("1", "a"), electric("2", "b"), electric("3", "current"))
        assertEquals(WithholdingReason.LEARNING, AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low), "current", null, 60, 20, readingAgeMs = 0).reason)
    }
    @Test fun syntheticHeldOutCannotMeetHistoryFloor() {
        val windows = listOf(electric("1", "a"), electric("2", "b"), electric("3", "held"))
        assertEquals(WithholdingReason.LEARNING, AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low), null, "held", 60, 20, readingAgeMs = 0).reason)
    }
    @Test fun syntheticKnownReserveZeroBypassesHistoryButNotStaleReading() {
        val estimator = AdaptiveRangeEstimator { now }
        assertEquals(0.0, estimator.estimate(UsageSource.ELECTRIC, emptyList(), PredictionConditions(low), null, null, 20, 20, readingAgeMs = 0).kilometres!!, 0.0)
        assertEquals(WithholdingReason.STALE_READING, estimator.estimate(UsageSource.ELECTRIC, emptyList(), PredictionConditions(low), null, null, 20, 20, readingAgeMs = 15001).reason)
    }
    @Test fun syntheticFiveMatchedRecentWindowsGiveComparableEvidence() {
        val windows = (1..5).map { electric("$it", "drive${it % 3}") }
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low, temperatureC = 20.0), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(Evidence.COMPARABLE_DRIVING, result.evidence!!.evidence)
        assertNotNull(result.historicalVariationKm)
    }
    @Test fun syntheticSimultaneousCapsMatchWorkedExample() {
        val result = InfluenceCaps.apply(listOf(80.0, 10.0, 10.0, 40.0), setOf(3), 0.25)!!
        val sum = result.sum()
        listOf(0.4, 0.175, 0.175, 0.25).forEachIndexed { i, expected -> assertEquals(expected, result[i] / sum, 1e-8) }
    }
    @Test fun syntheticAutoWaitsForEvidenceAndRequiresTwoKmToSwitch() {
        val tracker = AutoConditionsTracker()
        assertNull(tracker.add(0.5, 30_000, 30.0))
        assertEquals(SpeedClass.LOW, tracker.add(0.5, 30_000, 30.0)!!.speedClass)
        repeat(4) { tracker.add(1.0, 60_000, 30.0) }
        repeat(4) { tracker.add(1.0, 60_000, 100.0) }
        assertEquals(SpeedClass.HIGH, tracker.add(1.0, 60_000, 100.0)!!.speedClass)
    }
    @Test fun syntheticConsumptionSmoothingResetsWhenEvidenceChanges() {
        val smoothing = ConsumptionSmoother()
        assertEquals(1.0, smoothing.update(1.0, 0, "low-matched"), 1e-9)
        assertEquals(1.0 + (1 - kotlin.math.exp(-1.0)) , smoothing.update(2.0, 60_000, "low-matched"), 1e-9)
        assertEquals(3.0, smoothing.update(3.0, 65_000, "high-matched"), 1e-9)
    }
    @Test fun syntheticColdConditionsSelectColdMatchedHistory() {
        val cold = (1..3).map { electric("cold$it", "cold-drive$it", 5).copy(temperatureC = -5.0) }
        val warm = (1..3).map { electric("warm$it", "warm-drive$it", 10).copy(temperatureC = 25.0) }
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, cold + warm, PredictionConditions(low, temperatureC = -5.0), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(2.0, result.consumption!!, 1e-9)
        assertEquals(ConditionsBasis.MATCHED, result.evidence!!.basis)
    }
    @Test fun syntheticDuplicateWindowsCannotCreateHistory() {
        val duplicate = electric("same", "drive")
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, listOf(duplicate, duplicate, duplicate), PredictionConditions(low), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(WithholdingReason.LEARNING, result.reason)
    }
    @Test fun syntheticDifferentSpeedFallsBackToAllConditions() {
        val windows = (1..3).map { electric("$it", "drive$it") }
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(SpeedVector(0.0, 0.0, 1.0)), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(ConditionsBasis.ALL_CONDITIONS, result.evidence!!.basis)
        assertEquals(Evidence.LIMITED_HISTORY, result.evidence!!.evidence)
    }
    @Test fun syntheticSmoothingNeverDelaysReserveZero() {
        var clock = 0L
        val windows = (1..3).map { electric("$it", "drive$it") }
        val session = AdaptiveRangeSession(AdaptiveRangeEstimator { now }, { clock })
        val first = session.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low, temperatureC = 20.0), null, null, 60, 20, readingAgeMs = 0, basisKey = "profile-low")
        assertEquals(80.0, first.kilometres!!, 0.0)
        clock = 1_000
        val zero = session.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low, temperatureC = 20.0), null, null, 20, 20, readingAgeMs = 0, basisKey = "profile-low")
        assertEquals(0.0, zero.kilometres!!, 0.0)
    }
    @Test fun syntheticUnmatchedCurrentDistanceDoesNotRaiseCurrentCap() {
        val windows = (1..3).map { electric("$it", "drive$it") } + electric("current", "current", 20).copy(distanceKm = 20.0)
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(SpeedVector(0.0, 0.0, 1.0)), "current", null, 60, 20, readingAgeMs = 0)
        assertEquals(1.6, result.consumption!!, 1e-8)
    }
    @Test fun syntheticMalformedSocHistoryCannotTeach() {
        val windows = (1..3).map { electric("$it", "drive$it").copy(socStart = 110, socEnd = 105, minSoc = 105, maxSoc = 110) }
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(WithholdingReason.LEARNING, result.reason)
    }
    @Test fun syntheticMissingReadingTimeCannotBeTreatedAsFresh() {
        val windows = (1..3).map { electric("$it", "drive$it") }
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low), null, null, 60, 20)
        assertEquals(WithholdingReason.STALE_READING, result.reason)
    }
    @Test fun syntheticPriorConditionsRestoreOnlyForSameInstallationAndDay() {
        val stored = StoredAutoConditions("install-a", now, AutoConditions(SpeedClass.LOW, PredictionConditions(low, 0.1)))
        assertNotNull(stored.restore("install-a", now + 86_400_000))
        assertNull(stored.restore("install-a", now + 86_400_001))
        assertNull(stored.restore("install-b", now))
    }
    @Test fun syntheticExplicitScenariosDoNotAssumeStopsOrTemperature() {
        val mixed = ExplicitScenario.MIXED.conditions()
        assertEquals(SpeedVector(0.3, 0.5, 0.2), mixed.speed)
        assertNull(mixed.stationaryFraction)
        assertNull(mixed.temperatureC)
    }
    @Test fun syntheticSessionRefreshesHistoryOnFiveSecondSchedule() {
        var clock = 0L
        val session = AdaptiveRangeSession(AdaptiveRangeEstimator { now }, { clock })
        val windows = (1..3).map { electric("$it", "drive$it") }
        val before = session.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low), null, null, 60, 20, readingAgeMs = 0, basisKey = "profile-low")
        assertNull(before.reason)
        clock = 1_000
        val interim = session.estimate(UsageSource.ELECTRIC, emptyList(), PredictionConditions(low), null, null, 60, 20, readingAgeMs = 0, basisKey = "profile-low")
        assertNull(interim.reason)
        clock = 5_000
        val refreshed = session.estimate(UsageSource.ELECTRIC, emptyList(), PredictionConditions(low), null, null, 60, 20, readingAgeMs = 0, basisKey = "profile-low")
        assertEquals(WithholdingReason.LEARNING, refreshed.reason)
    }
    @Test fun syntheticHistoricalVariationUsesCurrentLevelImmediately() {
        var clock = 0L
        val session = AdaptiveRangeSession(AdaptiveRangeEstimator { now }, { clock })
        val windows = (1..5).map { electric("$it", "drive$it") }
        val first = session.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low, temperatureC = 20.0), null, null, 60, 20, readingAgeMs = 0, basisKey = "profile-low")
        clock = 1_000
        val later = session.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low, temperatureC = 20.0), null, null, 40, 20, readingAgeMs = 0, basisKey = "profile-low")
        assertEquals(first.historicalVariationKm!!.start / 2, later.historicalVariationKm!!.start, 1e-9)
    }
    @Test fun syntheticExpiredHistoryCannotTeach() {
        val windows = (1..3).map { electric("$it", "drive$it").copy(endWallMs = now - 91L * 86_400_000) }
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(WithholdingReason.LEARNING, result.reason)
    }
    @Test fun syntheticCoveredDistanceIncludesLowInfluenceMatchedHistory() {
        val recent = (1..5).map { electric("$it", "drive$it") }
        val older = electric("old", "older").copy(distanceKm = 5.0, endWallMs = now - 80L * 86_400_000)
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, recent + older, PredictionConditions(low, temperatureC = 20.0), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(55.0, result.evidence!!.coveredKm, 1e-9)
        assertEquals(5, result.evidence!!.windows)
    }
    @Test fun syntheticDifferentIdsCannotDuplicateTheSameWindowEdges() {
        val first = electric("first", "drive-a")
        val second = electric("second", "drive-b")
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, listOf(first, second, first.copy(id = "retry")), PredictionConditions(low), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(WithholdingReason.LEARNING, result.reason)
    }
    @Test fun syntheticOtherVehicleHistoryCannotTeach() {
        val windows = (1..3).map { electric("$it", "drive$it").copy(profileId = "other-vehicle") }
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low), null, null, 60, 20, readingAgeMs = 0, profileId = "this-vehicle")
        assertEquals(WithholdingReason.LEARNING, result.reason)
    }
    @Test fun syntheticFallbackWhenMatchedWindowsLackEffectiveInfluence() {
        val strong = (1..2).map { electric("strong$it", "strong$it").copy(distanceKm = 20.0) }
        val old = (1..10).map { electric("old$it", "old$it").copy(distanceKm = 5.0, startWallMs = now - 80L * 86_400_000 - 1000 - it, endWallMs = now - 80L * 86_400_000) }
        val other = (1..3).map { electric("other$it", "other$it").copy(distanceKm = 20.0, speed = SpeedVector(0.59, 0.41, 0.0)) }
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, strong + old + other, PredictionConditions(low, temperatureC = 20.0), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(ConditionsBasis.ALL_CONDITIONS, result.evidence!!.basis)
    }
    @Test fun syntheticOversizedHistoricalWindowsCannotTeach() {
        val windows = (1..3).map { electric("$it", "drive$it").copy(distanceKm = 31.0) }
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(WithholdingReason.LEARNING, result.reason)
    }
    @Test fun syntheticPercentilesIncludeLowInfluenceHistory() {
        val main = (0..4).map { electric("main$it", "drive$it", 5 + it) }
        val old = electric("old", "old", 25).copy(distanceKm = 5.0, startWallMs = now - 80L * 86_400_000 - 1000, endWallMs = now - 80L * 86_400_000)
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, main + old, PredictionConditions(low, temperatureC = 20.0), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(40.0 / 0.6, result.historicalVariationKm!!.endInclusive, 1e-9)
    }
    @Test fun syntheticHistoryRetentionKeepsAtMostTwoThousandRecentWindows() {
        val windows = (0..2000).map { electric("$it", "drive$it").copy(endWallMs = now - it) }
        val retained = UsageHistoryRetention.retain(windows, now)
        assertEquals(2000, retained.size)
        assertFalse(retained.any { it.id == "2000" })
    }
    @Test fun syntheticUnfinishedOtherDrivesCannotEstablishHistory() {
        val windows = (1..3).map { electric("$it", "drive$it").copy(driveCompleted = false) }
        val result = AdaptiveRangeEstimator { now }.estimate(UsageSource.ELECTRIC, windows, PredictionConditions(low), null, null, 60, 20, readingAgeMs = 0)
        assertEquals(WithholdingReason.LEARNING, result.reason)
    }
}
