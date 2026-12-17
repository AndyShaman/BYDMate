package com.bydmate.app.data.autoservice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyPairGenerator
import javax.net.ssl.SSLException

/**
 * Failing unit tests (RED) for issue #568:
 * - preventing ADB 7-day key expiry (`adb_allowed_connection_time = 0L`),
 * - immediate [AdbRestoreState.AuthRejected] handling on TLS auth rejection,
 * - skipping 15 s classic-port polling when a TLS port is unreachable or rejects auth,
 * - verdict mapping and protocol-level `SSLV3_ALERT_CERTIFICATE_UNKNOWN` reproduction.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AdbRestoreKeyExpiryTest {

    private class FakePrefs(private var enabled: Boolean = true) : AdbRestorePreferences {
        var network: String? = null
        var writeAt: Long = 0L

        override fun isEnabled(): Boolean = enabled
        override fun setEnabled(enabled: Boolean) { this.enabled = enabled }
        override fun lastWriteNetwork(): String? = network
        override fun lastWriteAtMs(): Long = writeAt
        override fun recordWrite(network: String?, atMs: Long) {
            this.network = network
            this.writeAt = atMs
        }
    }

    private class FakeSystem : AdbRestoreSystem {
        var permission = true
        var selfGrantCalls = 0
        var selfGrantResult = true
        var wifi: String? = "aa:bb:cc:dd:ee:ff"
        var adbWifiEnabled = 0
        var settingSticks = true
        var settingsWrites = mutableListOf<Int>()
        var allowedConnectionTime: Long = 0L
        val allowedTimeWrites = mutableListOf<Long>()
        val callOrder = mutableListOf<String>()
        var propPort: Int? = null
        var tlsPort: Int? = 39943
        var discoverCalls = 0
        var tcpipResult: suspend (Int) -> TcpipAttempt = { TcpipAttempt.Sent("restarting in TCP mode port: 5555") }
        var tcpipCalls = 0
        val tcpipPorts = mutableListOf<Int>()
        var classicResults = mutableListOf(false, true)
        var classicCalls = 0
        var helperStarts = 0
        var a11yBound = true
        var now = 1_000_000L
        var sdk = 30
        val sleeps = mutableListOf<Long>()

        override fun hasWriteSecureSettings(): Boolean = permission

        override suspend fun selfGrantWriteSecureSettings(): Boolean {
            callOrder += "selfGrant"
            selfGrantCalls++
            if (selfGrantResult) permission = true
            return selfGrantResult
        }

        override fun wifiNetwork(): String? = wifi

        override fun readAdbWifiEnabled(): Int = adbWifiEnabled

        override fun writeAdbWifiEnabled(value: Int): Boolean {
            callOrder += "writeAdbWifi:$value"
            settingsWrites += value
            adbWifiEnabled = if (value == 1 && !settingSticks) 0 else value
            return true
        }

        override fun readAdbAllowedConnectionTime(): Long = allowedConnectionTime

        override fun writeAdbAllowedConnectionTime(valueMs: Long): Boolean {
            callOrder += "writeAllowedTime:$valueMs"
            allowedTimeWrites += valueMs
            allowedConnectionTime = valueMs
            return true
        }

        override fun tlsPortFromProperty(): Int? = propPort

        override suspend fun discoverTlsPort(timeoutMs: Long): Int? {
            discoverCalls++
            return tlsPort
        }

        override suspend fun restartTcpip(port: Int): String? =
            (restartTcpipDetailed(port) as? TcpipAttempt.Sent)?.answer

        override suspend fun restartTcpipDetailed(port: Int): TcpipAttempt {
            tcpipCalls++
            tcpipPorts += port
            return tcpipResult(port)
        }

        override suspend fun classicConnect(): Boolean {
            val result = classicResults.getOrElse(classicCalls) { classicResults.last() }
            classicCalls++
            return result
        }

        override suspend fun ensureHelperRunning(): Boolean {
            helperStarts++
            return true
        }

        override fun isAccessibilityServiceBound(): Boolean = a11yBound

        override suspend fun enableAccessibilityService(): Boolean = true

        override suspend fun sleep(ms: Long) {
            currentCoroutineContext().ensureActive()
            sleeps += ms
            now += ms
        }

        override fun nowMs(): Long = now
        override fun sdkInt(): Int = sdk
    }

    private fun manager(
        prefs: AdbRestorePreferences,
        system: AdbRestoreSystem,
        scope: kotlinx.coroutines.CoroutineScope = TestScope(),
    ) = AdbRestoreManager(prefs, system, scope)

    private fun FakeSystem.retryWaits(): List<Long> =
        sleeps.filter { it in AdbRestoreManager.RETRY_DELAYS_MS }

    @Test
    fun `classic port alive with unset key timeout writes 0 after ensuring WRITE_SECURE_SETTINGS`() = runTest {
        val system = FakeSystem().apply {
            classicResults = mutableListOf(true)
            permission = false
            selfGrantResult = true
            allowedConnectionTime = -1L
        }
        val m = manager(FakePrefs(), system)

        m.attemptIfNeeded("service_start")

        assertEquals(AdbRestoreState.NotNeeded, m.state.value)
        assertEquals(1, system.selfGrantCalls)
        assertEquals(listOf(0L), system.allowedTimeWrites)
        assertEquals(0L, system.allowedConnectionTime)
        val grantIdx = system.callOrder.indexOf("selfGrant")
        val writeIdx = system.callOrder.indexOf("writeAllowedTime:0")
        assertTrue("expected selfGrant before writeAllowedTime:0, got ${system.callOrder}", grantIdx in 0 until writeIdx)
    }

    @Test
    fun `classic port alive with 7-day key timeout writes 0 once`() = runTest {
        val system = FakeSystem().apply {
            classicResults = mutableListOf(true)
            permission = true
            allowedConnectionTime = 604_800_000L
        }
        val m = manager(FakePrefs(), system)

        m.attemptIfNeeded("service_start")

        assertEquals(AdbRestoreState.NotNeeded, m.state.value)
        assertEquals(0, system.selfGrantCalls)
        assertEquals(listOf(0L), system.allowedTimeWrites)
        assertEquals(0L, system.allowedConnectionTime)
    }

    @Test
    fun `key timeout already 0 does not rewrite adb_allowed_connection_time`() = runTest {
        val system = FakeSystem().apply {
            classicResults = mutableListOf(true)
            permission = true
            allowedConnectionTime = 0L
        }
        val m = manager(FakePrefs(), system)

        m.attemptIfNeeded("service_start")

        assertEquals(AdbRestoreState.NotNeeded, m.state.value)
        assertTrue(system.allowedTimeWrites.isEmpty())
    }

    @Test
    fun `toggle off never writes adb_allowed_connection_time`() = runTest {
        val system = FakeSystem().apply {
            classicResults = mutableListOf(true)
            allowedConnectionTime = 604_800_000L
        }
        val m = manager(FakePrefs(enabled = false), system)

        m.attemptIfNeeded("service_start")

        assertEquals(AdbRestoreState.Disabled, m.state.value)
        assertTrue(system.allowedTimeWrites.isEmpty())
    }

    @Test
    fun `Android 10 never writes adb_allowed_connection_time`() = runTest {
        val system = FakeSystem().apply {
            sdk = 29
            classicResults = mutableListOf(true)
            allowedConnectionTime = 604_800_000L
        }
        val m = manager(FakePrefs(enabled = true), system)

        m.attemptIfNeeded("service_start")

        assertEquals(AdbRestoreState.Unsupported, m.state.value)
        assertTrue(system.allowedTimeWrites.isEmpty())
    }

    @Test
    fun `missing WRITE_SECURE_SETTINGS with classic port down never writes adb_allowed_connection_time`() = runTest {
        val system = FakeSystem().apply {
            classicResults = mutableListOf(false)
            permission = false
            allowedConnectionTime = 604_800_000L
        }
        val m = manager(FakePrefs(), system)

        m.attemptIfNeeded("service_start")

        assertEquals(AdbRestoreState.NeedsActivation, m.state.value)
        assertTrue(system.allowedTimeWrites.isEmpty())
    }

    @Test
    fun `writes adb_allowed_connection_time 0 before enabling wireless debugging on cold boot`() = runTest {
        val system = FakeSystem().apply {
            classicResults = mutableListOf(false, true)
            adbWifiEnabled = 0
            allowedConnectionTime = 604_800_000L
        }
        val m = manager(FakePrefs(), system)

        m.attemptIfNeeded("service_start")

        assertTrue("expected Restored, got ${m.state.value}", m.state.value is AdbRestoreState.Restored)
        assertEquals(listOf(0L), system.allowedTimeWrites)
        assertEquals(listOf(1), system.settingsWrites)
        val allowedIdx = system.callOrder.indexOf("writeAllowedTime:0")
        val wifiIdx = system.callOrder.indexOf("writeAdbWifi:1")
        assertTrue("expected writeAllowedTime:0 before writeAdbWifi:1, got ${system.callOrder}", allowedIdx in 0 until wifiIdx)
    }

    @Test
    fun `TLS auth rejected on propPort transitions immediately to AuthRejected without polling or mDNS`() = runTest {
        val system = FakeSystem().apply {
            classicResults = mutableListOf(false)
            propPort = 41111
            tcpipResult = { TcpipAttempt.AuthRejected }
        }
        val m = manager(FakePrefs(), system)

        m.attemptIfNeeded("service_start")

        assertEquals(AdbRestoreState.AuthRejected, m.state.value)
        assertEquals(listOf(41111), system.tcpipPorts)
        assertEquals(0, system.discoverCalls)
        assertEquals(1, system.classicCalls)
        assertFalse(AdbRestoreManager.TCPIP_POLL_INTERVAL_MS in system.sleeps)
        assertEquals(0, system.helperStarts)
    }

    @Test
    fun `TLS auth rejected on mDNS port transitions to AuthRejected without polling and ends active retry wave`() =
        runTest {
            val system = FakeSystem().apply {
                classicResults = mutableListOf(false)
                settingSticks = false
                propPort = null
                tlsPort = 39943
            }
            val m = manager(FakePrefs(), system, backgroundScope)

            m.attemptIfNeeded("wifi_validated")
            assertEquals(AdbRestoreState.NeedsDialog, m.state.value)

            system.settingSticks = true
            system.adbWifiEnabled = 1
            system.tcpipResult = { TcpipAttempt.AuthRejected }
            runCurrent()

            assertEquals(AdbRestoreState.AuthRejected, m.state.value)
            assertEquals(1, system.discoverCalls)
            assertEquals(listOf(39943), system.tcpipPorts)
            assertFalse(AdbRestoreManager.TCPIP_POLL_INTERVAL_MS in system.sleeps)
            assertEquals(listOf(2_000L), system.retryWaits())
        }

    @Test
    fun `external attempt hitting AuthRejected on mDNS port cancels pending retry wave`() = runTest {
        val system = FakeSystem().apply {
            classicResults = mutableListOf(false)
            settingSticks = false
            propPort = null
            tlsPort = 39943
        }
        val m = manager(FakePrefs(), system, backgroundScope)

        m.attemptIfNeeded("wifi_validated")
        assertEquals(AdbRestoreState.NeedsDialog, m.state.value)

        system.settingSticks = true
        system.adbWifiEnabled = 1
        system.tcpipResult = { TcpipAttempt.AuthRejected }
        m.attemptIfNeeded("settings")
        runCurrent()

        assertEquals(AdbRestoreState.AuthRejected, m.state.value)
        assertFalse(AdbRestoreManager.TCPIP_POLL_INTERVAL_MS in system.sleeps)
        assertTrue("expected pending retry wave to be cancelled, got ${system.retryWaits()}", system.retryWaits().isEmpty())
    }

    @Test
    fun `TLS port unreachable on propPort skips 15s polling and falls back to mDNS`() = runTest {
        val system = FakeSystem().apply {
            classicResults = mutableListOf(false, true)
            propPort = 41111
            tlsPort = 39943
            tcpipResult = { port ->
                if (port == 41111) {
                    TcpipAttempt.Unreachable
                } else {
                    TcpipAttempt.Sent("restarting in TCP mode port: 5555")
                }
            }
        }
        val m = manager(FakePrefs(), system)

        m.attemptIfNeeded("service_start")

        assertTrue("expected Restored, got ${m.state.value}", m.state.value is AdbRestoreState.Restored)
        assertEquals(listOf(41111, 39943), system.tcpipPorts)
        assertEquals(1, system.discoverCalls)
        assertEquals(2, system.classicCalls)
        assertEquals(1, system.sleeps.count { it == AdbRestoreManager.TCPIP_POLL_INTERVAL_MS })
        assertEquals(1, system.helperStarts)
    }

    @Test
    fun `evaluateAdbVerdict maps AuthRejected restoreState to NO_ACCESS even when lastFailure is null`() {
        val verdict = evaluateAdbVerdict(
            daemonHealthy = false,
            adbConnected = false,
            lastFailure = null,
            restoreState = AdbRestoreState.AuthRejected,
            adbWifiEnabled = 1,
            daemonEverAlive = true,
        )

        assertEquals(AdbVerdict.NO_ACCESS, verdict)
    }

    @Test
    fun `AuthRejected on same generation suppresses coalesced rerun without mDNS fallback`() = runTest {
        val gate = CompletableDeferred<TcpipAttempt>()
        val system = FakeSystem().apply {
            classicResults = mutableListOf(false)
            propPort = 41111
            tlsPort = 39943
            tcpipResult = { gate.await() }
        }
        val m = manager(FakePrefs(), system)

        val first = launch { m.attemptIfNeeded("service_start") }
        runCurrent()
        assertEquals(1, system.tcpipCalls)

        m.attemptIfNeeded("wifi_validated")
        gate.complete(TcpipAttempt.AuthRejected)
        first.join()

        assertEquals(AdbRestoreState.AuthRejected, m.state.value)
        assertEquals(1, system.tcpipCalls)
        assertEquals(0, system.discoverCalls)
    }

    @Test
    fun `toggling setEnabled false then true mid-attempt allows new generation rerun`() = runTest {
        val gate = CompletableDeferred<TcpipAttempt>()
        val system = FakeSystem().apply {
            classicResults = mutableListOf(false, false, true)
            propPort = 41111
            tcpipResult = {
                if (tcpipCalls == 1) gate.await() else TcpipAttempt.Sent("restarting in TCP mode port: 5555")
            }
        }
        val m = manager(FakePrefs(), system)

        val first = launch { m.attemptIfNeeded("settings") }
        runCurrent()
        assertEquals(1, system.tcpipCalls)

        m.setEnabled(false)
        m.setEnabled(true)
        m.attemptIfNeeded("settings")

        gate.complete(TcpipAttempt.AuthRejected)
        first.join()

        assertTrue("expected Restored, got ${m.state.value}", m.state.value is AdbRestoreState.Restored)
        assertEquals(2, system.tcpipCalls)
    }

    private fun connectStlsFailingOnTlsRead(fail: () -> Nothing): Pair<Boolean, AdbConnectFailure?> {
        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val stlsOffer = AdbProtocolClient.buildHeader(
            AdbProtocolClient.A_STLS,
            AdbProtocolClient.A_STLS_VERSION,
            0,
            ByteArray(0),
        )
        val plainSocket = object : Socket() {
            private val input = ByteArrayInputStream(stlsOffer)
            private val output = ByteArrayOutputStream()
            override fun getInputStream(): InputStream = input
            override fun getOutputStream(): OutputStream = output
            override fun isConnected(): Boolean = true
            override fun isClosed(): Boolean = false
            override fun setSoTimeout(timeout: Int) = Unit
            override fun setTcpNoDelay(on: Boolean) = Unit
            override fun close() = Unit
        }
        val failingTlsSocket = object : Socket() {
            private val failingInput = object : InputStream() {
                override fun read(): Int = fail()
                override fun read(b: ByteArray, off: Int, len: Int): Int = fail()
            }
            private val output = ByteArrayOutputStream()
            override fun getInputStream(): InputStream = failingInput
            override fun getOutputStream(): OutputStream = output
            override fun isConnected(): Boolean = true
            override fun isClosed(): Boolean = false
            override fun setSoTimeout(timeout: Int) = Unit
            override fun setTcpNoDelay(on: Boolean) = Unit
            override fun close() = Unit
        }
        val client = AdbProtocolClient(
            keyPair = keyPair,
            port = 39943,
            socketFactory = { _, _ -> plainSocket },
            tlsUpgrade = { failingTlsSocket },
        )
        return client.connect() to client.lastConnectFailure
    }

    @Test
    fun `STLS handshake throwing SSLV3_ALERT_CERTIFICATE_UNKNOWN reports AUTH_REJECTED`() {
        val (connected, failure) = connectStlsFailingOnTlsRead {
            throw SSLException("Read error: ... SSLV3_ALERT_CERTIFICATE_UNKNOWN")
        }

        assertFalse(connected)
        assertEquals(AdbConnectFailure.AUTH_REJECTED, failure)
    }

    @Test
    fun `STLS handshake throwing SocketTimeoutException reports UNREACHABLE`() {
        val (connected, failure) = connectStlsFailingOnTlsRead {
            throw SocketTimeoutException("Read timed out")
        }

        assertFalse(connected)
        assertEquals(AdbConnectFailure.UNREACHABLE, failure)
    }
}
