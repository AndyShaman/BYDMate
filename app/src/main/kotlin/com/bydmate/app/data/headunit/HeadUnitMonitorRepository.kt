package com.bydmate.app.data.headunit

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import com.bydmate.app.data.vehicle.HelperClient
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Strictly read-only head-unit resource monitor repository.
 * Uses [HelperClient] (procfs/sysfs + bounded `top`) when the daemon is reachable, and degrades
 * honestly to local Android memory + thermal status otherwise. Never stops or kills any process.
 */
@Singleton
class HeadUnitMonitorRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val helperClient: HelperClient,
) {
    private val labelCache = ConcurrentHashMap<String, String>()
    private val pssCacheLock = Any()
    private var cachedAppPssMb: Int? = null
    private var cachedAppPssAtMs: Long = 0L
    private val storageCacheLock = Any()
    private var cachedStorageMb: Pair<Long, Long>? = null
    private var cachedStorageAtMs: Long = 0L
    @Volatile private var lastOneShotCpu: CpuStatSnapshot? = null

    /**
     * Convenience one-shot read-only snapshot (used by the voice agent's `get_app_status` tool).
     * Retains the last CPU sample so repeated queries report a real CPU percentage delta.
     */
    suspend fun pollSnapshot(includeTopProcesses: Boolean = true): HuMetricsSnapshot {
        val (snapshot, nextCpu) = pollSnapshot(prevCpu = lastOneShotCpu, includeTopProcs = includeTopProcesses)
        lastOneShotCpu = nextCpu
        return snapshot
    }

    /**
     * Polls one snapshot on [Dispatchers.IO]. Returns the new [HuMetricsSnapshot] alongside the
     * latest [CpuStatSnapshot] to feed into the next poll's CPU delta calculation.
     */
    suspend fun pollSnapshot(
        prevCpu: CpuStatSnapshot?,
        includeTopProcs: Boolean,
    ): Pair<HuMetricsSnapshot, CpuStatSnapshot?> = withContext(Dispatchers.IO) {
        val (localTotalMb, localAvailMb, appPssMb) = readLocalMemory()
        val (storageTotalMb, storageFreeMb) = readStorageMb()
        val thermalStatus = readThermalStatus()
        val nowMs = System.currentTimeMillis()

        val raw = helperClient.readHuMetrics()
            ?: return@withContext HuMetricsParser.buildDegradedSnapshot(
                memTotalMb = localTotalMb,
                memAvailableMb = localAvailMb,
                appPssMb = appPssMb,
                thermalStatus = thermalStatus,
                storageTotalMb = storageTotalMb,
                storageFreeMb = storageFreeMb,
                nowMs = nowMs,
            ) to null

        val currCpu = HuMetricsParser.parseProcStat(raw.procStatLine)
        val cpuPercent = HuMetricsParser.computeCpuPercent(prevCpu, currCpu)
        val parsedMem = HuMetricsParser.parseProcMeminfo(raw.procMeminfoRaw)
        val totalMb = parsedMem?.totalMb ?: localTotalMb
        val availableMb = parsedMem?.availableMb ?: localAvailMb
        val usedMb = parsedMem?.usedMb ?: (totalMb - availableMb).coerceAtLeast(0)
        val thermalReading = HuMetricsParser.pickCpuTempCelsius(raw.thermalZonesRaw)
        val topProcesses = if (includeTopProcs) readTopProcesses() else emptyList()

        val snapshot = HuMetricsSnapshot(
            source = HuMonitorSource.HELPER_DAEMON,
            cpuPercent = cpuPercent,
            cpuTempC = thermalReading?.tempCelsius,
            cpuTempZone = thermalReading?.zoneName,
            memTotalMb = totalMb,
            memUsedMb = usedMb,
            memAvailableMb = availableMb,
            appPssMb = appPssMb,
            thermalStatus = thermalStatus,
            topProcesses = topProcesses,
            storageTotalMb = storageTotalMb,
            storageFreeMb = storageFreeMb,
            updatedAtMs = nowMs,
        )
        snapshot to currCpu
    }

    private fun readLocalMemory(): Triple<Int, Int, Int> {
        val memInfo = ActivityManager.MemoryInfo()
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.getMemoryInfo(memInfo)
        }
        val totalMb = (memInfo.totalMem / BYTES_PER_MIB).toInt().coerceAtLeast(0)
        val availMb = (memInfo.availMem / BYTES_PER_MIB).toInt().coerceIn(0, totalMb)

        val appPssMb = readAppPssMb()
        return Triple(totalMb, availMb, appPssMb)
    }

    private fun readAppPssMb(): Int = synchronized(pssCacheLock) {
        val nowMs = SystemClock.elapsedRealtime()
        val cached = cachedAppPssMb
        if (cached != null && nowMs - cachedAppPssAtMs in 0L until PSS_CACHE_MS) {
            return cached
        }
        val debugMem = Debug.MemoryInfo()
        runCatching { Debug.getMemoryInfo(debugMem) }
        val appPssMb = (debugMem.totalPss / KIB_PER_MIB).coerceAtLeast(0)
        cachedAppPssMb = appPssMb
        cachedAppPssAtMs = nowMs
        appPssMb
    }

    private fun readStorageMb(): Pair<Long, Long> = synchronized(storageCacheLock) {
        val nowMs = SystemClock.elapsedRealtime()
        val cached = cachedStorageMb
        if (cached != null && nowMs - cachedStorageAtMs in 0L until STORAGE_CACHE_MS) {
            return cached
        }
        val measured = runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            val totalMb = (stat.totalBytes / BYTES_PER_MIB).coerceAtLeast(0L)
            val freeMb = (stat.availableBytes / BYTES_PER_MIB).coerceIn(0L, totalMb)
            totalMb to freeMb
        }.getOrDefault(0L to 0L)
        cachedStorageMb = measured
        cachedStorageAtMs = nowMs
        measured
    }

    private fun readThermalStatus(): Int = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
    }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)

    private suspend fun readTopProcesses(): List<HuProcessInfo> {
        val topRaw = helperClient.readTopProcs() ?: return emptyList()
        return HuMetricsParser.parseTopProcesses(topRaw).map { proc ->
            proc.copy(displayLabel = resolveAppLabel(proc.name))
        }
    }

    private fun resolveAppLabel(processName: String): String {
        labelCache[processName]?.let { return it }
        val packageName = processName.substringBefore(':')
        val resolved = if (packageName.contains('.')) {
            runCatching {
                val pm = context.packageManager
                val appInfo = pm.getApplicationInfo(packageName, 0)
                pm.getApplicationLabel(appInfo).toString().trim().takeIf { it.isNotEmpty() }
            }.getOrNull() ?: processName
        } else {
            processName
        }
        if (labelCache.size < MAX_LABEL_CACHE_SIZE) {
            labelCache[processName] = resolved
        }
        return resolved
    }

    companion object {
        private const val BYTES_PER_MIB = 1024L * 1024L
        private const val KIB_PER_MIB = 1024
        private const val MAX_LABEL_CACHE_SIZE = 128
        private const val PSS_CACHE_MS = 10_000L
        private const val STORAGE_CACHE_MS = 30_000L
    }
}
