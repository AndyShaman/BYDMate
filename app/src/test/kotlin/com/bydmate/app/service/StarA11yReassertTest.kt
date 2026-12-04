package com.bydmate.app.service

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #440: after a reboot on a car whose ADB dies, the helper daemon is down until the ADB restore's
 * dialog is confirmed, and the a11y service that confirms it was only ever re-asserted through
 * that daemon (field log: reasserts=[false,false,false,true], the driver pressed Allow by hand).
 */
class StarA11yReassertTest {

    @Test
    fun `daemon down on Android 12 - the app lists the service itself`() = runTest {
        var inProcessCalls = 0
        val ok = reassertStarA11y(sdkInt = 32, daemon = { false }, inProcess = { inProcessCalls++; true })
        assertTrue(ok)
        assertEquals(1, inProcessCalls)
    }

    @Test
    fun `daemon throws on Android 12 - the app still lists the service itself`() = runTest {
        var inProcessCalls = 0
        val ok = reassertStarA11y(
            sdkInt = 32,
            daemon = { throw IllegalStateException("bootstrap refused") },
            inProcess = { inProcessCalls++; true },
        )
        assertTrue(ok)
        assertEquals(1, inProcessCalls)
    }

    @Test
    fun `daemon healthy - the in-process write is never made`() = runTest {
        var inProcessCalls = 0
        val ok = reassertStarA11y(sdkInt = 32, daemon = { true }, inProcess = { inProcessCalls++; true })
        assertTrue(ok)
        assertEquals(0, inProcessCalls)
    }

    @Test
    fun `Android 10 keeps the daemon-only path its stuck-binding recovery relies on`() = runTest {
        var inProcessCalls = 0
        val ok = reassertStarA11y(sdkInt = 29, daemon = { false }, inProcess = { inProcessCalls++; true })
        assertFalse(ok)
        assertEquals(0, inProcessCalls)
    }
}
