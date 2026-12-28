package com.bydmate.app.domain.cost

import android.util.Log
import androidx.room.withTransaction
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TariffPeriodEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.repository.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToLong

/** What one [CostCalculator.recalculate] pass touched. */
data class RecalcResult(
    val charges: Int = 0,
    val trips: Int = 0,
    val skippedManual: Int = 0,
)

/**
 * A trip [CostCalculator.priceUncostedTrips] prices: one with no cost yet, or (DM-i) one priced
 * before its litres arrived, given [fuelCost] for those litres.
 */
private fun TripEntity.needsPrice(fuelCost: Double?): Boolean =
    if (cost == null) kwhConsumed != null || fuelCost != null else this.fuelCost == null && fuelCost != null

/** Measured AC/DC losses derived from the charges where a meter reading was typed in. */
data class MeasuredLosses(
    val acPct: Double?,
    val acSamples: Int,
    val dcPct: Double?,
    val dcSamples: Int,
) {
    val hasAny: Boolean get() = acSamples > 0 || dcSamples > 0
}

/**
 * The single place where a price is attached to a charge or a trip. Everything else —
 * the charging detector, the voice agent, the history importer, the settings screen —
 * goes through here, so a rate change made retroactively lands everywhere at once.
 */
@Singleton
class CostCalculator(
    private val tariffPeriodDao: TariffPeriodDao,
    private val chargeDao: ChargeDao,
    private val tripDao: TripDao,
    private val settingsRepository: SettingsRepository,
) {
    private var appDatabase: AppDatabase? = null

    @Inject
    constructor(
        tariffPeriodDao: TariffPeriodDao,
        chargeDao: ChargeDao,
        tripDao: TripDao,
        settingsRepository: SettingsRepository,
        appDatabase: AppDatabase,
    ) : this(tariffPeriodDao, chargeDao, tripDao, settingsRepository) {
        this.appDatabase = appDatabase
    }

    private val _pricingVersion = MutableStateFlow(0L)

    /** Bumped after every [recalculate], so a screen holding a rate knows to read it again. */
    val pricingVersion: StateFlow<Long> = _pricingVersion.asStateFlow()

    /**
     * Current periods. A fresh install has none (the seeding migration only runs on an
     * upgrade), so the first read creates one out of the flat tariff settings.
     */
    suspend fun schedule(): TariffSchedule {
        val stored = tariffPeriodDao.getAllAsc()
        if (stored.isNotEmpty()) return TariffSchedule(stored)
        val seed = TariffPeriodEntity(
            startTs = 0L,
            homeRate = settingsRepository.getHomeTariff(),
            dcRate = settingsRepository.getDcTariff(),
            tripRule = settingsRepository.getTripCostTariffKey(),
        )
        tariffPeriodDao.insert(seed)
        Log.i(TAG, "period seeded start=0 home=${seed.homeRate} dc=${seed.dcRate} " +
            "loss=${seed.acLossPct}/${seed.dcLossPct} rule=${seed.tripRule}")
        return TariffSchedule(tariffPeriodDao.getAllAsc())
    }

    /** Price for a charge that is being created right now (detector, agent, manual add). */
    suspend fun costForNewCharge(
        startTs: Long,
        type: String?,
        kwhCharged: Double?,
        meterKwh: Double? = null,
    ): Double? {
        val period = schedule().periodAt(startTs) ?: return null
        val cost = TariffSchedule.chargeCost(period, type, kwhCharged, meterKwh)
        Log.d(TAG, "charge cost ts=$startTs type=$type kwh=$kwhCharged meter=$meterKwh " +
            "rate=${TariffSchedule.rateFor(period, type)} loss=${TariffSchedule.lossPctFor(period, type)}% -> $cost")
        return cost
    }

    /**
     * Re-prices every charge and trip in [fromTs]..[toTs] against the current periods.
     * Charges the user priced by hand are left alone. Charges go first: the trips priced by
     * the `charges` rule read the costs this pass just wrote.
     */
    suspend fun recalculate(fromTs: Long, toTs: Long): RecalcResult {
        Log.i(TAG, "recalc start from=$fromTs to=$toTs")
        val schedule = schedule()
        if (schedule.isEmpty) {
            Log.w(TAG, "recalc skipped: no tariff periods")
            return RecalcResult()
        }

        val capacity = settingsRepository.getBatteryCapacity()
        val result = appDatabase.runInTx {
            val chargePass = repriceCharges(schedule, fromTs, toTs)

            // Built after the charge pass so the weighted price sees the new costs, and from the
            // FULL history so a trip at the start of the range is still priced off older charges.
            val timeline = BatteryPriceTimeline(chargeDao.getCompletedForPricing(toTs), capacity)
            val tripsUpdated = repriceTrips(schedule, timeline, fromTs, toTs)
            chargePass.copy(trips = tripsUpdated)
        }

        Log.i(TAG, "recalc from=$fromTs to=$toTs charges=${result.charges} trips=${result.trips} " +
            "skippedManual=${result.skippedManual}")
        _pricingVersion.update { it + 1 }
        return result
    }

    /** Charge half of [recalculate]; the trip count of the result stays at zero. */
    private suspend fun repriceCharges(
        schedule: TariffSchedule,
        fromTs: Long,
        toTs: Long,
    ): RecalcResult {
        var updated = 0
        var skippedManual = 0
        for (charge in chargeDao.getInRangeAsc(fromTs, toTs)) {
            if (charge.costManual) {
                skippedManual++
                continue
            }
            val cost = schedule.periodAt(charge.startTs)?.let { period ->
                TariffSchedule.chargeCost(period, charge.type, charge.kwhCharged, charge.meterKwh)
            }
            if (cost != null && charge.cost != cost) {
                chargeDao.updateCost(charge.id, cost)
                updated++
            }
        }
        return RecalcResult(charges = updated, skippedManual = skippedManual)
    }

    /** Trip half of [recalculate]; returns how many rows changed price. */
    private suspend fun repriceTrips(
        schedule: TariffSchedule,
        timeline: BatteryPriceTimeline,
        fromTs: Long,
        toTs: Long,
    ): Int {
        var updated = 0
        for (trip in tripDao.getWithEnergyInRange(fromTs, toTs)) {
            val period = schedule.periodAt(trip.startTs) ?: continue
            val electricityCost = trip.kwhConsumed?.let { it * tripRate(period, trip.startTs, timeline) }
            // DM-i: the fuel part follows the litre price of the trip's own period.
            val fuelCost = fuelCost(trip, period.fuelPricePerLiter)
            val cost = if (fuelCost == null) electricityCost else (electricityCost ?: 0.0) + fuelCost
            if (trip.cost != cost || trip.fuelCost != fuelCost) {
                tripDao.updateCost(trip.id, cost, fuelCost)
                updated++
            }
        }
        return updated
    }

    /**
     * Prices trips that carry energy but no cost yet, each by its own period. Trips that
     * already have a cost are left untouched — this is the import path, not a recalculation.
     * On a DM-i a trip that burned fuel also gets [TripEntity.fuelCost] at the litre price of its
     * period and a [TripEntity.cost] of electricity plus fuel; a period without a litre price
     * leaves the cost electricity only. A priced trip whose litres arrived later gets only the
     * fuel part added to its cost.
     */
    suspend fun priceUncostedTrips(trips: List<TripEntity>): Int {
        if (trips.isEmpty()) return 0
        val schedule = schedule()
        if (schedule.isEmpty) return 0
        val priceable = trips.filter {
            it.needsPrice(fuelCost(it, schedule.periodAt(it.startTs)?.fuelPricePerLiter))
        }
        if (priceable.isEmpty()) return 0
        val timeline = BatteryPriceTimeline(
            chargeDao.getCompletedForPricing(priceable.maxOf { it.startTs }),
            settingsRepository.getBatteryCapacity(),
        )
        val priced = appDatabase.runInTx {
            var count = 0
            for (trip in priceable) {
                val kwh = trip.kwhConsumed
                val period = schedule.periodAt(trip.startTs)
                // A trip priced before its litres arrived keeps its cost as the electricity part.
                val electricityCost = trip.cost
                    ?: if (kwh != null && period != null) kwh * tripRate(period, trip.startTs, timeline) else null
                val fuelCost = fuelCost(trip, period?.fuelPricePerLiter)
                when {
                    fuelCost != null -> tripDao.updateCost(trip.id, (electricityCost ?: 0.0) + fuelCost, fuelCost)
                    electricityCost != null -> tripDao.updateCost(trip.id, electricityCost, trip.fuelCost)
                    else -> continue
                }
                count++
            }
            count
        }
        Log.i(TAG, "priced uncosted trips=$priced")
        return priced
    }

    /** DM-i fuel part of a trip's cost, rounded to 0.01; null without a price or without litres. */
    private fun fuelCost(trip: TripEntity, pricePerLiter: Double?): Double? {
        val liters = trip.fuelLiters
        if (pricePerLiter == null || liters == null || liters <= 0.0) return null
        return (liters * pricePerLiter * 100.0).roundToLong() / 100.0
    }

    /**
     * Price per kWh for a trip starting at [ts], by the same rule a saved trip is priced with:
     * the dashboard counters and the Telegram report put it on the trip under way.
     */
    suspend fun tripRateAt(ts: Long): Double {
        val period = schedule().periodAt(ts) ?: return settingsRepository.getHomeTariff()
        TariffSchedule.fixedTripRate(period)?.let { return it }
        val timeline = BatteryPriceTimeline(chargeDao.getCompletedForPricing(ts), settingsRepository.getBatteryCapacity())
        return tripRate(period, ts, timeline)
    }

    /** Price per kWh for one trip under [period]. */
    private fun tripRate(
        period: TariffPeriodEntity,
        tripStartTs: Long,
        timeline: BatteryPriceTimeline,
    ): Double {
        TariffSchedule.fixedTripRate(period)?.let { return it }
        return timeline.tripPriceAt(tripStartTs)?.pricePerKwh ?: period.homeRate
    }

    /**
     * Average losses the driver actually measured: for every session with a meter reading,
     * `1 - pack intake / meter`. Feeds the hint under the periods list; null when nothing
     * of that type was ever measured.
     */
    suspend fun measuredLosses(): MeasuredLosses {
        val samples = chargeDao.getWithMeterReading()
            .mapNotNull { charge ->
                val meter = charge.meterKwh ?: return@mapNotNull null
                val kwh = charge.kwhCharged ?: return@mapNotNull null
                if (meter <= kwh || meter <= 0.0) return@mapNotNull null
                TariffSchedule.isDc(charge.type) to (1.0 - kwh / meter) * 100.0
            }
        val ac = samples.filterNot { it.first }.map { it.second }
        val dc = samples.filter { it.first }.map { it.second }
        return MeasuredLosses(
            acPct = ac.takeIf { it.isNotEmpty() }?.average(),
            acSamples = ac.size,
            dcPct = dc.takeIf { it.isNotEmpty() }?.average(),
            dcSamples = dc.size,
        )
    }

    companion object {
        const val TAG = "TARIFF"
    }
}

private suspend inline fun <T> AppDatabase?.runInTx(crossinline block: suspend () -> T): T =
    if (this != null) withTransaction { block() } else block()
