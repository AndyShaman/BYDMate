package com.bydmate.app.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class VpnStateMonitorTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    // Robolectric's getActiveNetwork() looks the network up by the active NetworkInfo's *type*, but
    // addNetwork() stores it by netId. So a network that is made active needs netId == its type.
    @Suppress("DEPRECATION")
    private val tun1: Network = ShadowNetwork.newInstance(ConnectivityManager.TYPE_VPN)
    private val tun2: Network = ShadowNetwork.newInstance(202)

    private class Rig(context: Context, connectivity: ConnectivityManager) {
        var now = 0L
        val emitted = mutableListOf<Triple<Boolean, Boolean, Long>>()
        var onUpCalls = 0
        var registeredRequest: NetworkRequest? = null
        var registerThrows = false
        val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
        val monitor = VpnStateMonitor(
            context,
            clock = { now },
            emitter = { up, initial, previous -> emitted += Triple(up, initial, previous) },
            onUp = { onUpCalls++ },
            register = { cm, request, callback ->
                if (registerThrows) error("no connectivity service")
                registeredRequest = request
                callbacks += callback
                cm.registerNetworkCallback(request, callback)
            },
        )
        val callback: ConnectivityManager.NetworkCallback get() = callbacks.last()
    }

    private fun rig() = Rig(context, connectivity)

    private fun vpnCaps(): NetworkCapabilities = ShadowNetworkCapabilities.newInstance().also {
        shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
    }

    /**
     * A VPN network that already exists when the monitor starts. By default it is also the default
     * network of this app (what `activeNetwork` returns); pass `active = false` for a VPN the app
     * is excluded from, e.g. by per-app split tunnelling.
     */
    @Suppress("DEPRECATION")
    private fun seedVpn(network: Network, active: Boolean = true) {
        val info = ShadowNetworkInfo.newInstance(null, ConnectivityManager.TYPE_VPN, 0, true, true)
        shadowOf(connectivity).addNetwork(network, info)
        shadowOf(connectivity).setNetworkCapabilities(network, vpnCaps())
        if (active) shadowOf(connectivity).setActiveNetworkInfo(info)
    }

    /** A non-VPN network that is the default network of this app. */
    @Suppress("DEPRECATION")
    private fun seedActiveWifi(network: Network) {
        val info = ShadowNetworkInfo.newInstance(null, ConnectivityManager.TYPE_WIFI, 0, true, true)
        shadowOf(connectivity).addNetwork(network, info)
        shadowOf(connectivity).setNetworkCapabilities(
            network,
            ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI) },
        )
        shadowOf(connectivity).setActiveNetworkInfo(info)
    }

    @Test fun `an initial state without a VPN emits down and does not trigger onUp`() {
        val rig = rig()

        rig.monitor.start()

        assertEquals(listOf(Triple(false, true, 0L)), rig.emitted)
        assertEquals(0, rig.onUpCalls)
    }

    @Test fun `an initial state with a VPN emits up and triggers onUp`() {
        seedVpn(tun1)
        val rig = rig()

        rig.monitor.start()

        assertEquals(listOf(Triple(true, true, 0L)), rig.emitted)
        assertEquals(1, rig.onUpCalls)
    }

    @Test fun `a VPN the app is excluded from is not seeded when the active network is wifi`() {
        seedVpn(tun1, active = false)
        seedActiveWifi(ShadowNetwork.newInstance(ConnectivityManager.TYPE_WIFI))
        val rig = rig()

        rig.monitor.start()

        assertEquals(listOf(Triple(false, true, 0L)), rig.emitted)
        assertEquals(0, rig.onUpCalls)
    }

    @Test fun `a VPN is not seeded when there is no active network`() {
        seedVpn(tun1, active = false)
        val rig = rig()

        rig.monitor.start()

        assertEquals(listOf(Triple(false, true, 0L)), rig.emitted)
        assertEquals(0, rig.onUpCalls)
    }

    @Test fun `down then up after seven seconds emits the duration and triggers onUp once`() {
        val rig = rig()
        rig.now = 1_000L
        rig.monitor.start()
        rig.emitted.clear()

        rig.now = 8_000L
        rig.callback.onAvailable(tun1)

        assertEquals(listOf(Triple(true, false, 7_000L)), rig.emitted)
        assertEquals(1, rig.onUpCalls)
    }

    @Test fun `a second VPN network while up emits nothing`() {
        val rig = rig()
        rig.monitor.start()
        rig.callback.onAvailable(tun1)
        rig.emitted.clear()
        val upCalls = rig.onUpCalls

        rig.now = 500L
        rig.callback.onAvailable(tun2)

        assertTrue(rig.emitted.isEmpty())
        assertEquals(upCalls, rig.onUpCalls)
    }

    @Test fun `losing one of two VPN networks keeps the state up and losing the last emits down`() {
        val rig = rig()
        rig.monitor.start()
        rig.now = 1_000L
        rig.callback.onAvailable(tun1)
        rig.callback.onAvailable(tun2)
        rig.emitted.clear()

        rig.now = 3_000L
        rig.callback.onLost(tun1)
        assertTrue(rig.emitted.isEmpty())

        rig.now = 4_500L
        rig.callback.onLost(tun2)
        assertEquals(listOf(Triple(false, false, 3_500L)), rig.emitted) // up since 1_000
    }

    @Test fun `a replayed onAvailable for a seeded handle emits nothing and does not call onUp again`() {
        seedVpn(tun1)
        val rig = rig()
        rig.monitor.start()
        rig.emitted.clear()

        rig.now = 50L
        rig.callback.onAvailable(tun1)

        assertTrue(rig.emitted.isEmpty())
        assertEquals(1, rig.onUpCalls)
    }

    @Test fun `a repeated callback for an existing handle or an unknown loss emits nothing`() {
        val rig = rig()
        rig.monitor.start()
        rig.callback.onAvailable(tun1)
        rig.emitted.clear()

        rig.callback.onAvailable(tun1)
        rig.callback.onLost(tun2)

        assertTrue(rig.emitted.isEmpty())
        assertEquals(1, rig.onUpCalls)
    }

    @Test fun `the registered request asks for VPN networks and drops the not-VPN capability`() {
        val rig = rig()

        rig.monitor.start()

        val request = rig.registeredRequest
        assertNotNull(request)
        request!!
        assertTrue(request.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        assertFalse(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
    }

    @Test fun `callbacks after stop emit nothing`() {
        val rig = rig()
        rig.monitor.start()
        val stale = rig.callback
        rig.monitor.stop()
        rig.emitted.clear()

        stale.onAvailable(tun1)
        stale.onLost(tun1)

        assertTrue(rig.emitted.isEmpty())
        assertEquals(0, rig.onUpCalls)
    }

    @Test fun `a callback of a stopped registration changes nothing after a restart`() {
        val rig = rig()
        rig.monitor.start()
        val stale = rig.callback
        rig.monitor.stop()
        rig.monitor.start()
        rig.emitted.clear()

        stale.onAvailable(tun1)

        assertTrue(rig.emitted.isEmpty())
        assertEquals(0, rig.onUpCalls)
    }

    @Test fun `start and stop never throw when registering fails`() {
        val rig = rig()
        rig.registerThrows = true

        rig.monitor.start()
        rig.monitor.stop()

        assertTrue(rig.callbacks.isEmpty())
    }

    @Test fun `a failing emitter or onUp does not break the monitor`() {
        val calls = mutableListOf<String>()
        val monitor = VpnStateMonitor(
            context,
            clock = { 0L },
            emitter = { _, _, _ -> calls += "emit"; error("sink down") },
            onUp = { calls += "up"; error("work manager down") },
            register = { cm, request, callback -> cm.registerNetworkCallback(request, callback) },
        )

        monitor.start()
        shadowOf(connectivity).networkCallbacks.single().onAvailable(tun1)

        assertEquals(listOf("emit", "emit", "up"), calls)
    }
}
