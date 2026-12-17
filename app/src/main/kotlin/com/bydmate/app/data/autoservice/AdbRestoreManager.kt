package com.bydmate.app.data.autoservice

import android.util.Log
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton

/** The manager's own long-lived scope: retries must outlive the screen that started them. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AdbRestoreScope

/**
 * Brings the classic ADB port back after a reboot on firmwares (DiLink builds from mid-2026,
 * «2606») where BYD dropped the init hook that used to keep port 5555 open. Without it the
 * helper daemon never starts and every write feature of the app is dead until the user
 * re-enables ADB by hand.
 *
 * The path is Android's own wireless debugging: switch `adb_wifi_enabled` on (needs
 * WRITE_SECURE_SETTINGS, self-granted earlier over the still-alive classic channel), find the
 * `_adb-tls-connect._tcp` port over mDNS, connect to it with the same RSA key the daemon
 * already trusts (it is in `/data/misc/adb/adb_keys`, so no pairing code), and ask the daemon
 * for `tcpip:5555`.
 *
 * Two facts the user cannot be spared: Android refuses to enable wireless debugging without a
 * Wi-Fi connection, and the first enable on each network raises a system dialog that only the
 * user can confirm. Both are surfaced as states, never worked around.
 *
 * Wireless debugging only exists from Android 11: on older head units the feature is
 * [AdbRestoreState.Unsupported] and never attempts anything, whatever the stored toggle says.
 */
@Singleton
class AdbRestoreManager @Inject constructor(
    private val prefs: AdbRestorePreferences,
    private val system: AdbRestoreSystem,
    @AdbRestoreScope private val scope: CoroutineScope,
) {

    private val _state = MutableStateFlow(
        if (isSupported()) AdbRestoreState.Disabled else AdbRestoreState.Unsupported
    )
    val state: StateFlow<AdbRestoreState> = _state.asStateFlow()

    /** Label of the last trigger that ran an attempt, and how many retries it has cost — for the dump. */
    @Volatile
    var lastTrigger: String = "none"
        private set

    @Volatile
    var retryCount: Int = 0
        private set

    // The retry wave. NeedsDialog is the one verdict the user can lift without touching the app
    // (the system dialog is waiting), so it is the one we keep re-checking; every other verdict is
    // either terminal or has its own event to wake us.
    private var retryJob: Job? = null

    // Attempts are serialized: mDNS discovery alone holds the lock for up to 45 s.
    private val mutex = Mutex()

    // A trigger that arrives while an attempt is running is coalesced into one rerun instead of
    // being dropped. Dropping it lost the trigger that matters most: the one right after the
    // user switched the feature back on, whose generation the running attempt cannot serve.
    private val rerunRequested = AtomicBoolean(false)

    // Bumped whenever the user switches the feature off. An attempt spends most of its life
    // suspended (discovery alone runs up to 45 s), so a running attempt has to notice that the
    // toggle went off under it — otherwise it would re-enable wireless debugging, run tcpip and
    // overwrite Disabled, right after the user asked for the opposite.
    private val generation = AtomicInteger(0)

    // True once THIS locked attempt's own write to adb_wifi_enabled got reverted by the system —
    // never when a write was merely suppressed by the cooldown. Reset once per call to runAttempt,
    // not per pass of its while loop: a coalesced rerun that lands on a suppressed write must not
    // erase the real revert an earlier pass of the same attempt already saw — nothing changed since
    // the wave that verdict would start, so afterAttempt still has to see it after the loop ends.
    private var writeWasReverted = false

    // Set once a wave spends its whole budget without the dialog being confirmed, to the network
    // it was fought on. While the current network matches, passive triggers (watchdog, service
    // start) may still send their own cooldown-gated write, but must not start a new wave over
    // it — that is what let the dialog keep nagging for the rest of the trip.
    private var exhaustedNetwork: String? = null

    // The "unsupported" reason is logged once per process, not on every trigger.
    private val unsupportedLogged = AtomicBoolean(false)

    // One enable attempt per process for the dialog auto-allow (see ensureAccessibilityForDialog).
    @Volatile
    private var a11yEnableAttempted = false

    /** True while the toggle is on. */
    fun isEnabled(): Boolean = prefs.isEnabled()

    /** False on Android 10 and older, which have no wireless debugging to restore through. */
    fun isSupported(): Boolean = isSupportedOn(system.sdkInt())

    /**
     * Persists the toggle. Turning it off also switches wireless debugging back off, so the
     * feature leaves nothing enabled behind it (only possible while the permission is granted).
     */
    fun setEnabled(enabled: Boolean) {
        prefs.setEnabled(enabled)
        if (!enabled) {
            stopRetryWave("toggle off")
            // Invalidate any attempt in flight BEFORE the write, so it cannot squeeze its own
            // enable-write in between and leave wireless debugging on.
            generation.incrementAndGet()
            if (system.hasWriteSecureSettings()) system.writeAdbWifiEnabled(0)
            transition(AdbRestoreState.Disabled, "toggle off")
        } else {
            // A fresh "on" is the user asking us to try again on whatever network they are on now.
            exhaustedNetwork = null
        }
    }

    /**
     * Runs one restore attempt if the situation calls for one. Safe to call from any trigger
     * (service start, Wi-Fi appearing, helper watchdog); a call that arrives while an attempt is
     * running is coalesced into a single rerun once that attempt finishes.
     *
     * [trigger] is a short label naming the call site; it lands in the log so a dump shows which
     * event set the restore going.
     */
    suspend fun attemptIfNeeded(trigger: String = TRIGGER_UNKNOWN) {
        // A toggle switched on by an earlier version stays stored, but must not cost a 45 s mDNS
        // wait on every trigger for a service that cannot exist here.
        if (!isSupported()) {
            if (unsupportedLogged.compareAndSet(false, true)) {
                Log.i(TAG, "unsupported on API ${system.sdkInt()} (needs Wireless debugging, API $MIN_SDK+)")
            }
            return
        }
        // afterAttempt runs inside runAttempt now, while the lock from the attempt it is judging
        // is still held — see the comment on that call for why.
        runAttempt(trigger)
    }

    /**
     * [attemptIfNeeded] for callers that have no scope of their own to run it in — the Settings
     * screen, whose composition ends the moment the user leaves it, taking the helper bootstrap
     * at the end of a successful restore down with it.
     */
    fun requestAttempt(trigger: String) {
        scope.launch {
            runCatching { attemptIfNeeded(trigger) }
                .onFailure { Log.w(TAG, "attempt from $trigger failed: ${it.message}") }
        }
    }

    /** Runs an attempt under the lock; false when the call was coalesced into a running one. */
    private suspend fun runAttempt(trigger: String, isRetry: Boolean = false): Boolean {
        if (!mutex.tryLock()) {
            rerunRequested.set(true)
            Log.d(TAG, "attempt already in flight, coalescing trigger=$trigger")
            return false
        }
        // Set when a rerun request arrives while we are dying from cancellation: the while loop
        // below never gets to re-check it once we rethrow, so it is handed to a fresh coroutine
        // in `finally`, after the mutex it would need is actually free.
        var handOffRerun = false
        try {
            // Ignore a request left over from before this lock was taken: this very call is it.
            rerunRequested.set(false)
            // Reset once for the whole locked attempt, not per pass: a coalesced rerun's own pass
            // (e.g. hitting the write cooldown) must not erase the true verdict an earlier pass
            // already produced this same attempt — afterAttempt reads it once, after the loop ends.
            writeWasReverted = false
            var again = true
            while (again) {
                val gen = generation.get()
                lastTrigger = trigger
                Log.i(TAG, "attempt start trigger=$trigger gen=$gen")
                try {
                    // An explicit "settings" trigger is the user opening the screen to confirm the
                    // dialog right now — the write cooldown exists for triggers nobody is watching
                    // for, and must not make them wait out a wave's own cooldown too.
                    attemptLocked(gen, force = trigger == "settings")
                } catch (e: CancellationException) {
                    // Switching the toggle off cancels the retry wave, which kills this coroutine
                    // at its next sleep — possibly the settle wait right after our own enable-write.
                    // The attempt is over, but the setting it changed is still ours to undo, and the
                    // rollback is plain non-suspending code, so it runs even on a dead coroutine.
                    abandonedAfterEnable(gen)
                    if (rerunRequested.compareAndSet(true, false)) handOffRerun = true
                    throw e
                } catch (e: Exception) {
                    transitionIfCurrent(
                        gen, AdbRestoreState.Failed(e.message ?: e.javaClass.simpleName), "exception")
                }
                // Only triggers that arrived DURING the attempt above rerun it, and the flag is
                // cleared as it is read, so a quiet system ends the loop after one pass.
                again = if (_state.value === AdbRestoreState.AuthRejected &&
                    generation.get() == gen && prefs.isEnabled()
                ) {
                    // adbd itself refused our key: a rerun would only run mDNS again and overwrite
                    // the one verdict the user has to act on. A toggle flipped off and on meanwhile
                    // is a new generation and still gets its rerun below.
                    rerunRequested.set(false)
                    false
                } else {
                    rerunRequested.compareAndSet(true, false)
                }
                if (again) Log.d(TAG, "rerunning for a trigger that arrived mid-attempt")
            }
            // Judge the verdict while the mutex from THIS attempt is still held: releasing it
            // first would let another trigger's own attempt run and reset writeWasReverted (or
            // start its own suppressed write) before this verdict got read, silencing a wave that
            // a real revert should have started. Skipped for a retry pass — the wave loop that
            // launched it decides for itself whether to continue, and calling stopRetryWave from
            // here would cancel the very coroutine currently running it. Also skipped when the
            // loop above threw (the throw jumps straight past this to `finally`): a cancelled
            // attempt has nothing to judge, setEnabled(false) already published Disabled.
            if (!isRetry) afterAttempt(trigger)
        } finally {
            mutex.unlock()
            // This coroutine is on its way out from the CancellationException above; the request
            // it is carrying runs in the manager's own scope, which the cancellation did not touch.
            if (handOffRerun) requestAttempt("rerun after cancel")
        }
        return true
    }

    /**
     * Keeps the retry wave in step with the verdict the attempt just produced: NeedsDialog means
     * the user has not confirmed the system dialog yet, and the confirmation produces no event we
     * can subscribe to — polling for it is the only way. Every other verdict ends the wave.
     */
    @Synchronized
    private fun afterAttempt(trigger: String) {
        val state = _state.value
        // The user explicitly opened settings: whatever a past wave gave up on, this is a new
        // attempt at their own request and deserves a real shot, not a memory of last time.
        if (trigger == "settings") exhaustedNetwork = null
        if (state === AdbRestoreState.NeedsDialog) {
            // A cooldown-suppressed write changed nothing — same dialog state as before this
            // call, so it must not read as a fresh reason to start polling.
            if (!writeWasReverted) return
            val network = system.wifiNetwork()
            if (network != null && network == exhaustedNetwork) {
                Log.i(TAG, "retry wave skipped, budget spent on $network")
                return
            }
            startRetryWave(trigger)
        } else {
            if (state is AdbRestoreState.Restored || state === AdbRestoreState.NotNeeded) {
                exhaustedNetwork = null
            }
            // WaitingWifi and Failed are transient: a radio blip under a passive trigger must not
            // kill the wave polling for the dialog the user may be looking at right now. Only the
            // verdicts that settle the dialog question end it.
            if (state !== AdbRestoreState.WaitingWifi && state !is AdbRestoreState.Failed) {
                stopRetryWave(state.toString())
            }
        }
    }

    /**
     * Starts the 2 s / 5 s / 10 s / 15 s … wave, bounded by [RETRY_BUDGET_MS] so a car parked all
     * day on a network the user will never approve does not keep raising the dialog. A wave already
     * in flight is left alone — the triggers that arrive during one are exactly what it is for.
     *
     * Called from [afterAttempt] while the attempt's own mutex is still held: `scope.launch` only
     * schedules the wave's coroutine, it does not run it inline, and the coroutine's first move
     * once it does run is a sleep, THEN a (non-blocking) `mutex.tryLock()` — so there is no attempt
     * to reacquire a lock this call site is holding, and no deadlock.
     */
    private fun startRetryWave(trigger: String) {
        if (retryJob?.isActive == true) return
        retryCount = 0
        retryJob = scope.launch {
            val deadline = system.monotonicMs() + RETRY_BUDGET_MS
            var index = 0
            while (true) {
                val waitMs = RETRY_DELAYS_MS.getOrElse(index) { RETRY_DELAYS_MS.last() }
                if (system.monotonicMs() + waitMs > deadline) {
                    exhaustedNetwork = prefs.lastWriteNetwork()
                    Log.i(TAG, "retry budget of ${RETRY_BUDGET_MS / 1000}s spent, waiting for a new trigger")
                    return@launch
                }
                index++
                retryCount = index
                Log.i(TAG, "retry #$index in ${waitMs / 1000}s (trigger=$trigger, reason=${_state.value})")
                system.sleep(waitMs)
                runAttempt("retry#$index", isRetry = true)
                if (_state.value !== AdbRestoreState.NeedsDialog) {
                    Log.i(TAG, "retry wave done after #$index, state=${_state.value}")
                    return@launch
                }
            }
        }
    }

    @Synchronized
    private fun stopRetryWave(reason: String) {
        val job = retryJob ?: return
        retryJob = null
        if (job.isActive) Log.i(TAG, "retry wave cancelled reason=$reason")
        job.cancel()
    }

    private suspend fun attemptLocked(gen: Int, force: Boolean) {
        if (!prefs.isEnabled()) {
            transition(AdbRestoreState.Disabled, "toggle off")
            return
        }
        if (system.classicConnect()) {
            if (abandoned(gen)) return
            // The classic port answering is the one moment a shell command can reach us: take the
            // permission now so the next reboot can be restored without it (idempotent, see TrackingService).
            if (!system.hasWriteSecureSettings()) {
                val granted = system.selfGrantWriteSecureSettings()
                Log.i(TAG, "self-grant WRITE_SECURE_SETTINGS over classic port: $granted")
            }
            // The grant suspended: a toggle flipped meanwhile must not start the helper or publish NotNeeded.
            if (abandoned(gen)) return
            ensureKeyNeverExpires(gen)
            // The classic port may have come alive outside restoreOverTls (e.g. manual dialog
            // approval or another app); bring the helper up BEFORE publishing NotNeeded so
            // observers never evaluate the verdict while the daemon is still starting (#491).
            markClassicAlive(gen)
            return
        }
        if (abandoned(gen)) return
        if (!system.hasWriteSecureSettings()) {
            transition(AdbRestoreState.NeedsActivation, "no WRITE_SECURE_SETTINGS")
            return
        }
        // Before wireless debugging goes on: the TLS path below depends on adbd still trusting our key.
        ensureKeyNeverExpires(gen)
        if (classicFirst(gen)) return
        val network = system.wifiNetwork()
        if (network == null) {
            transition(AdbRestoreState.WaitingWifi, "no wifi")
            return
        }

        if (!enableWirelessDebugging(gen, network, force)) return
        restoreOverTls(gen)
    }

    /**
     * Switches off Android's revocation of ADB keys unused for 7 days (#568): once our key is
     * revoked, adbd rejects it on the TLS port and only the user re-enabling ADB by hand helps.
     * Written only when it differs, and only with WRITE_SECURE_SETTINGS held.
     */
    private fun ensureKeyNeverExpires(gen: Int) {
        if (!system.hasWriteSecureSettings()) return
        val current = system.readAdbAllowedConnectionTime()
        if (current == 0L) return
        if (abandoned(gen)) return
        val accepted = system.writeAdbAllowedConnectionTime(0L)
        Log.i(TAG, "adb_allowed_connection_time before=$current set to 0: $accepted")
    }

    /**
     * Tries to bring the classic port back without any dialog: `adb_enabled=1` and the two BYD
     * properties that ask the firmware for ADB over the network. Each is written only when it
     * differs; the properties are usually refused to an app, which costs nothing. When anything
     * actually changed, the port is polled briefly. True when the attempt is over here (restored,
     * or abandoned); false to continue on the wireless path exactly as before.
     */
    private suspend fun classicFirst(gen: Int): Boolean {
        var changed = false
        val adbBefore = system.readAdbEnabled()
        if (adbBefore == 0) {
            if (abandoned(gen)) return true
            val accepted = system.writeAdbEnabled(1)
            val after = system.readAdbEnabled()
            Log.i(TAG, "classic first: adb_enabled before=$adbBefore accepted=$accepted after=$after")
            if (after == 1) changed = true
        }
        for ((key, wanted) in BYD_ADB_PROPS) {
            val before = system.readBydAdbProp(key)
            if (before == wanted) continue
            if (abandoned(gen)) return true
            val accepted = system.writeBydAdbProp(key, wanted)
            val after = system.readBydAdbProp(key)
            Log.i(TAG, "classic first: $key before=$before accepted=$accepted after=$after")
            if (after == wanted) changed = true
        }
        if (!changed) return false
        for (check in 1..CLASSIC_FIRST_POLLS) {
            system.sleep(TCPIP_POLL_INTERVAL_MS)
            if (abandoned(gen)) return true
            if (system.classicConnect()) {
                if (abandoned(gen)) return true
                markRestored(gen, "port 5555 back without a dialog after $check check(s)")
                return true
            }
        }
        Log.i(TAG, "classic first: port 5555 still silent, going on to wireless debugging")
        return false
    }

    /** With wireless debugging on: finds adbd's TLS port and asks it for `tcpip:5555`. */
    private suspend fun restoreOverTls(gen: Int) {
        transition(AdbRestoreState.Connecting, "discovering tls port")

        // adbd publishes its own TLS port; when it is there, mDNS discovery (up to 45 s) is pure
        // waiting. A stale or wrong value costs one short poll and then falls through to mDNS.
        val propPort = system.tlsPortFromProperty()?.takeIf { it > 0 }
        if (propPort != null) {
            Log.i(TAG, "tls port from prop=$propPort")
            when (runTcpip(gen, propPort, TCPIP_POLL_TIMEOUT_MS)) {
                TcpipOutcome.RESTORED, TcpipOutcome.ABANDONED -> return
                // adbd itself answered on its own port: mDNS would only find it again.
                TcpipOutcome.AUTH_REJECTED -> {
                    transition(AdbRestoreState.AuthRejected, "key rejected on prop port $propPort")
                    return
                }
                TcpipOutcome.FAILED ->
                    Log.i(TAG, "prop port $propPort did not bring 5555 back, falling back to mDNS")
            }
        }

        val port = system.discoverTlsPort(DISCOVERY_TIMEOUT_MS)
        if (abandonedAfterEnable(gen)) return
        if (port == null) {
            // A tcpip we already sent to the property port can land after its poll window closed,
            // so the port is checked once more before anything is called a failure — reporting
            // Failed with 5555 answering would also skip the helper bootstrap.
            if (system.classicConnect()) {
                if (abandonedAfterEnable(gen)) return
                markRestored(gen, "port 5555 alive despite mDNS timeout")
                return
            }
            transition(AdbRestoreState.Failed("mDNS timeout"), "no tls service in ${DISCOVERY_TIMEOUT_MS / 1000}s")
            return
        }

        when (runTcpip(gen, port, TCPIP_POLL_TIMEOUT_MS)) {
            TcpipOutcome.RESTORED, TcpipOutcome.ABANDONED -> return
            TcpipOutcome.AUTH_REJECTED ->
                transition(AdbRestoreState.AuthRejected, "key rejected on tls port $port")
            TcpipOutcome.FAILED ->
                transition(AdbRestoreState.Failed("classic port silent after tcpip"), "tls port $port")
        }
    }

    private enum class TcpipOutcome { RESTORED, ABANDONED, AUTH_REJECTED, FAILED }

    /**
     * Asks the daemon on [port] for `tcpip:5555` and waits up to [pollTimeoutMs] for the classic
     * port to answer. Publishes Restored (and starts the helper) on success; the caller decides
     * what a failure means, since a failed first candidate is not yet a failed attempt. When the
     * request never went out (port silent, key rejected) there is nothing to wait for, so the
     * poll is skipped.
     */
    private suspend fun runTcpip(gen: Int, port: Int, pollTimeoutMs: Long): TcpipOutcome {
        val attempt = system.restartTcpipDetailed(port)
        // A tcpip:5555 adbd has already executed cannot be taken back, and we deliberately do not
        // compensate by closing the port: an open classic port is the normal state on every older
        // firmware, it is harmless, and closing it would kill the user's own ADB session.
        if (abandonedAfterEnable(gen)) return TcpipOutcome.ABANDONED
        val answer = when (attempt) {
            is TcpipAttempt.Sent -> attempt.answer
            TcpipAttempt.AuthRejected -> {
                Log.i(TAG, "tcpip not sent: key rejected on $port")
                return TcpipOutcome.AUTH_REJECTED
            }
            TcpipAttempt.Unreachable -> {
                Log.i(TAG, "tcpip not sent: $port unreachable")
                return TcpipOutcome.FAILED
            }
        }
        if (answer == null) {
            // On 2606+ firmwares adbd restarts into TCP mode before flushing the tcpip reply, so
            // the TLS socket sees EOF even though the restore is about to succeed. A null answer
            // is therefore not a verdict by itself — only the classic port below is.
            Log.i(TAG, "tcpip answer=null (EOF); polling classic port up to ${pollTimeoutMs / 1000}s")
        }

        // adbd restarts its listener asynchronously — the port is not up the moment tcpip answers.
        // Any outcome of the tcpip call above (the normal restart message, a null/EOF answer) is
        // handled identically: only the classic port coming alive is a success.
        val pollAttempts = (pollTimeoutMs / TCPIP_POLL_INTERVAL_MS).toInt()
        for (attempt in 1..pollAttempts) {
            system.sleep(TCPIP_POLL_INTERVAL_MS)
            if (abandonedAfterEnable(gen)) return TcpipOutcome.ABANDONED
            if (system.classicConnect()) {
                if (abandonedAfterEnable(gen)) return TcpipOutcome.ABANDONED
                markRestored(gen, "port 5555 back after $attempt check(s)")
                return TcpipOutcome.RESTORED
            }
        }
        Log.i(TAG, "port 5555 silent after tcpip on $port (answer=${answer?.take(120)})")
        return TcpipOutcome.FAILED
    }

    /** Brings the helper daemon up first, then publishes NotNeeded (keeping Restored if already set). */
    private suspend fun markClassicAlive(gen: Int) {
        try {
            ensureHelperRunning("on classic port")
        } finally {
            // Port 5555 is alive: record NotNeeded (keeping Restored if already set) even if
            // the caller's scope was cancelled mid-bootstrap, unless the toggle went off.
            when {
                abandoned(gen) -> Unit
                // Our own restore is what keeps the port alive: the later check must not hide it.
                _state.value is AdbRestoreState.Restored ->
                    Log.i(TAG, "classic port alive, keeping ${_state.value}")
                else -> transition(AdbRestoreState.NotNeeded, "classic port alive")
            }
        }
        if (abandoned(gen)) return
        ensureAccessibilityForDialog(gen)
    }

    /** Brings the helper daemon up first, then publishes the success state. */
    private suspend fun markRestored(gen: Int, reason: String) {
        try {
            ensureHelperRunning("after restore")
        } finally {
            // Port 5555 is already back: record Restored even if the caller's scope was
            // cancelled mid-bootstrap (e.g. TrackingService stop), unless the toggle went off.
            if (!abandoned(gen)) {
                transition(AdbRestoreState.Restored(system.nowMs()), reason)
            }
        }
        if (abandoned(gen)) return
        ensureAccessibilityForDialog(gen)
    }

    /** Brings the helper daemon up (or pings an existing current-version daemon), swallowing non-cancellation failures. */
    private suspend fun ensureHelperRunning(phase: String) {
        runCatching { system.ensureHelperRunning() }
            .onSuccess { Log.i(TAG, "helper $phase: $it") }
            .onFailure {
                // A cancellation here (toggle off while the helper bootstrap is in flight) must
                // keep unwinding into runAttempt's own catch, or a rerun requested right after
                // gets coalesced into this already-cancelled coroutine and silently dropped: it
                // sets rerunRequested, but nothing left to read it ever reaches that check again.
                if (it is CancellationException) throw it
                Log.w(TAG, "helper bootstrap $phase failed: ${it.message}")
            }
    }

    /**
     * Enables our accessibility service so the next boot's wireless-debugging dialog gets confirmed
     * by it (the framework binds a11y services at boot from the Secure setting, before ADB is back).
     * Skipped when the framework already has it bound: the daemon op removes and re-adds the entry,
     * re-binding the service. Tried at most once per process, so a firmware that refuses the enable
     * is not hammered by every settings trigger.
     */
    private suspend fun ensureAccessibilityForDialog(gen: Int) {
        if (system.isAccessibilityServiceBound()) return
        if (a11yEnableAttempted) {
            Log.i(TAG, "a11y for dialog auto-allow: skipped: already attempted this process")
            return
        }
        // The helper bootstrap before this suspended: a toggle switched off meanwhile must not
        // be followed by a system-wide change the user no longer asked for.
        if (abandoned(gen)) return
        a11yEnableAttempted = true
        runCatching { system.enableAccessibilityService() }
            .onSuccess { Log.i(TAG, "a11y for dialog auto-allow: enabled=$it") }
            .onFailure {
                // Same as the helper bootstrap above: a cancellation must keep unwinding.
                if (it is CancellationException) throw it
                Log.w(TAG, "a11y for dialog auto-allow: enabled=false (${it.message})")
            }
    }

    /**
     * True once the attempt that started at [gen] no longer speaks for the user: the toggle was
     * switched off (or off and on again) while it was suspended. The caller must return without
     * any further side effect and without touching the state — [setEnabled] already published
     * Disabled, and a later attempt owns whatever comes next.
     */
    private fun abandoned(gen: Int): Boolean {
        if (generation.get() == gen && prefs.isEnabled()) return false
        Log.i(TAG, "attempt abandoned reason=toggle changed mid-attempt")
        return true
    }

    /**
     * [abandoned] for the part of the attempt that runs after wireless debugging was switched on.
     * The toggle can go off in the window between the last check and the write itself, and then
     * the switch-off write lands first — so an abandoned attempt undoes its own enable-write
     * rather than leaving wireless debugging on under a switch the user turned off.
     */
    private fun abandonedAfterEnable(gen: Int): Boolean {
        if (!abandoned(gen)) return false
        if (system.hasWriteSecureSettings()) {
            system.writeAdbWifiEnabled(0)
            Log.i(TAG, "rolled adb_wifi_enabled back to 0 after abandonment")
        }
        return true
    }

    /**
     * Writes `adb_wifi_enabled=1` and verifies it stuck. The system silently reverts the write
     * within a few hundred ms while the "Allow wireless debugging on this network?" dialog is
     * unconfirmed — that revert is the only signal that the dialog is waiting.
     *
     * Every write raises one more dialog on top of the one already waiting, so writes on one
     * network are spaced by [WRITE_COOLDOWN_MS] for every trigger, retries included: a retry wave
     * only polls, since ALLOW sets `adb_wifi_enabled=1` itself and the next retry reads it. [force]
     * lifts the cooldown for the one trigger that is the user themselves acting right now (opening
     * Settings) — nobody is nagged by a dialog they asked for. Returns true when wireless debugging
     * is on.
     */
    private suspend fun enableWirelessDebugging(
        gen: Int,
        network: String,
        force: Boolean,
    ): Boolean {
        if (system.readAdbWifiEnabled() == 1) return true

        val now = system.nowMs()
        val currentBoot = system.bootCount()
        val sameNetwork = prefs.lastWriteNetwork() == network
        val withinCooldown = prefs.hasRecentWrite(now, currentBoot, WRITE_COOLDOWN_MS)
        if (!force && sameNetwork && withinCooldown) {
            if (!abandoned(gen) && !system.isAccessibilityServiceBound()) {
                ensureServiceBeforeDialog(gen)
            }
            Log.d(TAG, "cooldown network=$network")
            transitionIfCurrent(gen, AdbRestoreState.NeedsDialog, "write suppressed, cooldown for this network")
            return false
        }

        if (abandoned(gen)) return false
        ensureServiceBeforeDialog(gen)
        // Last check before the one side effect the user just asked us not to perform.
        if (abandoned(gen)) return false
        val prevNetwork = prefs.lastWriteNetwork()
        val prevAt = prefs.lastWriteAtMs()
        val prevBoot = prefs.lastWriteBootCount()
        prefs.recordWrite(network, now, currentBoot)
        if (!system.writeAdbWifiEnabled(1)) {
            prefs.restoreWrite(prevNetwork, prevAt, prevBoot)
            transitionIfCurrent(gen, AdbRestoreState.Failed("cannot enable wireless debugging"), "settings write refused")
            return false
        }
        system.sleep(SETTINGS_SETTLE_MS)
        if (abandonedAfterEnable(gen)) return false
        if (system.readAdbWifiEnabled() != 1) {
            writeWasReverted = true
            transition(AdbRestoreState.NeedsDialog, "setting reverted by system")
            return false
        }
        return true
    }

    /**
     * The write below raises the dialog, and only our accessibility service can press it: it has to
     * be bound before that. In-process first (needs no ADB), the daemon only when that fails and
     * only once per process, like [ensureAccessibilityForDialog]. Never fatal: the write goes on.
     */
    private suspend fun ensureServiceBeforeDialog(gen: Int) {
        if (system.isAccessibilityServiceBound()) return
        var enabled = system.enableAccessibilityServiceInProcess()
        Log.i(TAG, "a11y before dialog: in-process enabled=$enabled")
        if (!enabled && !a11yEnableAttempted) {
            if (abandoned(gen)) return
            a11yEnableAttempted = true
            enabled = runCatching { system.enableAccessibilityService() }
                .onFailure { if (it is CancellationException) throw it }
                .getOrDefault(false)
            Log.i(TAG, "a11y before dialog: daemon enabled=$enabled")
        }
        if (!enabled) return
        val bound = system.awaitAccessibilityServiceBound(A11Y_BIND_TIMEOUT_MS)
        Log.i(TAG, "a11y before dialog: bound=$bound")
    }

    private fun transition(next: AdbRestoreState, reason: String) {
        _state.value = next
        Log.i(TAG, "$next reason=$reason")
        // The journal outlives logcat's ring, and the dump prints it.
        Trace.event(TraceArea.APP, "adb-restore", "state" to next.javaClass.simpleName,
            "reason" to reason, "cause" to (next as? AdbRestoreState.Failed)?.reason)
    }

    /** [transition], unless the attempt at [gen] has been abandoned meanwhile. */
    private fun transitionIfCurrent(gen: Int, next: AdbRestoreState, reason: String) {
        if (abandoned(gen)) return
        transition(next, reason)
    }

    companion object {
        private const val TAG = "AdbRestore"

        /** Fallback trigger label — production call sites all pass their own. */
        const val TRIGGER_UNKNOWN = "unknown"

        /** Android 11: the first release with wireless debugging (`adb_wifi_enabled`, adb-tls mDNS). */
        const val MIN_SDK = 30

        fun isSupportedOn(sdkInt: Int): Boolean = sdkInt >= MIN_SDK

        /** How long the system takes to revert an unconfirmed enable, with margin. */
        const val SETTINGS_SETTLE_MS = 1_500L
        const val DISCOVERY_TIMEOUT_MS = 45_000L
        const val WRITE_COOLDOWN_MS = 10 * 60 * 1000L
        const val TCPIP_POLL_TIMEOUT_MS = 15_000L
        const val TCPIP_POLL_INTERVAL_MS = 1_000L

        /** Classic-first: port checks after `adb_enabled`/property writes, [TCPIP_POLL_INTERVAL_MS] apart. */
        const val CLASSIC_FIRST_POLLS = 3

        /** BYD properties that ask the firmware for ADB over the network, with the wanted values. */
        val BYD_ADB_PROPS = listOf(
            "persist.sys.adb.wiress.enable" to "true",
            "sys.connect.adb.wiress" to "1",
        )

        /** How long the framework gets to bind our accessibility service after an enable. */
        const val A11Y_BIND_TIMEOUT_MS = 6_000L

        /** Retry cadence after a NeedsDialog verdict; the last value repeats. */
        val RETRY_DELAYS_MS = listOf(2_000L, 5_000L, 10_000L, 15_000L)

        /** A wave gives the user five minutes to confirm the dialog, then stops until a new trigger. */
        const val RETRY_BUDGET_MS = 5 * 60 * 1000L
    }
}
