package com.bydmate.app.perf

import android.location.Location
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.service.TrackingService
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale

internal object BaselineMetrics {
    private val threadMxBean: Any? by lazy {
        runCatching {
            val mf = Class.forName("java.lang.management.ManagementFactory")
            mf.getMethod("getThreadMXBean").invoke(null)
        }.getOrNull()
    }

    private val getCurrentThreadAllocatedBytesMethod by lazy {
        runCatching {
            val iface = Class.forName("com.sun.management.ThreadMXBean")
            iface.getMethod("getCurrentThreadAllocatedBytes")
        }.getOrNull()
    }

    fun emit(id: String, metric: String, value: Any) {
        val line = "BASELINE | $id | $metric | $value"
        println(line)
        System.out.flush()
    }

    fun threadAllocatedBytes(): Long {
        val bean = threadMxBean ?: return 0L
        val m = getCurrentThreadAllocatedBytesMethod ?: return 0L
        return runCatching { (m.invoke(bean) as? Long) ?: 0L }.getOrDefault(0L)
    }

    fun usedHeapMb(): Double {
        repeat(3) {
            System.gc()
            try {
                Thread.sleep(30)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()).toDouble() / (1024.0 * 1024.0)
    }

    fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    fun percentile(values: List<Double>, p: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val idx = ((p / 100.0) * (sorted.size - 1)).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)
    fun fmt2(v: Double): String = String.format(Locale.US, "%.2f", v)
    fun fmt3(v: Double): String = String.format(Locale.US, "%.3f", v)
    fun fmt4(v: Double): String = String.format(Locale.US, "%.4f", v)

    @Suppress("UNCHECKED_CAST")
    private fun <T> trackingFlow(fieldName: String): MutableStateFlow<T> {
        val f = TrackingService::class.java.getDeclaredField(fieldName).apply { isAccessible = true }
        return f.get(null) as MutableStateFlow<T>
    }

    fun setTrackingLastData(data: DiParsData?) {
        trackingFlow<DiParsData?>("_lastData").value = data
    }

    fun setTrackingLastLocation(loc: Location?) {
        trackingFlow<Location?>("_lastLocation").value = loc
    }

    fun setTrackingSessionStartedAt(ts: Long?) {
        trackingFlow<Long?>("_sessionStartedAt").value = ts
    }

    fun setTrackingConnected(connected: Boolean) {
        trackingFlow<Boolean>("_vehicleDataConnected").value = connected
    }
}
