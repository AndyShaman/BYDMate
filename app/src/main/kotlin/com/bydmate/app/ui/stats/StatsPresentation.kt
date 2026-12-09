package com.bydmate.app.ui.stats

import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.domain.usage.RangeSetup
import com.bydmate.app.domain.usage.RealRangePolicy
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.TemperatureBand
import kotlin.math.roundToInt

enum class RangeSource { BATTERY, PETROL }

data class CarVsRealityPart(val realFullKm: Double, val carFullKm: Int, val percent: Int)

data class CarVsReality(val battery: CarVsRealityPart?, val petrol: CarVsRealityPart?)

data class BandBar(val band: TemperatureBand, val fullKm: Double?, val notEnough: Boolean, val isCurrent: Boolean)

enum class StatsSection { SETUP_PROMPT, CAR_VS_REALITY, TEMPERATURE, SUMMARY, LINKS }

/**
 * Full-battery and full-tank equivalents, so the figure stays the same while the battery drains.
 * A part is null (hidden) until the car's own full-battery or full-tank figure was recorded.
 */
fun carVsReality(rates: RealRangeRates, setup: RangeSetup): CarVsReality {
    val battery = rates.carFull.evFullKm?.takeIf { it > 0 }?.let { car ->
        part(fullBatteryKm(rates.electric.all.rate, setup), car)
    }
    val petrol = rates.carFull.fuelFullKm?.takeIf { it > 0 }?.let { car ->
        part(fullTankKm(rates.petrol.all.rate, setup), car)
    }
    return CarVsReality(battery, petrol)
}

/** One entry per temperature band in band order. A band with no window yet has no value. */
fun bandBars(
    rates: RealRangeRates,
    setup: RangeSetup,
    source: RangeSource,
    currentBand: TemperatureBand?,
): List<BandBar> {
    val rateSet = if (source == RangeSource.BATTERY) rates.electric else rates.petrol
    val minKm = if (source == RangeSource.BATTERY) RealRangePolicy.ELECTRIC_BAND_MIN_KM else RealRangePolicy.PETROL_BAND_MIN_KM
    return TemperatureBand.entries.map { band ->
        val learned = rateSet.bands[band]
        val fullKm = learned?.let {
            if (source == RangeSource.BATTERY) fullBatteryKm(it.rate, setup) else fullTankKm(it.rate, setup)
        }
        BandBar(band, fullKm, notEnough = learned == null || learned.learnedKm < minKm, isCurrent = band == currentBand)
    }
}

fun statsSections(kind: VehicleKind, setupDone: Boolean): List<StatsSection> = when {
    kind != VehicleKind.HYBRID -> listOf(StatsSection.SUMMARY, StatsSection.LINKS)
    !setupDone -> listOf(StatsSection.SETUP_PROMPT, StatsSection.SUMMARY, StatsSection.LINKS)
    else -> listOf(StatsSection.CAR_VS_REALITY, StatsSection.TEMPERATURE, StatsSection.SUMMARY, StatsSection.LINKS)
}

private fun fullBatteryKm(percentPerKm: Double, setup: RangeSetup) = (100 - setup.engineStartPercent) / percentPerKm

private fun fullTankKm(litresPerKm: Double, setup: RangeSetup) =
    setup.tankLitres * (100 - setup.petrolReservePercent) / 100.0 / litresPerKm

private fun part(realFullKm: Double, carFullKm: Int) =
    CarVsRealityPart(realFullKm, carFullKm, (realFullKm / carFullKm * 100).roundToInt())
