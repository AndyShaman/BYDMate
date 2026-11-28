package com.bydmate.app.keypage

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.Inet4Address
import java.net.NetworkInterface
import javax.inject.Inject
import javax.inject.Singleton

/** Provides the car's current LAN IPv4 address reachable from a phone on the same Wi-Fi or hotspot. */
fun interface CarLanAddressSource {
    fun current(): String?
}

@Singleton
class AndroidCarLanAddressSource @Inject constructor(
    @ApplicationContext private val context: Context,
) : CarLanAddressSource {

    // Any ConnectivityManager / NetworkInterface failure must degrade to null so manual key entry stays available.
    @Suppress("TooGenericExceptionCaught")
    override fun current(): String? = try {
        CarLanAddress.pick(wifiClientIpv4(), listInterfaces())
    } catch (e: Exception) {
        Log.w(TAG, "Failed to read LAN address: ${e.message}", e)
        null
    }

    private fun wifiClientIpv4(): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val candidates = buildList {
            cm.activeNetwork?.let { add(it) }
            @Suppress("DEPRECATION")
            cm.allNetworks.forEach { if (it !in this) add(it) }
        }
        return candidates.firstNotNullOfOrNull { network -> wifiIpv4For(cm, network) }
    }

    private fun wifiIpv4For(cm: ConnectivityManager, network: android.net.Network): String? {
        val caps = cm.getNetworkCapabilities(network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val lp = cm.getLinkProperties(network) ?: return null
        return lp.linkAddresses
            .mapNotNull { it.address as? Inet4Address }
            .firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
            ?.takeIf { it.isNotBlank() }
    }

    private fun listInterfaces(): List<NetIf> {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        return interfaces.toList().map { it.toNetIf() }
    }

    private fun NetworkInterface.toNetIf(): NetIf {
        val ipv4 = inetAddresses.toList()
            .filterIsInstance<Inet4Address>()
            .filterNot { it.isLoopbackAddress }
            .mapNotNull { it.hostAddress }
        return NetIf(
            name = name.orEmpty(),
            up = isUp,
            loopback = isLoopback,
            ipv4 = ipv4,
        )
    }

    companion object {
        private const val TAG = "CarLanAddressSource"
    }
}
