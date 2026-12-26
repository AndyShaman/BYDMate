package com.bydmate.app.data.nativestack

import com.bydmate.app.data.vehicle.BatchReadItem

/**
 * Two-tier polling plan for [NativeParsReader].
 *
 * Slow thermal/static fields (battery/cabin/outside/tyre temps, extreme cell voltages, HV
 * insulation, key battery, rear-belt probe) are polled on the first tick, whenever the fid
 * address table changes, and every [SLOW_POLL_INTERVAL_MS]. Intermediate 1 Hz driving ticks
 * read only [fastItems] and merge them into the last full reply so downstream decoding keeps
 * the exact [FidMap.entries] (+ [FidMap.hybrid]) index layout.
 *
 * Motor/inverter temps and primary tyre pressures stay in the fast set so DM-i DM40 fallback
 * and corrupted-tyre re-probe checks always observe fresh samples.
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
            "keyBatteryStatus",
            "rearBeltSettingRL", "rearBeltSettingRM", "rearBeltSettingRR",
        )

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
 * Stateful cache pairing [TieredFidBatch] plans with the last full reply so [NativeParsReader]
 * reads slow thermal/static fids every [TieredFidBatch.SLOW_POLL_INTERVAL_MS] and merges fast
 * ticks into the full index layout without bloating [NativeParsReader].
 */
internal class TieredPollState(
    var elapsedNow: () -> Long = { com.bydmate.app.diagnostics.PerfMetrics.elapsedMs },
) {
    @Volatile private var cachedPlan: TieredFidBatch? = null
    @Volatile private var lastFullPairs: List<Pair<Int, Int>>? = null
    @Volatile private var lastFullPlan: TieredFidBatch? = null
    @Volatile private var lastFullAtMs: Long = -1L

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
        val prevFull = lastFullPairs
        val useFast = prevFull != null &&
            lastFullPlan === plan &&
            lastFullAtMs >= 0L &&
            now >= lastFullAtMs &&
            now - lastFullAtMs < TieredFidBatch.SLOW_POLL_INTERVAL_MS
        if (useFast) {
            val fastPairs = reader(plan.fastItems) ?: return null
            if (fastPairs.size == plan.fullItems.size) {
                lastFullPairs = fastPairs
                lastFullPlan = plan
                lastFullAtMs = now
                return fastPairs
            }
            if (fastPairs.size != plan.fastItems.size) return null
            return plan.mergeFastIntoFull(prevFull!!, fastPairs)
        }
        val fullPairs = reader(plan.fullItems) ?: return null
        if (fullPairs.size < FidMap.entries.size) return null
        if (fullPairs.size == plan.fullItems.size) {
            lastFullPairs = fullPairs
            lastFullPlan = plan
            lastFullAtMs = now
        }
        return fullPairs
    }
}
