package com.bydmate.app.domain.yearinreview

import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.IdleDrainEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.roundToLong

class YearInReviewCalculatorTest {

    private val utc: ZoneId = ZoneId.of("UTC")

    private fun ts(year: Int, month: Int, day: Int, hour: Int = 12, minute: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, utc).toInstant().toEpochMilli()

    private fun weekdayDate(index: Int): LocalDate {
        var date = LocalDate.of(2026, 1, 1)
        var seen = 0
        while (true) {
            if (date.dayOfWeek != DayOfWeek.SATURDAY && date.dayOfWeek != DayOfWeek.SUNDAY) {
                if (seen == index) return date
                seen++
            }
            date = date.plusDays(1)
        }
    }

    private fun weekendDate(index: Int): LocalDate {
        var date = LocalDate.of(2026, 1, 1)
        var seen = 0
        while (true) {
            if (date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY) {
                if (seen == index) return date
                seen++
            }
            date = date.plusDays(1)
        }
    }

    @Suppress("LongParameterList")
    private fun tripOn(
        date: LocalDate,
        hour: Int = 12,
        distanceKm: Double = 100.0,
        kwhPer100: Double = 18.5,
        avgSpeedKmh: Double = 50.0,
        cost: Double? = null,
        fuelLiters: Double? = null,
        hevKm: Double? = null,
    ): TripEntity {
        val startMs = ts(date.year, date.monthValue, date.dayOfMonth, hour, 0)
        val durationMs = ((distanceKm / avgSpeedKmh) * 3_600_000.0).roundToLong()
        return TripEntity(
            startTs = startMs,
            endTs = startMs + durationMs,
            distanceKm = distanceKm,
            kwhConsumed = distanceKm * kwhPer100 / 100.0,
            kwhPer100km = kwhPer100,
            avgSpeedKmh = avgSpeedKmh,
            cost = cost,
            fuelLiters = fuelLiters,
            hevKm = hevKm,
        )
    }

    private fun weekdayTrips(
        count: Int,
        hour: Int = 12,
        distanceKm: Double = 100.0,
        kwhPer100: Double = 18.5,
        avgSpeedKmh: Double = 50.0,
    ): List<TripEntity> = (0 until count).map { idx ->
        tripOn(
            date = weekdayDate(idx),
            hour = hour,
            distanceKm = distanceKm,
            kwhPer100 = kwhPer100,
            avgSpeedKmh = avgSpeedKmh,
        )
    }

    private fun chargeOn(
        date: LocalDate,
        hour: Int,
        type: String,
        kwhCharged: Double,
        maxPowerKw: Double,
    ): ChargeEntity {
        val startMs = ts(date.year, date.monthValue, date.dayOfMonth, hour, 0)
        return ChargeEntity(
            startTs = startMs,
            endTs = startMs + 3_600_000L,
            kwhCharged = kwhCharged,
            maxPowerKw = maxPowerKw,
            type = type,
            status = "COMPLETED",
        )
    }

    private fun evInput(
        trips: List<TripEntity>,
        charges: List<ChargeEntity> = emptyList(),
        idleDrains: List<IdleDrainEntity> = emptyList(),
        latestSohIn2026: Double? = null,
        carPreset: CarPresetId = CarPresetId.LEOPARD_3,
    ): YearInReviewInput = YearInReviewInput(
        trips = trips,
        charges = charges,
        idleDrains = idleDrains,
        latestSohIn2026 = latestSohIn2026,
        vehicleKind = VehicleKind.EV,
        carPreset = carPreset,
        batteryCapacityKwh = 72.9,
        currencySymbol = "BYN",
        zone = utc,
    )

    @Test
    fun `evEcoDriver yields ECO_NINJA lime palette with qualified SoH and HIGH_SOH bonus`() {
        val trips = weekdayTrips(
            count = 25,
            hour = 9,
            distanceKm = 592.8,
            kwhPer100 = 14.6,
            avgSpeedKmh = 52.0,
        )
        val summary = YearInReviewCalculator.calculate(
            evInput(trips = trips, latestSohIn2026 = 99.0, carPreset = CarPresetId.LEOPARD_3),
        )

        assertEquals(YearRole.ECO_NINJA, summary.role)
        assertEquals(YearPalette.LIME, summary.palette)
        assertEquals(99.0, summary.qualifiedSoh)
        assertEquals(BonusMetricKind.HIGH_SOH, summary.bonusMetric)
        assertEquals(25, summary.tripCount)
        assertEquals(14_820.0, summary.totalKm, 0.1)
        assertEquals(14.6, summary.avgConsKwhPer100, 0.1)
    }

    @Test
    fun `evSpiritedLowSoh yields KILOWATT_BOSS amber palette, hides SoH below 97, and selects COST_PER_100`() {
        val trips = weekdayTrips(
            count = 25,
            hour = 11,
            distanceKm = 200.0,
            kwhPer100 = 23.4,
            avgSpeedKmh = 50.0,
        ).map { it.copy(cost = 10.0) }
        val summary = YearInReviewCalculator.calculate(
            evInput(trips = trips, latestSohIn2026 = 92.0, carPreset = CarPresetId.LEOPARD_3),
        )

        assertEquals(YearRole.KILOWATT_BOSS, summary.role)
        assertEquals(YearPalette.AMBER, summary.palette)
        assertNull(summary.qualifiedSoh)
        assertEquals(BonusMetricKind.COST_PER_100, summary.bonusMetric)
        assertNotNull(summary.costPer100Km)
    }

    @Test
    fun `evNoSohNoTariffs falls back from FULL_CYCLES to TOTAL_KWH below 5 cycles`() {
        val highCycles = YearInReviewCalculator.calculate(
            evInput(trips = weekdayTrips(count = 20, distanceKm = 150.0, kwhPer100 = 18.0)),
        )
        assertNull(highCycles.qualifiedSoh)
        assertNull(highCycles.costPer100Km)
        assertTrue(highCycles.fullCycles >= 5.0)
        assertEquals(BonusMetricKind.FULL_CYCLES, highCycles.bonusMetric)

        val lowCycles = YearInReviewCalculator.calculate(
            evInput(trips = weekdayTrips(count = 15, distanceKm = 80.0, kwhPer100 = 18.0)),
        )
        assertNull(lowCycles.qualifiedSoh)
        assertNull(lowCycles.costPer100Km)
        assertTrue(lowCycles.fullCycles < 5.0)
        assertEquals(BonusMetricKind.TOTAL_KWH, lowCycles.bonusMetric)
    }

    @Test
    fun `dmiTrickster yields HYBRID_TRICKSTER lime palette with EV share and zero fuel streak`() {
        val evOnlyTrips = (0 until 21).map { idx ->
            tripOn(
                date = weekdayDate(idx),
                distanceKm = 160.0,
                kwhPer100 = 15.625,
                fuelLiters = 0.0,
                hevKm = 0.0,
            )
        }
        val hybridTrips = (21 until 25).map { idx ->
            tripOn(
                date = weekdayDate(idx),
                distanceKm = 160.0,
                kwhPer100 = 3.125,
                fuelLiters = 8.0,
                hevKm = 140.0,
            )
        }
        val summary = YearInReviewCalculator.calculate(
            YearInReviewInput(
                trips = evOnlyTrips + hybridTrips,
                vehicleKind = VehicleKind.HYBRID,
                carPreset = CarPresetId.SONG_PLUS,
                zone = utc,
            ),
        )

        assertEquals(YearRole.HYBRID_TRICKSTER, summary.role)
        assertEquals(YearPalette.LIME, summary.palette)
        assertTrue(summary.isHybrid)
        assertEquals(0.86, summary.evKmShare, 0.02)
        assertTrue(summary.maxZeroFuelStreak >= 10)
    }

    @Test
    fun `dmiLongRangeTank yields ALL_RANGE_TANK amber palette with hybrid fuel and kWh rates`() {
        val trips = (0 until 30).map { idx ->
            tripOn(
                date = weekdayDate(idx),
                hour = 10,
                distanceKm = 400.0,
                kwhPer100 = 7.5,
                avgSpeedKmh = 60.0,
                fuelLiters = 14.0,
                hevKm = 260.0,
            )
        }
        val summary = YearInReviewCalculator.calculate(
            YearInReviewInput(
                trips = trips,
                vehicleKind = VehicleKind.HYBRID,
                carPreset = CarPresetId.LEOPARD_5,
                zone = utc,
            ),
        )

        assertEquals(YearRole.ALL_RANGE_TANK, summary.role)
        assertEquals(YearPalette.AMBER, summary.palette)
        assertTrue(summary.isHybrid)
        assertEquals(7_800.0, summary.totalHevKm, 0.1)
        assertEquals(420.0, summary.totalFuelLiters, 0.1)
        assertEquals(3.5, summary.hybridLitersPer100, 0.05)
        assertEquals(summary.totalKwh / 12_000.0 * 100.0, summary.hybridKwhPer100, 0.05)
    }

    @Test
    fun `weekendKing triggers when majority of distance is driven on weekends`() {
        val weekendTrips = (0 until 10).map { idx ->
            tripOn(date = weekendDate(idx), distanceKm = 52.0, kwhPer100 = 18.5, avgSpeedKmh = 48.0)
        }
        val midweekTrips = (0 until 10).map { idx ->
            tripOn(date = weekdayDate(idx), distanceKm = 48.0, kwhPer100 = 18.5, avgSpeedKmh = 48.0)
        }
        val summary = YearInReviewCalculator.calculate(evInput(trips = weekendTrips + midweekTrips))

        assertEquals(YearRole.WEEKEND_KING, summary.role)
        assertEquals(YearPalette.AMBER, summary.palette)
    }

    @Test
    fun `newcomerGate yields FIRST_MILES lime palette for low trip count and distance`() {
        val trips = (0 until 6).map { idx ->
            tripOn(
                date = weekdayDate(idx),
                distanceKm = if (idx == 5) 14.0 else 12.0,
                kwhPer100 = 18.0,
                avgSpeedKmh = 40.0,
            )
        }
        val summary = YearInReviewCalculator.calculate(evInput(trips = trips))

        assertEquals(YearRole.FIRST_MILES, summary.role)
        assertEquals(YearPalette.LIME, summary.palette)
    }

    @Test
    fun `legacy2025TripsExcluded ignores 2025 trips from 2026 totals`() {
        val legacy2025 = TripEntity(
            startTs = ts(2025, 12, 31, 23, 59),
            endTs = ts(2026, 1, 1, 2, 0),
            distanceKm = 5_000.0,
            kwhConsumed = 1_000.0,
            kwhPer100km = 20.0,
            avgSpeedKmh = 60.0,
        )
        val trips2026 = (0 until 12).map { idx ->
            tripOn(
                date = weekdayDate(idx),
                distanceKm = if (idx < 10) 15.0 else 25.0,
                kwhPer100 = 18.0,
            )
        }
        val summary = YearInReviewCalculator.calculate(evInput(trips = listOf(legacy2025) + trips2026))

        assertEquals(12, summary.tripCount)
        assertEquals(200.0, summary.totalKm, 0.01)
    }

    @Test
    fun `jan2027TripsExcludedFrom2026 enforces 2026 boundary and seasonal window`() {
        val jan5 = ts(2027, 1, 5, 12, 0)
        val jan15 = ts(2027, 1, 15, 0, 0)
        val trips2026 = weekdayTrips(count = 12, distanceKm = 100.0)
        val trips2027 = (1..3).map { day ->
            tripOn(date = LocalDate.of(2027, 1, day), distanceKm = 300.0)
        }
        val summary = YearInReviewCalculator.calculate(
            YearInReviewInput(
                trips = trips2026 + trips2027,
                vehicleKind = VehicleKind.EV,
                carPreset = CarPresetId.LEOPARD_3,
                batteryCapacityKwh = 72.9,
                currencySymbol = "BYN",
                nowMs = jan5,
                zone = utc,
            ),
        )

        assertEquals(12, summary.tripCount)
        assertEquals(1_200.0, summary.totalKm, 0.01)
        assertEquals(YearInReviewWindow.endCapMs(utc), YearInReviewWindow.queryEndMs(jan5, utc))
        assertTrue(YearInReviewWindow.isSeasonalWindowOpen(jan5, utc))
        assertFalse(YearInReviewWindow.isSeasonalWindowOpen(jan15, utc))
    }

    @Test
    fun `sedanVsSuvAndCustomThresholds apply model-specific and overridden eco thresholds`() {
        val trips = weekdayTrips(count = 20, distanceKm = 150.0, kwhPer100 = 15.8)

        val sealDefault = YearInReviewCalculator.calculate(evInput(trips = trips, carPreset = CarPresetId.SEAL))
        assertNotEquals(YearRole.ECO_NINJA, sealDefault.role)

        val leopard3 = YearInReviewCalculator.calculate(evInput(trips = trips, carPreset = CarPresetId.LEOPARD_3))
        assertEquals(YearRole.ECO_NINJA, leopard3.role)

        val sealCustom = YearInReviewCalculator.calculate(
            YearInReviewInput(
                trips = trips,
                vehicleKind = VehicleKind.EV,
                carPreset = CarPresetId.SEAL,
                batteryCapacityKwh = 72.9,
                customGoodThreshold = 16.0,
                currencySymbol = "BYN",
                zone = utc,
            ),
        )
        assertEquals(YearRole.ECO_NINJA, sealCustom.role)
    }

    @Test
    fun `remainingRolesCovered classifies all 9 remaining roles with expected palettes`() {
        val baseTrips = weekdayTrips(count = 20, distanceKm = 60.0, kwhPer100 = 18.5, avgSpeedKmh = 50.0)
        val highwayTrips = weekdayTrips(count = 20, hour = 10, distanceKm = 300.0, kwhPer100 = 18.5, avgSpeedKmh = 100.0)
        val nightTrips = weekdayTrips(count = 20, hour = 23, distanceKm = 60.0, kwhPer100 = 18.5, avgSpeedKmh = 55.0)
        val dawnTrips = weekdayTrips(count = 20, hour = 6, distanceKm = 80.0, kwhPer100 = 18.5, avgSpeedKmh = 53.0)
        val cityTrips = (0 until 80).map { idx ->
            tripOn(date = weekdayDate(idx * 2), distanceKm = 8.0, kwhPer100 = 18.5, avgSpeedKmh = 24.0)
        }
        val nonstopTrips = (0 until 180).map { offset ->
            tripOn(date = LocalDate.of(2026, 1, 1).plusDays(offset.toLong()), distanceKm = 40.0, kwhPer100 = 18.5, avgSpeedKmh = 45.0)
        }
        val steadyTrips = (1..12).flatMap { month ->
            listOf(10, 20).map { day -> tripOn(date = LocalDate.of(2026, month, day), distanceKm = 50.0, kwhPer100 = 18.5) }
        }

        val idleDrains = (0 until 40).map { idx ->
            val startMs = ts(2026, 2, 1 + (idx % 20), 14, 0)
            IdleDrainEntity(startTs = startMs, endTs = startMs + 7_200_000L, kwhConsumed = 3.0)
        }
        val dcCharges = (0 until 20).map { idx -> chargeOn(weekdayDate(idx), hour = 14, type = "DC", kwhCharged = 45.0, maxPowerKw = 110.0) }
        val acCharges = (0 until 20).map { idx -> chargeOn(weekdayDate(idx), hour = 23, type = "AC", kwhCharged = 35.0, maxPowerKw = 7.0) }
        val mixedCharges = (0 until 5).map { idx -> chargeOn(weekdayDate(idx), 13, "AC", 30.0, 7.0) } +
            (5 until 10).map { idx -> chargeOn(weekdayDate(idx), 15, "DC", 30.0, 60.0) }

        assertRole(YearRole.HIGHWAY_VOYAGER, YearPalette.AMBER, evInput(trips = highwayTrips))
        assertRole(YearRole.NIGHT_PHANTOM, YearPalette.CYAN, evInput(trips = nightTrips))
        assertRole(YearRole.DAWN_DRIVER, YearPalette.CYAN, evInput(trips = dawnTrips))
        assertRole(YearRole.MOBILE_LOUNGE, YearPalette.CYAN, evInput(trips = baseTrips, idleDrains = idleDrains))
        assertRole(YearRole.FAST_CHARGE_HUNTER, YearPalette.CYAN, evInput(trips = baseTrips, charges = dcCharges))
        assertRole(YearRole.HOME_CHARGER_ZEN, YearPalette.LIME, evInput(trips = baseTrips, charges = acCharges))
        assertRole(YearRole.CITY_SPRINTER, YearPalette.CYAN, evInput(trips = cityTrips))
        assertRole(YearRole.NONSTOP_DRIVER, YearPalette.AMBER, evInput(trips = nonstopTrips))
        assertRole(YearRole.STEADY_FORCE, YearPalette.LIME, evInput(trips = steadyTrips, charges = mixedCharges))
    }

    @Test
    fun `costFormattingAndFactsDedup formats currencies and deduplicates bonus facts`() {
        assertEquals("4.20 €", YearInReviewCalculator.formatCompactCost(4.2, "€"))
        assertEquals("48 ₽", YearInReviewCalculator.formatCompactCost(48.4, "₽"))
        assertEquals("18 500 UZS", YearInReviewCalculator.formatCompactCost(18_500.4, "UZS"))

        val tripsWithCost = weekdayTrips(
            count = 25,
            distanceKm = 200.0,
            kwhPer100 = 18.5,
        ).map { it.copy(cost = 10.0) }
        val idleDrains = (0 until 10).map { idx ->
            val startMs = ts(2026, 3, 1 + idx, 14, 0)
            IdleDrainEntity(startTs = startMs, endTs = startMs + 7_200_000L, kwhConsumed = 2.0)
        }
        val acCharges = (0 until 10).map { idx -> chargeOn(weekdayDate(idx), 23, "AC", 35.0, 7.0) }

        val costBonusSummary = YearInReviewCalculator.calculate(
            YearInReviewInput(
                trips = tripsWithCost,
                charges = acCharges,
                idleDrains = idleDrains,
                latestSohIn2026 = null,
                vehicleKind = VehicleKind.EV,
                carPreset = CarPresetId.LEOPARD_3,
                batteryCapacityKwh = 72.9,
                currencySymbol = "BYN",
                activeRulesCount = 3,
                zone = utc,
            ),
        )
        assertEquals(BonusMetricKind.COST_PER_100, costBonusSummary.bonusMetric)
        assertTrue(costBonusSummary.facts.size <= 2)
        assertTrue(costBonusSummary.facts.none { it is YearFact.CostPer100 })

        val sohBonusSummary = YearInReviewCalculator.calculate(
            YearInReviewInput(
                trips = tripsWithCost,
                charges = acCharges,
                idleDrains = idleDrains,
                latestSohIn2026 = 99.0,
                vehicleKind = VehicleKind.EV,
                carPreset = CarPresetId.LEOPARD_3,
                batteryCapacityKwh = 72.9,
                currencySymbol = "BYN",
                activeRulesCount = 3,
                zone = utc,
            ),
        )
        assertEquals(BonusMetricKind.HIGH_SOH, sohBonusSummary.bonusMetric)
        assertTrue(sohBonusSummary.facts.size <= 2)
        assertTrue(sohBonusSummary.facts.none { it is YearFact.HighSohCycles })
    }

    private fun assertRole(expectedRole: YearRole, expectedPalette: YearPalette, input: YearInReviewInput) {
        val summary = YearInReviewCalculator.calculate(input)
        assertEquals("Unexpected role for $expectedRole", expectedRole, summary.role)
        assertEquals("Unexpected palette for $expectedRole", expectedPalette, summary.palette)
    }
}
