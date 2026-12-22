package com.bydmate.app.helper.cells

import android.hardware.bydauto.BYDAutoEventValue
import android.hardware.bydauto.gb.AbsBYDAutoGBListener
import android.util.Log
import com.bydmate.app.helper.describeRootCause
import com.bydmate.app.helper.push.FID_PUSH_DEVICE_CLASSES
import com.bydmate.app.helper.push.FID_PUSH_NOT_IN_FEATURE_MAP
import com.bydmate.app.helper.push.confirmRegistration
import com.bydmate.app.helper.push.deviceInstance
import com.bydmate.app.helper.push.findListenerMethod
import java.lang.reflect.Method

/**
 * Daemon side of the per-cell stream: one listener on the GB device (dev 1039) for the stream
 * fid, folding every frame into a [CellStreamAssembler]. Read-only toward the car: only
 * registerListener / unregisterListener, never a write.
 *
 * The app keeps the listener alive by calling [listen] and [snapshot]; frames alone do not, so a
 * dead app cannot leave the BMS stream running: after [WATCHDOG_TIMEOUT_MS] without a client call
 * the watchdog unregisters it.
 *
 * Locking rule, as in FidPushRegistry: [lock] guards our own state only. No vendor call
 * (getInstance, registerListener, unregisterListener, the listener-map readback) runs while it is
 * held — the firmware dispatches frames under its own listener-map monitor into [onFrame], which
 * takes [lock], so holding [lock] across a vendor call would invert the lock order.
 */
@Suppress("TooManyFunctions") // listen, watchdog and unregister retry each split into lock-free vendor steps
internal object CellStreamTap {

    const val WATCHDOG_TIMEOUT_MS = 30_000L
    private const val WATCHDOG_TICK_MS = 5_000L
    private const val MAX_LOGGED_LENGTHS = 4
    private const val TAG = "CellStream"

    private class Registration(val device: Any, val listener: Any, val unregister: Method)

    /** Internal rather than private so the tests can assert it is free during a vendor call. */
    internal val lock = Any()

    /** Test seams: the daemon always uses the real vendor device, listener and clock. */
    internal var deviceFactory: (String) -> Any = ::deviceInstance
    internal var listenerFactory: ((ByteArray) -> Unit) -> Any = { sink -> CellStreamListener(sink) }
    internal var clock: () -> Long = android.os.SystemClock::elapsedRealtime
    internal var autoWatchdog: Boolean = true

    // All guarded by [lock].
    private val assembler = CellStreamAssembler { clock() }
    private var registration: Registration? = null
    /** Listeners whose unregisterListener threw: retried by the next call or watchdog tick. */
    private val pendingUnregister = mutableListOf<Registration>()
    private var lastContactMs = 0L
    /** Frame lengths already logged in this listening period. */
    private val seenLengths = mutableSetOf<Int>()
    private var watchdog: Thread? = null

    fun listen(enable: Boolean): CellListenResult {
        if (!enable) {
            val active = synchronized(lock) { detachLocked() }
            drainPendingUnregister()
            unregister(active)
            return CellListenResult(CellListenResult.STATUS_OK)
        }
        drainPendingUnregister()
        synchronized(lock) {
            if (registration != null) {
                lastContactMs = clock()
                return CellListenResult(CellListenResult.STATUS_OK)
            }
            // A listener the firmware still holds must go first: no second one on top of it.
            if (pendingUnregister.isNotEmpty()) {
                return CellListenResult(CellListenResult.STATUS_FAILED, "pending unregister")
            }
        }
        val (result, made) = register()
        if (made == null) return result
        val adopted = synchronized(lock) {
            if (registration != null) {
                false
            } else {
                registration = made
                assembler.reset()
                seenLengths.clear()
                lastContactMs = clock()
                true
            }
        }
        // Another listen won the race: ours is a duplicate listener on the same stream.
        if (!adopted) unregister(made)
        if (adopted && autoWatchdog) startWatchdog()
        return CellListenResult(CellListenResult.STATUS_OK)
    }

    fun snapshot(declaredCellCount: Int = 0, declaredTempCount: Int = 0): CellStreamSnapshot =
        synchronized(lock) {
            lastContactMs = clock()
            assembler.snapshot(declaredCellCount, declaredTempCount)
        }

    /** True when the listener was dropped because the app stopped calling. */
    fun checkWatchdog(): Boolean {
        val expired = synchronized(lock) {
            if (registration != null && clock() - lastContactMs >= WATCHDOG_TIMEOUT_MS) detachLocked() else null
        }
        drainPendingUnregister()
        if (expired != null) {
            Log.w(TAG, "watchdog: no client call for ${WATCHDOG_TIMEOUT_MS} ms, stream unregistered")
            unregister(expired)
        }
        return expired != null
    }

    fun resetForTest() {
        synchronized(lock) {
            registration = null
            pendingUnregister.clear()
            assembler.reset()
            lastContactMs = 0L
            watchdog = null
        }
    }

    /** Vendor calls only — must run with [lock] free. */
    private fun register(): Pair<CellListenResult, Registration?> {
        val className = FID_PUSH_DEVICE_CLASSES[CellStreamProtocol.GB_DEVICE]
            ?: return CellListenResult(CellListenResult.STATUS_UNSUPPORTED, "no GB device class") to null
        val fid = CellStreamProtocol.GB_STREAM_FID
        val (made, register) = runCatching {
            // Each listener's frames carry its identity, so a stale listener never feeds the assembler.
            var createdListener: Any? = null
            val listener = listenerFactory { frame -> onFrame(createdListener, frame) }
            createdListener = listener
            val device = deviceFactory(className)
            val register = findListenerMethod(device, listener, "registerListener", withFeatureIds = true)
            val unregister = findListenerMethod(device, listener, "unregisterListener", withFeatureIds = false)
            register.isAccessible = true
            unregister.isAccessible = true
            Registration(device, listener, unregister) to register
        }.getOrElse { return failed(it) to null }
        val confirmed = runCatching {
            register.invoke(made.device, made.listener, intArrayOf(fid))
            confirmRegistration(made.device, fid)
        }.getOrElse {
            // A listener that got as far as registerListener may be half in: undo it.
            unregister(made)
            return failed(it) to null
        }
        if (confirmed == FID_PUSH_NOT_IN_FEATURE_MAP) {
            Log.i(TAG, "listen unsupported: $confirmed")
            unregister(made)
            return CellListenResult(CellListenResult.STATUS_UNSUPPORTED, confirmed) to null
        }
        Log.i(TAG, "listen dev=${CellStreamProtocol.GB_DEVICE} fid=$fid -> $confirmed")
        return CellListenResult(CellListenResult.STATUS_OK, confirmed) to made
    }

    /** A firmware without the device class or the listener API is a verdict; anything else may pass. */
    private fun failed(t: Throwable): CellListenResult {
        val text = describeRootCause(t)
        Log.w(TAG, "listen failed: $text")
        val missingApi = generateSequence(t) { it.cause }.any {
            it is ClassNotFoundException || it is NoSuchMethodException || it is NoClassDefFoundError
        }
        val status = if (missingApi) CellListenResult.STATUS_UNSUPPORTED else CellListenResult.STATUS_FAILED
        return CellListenResult(status, text)
    }

    /** Vendor binder thread: never lets a throwable escape into the vendor stack. */
    private fun onFrame(source: Any?, frame: ByteArray) {
        runCatching {
            val newLength = synchronized(lock) {
                if (source == null || registration?.listener !== source) return
                assembler.onFrame(frame)
                seenLengths.size < MAX_LOGGED_LENGTHS && seenLengths.add(frame.size)
            }
            // Tells a firmware with yet another frame layout from one that sends nothing at all.
            if (newLength) Log.i(TAG, "first frame of ${frame.size} bytes, head=${frameHead(frame)}")
        }.onFailure { Log.w(TAG, "frame failed: $it") }
    }

    /** The header only: which page on which channel, never the payload. */
    private fun frameHead(frame: ByteArray): String =
        frame.take(CellStreamProtocol.HEADER_LEN).joinToString("") { "%02X".format(it) }

    private fun detachLocked(): Registration? {
        val taken = registration
        registration = null
        assembler.reset()
        return taken
    }

    /**
     * Vendor call — never invoke with [lock] held. A failed call is queued for a retry, so a busy
     * binder cannot leave the BMS stream listener behind; the watchdog keeps retrying it.
     */
    private fun unregister(reg: Registration?) {
        if (reg == null) return
        runCatching { reg.unregister.invoke(reg.device, reg.listener) }
            .onSuccess { Log.i(TAG, "unlisten done") }
            .onFailure {
                Log.w(TAG, "unregister failed, will retry: ${describeRootCause(it)}")
                synchronized(lock) { pendingUnregister += reg }
                if (autoWatchdog) startWatchdog()
            }
    }

    /** Retries the queued unregisters — must run with [lock] free; a failure queues it again. */
    private fun drainPendingUnregister() {
        val batch = synchronized(lock) {
            if (pendingUnregister.isEmpty()) return
            pendingUnregister.toList().also { pendingUnregister.clear() }
        }
        batch.forEach { unregister(it) }
    }

    /**
     * One checker thread per listening period; it exits on its own once the listener is gone and
     * no failed unregister waits for a retry.
     */
    private fun startWatchdog() {
        val thread = synchronized(lock) {
            if (watchdog?.isAlive == true) return
            Thread({
                while (synchronized(lock) { registration != null || pendingUnregister.isNotEmpty() }) {
                    Thread.sleep(WATCHDOG_TICK_MS)
                    runCatching { checkWatchdog() }.onFailure { Log.w(TAG, "watchdog failed: $it") }
                }
            }, "cell-stream-watchdog").also {
                it.isDaemon = true
                watchdog = it
            }
        }
        thread.start()
    }
}

/**
 * The GB listener subclass: the firmware rejects a dynamic Proxy, so the stream needs a real
 * subclass of the device's Abs listener. The frame comes as the event's buffer value; the override
 * only hands it on and never lets a throwable escape.
 */
internal class CellStreamListener(private val sink: (ByteArray) -> Unit) : AbsBYDAutoGBListener() {
    override fun onDataEventChanged(eventType: Int, eventValue: BYDAutoEventValue?) {
        runCatching { eventValue?.bufferDataValue?.let(sink) }
            .onFailure { Log.w("CellStream", "listener failed: $it") }
    }

    override fun onError(errCode: Int, errMessage: String?) {
        Log.w("CellStream", "listener error code=$errCode msg=${errMessage ?: "-"}")
    }
}
