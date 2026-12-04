package com.bydmate.app.helper.offreport

import android.util.Log
import com.bydmate.app.data.autoservice.SentinelDecoder
import com.bydmate.app.data.vehicle.WriteAllowlist
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Daemon side of «Дворники при выключении»: armed by the app with the resolved gear and speed
 * read addresses, it shares [OffReport]'s power-off listener and raises the front wipers to the
 * service position [DELAY_MS] after the power-off. Writes only the single hardcoded wiper raise
 * fid/value, gated on the support flag (2), gear == P (1), speed == 0 km/h and state != 1.
 */
internal object OffWiper {

    private const val TAG = "OffWiper"
    const val DELAY_MS = 300L
    private const val HAS_FITTED = 2
    private const val GEAR_PARK = 1
    private const val STATE_RAISED = 1
    private const val TX_GET_INT = 5
    private const val TX_GET_FLOAT = 7
    private const val READBACK_ATTEMPTS = 6
    private const val READBACK_DELAY_MS = 500L

    private class Armed(val gearDev: Int, val gearFid: Int, val speedDev: Int, val speedFid: Int)

    @Volatile private var armed: Armed? = null

    /** Direct autoservice read (tx, dev, fid -> value word or null), installed by the daemon. */
    @Volatile internal var reader: (tx: Int, dev: Int, fid: Int) -> Int? = { _, _, _ -> null }

    /** Direct autoservice setInt (dev, fid, value -> raw status or null), installed by the daemon. */
    @Volatile internal var writer: (dev: Int, fid: Int, value: Int) -> Int? = { _, _, _ -> null }

    fun arm(gearDev: Int, gearFid: Int, speedDev: Int, speedFid: Int) {
        armed = Armed(gearDev, gearFid, speedDev, speedFid)
        OffReport.listen()
    }

    fun disarm() {
        armed = null
    }

    /** Called on the vendor listener thread when the power-off fires: must not block. */
    fun onPowerOff() {
        if (armed == null) return
        OffReport.schedule(DELAY_MS, Runnable { guardedRaise() })
    }

    private fun guardedRaise() {
        // One arm, one power-off: the app re-arms on its next run, so an arm it can no longer
        // clear (an app rolled back to a version without the rule) raises the wipers once at most.
        val target = armed ?: return
        armed = null
        runCatching { raise(target) }.onFailure {
            Log.w(TAG, "offwiper: failed: ${it.javaClass.simpleName}")
        }
    }

    private fun raise(target: Armed) {
        val has = reader(TX_GET_INT, WriteAllowlist.WIPER_DEV, WriteAllowlist.WIPER_SERVICE_HAS_FID)
        if (has != HAS_FITTED) {
            Log.i(TAG, "offwiper: has=$has -> refused (unsupported)")
            return
        }
        val before = reader(TX_GET_INT, WriteAllowlist.WIPER_DEV, WriteAllowlist.WIPER_SERVICE_STATE_FID)
        if (before == STATE_RAISED) {
            Log.i(TAG, "offwiper: has=$has state=$before -> already")
            return
        }
        // Speed first, gear last, right before the write: a shift out of P during the other reads
        // must not go out on an old P (the manual raise reads in the same order).
        val speedBits = reader(TX_GET_FLOAT, target.speedDev, target.speedFid)
        val speed = speedBits?.let(SentinelDecoder::parseFloatFromShellInt)?.let { ceil(abs(it)).toInt() }
        if (speed != 0) {
            Log.i(TAG, "offwiper: has=$has state=$before speed=$speed -> refused (speed)")
            return
        }
        val gear = reader(TX_GET_INT, target.gearDev, target.gearFid)
        if (gear != GEAR_PARK) {
            Log.i(TAG, "offwiper: has=$has state=$before speed=$speed gear=$gear -> refused (not P)")
            return
        }
        val status = writer(WriteAllowlist.WIPER_DEV, WriteAllowlist.WIPER_SERVICE_SET_FID, STATE_RAISED)
        val after = mutableListOf<Int?>()
        var confirmed = false
        while (!confirmed && after.size < READBACK_ATTEMPTS) {
            OffReport.sleep(READBACK_DELAY_MS)
            val state = reader(TX_GET_INT, WriteAllowlist.WIPER_DEV, WriteAllowlist.WIPER_SERVICE_STATE_FID)
            after += state
            if (state == STATE_RAISED) confirmed = true
        }
        val verdict = if (confirmed) "raised" else "unconfirmed"
        Log.i(
            TAG,
            "offwiper: has=$has gear=$gear speed=$speed before=$before status=$status after=$after -> $verdict",
        )
    }

    internal fun resetForTest() {
        armed = null
    }
}
