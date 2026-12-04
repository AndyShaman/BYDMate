package com.bydmate.app.data.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wiper service position: dev 1023 carve-out for the command fid, values 1 and 2 only. */
class WriteAllowlistWiperTest {
    @Test fun `wiper service command fid is carved out, its state and support fids stay banned`() {
        assertFalse(WriteAllowlist.isBanned(WriteAllowlist.WIPER_DEV, WriteAllowlist.WIPER_SERVICE_SET_FID))
        assertEquals(1330642972, WriteAllowlist.WIPER_SERVICE_SET_FID)
        assertEquals(1196425244, WriteAllowlist.WIPER_SERVICE_STATE_FID)
        assertEquals(-951058404, WriteAllowlist.WIPER_SERVICE_HAS_FID)
        for (fid in listOf(WriteAllowlist.WIPER_SERVICE_STATE_FID, WriteAllowlist.WIPER_SERVICE_HAS_FID, 1330642974)) {
            assertTrue("fid=$fid", WriteAllowlist.isBanned(1023, fid))
        }
    }

    @Test fun `wiper service entries are dev 1023 unvalidated 1 up and 2 park`() {
        val al = WriteAllowlist.loadProduction { "{}" }
        for ((name, value) in listOf("wiper_service_up" to 1, "wiper_service_park" to 2)) {
            val e = al.find(name) ?: error("missing $name")
            assertEquals(1023, e.dev)
            assertEquals(1330642972, e.writeFid)
            assertEquals(value, e.valueMin); assertEquals(value, e.valueMax)
            assertFalse("$name must be unvalidated", e.validated)
        }
    }

    @Test fun `no other wiper service value opens up, whatever the source`() {
        val fixture = """
            {
              "wiper_any": { "featureId": 1330642972, "deviceType": 1023 },
              "wiper_zero": { "featureId": 1330642972, "deviceType": 1023, "value": 0 },
              "wiper_three": { "featureId": 1330642972, "deviceType": 1023, "value": 3 },
              "wiper_range": { "featureId": 1330642972, "deviceType": 1023, "valueMin": 1, "valueMax": 2 }
            }
        """.trimIndent()
        val al = WriteAllowlist.loadProduction { fixture }
        for (name in listOf("wiper_any", "wiper_zero", "wiper_three", "wiper_range")) assertNull(name, al.find(name))
        val values = al.allEntries().filter { it.dev == 1023 && it.writeFid == 1330642972 }.map { it.valueMin }.toSet()
        assertEquals(setOf(1, 2), values)
    }

}
