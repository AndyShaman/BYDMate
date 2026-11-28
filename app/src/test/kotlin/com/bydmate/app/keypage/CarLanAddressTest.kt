package com.bydmate.app.keypage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarLanAddressTest {

    @Test
    fun `prefers wifiClientIpv4 over interface list`() {
        val interfaces = listOf(
            NetIf(name = "rmnet_data1", up = true, loopback = false, ipv4 = listOf("10.1.2.3")),
        )
        assertEquals("192.168.43.17", CarLanAddress.pick("192.168.43.17", interfaces))
    }

    @Test
    fun `falls back to hotspot interface when wifiClientIpv4 is null`() {
        val withSoftAp = listOf(
            NetIf(name = "rmnet_data0", up = true, loopback = false, ipv4 = listOf("10.20.30.40")),
            NetIf(name = "softap0", up = true, loopback = false, ipv4 = listOf("192.168.43.1")),
        )
        assertEquals("192.168.43.1", CarLanAddress.pick(null, withSoftAp))

        for ((ifName, ip) in listOf(
            "wlan1" to "192.168.43.2",
            "ap0" to "192.168.43.3",
            "swlan0" to "192.168.43.4",
        )) {
            val interfaces = listOf(
                NetIf(name = "rmnet_data0", up = true, loopback = false, ipv4 = listOf("10.20.30.40")),
                NetIf(name = ifName, up = true, loopback = false, ipv4 = listOf(ip)),
            )
            assertEquals("Expected $ifName address $ip", ip, CarLanAddress.pick(null, interfaces))
        }
    }

    @Test
    fun `returns null when only cellular, tunnel, usb, p2p, ethernet, or dummy interfaces exist`() {
        val disallowed = listOf(
            NetIf(name = "rmnet_data1", up = true, loopback = false, ipv4 = listOf("10.1.2.3")),
            NetIf(name = "tun0", up = true, loopback = false, ipv4 = listOf("10.8.0.2")),
            NetIf(name = "rndis0", up = true, loopback = false, ipv4 = listOf("192.168.42.129")),
            NetIf(name = "eth0", up = true, loopback = false, ipv4 = listOf("172.16.0.2")),
            NetIf(name = "p2p-wlan0-0", up = true, loopback = false, ipv4 = listOf("192.168.49.1")),
            NetIf(name = "ccmni0", up = true, loopback = false, ipv4 = listOf("10.0.0.2")),
            NetIf(name = "wg0", up = true, loopback = false, ipv4 = listOf("10.66.66.2")),
            NetIf(name = "ppp0", up = true, loopback = false, ipv4 = listOf("10.64.64.64")),
            NetIf(name = "usb0", up = true, loopback = false, ipv4 = listOf("192.168.42.2")),
            NetIf(name = "ncm0", up = true, loopback = false, ipv4 = listOf("192.168.42.3")),
            NetIf(name = "dummy0", up = true, loopback = false, ipv4 = listOf("192.168.100.1")),
            NetIf(name = "v4-rmnet_data0", up = true, loopback = false, ipv4 = listOf("10.10.10.2")),
        )
        assertNull(CarLanAddress.pick(null, disallowed))
    }

    @Test
    fun `ignores down, loopback, or addressless wlan0 interface`() {
        assertNull(
            CarLanAddress.pick(
                null,
                listOf(NetIf(name = "wlan0", up = false, loopback = false, ipv4 = listOf("192.168.43.17"))),
            ),
        )
        assertNull(
            CarLanAddress.pick(
                null,
                listOf(NetIf(name = "wlan0", up = true, loopback = true, ipv4 = listOf("192.168.43.17"))),
            ),
        )
        assertNull(
            CarLanAddress.pick(
                null,
                listOf(NetIf(name = "wlan0", up = true, loopback = false, ipv4 = emptyList())),
            ),
        )
    }
}
