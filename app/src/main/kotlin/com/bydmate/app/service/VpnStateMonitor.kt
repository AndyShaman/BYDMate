package com.bydmate.app.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.diagnostics.DiagnosticEmitters
import com.bydmate.app.diagnostics.DiagnosticUploadScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Observes whether any VPN network (Tailscale) is up. Each transition is a remote diagnostic, and
 * every "up" restarts backed-off diagnostic uploads: WorkManager's CONNECTED constraint is already
 * met by mobile data, so only a VPN-specific signal can wake uploads that backed off while the
 * receiver was unreachable. Observation only: it never starts or stops the VPN.
 */
@Singleton
class VpnStateMonitor internal constructor(
    private val context: Context,
    // Test seams: the monotonic clock, the diagnostic emitter, the "VPN is up" action and the registration.
    private val clock: () -> Long,
    private val emitter: (up: Boolean, initial: Boolean, previousStateMs: Long) -> Unit,
    private val onUp: () -> Unit,
    private val register: (ConnectivityManager, NetworkRequest, ConnectivityManager.NetworkCallback) -> Unit,
) {
    @Inject constructor(@ApplicationContext context: Context, scheduler: DiagnosticUploadScheduler) : this(
        context,
        clock = SystemClock::elapsedRealtime,
        emitter = DiagnosticEmitters::vpnState,
        onUp = { scheduler.recover() },
        register = { cm, request, callback -> cm.registerNetworkCallback(request, callback) },
    )

    private val cm: ConnectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    // Guards the registration and its state. Callbacks, start and stop decide under it, so a late
    // callback of a stopped registration cannot change a newer one.
    private val lock = Any()
    private var registration: Registration? = null

    /** The callback of one [start], with the VPN networks it knows to be live. */
    private inner class Registration {
        val liveHandles = mutableSetOf<Long>()
        var lastTransitionAt = 0L

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onAvailable(this@Registration, network.networkHandle)

            override fun onLost(network: Network) = onLost(this@Registration, network.networkHandle)
        }
    }

    private fun onAvailable(owner: Registration, handle: Long) {
        val becameUp = synchronized(lock) {
            if (registration !== owner) return
            // A handle already known (seeded at start and replayed by Android, or repeated) changes nothing.
            val wasDown = owner.liveHandles.isEmpty()
            if (!owner.liveHandles.add(handle) || !wasDown) return
            transitionLocked(owner, up = true, initial = false)
            true
        }
        if (becameUp) signalUp()
    }

    private fun onLost(owner: Registration, handle: Long) {
        synchronized(lock) {
            if (registration !== owner || !owner.liveHandles.remove(handle) || owner.liveHandles.isNotEmpty()) return
            transitionLocked(owner, up = false, initial = false)
        }
    }

    private fun transitionLocked(owner: Registration, up: Boolean, initial: Boolean) {
        val at = clock()
        val previous = if (initial) 0L else (at - owner.lastTransitionAt).coerceAtLeast(0L)
        owner.lastTransitionAt = at
        Log.i(TAG, "vpn ${if (up) "up" else "down"} (${if (initial) "initial" else "changed"}, networks=${owner.liveHandles.size})")
        runCatching { emitter(up, initial, previous) }.onFailure { Log.w(TAG, "diagnostic failed: ${it.message}") }
    }

    // Called without the lock: it reaches WorkManager.
    private fun signalUp() {
        runCatching { onUp() }.onFailure { Log.w(TAG, "onUp failed: ${it.message}") }
    }

    fun start() {
        val initialUp = synchronized(lock) {
            if (registration != null) return
            // A fresh callback per start: the stopped one's late events are told apart by identity.
            val next = Registration()
            runCatching {
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                // Seed before registering: Android replays onAvailable for these networks asynchronously,
                // and a replayed handle already in the set must not look like a new transition.
                // Use the default network of this app, not every network on the device: the callback is
                // app-scoped, so a VPN that excludes BYDMate (per-app split tunnelling) would be seeded
                // as up and never get onLost.
                cm.activeNetwork
                    ?.takeIf { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
                    ?.let { next.liveHandles += it.networkHandle }
                transitionLocked(next, up = next.liveHandles.isNotEmpty(), initial = true)
                registration = next
                register(cm, request, next.callback)
                Log.i(TAG, "started")
                next.liveHandles.isNotEmpty()
            }.getOrElse {
                registration = null
                Log.w(TAG, "start failed: ${it.message}")
                false
            }
        }
        if (initialUp) signalUp()
    }

    fun stop() {
        synchronized(lock) {
            val current = registration ?: return
            registration = null
            runCatching { cm.unregisterNetworkCallback(current.callback) }
            current.liveHandles.clear()
        }
        Log.i(TAG, "stopped")
    }

    private companion object {
        const val TAG = "VpnStateMonitor"
    }
}
