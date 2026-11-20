package com.bydmate.app.data.usage

import com.bydmate.app.domain.usage.MetricCoverage
import com.bydmate.app.domain.usage.MetricHandoff
import com.bydmate.app.domain.usage.Ownership
import kotlin.math.abs

enum class ReconciliationSource { NATIVE, CAR }
enum class UsageMetric { DISTANCE, DURATION, ELECTRICITY, FUEL, ENGINE_DISTANCE }
enum class ReconciliationReason { AMBIGUOUS_PARTITION, AMBIGUOUS_AUTHORITATIVE_OVERLAP, AMBIGUOUS_NATIVE_OVERLAP, MISSING_OR_PARTIAL_METRIC,
    CONFLICTING_LIVE_FRAMES, UNPROVEN_LIVE_FRAME,
}

data class OdometerEdge(val km: Double?, val observed: Boolean)
data class ReconciliationRecord(
    val id: String, val source: ReconciliationSource, val startMs: Long, val endMs: Long,
    val startOdometer: OdometerEdge, val endOdometer: OdometerEdge,
    val metrics: Map<UsageMetric, MetricCoverage> = emptyMap(),
    val legId: String? = null, val finalized: Boolean = false,
) {
    init { require(startMs < endMs) }
}
sealed interface BindingDecision {
    data class Bound(val checkpointId: String) : BindingDecision
    data object NoMatch : BindingDecision
    data object Ambiguous : BindingDecision
}
data class ReconciliationSelection(
    val includedIds: Set<String>, val suppressedIds: Set<String>,
    val reasons: Set<ReconciliationReason>, val metrics: Map<String, Map<UsageMetric, MetricCoverage>>,
)

data class MetricSelection(
    val contributions: Map<UsageMetric, Map<String, MetricCoverage>>,
    val reasons: Map<UsageMetric, Set<ReconciliationReason>>,
)

/** Pure decisions; callers persist identity and metric ownership atomically. */
class UsageReconciler(
    private val observeMetricIssue: ((ReconciliationReason, String, String?) -> Unit)? = null,
) {
    fun matchImported(row: ReconciliationRecord, checkpoints: List<ReconciliationRecord>): BindingDecision {
        require(row.source == ReconciliationSource.CAR)
        val matches = checkpoints.filter { checkpoint ->
            nearTime(row.startMs, checkpoint.startMs) && nearTime(row.endMs, checkpoint.endMs) &&
                nearEdge(row.startOdometer, checkpoint.startOdometer) && nearEdge(row.endOdometer, checkpoint.endOdometer)
        }
        return when (matches.size) { 0 -> BindingDecision.NoMatch; 1 -> BindingDecision.Bound(matches.single().id); else -> BindingDecision.Ambiguous }
    }

    fun select(records: List<ReconciliationRecord>): ReconciliationSelection {
        require(records.map { it.id }.distinct().size == records.size)
        val suppressed = mutableSetOf<String>()
        val reasons = mutableSetOf<ReconciliationReason>()
        for (i in records.indices) for (j in i + 1 until records.size) {
            val a = records[i]; val b = records[j]
            if (!overlaps(a, b)) continue
            if (a.source == ReconciliationSource.CAR && b.source == ReconciliationSource.CAR) {
                suppressed += a.id; suppressed += b.id
                reasons += ReconciliationReason.AMBIGUOUS_AUTHORITATIVE_OVERLAP
            } else if (a.source == ReconciliationSource.NATIVE && b.source == ReconciliationSource.NATIVE) {
                suppressed += a.id; suppressed += b.id
                reasons += ReconciliationReason.AMBIGUOUS_NATIVE_OVERLAP
            } else {
                val car = if (a.source == ReconciliationSource.CAR) a else b
                val native = if (a.source == ReconciliationSource.NATIVE) a else b
                suppressed += native.id
                if (car.startMs > native.startMs || car.endMs < native.endMs) reasons += ReconciliationReason.AMBIGUOUS_PARTITION
            }
        }
        val included = records.filterNot { it.id in suppressed }
        return ReconciliationSelection(included.map { it.id }.toSet(), suppressed, reasons, included.associate { it.id to it.metrics })
    }

    /** Select whole metric bundles. Never split an amount across overlapping intervals. */
    fun selectMetrics(records: List<ReconciliationRecord>): MetricSelection {
        require(records.map { it.id }.distinct().size == records.size)
        val contributions = mutableMapOf<UsageMetric, Map<String, MetricCoverage>>()
        val reasons = mutableMapOf<UsageMetric, Set<ReconciliationReason>>()
        for (metric in UsageMetric.entries) {
            val metricReasons = mutableSetOf<ReconciliationReason>()
            fun note(reason: ReconciliationReason, a: ReconciliationRecord, b: ReconciliationRecord? = null) {
                metricReasons.add(reason)
                observeMetricIssue?.invoke(reason, a.id, b?.id)
            }
            val candidates = records.filter { record ->
                val coverage = record.metrics[metric]
                if (coverage != null && (!coverage.amountKnown || coverage.hasUnknown)) {
                    note(ReconciliationReason.MISSING_OR_PARTIAL_METRIC, record)
                }
                coverage?.amountKnown == true
            }
            val suppressed = mutableSetOf<String>()
            for (i in candidates.indices) for (j in i + 1 until candidates.size) {
                val a = candidates[i]; val b = candidates[j]
                if (!overlaps(a, b)) continue
                if (a.source == ReconciliationSource.CAR && b.source == ReconciliationSource.CAR) {
                    suppressed += a.id; suppressed += b.id
                    note(ReconciliationReason.AMBIGUOUS_AUTHORITATIVE_OVERLAP, a, b)
                } else if (a.source != b.source) {
                    val car = if (a.source == ReconciliationSource.CAR) a else b
                    val native = if (a.source == ReconciliationSource.NATIVE) a else b
                    suppressed += native.id
                    if (car.startMs > native.startMs || car.endMs < native.endMs) {
                        note(ReconciliationReason.AMBIGUOUS_PARTITION, car, native)
                    }
                } else if (a.legId != null && a.legId == b.legId && a.finalized != b.finalized &&
                    a.startMs == b.startMs && a.endMs == b.endMs) {
                    suppressed += if (a.finalized) b.id else a.id
                } else {
                    suppressed += a.id; suppressed += b.id
                    note(ReconciliationReason.AMBIGUOUS_NATIVE_OVERLAP, a, b)
                }
            }
            val selected = candidates.filterNot { it.id in suppressed }.associate { it.id to it.metrics.getValue(metric) }
            if (selected.isNotEmpty()) contributions[metric] = selected
            if (metricReasons.isNotEmpty()) reasons[metric] = metricReasons
        }
        return MetricSelection(contributions, reasons)
    }

    fun handoff(tripId: String, history: Map<UsageMetric, MetricCoverage>, checkpoint: Map<UsageMetric, MetricCoverage>): Map<UsageMetric, MetricHandoff> =
        (history.keys + checkpoint.keys).mapNotNull { metric ->
            val finalized = history[metric]?.takeIf { it.amountKnown }
            val pending = checkpoint[metric]
            when {
                finalized != null -> metric to MetricHandoff(finalized, Ownership.HISTORY, tripId)
                pending != null -> metric to MetricHandoff(pending, Ownership.PENDING, null)
                else -> null
            }
        }.toMap()

    private fun nearTime(a: Long, b: Long): Boolean = if (a >= b) a - b in 0..90_000 else b - a in 0..90_000
    private fun nearEdge(a: OdometerEdge, b: OdometerEdge): Boolean {
        val x = a.km; val y = b.km
        return a.observed && b.observed && x != null && y != null && x.isFinite() && y.isFinite() && abs(x - y) <= 1.0
    }
    private fun overlaps(a: ReconciliationRecord, b: ReconciliationRecord) = a.startMs < b.endMs && b.startMs < a.endMs
}
