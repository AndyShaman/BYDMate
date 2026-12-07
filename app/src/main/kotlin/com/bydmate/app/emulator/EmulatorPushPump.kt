package com.bydmate.app.emulator

import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.helper.push.FidPushEvent
import com.bydmate.app.helper.push.FidPushResult
import com.bydmate.app.helper.push.FidPushStatus
import com.bydmate.app.helper.push.FidPushStatusRow
import com.bydmate.app.helper.push.FidPushSub
import com.bydmate.app.helper.push.FID_PUSH_DEVICE_CLASSES
import com.bydmate.app.helper.push.FID_PUSH_OK
import com.bydmate.app.helper.push.FID_PUSH_UNSUPPORTED
import com.bydmate.app.helper.push.writePushEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The push half of the emulator, split out of [EmulatorBinder] so the binder stays a thin
 * protocol router. Mirrors the daemon's channel: registration reports OK per supported device,
 * a fixed-tick pump diffs the subscribed fids against the last sent words, coalesces to the
 * latest word per fid, and flushes the batch as one FLAG_ONEWAY TX_PUSH_EVENT into the app's
 * callback binder — the exact shape [com.bydmate.app.data.push.FidPushChannel] reads.
 *
 * The car itself is static: values change only when a write lands (an app command, later the
 * external controller of stage 2), and every write then reaches the app through this pump.
 */
class EmulatorPushPump(
    private val model: EmulatorCarModel,
    private val scope: CoroutineScope,
) {

    /** Everything mutable, guarded together; binder handlers enter through the public verbs. */
    private val lock = Any()
    private var callback: IBinder? = null
    private var subs: List<FidPushSub> = emptyList()
    private var pumpJob: Job? = null
    private var lastSent: MutableMap<Int, Int> = HashMap()
    private var counters: MutableMap<Int, Counter> = HashMap()
    private var deliverErrors: Int = 0
    private var packets: Int = 0
    private var eventsTotal: Int = 0

    /**
     * Installs a subscription. The result table reports OK for every fid whose device has a
     * vendor listener class (the emulator accepts them all) and "unsupported" for the rest —
     * the same split a real daemon reports.
     */
    fun subscribe(cb: IBinder, requested: List<FidPushSub>): List<FidPushResult> {
        val results = requested.map { sub ->
            val supported = sub.device in FID_PUSH_DEVICE_CLASSES
            FidPushResult(sub.fid, sub.device, if (supported) FID_PUSH_OK else FID_PUSH_UNSUPPORTED)
        }
        runCatching { cb.linkToDeath({ stop() }, 0) }
            .onFailure { Log.w(TAG, "callback already dead on subscribe: ${it.message}") }
        synchronized(lock) {
            callback = cb
            subs = requested
            lastSent.clear()
            counters.clear()
            deliverErrors = 0
            packets = 0
            eventsTotal = 0
        }
        pumpJob?.cancel()
        pumpJob = scope.launch { pumpLoop() }
        return results
    }

    /** Drops the subscription; returns the fid count that was in force. */
    fun unsubscribe(): Int {
        stop()
        synchronized(lock) { return subs.size }
    }

    /** Per-fid counters for TX_PUSH_STATUS, the daemon's own table shape. */
    fun status(): FidPushStatus {
        synchronized(lock) {
            val rows = subs.map { sub ->
                val counter = counters[sub.fid]
                FidPushStatusRow(
                    fid = sub.fid,
                    device = sub.device,
                    outcome = FID_PUSH_OK,
                    events = counter?.events ?: 0,
                    lastIntValue = counter?.lastInt ?: 0,
                    lastDoubleValue = counter?.lastDouble ?: 0.0,
                    lastTsElapsed = counter?.lastTs ?: 0L,
                )
            }
            val alive = callback?.let { !isDead(it) } ?: false
            return FidPushStatus(rows, alive, deliverErrors, packets, eventsTotal, coalesced = 0)
        }
    }

    private fun stop() {
        synchronized(lock) {
            pumpJob?.cancel()
            pumpJob = null
            callback = null
        }
    }

    /** Flush whatever moved since the last tick — a write, or nothing. */
    private suspend fun pumpLoop() {
        while (currentCoroutineContext().isActive) {
            delay(PUMP_TICK_MS)
            val batch = collectChanged()
            if (!batch.isNullOrEmpty()) deliver(batch)
        }
    }

    /** Changed fids since the last flush; null while no subscription is in force. */
    private fun collectChanged(): List<FidPushEvent>? {
        val now = SystemClock.elapsedRealtime()
        val out = mutableListOf<FidPushEvent>()
        synchronized(lock) {
            val cb = callback ?: return null
            if (isDead(cb)) return null
            for (sub in subs) {
                val word = model.rawWord(sub.device, sub.fid)
                if (word == null || lastSent[sub.fid] == word) continue
                lastSent[sub.fid] = word
                val double = model.semantic(sub.device, sub.fid) ?: 0.0
                out += FidPushEvent(sub.fid, word, double, now)
                counters.getOrPut(sub.fid) { Counter() }.let {
                    it.events += 1
                    it.lastInt = word
                    it.lastDouble = double
                    it.lastTs = now
                }
            }
            if (out.isNotEmpty()) packets += 1
            eventsTotal += out.size
        }
        return out
    }

    private fun isDead(cb: IBinder): Boolean = runCatching { !cb.isBinderAlive }.getOrDefault(true)

    /** One FLAG_ONEWAY transact, whole flush in one parcel — the daemon's own delivery shape. */
    private fun deliver(batch: List<FidPushEvent>) {
        val cb = synchronized(lock) { callback } ?: return
        val parcel = Parcel.obtain()
        try {
            parcel.writeInterfaceToken(HelperBinderProtocol.PUSH_CALLBACK_DESCRIPTOR)
            writePushEvents(parcel, batch)
            runCatching {
                cb.transact(HelperBinderProtocol.TX_PUSH_EVENT, parcel, null, IBinder.FLAG_ONEWAY)
            }.onFailure {
                synchronized(lock) { deliverErrors += 1 }
                Log.w(TAG, "push delivery failed: ${it.message}")
            }
        } finally {
            parcel.recycle()
        }
    }

    private class Counter {
        var events: Int = 0
        var lastInt: Int = 0
        var lastDouble: Double = 0.0
        var lastTs: Long = 0L
    }

    companion object {
        private const val TAG = "EmulatorPushPump"

        /** The daemon flushes at most a few times a second; half a second keeps up with it. */
        const val PUMP_TICK_MS = 500L
    }
}
