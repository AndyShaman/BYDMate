package com.bydmate.app.data.automation

import android.content.Context
import android.net.Network
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NetworkAvailableMonitorOnlineTest {

    private fun newMonitor(): NetworkAvailableMonitor {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return NetworkAvailableMonitor(ctx).apply {
            retryDelaysMs = listOf(10L, 10L)
        }
    }

    private fun fakeNetwork(handle: Long): Network = mockk {
        every { networkHandle } returns handle
    }

    private suspend fun awaitTrue(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!predicate()) {
                delay(5L)
            }
        }
    }

    @Test
    fun `starts offline`() {
        val monitor = newMonitor()
        assertFalse(monitor.isOnline)
        assertFalse(monitor.isOnlineFlow.value)
    }

    @Test
    fun `becomes online only after probeRunner returns true for validated network`() = runBlocking {
        val monitor = newMonitor()
        val net = fakeNetwork(1L)
        val probeStarted = CompletableDeferred<Unit>()
        val probeResult = CompletableDeferred<Boolean>()
        monitor.probeRunner = {
            probeStarted.complete(Unit)
            probeResult.await()
        }

        monitor.onCapabilitiesChangedForTest(net, hasInternet = true, validated = true)
        withTimeout(2_000L) { probeStarted.await() }

        assertFalse(monitor.isOnline)
        assertFalse(monitor.isOnlineFlow.value)

        probeResult.complete(true)
        awaitTrue { monitor.isOnline && monitor.isOnlineFlow.value }
        assertTrue(monitor.isOnline)
        assertTrue(monitor.isOnlineFlow.value)
    }

    @Test
    fun `stays offline when probeRunner returns false even when validated`() = runBlocking {
        val monitor = newMonitor()
        val net = fakeNetwork(1L)
        val attempts = AtomicInteger(0)
        monitor.probeRunner = {
            attempts.incrementAndGet()
            false
        }

        monitor.onCapabilitiesChangedForTest(net, hasInternet = true, validated = true)
        awaitTrue { attempts.get() >= 3 }
        delay(50L)

        assertFalse(monitor.isOnline)
        assertFalse(monitor.isOnlineFlow.value)
    }

    @Test
    fun `resets to offline immediately on onLostForTest`() = runBlocking {
        val monitor = newMonitor()
        val net = fakeNetwork(1L)
        monitor.probeRunner = { true }

        monitor.onCapabilitiesChangedForTest(net, hasInternet = true, validated = true)
        awaitTrue { monitor.isOnline }

        monitor.onLostForTest(net)
        assertFalse(monitor.isOnline)
        assertFalse(monitor.isOnlineFlow.value)
    }

    @Test
    fun `resets to offline immediately on loss of validated or hasInternet`() = runBlocking {
        val monitor = newMonitor()
        val net = fakeNetwork(1L)
        monitor.probeRunner = { true }

        monitor.onCapabilitiesChangedForTest(net, hasInternet = true, validated = true)
        awaitTrue { monitor.isOnline }

        monitor.onCapabilitiesChangedForTest(net, hasInternet = true, validated = false)
        assertFalse(monitor.isOnline)
        assertFalse(monitor.isOnlineFlow.value)

        monitor.onCapabilitiesChangedForTest(net, hasInternet = true, validated = true)
        awaitTrue { monitor.isOnline }

        monitor.onCapabilitiesChangedForTest(net, hasInternet = false, validated = true)
        assertFalse(monitor.isOnline)
        assertFalse(monitor.isOnlineFlow.value)
    }

    @Test
    fun `resets to offline on switch to new candidate network until new probe succeeds`() = runBlocking {
        val monitor = newMonitor()
        val net1 = fakeNetwork(1L)
        val net2 = fakeNetwork(2L)
        val secondProbeStarted = CompletableDeferred<Unit>()
        val secondProbeResult = CompletableDeferred<Boolean>()
        monitor.probeRunner = { candidate ->
            if (candidate.networkHandle == 1L) {
                true
            } else {
                secondProbeStarted.complete(Unit)
                secondProbeResult.await()
            }
        }

        monitor.onCapabilitiesChangedForTest(net1, hasInternet = true, validated = true)
        awaitTrue { monitor.isOnline }

        monitor.onCapabilitiesChangedForTest(net2, hasInternet = true, validated = true)
        assertFalse(monitor.isOnline)
        assertFalse(monitor.isOnlineFlow.value)

        withTimeout(2_000L) { secondProbeStarted.await() }
        assertFalse(monitor.isOnline)

        secondProbeResult.complete(true)
        awaitTrue { monitor.isOnline && monitor.isOnlineFlow.value }
        assertTrue(monitor.isOnline)
    }

    @Test
    fun `retries failed probe according to retryDelaysMs and goes online once retry succeeds`() = runBlocking {
        val monitor = newMonitor()
        val net = fakeNetwork(1L)
        val attempts = AtomicInteger(0)
        monitor.probeRunner = {
            attempts.incrementAndGet() >= 2
        }

        monitor.onCapabilitiesChangedForTest(net, hasInternet = true, validated = true)
        awaitTrue { monitor.isOnline && monitor.isOnlineFlow.value }

        assertEquals(2, attempts.get())
    }

    @Test
    fun `cancels pending retries on onLostForTest`() = runBlocking {
        val monitor = newMonitor().apply {
            retryDelaysMs = listOf(80L, 80L, 80L)
        }
        val net = fakeNetwork(1L)
        val attempts = AtomicInteger(0)
        monitor.probeRunner = {
            attempts.incrementAndGet()
            false
        }

        monitor.onCapabilitiesChangedForTest(net, hasInternet = true, validated = true)
        awaitTrue { attempts.get() == 1 }

        monitor.onLostForTest(net)
        delay(220L)

        assertEquals(1, attempts.get())
        assertFalse(monitor.isOnline)
        assertFalse(monitor.isOnlineFlow.value)
    }
}
