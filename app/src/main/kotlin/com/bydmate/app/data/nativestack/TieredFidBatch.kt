package com.bydmate.app.data.nativestack

import com.bydmate.app.data.vehicle.BatchReadItem
import java.util.concurrent.atomic.AtomicLong

/**
 * Two-tier polling plan for [NativeParsReader].
 *
 * Slow thermal/static fields (battery/cabin/outside/tyre temps, extreme cell voltages, HV
 * insulation, rear-belt probe) are polled on the first tick, whenever the fid address table
 * changes, whenever a push event updates any slow field, and every [SLOW_POLL_INTERVAL_MS].
 * Intermediate 1 Hz driving ticks read only [fastItems] and merge them into the last full reply
 * so downstream decoding keeps the exact [FidMap.entries] (+ [FidMap.hybrid]) index layout.
 *
 * Motor/inverter temps, primary tyre pressures, and discrete automation fields such as
 * `keyBatteryStatus` stay in the fast set.
 */
internal class TieredFidBatch(
    val table: ResolvedFidTable,
    val hybrid: ResolvedFidTable?,
    val fullItems: List<BatchReadItem>,
    val fastItems: List<BatchReadItem>,
    val fastToFullIndex: IntArray,
) {
    fun mergeFastIntoFull(
        lastFull: List<Pair<Int, Int>>,
        fastPairs: List<Pair<Int, Int>>,
    ): List<Pair<Int, Int>> {
        val merged = ArrayList(lastFull)
        for (i in fastToFullIndex.indices) {
            merged[fastToFullIndex[i]] = fastPairs[i]
        }
        return merged
    }

    companion object {
        const val SLOW_POLL_INTERVAL_MS = 15_000L

        val SLOW_FIELDS: Set<String> = setOf(
            "maxBatTemp", "minBatTemp",
            "maxCellVoltage", "minCellVoltage",
            "insulationKohm",
            "exteriorTemp", "insideTemp",
            "tyreTempFL", "tyreTempFR", "tyreTempRL", "tyreTempRR",
            "rearBeltSettingRL", "rearBeltSettingRM", "rearBeltSettingRR",
        )

        private val slowPushVersion = AtomicLong(0L)

        /** Bumps version when a push updates a slow field so neither in-flight nor future fast polls roll it back. */
        fun notifySlowFieldPushed(field: String) {
            if (field in SLOW_FIELDS) slowPushVersion.incrementAndGet()
        }

        internal fun currentSlowPushVersion(): Long = slowPushVersion.get()

        fun build(table: ResolvedFidTable, hybrid: ResolvedFidTable?): TieredFidBatch {
            val fullCount = FidMap.entries.size + if (hybrid != null) FidMap.hybrid.size else 0
            val full = ArrayList<BatchReadItem>(fullCount)
            val fast = ArrayList<BatchReadItem>(fullCount)
            val mapIdx = ArrayList<Int>(fullCount)

            FidMap.entries.forEachIndexed { idx, entry ->
                val addr = table.address(entry.field)
                val item = BatchReadItem(entry.transact, addr.device, addr.fid)
                full.add(item)
                if (entry.field !in SLOW_FIELDS) {
                    fast.add(item)
                    mapIdx.add(idx)
                }
            }
            if (hybrid != null) {
                val baseOffset = FidMap.entries.size
                FidMap.hybrid.forEachIndexed { j, entry ->
                    val addr = hybrid.address(entry.field)
                    val item = BatchReadItem(entry.transact, addr.device, addr.fid)
                    full.add(item)
                    if (entry.field !in SLOW_FIELDS) {
                        fast.add(item)
                        mapIdx.add(baseOffset + j)
                    }
                }
            }
            return TieredFidBatch(
                table = table,
                hybrid = hybrid,
                fullItems = full,
                fastItems = fast,
                fastToFullIndex = mapIdx.toIntArray(),
            )
        }
    }
}

/**
 * Stateful cache pairing [TieredFidBatch] plans with an atomically published last full reply.
 * Uses a single immutable [LastFullSnapshot] reference so concurrent readers never observe a
 * plan/pairs/timestamp mismatch across table or vehicle-kind transitions.
 */
internal class TieredPollState(
    var elapsedNow: () -> Long = { com.bydmate.app.diagnostics.PerfMetrics.elapsedMs },
) {
    private data class LastFullSnapshot(
        val plan: TieredFidBatch,
        val pairs: List<Pair<Int, Int>>,
        val atMs: Long,
        val slowPushVersion: Long,
    )

    @Volatile private var cachedPlan: TieredFidBatch? = null
    @Volatile private var lastFull: LastFullSnapshot? = null

    /** Drops any cached slow-field snapshot when polling falls back to per-fid reads. */
    fun invalidateLastFull() {
        lastFull = null
    }

    fun planFor(table: ResolvedFidTable, hybrid: ResolvedFidTable?): TieredFidBatch {
        cachedPlan?.let { cached ->
            if (cached.table === table && cached.hybrid === hybrid) return cached
        }
        return TieredFidBatch.build(table, hybrid).also { cachedPlan = it }
    }

    suspend fun readTiered(
        table: ResolvedFidTable,
        hybrid: ResolvedFidTable?,
        reader: suspend (List<BatchReadItem>) -> List<Pair<Int, Int>>?,
    ): List<Pair<Int, Int>>? {
        val plan = planFor(table, hybrid)
        val now = elapsedNow()
        val snap = lastFull
        val pushVerBefore = TieredFidBatch.currentSlowPushVersion()
        val useFast = snap != null &&
            snap.plan === plan &&
            snap.slowPushVersion == pushVerBefore &&
            now >= snap.atMs &&
            now - snap.atMs < TieredFidBatch.SLOW_POLL_INTERVAL_MS
        if (useFast) {
            val fastPairs = reader(plan.fastItems) ?: return null
            if (fastPairs.size == plan.fullItems.size) {
                lastFull = LastFullSnapshot(plan, fastPairs, now, pushVerBefore)
                return fastPairs
            }
            // If a slow-field push landed while the fast read was in flight, never merge stale
            // slow values over it — fall through immediately to a fresh full read.
            if (TieredFidBatch.currentSlowPushVersion() == pushVerBefore) {
                if (fastPairs.size != plan.fastItems.size) return null
                return plan.mergeFastIntoFull(snap.pairs, fastPairs)
            }
        }
        val fullPushVer = TieredFidBatch.currentSlowPushVersion()
        val fullPairs = reader(plan.fullItems) ?: return null
        if (fullPairs.size < FidMap.entries.size) return null
        if (fullPairs.size == plan.fullItems.size) {
            lastFull = LastFullSnapshot(plan, fullPairs, now, fullPushVer)
        }
        return fullPairs
    }
}
