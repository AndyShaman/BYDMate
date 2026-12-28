package com.bydmate.app.navdata

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.bydmate.app.cluster.SteeringWheelKeyService
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Adaptive free-drive debounce: relaxes 500 ms -> 2000 ms on consecutive empty free-drive reads
 *  and snaps back to 500 ms on TYPE_WINDOW_STATE_CHANGED, Guidance, or NoGuidance(hasWidgets=true). */
@RunWith(RobolectricTestRunner::class)
class NavA11yFeedAdaptiveDebounceTest {

    private var now = 100_000L
    private var rootReads = 0

    @Before fun setUp() {
        NavGuidanceHub.reset()
        NavA11yExtractor.resetForTest()
        NavA11yFeed.enabled = false
        NavA11yFeed.clock = { now }
        NavA11yFeed.enabled = true
        NavA11yFeed.lastProcessMs = 0L
        rootReads = 0
    }

    @After fun tearDown() {
        NavA11yFeed.enabled = false
        NavA11yFeed.clock = System::currentTimeMillis
        NavA11yExtractor.resetForTest()
        NavGuidanceHub.reset()
    }

    @Test fun `relaxes debounce to 2000 ms after consecutive empty free-drive reads`() {
        val svc = service { emptyRoot() }
        // Read 1 at t=100_000 -> streak 1 (still 500 ms)
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(1, rootReads)
        assertEquals(NavA11yFeed.DEBOUNCE_MS, NavA11yFeed.currentDebounceMs(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED))

        // Read 2 at t=100_500 -> streak 2 -> relaxed to 2000 ms
        now += 500L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(2, rootReads)
        assertEquals(NavA11yFeed.FREE_DRIVE_DEBOUNCE_MS, NavA11yFeed.currentDebounceMs(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED))

        // At +500 ms, +1000 ms, +1500 ms: blocked by 2000 ms debounce
        now += 500L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        now += 500L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        now += 500L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(2, rootReads)

        // At +2000 ms: passes
        now += 500L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(3, rootReads)
    }

    @Test fun `snaps back to 500 ms immediately on TYPE_WINDOW_STATE_CHANGED`() {
        val svc = service { emptyRoot() }
        relaxToFreeDrive(svc)
        assertEquals(NavA11yFeed.FREE_DRIVE_DEBOUNCE_MS, NavA11yFeed.currentDebounceMs(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED))

        // 500 ms after the last read, TYPE_WINDOW_STATE_CHANGED bypasses 2000 ms and resets streak
        now += 500L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        assertEquals(3, rootReads)
        assertEquals(NavA11yFeed.DEBOUNCE_MS, NavA11yFeed.currentDebounceMs(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED))

        // Following CONTENT_CHANGED 500 ms later also passes at 500 ms
        now += 500L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(4, rootReads)
    }

    @Test fun `snaps back to 500 ms on Guidance read`() {
        var mode = 0 // 0=empty, 1=guidance
        val svc = service { if (mode == 0) emptyRoot() else guidanceRoot() }
        relaxToFreeDrive(svc)

        mode = 1
        now += 2_000L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(3, rootReads)
        assertTrue(NavGuidanceHub.isActiveNow())
        assertEquals(NavA11yFeed.DEBOUNCE_MS, NavA11yFeed.currentDebounceMs(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED))

        // Next read passes after 500 ms
        now += 500L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(4, rootReads)
    }

    @Test fun `snaps back to 500 ms on NoGuidance with widgets present (#199)`() {
        var mode = 0 // 0=empty, 1=blank widgets
        val svc = service { if (mode == 0) emptyRoot() else blankWidgetsRoot() }
        relaxToFreeDrive(svc)

        mode = 1
        now += 2_000L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(3, rootReads)
        assertEquals(NavA11yFeed.DEBOUNCE_MS, NavA11yFeed.currentDebounceMs(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED))

        // Next read passes after 500 ms
        now += 500L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(4, rootReads)
    }

    private fun relaxToFreeDrive(svc: SteeringWheelKeyService) {
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        now += 500L
        fire(svc, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(2, rootReads)
    }

    private fun fire(svc: SteeringWheelKeyService, eventType: Int) {
        val event = mockk<AccessibilityEvent>(relaxed = true)
        every { event.packageName } returns PKG
        every { event.eventType } returns eventType
        NavA11yFeed.onEvent(svc, event)
    }

    private fun service(makeRoot: () -> AccessibilityNodeInfo): SteeringWheelKeyService =
        mockk {
            every { findNavigatorRoot() } answers {
                rootReads++
                makeRoot()
            }
        }

    private fun emptyRoot(): AccessibilityNodeInfo = mockk(relaxed = true) {
        every { packageName } returns PKG
        every { findAccessibilityNodeInfosByViewId(any()) } returns emptyList()
    }

    private fun blankWidgetsRoot(): AccessibilityNodeInfo = emptyRoot().also { root ->
        every { root.findAccessibilityNodeInfosByViewId("$PKG:id/text_maneuverballoon_distance") } returns
            listOf(mockk(relaxed = true) { every { text } returns "" })
    }

    private fun guidanceRoot(): AccessibilityNodeInfo = emptyRoot().also { root ->
        every { root.findAccessibilityNodeInfosByViewId("$PKG:id/text_maneuverballoon_distance") } returns
            listOf(mockk(relaxed = true) { every { text } returns "300" })
        every { root.findAccessibilityNodeInfosByViewId("$PKG:id/text_maneuverballoon_metrics") } returns
            listOf(mockk(relaxed = true) { every { text } returns "м" })
    }

    private companion object {
        const val PKG = "ru.yandex.yandexnavi"
    }
}
