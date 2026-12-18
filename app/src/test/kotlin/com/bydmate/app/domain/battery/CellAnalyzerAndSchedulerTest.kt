package com.bydmate.app.domain.battery

import com.bydmate.app.helper.cells.CellStreamProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CellAnalyzerAndSchedulerTest {

    @Test
    fun `blob codec round-trips 264-cell voltages in little-endian and temperatures`() {
        val cells = IntArray(264) { 3280 + (it % 45) }
        val encodedCells = CellBlobCodec.encodeCellsMv(cells)
        assertEquals(264 * 2, encodedCells.size)
        // First cell 3280 = 0x0CD0 -> LE [0xD0, 0x0C]
        assertEquals(0xD0.toByte(), encodedCells[0])
        assertEquals(0x0C.toByte(), encodedCells[1])
        assertArrayEquals(cells, CellBlobCodec.decodeCellsMv(encodedCells))

        val temps = intArrayOf(-25, -5, 0, 18, 42)
        val encodedTemps = CellBlobCodec.encodeTempsC(temps)
        assertEquals(temps.size, encodedTemps.size)
        assertArrayEquals(temps, CellBlobCodec.decodeTempsC(encodedTemps))
    }

    @Test
    fun `blob codec round-trips TEMP_MISSING without conflating with zero Celsius`() {
        val temps = intArrayOf(-5, 0, CellStreamProtocol.TEMP_MISSING, 22)
        val decoded = CellBlobCodec.decodeTempsC(CellBlobCodec.encodeTempsC(temps))
        assertArrayEquals(temps, decoded)
        assertEquals(0, decoded[1])
        assertEquals(CellStreamProtocol.TEMP_MISSING, decoded[2])
        assertNotEquals(0, decoded[2])
    }

    @Test
    fun `median and multi-round aggregation ignore invalid zero spikes`() {
        assertEquals(3305, CellAnalyzer.median(intArrayOf(3320, 3290, 3305)))
        assertEquals(3305, CellAnalyzer.median(intArrayOf(3320, 3300, 3310, 3290)))

        val r1 = intArrayOf(3310, 3312, 3300, 3315)
        val r2 = intArrayOf(3312, 0, 3302, 3316) // transient 0 at idx=1
        val r3 = intArrayOf(3311, 3314, 3301, 3350) // transient spike at idx=3
        val aggregated = CellAnalyzer.aggregateCellRounds(listOf(r1, r2, r3))
        assertArrayEquals(intArrayOf(3311, 3313, 3301, 3316), aggregated)
    }

    @Test
    fun `evaluate outside honest window returns neutral tiles and condition verdict`() {
        val imbalanced = intArrayOf(3300, 3300, 3300, 3410) // 110 mV delta

        val charging = CellAnalyzer.evaluate(
            cellsMv = imbalanced, soc = 50, speedKmh = 0.0, currentA = 12.0,
            isCharging = true, batTempMinC = 20,
        )
        assertFalse(charging.honestConditions)
        assertEquals(PackVerdictKind.CHARGING, charging.verdict)
        assertTrue(charging.tileLevels.all { it == CellTileLevel.NEUTRAL })
        assertEquals(110, charging.deltaMv)

        val driving = CellAnalyzer.evaluate(
            cellsMv = imbalanced, soc = 50, speedKmh = 42.0, currentA = -2.0,
            isCharging = false, batTempMinC = 20,
        )
        assertFalse(driving.honestConditions)
        assertEquals(PackVerdictKind.DRIVING, driving.verdict)
        assertTrue(driving.tileLevels.all { it == CellTileLevel.NEUTRAL })

        val highCurrent = CellAnalyzer.evaluate(
            cellsMv = imbalanced, soc = 50, speedKmh = 0.0, currentA = -12.0,
            isCharging = false, batTempMinC = 20,
        )
        assertFalse(highCurrent.honestConditions)
        assertEquals(PackVerdictKind.HIGH_CURRENT, highCurrent.verdict)
        assertTrue(highCurrent.tileLevels.all { it == CellTileLevel.NEUTRAL })

        val highSoc = CellAnalyzer.evaluate(
            cellsMv = imbalanced, soc = 92, speedKmh = 0.0, currentA = 0.5,
            isCharging = false, batTempMinC = 20,
        )
        assertFalse(highSoc.honestConditions)
        assertEquals(PackVerdictKind.OUTSIDE_SOC_BAND, highSoc.verdict)
        assertTrue(highSoc.tileLevels.all { it == CellTileLevel.NEUTRAL })
    }

    @Test
    fun `evaluate classifies tiles and pack spread in warm and cold honest windows`() {
        // Median = 3310. Deviations: 0, +18 (WARN warm / OK cold), -25 (WARN both), -50 (CRIT) -> delta 78
        val cells = intArrayOf(3310, 3310, 3310, 3328, 3285, 3260)

        val warm = CellAnalyzer.evaluate(
            cellsMv = cells, soc = 55, speedKmh = 0.0, currentA = -1.5,
            isCharging = false, batTempMinC = 20,
        )
        assertTrue(warm.honestConditions)
        assertEquals(PackVerdictKind.WARN_SPREAD, warm.verdict)
        assertEquals(3260, warm.minMv)
        assertEquals(3328, warm.maxMv)
        assertEquals(3310, warm.medianMv)
        assertEquals(68, warm.deltaMv)
        assertEquals(6, warm.minCellIndex1Based)
        assertEquals(4, warm.maxCellIndex1Based)
        assertEquals(
            listOf(
                CellTileLevel.OK,
                CellTileLevel.OK,
                CellTileLevel.OK,
                CellTileLevel.WARN,
                CellTileLevel.WARN,
                CellTileLevel.CRIT,
            ),
            warm.tileLevels,
        )

        // Below COLD_TEMP_C (5 C): tile warn threshold relaxes from 15 mV to 23 mV, so +18 mV is OK
        val cold = CellAnalyzer.evaluate(
            cellsMv = cells, soc = 55, speedKmh = 0.0, currentA = -1.5,
            isCharging = false, batTempMinC = 0,
        )
        assertEquals(CellTileLevel.OK, cold.tileLevels[3])
        assertEquals(CellTileLevel.WARN, cold.tileLevels[4])
        assertEquals(CellTileLevel.CRIT, cold.tileLevels[5])

        val critPack = CellAnalyzer.evaluate(
            cellsMv = intArrayOf(3300, 3300, 3300, 3395),
            soc = 50, speedKmh = 0.0, currentA = 0.0,
            isCharging = false, batTempMinC = 20,
        )
        assertEquals(PackVerdictKind.CRIT_SPREAD, critPack.verdict)
    }

    @Test
    fun `evaluate surfaces persistent laggard verdict and finds laggards across history`() {
        // Cell #3 (1-based) consistently trails by 18 mV across 4 honest snapshots
        val historyNewestFirst = listOf(
            CellAnalyzer.HonestCellRecord(400L, intArrayOf(3310, 3311, 3292, 3310), batTempMinC = 18),
            CellAnalyzer.HonestCellRecord(300L, intArrayOf(3312, 3310, 3294, 3311), batTempMinC = 18),
            CellAnalyzer.HonestCellRecord(200L, intArrayOf(3315, 3314, 3296, 3315), batTempMinC = 18),
            CellAnalyzer.HonestCellRecord(100L, intArrayOf(3310, 3310, 3309, 3310), batTempMinC = 18),
        )
        // Below minSnapshots -> empty
        assertTrue(CellAnalyzer.findPersistentLaggards(historyNewestFirst.take(2)).isEmpty())

        val laggards = CellAnalyzer.findPersistentLaggards(historyNewestFirst)
        assertEquals(1, laggards.size)
        assertEquals(3, laggards[0].cellIndex1Based)
        assertEquals(3, laggards[0].timesLow)

        val eval = CellAnalyzer.evaluate(
            cellsMv = intArrayOf(3310, 3311, 3292, 3310),
            soc = 50, speedKmh = 0.0, currentA = -0.8,
            isCharging = false, batTempMinC = 18, laggards = laggards,
        )
        assertEquals(PackVerdictKind.PERSISTENT_LAGGARD, eval.verdict)
        assertNotNull(eval.topLaggard)
        assertEquals(3, eval.topLaggard?.cellIndex1Based)

        val series = CellAnalyzer.cellHistorySeries(3, historyNewestFirst.reversed())
        assertEquals(4, series.size)
        assertEquals(100L, series.first().timestamp)
        assertEquals(400L, series.last().timestamp)
        assertEquals(3292, series.last().voltageMv)
        assertEquals(-18, series.last().deviationMv)
    }

    @Test
    fun `scheduler triggers REST then WARM only after continuous 120s rest and never a 3rd auto`() {
        val scheduler = CellAutoSnapshotScheduler()
        val day = "2026-12-18"

        // Not honest (high current) -> null
        assertNull(
            scheduler.checkAutoTrigger(
                AutoSnapshotSample(1_000L, day, gearIsPark = true, speedKmh = 0.0, currentA = -8.0, isCharging = false, soc = 50, batTempAvgC = 2)
            )
        )
        // First honest rest -> REST
        assertEquals(
            AutoSnapshotSlot.REST,
            scheduler.checkAutoTrigger(
                AutoSnapshotSample(10_000L, day, gearIsPark = true, speedKmh = 0.0, currentA = -1.0, isCharging = false, soc = 50, batTempAvgC = 2)
            )
        )
        scheduler.markCaptured(AutoSnapshotSlot.REST, day, batTempAvgC = 2, elapsedMs = 10_000L)

        // Warmed from 2 C to 10 C, but hold < 120s -> null
        assertNull(
            scheduler.checkAutoTrigger(
                AutoSnapshotSample(100_000L, day, gearIsPark = true, speedKmh = 0.0, currentA = -1.0, isCharging = false, soc = 50, batTempAvgC = 10)
            )
        )
        // Continuity break at 150s (car moves), then resumes park at 160s
        assertNull(
            scheduler.checkAutoTrigger(
                AutoSnapshotSample(150_000L, day, gearIsPark = false, speedKmh = 12.0, currentA = -25.0, isCharging = false, soc = 49, batTempAvgC = 10)
            )
        )
        assertNull(
            scheduler.checkAutoTrigger(
                AutoSnapshotSample(160_000L, day, gearIsPark = true, speedKmh = 0.0, currentA = -1.0, isCharging = false, soc = 49, batTempAvgC = 10)
            )
        )
        // 60s after resume -> still null (timer restarted!)
        assertNull(
            scheduler.checkAutoTrigger(
                AutoSnapshotSample(220_000L, day, gearIsPark = true, speedKmh = 0.0, currentA = -1.0, isCharging = false, soc = 49, batTempAvgC = 10)
            )
        )
        // >= 120s continuous honest rest since resume -> WARM
        assertEquals(
            AutoSnapshotSlot.WARM,
            scheduler.checkAutoTrigger(
                AutoSnapshotSample(280_000L, day, gearIsPark = true, speedKmh = 0.0, currentA = -1.0, isCharging = false, soc = 49, batTempAvgC = 10)
            )
        )
        scheduler.markCaptured(AutoSnapshotSlot.WARM, day, batTempAvgC = 10, elapsedMs = 280_000L)

        // No 3rd automatic snapshot on the same day
        assertNull(
            scheduler.checkAutoTrigger(
                AutoSnapshotSample(500_000L, day, gearIsPark = true, speedKmh = 0.0, currentA = -0.5, isCharging = false, soc = 49, batTempAvgC = 22)
            )
        )

        // Next day resets daily state -> REST allowed again
        assertEquals(
            AutoSnapshotSlot.REST,
            scheduler.checkAutoTrigger(
                AutoSnapshotSample(90_000_000L, "2026-12-19", gearIsPark = true, speedKmh = 0.0, currentA = -0.5, isCharging = false, soc = 49, batTempAvgC = 8)
            )
        )
    }

    @Test
    fun `scheduler abort checks, seedDayState, and manual cooldown behave per contract`() {
        val scheduler = CellAutoSnapshotScheduler()
        val day = "2026-12-18"

        assertFalse(
            scheduler.shouldAbortCapture(
                AutoSnapshotSample(1_000L, day, gearIsPark = true, speedKmh = 0.0, currentA = -6.0, isCharging = false, soc = 50, batTempAvgC = 15)
            )
        )
        assertTrue(
            scheduler.shouldAbortCapture(
                AutoSnapshotSample(1_000L, day, gearIsPark = false, speedKmh = 0.0, currentA = 0.0, isCharging = false, soc = 50, batTempAvgC = 15)
            )
        )
        assertTrue(
            scheduler.shouldAbortCapture(
                AutoSnapshotSample(1_000L, day, gearIsPark = true, speedKmh = 2.0, currentA = 0.0, isCharging = false, soc = 50, batTempAvgC = 15)
            )
        )
        assertTrue(
            scheduler.shouldAbortCapture(
                AutoSnapshotSample(1_000L, day, gearIsPark = true, speedKmh = 0.0, currentA = 0.0, isCharging = true, soc = 50, batTempAvgC = 15)
            )
        )
        assertTrue(
            scheduler.shouldAbortCapture(
                AutoSnapshotSample(1_000L, day, gearIsPark = true, speedKmh = 0.0, currentA = -11.0, isCharging = false, soc = 50, batTempAvgC = 15)
            )
        )

        scheduler.seedDayState(dayKey = day, hasRest = true, restBatTempC = 10, hasWarm = false, lastManualElapsedMs = 1_000_000L)
        assertFalse(scheduler.canSaveManualSnapshot(elapsedMs = 2_000_000L, dayKey = day))
        assertTrue(scheduler.canSaveManualSnapshot(elapsedMs = 4_600_000L, dayKey = day))
        assertTrue(scheduler.canSaveManualSnapshot(elapsedMs = 2_000_000L, dayKey = "2026-12-19"))

        // With REST already seeded, cold/unchanged temp does not trigger REST again
        assertNull(
            scheduler.checkAutoTrigger(
                AutoSnapshotSample(5_000_000L, day, gearIsPark = true, speedKmh = 0.0, currentA = -0.5, isCharging = false, soc = 50, batTempAvgC = 12)
            )
        )
    }

    @Test
    fun `findPersistentLaggards detects 3 of 6 newest and caps window to 6 newest snapshots`() {
        // 3 low out of 6 newest -> must detect laggard (#3)
        val threeOfSix = (6 downTo 1).map { idx ->
            honestRecord(idx * 100L, lowCell3 = idx <= 3)
        }
        val detectedSix = CellAnalyzer.findPersistentLaggards(threeOfSix)
        assertEquals(1, detectedSix.size)
        assertEquals(3, detectedSix[0].cellIndex1Based)
        assertEquals(3, detectedSix[0].timesLow)
        assertEquals(6, detectedSix[0].snapshots)

        // 4 low in newest 6 + 8 normal older (14 total) -> must detect laggard within 6-snapshot cap
        val recentFourPlusOlderNormal = (14 downTo 1).map { idx ->
            honestRecord(idx * 100L, lowCell3 = idx in 11..14)
        }
        val detectedCapped = CellAnalyzer.findPersistentLaggards(recentFourPlusOlderNormal)
        assertEquals(1, detectedCapped.size)
        assertEquals(3, detectedCapped[0].cellIndex1Based)
        assertEquals(4, detectedCapped[0].timesLow)
        assertEquals(6, detectedCapped[0].snapshots)

        // 0 low in newest 6 + 8 low older (14 total) -> old resolved issue must return empty
        val cleanRecentOlderLow = (14 downTo 1).map { idx ->
            honestRecord(idx * 100L, lowCell3 = idx <= 8)
        }
        assertTrue(CellAnalyzer.findPersistentLaggards(cleanRecentOlderLow).isEmpty())
    }

    @Test
    fun `tileWarnMv returns 15 mV warm and 23 mV cold`() {
        assertEquals(15, CellAnalyzer.tileWarnMv(20))
        assertEquals(23, CellAnalyzer.tileWarnMv(0))
    }

    private fun honestRecord(ts: Long, lowCell3: Boolean) = CellAnalyzer.HonestCellRecord(
        timestamp = ts,
        cellsMv = if (lowCell3) intArrayOf(3310, 3310, 3290, 3310) else intArrayOf(3310, 3310, 3310, 3310),
        batTempMinC = 20,
    )
}
