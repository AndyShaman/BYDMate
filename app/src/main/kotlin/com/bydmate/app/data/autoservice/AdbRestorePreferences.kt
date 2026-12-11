package com.bydmate.app.data.autoservice

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock

/**
 * Persistent state of the ADB restore feature: the user's toggle plus the record of the
 * last `adb_wifi_enabled` write. The write record is persisted (not kept in memory) because
 * the service is restarted far more often than the 10 minute cooldown it guards — without
 * it every restart would pop another system dialog on a network the user has not approved.
 */
interface AdbRestorePreferences {
    fun isEnabled(): Boolean
    fun setEnabled(enabled: Boolean)

    /** Network id (BSSID/SSID) of the last enable-write, or null if there was none. */
    fun lastWriteNetwork(): String?

    /** Timestamp of the last enable-write, 0 if there was none. */
    fun lastWriteAtMs(): Long

    /** Device boot count (`Settings.Global.BOOT_COUNT`) when the last write happened, or [UNKNOWN_BOOT_COUNT]. */
    fun lastWriteBootCount(): Int = UNKNOWN_BOOT_COUNT

    fun recordWrite(network: String?, atMs: Long)

    /** Records an enable-write together with the boot count so a cold reboot resets the cooldown. */
    fun recordWrite(network: String?, atMs: Long, bootCount: Int) {
        recordWrite(network, atMs)
    }

    /** Restores the previous write record if `writeAdbWifiEnabled(1)` was refused by the system. */
    fun restoreWrite(network: String?, atMs: Long, bootCount: Int) {
        recordWrite(network, atMs, bootCount)
    }

    /**
     * True when a write recorded in the same boot is still within [windowMs]. Prefers the
     * monotonic in-process clock in [AdbRestorePreferencesImpl] so NTP/GPS jumps cannot expire
     * or resurrect a write record.
     */
    fun hasRecentWrite(
        nowWallMs: Long,
        currentBootCount: Int = UNKNOWN_BOOT_COUNT,
        windowMs: Long = AdbRestoreManager.WRITE_COOLDOWN_MS,
    ): Boolean {
        val at = lastWriteAtMs()
        if (at <= 0L) return false
        if (!AdbRestorePreferencesImpl.isSameBoot(currentBootCount, lastWriteBootCount())) return false
        return (nowWallMs - at) in 0L until windowMs
    }

    companion object {
        const val UNKNOWN_BOOT_COUNT = -1
    }
}

/** SharedPreferences-backed production implementation, file "adb_restore". */
class AdbRestorePreferencesImpl(context: Context) : AdbRestorePreferences {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    override fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    override fun lastWriteNetwork(): String? = prefs.getString(KEY_LAST_WRITE_NETWORK, null)

    override fun lastWriteAtMs(): Long = prefs.getLong(KEY_LAST_WRITE_AT, 0L)

    override fun lastWriteBootCount(): Int =
        prefs.getInt(KEY_LAST_WRITE_BOOT_COUNT, AdbRestorePreferences.UNKNOWN_BOOT_COUNT)

    override fun recordWrite(network: String?, atMs: Long) {
        recordWrite(network, atMs, AdbRestorePreferences.UNKNOWN_BOOT_COUNT)
    }

    override fun recordWrite(network: String?, atMs: Long, bootCount: Int) {
        prefs.edit()
            .putString(KEY_LAST_WRITE_NETWORK, network)
            .putLong(KEY_LAST_WRITE_AT, atMs)
            .putInt(KEY_LAST_WRITE_BOOT_COUNT, bootCount)
            .apply()
        val elapsed = elapsedRealtimeMs()
        prevWriteElapsedMs = lastWriteElapsedMs
        prevWriteBootCountLocal = lastWriteBootCountLocal
        if (elapsed >= 0L) {
            lastWriteElapsedMs = elapsed
            lastWriteBootCountLocal = bootCount
        }
    }

    override fun restoreWrite(network: String?, atMs: Long, bootCount: Int) {
        val editor = prefs.edit()
        if (network == null && atMs <= 0L) {
            editor
                .remove(KEY_LAST_WRITE_NETWORK)
                .remove(KEY_LAST_WRITE_AT)
                .remove(KEY_LAST_WRITE_BOOT_COUNT)
            lastWriteElapsedMs = NO_LOCAL_WRITE
            lastWriteBootCountLocal = AdbRestorePreferences.UNKNOWN_BOOT_COUNT
        } else {
            editor
                .putString(KEY_LAST_WRITE_NETWORK, network)
                .putLong(KEY_LAST_WRITE_AT, atMs)
                .putInt(KEY_LAST_WRITE_BOOT_COUNT, bootCount)
            lastWriteElapsedMs = prevWriteElapsedMs
            lastWriteBootCountLocal = prevWriteBootCountLocal
        }
        editor.apply()
        prevWriteElapsedMs = NO_LOCAL_WRITE
        prevWriteBootCountLocal = AdbRestorePreferences.UNKNOWN_BOOT_COUNT
    }

    override fun hasRecentWrite(
        nowWallMs: Long,
        currentBootCount: Int,
        windowMs: Long,
    ): Boolean = hasRecentWrite(
        nowWallMs = nowWallMs,
        currentBootCount = currentBootCount,
        windowMs = windowMs,
        nowElapsedMs = elapsedRealtimeMs(),
    )

    /**
     * True when our own recent `adb_wifi_enabled=1` write could have raised the dialog currently
     * on screen. When an in-process monotonic `elapsedRealtime` stamp exists for the same boot it
     * is authoritative (an expired monotonic stamp never falls back to wall clock on rollback);
     * wall clock is only used across process restarts within the same boot.
     */
    fun hasRecentWrite(
        nowWallMs: Long,
        currentBootCount: Int = AdbRestorePreferences.UNKNOWN_BOOT_COUNT,
        windowMs: Long = AdbRestoreManager.WRITE_COOLDOWN_MS,
        nowElapsedMs: Long = elapsedRealtimeMs(),
    ): Boolean {
        val at = lastWriteAtMs()
        if (at <= 0L) return false
        val lastBoot = lastWriteBootCount()
        if (!isSameBoot(currentBootCount, lastBoot)) return false
        val localElapsed = lastWriteElapsedMs
        if (localElapsed >= 0L && nowElapsedMs >= 0L && isSameBoot(currentBootCount, lastWriteBootCountLocal)) {
            return (nowElapsedMs - localElapsed) in 0L until windowMs
        }
        return (nowWallMs - at) in 0L until windowMs
    }

    companion object {
        const val PREFS_NAME = "adb_restore"
        const val KEY_ENABLED = "adb_restore_enabled"
        const val KEY_LAST_WRITE_NETWORK = "last_write_network"
        const val KEY_LAST_WRITE_AT = "last_write_at"
        const val KEY_LAST_WRITE_BOOT_COUNT = "last_write_boot_count"
        private const val NO_LOCAL_WRITE = -1L

        @Volatile
        private var lastWriteElapsedMs: Long = NO_LOCAL_WRITE

        @Volatile
        private var lastWriteBootCountLocal: Int = AdbRestorePreferences.UNKNOWN_BOOT_COUNT

        @Volatile
        private var prevWriteElapsedMs: Long = NO_LOCAL_WRITE

        @Volatile
        private var prevWriteBootCountLocal: Int = AdbRestorePreferences.UNKNOWN_BOOT_COUNT

        internal var elapsedRealtimeMs: () -> Long = {
            runCatching { SystemClock.elapsedRealtime() }.getOrDefault(NO_LOCAL_WRITE)
        }

        internal fun resetLocalWriteForTest() {
            lastWriteElapsedMs = NO_LOCAL_WRITE
            lastWriteBootCountLocal = AdbRestorePreferences.UNKNOWN_BOOT_COUNT
            prevWriteElapsedMs = NO_LOCAL_WRITE
            prevWriteBootCountLocal = AdbRestorePreferences.UNKNOWN_BOOT_COUNT
        }

        internal fun isSameBoot(currentBoot: Int, recordedBoot: Int): Boolean = when {
            currentBoot == AdbRestorePreferences.UNKNOWN_BOOT_COUNT -> true
            recordedBoot == AdbRestorePreferences.UNKNOWN_BOOT_COUNT -> false
            else -> currentBoot == recordedBoot
        }
    }
}
