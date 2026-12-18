package com.bydmate.app.domain.battery

import kotlin.math.abs

/** How one cell tile is coloured: calm, watch, critical, or no verdict (conditions not honest). */
enum class CellTileLevel { OK, WARN, CRIT, NEUTRAL }

/**
 * The one-line verdict on the pack. The first four need honest conditions; the last four say why
 * the numbers are shown without a verdict.
 */
enum class PackVerdictKind {
    OK,
    WARN_SPREAD,
    CRIT_SPREAD,
    PERSISTENT_LAGGARD,
    CHARGING,
    DRIVING,
    HIGH_CURRENT,
    OUTSIDE_SOC_BAND,
}

/** A cell that sat below the pack in several of the newest honest snapshots. */
data class PersistentLaggard(
    val cellIndex1Based: Int,
    val timesLow: Int,
    val snapshots: Int,
    val avgDeviationMv: Int,
)

/** One cell in one honest snapshot: its voltage and its distance from that snapshot's median. */
data class CellHistoryPoint(val timestamp: Long, val voltageMv: Int, val deviationMv: Int)

data class PackEvaluation(
    val honestConditions: Boolean,
    val verdict: PackVerdictKind,
    val tileLevels: List<CellTileLevel>,
    val minMv: Int,
    val maxMv: Int,
    val medianMv: Int,
    val deltaMv: Int,
    val minCellIndex1Based: Int,
    val maxCellIndex1Based: Int,
    val topLaggard: PersistentLaggard? = null,
)

/**
 * Reads the cell voltages the way a driver can trust them. An LFP pack is flat between 20 and
 * 80 % SOC, so only there, parked, not charging and with little current does a spread mean
 * something; outside those conditions the numbers are shown without colours. A cell 0 mV is a
 * cell no frame reported yet and is left out of every figure.
 */
object CellAnalyzer {

    const val SOC_BAND_MIN = 20
    const val SOC_BAND_MAX = 80
    const val MAX_PARKED_SPEED_KMH = 1.0
    const val MAX_HONEST_CURRENT_A = 10.0

    /** Below this battery temperature cells sit further apart, so the watch threshold widens. */
    const val COLD_TEMP_C = 5
    const val TILE_WARN_MV = 15
    const val TILE_WARN_COLD_MV = 23
    const val TILE_CRIT_MV = 45

    /** Pack spread bands, the same as the «Ячейки» card on «Машина» (#113). */
    const val SPREAD_WARN_MV = 50
    const val SPREAD_CRIT_MV = 90

    /** Newest honest snapshots the laggard search looks at: an old, resolved dip drops out. */
    const val LAGGARD_WINDOW = 6

    /** Honest snapshots the window needs, and a cell has to trail in, before it is called a laggard. */
    const val LAGGARD_MIN_SNAPSHOTS = 3
    const val LAGGARD_MIN_TIMES = 3

    /** One cell's state in one honest snapshot, as the history and the laggard search read it. */
    class HonestCellRecord(val timestamp: Long, val cellsMv: IntArray, val batTempMinC: Int?)

    /** Middle value; the mean of the two middle ones for an even count. 0 for an empty array. */
    fun median(values: IntArray): Int {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }

    /**
     * Several polls of the same pack folded into one: per cell, the median of the rounds that
     * reported it, so a transient 0 or one spike does not land in the stored snapshot.
     */
    fun aggregateCellRounds(rounds: List<IntArray>): IntArray {
        val size = rounds.maxOfOrNull { it.size } ?: return IntArray(0)
        return IntArray(size) { i ->
            median(rounds.mapNotNull { r -> r.getOrNull(i)?.takeIf { it > 0 } }.toIntArray())
        }
    }

    @Suppress("LongParameterList") // the live conditions a verdict depends on, each one checked
    fun evaluate(
        cellsMv: IntArray,
        soc: Int?,
        speedKmh: Double?,
        currentA: Double?,
        isCharging: Boolean,
        batTempMinC: Int?,
        laggards: List<PersistentLaggard> = emptyList(),
    ): PackEvaluation {
        val valid = cellsMv.filter { it > 0 }.toIntArray()
        val medianMv = median(valid)
        val minIdx = indexOfExtreme(cellsMv) { a, b -> a < b }
        val maxIdx = indexOfExtreme(cellsMv) { a, b -> a > b }
        val minMv = if (minIdx >= 0) cellsMv[minIdx] else 0
        val maxMv = if (maxIdx >= 0) cellsMv[maxIdx] else 0
        val deltaMv = maxMv - minMv

        val condition = conditionVerdict(soc, speedKmh, currentA, isCharging)
        val honest = condition == null && valid.isNotEmpty()
        val warnMv = tileWarnMv(batTempMinC)
        val tiles = cellsMv.map { mv -> if (honest && mv > 0) tileLevel(mv - medianMv, warnMv) else CellTileLevel.NEUTRAL }
        val topLaggard = if (honest) laggards.firstOrNull() else null
        val verdict = condition ?: when {
            deltaMv >= SPREAD_CRIT_MV -> PackVerdictKind.CRIT_SPREAD
            topLaggard != null -> PackVerdictKind.PERSISTENT_LAGGARD
            deltaMv >= SPREAD_WARN_MV -> PackVerdictKind.WARN_SPREAD
            else -> PackVerdictKind.OK
        }
        return PackEvaluation(
            honestConditions = honest,
            verdict = verdict,
            tileLevels = tiles,
            minMv = minMv,
            maxMv = maxMv,
            medianMv = medianMv,
            deltaMv = deltaMv,
            minCellIndex1Based = minIdx + 1,
            maxCellIndex1Based = maxIdx + 1,
            topLaggard = topLaggard,
        )
    }

    /**
     * Cells that trailed the median by the watch threshold in at least [minTimes] of the newest
     * [windowSize] honest snapshots, once the window holds [minSnapshots]. Only snapshots of the
     * newest one's pack size are compared. Worst first.
     */
    fun findPersistentLaggards(
        recentHonestNewestFirst: List<HonestCellRecord>,
        windowSize: Int = LAGGARD_WINDOW,
        minSnapshots: Int = LAGGARD_MIN_SNAPSHOTS,
        minTimes: Int = LAGGARD_MIN_TIMES,
    ): List<PersistentLaggard> {
        val size = recentHonestNewestFirst.firstOrNull()?.cellsMv?.size ?: return emptyList()
        val records = recentHonestNewestFirst.filter { it.cellsMv.size == size }.take(windowSize)
        if (records.size < minSnapshots) return emptyList()
        val lowCounts = IntArray(size)
        val deviationSums = LongArray(size)
        for (record in records) {
            val medianMv = median(record.cellsMv.filter { it > 0 }.toIntArray())
            val warnMv = tileWarnMv(record.batTempMinC)
            record.cellsMv.forEachIndexed { i, mv ->
                if (mv <= 0) return@forEachIndexed
                val dev = mv - medianMv
                deviationSums[i] += dev.toLong()
                if (dev <= -warnMv) lowCounts[i]++
            }
        }
        return (0 until size)
            .filter { lowCounts[it] >= minTimes }
            .map {
                PersistentLaggard(
                    cellIndex1Based = it + 1,
                    timesLow = lowCounts[it],
                    snapshots = records.size,
                    avgDeviationMv = (deviationSums[it] / records.size).toInt(),
                )
            }
            .sortedWith(compareByDescending<PersistentLaggard> { it.timesLow }.thenBy { it.avgDeviationMv })
    }

    /** One cell across the given snapshots, in their order; snapshots without that cell are skipped. */
    fun cellHistorySeries(cellIndex1Based: Int, history: List<HonestCellRecord>): List<CellHistoryPoint> =
        history.mapNotNull { record ->
            val mv = record.cellsMv.getOrNull(cellIndex1Based - 1)?.takeIf { it > 0 } ?: return@mapNotNull null
            val medianMv = median(record.cellsMv.filter { it > 0 }.toIntArray())
            CellHistoryPoint(record.timestamp, mv, mv - medianMv)
        }

    /** Why the moment is not honest, or null when it is. Unknown speed and current do not block. */
    private fun conditionVerdict(soc: Int?, speedKmh: Double?, currentA: Double?, isCharging: Boolean): PackVerdictKind? =
        when {
            isCharging -> PackVerdictKind.CHARGING
            (speedKmh ?: 0.0) > MAX_PARKED_SPEED_KMH -> PackVerdictKind.DRIVING
            abs(currentA ?: 0.0) > MAX_HONEST_CURRENT_A -> PackVerdictKind.HIGH_CURRENT
            soc == null || soc !in SOC_BAND_MIN..SOC_BAND_MAX -> PackVerdictKind.OUTSIDE_SOC_BAND
            else -> null
        }

    private fun tileLevel(deviationMv: Int, warnMv: Int): CellTileLevel = when {
        abs(deviationMv) > TILE_CRIT_MV -> CellTileLevel.CRIT
        abs(deviationMv) >= warnMv -> CellTileLevel.WARN
        else -> CellTileLevel.OK
    }

    fun tileWarnMv(batTempMinC: Int?): Int =
        if (batTempMinC != null && batTempMinC < COLD_TEMP_C) TILE_WARN_COLD_MV else TILE_WARN_MV

    private inline fun indexOfExtreme(cellsMv: IntArray, better: (Int, Int) -> Boolean): Int {
        var best = -1
        cellsMv.forEachIndexed { i, mv ->
            if (mv > 0 && (best < 0 || better(mv, cellsMv[best]))) best = i
        }
        return best
    }
}
