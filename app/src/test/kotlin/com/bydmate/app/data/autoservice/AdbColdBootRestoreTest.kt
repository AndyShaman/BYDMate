package com.bydmate.app.data.autoservice

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.provider.Settings
import android.util.SparseArray
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.helper.HelperBinderProtocol
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Regression suite for cold-boot ADB auto-restore on DiLink 5.0 (Android 12, firmware 2606+):
 * 1) Cooldown and recentWriteOfOurs immune to cold reboots (BOOT_COUNT) and wall-clock jumps.
 * 2) Retry wave / cooldown still enables unbound accessibility service before giving up.
 * 3) enableAccessibilityServiceInProcess synchronized and never strips a live or freshly written service.
 * 4) WifiDebuggingDialogAutoAllow.onServiceConnected scans multiple times (+300 ms, +1200 ms) across all displays.
 * 5) SteeringWheelKeyService never declares directBootAware in AndroidManifest.xml.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class AdbColdBootRestoreTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AdbRestorePreferencesImpl.resetLocalWriteForTest()
    }

    @After
    fun tearDown() {
        AdbRestorePreferencesImpl.resetLocalWriteForTest()
        AdbRestorePreferencesImpl.elapsedRealtimeMs = {
            runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(-1L)
        }
    }

    @Test
    fun `cold reboot with incremented BOOT_COUNT clears write cooldown even within 10 minutes on same network`() = runTest {
        var currentBoot = 12
        val system = object : RestoreFakeSystem() {
            override fun bootCount(): Int = currentBoot
            override fun enableAccessibilityServiceInProcess(): Boolean {
                calls += "a11y-inprocess"
                a11yBound = true
                return true
            }
        }.apply {
            now = 1_000_000L
        }
        val prefs = object : AdbRestorePreferences {
            private var enabled = true
            private var net: String? = null
            private var at = 0L
            private var boot = AdbRestorePreferences.UNKNOWN_BOOT_COUNT
            override fun isEnabled(): Boolean = enabled
            override fun setEnabled(enabled: Boolean) { this.enabled = enabled }
            override fun lastWriteNetwork(): String? = net
            override fun lastWriteAtMs(): Long = at
            override fun lastWriteBootCount(): Int = boot
            override fun recordWrite(network: String?, atMs: Long) {
                recordWrite(network, atMs, AdbRestorePreferences.UNKNOWN_BOOT_COUNT)
            }
            override fun recordWrite(network: String?, atMs: Long, bootCount: Int) {
                net = network
                at = atMs
                boot = bootCount
            }
        }
        prefs.recordWrite(system.wifi, 950_000L, 12)

        // Same boot, 50 s elapsed -> still in cooldown.
        val sameBootMgr = AdbRestoreManager(prefs, system, TestScope())
        sameBootMgr.attemptIfNeeded("retry")
        assertEquals(AdbRestoreState.NeedsDialog, sameBootMgr.state.value)
        assertEquals(0, system.calls.count { it == "adb_wifi_enabled=1" })

        // Cold reboot increments BOOT_COUNT -> cooldown resets and restore succeeds.
        currentBoot = 13
        val rebootedMgr = AdbRestoreManager(prefs, system, TestScope())
        rebootedMgr.attemptIfNeeded("service_start")
        assertTrue(rebootedMgr.state.value is AdbRestoreState.Restored)
        assertEquals(1, system.calls.count { it == "adb_wifi_enabled=1" })
        assertEquals(13, prefs.lastWriteBootCount())
    }

    @Test
    fun `recentWriteOfOurs survives +1 year and -10h wall-clock NTP jumps via elapsedRealtime and rejects prior boot`() {
        var elapsed = 10_000L
        AdbRestorePreferencesImpl.elapsedRealtimeMs = { elapsed }
        val prefs = AdbRestorePreferencesImpl(ctx)
        prefs.setEnabled(true)
        prefs.recordWrite(BSSID, atMs = 1_700_000_000_000L, bootCount = 7)

        // 2 seconds later on monotonic clock, wall clock jumps +1 year or -10 hours (NTP sync after cold boot).
        elapsed = 12_000L
        val plusOneYear = 1_700_000_000_000L + 365L * 86_400_000L
        val minusTenHours = 1_700_000_000_000L - 10L * 3_600_000L
        assertTrue(prefs.hasRecentWrite(nowWallMs = plusOneYear, currentBootCount = 7))
        assertTrue(prefs.hasRecentWrite(nowWallMs = minusTenHours, currentBootCount = 7))

        // After a cold reboot (BOOT_COUNT=8), the previous boot's write is stale even within 10 minutes wall clock.
        AdbRestorePreferencesImpl.resetLocalWriteForTest()
        assertFalse(prefs.hasRecentWrite(nowWallMs = 1_700_000_010_000L, currentBootCount = 8))

        // Expired monotonic write (>10m) stays expired even when wall clock rolls back (F4).
        elapsed = 20_000L
        prefs.recordWrite(BSSID, atMs = 1_700_000_000_000L, bootCount = 8)
        elapsed = 20_000L + AdbRestoreManager.WRITE_COOLDOWN_MS + 5_000L
        assertFalse(
            "Expired monotonic write must not revive via wall-clock fallback",
            prefs.hasRecentWrite(nowWallMs = 1_700_000_005_000L, currentBootCount = 8),
        )
    }

    @Test
    fun `negative elapsed wall-clock after cold boot does not activate write cooldown`() = runTest {
        val system = RestoreFakeSystemV2().apply {
            now = 1_000_000L
        }
        val prefs = RestoreFakePrefs().apply {
            // Previous write had a future timestamp compared to unsynced cold-boot clock.
            recordWrite(system.wifi, 5_000_000L)
        }
        val manager = AdbRestoreManager(prefs, system, TestScope())

        manager.attemptIfNeeded("service_start")

        assertTrue(
            "Clock rollback must not trap restore in cooldown; state=${manager.state.value}, calls=${system.calls}",
            manager.state.value is AdbRestoreState.Restored,
        )
        assertEquals(1, system.calls.count { it == "adb_wifi_enabled=1" })
    }

    @Test
    fun `cooldown with unbound accessibility service still runs ensureServiceBeforeDialog`() = runTest {
        val system = RestoreFakeSystemV2().apply {
            now = 1_000_000L
            a11yBound = false
        }
        val prefs = RestoreFakePrefs().apply {
            // Within 10-minute cooldown on the same Wi-Fi network.
            recordWrite(system.wifi, 900_000L)
        }
        val manager = AdbRestoreManager(prefs, system, TestScope())

        manager.attemptIfNeeded("retry")

        assertEquals(AdbRestoreState.NeedsDialog, manager.state.value)
        assertEquals(
            "Cooldown must still suppress duplicate adb_wifi_enabled writes",
            0,
            system.calls.count { it == "adb_wifi_enabled=1" },
        )
        assertEquals(
            "Cooldown retry must still bring up unbound accessibility service so it can tap the waiting dialog",
            1,
            system.calls.count { it == "a11y-inprocess" },
        )
    }

    @Test
    fun `second immediate enableAccessibilityServiceInProcess after cold-boot write skips destructive remove-pause-readd`() {
        Settings.Secure.putString(ctx.contentResolver, KEY_ENABLED_A11Y, null)
        var elapsed = 5_000L
        var pauses = 0
        val sys = AndroidAdbRestoreSystem(
            ctx,
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
        ).apply {
            elapsedRealtimeMs = { elapsed }
            isServiceConnected = { false }
            rebindPause = { pauses++ }
        }

        // First call (e.g. TrackingService starGrant) writes the component directly from null.
        assertTrue(sys.enableAccessibilityServiceInProcess())
        assertEquals(0, pauses)

        // Second call during slow cold-boot bind (12 s later, past A11Y_BIND_TIMEOUT_MS=6s and
        // early retry waves) must still NOT tear down the freshly written component.
        elapsed = 17_000L
        assertTrue(sys.enableAccessibilityServiceInProcess())
        assertEquals("Retry within 30s bind grace window must not remove-pause-readd freshly written service", 0, pauses)

        // Once the 30 s grace window expires and service is still unbound, stale rebind proceeds.
        elapsed = 36_000L
        assertTrue(sys.enableAccessibilityServiceInProcess())
        assertEquals("Stale unbound entry after grace window should rebind once", 1, pauses)

        // If the service is already live/connected, never rewrite or pause.
        sys.isServiceConnected = { true }
        elapsed = 80_000L
        assertTrue(sys.enableAccessibilityServiceInProcess())
        assertEquals("Live connected service must never be rewritten", 1, pauses)

        val listed = Settings.Secure.getString(ctx.contentResolver, KEY_ENABLED_A11Y).orEmpty()
        assertTrue(listed.contains(HelperBinderProtocol.ACCESSIBILITY_SERVICE_COMPONENT))
    }

    @Test
    fun `onServiceConnected scans again at +1200ms when dialog appears after +300ms and checks windowsOnAllDisplays`() {
        val prefs = AdbRestorePreferencesImpl(ctx)
        prefs.setEnabled(true)
        prefs.recordWrite(BSSID, System.currentTimeMillis())

        val wifiInfo = mockk<WifiInfo> { every { bssid } returns BSSID }
        val wifiMgr = mockk<WifiManager> {
            @Suppress("DEPRECATION")
            every { connectionInfo } returns wifiInfo
        }
        val dialogCtx = mockk<Context>(relaxed = true) {
            every { getSharedPreferences(AdbRestorePreferencesImpl.PREFS_NAME, any()) } returns
                ctx.getSharedPreferences(AdbRestorePreferencesImpl.PREFS_NAME, Context.MODE_PRIVATE)
            every { getSystemService(Context.WIFI_SERVICE) } returns wifiMgr
        }

        val allowButton = mockk<AccessibilityNodeInfo> {
            every { performAction(AccessibilityNodeInfo.ACTION_CLICK) } returns true
        }
        val dialogRoot = mockk<AccessibilityNodeInfo> {
            every { packageName } returns SYSTEMUI
            every { findAccessibilityNodeInfosByViewId(ALWAYS_USE) } returns emptyList()
            every { findAccessibilityNodeInfosByViewId(OLD_ALWAYS_USE) } returns emptyList()
            every { findAccessibilityNodeInfosByViewId(BUTTON1) } returns listOf(allowButton)
            every { text } returns "Allow wireless debugging on this network? $BSSID"
            every { contentDescription } returns null
            every { childCount } returns 0
        }
        val secondaryDisplayWindow = mockk<AccessibilityWindowInfo> {
            every { root } returns dialogRoot
        }
        val emptyDisplays = SparseArray<List<AccessibilityWindowInfo>>()
        val populatedDisplays = SparseArray<List<AccessibilityWindowInfo>>().apply {
            put(1, listOf(secondaryDisplayWindow))
        }

        val svc = mockk<AccessibilityService> {
            every { windows } returns emptyList()
            every { windowsOnAllDisplays } returnsMany listOf(emptyDisplays, populatedDisplays)
        }

        val scheduledDelays = mutableListOf<Long>()
        val scheduledBlocks = mutableListOf<() -> Unit>()
        WifiDebuggingDialogAutoAllow.onServiceConnected(svc, dialogCtx) { delayMs, block ->
            scheduledDelays += delayMs
            scheduledBlocks += block
        }

        // First scan (+300 ms): dialog not visible yet.
        assertEquals(listOf(300L), scheduledDelays)
        scheduledBlocks.removeAt(0).invoke()
        verify(exactly = 0) { allowButton.performAction(any()) }

        // Second scan must have been scheduled (+900 ms more -> +1200 ms total) and must find the dialog
        // on display 1 via windowsOnAllDisplays.
        assertEquals(listOf(300L, 900L), scheduledDelays)
        assertEquals(1, scheduledBlocks.size)
        scheduledBlocks.removeAt(0).invoke()
        verify(exactly = 1) { allowButton.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        // No third scan scheduled once Allow succeeded.
        assertTrue(scheduledBlocks.isEmpty())
    }

    @Test
    fun `onServiceConnected stops after +300ms when dialog is already pressed on first scan`() {
        val prefs = AdbRestorePreferencesImpl(ctx)
        prefs.setEnabled(true)
        prefs.recordWrite(BSSID, System.currentTimeMillis())

        val wifiInfo = mockk<WifiInfo> { every { bssid } returns BSSID }
        val wifiMgr = mockk<WifiManager> {
            @Suppress("DEPRECATION")
            every { connectionInfo } returns wifiInfo
        }
        val dialogCtx = mockk<Context>(relaxed = true) {
            every { getSharedPreferences(AdbRestorePreferencesImpl.PREFS_NAME, any()) } returns
                ctx.getSharedPreferences(AdbRestorePreferencesImpl.PREFS_NAME, Context.MODE_PRIVATE)
            every { getSystemService(Context.WIFI_SERVICE) } returns wifiMgr
        }
        val allowButton = mockk<AccessibilityNodeInfo> {
            every { performAction(AccessibilityNodeInfo.ACTION_CLICK) } returns true
        }
        val dialogRoot = mockk<AccessibilityNodeInfo> {
            every { packageName } returns SYSTEMUI
            every { findAccessibilityNodeInfosByViewId(ALWAYS_USE) } returns emptyList()
            every { findAccessibilityNodeInfosByViewId(OLD_ALWAYS_USE) } returns emptyList()
            every { findAccessibilityNodeInfosByViewId(BUTTON1) } returns listOf(allowButton)
            every { text } returns "Allow wireless debugging on this network? $BSSID"
            every { contentDescription } returns null
            every { childCount } returns 0
        }
        val displays = SparseArray<List<AccessibilityWindowInfo>>().apply {
            put(0, listOf(mockk { every { root } returns dialogRoot }))
        }
        val svc = mockk<AccessibilityService> {
            every { windows } returns emptyList()
            every { windowsOnAllDisplays } returns displays
        }

        val scheduledDelays = mutableListOf<Long>()
        val scheduledBlocks = mutableListOf<() -> Unit>()
        WifiDebuggingDialogAutoAllow.onServiceConnected(svc, dialogCtx) { delayMs, block ->
            scheduledDelays += delayMs
            scheduledBlocks += block
        }

        assertEquals(listOf(300L), scheduledDelays)
        scheduledBlocks.removeAt(0).invoke()
        verify(exactly = 1) { allowButton.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        assertTrue("Must not schedule follow-up scan after dialog was already clicked", scheduledBlocks.isEmpty())
    }

    @Test
    fun `onServiceConnected retries at +1200ms when first Allow click returns false`() {
        val prefs = AdbRestorePreferencesImpl(ctx)
        prefs.setEnabled(true)
        prefs.recordWrite(BSSID, System.currentTimeMillis())

        val wifiInfo = mockk<WifiInfo> { every { bssid } returns BSSID }
        val wifiMgr = mockk<WifiManager> {
            @Suppress("DEPRECATION")
            every { connectionInfo } returns wifiInfo
        }
        val dialogCtx = mockk<Context>(relaxed = true) {
            every { getSharedPreferences(AdbRestorePreferencesImpl.PREFS_NAME, any()) } returns
                ctx.getSharedPreferences(AdbRestorePreferencesImpl.PREFS_NAME, Context.MODE_PRIVATE)
            every { getSystemService(Context.WIFI_SERVICE) } returns wifiMgr
        }
        val allowButton = mockk<AccessibilityNodeInfo> {
            every { performAction(AccessibilityNodeInfo.ACTION_CLICK) } returnsMany listOf(false, true)
        }
        val dialogRoot = mockk<AccessibilityNodeInfo> {
            every { packageName } returns SYSTEMUI
            every { findAccessibilityNodeInfosByViewId(ALWAYS_USE) } returns emptyList()
            every { findAccessibilityNodeInfosByViewId(OLD_ALWAYS_USE) } returns emptyList()
            every { findAccessibilityNodeInfosByViewId(BUTTON1) } returns listOf(allowButton)
            every { text } returns "Allow wireless debugging on this network? $BSSID"
            every { contentDescription } returns null
            every { childCount } returns 0
        }
        val displays = SparseArray<List<AccessibilityWindowInfo>>().apply {
            put(0, listOf(mockk { every { root } returns dialogRoot }))
        }
        val svc = mockk<AccessibilityService> {
            every { windows } returns emptyList()
            every { windowsOnAllDisplays } returns displays
        }

        val scheduledDelays = mutableListOf<Long>()
        val scheduledBlocks = mutableListOf<() -> Unit>()
        WifiDebuggingDialogAutoAllow.onServiceConnected(svc, dialogCtx) { delayMs, block ->
            scheduledDelays += delayMs
            scheduledBlocks += block
        }

        // First scan (+300 ms): performAction returned false -> must schedule +900 ms follow-up.
        scheduledBlocks.removeAt(0).invoke()
        assertEquals(listOf(300L, 900L), scheduledDelays)
        assertEquals(1, scheduledBlocks.size)

        // Second scan (+1200 ms): performAction succeeds -> stops scanning.
        scheduledBlocks.removeAt(0).invoke()
        verify(exactly = 2) { allowButton.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        assertTrue(scheduledBlocks.isEmpty())
    }

    @Test
    fun `disabling restore during cooldown a11y bind wait preserves Disabled state and refused write rolls back`() = runTest {
        lateinit var manager: AdbRestoreManager
        val system = object : RestoreFakeSystem() {
            override fun bootCount(): Int = 5
            override fun enableAccessibilityServiceInProcess(): Boolean = true
            override suspend fun awaitAccessibilityServiceBound(timeoutMs: Long): Boolean {
                // Simulate user flipping the toggle off while bind wait is suspended.
                manager.setEnabled(false)
                return false
            }
        }.apply {
            now = 1_000_000L
            a11yBound = false
        }
        val prefs = AdbRestorePreferencesImpl(ctx)
        prefs.setEnabled(true)
        prefs.recordWrite(system.wifi, 950_000L, bootCount = 5)

        manager = AdbRestoreManager(prefs, system, TestScope())
        manager.attemptIfNeeded("wifi")
        assertEquals(AdbRestoreState.Disabled, manager.state.value)

        // Refused write must roll back recordWrite so cooldown is not poisoned (F5).
        AdbRestorePreferencesImpl.resetLocalWriteForTest()
        prefs.restoreWrite(null, 0L, AdbRestorePreferences.UNKNOWN_BOOT_COUNT)
        prefs.setEnabled(true)
        val refusingSystem = object : RestoreFakeSystem() {
            override fun bootCount(): Int = 6
            override fun writeAdbWifiEnabled(value: Int): Boolean = false
        }.apply { now = 2_000_000L }
        val mgr2 = AdbRestoreManager(prefs, refusingSystem, TestScope())
        mgr2.attemptIfNeeded("wifi")
        assertTrue(mgr2.state.value is AdbRestoreState.Failed)
        assertEquals(0L, prefs.lastWriteAtMs())
        assertFalse(prefs.hasRecentWrite(nowWallMs = 2_001_000L, currentBootCount = 6))

        // Legacy pre-v5 record (missing BOOT_COUNT = -1) must not suppress first write on real bootCount > 0 (F7).
        assertFalse(AdbRestorePreferencesImpl.isSameBoot(currentBoot = 10, recordedBoot = AdbRestorePreferences.UNKNOWN_BOOT_COUNT))
        assertTrue(AdbRestorePreferencesImpl.isSameBoot(currentBoot = AdbRestorePreferences.UNKNOWN_BOOT_COUNT, recordedBoot = AdbRestorePreferences.UNKNOWN_BOOT_COUNT))

        // Restoring a previous write after a refused attempt preserves its monotonic elapsedRealtime age (R2 F4/F5).
        var elapsed = 10_000L
        AdbRestorePreferencesImpl.elapsedRealtimeMs = { elapsed }
        AdbRestorePreferencesImpl.resetLocalWriteForTest()
        prefs.recordWrite(BSSID, atMs = 1_700_000_000_000L, bootCount = 11)
        elapsed = 20_000L
        prefs.recordWrite(BSSID, atMs = 1_700_000_010_000L, bootCount = 11)
        prefs.restoreWrite(BSSID, atMs = 1_700_000_000_000L, bootCount = 11)
        // Wall clock rolled back by 1 hour, yet monotonic age (10s) of prior write still holds!
        assertTrue(prefs.hasRecentWrite(nowWallMs = 1_699_996_400_000L, currentBootCount = 11))
    }

    @Test
    fun `onDialogShown delayed retry skips clicking when ADB restore toggle was disabled before retry fires`() {
        val prefs = AdbRestorePreferencesImpl(ctx)
        prefs.setEnabled(true)

        val allowButton = mockk<AccessibilityNodeInfo> {
            every { performAction(AccessibilityNodeInfo.ACTION_CLICK) } returnsMany listOf(false, true)
        }
        val dialogRoot = mockk<AccessibilityNodeInfo> {
            every { packageName } returns SYSTEMUI
            every { findAccessibilityNodeInfosByViewId(ALWAYS_USE) } returns emptyList()
            every { findAccessibilityNodeInfosByViewId(OLD_ALWAYS_USE) } returns emptyList()
            every { findAccessibilityNodeInfosByViewId(BUTTON1) } returns listOf(allowButton)
            every { parent } returns null
            every { window } returns mockk { every { id } returns 7 }
        }
        val dialogWindow = mockk<AccessibilityWindowInfo> {
            every { id } returns 7
            every { root } returns dialogRoot
        }
        val svc = mockk<AccessibilityService> {
            every { windows } returns listOf(dialogWindow)
            every { windowsOnAllDisplays } returns SparseArray<List<AccessibilityWindowInfo>>().apply {
                put(0, listOf(dialogWindow))
            }
        }
        val event = mockk<android.view.accessibility.AccessibilityEvent> {
            every { windowId } returns 7
            every { source } returns dialogRoot
        }
        val pending = mutableListOf<() -> Unit>()
        WifiDebuggingDialogAutoAllow.onDialogShown(
            service = svc,
            appContext = ctx,
            event = event,
            restoreEnabled = true,
            postDelayed = { _, block -> pending += block },
        )
        assertEquals(1, pending.size)

        // User switches ADB Restore OFF during the 300ms retry delay.
        prefs.setEnabled(false)
        pending.single().invoke()

        // First attempt clicked once (and failed); delayed retry must NOT click Allow after toggle off.
        verify(exactly = 1) { allowButton.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
    }

    @Test
    fun `SteeringWheelKeyService does not declare directBootAware in AndroidManifest`() {
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
            .first { it.isFile }
            .readText()
        val serviceBlock = manifest
            .substringAfter("SteeringWheelKeyService")
            .substringBefore("</service>")
        assertFalse(
            "SteeringWheelKeyService must NOT set directBootAware=true (crashes on CE storage before unlock)",
            serviceBlock.contains("directBootAware"),
        )
    }

    private companion object {
        const val KEY_ENABLED_A11Y = "enabled_accessibility_services"
        const val SYSTEMUI = "com.android.systemui"
        const val ALWAYS_USE = "android:id/alwaysUse"
        const val OLD_ALWAYS_USE = "com.android.internal:id/alwaysUse"
        const val BUTTON1 = "android:id/button1"
        const val BSSID = "aa:bb:cc:dd:ee:ff"
    }
}
