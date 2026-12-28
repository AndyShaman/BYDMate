package com.bydmate.app.navdata

import android.view.accessibility.AccessibilityNodeInfo
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@Suppress("DEPRECATION") // recycle() is the pooling contract asserted in these tests
@RunWith(RobolectricTestRunner::class)
class NavA11yExtractorTest {

    @Before fun setUp() = NavA11yExtractor.resetForTest()

    @After fun tearDown() = NavA11yExtractor.resetForTest()

    @Test fun `null root is not navigator`() {
        assertEquals(NavA11yExtractor.ReadResult.NotNavigator, NavA11yExtractor.read(null))
    }

    @Test fun `foreign package is not navigator`() {
        val node = AccessibilityNodeInfo.obtain()
        node.packageName = "com.android.launcher"
        assertEquals(NavA11yExtractor.ReadResult.NotNavigator, NavA11yExtractor.read(node))
    }

    @Test fun `navigator package without guidance widgets is no-guidance`() {
        val node = AccessibilityNodeInfo.obtain()
        node.packageName = "ru.yandex.yandexnavi"
        assertEquals(NavA11yExtractor.ReadResult.NoGuidance(hasGuidanceWidgets = false), NavA11yExtractor.read(node))
    }

    @Test fun `maps package without guidance widgets is no-guidance`() {
        val node = AccessibilityNodeInfo.obtain()
        node.packageName = "ru.yandex.yandexmaps"
        assertEquals(NavA11yExtractor.ReadResult.NoGuidance(hasGuidanceWidgets = false), NavA11yExtractor.read(node))
    }

    @Test fun `a vocabulary value is kept, anything else is a star with its length`() {
        assertEquals("\"налево\" len=6", NavA11yExtractor.maskValue("налево"))
        assertEquals("\"Поверните направо\" len=17", NavA11yExtractor.maskValue("Поверните направо"))
        assertEquals("\">>>\" len=3", NavA11yExtractor.maskValue(">>>"))
        assertEquals("* len=22", NavA11yExtractor.maskValue("налево на Ленина улицу"))
        assertEquals("* len=3", NavA11yExtractor.maskValue("300"))
        assertEquals("* len=0", NavA11yExtractor.maskValue(""))
    }

    @Test fun `node facts list only present fields, masked, with the short id and class`() {
        val facts = NavA11yExtractor.NodeFacts(
            viewId = "ru.yandex.yandexnavi:id/image_maneuverballoon_maneuver",
            className = "android.widget.ImageView",
            fields = listOf("text" to null, "desc" to "Тверская улица", "state" to "налево", "hint" to null),
            drawingOrder = 3, selected = false, checked = true, extrasKeys = listOf("b.key", "a.key"),
        )
        assertEquals(
            "{id=image_maneuverballoon_maneuver cls=ImageView desc=* len=14 state=\"налево\" len=6 " +
                "order=3 sel=false chk=true extras=[a.key,b.key]}",
            NavA11yExtractor.formatNode(facts),
        )
    }

    @Test fun `free-drive gate short-circuit performs at most 5 IPCs and never queries auxiliary fields`() {
        val queried = mutableListOf<String>()
        val root = mockk<AccessibilityNodeInfo>(relaxed = true) {
            every { packageName } returns PKG
            every { findAccessibilityNodeInfosByViewId(any()) } answers {
                queried += firstArg<String>().substringAfter(":id/")
                emptyList()
            }
        }
        val res = NavA11yExtractor.read(root)
        assertEquals(NavA11yExtractor.ReadResult.NoGuidance(hasGuidanceWidgets = false), res)
        assertEquals(5, queried.size)
        assertFalse("exit_number_text" in queried)
        assertFalse("text_maneuverballoon_metrics" in queried)
        assertFalse("status_panel_text" in queried)
        assertFalse("textview_eta_time" in queried)
        assertFalse("textview_eta_distance" in queried)
        assertFalse("text_speedlimit" in queried)
    }

    @Test fun `blank guidance widgets return NoGuidance with hasGuidanceWidgets true and recycle every node (#199)`() {
        val blankManeuver = mockk<AccessibilityNodeInfo>(relaxed = true) {
            every { contentDescription } returns ""
        }
        val blankDist = mockk<AccessibilityNodeInfo>(relaxed = true) {
            every { text } returns ""
        }
        val queried = mutableListOf<String>()
        val root = mockk<AccessibilityNodeInfo>(relaxed = true) {
            every { packageName } returns PKG
            every { findAccessibilityNodeInfosByViewId(any()) } answers {
                val id = firstArg<String>().substringAfter(":id/")
                queried += id
                when (id) {
                    "image_maneuverballoon_maneuver" -> listOf(blankManeuver)
                    "text_maneuverballoon_distance" -> listOf(blankDist)
                    else -> emptyList()
                }
            }
        }
        val res = NavA11yExtractor.read(root)
        assertEquals(NavA11yExtractor.ReadResult.NoGuidance(hasGuidanceWidgets = true), res)
        assertEquals(5, queried.size)
        verify(exactly = 1) { blankManeuver.recycle() }
        verify(exactly = 1) { blankDist.recycle() }
    }

    @Test fun `second layout drops exitNumber, probes second layout first on subsequent reads, and recycles nodes`() {
        val issued = mutableListOf<AccessibilityNodeInfo>()
        fun makeRoot(queried: MutableList<String>): AccessibilityNodeInfo = mockk(relaxed = true) {
            every { packageName } returns PKG
            every { findAccessibilityNodeInfosByViewId(any()) } answers {
                val id = firstArg<String>().substringAfter(":id/")
                queried += id
                when (id) {
                    "exit_number_text" -> listOf(textNode("2").also { issued += it })
                    "next_maneuver_image" -> listOf(descNode("Поверните направо").also { issued += it })
                    "next_maneuver_distance_value" -> listOf(textNode("400").also { issued += it })
                    "next_maneuver_distance_unit" -> listOf(textNode("м").also { issued += it })
                    else -> emptyList()
                }
            }
        }

        val firstQueries = mutableListOf<String>()
        val first = NavA11yExtractor.read(makeRoot(firstQueries)) as NavA11yExtractor.ReadResult.Guidance
        assertEquals(400, first.data.distanceMeters)
        assertFalse("exitNumber must be dropped on second layout", first.data.maneuverRaw.startsWith("exit:"))
        assertFalse("exit_number_text" in firstQueries)

        // Subsequent read starts with second-layout gate IDs and skips balloon gate queries
        val secondQueries = mutableListOf<String>()
        val second = NavA11yExtractor.read(makeRoot(secondQueries)) as NavA11yExtractor.ReadResult.Guidance
        assertEquals(400, second.data.distanceMeters)
        assertEquals("next_maneuver_image", secondQueries[0])
        assertEquals("next_maneuver_distance_value", secondQueries[1])
        assertFalse("image_maneuverballoon_maneuver" in secondQueries)
        assertFalse("text_maneuverballoon_distance" in secondQueries)
        assertFalse("exit_number_text" in secondQueries)
        issued.forEach { verify(exactly = 1) { it.recycle() } }
    }

    @Test fun `undescribed maneuver node does not issue a duplicate maneuver IPC (#325)`() {
        val maneuverNode = mockk<AccessibilityNodeInfo>(relaxed = true) {
            every { contentDescription } returns null
        }
        val distNode = textNode("150")
        val queries = mutableListOf<String>()
        val root = mockk<AccessibilityNodeInfo>(relaxed = true) {
            every { packageName } returns PKG
            every { findAccessibilityNodeInfosByViewId(any()) } answers {
                val id = firstArg<String>().substringAfter(":id/")
                queries += id
                when (id) {
                    "image_maneuverballoon_maneuver" -> listOf(maneuverNode)
                    "text_maneuverballoon_distance" -> listOf(distNode)
                    else -> emptyList()
                }
            }
        }
        val res = NavA11yExtractor.read(root) as NavA11yExtractor.ReadResult.Guidance
        assertTrue(res.data.maneuverUndescribed)
        assertEquals(1, queries.count { it == "image_maneuverballoon_maneuver" })
        verify(exactly = 1) { maneuverNode.recycle() }
        verify(exactly = 1) { distNode.recycle() }
    }

    private fun textNode(value: String): AccessibilityNodeInfo = mockk(relaxed = true) {
        every { text } returns value
        every { contentDescription } returns null
    }

    private fun descNode(value: String): AccessibilityNodeInfo = mockk(relaxed = true) {
        every { contentDescription } returns value
        every { text } returns null
    }

    private companion object {
        const val PKG = "ru.yandex.yandexnavi"
    }
}
