package com.bydmate.app.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterActivationTest {

    private val found = "Service AutoContainerNative: found"
    private val notFound = "Service AutoContainerNative: not found"

    @Test fun `DiLink 3 one-for-two firmware is supported`() {
        // The reporter's Han EV 2023: sdk 29, fission_single_os=0, AutoContainerNative registered.
        assertTrue(ClusterActivation.supported(29, "0", found))
        assertTrue(ClusterActivation.supported(29, null, found))
        assertTrue(ClusterActivation.supported(29, " 0\n", found))
    }

    @Test fun `single-OS fission firmware is not supported`() {
        assertFalse(ClusterActivation.supported(29, "1", found))
        assertFalse(ClusterActivation.supported(29, "1\n", found))
    }

    @Test fun `firmware without the native container service is not supported`() {
        assertFalse(ClusterActivation.supported(29, "0", notFound))
        assertFalse(ClusterActivation.supported(29, "0", ""))
    }

    @Test fun `non-Android-10 head units are not supported`() {
        assertFalse(ClusterActivation.supported(31, "0", found))
        assertFalse(ClusterActivation.supported(33, "0", found))
        assertFalse(ClusterActivation.supported(28, "0", found))
    }

    @Test fun `activation sends 16, waits the gap, then 35`() {
        val events = mutableListOf<String>()
        val outcome = ClusterActivation.activate(
            send = { cmd -> events += "send $cmd"; true },
            sleep = { ms -> events += "sleep $ms" },
        )
        assertEquals(
            listOf("send 16", "sleep ${HelperBinderProtocol.CLUSTER_ACTIVATION_GAP_MS}", "send 35"),
            events,
        )
        assertEquals(HelperBinderProtocol.CLUSTER_ACTIVATION_SENT, outcome)
    }

    @Test fun `a rejected first command still sends 35 but reports FAILED`() {
        val sent = mutableListOf<Int>()
        val outcome = ClusterActivation.activate(
            send = { cmd -> sent += cmd; cmd != 16 },
            sleep = { },
        )
        assertEquals(listOf(16, 35), sent)
        assertEquals(HelperBinderProtocol.CLUSTER_ACTIVATION_FAILED, outcome)
    }

    @Test fun `a rejected second command reports FAILED`() {
        val outcome = ClusterActivation.activate(send = { cmd -> cmd != 35 }, sleep = { })
        assertEquals(HelperBinderProtocol.CLUSTER_ACTIVATION_FAILED, outcome)
    }

    @Test fun `outcome codes never use 0`() {
        // 0 is what a relaxed test double answers; it must never read as "commands were sent".
        val codes = listOf(
            HelperBinderProtocol.CLUSTER_ACTIVATION_SENT,
            HelperBinderProtocol.CLUSTER_ACTIVATION_UNSUPPORTED,
            HelperBinderProtocol.CLUSTER_ACTIVATION_FAILED,
        )
        assertFalse(0 in codes)
        assertEquals(codes.size, codes.toSet().size)
    }
}
