package com.bydmate.app.data.repository

import com.bydmate.app.data.local.entity.ObservedTripEvidence
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import com.bydmate.app.data.trips.HybridTripReset
import com.bydmate.app.data.trips.ResetFrame
import com.bydmate.app.data.trips.TripCounterUi
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.data.trips.TripSource
import com.bydmate.app.data.trips.parseResetJson
import com.bydmate.app.data.usage.ReconciliationReason
import com.bydmate.app.data.usage.UsageMetric
import com.bydmate.app.data.usage.UsageMetric.*
import com.bydmate.app.data.usage.UsageReconciler
import com.bydmate.app.domain.cost.TariffSchedule
import com.bydmate.app.domain.usage.MetricCoverage
import com.bydmate.app.domain.usage.ReadingProvenance
import com.bydmate.app.domain.usage.ScopeGap
import com.bydmate.app.domain.usage.ScopeRecord
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal val TripResetState.usageFrom: Long
    get() = hybridCut?.wallMs?.takeIf { it <= resetTs } ?: usageResetTs ?: resetTs.takeUnless { it == 0L } ?: Long.MIN_VALUE

/** Select the owning source before cutting. A failed cut must never admit a suppressed rival. */
internal fun accountTripCounter(
    reset: TripResetState,
    records: List<ScopeRecord>,
    frames: List<UsageCheckpointEntity>,
    trips: List<TripEntity>,
    gaps: List<ScopeGap>,
    tariff: TariffSchedule,
    liveUnknown: Boolean,
    reconciler: UsageReconciler = UsageReconciler(),
): TripCounterUi {
    val cut = reset.hybridCut?.takeIf { it.wallMs <= reset.resetTs }
    val from = reset.usageFrom
    val wholeDrive = reset.usageWholeDriveId
    val relevant = records.filter { it.record.endMs > from || wholeDrive != null && it.driveId == wholeDrive }
        .associateBy { it.record.id }
    val selection = reconciler.selectMetrics(relevant.values.map { it.record })
    val frameByRecord = frames.associateBy(::checkpointRecordId)
    val tripByRecord = trips.associateBy { "trip:${it.id}" }
    val cutFrame = frames.singleOrNull { it.driveId == cut?.frame?.driveId && it.legId == cut?.frame?.legId }

    val countedTrips = mutableSetOf<String>()
    val totals = mutableMapOf<UsageMetric, MetricCoverage>()
    var fuelCost: Double? = null
    var unpricedFuel = false
    for (metric in UsageMetric.entries) {
        var partial = liveUnknown || gaps.any { (it.endMs > from || wholeDrive != null && it.driveId == wholeDrive) && metric in it.metrics } ||
            selection.reasons[metric].orEmpty().any { it != ReconciliationReason.MISSING_OR_PARTIAL_METRIC } ||
            relevant.values.any { it.record.metrics[metric]?.amountKnown == false }
        var total: MetricCoverage? = null
        for ((id, full) in selection.contributions[metric].orEmpty()) {
            val item = relevant.getValue(id)
            val row = item.record
            val whole = wholeDrive != null && item.driveId == wholeDrive
            val amount = if (whole || row.startMs >= from) full
                else cut?.let { cutMetric(it, metric, item, frameByRecord[id] ?: cutFrame, tripByRecord[id]) }
            if (amount == null) {
                partial = true
                continue
            }
            total = total?.plus(amount) ?: amount
            if (row.finalized) countedTrips += id
            if (metric == FUEL) {
                val period = tariff.periodAt(if (whole) row.startMs else maxOf(row.startMs, from))
                val price = period?.fuelPricePerLiter?.takeIf { it.isFinite() && it >= 0 }
                if (price != null && tariff.periodAt(row.endMs - 1)?.startTs == period.startTs) {
                    fuelCost = (fuelCost ?: 0.0) + amount.amount * price
                } else unpricedFuel = true
            }
        }
        if (total != null || partial) {
            totals[metric] = total?.copy(hasUnknown = total.hasUnknown || partial) ?: coverage(null)
        }
    }
    val kwh = totals[ELECTRICITY]?.amount ?: 0.0
    return TripCounterUi(
        km = totals[DISTANCE]?.amount ?: 0.0,
        kwh = kwh,
        drivingKwh = kwh,
        idleKwh = 0.0,
        cost = 0.0,
        tripCount = countedTrips.size,
        drivingMs = totals[DURATION]?.amount?.toLong() ?: 0L,
        resetTs = reset.resetTs,
        usageMetrics = totals,
        fuelCost = fuelCost,
        fuelCostPartial = unpricedFuel || totals[FUEL]?.hasUnknown == true,
    )
}

private fun cutMetric(
    cut: HybridTripReset,
    metric: UsageMetric,
    item: ScopeRecord,
    checkpoint: UsageCheckpointEntity?,
    trip: TripEntity?,
): MetricCoverage? {
    val row = item.record
    if (item.driveId != cut.frame.driveId || row.legId != cut.frame.legId) return null
    val baseline = cut.metrics.getValue(metric)
    if (baseline.requirement == UsageCutBaseline.UNAVAILABLE) return null

    val compatibleFrame = checkpoint?.takeIf {
        it.startTs == row.startMs && (it.endTs ?: it.lastWallTs) == row.endMs &&
            it.lastWallTs != null && it.lastWallTs > cut.wallMs &&
            ResetFrame.from(it)?.includes(cut.frame) == true
    }
    val raw = trip?.let { rawPostCut(it, cut, metric) }
    fun preferObserved(observed: MetricCoverage, native: Boolean): Boolean =
        trip == null || metric == DURATION || !trip.hasFullSource(metric) ||
            trip.source == TripSource.NATIVE_POLLING && native ||
            raw != null && abs(raw.amount - observed.amount) <= 1e-7 &&
                (metric == DISTANCE || abs(raw.coveredKm - observed.coveredKm) <= 1e-7)

    if (compatibleFrame != null) {
        val observed = checkpointMetrics(compatibleFrame).getValue(metric)
        val scoped = observed.takeIf { it.amountKnown }?.let {
            deltaCoverage(metric, baseline.subtotal, it, compatibleFrame.lastWallTs!! < row.endMs)
        }
        if (scoped != null && preferObserved(scoped, compatibleFrame.recordingSource.equals("native", true))) return scoped
    }
    if (trip == null) return null

    val evidence = trip.observedEvidence
    val source = ObservedResetSource.decode(evidence?.resetSource)
    if (evidence != null && source != null && source.endMs == row.endMs && source.frame.startMs == row.startMs &&
        source.frame.includes(cut.frame) && metric in source.metrics) {
        val observed = evidence.metric(metric)
        val scoped = observed.takeIf { it.amountKnown }?.let { deltaCoverage(metric, baseline.subtotal, it, false) }
        if (scoped != null && preferObserved(scoped, source.frame.source.equals("native", true))) return scoped
    }

    // Imported full-source totals can include another leg. A raw lifetime counter delta
    // from the producer cut to an observed row end is independent of that larger baseline.
    return raw
}

private fun deltaCoverage(
    metric: UsageMetric,
    before: MetricCoverage?,
    after: MetricCoverage,
    unknownTail: Boolean,
): MetricCoverage? {
    if (before == null) return null
    val amount = delta(before.amount, after.amount) ?: return null
    val time = after.coveredMs - before.coveredMs
    if (time < 0) return null
    // A cumulative subtotal can retain a known prefix while every post-cut sample is missing.
    val hasRateCoverage = metric == FUEL || metric == ELECTRICITY || metric == ENGINE_DISTANCE
    if (hasRateCoverage && time == 0L) return null
    if (metric == DISTANCE && amount == 0.0 && after.hasUnknown) return null
    if (metric == DURATION && amount == 0.0) return null
    val matched = if (before.distanceMatchedAmount != null && after.distanceMatchedAmount != null)
        delta(before.distanceMatchedAmount, after.distanceMatchedAmount) else null
    val km = if (matched != null) delta(before.coveredKm, after.coveredKm) else null
    return coverage(amount, km, time, matched, after.hasUnknown || unknownTail ||
        (hasRateCoverage && km == null), after.provenance)
}

private fun rawPostCut(trip: TripEntity, cut: HybridTripReset, metric: UsageMetric): MetricCoverage? {
    val distance = postCutCounter(
        trip.distanceKm, trip.odometerStartKm.takeIf { trip.odometerStartProvenance.equals("observed", true) },
        trip.odometerEndKm.takeIf { trip.odometerEndProvenance.equals("observed", true) },
        cut.metrics.getValue(DISTANCE).raw,
    )
    val raw = cut.metrics.getValue(metric).raw
    val amount = when (metric) {
        DISTANCE -> distance
        FUEL -> postCutCounter(trip.fuelLiters, trip.fuelTotalStart, trip.fuelTotalEnd, raw)
        ENGINE_DISTANCE -> postCutCounter(trip.hevKm, trip.mileageHevStart, trip.mileageHevEnd, raw)
        ELECTRICITY, DURATION -> null
    } ?: return null
    val matched = amount.takeIf { metric != DISTANCE && distance != null }
    return coverage(amount, distance, matched = matched, provenance = ReadingProvenance.TRIP_BOUNDARIES)
}

private fun postCutCounter(full: Double?, first: Double?, last: Double?, rawCut: Double?): Double? {
    if (full == null || first == null || last == null || rawCut == null ||
        listOf(full, first, last, rawCut).any { !it.isFinite() || it < 0 }) return null
    if (abs(last - first - full) > 1e-7 || rawCut < first || rawCut > last) return null
    return last - rawCut
}

private fun delta(before: Double, after: Double): Double? =
    (after - before).takeIf { it >= -1e-9 }?.coerceAtLeast(0.0)

private fun TripEntity.hasFullSource(metric: UsageMetric) = when (metric) {
    DISTANCE -> distanceKm != null
    DURATION -> false
    FUEL -> fuelLiters != null
    ELECTRICITY -> kwhConsumed != null
    ENGINE_DISTANCE -> hevKm != null
}

private fun ObservedTripEvidence.metric(metric: UsageMetric) = when (metric) {
    DISTANCE -> coverage(distanceKnownSubtotal, unknown = distanceMissingInterval != false, provenance = ReadingProvenance.CONTINUOUS)
    DURATION -> coverage(observedDurationMs?.toDouble(), unknown = durationMissingInterval != false, provenance = ReadingProvenance.CONTINUOUS)
    FUEL -> coverage(fuelKnownSubtotal, fuelCoveredKm, fuelCoveredMs, fuelDistanceMatchedAmount,
        fuelMissingInterval != false, ReadingProvenance.CONTINUOUS)
    ELECTRICITY -> coverage(electricKnownSubtotal, electricCoveredKm, electricCoveredMs, electricDistanceMatchedAmount,
        electricMissingInterval != false, ReadingProvenance.CONTINUOUS)
    ENGINE_DISTANCE -> coverage(engineDistanceAmount, engineDistanceCoveredKm, engineDistanceCoveredMs,
        engineDistanceMatchedAmount, engineDistanceProvenance != "CONTINUOUS",
        if (engineDistanceProvenance == "CONTINUOUS") ReadingProvenance.CONTINUOUS else ReadingProvenance.INFERRED)
}

/** Proof travels only with metrics actually copied from this frame during retirement. */
internal data class ObservedResetSource(val frame: ResetFrame, val endMs: Long, val metrics: Set<UsageMetric>) {
    fun encode(): String = JSONObject().put("v", 1).put("frame", frame.json()).put("end", endMs)
        .put("metrics", JSONArray(metrics.map { it.name })).toString()

    companion object {
        fun decode(encoded: String?): ObservedResetSource? = parseResetJson(encoded) { json ->
            require(json.getInt("v") == 1)
            val metrics = json.getJSONArray("metrics")
            ObservedResetSource(ResetFrame.parse(json.getJSONObject("frame")), json.getLong("end"),
                (0 until metrics.length()).map { UsageMetric.valueOf(metrics.getString(it)) }.toSet())
        }
    }
}
