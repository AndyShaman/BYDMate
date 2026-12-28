package com.bydmate.app.data.remote

import android.content.res.Resources
import com.bydmate.app.R
import com.bydmate.app.data.local.entity.IdleDrainEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.domain.battery.V12TrendAlert

internal data class PeriodBounds(
    val now: Long,
    val periodStart: Long,
    val prevStart: Long,
)

internal data class IdleDrainWindowStats(
    val drainKwh: Double,
    val drainHours: Double,
    val prevDrainKwh: Double,
    val nightKwh: Double,
    val prevNightKwh: Double,
)

internal data class InsightWindowSnapshot(
    val periodDays: Int,
    val periodStart: Long,
    val hybrid: Boolean,
    val recentTrips: List<TripEntity>,
    val prevTrips: List<TripEntity>,
    val drainWindow: IdleDrainWindowStats,
)

internal data class InsightLiveInputs(
    val currencyCode: String,
    val liveData: DiParsData?,
    val v12Min: Double?,
    val v12TrendDelta: Double?,
    val v12Alert: V12TrendAlert?,
    val charging: InsightStatsAggregator.ChargingWeek,
)

internal object InsightsWindowBuilder {

    fun summarizeIdleDrains(drains: List<IdleDrainEntity>, periodStart: Long): IdleDrainWindowStats {
        val recentDrains = ArrayList<IdleDrainEntity>()
        val prevDrains = ArrayList<IdleDrainEntity>()
        var drainKwh = 0.0
        var drainHours = 0.0
        var prevDrainKwh = 0.0
        for (d in drains) {
            if (d.startTs >= periodStart) {
                recentDrains.add(d)
                drainKwh += d.kwhConsumed ?: 0.0
                d.endTs?.let { drainHours += (it - d.startTs).toDouble() / 3_600_000.0 }
            } else {
                prevDrains.add(d)
                prevDrainKwh += d.kwhConsumed ?: 0.0
            }
        }
        return IdleDrainWindowStats(
            drainKwh = drainKwh,
            drainHours = drainHours,
            prevDrainKwh = prevDrainKwh,
            nightKwh = InsightStatsAggregator.nightDrainKwh(recentDrains),
            prevNightKwh = InsightStatsAggregator.nightDrainKwh(prevDrains),
        )
    }

    fun buildStats(window: InsightWindowSnapshot, live: InsightLiveInputs): InsightStats {
        val recent = window.recentTrips
        val prev = window.prevTrips
        val consRecent = InsightStatsAggregator.consumptionTrips(recent, window.hybrid)
        val consPrev = InsightStatsAggregator.consumptionTrips(prev, window.hybrid)
        val recentAvgCons = InsightStatsAggregator.avgConsumptionKwhPer100(consRecent)
        val prevAvgCons = InsightStatsAggregator.avgConsumptionKwhPer100(consPrev)
        // Both windows need trips with battery consumption: a DM-i week on fuel has none (#511).
        val consumptionChangePct = pctChange(recentAvgCons, prevAvgCons)
        val tripsWithCons = consRecent.filter { (it.kwhPer100km ?: 0.0) > 0 && (it.distanceKm ?: 0.0) > 1.0 }
        val best = tripsWithCons.minByOrNull { it.kwhPer100km!! }
        val worst = tripsWithCons.maxByOrNull { it.kwhPer100km!! }
        val drains = window.drainWindow

        return InsightStats(
            recentTripCount = recent.size,
            recentKm = recent.sumOf { it.distanceKm ?: 0.0 },
            recentKwh = recent.sumOf { it.kwhConsumed ?: 0.0 },
            recentAvgCons = recentAvgCons,
            recentAvgSpeed = recent.mapNotNull { it.avgSpeedKmh }.averageOrZero(),
            shortTripCount = recent.count { (it.distanceKm ?: 0.0) < 5.0 },
            prevTripCount = prev.size,
            prevKm = prev.sumOf { it.distanceKm ?: 0.0 },
            prevAvgCons = prevAvgCons,
            consumptionChangePct = consumptionChangePct,
            bestTripCons = best?.kwhPer100km,
            bestTripKm = best?.distanceKm,
            worstTripCons = worst?.kwhPer100km,
            recentCost = recent.sumOf { it.cost ?: 0.0 },
            currencyCode = live.currencyCode,
            drainKwh = drains.drainKwh,
            drainHours = drains.drainHours,
            voltage12v = live.liveData?.voltage12v,
            v12TrendDelta = live.v12TrendDelta,
            v12Min = live.v12Min,
            cellDeltaMv = computeCellDeltaMv(live.liveData),
            avgExteriorTemp = recent.mapNotNull { it.exteriorTemp }.averageIntOrNull(),
            acKwhWeek = live.charging.acKwh,
            dcKwhWeek = live.charging.dcKwh,
            acSessionCount = live.charging.acSessions,
            dcSessionCount = live.charging.dcSessions,
            acCostPerKwh = live.charging.acCostPerKwh,
            dcCostPerKwh = live.charging.dcCostPerKwh,
            chargeCostWeek = live.charging.totalCost,
            nightDrainKwh = drains.nightKwh,
            nightDrainSharePct = drains.nightSharePct(),
            v12LowDaysCount = live.v12Alert?.lowDays ?: 0,
            v12TrendWindowDays = live.v12Alert?.windowDays ?: 0,
            v12LatestDailyMin = live.v12Alert?.latestMinV,
        )
    }

    fun buildDynamics(res: Resources, window: InsightWindowSnapshot): List<DynamicMetric> {
        val recentKm = window.recentTrips.sumOf { it.distanceKm ?: 0.0 }
        val prevKm = window.prevTrips.sumOf { it.distanceKm ?: 0.0 }
        return buildList {
            consumptionMetric(res, window)?.let(::add)
            tripsMetric(res, window.recentTrips.size, recentKm, window.prevTrips.size, prevKm)?.let(::add)
            shortTripsMetric(res, window.recentTrips, window.prevTrips)?.let(::add)
            avgDistanceMetric(res, window.recentTrips.size, recentKm, window.prevTrips.size, prevKm)?.let(::add)
            idleMetric(res, window.drainWindow)?.let(::add)
        }
    }

    fun insertNightDrainMetric(
        metrics: MutableList<DynamicMetric>,
        res: Resources,
        drainWindow: IdleDrainWindowStats,
    ) {
        if (metrics.any { it.kind == "night_idle" }) return
        val share = if (drainWindow.drainKwh > 0.1) (drainWindow.nightKwh / drainWindow.drainKwh * 100).toInt() else 0
        val changePct = if (drainWindow.prevNightKwh > 0.1) {
            (drainWindow.nightKwh - drainWindow.prevNightKwh) / drainWindow.prevNightKwh * 100
        } else null
        val metric = DynamicMetric(
            label = res.getString(R.string.insight_metric_night_idle),
            current = res.getString(R.string.insight_night_idle_value, drainWindow.nightKwh, share),
            previous = if (drainWindow.prevNightKwh > 0.1) {
                res.getString(R.string.insight_night_idle_prev, drainWindow.prevNightKwh)
            } else null,
            changePct = changePct,
            sentiment = consumptionSentiment(changePct),
            kind = "night_idle",
        )
        val idleIdx = metrics.indexOfFirst { it.kind == "idle" }
        if (idleIdx >= 0) metrics.add(idleIdx + 1, metric) else metrics.add(metric)
    }

    private fun consumptionMetric(res: Resources, window: InsightWindowSnapshot): DynamicMetric? {
        val recentCons = InsightStatsAggregator.avgConsumptionKwhPer100(
            InsightStatsAggregator.consumptionTrips(window.recentTrips, window.hybrid),
        )
        if (recentCons <= 0) return null
        val prevCons = InsightStatsAggregator.avgConsumptionKwhPer100(
            InsightStatsAggregator.consumptionTrips(window.prevTrips, window.hybrid),
        )
        val pct = if (prevCons > 0) (recentCons - prevCons) / prevCons * 100 else null
        val sectionRes = if (window.periodDays >= 28) {
            R.string.insight_section_month_to_month
        } else {
            R.string.insight_section_week_to_week
        }
        return DynamicMetric(
            label = res.getString(R.string.insight_metric_consumption),
            current = res.getString(R.string.insight_unit_kwh_per_100, recentCons),
            previous = if (prevCons > 0) res.getString(R.string.insight_unit_kwh_per_100_prev, prevCons) else null,
            changePct = pct,
            sentiment = consumptionSentiment(pct),
            section = res.getString(sectionRes),
            kind = "consumption",
        )
    }

    private fun tripsMetric(
        res: Resources,
        recentCount: Int,
        recentKm: Double,
        prevCount: Int,
        prevKm: Double,
    ): DynamicMetric? {
        if (recentCount == 0) return null
        val pct = if (prevCount > 0) (recentCount - prevCount).toDouble() / prevCount * 100 else null
        return DynamicMetric(
            label = res.getString(R.string.insight_metric_trips),
            current = res.getString(R.string.insight_trips_value, recentCount, "%.0f".format(recentKm)),
            previous = if (prevCount > 0) res.getString(R.string.insight_trips_prev, prevCount, "%.0f".format(prevKm)) else null,
            changePct = pct,
            sentiment = "neutral",
            kind = "trips",
        )
    }

    private fun shortTripsMetric(
        res: Resources,
        recentTrips: List<TripEntity>,
        prevTrips: List<TripEntity>,
    ): DynamicMetric? {
        if (recentTrips.isEmpty()) return null
        val shortNow = recentTrips.count { (it.distanceKm ?: 0.0) < 5.0 }
        val pctNow = shortNow * 100 / recentTrips.size
        if (pctNow <= 0) return null
        val pctPrev = if (prevTrips.isNotEmpty()) {
            prevTrips.count { (it.distanceKm ?: 0.0) < 5.0 } * 100 / prevTrips.size
        } else null
        val changePct = if (pctPrev != null && pctPrev > 0) (pctNow - pctPrev).toDouble() / pctPrev * 100 else null
        return DynamicMetric(
            label = res.getString(R.string.insight_metric_short_trips),
            current = res.getString(R.string.insight_short_value, pctNow, shortNow, recentTrips.size),
            previous = if (pctPrev != null) res.getString(R.string.insight_short_prev, pctPrev) else null,
            changePct = changePct,
            sentiment = consumptionSentiment(changePct),
            kind = "short_trips",
        )
    }

    private fun avgDistanceMetric(
        res: Resources,
        recentCount: Int,
        recentKm: Double,
        prevCount: Int,
        prevKm: Double,
    ): DynamicMetric? {
        if (recentCount == 0) return null
        val avgDistNow = recentKm / recentCount
        val avgDistPrev = if (prevCount > 0) prevKm / prevCount else null
        val pct = if (avgDistPrev != null && avgDistPrev > 0) (avgDistNow - avgDistPrev) / avgDistPrev * 100 else null
        return DynamicMetric(
            label = res.getString(R.string.insight_metric_avg_distance),
            current = res.getString(R.string.insight_avg_distance_value, "%.1f".format(avgDistNow)),
            previous = if (avgDistPrev != null) "%.1f".format(avgDistPrev) else null,
            changePct = pct,
            sentiment = efficiencySentiment(pct),
            kind = "avg_distance",
        )
    }

    private fun idleMetric(res: Resources, drainWindow: IdleDrainWindowStats): DynamicMetric? {
        if (drainWindow.drainKwh <= 0.1) return null
        val pct = if (drainWindow.prevDrainKwh > 0.1) {
            (drainWindow.drainKwh - drainWindow.prevDrainKwh) / drainWindow.prevDrainKwh * 100
        } else null
        val drainTimeStr = if (drainWindow.drainHours < 1.0) {
            res.getString(R.string.insight_idle_minutes, "%.0f".format(drainWindow.drainHours * 60))
        } else {
            res.getString(R.string.insight_idle_hours, "%.1f".format(drainWindow.drainHours))
        }
        return DynamicMetric(
            label = res.getString(R.string.insight_metric_idle),
            current = res.getString(R.string.insight_idle_value, "%.1f".format(drainWindow.drainKwh), drainTimeStr),
            previous = if (drainWindow.prevDrainKwh > 0.1) {
                res.getString(R.string.insight_idle_prev, "%.1f".format(drainWindow.prevDrainKwh))
            } else null,
            changePct = pct,
            sentiment = consumptionSentiment(pct),
            kind = "idle",
        )
    }
}

internal fun parseV12History(v12Raw: String?): Pair<Double?, Double?> {
    if (v12Raw == null) return null to null
    return runCatching {
        val arr = org.json.JSONArray(v12Raw)
        val values = (0 until arr.length()).map { arr.getJSONObject(it).getDouble("volts") }
        if (values.size < 2) return@runCatching null to null
        val half = values.size / 2
        values.min() to (values.takeLast(half).average() - values.take(half).average())
    }.getOrDefault(null to null)
}

// Cell delta is diagnostic only on the LFP plateau (SOC 20-80%, BYD's check band, #113).
private fun computeCellDeltaMv(liveData: DiParsData?): Double? {
    val maxV = liveData?.maxCellVoltage ?: return null
    val minV = liveData.minCellVoltage ?: return null
    val soc = liveData.soc ?: return null
    if (soc !in 20..80) return null
    return Math.round((maxV - minV) * 1000.0).toDouble()
}

private fun pctChange(current: Double, previous: Double): Double? =
    if (previous > 0 && current > 0) (current - previous) / previous * 100 else null

private fun List<Double>.averageOrZero(): Double = if (isNotEmpty()) average() else 0.0

private fun List<Int>.averageIntOrNull(): Int? = if (isNotEmpty()) average().toInt() else null

private fun IdleDrainWindowStats.nightSharePct(): Double? =
    if (drainKwh > 0.1) nightKwh / drainKwh * 100.0 else null

private fun consumptionSentiment(changePct: Double?): String = when {
    changePct == null -> "neutral"
    changePct > 0.5 -> "bad"
    changePct < -0.5 -> "good"
    else -> "neutral"
}

private fun efficiencySentiment(changePct: Double?): String = when {
    changePct == null -> "neutral"
    changePct > 0.5 -> "good"
    changePct < -0.5 -> "bad"
    else -> "neutral"
}
