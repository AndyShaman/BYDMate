package com.bydmate.app.cluster

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.R
import com.bydmate.app.data.vehicle.FreeformLaunchResult
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.helper.DisplayDevice
import com.bydmate.app.helper.HelperBinderProtocol
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.ShadowWindowManagerGlobal
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.time.Duration

/**
 * DiLink 3.0 cluster activation (issue #215): with no cluster display, [ClusterProjectionManager]
 * asks the daemon to create one (auto_container 16 -> 35) and projects onto it; when the firmware
 * is unsupported or the display never appears, the old "no display" abort is kept and a sent
 * activation is undone with the compositor power-down. Setup follows
 * [ClusterProjectionNoDisplayToastTest].
 */
@RunWith(RobolectricTestRunner::class)
class ClusterProjectionActivationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var addedDisplayId: Int = -1

    @Before
    fun setUp() {
        ShadowWindowManagerGlobal.reset()
        ShadowWindowManagerImpl.reset()
        ShadowChoreographer.setPaused(true)
        ShadowSettings.setCanDrawOverlays(true)
        ShadowToast.reset()
        resetManagerState()
        prefs().edit().clear().commit()
        prefs().edit()
            .putBoolean(ClusterProjectionManager.KEY_DIRECT_PROJECTION, true)
            .putBoolean(ClusterProjectionManager.KEY_AUTO_CONTAINER, true)
            .commit()
    }

    @After
    fun tearDown() {
        resetManagerState()
        ShadowSettings.setCanDrawOverlays(false)
        ShadowToast.reset()
        if (addedDisplayId != -1) {
            ShadowDisplayManager.removeDisplay(addedDisplayId)
            addedDisplayId = -1
        }
        prefs().edit().clear().commit()
        val shadow = shadowOf(Looper.getMainLooper())
        shadow.runToEndOfTasks()
        shadow.idle()
    }

    @Test
    fun `unsupported firmware keeps the no-display abort and never touches the compositor`() {
        val helper = mockk<HelperClient>(relaxed = true)
        coEvery { helper.listDisplays() } returns primaryDisplayOnly()
        coEvery { helper.activateClusterDisplay() } returns HelperBinderProtocol.CLUSTER_ACTIVATION_UNSUPPORTED

        ClusterProjectionManager.setMode(context, ClusterMode.FULLSCREEN, helper, bootstrap())
        drain { ClusterProjectionManager.lastFailure != null }

        assertEquals("projection", ClusterProjectionManager.lastFailure)
        assertEquals(
            context.getString(R.string.cluster_no_display_for_output),
            ShadowToast.getTextOfLatestToast(),
        )
        coVerify(exactly = 1) { helper.activateClusterDisplay() }
        coVerify(exactly = 0) { helper.setClusterContainerMode(any()) }
        assertFalse(prefs().getBoolean(ClusterProjectionManager.KEY_COMPOSITOR_POWERED, true))
    }

    @Test
    fun `auto-container off never asks for an activation`() {
        prefs().edit().putBoolean(ClusterProjectionManager.KEY_AUTO_CONTAINER, false).commit()
        val helper = mockk<HelperClient>(relaxed = true)

        ClusterProjectionManager.setMode(context, ClusterMode.FULLSCREEN, helper, bootstrap())
        drain { ClusterProjectionManager.lastFailure != null }

        assertEquals("projection", ClusterProjectionManager.lastFailure)
        coVerify(exactly = 0) { helper.activateClusterDisplay() }
    }

    @Test
    fun `activated display becomes the projection target without a second power-up`() {
        val helper = mockk<HelperClient>(relaxed = true)
        coEvery { helper.listDisplays() } returns primaryDisplayOnly()
        coEvery { helper.activateClusterDisplay() } answers {
            // The container service creates the VirtualDisplay in reaction to sendInfo(35).
            addedDisplayId = ShadowDisplayManager.addDisplay("w1920dp-h720dp", "fission_bg_xdjaVirtualSurface")
            HelperBinderProtocol.CLUSTER_ACTIVATION_SENT
        }
        coEvery {
            helper.launchFreeform(any(), any(), any(), any(), any(), any(), any())
        } returns FreeformLaunchResult.OK

        ClusterProjectionManager.setMode(context, ClusterMode.FULLSCREEN, helper, bootstrap())
        drain {
            ClusterProjectionManager.lastFailure != null ||
                field("projectedPackage").get(ClusterProjectionManager) != null
        }

        assertEquals(null, ClusterProjectionManager.lastFailure)
        assertTrue(addedDisplayId > 0)
        coVerify(exactly = 1) {
            helper.launchFreeform(any(), addedDisplayId, any(), any(), any(), any(), any())
        }
        coVerify(exactly = 0) { helper.setClusterContainerMode(true) }
        assertTrue(prefs().getBoolean(ClusterProjectionManager.KEY_COMPOSITOR_POWERED, false))
    }

    @Test
    fun `sent activation without a display restores the native cluster`() {
        val helper = mockk<HelperClient>(relaxed = true)
        coEvery { helper.activateClusterDisplay() } returns HelperBinderProtocol.CLUSTER_ACTIVATION_SENT
        coEvery { helper.listDisplays() } returns primaryDisplayOnly()
        coEvery { helper.setClusterContainerMode(false) } returns true

        ClusterProjectionManager.setMode(context, ClusterMode.FULLSCREEN, helper, bootstrap())
        drain(advanceClock = true) { ClusterProjectionManager.lastFailure != null }

        assertEquals("projection", ClusterProjectionManager.lastFailure)
        coVerify(exactly = 1) { helper.setClusterContainerMode(false) }
        coVerify(exactly = 0) { helper.setClusterContainerMode(true) }
        assertFalse(prefs().getBoolean(ClusterProjectionManager.KEY_COMPOSITOR_POWERED, true))
        assertEquals(
            context.getString(R.string.cluster_no_display_for_output),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun `daemon listDisplays failure does not trigger cluster activation`() {
        val helper = mockk<HelperClient>(relaxed = true)
        coEvery { helper.listDisplays() } returns null
        coEvery { helper.activateClusterDisplay() } returns HelperBinderProtocol.CLUSTER_ACTIVATION_SENT

        ClusterProjectionManager.setMode(context, ClusterMode.FULLSCREEN, helper, bootstrap())
        drain(advanceClock = true) { ClusterProjectionManager.lastFailure != null }

        assertEquals("projection", ClusterProjectionManager.lastFailure)
        coVerify(exactly = 0) { helper.activateClusterDisplay() }
        coVerify(exactly = 0) { helper.setClusterContainerMode(any()) }
        assertFalse(prefs().contains(ClusterProjectionManager.KEY_COMPOSITOR_POWERED))
        assertFalse(prefs().getBoolean(ClusterProjectionManager.KEY_COMPOSITOR_POWERED, false))
    }

    @Test
    fun `empty display list without primary display 0 does not trigger cluster activation`() {
        val helper = mockk<HelperClient>(relaxed = true)
        coEvery { helper.listDisplays() } returns emptyList()
        coEvery { helper.activateClusterDisplay() } returns HelperBinderProtocol.CLUSTER_ACTIVATION_SENT

        ClusterProjectionManager.setMode(context, ClusterMode.FULLSCREEN, helper, bootstrap())
        drain(advanceClock = true) { ClusterProjectionManager.lastFailure != null }

        assertEquals("projection", ClusterProjectionManager.lastFailure)
        coVerify(exactly = 0) { helper.activateClusterDisplay() }
        coVerify(exactly = 0) { helper.setClusterContainerMode(any()) }
        assertFalse(prefs().contains(ClusterProjectionManager.KEY_COMPOSITOR_POWERED))
    }

    @Test
    fun `pre-existing fission display id 1 keeps daemon-only path without app-side fallback`() {
        addedDisplayId = ShadowDisplayManager.addDisplay(
            "w1920dp-h720dp",
            "fission_bg_xdjaVirtualSurface",
        )
        val helper = mockk<HelperClient>(relaxed = true)
        coEvery { helper.listDisplays() } returns listOf(
            DisplayDevice(
                id = addedDisplayId,
                name = "fission_bg_xdjaVirtualSurface",
                width = 1920,
                height = 720,
                densityDpi = 320,
                ownerPkg = "com.xdja.containerservice",
                ownerUid = 1000,
                flags = listOf("FLAG_PRESENTATION"),
            ),
        )
        coEvery {
            helper.launchFreeform(any(), any(), any(), any(), any(), any(), any())
        } returns FreeformLaunchResult.OK

        ClusterProjectionManager.setMode(context, ClusterMode.FULLSCREEN, helper, bootstrap())
        drain {
            ClusterProjectionManager.lastFailure != null ||
                field("projectedPackage").get(ClusterProjectionManager) != null
        }

        assertEquals(null, ClusterProjectionManager.lastFailure)
        coVerify(atLeast = 1) { helper.listDisplays() }
        coVerify(exactly = 0) { helper.activateClusterDisplay() }
        assertTrue(prefs().getBoolean(ClusterProjectionManager.KEY_DIRECT_FORCED, false))
    }

    private fun primaryDisplayOnly(): List<DisplayDevice> = listOf(
        DisplayDevice(
            id = 0,
            name = "Built-in Screen",
            width = 1920,
            height = 1080,
            densityDpi = 240,
            ownerPkg = null,
            ownerUid = 0,
            flags = listOf("FLAG_DEFAULT_DISPLAY"),
        ),
    )

    private fun bootstrap(): HelperBootstrap =
        mockk<HelperBootstrap>(relaxed = true).also { coEvery { it.ensureRunning() } returns true }

    private fun prefs() =
        context.getSharedPreferences(ClusterProjectionManager.PREFS_NAME, Context.MODE_PRIVATE)

    /** Runs the main looper until [done]; [advanceClock] also moves time on for the display wait. */
    private fun drain(advanceClock: Boolean = false, done: () -> Boolean) {
        val shadow = shadowOf(Looper.getMainLooper())
        val deadline = System.currentTimeMillis() + 20_000
        while (!done() && System.currentTimeMillis() < deadline) {
            if (advanceClock) shadow.idleFor(Duration.ofMillis(500)) else shadow.idle()
            if (!done()) Thread.sleep(10)
        }
        shadow.idle()
    }

    private fun resetManagerState() {
        listOf("directDeathWatchJob").forEach { name ->
            val f = field(name)
            (f.get(ClusterProjectionManager) as? Job)?.cancel()
            f.set(ClusterProjectionManager, null)
        }
        field("currentMode").set(ClusterProjectionManager, ClusterMode.OFF)
        field("lastFailure").set(ClusterProjectionManager, null)
        field("projectedPackage").set(ClusterProjectionManager, null)
        field("directDisplayId").set(ClusterProjectionManager, -1)
        field("remoteDisplayId").set(ClusterProjectionManager, -1)
        field("overlayView").set(ClusterProjectionManager, null)
        field("journal").set(ClusterProjectionManager, null)
        field("frame").set(ClusterProjectionManager, null)
        ClusterJournal::class.java.getDeclaredField("instance")
            .apply { isAccessible = true }
            .set(null, null)
    }

    private fun field(name: String) =
        ClusterProjectionManager::class.java.getDeclaredField(name).apply { isAccessible = true }
}
