package com.bydmate.app.domain.usage

object UsageMath {
    fun electricKmPerSoc(windows: List<Pair<Double, Double>>): Double? = ratio(windows, true)
    fun petrolLitresPerKm(windows: List<Pair<Double, Double>>): Double? = ratio(windows, false)
    private fun ratio(windows: List<Pair<Double, Double>>, electric: Boolean): Double? {
        if (windows.isEmpty() || windows.any { !it.first.isFinite() || !it.second.isFinite() || it.first <= 0 || it.second <= 0 }) return null
        val distance = windows.sumOf { it.first }; val amount = windows.sumOf { it.second }
        return (if (electric) distance / amount else amount / distance).takeIf { it.isFinite() && it > 0 }
    }
}

/** Stateless prediction: current-drive windows cannot establish historical support. */
class AdaptiveRangeEstimator(private val nowWallMs: () -> Long) {
    fun estimate(source: UsageSource, windows: List<DrivingUsageWindow>, conditions: PredictionConditions,
        currentDriveId: String?, heldOutDriveId: String?, level: Int?, reserve: Int?,
        tankLitres: Double? = null, readingAgeMs: Long = -1, gaugeEnabled: Boolean = true, profileId: String = ""): RangeEstimate {
        fun withheld(reason: WithholdingReason, evidence: RangeEvidence? = null) = RangeEstimate(null, null, evidence, reason)
        if (reserve == null || reserve !in 0..100 || (source == UsageSource.PETROL && (tankLitres == null || !tankLitres.isFinite() || tankLitres <= 0))) return withheld(WithholdingReason.MISSING_CONFIGURATION)
        if (!gaugeEnabled) return withheld(WithholdingReason.DISABLED_GAUGE)
        if (level == null || level !in 0..100 || !conditions.speed.isValid()) return withheld(WithholdingReason.INVALID_READING)
        if (readingAgeMs !in 0..UsagePolicy.MAX_SAMPLE_AGE_MS) return withheld(WithholdingReason.STALE_READING)
        val available = (level - reserve).coerceAtLeast(0)
        if (available == 0) return RangeEstimate(0.0, null, null, null)
        val now = nowWallMs()
        val valid = UsageHistoryRetention.retain(windows.distinctBy { it.id }.distinctBy { listOf(it.profileId, it.driveId, it.source, it.startWallMs, it.endWallMs) }, now).filter { w ->
            w.profileId == profileId && w.source == source && w.driveId != heldOutDriveId && w.endWallMs <= now && now - w.endWallMs <= UsagePolicy.MAX_HISTORY_AGE_DAYS * 86_400_000L &&
                w.socStart in 0..100 && w.socEnd in 0..100 && w.minSoc in 0..100 && w.maxSoc in 0..100 &&
                w.minSoc <= minOf(w.socStart, w.socEnd) && w.maxSoc >= maxOf(w.socStart, w.socEnd) &&
                w.distanceKm.isFinite() && w.distanceKm > 0 && w.speed.isValid() && w.stationaryFraction.isFinite() && w.stationaryFraction in 0.0..1.0 &&
                if (source == UsageSource.ELECTRIC) w.distanceKm <= UsagePolicy.MAX_ELECTRIC_KM && w.observedMs in 1..UsagePolicy.MAX_ELECTRIC_MS && UsagePolicy.electricQualifies(w.distanceKm, w.socStart - w.socEnd)
                else w.distanceKm <= UsagePolicy.MAX_PETROL_KM && w.observedMs in 1..UsagePolicy.MAX_PETROL_MS && w.fuelLitres <= UsagePolicy.MAX_FUEL_LITRES && UsagePolicy.petrolQualifies(w.distanceKm, w.fuelLitres, w.socStart, w.socEnd, w.minSoc, w.maxSoc)
        }
        fun matched(w: DrivingUsageWindow) = w.speed.distance(conditions.speed) <= UsagePolicy.MATCH_SPEED_DISTANCE &&
            (w.temperatureC == null || conditions.temperatureC == null || kotlin.math.abs(w.temperatureC - conditions.temperatureC) <= UsagePolicy.MATCH_TEMPERATURE_C)
        val history = valid.filter { it.driveCompleted && it.driveId != currentDriveId }
        fun floor(ws: List<DrivingUsageWindow>) = ws.size >= UsagePolicy.MIN_HISTORY_WINDOWS && ws.map { it.driveId }.distinct().size >= UsagePolicy.MIN_HISTORY_DRIVES
        val comparable = history.filter(::matched)
        var basis = if (floor(comparable)) ConditionsBasis.MATCHED else ConditionsBasis.ALL_CONDITIONS
        fun raw(w: DrivingUsageWindow): Double {
            val age = (now - w.endWallMs).toDouble() / 86_400_000
            val speed = kotlin.math.exp(-UsagePolicy.SPEED_WEIGHT_EXPONENT * w.speed.distance(conditions.speed))
            val stop = conditions.stationaryFraction?.let { kotlin.math.exp(-UsagePolicy.STOP_WEIGHT_EXPONENT * kotlin.math.abs(it - w.stationaryFraction)) } ?: 1.0
            val temp = if (conditions.temperatureC != null && w.temperatureC != null) kotlin.math.exp(-kotlin.math.abs(conditions.temperatureC - w.temperatureC) / UsagePolicy.TEMPERATURE_WEIGHT_SCALE) else 1.0
            return Math.pow(2.0, -age / UsagePolicy.HALF_LIFE_DAYS) * speed * stop * temp * minOf(1.0, UsagePolicy.DISTANCE_WEIGHT_KM / w.distanceKm) * w.distanceKm
        }
        var selectedHistory: List<DrivingUsageWindow>
        var selected: List<DrivingUsageWindow>
        var weights: List<Double>
        var effective: List<Int>
        while (true) {
            selectedHistory = (if (basis == ConditionsBasis.MATCHED) comparable else history).sortedBy { it.id }
            if (!floor(selectedHistory)) return withheld(WithholdingReason.LEARNING)
            val historicalRaw = selectedHistory.map(::raw)
            if (historicalRaw.any { !it.isFinite() || it <= 0 }) return withheld(WithholdingReason.INVALID_HISTORY)
            val historicalOnly = InfluenceCaps.apply(historicalRaw, emptySet(), UsagePolicy.SHORT_CURRENT_CAP)
                ?: return withheld(WithholdingReason.CAP_DID_NOT_CONVERGE)
            val historicalTotal = historicalOnly.sum()
            val supported = selectedHistory.indices.filter { historicalOnly[it] / historicalTotal >= UsagePolicy.MIN_HISTORICAL_INFLUENCE }
            if (supported.size < UsagePolicy.MIN_HISTORY_WINDOWS || supported.map { selectedHistory[it].driveId }.distinct().size < UsagePolicy.MIN_HISTORY_DRIVES) {
                if (basis == ConditionsBasis.MATCHED) { basis = ConditionsBasis.ALL_CONDITIONS; continue }
                return withheld(WithholdingReason.LEARNING)
            }
            val current = valid.filter { it.driveId == currentDriveId && (basis == ConditionsBasis.ALL_CONDITIONS || matched(it)) }
            selected = (selectedHistory + current).sortedBy { it.id }
            val rawWeights = selected.map(::raw)
            if (rawWeights.any { !it.isFinite() || it <= 0 }) return withheld(WithholdingReason.INVALID_HISTORY)
            val currentIndices = selected.indices.filter { selected[it].driveId == currentDriveId }.toSet()
            val currentCap = if (current.filter(::matched).sumOf { it.distanceKm } >= UsagePolicy.CURRENT_MATCHED_KM) UsagePolicy.LONG_CURRENT_CAP else UsagePolicy.SHORT_CURRENT_CAP
            weights = InfluenceCaps.apply(rawWeights, currentIndices, currentCap) ?: return withheld(WithholdingReason.CAP_DID_NOT_CONVERGE)
            val historyIndices = selected.indices.filter { selected[it].driveId != currentDriveId }
            val historicalWeight = historyIndices.sumOf { weights[it] }
            effective = historyIndices.filter { weights[it] / historicalWeight >= UsagePolicy.MIN_HISTORICAL_INFLUENCE }
            if (effective.size >= UsagePolicy.MIN_HISTORY_WINDOWS && effective.map { selected[it].driveId }.distinct().size >= UsagePolicy.MIN_HISTORY_DRIVES) break
            if (basis == ConditionsBasis.MATCHED) { basis = ConditionsBasis.ALL_CONDITIONS; continue }
            return withheld(WithholdingReason.LEARNING)
        }
        val km = selected.indices.sumOf { weights[it] }
        val amount = selected.indices.sumOf { i -> weights[i] / selected[i].distanceKm *
            if (source == UsageSource.ELECTRIC) (selected[i].socStart - selected[i].socEnd).toDouble() else selected[i].fuelLitres }
        if (!km.isFinite() || !amount.isFinite() || km <= 0 || amount <= 0) return withheld(WithholdingReason.INVALID_HISTORY)
        val rate = if (source == UsageSource.ELECTRIC) km / amount else amount / km
        val rawKm = if (source == UsageSource.ELECTRIC) available * rate else available / 100.0 * tankLitres!! / rate
        val rounded = if (source == UsageSource.ELECTRIC) kotlin.math.round(rawKm) else kotlin.math.round(rawKm / 10) * 10
        fun consumption(i: Int): Double = if (source == UsageSource.ELECTRIC)
            (selected[i].socStart - selected[i].socEnd) / selected[i].distanceKm
        else selected[i].fuelLitres / selected[i].distanceKm
        fun percentile(fraction: Double): Double {
            val sorted = selected.indices.filter { selected[it].driveId != currentDriveId }.sortedWith(compareBy({ consumption(it) }, { selected[it].id }))
            val threshold = sorted.sumOf { weights[it] } * fraction
            var accumulated = 0.0
            for (i in sorted) {
                accumulated += weights[i]
                if (accumulated >= threshold) return consumption(i)
            }
            return consumption(sorted.last())
        }
        val p20 = percentile(0.2); val p80 = percentile(0.8)
        val evidenceKm = selectedHistory.sumOf { it.distanceKm }
        val driveCount = effective.map { selected[it].driveId }.distinct().size
        val comparableEvidence = basis == ConditionsBasis.MATCHED && effective.size >= UsagePolicy.COMPARABLE_WINDOWS && driveCount >= UsagePolicy.COMPARABLE_DRIVES &&
            evidenceKm >= if (source == UsageSource.ELECTRIC) UsagePolicy.COMPARABLE_ELECTRIC_KM else UsagePolicy.COMPARABLE_PETROL_KM
        val recent = effective.any { now - selected[it].endWallMs <= UsagePolicy.MAX_COMPARABLE_AGE_DAYS * 86_400_000L }
        val temperatureKnown = conditions.temperatureC != null && effective.all { selected[it].temperatureC != null }
        val evidence = RangeEvidence(if (comparableEvidence && recent && temperatureKnown && p20 > 0 && p80 / p20 <= UsagePolicy.MAX_VARIATION_RATIO)
            Evidence.COMPARABLE_DRIVING else Evidence.LIMITED_HISTORY, basis, effective.size, driveCount, evidenceKm)
        val variation = if (basis == ConditionsBasis.MATCHED && effective.size >= UsagePolicy.COMPARABLE_WINDOWS && p20 > 0 && p80 > 0) {
            val availableEnergy = if (source == UsageSource.ELECTRIC) available.toDouble() else available / 100.0 * tankLitres!!
            availableEnergy / p80..availableEnergy / p20
        } else null
        return RangeEstimate(rounded, rate, evidence, null, variation)
    }
}

/** Inputs are in deterministic window-ID order. Only reductions are permitted. */
object InfluenceCaps {
    fun apply(raw: List<Double>, current: Set<Int>, currentCap: Double): List<Double>? {
        if (raw.any { !it.isFinite() || it < 0 } || currentCap <= 0 || currentCap >= 1 || current.any { it !in raw.indices }) return null
        val weights = raw.toMutableList()
        repeat(UsagePolicy.CAP_MAX_PASSES) {
            var changed = false
            for (i in weights.indices) if (i !in current) {
                val max = (UsagePolicy.HISTORICAL_INFLUENCE_CAP / (1 - UsagePolicy.HISTORICAL_INFLUENCE_CAP)) * (weights.sum() - weights[i])
                if (weights[i] - max > UsagePolicy.CAP_TOLERANCE) { weights[i] = max; changed = true }
            }
            val group = current.sumOf { weights[it] }; val outside = weights.sum() - group
            if (group > 0 && group - currentCap * weights.sum() > UsagePolicy.CAP_TOLERANCE) {
                val factor = (currentCap * outside / ((1 - currentCap) * group)).coerceAtMost(1.0)
                current.forEach { weights[it] *= factor }; changed = true
            }
            if (!changed) return weights
        }
        return null
    }
}

/** Basis key includes profile, source, scenario, auto class and matched/fallback basis. */
class ConsumptionSmoother {
    private var value: Double? = null
    private var lastMs: Long? = null
    private var basis: String? = null
    fun update(consumption: Double, monotonicMs: Long, basisKey: String): Double {
        require(consumption.isFinite() && consumption > 0)
        val previous = value; val previousTime = lastMs
        val next = if (previous == null || previousTime == null || basis != basisKey || monotonicMs <= previousTime) consumption else {
            val alpha = 1 - kotlin.math.exp(-(monotonicMs - previousTime) / UsagePolicy.SMOOTHING_TIME_MS)
            previous + alpha * (consumption - previous)
        }
        value = next; lastMs = monotonicMs; basis = basisKey
        return next
    }
    fun reset() { value = null; lastMs = null; basis = null }
}

/** Evaluates history every five seconds; level and validity apply immediately. */
class AdaptiveRangeSession(private val estimator: AdaptiveRangeEstimator, private val monotonicMs: () -> Long) {
    private val smoother = ConsumptionSmoother()
    private var lastEvaluation: Long? = null
    private var smoothed: Double? = null
    private var lastRequestKey: String? = null
    private var cached: RangeEstimate? = null
    private var cachedEnergy: Double? = null
    fun estimate(source: UsageSource, windows: List<DrivingUsageWindow>, conditions: PredictionConditions,
        currentDriveId: String?, heldOutDriveId: String?, level: Int?, reserve: Int?, tankLitres: Double? = null,
        readingAgeMs: Long = -1, gaugeEnabled: Boolean = true, basisKey: String, profileId: String = ""): RangeEstimate {
        val gate = estimator.estimate(source, emptyList(), conditions, currentDriveId, heldOutDriveId, level, reserve, tankLitres, readingAgeMs, gaugeEnabled, profileId)
        if (gate.reason != WithholdingReason.LEARNING) return gate
        val now = monotonicMs()
        val requestKey = "$basisKey:$profileId:$source:$currentDriveId:$heldOutDriveId"
        val last = lastEvaluation
        if (last == null || now < last || now - last >= UsagePolicy.EVALUATION_INTERVAL_MS || requestKey != lastRequestKey) {
            val updated = estimator.estimate(source, windows, conditions, currentDriveId, heldOutDriveId, level, reserve, tankLitres, readingAgeMs, gaugeEnabled, profileId)
            cached = updated; lastEvaluation = now; lastRequestKey = requestKey
            cachedEnergy = if (source == UsageSource.ELECTRIC) (level!! - reserve!!).toDouble() else (level!! - reserve!!) / 100.0 * tankLitres!!
            val rate = updated.consumption
            if (updated.reason == null && rate != null) {
                val key = "$requestKey:${updated.evidence?.basis}:${updated.evidence?.evidence}"
                val consumption = if (source == UsageSource.ELECTRIC) 1.0 / rate else rate
                smoothed = smoother.update(consumption, now, key)
            } else {
                smoother.reset(); smoothed = null
            }
        }
        val raw = cached ?: return gate
        if (raw.reason != null || raw.consumption == null) return raw
        val consumption = smoothed ?: return raw
        val available = (level!! - reserve!!).coerceAtLeast(0)
        val energy = if (source == UsageSource.ELECTRIC) available.toDouble() else available / 100.0 * tankLitres!!
        val range = energy / consumption
        val variation = raw.historicalVariationKm?.let { interval ->
            val scale = energy / cachedEnergy!!
            interval.start * scale..interval.endInclusive * scale
        }
        return raw.copy(kilometres = if (source == UsageSource.ELECTRIC) kotlin.math.round(range) else kotlin.math.round(range / 10) * 10,
            consumption = if (source == UsageSource.ELECTRIC) 1 / consumption else consumption,
            historicalVariationKm = variation)
    }
}
