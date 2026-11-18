package com.bydmate.app.domain.usage

import com.bydmate.app.data.usage.ReconciliationRecord
import com.bydmate.app.data.usage.ReconciliationReason
import com.bydmate.app.data.usage.UsageMetric
import com.bydmate.app.data.usage.UsageReconciler

enum class ScopeAuthority { OTHER, CHECKPOINT, LIVE }

/** One intact source bundle. Adapters must choose either legacy full-source or observed evidence,
 * never submit both as independent evidence for the same source interval. */
data class ScopeRecord(
    val record: ReconciliationRecord,
    val driveId: String?,
    val generation: Long? = null,
    val snapshot: UsageSnapshot? = null,
    /** Adapter-proven cumulative lineage, not the observation-run ID. It may span a restart
     * only when the live state was restored from this checkpoint (or a proven descendant)
     * without losing its subtotal. A new lineage is required if that proof is absent. */
    val cohort: String? = null,
    val authority: ScopeAuthority = ScopeAuthority.OTHER,
    /** Adapter-proven cumulative replacements, per metric. */
    val supersedes: Map<UsageMetric, Set<String>> = emptyMap(),
)

data class ScopeGap(val startMs: Long, val endMs: Long, val metrics: Set<UsageMetric>, val driveId: String? = null) {
    init { require(startMs < endMs) }
}

data class UsageScopeResult(
    val metrics: Map<UsageMetric, MetricCoverage>,
    val records: List<ScopeRecord>,
    val selectedIds: Map<UsageMetric, Set<String>>,
    val reasons: Map<UsageMetric, Set<ReconciliationReason>>,
    val excludedLegIds: Set<String>,
)

/** The adapter supplies one coherent read and identifies the actual producer cohort, frame
 * generation and checkpoint/live authority. Across observation runs, the adapter must prove
 * restored ancestry from the checkpoint and retain missing-interval flags; it must not compare
 * monotonic timestamps across runs or invent source generations. The generation ordering must
 * be a real, persisted lineage revision; if unavailable, do not declare replacement. It must
 * prove cumulative replacement and preserve
 * missing intervals (including stationary tails) in each metric's coverage. Snapshots are intact
 * producer bundles; adapters must not combine independently sampled cuts. Deleted legs must come
 * from the same authoritative read. Boundary cuts are not inferred. */
class UsageScopeAggregator(private val reconciler: UsageReconciler = UsageReconciler()) {
    fun aggregate(
        records: List<ScopeRecord>,
        fromMs: Long = Long.MIN_VALUE,
        toMs: Long = Long.MAX_VALUE,
        driveId: String? = null,
        gaps: List<ScopeGap> = emptyList(),
        deletedLegIds: Set<String> = emptySet(),
    ): UsageScopeResult {
        require(fromMs < toMs)
        require(records.map { it.record.id }.distinct().size == records.size)
        val relevant = records.filter { (driveId == null || it.driveId == driveId) && it.record.startMs < toMs && fromMs < it.record.endMs }
        val excluded = relevant.mapNotNull { it.record.legId }.filter { it in deletedLegIds }.toSet()
        val retained = relevant.filterNot { it.record.legId in deletedLegIds }
        val included = retained.filter { it.record.startMs >= fromMs && it.record.endMs <= toMs }
        val crossing = retained - included.toSet()
        val byId = included.associateBy { it.record.id }
        val replaced = mutableMapOf<String, MutableSet<UsageMetric>>()
        val missingTails = mutableSetOf<UsageMetric>()
        for (newer in included) for ((metric, ids) in newer.supersedes) for (id in ids) {
            val older = byId[id] ?: continue
            require(newer.record.id != id && newer.driveId != null && newer.driveId == older.driveId &&
                newer.record.legId != null && newer.record.legId == older.record.legId &&
                newer.authority == ScopeAuthority.LIVE && older.authority == ScopeAuthority.CHECKPOINT &&
                !newer.record.finalized && !older.record.finalized &&
                newer.record.source == com.bydmate.app.data.usage.ReconciliationSource.NATIVE &&
                older.record.source == com.bydmate.app.data.usage.ReconciliationSource.NATIVE &&
                newer.cohort != null && newer.cohort == older.cohort &&
                newer.generation != null && older.generation != null && newer.generation > older.generation &&
                newer.record.startMs == older.record.startMs && newer.record.endMs >= older.record.endMs &&
                newer.record.metrics[metric]?.amountKnown == true && older.record.metrics.containsKey(metric))
            replaced.getOrPut(id) { mutableSetOf() }.add(metric)
            if (newer.record.endMs > older.record.endMs) {
                missingTails += older.record.metrics.keys.filter { newer.record.metrics[it]?.amountKnown != true }
            }
        }
        val selection = reconciler.selectMetrics(included.map { item ->
            item.record.copy(metrics = item.record.metrics - replaced[item.record.id].orEmpty())
        })
        val partial = missingTails + crossing.flatMap { it.record.metrics.keys }.toSet() +
            gaps.filter { (driveId == null || it.driveId == driveId) && it.startMs < toMs && fromMs < it.endMs }.flatMap { it.metrics } +
            selection.reasons.keys
        val metrics = (selection.contributions.keys + partial).associateWith { metric ->
            val values = selection.contributions[metric]?.values.orEmpty()
            val total = values.reduceOrNull(MetricCoverage::plus)
                ?: MetricCoverage(0.0, 0.0, 0, false, ReadingProvenance.MISSING, false, null)
            if (metric in partial) total.copy(hasUnknown = true) else total
        }
        return UsageScopeResult(metrics, included, selection.contributions.mapValues { it.value.keys }, selection.reasons, excluded)
    }
}
