package com.bydmate.app.data.headunit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HuMetricsParserTest {

    @Test
    fun `parseProcStat parses standard aggregate cpu line and rejects empty or malformed input`() {
        val raw = """
            cpu  1000 50 300 8000 200 10 40 0 0 0
            cpu0 500 25 150 4000 100 5 20 0 0 0
        """.trimIndent()

        val snap = HuMetricsParser.parseProcStat(raw)
        assertNotNull(snap)
        assertEquals(CpuStatSnapshot(totalTicks = 9600L, idleTicks = 8200L), snap)

        assertNull(HuMetricsParser.parseProcStat(""))
        assertNull(HuMetricsParser.parseProcStat("   \n  "))
        assertNull(HuMetricsParser.parseProcStat("cpu abc def ghi"))
        assertNull(HuMetricsParser.parseProcStat("cpu0 500 25 150 4000 100 5 20 0 0 0"))
    }

    @Test
    fun `computeCpuPercent computes delta percent and guards invalid or out-of-range deltas`() {
        val prev = CpuStatSnapshot(totalTicks = 10_000L, idleTicks = 5_000L)
        val curr = CpuStatSnapshot(totalTicks = 11_000L, idleTicks = 5_750L)
        assertEquals(25, HuMetricsParser.computeCpuPercent(prev, curr))

        assertNull(HuMetricsParser.computeCpuPercent(null, curr))
        assertNull(HuMetricsParser.computeCpuPercent(prev, null))
        assertNull(HuMetricsParser.computeCpuPercent(prev, prev))
        assertNull(
            HuMetricsParser.computeCpuPercent(
                prev,
                CpuStatSnapshot(totalTicks = 9_900L, idleTicks = 4_900L),
            ),
        )

        assertEquals(
            0,
            HuMetricsParser.computeCpuPercent(
                CpuStatSnapshot(totalTicks = 1_000L, idleTicks = 500L),
                CpuStatSnapshot(totalTicks = 1_100L, idleTicks = 650L),
            ),
        )
        assertEquals(
            100,
            HuMetricsParser.computeCpuPercent(
                CpuStatSnapshot(totalTicks = 1_000L, idleTicks = 500L),
                CpuStatSnapshot(totalTicks = 1_100L, idleTicks = 450L),
            ),
        )
    }

    @Test
    fun `parseProcMeminfo parses MemTotal and MemAvailable into MB and usedPercent`() {
        val raw = """
            MemTotal:       12288000 kB
            MemFree:         1024000 kB
            MemAvailable:    3072000 kB
            Buffers:          256000 kB
            Cached:          2048000 kB
        """.trimIndent()

        val mem = requireNotNull(HuMetricsParser.parseProcMeminfo(raw))
        assertEquals(12_000, mem.totalMb)
        assertEquals(3_000, mem.availableMb)
        assertEquals(9_000, mem.usedMb)
        assertEquals(75, mem.usedPercent)
    }

    @Test
    fun `parseProcMeminfo falls back to MemFree plus Buffers plus Cached when MemAvailable is absent`() {
        val raw = """
            MemTotal:        8192000 kB
            MemFree:         1024000 kB
            Buffers:          512000 kB
            Cached:          2560000 kB
        """.trimIndent()

        val mem = requireNotNull(HuMetricsParser.parseProcMeminfo(raw))
        assertEquals(8_000, mem.totalMb)
        assertEquals(4_000, mem.availableMb)
        assertEquals(4_000, mem.usedMb)
        assertEquals(50, mem.usedPercent)
    }

    @Test
    fun `parseProcMeminfo returns null on empty input or zero MemTotal`() {
        assertNull(HuMetricsParser.parseProcMeminfo(""))
        assertNull(HuMetricsParser.parseProcMeminfo("MemFree: 102400 kB\n"))
        assertNull(HuMetricsParser.parseProcMeminfo("MemTotal: 0 kB\nMemAvailable: 0 kB\n"))
    }

    @Test
    fun `pickCpuTempCelsius prioritizes cpu zone over battery and pmic and skips bogus values`() {
        val raw = """
            battery=31000
            pm8150_tz=40000
            cpu-0-0-usr=52400
        """.trimIndent()

        val reading = requireNotNull(HuMetricsParser.pickCpuTempCelsius(raw))
        assertEquals("cpu-0-0-usr", reading.zoneName)
        assertEquals(52.4, reading.tempCelsius, 0.01)

        val withBogus = """
            cpu-0-0-usr=-999000
            cpu-0-1-usr=255000
            cpu-0-2-usr=not_a_number
            pm8150_tz=41500
        """.trimIndent()
        val fallbackReading = requireNotNull(HuMetricsParser.pickCpuTempCelsius(withBogus))
        assertEquals("pm8150_tz", fallbackReading.zoneName)
        assertEquals(41.5, fallbackReading.tempCelsius, 0.01)
    }

    @Test
    fun `pickCpuTempCelsius handles Celsius inputs and returns null when empty or all invalid`() {
        val celsius = requireNotNull(HuMetricsParser.pickCpuTempCelsius("cpu-0-0-usr=48\n"))
        assertEquals("cpu-0-0-usr", celsius.zoneName)
        assertEquals(48.0, celsius.tempCelsius, 0.01)

        assertNull(HuMetricsParser.pickCpuTempCelsius(""))
        assertNull(
            HuMetricsParser.pickCpuTempCelsius("cpu-0-0-usr=-999000\nbattery=255000\nx=bad\n"),
        )
    }

    @Test
    fun `parseTopProcesses parses toybox top and tab-separated formats sorted by CPU then RSS`() {
        val toyboxRaw = """
            Tasks: 312 total,   1 running, 311 sleeping,   0 stopped,   0 zombie
              PID USER         PR  NI VIRT  RES  SHR S[%CPU] %MEM     TIME+ ARGS
             1234 u0_a120      20   0 1.2G 185M 120M S  14.5  1.5   2:14.20 ru.yandex.yandexnavi
             2001 u0_a121      20   0 900M 250M 100M S  14.5  2.0   1:00.00 com.bydmate.app
             3002 system       20   0 400M  64M  32M S   3.2  0.5   0:12.10 system_server
        """.trimIndent()

        val toyboxProcs = HuMetricsParser.parseTopProcesses(toyboxRaw)
        assertEquals(3, toyboxProcs.size)
        assertEquals(HuProcessInfo(2001, "com.bydmate.app", 14.5, 250, "com.bydmate.app"), toyboxProcs[0])
        assertEquals(HuProcessInfo(1234, "ru.yandex.yandexnavi", 14.5, 185, "ru.yandex.yandexnavi"), toyboxProcs[1])
        assertEquals(HuProcessInfo(3002, "system_server", 3.2, 64, "system_server"), toyboxProcs[2])

        val tsvRaw = "1234\tru.yandex.yandexnavi\t189440\t14.5\n5678\tcom.spotify.music\t102400\t22.0\n"
        val tsvProcs = HuMetricsParser.parseTopProcesses(tsvRaw)
        assertEquals(2, tsvProcs.size)
        assertEquals(5678, tsvProcs[0].pid)
        assertEquals("com.spotify.music", tsvProcs[0].name)
        assertEquals(22.0, tsvProcs[0].cpuPercent, 0.01)
        assertEquals(100, tsvProcs[0].rssMb)
        assertEquals(1234, tsvProcs[1].pid)
        assertEquals(185, tsvProcs[1].rssMb)
    }

    @Test
    fun `parseTopProcesses skips headers and kernel threads, respects maxCount, and handles empty input`() {
        val raw = """
            10	[kworker/u16:2]	0	0.0
            101	com.app.one	10240	10.0
            102	com.app.two	20480	20.0
            103	com.app.three	30720	30.0
            104	com.app.four	40960	40.0
            105	com.app.five	51200	50.0
            106	com.app.six	61440	60.0
        """.trimIndent()

        val topFive = HuMetricsParser.parseTopProcesses(raw, maxCount = 5)
        assertEquals(5, topFive.size)
        assertEquals(listOf(106, 105, 104, 103, 102), topFive.map { it.pid })
        assertTrue(topFive.none { it.name.startsWith("[") })
        assertTrue(HuMetricsParser.parseTopProcesses("").isEmpty())
    }

    @Test
    fun `buildDegradedSnapshot preserves local memory and thermal status without fake CPU or temp`() {
        val snapshot = HuMetricsParser.buildDegradedSnapshot(
            memTotalMb = 12_000,
            memAvailableMb = 4_000,
            appPssMb = 142,
            thermalStatus = 2,
            nowMs = 1_700_000_000_000L,
        )

        assertEquals(HuMonitorSource.LOCAL_DEGRADED, snapshot.source)
        assertNull(snapshot.cpuPercent)
        assertNull(snapshot.cpuTempC)
        assertTrue(snapshot.topProcesses.isEmpty())
        assertEquals(12_000, snapshot.memTotalMb)
        assertEquals(8_000, snapshot.memUsedMb)
        assertEquals(4_000, snapshot.memAvailableMb)
        assertEquals(142, snapshot.appPssMb)
        assertEquals(2, snapshot.thermalStatus)
        assertEquals(1_700_000_000_000L, snapshot.updatedAtMs)
    }
}
