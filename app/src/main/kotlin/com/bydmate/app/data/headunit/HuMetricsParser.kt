package com.bydmate.app.data.headunit

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val MIN_CPU_FIELDS = 4
private const val KIB_PER_MIB = 1024L
private const val MILLI_DEGREE_THRESHOLD = 200.0
private const val MILLI_DEGREE_DIVISOR = 1000.0
private const val MIN_VALID_TEMP_C = -30.0
private const val MAX_VALID_TEMP_C = 130.0
private const val TOYBOX_MIN_COLUMNS = 12
private const val LEGACY_TOP_MIN_COLUMNS = 10

private val WHITESPACE_REGEX = Regex("\\s+")
private val CPU_ZONE_KEYWORDS = listOf("cpu", "core", "cluster", "soc", "tsens", "apss")
private val SECONDARY_ZONE_KEYWORDS = listOf("gpu", "skin")
private val PMIC_ZONE_KEYWORDS = listOf("pmic", "pm8", "pm7", "pm6", "chg", "charger", "usb")
private val BATTERY_ZONE_KEYWORDS = listOf("batt", "bms")

/**
 * Pure parsers for head-unit procfs/sysfs/top metrics and degraded local fallback snapshots.
 * Free of Android framework dependencies so every path is unit-tested on the JVM.
 */
object HuMetricsParser {

    const val DEFAULT_MAX_TOP_PROCESSES = 40

    /** Parses the aggregate `cpu ...` line from `/proc/stat`; returns null on malformed input. */
    fun parseProcStat(raw: String): CpuStatSnapshot? {
        val cpuLine = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("cpu ") || it.startsWith("cpu\t") }
            ?: return null
        val tokens = cpuLine.split(WHITESPACE_REGEX)
        if (tokens.size < MIN_CPU_FIELDS + 1 || tokens[0] != "cpu") return null
        val ticks = LongArray(tokens.size - 1)
        for (i in 1 until tokens.size) {
            val value = tokens[i].toLongOrNull() ?: return null
            if (value < 0L) return null
            ticks[i - 1] = value
        }
        val total = ticks.sum()
        val idle = ticks[3] + if (ticks.size > 4) ticks[4] else 0L
        return CpuStatSnapshot(totalTicks = total, idleTicks = idle)
    }

    /** Computes aggregate CPU busy percentage in `[0, 100]` between two `/proc/stat` snapshots. */
    fun computeCpuPercent(prev: CpuStatSnapshot?, curr: CpuStatSnapshot?): Int? {
        if (prev == null || curr == null) return null
        val totalDelta = curr.totalTicks - prev.totalTicks
        if (totalDelta <= 0L) return null
        val idleDelta = curr.idleTicks - prev.idleTicks
        val busyDelta = totalDelta - idleDelta
        val pct = ((busyDelta.toDouble() / totalDelta.toDouble()) * 100.0).roundToInt()
        return pct.coerceIn(0, 100)
    }

    /** Parses `/proc/meminfo` into MiB, falling back to `MemFree + Buffers + Cached` if needed. */
    fun parseProcMeminfo(raw: String): MemInfoSnapshot? {
        if (raw.isBlank()) return null
        val values = raw.lineSequence().mapNotNull(::parseMeminfoLine).toMap()
        val totalKb = values["MemTotal"] ?: return null
        val totalMb = (totalKb / KIB_PER_MIB).toInt()
        if (totalMb <= 0) return null
        val availKb = values["MemAvailable"]
            ?: ((values["MemFree"] ?: 0L) + (values["Buffers"] ?: 0L) + (values["Cached"] ?: 0L))
        val availableMb = (availKb / KIB_PER_MIB).toInt().coerceIn(0, totalMb)
        val usedMb = (totalMb - availableMb).coerceAtLeast(0)
        return MemInfoSnapshot(totalMb = totalMb, availableMb = availableMb, usedMb = usedMb)
    }

    /**
     * Picks the best valid CPU/SoC thermal zone reading from newline-delimited `type=temp` lines.
     * Prefers CPU/SoC/tsens/core/cluster/ap/gpu/skin zones over pmic/charger/battery zones.
     */
    fun pickCpuTempCelsius(thermalZonesRaw: String): ThermalZoneReading? {
        if (thermalZonesRaw.isBlank()) return null
        return thermalZonesRaw.lineSequence()
            .mapNotNull(::parseThermalZoneLine)
            .minByOrNull { thermalZonePriority(it.zoneName) }
    }

    /**
     * Parses `toybox top -b -n 1` or tab-separated `pid\tname\trssKb\tcpuPct` process rows,
     * skipping headers and kernel threads (`[...]`), sorted descending by CPU% then RSS MiB.
     */
    fun parseTopProcesses(
        raw: String,
        maxCount: Int = DEFAULT_MAX_TOP_PROCESSES,
    ): List<HuProcessInfo> {
        val limit = maxCount.coerceAtLeast(0)
        if (raw.isBlank() || limit == 0) return emptyList()
        return raw.lineSequence()
            .mapNotNull(::parseProcessLine)
            .sortedWith(
                compareByDescending<HuProcessInfo> { it.cpuPercent }
                    .thenByDescending { it.rssMb }
                    .thenBy { it.pid },
            )
            .take(limit)
            .toList()
    }

    /**
     * Marks BYDMate inside [processes] (or synthesizes an entry from [appPssMb] when absent from `top`),
     * and sorts the resulting list by [sortBy] with deterministic tie-breakers.
     */
    @Suppress("LongParameterList") // Public helper API signature shared with UI and unit tests
    fun prepareProcessList(
        processes: List<HuProcessInfo>,
        appPackageName: String,
        appDisplayLabel: String,
        appPssMb: Int,
        appPid: Int,
        sortBy: HuProcessSort,
    ): List<HuProcessInfo> {
        val seenKeys = HashSet<String>(processes.size)
        val deduped = processes.filter { proc ->
            val key = if (proc.pid > 0) "p:${proc.pid}" else "n:${proc.name}"
            seenKeys.add(key)
        }
        val selfIdx = findSelfProcessIndex(deduped, appPackageName, appPid)
        val normalized = if (selfIdx >= 0) {
            deduped.mapIndexed { idx, proc ->
                proc.copy(isSelfApp = idx == selfIdx, isSyntheticFallback = false)
            }
        } else {
            val others = deduped.map { it.copy(isSelfApp = false, isSyntheticFallback = false) }
            if (appPssMb > 0 && appPackageName.isNotBlank()) {
                others + HuProcessInfo(
                    pid = appPid,
                    name = appPackageName,
                    cpuPercent = 0.0,
                    rssMb = appPssMb,
                    displayLabel = appDisplayLabel,
                    isSelfApp = true,
                    isSyntheticFallback = true,
                )
            } else {
                others
            }
        }
        val comparator = when (sortBy) {
            HuProcessSort.CPU -> compareBy<HuProcessInfo> { it.isSyntheticFallback }
                .thenByDescending { it.cpuPercent }
                .thenByDescending { it.rssMb }
                .thenBy { it.pid }
            HuProcessSort.RAM -> compareByDescending<HuProcessInfo> { it.rssMb }
                .thenByDescending { it.cpuPercent }
                .thenBy { it.pid }
        }
        return normalized.sortedWith(comparator)
    }

    /** Builds an honest local-only snapshot when HelperDaemon is unavailable. */
    @Suppress("LongParameterList") // Public snapshot builder API shared with repository and unit tests
    fun buildDegradedSnapshot(
        memTotalMb: Int,
        memAvailableMb: Int,
        appPssMb: Int,
        thermalStatus: Int,
        storageTotalMb: Long = 0L,
        storageFreeMb: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): HuMetricsSnapshot {
        val safeTotal = memTotalMb.coerceAtLeast(0)
        val safeAvailable = memAvailableMb.coerceIn(0, safeTotal)
        val usedMb = (safeTotal - safeAvailable).coerceAtLeast(0)
        val safeStorageTotal = storageTotalMb.coerceAtLeast(0L)
        val safeStorageFree = storageFreeMb.coerceIn(0L, safeStorageTotal)
        return HuMetricsSnapshot(
            source = HuMonitorSource.LOCAL_DEGRADED,
            cpuPercent = null,
            cpuTempC = null,
            cpuTempZone = null,
            memTotalMb = safeTotal,
            memUsedMb = usedMb,
            memAvailableMb = safeAvailable,
            appPssMb = appPssMb.coerceAtLeast(0),
            thermalStatus = thermalStatus,
            topProcesses = emptyList(),
            storageTotalMb = safeStorageTotal,
            storageFreeMb = safeStorageFree,
            updatedAtMs = nowMs,
        )
    }
}

private fun findSelfProcessIndex(
    processes: List<HuProcessInfo>,
    appPackageName: String,
    appPid: Int,
): Int {
    if (appPid > 0) {
        val byPid = processes.indexOfFirst { it.pid == appPid }
        if (byPid >= 0) return byPid
    }
    return if (appPackageName.isNotBlank()) {
        processes.indexOfFirst { it.name == appPackageName }
    } else {
        -1
    }
}

private fun parseMeminfoLine(line: String): Pair<String, Long>? {
    val colon = line.indexOf(':')
    if (colon <= 0) return null
    val key = line.substring(0, colon).trim()
    val valueToken = line.substring(colon + 1).trim().split(WHITESPACE_REGEX).firstOrNull()
    val kb = valueToken?.toLongOrNull()?.takeIf { it >= 0L } ?: return null
    return key to kb
}

private fun parseThermalZoneLine(line: String): ThermalZoneReading? {
    val eq = line.indexOf('=')
    if (eq <= 0) return null
    val zoneName = line.substring(0, eq).trim()
    if (zoneName.isEmpty()) return null
    val rawValue = line.substring(eq + 1).trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
    val tempC = if (abs(rawValue) > MILLI_DEGREE_THRESHOLD) rawValue / MILLI_DEGREE_DIVISOR else rawValue
    if (tempC < MIN_VALID_TEMP_C || tempC > MAX_VALID_TEMP_C) return null
    return ThermalZoneReading(zoneName = zoneName, tempCelsius = tempC)
}

private fun thermalZonePriority(zoneName: String): Int {
    val lower = zoneName.lowercase(Locale.US)
    val isCpuOrAp = CPU_ZONE_KEYWORDS.any { lower.contains(it) } ||
        lower == "ap" || lower.startsWith("ap-") || lower.startsWith("ap_")
    return when {
        isCpuOrAp -> 0
        SECONDARY_ZONE_KEYWORDS.any { lower.contains(it) } -> 1
        BATTERY_ZONE_KEYWORDS.any { lower.contains(it) } -> 4
        PMIC_ZONE_KEYWORDS.any { lower.contains(it) } -> 3
        else -> 2
    }
}

private fun parseProcessLine(line: String): HuProcessInfo? {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return null
    return if (trimmed.contains('\t')) {
        parseTsvProcessLine(trimmed)
    } else {
        parseTopTextProcessLine(trimmed)
    }
}

private fun parseTsvProcessLine(line: String): HuProcessInfo? {
    val parts = line.split('\t')
    if (parts.size < 4) return null
    val pid = parts[0].trim().toIntOrNull()?.takeIf { it > 0 } ?: return null
    val name = parts[1].trim()
    if (name.isEmpty() || name.startsWith("[")) return null
    val rssMb = parseSizeToMb(parts[2].trim()) ?: return null
    val cpuPct = parts[3].trim().removeSuffix("%").toDoubleOrNull()
        ?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
    return HuProcessInfo(pid = pid, name = name, cpuPercent = cpuPct, rssMb = rssMb, displayLabel = name)
}

private fun parseTopTextProcessLine(line: String): HuProcessInfo? {
    val tokens = line.split(WHITESPACE_REGEX)
    val pid = tokens.firstOrNull()?.toIntOrNull()?.takeIf { it > 0 } ?: return null
    val isToyboxRow = tokens.size >= TOYBOX_MIN_COLUMNS &&
        tokens[7].length == 1 && tokens[7][0].isLetter()
    val (rssToken, cpuToken, name) = when {
        isToyboxRow -> Triple(tokens[5], tokens[8], tokens[11])
        tokens.size >= LEGACY_TOP_MIN_COLUMNS && tokens[2].endsWith("%") ->
            Triple(tokens[6], tokens[2], tokens[9])
        else -> return null
    }
    val cleanName = name.trim()
    if (cleanName.isEmpty() || cleanName.startsWith("[")) return null
    val rssMb = parseSizeToMb(rssToken) ?: return null
    val cpuPct = cpuToken.removeSuffix("%").toDoubleOrNull()
        ?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
    return HuProcessInfo(
        pid = pid,
        name = cleanName,
        cpuPercent = cpuPct,
        rssMb = rssMb,
        displayLabel = cleanName,
    )
}

private fun parseSizeToMb(token: String): Int? {
    if (token.isEmpty()) return null
    val upper = token.uppercase(Locale.US)
    val (numPart, factorMb) = when {
        upper.endsWith("T") -> upper.dropLast(1) to (1024.0 * 1024.0)
        upper.endsWith("G") -> upper.dropLast(1) to 1024.0
        upper.endsWith("M") -> upper.dropLast(1) to 1.0
        upper.endsWith("K") -> upper.dropLast(1) to (1.0 / 1024.0)
        upper.endsWith("B") -> upper.dropLast(1) to (1.0 / (1024.0 * 1024.0))
        else -> upper to (1.0 / 1024.0)
    }
    val value = numPart.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
    return (value * factorMb).roundToInt().coerceAtLeast(0)
}
