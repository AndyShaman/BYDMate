package com.bydmate.app.data.remote

import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.IdleDrainEntity
import com.bydmate.app.data.local.entity.TripEntity
import java.util.Calendar

/** Pure helpers for [InsightStats] aggregation — unit-testable without Room. */
object InsightStatsAggregator {

    data class ChargingWeek(
        val acKwh: Double,
        val dcKwh: Double,
        val acSessions: Int,
        val dcSessions: Int,
        val acCostPerKwh: Double?,
        val dcCostPerKwh: Double?,
        val totalCost: Double,
    )

    /**
     * The trips the kWh/100 rules rate: on a DM-i only those known to have burned no fuel (the kWh
     * of a trip the engine helped, or may have helped, do not rate electric consumption), on an EV
     * all of them.
     */
    fun consumptionTrips(trips: List<TripEntity>, hybrid: Boolean): List<TripEntity> =
        if (hybrid) trips.filter { it.fuelLiters == 0.0 } else trips

    /** Average kWh/100km over trips with known energy and distance (confirmed zero-km idle included). */
    fun avgConsumptionKwhPer100(trips: List<TripEntity>): Double {
        val km = trips.filter { it.kwhConsumed != null }.sumOf { it.distanceKm ?: 0.0 }
        if (km <= 0.0) return 0.0
        val kwh = trips.filter { it.distanceKm != null }.sumOf { it.kwhConsumed ?: 0.0 }
        return kwh / km * 100.0
    }

    /** Idle sessions that started between 22:00 and 05:59 local time. */
    fun nightDrainKwh(drains: List<IdleDrainEntity>): Double {
        val cal = Calendar.getInstance()
        return drains.sumOf { drain ->
            val kwh = drain.kwhConsumed ?: return@sumOf 0.0
            if (isNightHour(cal, drain.startTs)) kwh else 0.0
        }
    }

    fun isNightHour(cal: Calendar, timestampMs: Long): Boolean {
        cal.timeInMillis = timestampMs
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return hour >= 22 || hour < 6
    }

    fun chargingWeek(charges: List<ChargeEntity>): ChargingWeek {
        val ac = charges.filter { it.type.equals("AC", ignoreCase = true) }
        val dc = charges.filter { it.type.equals("DC", ignoreCase = true) }
        val acKwh = ac.sumOf { it.kwhCharged ?: 0.0 }
        val dcKwh = dc.sumOf { it.kwhCharged ?: 0.0 }
        val acCost = ac.sumOf { it.cost ?: 0.0 }
        val dcCost = dc.sumOf { it.cost ?: 0.0 }
        return ChargingWeek(
            acKwh = acKwh,
            dcKwh = dcKwh,
            acSessions = ac.size,
            dcSessions = dc.size,
            acCostPerKwh = if (acKwh > 0.1 && acCost > 0) acCost / acKwh else null,
            dcCostPerKwh = if (dcKwh > 0.1 && dcCost > 0) dcCost / dcKwh else null,
            totalCost = acCost + dcCost,
        )
    }
}
