package com.bydmate.app.keypage

/** Snapshot of one network interface used by [CarLanAddress.pick]. */
data class NetIf(
    val name: String,
    val up: Boolean,
    val loopback: Boolean,
    val ipv4: List<String>,
)

/**
 * Picks the car's LAN IPv4 address reachable from a phone on the same Wi-Fi or the car's hotspot.
 * Uses a strict allow-list with no generic fallback so cellular, VPN, USB, or P2P interfaces are never advertised.
 */
object CarLanAddress {

    private val HOTSPOT_PREFIXES = listOf("wlan", "ap", "swlan", "softap")

    /**
     * Prefers [wifiClientIpv4] when non-blank; otherwise picks the first IPv4 on an up,
     * non-loopback interface matching [HOTSPOT_PREFIXES]; returns null when neither exists.
     */
    fun pick(wifiClientIpv4: String?, interfaces: List<NetIf>): String? {
        val wifi = wifiClientIpv4?.trim()?.takeIf { it.isNotEmpty() }
        if (wifi != null) return wifi
        return interfaces
            .asSequence()
            .filter { it.up && !it.loopback && isHotspotInterface(it.name) }
            .flatMap { it.ipv4.asSequence() }
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
    }

    private fun isHotspotInterface(name: String): Boolean =
        HOTSPOT_PREFIXES.any { name.startsWith(it) }
}
