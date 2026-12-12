package com.bydmate.app.data.autoservice

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClientImpl
import com.bydmate.app.helper.HelperBinderHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class AdbVerdictBootstrapIntegrationTest {

    private fun ctx(): Context = ApplicationProvider.getApplicationContext()

    private fun baselineVersion(): Long =
        ctx().packageManager.getPackageInfo(ctx().packageName, 0).longVersionCode

    @Before
    fun reset() {
        ctx().getSharedPreferences(HelperBinderHolder.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().apply()
        HelperBinderHolder.clear()
        HelperBinderHolder.armToken(null)
    }

    private class FakeAdb : AdbOnDeviceClient {
        @Volatile var connected = false
        var spawnCalls = 0
        var spawnGate: CompletableDeferred<Unit>? = null
        var onSpawn: () -> Boolean = { true }
        @Volatile var processAlive = false

        override suspend fun connect(): Result<Unit> =
            if (connected) Result.success(Unit) else Result.failure(IOException("refused"))

        override suspend fun isConnected(): Boolean = connected

        override fun lastConnectFailure(): AdbConnectFailure? =
            if (connected) null else AdbConnectFailure.UNREACHABLE

        override suspend fun exec(cmd: String): String? = null
        override suspend fun grantUsageStatsAppop(packageName: String): Boolean = true
        override suspend fun grantWriteSecureSettings(packageName: String): Boolean = true

        override suspend fun spawnHelper(token: String): Boolean {
            spawnCalls++
            spawnGate?.await()
            return onSpawn()
        }

        override suspend fun killHelper(): Boolean {
            processAlive = false
            return true
        }

        override suspend fun readHelperLog(): String? = null
        override suspend fun helperHeartbeat(): Boolean = processAlive
    }

    private class FakeHelper(
        @Volatile var alive: Boolean = false,
        @Volatile var version: Long? = null,
    ) : HelperClientImpl() {
        override suspend fun isAlive(): Boolean = alive
        override suspend fun daemonVersion(): Long? = version
    }

    private class FakePrefs(private var enabled: Boolean = true) : AdbRestorePreferences {
        private var network: String? = null
        private var writeAt: Long = 0L
        private var bootCount: Int = AdbRestorePreferences.UNKNOWN_BOOT_COUNT

        override fun isEnabled(): Boolean = enabled
        override fun setEnabled(enabled: Boolean) { this.enabled = enabled }
        override fun lastWriteNetwork(): String? = network
        override fun lastWriteAtMs(): Long = writeAt
        override fun lastWriteBootCount(): Int = bootCount
        override fun recordWrite(network: String?, atMs: Long) {
            recordWrite(network, atMs, AdbRestorePreferences.UNKNOWN_BOOT_COUNT)
        }
        override fun recordWrite(network: String?, atMs: Long, bootCount: Int) {
            this.network = network
            this.writeAt = atMs
            this.bootCount = bootCount
        }
    }

    private class FakeSystem(
        private val fakeAdb: FakeAdb,
        private val bootstrap: HelperBootstrap,
    ) : AdbRestoreSystem {
        var permission = true
        var wifi: String? = "aa:bb:cc:dd:ee:ff"
        var adbWifiEnabled = 0
        var tlsPort: Int? = 39943
        var tcpipAnswer: String? = "restarting in TCP mode port: 5555"
        var classicResults = mutableListOf(false, true)
        var classicCalls = 0
        var a11yBound = true
        var now = 1_000_000L
        var sdk = 30

        override fun hasWriteSecureSettings(): Boolean = permission
        override suspend fun selfGrantWriteSecureSettings(): Boolean = true
        override fun wifiNetwork(): String? = wifi
        override fun readAdbWifiEnabled(): Int = adbWifiEnabled
        override fun writeAdbWifiEnabled(value: Int): Boolean {
            adbWifiEnabled = value
            return true
        }
        override fun tlsPortFromProperty(): Int? = null
        override suspend fun discoverTlsPort(timeoutMs: Long): Int? = tlsPort
        override suspend fun restartTcpip(port: Int): String? = tcpipAnswer
        override suspend fun classicConnect(): Boolean {
            val result = classicResults.getOrElse(classicCalls) { classicResults.last() }
            classicCalls++
            if (result) fakeAdb.connected = true
            return result
        }
        override suspend fun ensureHelperRunning(): Boolean = bootstrap.ensureRunning()
        override fun isAccessibilityServiceBound(): Boolean = a11yBound
        override suspend fun enableAccessibilityService(): Boolean = true
        override suspend fun sleep(ms: Long) {
            currentCoroutineContext().ensureActive()
            now += ms
        }
        override fun nowMs(): Long = now
        override fun sdkInt(): Int = sdk
    }

    @Test
    fun `cold ADB restore never flashes HELPER_DOWN and switches straight to OK when helper comes up`() = runTest {
        val fakeAdb = FakeAdb()
        val fakeHelper = FakeHelper(alive = false)
        val helperBootstrap = HelperBootstrap(fakeAdb, fakeHelper, ctx())
        val fakeSystem = FakeSystem(fakeAdb, helperBootstrap)
        val restoreManager = AdbRestoreManager(FakePrefs(), fakeSystem, backgroundScope)
        val monitor = AdbVerdictMonitor(helperBootstrap, fakeAdb, restoreManager, fakeSystem, backgroundScope)

        val observed = mutableListOf<AdbVerdict?>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            monitor.verdict.collect { observed += it }
        }

        monitor.onServiceStarted()
        advanceTimeBy(AdbVerdictMonitor.GATE_MS + 1)
        runCurrent()
        assertEquals(AdbVerdict.NOT_ENABLED, monitor.verdict.value)

        val spawnGate = CompletableDeferred<Unit>()
        fakeAdb.spawnGate = spawnGate
        fakeAdb.onSpawn = {
            fakeHelper.alive = true
            fakeHelper.version = baselineVersion()
            true
        }

        try {
            launch { restoreManager.attemptIfNeeded("wifi_validated") }
            runCurrent()
            assertEquals(1, fakeAdb.spawnCalls)
            assertTrue(fakeAdb.connected)

            // Concurrent watchdog / gate tick while ensureRunning() is suspended in spawnGate.
            monitor.recompute()
            runCurrent()
            assertFalse(
                "HELPER_DOWN must never flash while helper spawn is in flight, observed=$observed",
                AdbVerdict.HELPER_DOWN in observed,
            )
        } finally {
            spawnGate.complete(Unit)
        }
        advanceUntilIdle()
        runCurrent()

        assertEquals(AdbVerdict.OK, monitor.verdict.value)
        assertFalse(
            "HELPER_DOWN must never appear in observed verdicts, observed=$observed",
            AdbVerdict.HELPER_DOWN in observed,
        )
        collector.cancel()
    }

    @Test
    fun `helper coming up after HELPER_DOWN clears verdict immediately without waiting for watchdog, and retry keeps HELPER_DOWN while in flight`() = runTest {
        val fakeAdb = FakeAdb().apply { connected = true }
        val fakeHelper = FakeHelper(alive = false)
        val helperBootstrap = HelperBootstrap(fakeAdb, fakeHelper, ctx())
        val fakeSystem = FakeSystem(fakeAdb, helperBootstrap)
        val restoreManager = AdbRestoreManager(FakePrefs(), fakeSystem, backgroundScope)
        val monitor = AdbVerdictMonitor(helperBootstrap, fakeAdb, restoreManager, fakeSystem, backgroundScope)

        monitor.onServiceStarted()
        advanceTimeBy(AdbVerdictMonitor.GATE_MS + 1)
        runCurrent()
        assertEquals(AdbVerdict.HELPER_DOWN, monitor.verdict.value)

        val spawnGate = CompletableDeferred<Unit>()
        fakeAdb.spawnGate = spawnGate
        fakeAdb.onSpawn = {
            fakeHelper.alive = true
            fakeHelper.version = baselineVersion()
            true
        }

        try {
            launch { helperBootstrap.ensureRunning() }
            runCurrent()
            assertEquals(1, fakeAdb.spawnCalls)

            // Retry in flight must keep HELPER_DOWN rather than clearing to null (which would close the dialog).
            monitor.recompute()
            runCurrent()
            assertEquals(AdbVerdict.HELPER_DOWN, monitor.verdict.value)
        } finally {
            spawnGate.complete(Unit)
        }
        advanceUntilIdle()
        runCurrent()

        assertEquals(AdbVerdict.OK, monitor.verdict.value)
    }

    @Test
    fun `failed helper spawn after ADB restore still reports HELPER_DOWN`() = runTest {
        val fakeAdb = FakeAdb().apply { onSpawn = { false } }
        val fakeHelper = FakeHelper(alive = false)
        val helperBootstrap = HelperBootstrap(fakeAdb, fakeHelper, ctx())
        val fakeSystem = FakeSystem(fakeAdb, helperBootstrap).apply {
            classicResults = mutableListOf(false, true)
        }
        val restoreManager = AdbRestoreManager(FakePrefs(), fakeSystem, backgroundScope)
        val monitor = AdbVerdictMonitor(helperBootstrap, fakeAdb, restoreManager, fakeSystem, backgroundScope)

        monitor.onServiceStarted()
        advanceTimeBy(AdbVerdictMonitor.GATE_MS + 1)
        runCurrent()

        restoreManager.attemptIfNeeded("wifi_validated")
        runCurrent()
        advanceUntilIdle()
        runCurrent()

        assertTrue(fakeAdb.connected)
        assertEquals(1, fakeAdb.spawnCalls)
        assertEquals(AdbVerdict.HELPER_DOWN, monitor.verdict.value)
    }

    @Test
    fun `already Restored state still clears HELPER_DOWN when ensureRunning succeeds`() = runTest {
        val fakeAdb = FakeAdb().apply { onSpawn = { false } }
        val fakeHelper = FakeHelper(alive = false)
        val helperBootstrap = HelperBootstrap(fakeAdb, fakeHelper, ctx())
        val fakeSystem = FakeSystem(fakeAdb, helperBootstrap).apply {
            classicResults = mutableListOf(false, true)
        }
        val restoreManager = AdbRestoreManager(FakePrefs(), fakeSystem, backgroundScope)
        val monitor = AdbVerdictMonitor(helperBootstrap, fakeAdb, restoreManager, fakeSystem, backgroundScope)

        monitor.onServiceStarted()
        advanceTimeBy(AdbVerdictMonitor.GATE_MS + 1)
        runCurrent()

        restoreManager.attemptIfNeeded("wifi_validated")
        runCurrent()
        advanceUntilIdle()
        runCurrent()

        val initialRestored = restoreManager.state.value
        assertTrue("expected Restored, got $initialRestored", initialRestored is AdbRestoreState.Restored)
        assertEquals(AdbVerdict.HELPER_DOWN, monitor.verdict.value)

        fakeAdb.onSpawn = {
            fakeHelper.alive = true
            fakeHelper.version = baselineVersion()
            true
        }
        assertTrue(helperBootstrap.ensureRunning())
        advanceUntilIdle()
        runCurrent()

        assertEquals(initialRestored, restoreManager.state.value)
        assertEquals(AdbVerdict.OK, monitor.verdict.value)
    }
}
