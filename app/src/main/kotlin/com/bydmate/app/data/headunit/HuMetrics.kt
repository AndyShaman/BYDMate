package com.bydmate.app.data.headunit

/** Data source behind a [HuMetricsSnapshot]. */
enum class HuMonitorSource {
    /** Full metrics read via the shell-uid HelperDaemon (procfs/sysfs + top). */
    HELPER_DAEMON,

    /** App-process-only fallback without HelperDaemon (RAM + PowerManager thermal status only). */
    LOCAL_DEGRADED,
}

/** Parsed aggregate CPU jiffies from the first `cpu` line of `/proc/stat`. */
data class CpuStatSnapshot(
    val totalTicks: Long,
    val idleTicks: Long,
)

/** Parsed RAM totals from `/proc/meminfo` in MiB. */
data class MemInfoSnapshot(
    val totalMb: Int,
    val availableMb: Int,
    val usedMb: Int = (totalMb - availableMb).coerceAtLeast(0),
) {
    val usedPercent: Int
        get() = if (totalMb > 0) ((usedMb.toLong() * 100L) / totalMb).toInt().coerceIn(0, 100) else 0
}

/** Selected thermal zone reading in degrees Celsius. */
data class ThermalZoneReading(
    val zoneName: String,
    val tempCelsius: Double,
)

/** Sort criteria for the head-unit process list. */
enum class HuProcessSort {
    CPU,
    RAM,
}

/** Single read-only process entry from `top` output. */
data class HuProcessInfo(
    val pid: Int,
    val name: String,
    val cpuPercent: Double,
    val rssMb: Int,
    val displayLabel: String = name,
    val isSelfApp: Boolean = false,
    val isSyntheticFallback: Boolean = false,
)

/**
 * Immutable point-in-time snapshot of head-unit CPU, memory, disk storage, thermal state, and top processes.
 * Strictly read-only — carries no process control actions.
 */
data class HuMetricsSnapshot(
    val source: HuMonitorSource,
    val cpuPercent: Int?,
    val cpuTempC: Double?,
    val cpuTempZone: String? = null,
    val memTotalMb: Int,
    val memUsedMb: Int,
    val memAvailableMb: Int,
    val appPssMb: Int,
    val thermalStatus: Int,
    val topProcesses: List<HuProcessInfo> = emptyList(),
    val storageTotalMb: Long = 0L,
    val storageFreeMb: Long = 0L,
    val updatedAtMs: Long,
) {
    val memUsedPercent: Int
        get() = if (memTotalMb > 0) ((memUsedMb.toLong() * 100L) / memTotalMb).toInt().coerceIn(0, 100) else 0

    val storageUsedMb: Long
        get() = (storageTotalMb - storageFreeMb).coerceAtLeast(0L)

    val storageUsedPercent: Int
        get() = if (storageTotalMb > 0L) {
            ((storageUsedMb * 100L) / storageTotalMb).toInt().coerceIn(0, 100)
        } else {
            0
        }
}
