package com.bydmate.app.camera

import android.hardware.AVMCamera
import android.os.DeadObjectException
import android.view.Surface
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression tests for issue #552 (Leopard 8 / DiLink 5.1):
 * - cars with native ADS/MDC AVM (`supplier:mdc`) must skip BMM discovery and journal vendor props
 * - camera ids >= 1000 (e.g. `pano_h = 10000`) overflow bmmcameraserver and must be rejected
 * - firmware tag sweep must never claim cabin cameras (`dms`, `ims`)
 */
class AvmCameraProbeLeopard8Test {

    @Before fun setUp() {
        AVMCamera.reset()
        FakeBmm.reset()
    }

    @After fun tearDown() {
        AVMCamera.reset()
        FakeBmm.reset()
    }

    private fun loadFixtureProps(): Map<String, String> {
        val stream = checkNotNull(
            javaClass.classLoader?.getResourceAsStream(FIXTURE_PATH),
        ) { "missing fixture $FIXTURE_PATH" }
        return stream.bufferedReader().readLines()
            .filter { it.startsWith("vendor.vehicle.config.") && it.contains("=") }
            .associate { line ->
                val (key, value) = line.split("=", limit = 2)
                key.trim() to value.trim()
            }
    }

    private fun probeWith(props: Map<String, String>) = AvmCameraProbe(
        classLookup = { name, _ ->
            if (name == "android.hardware.BmmCameraInfo") FakeBmm::class.java
            else Class.forName(name)
        },
        systemProperty = { key -> props[key] ?: "" },
    )

    @Test fun `issue 552 - Leopard 8 MDC AVM skips BMM discovery and logs vendor props`() {
        val props = loadFixtureProps()
        val camSort = checkNotNull(props[PROP_CAM_SORT])
        val avmInfo = checkNotNull(props[PROP_CAM_INFO_AVM])
        assertTrue(camSort.contains("pano_h:10000"))
        assertTrue(avmInfo.contains("supplier:mdc"))

        FakeBmm.count = 6
        FakeBmm.validTags = "rear_v1;dms;nvs;ims;rear;pano_h"
        FakeBmm.ids = mapOf(
            "pano_h" to 10000,
            "dms" to 3,
            "rear" to 0,
        )

        val probe = probeWith(props)
        assertFalse(probe.discover())
        assertEquals(-1, probe.cameraId)
        assertNull(probe.cameraTag)
        assertTrue(
            probe.discoverJournal.toString(),
            probe.discoverJournal.contains("$PROP_CAM_SORT=$camSort"),
        )
        assertTrue(
            probe.discoverJournal.toString(),
            probe.discoverJournal.contains("$PROP_CAM_INFO_AVM=$avmInfo"),
        )
    }

    @Test fun `issue 552 - camera id gt or eq 1000 is rejected and discovery falls through to safe id`() {
        FakeBmm.count = 2
        FakeBmm.validTags = "pano_h;pano_l"
        FakeBmm.ids = mapOf("pano_h" to 10000, "pano_l" to 2)

        val fallthrough = probeWith(emptyMap())
        assertTrue(fallthrough.discover())
        assertEquals(2, fallthrough.cameraId)
        assertEquals("pano_l", fallthrough.cameraTag)

        FakeBmm.ids = mapOf("pano_h" to 1000)
        val atBoundary = probeWith(emptyMap())
        assertFalse(atBoundary.discover())
        assertEquals(-1, atBoundary.cameraId)

        FakeBmm.ids = mapOf("pano_h" to 999)
        val belowBoundary = probeWith(emptyMap())
        assertTrue(belowBoundary.discover())
        assertEquals(999, belowBoundary.cameraId)
    }

    @Test fun `issue 552 - firmware tag sweep never claims dms or ims cabin cameras`() {
        FakeBmm.count = 3
        FakeBmm.validTags = "dms;ims;apa_side"
        FakeBmm.ids = mapOf("pano_h" to 10000, "dms" to 3, "ims" to 1, "apa_side" to 4)

        val withApa = probeWith(emptyMap())
        assertTrue(withApa.discover())
        assertEquals(4, withApa.cameraId)
        assertEquals("apa_side", withApa.cameraTag)

        FakeBmm.count = 2
        FakeBmm.validTags = "dms;ims"
        FakeBmm.ids = mapOf("dms" to 3, "ims" to 1)

        val onlyCabin = probeWith(emptyMap())
        assertFalse(onlyCabin.discover())
        assertEquals(-1, onlyCabin.cameraId)
    }

    @Test fun `r1 - unprefixed vehicle_config camInfo_avm with mixed case Supplier MDC skips BMM lookup`() {
        val props = mapOf("vehicle.config.camInfo.avm" to "Supplier:MDC;resolution:3840x2160;")
        val probe = AvmCameraProbe(
            classLookup = { _, _ -> throw AssertionError("must not load BmmCameraInfo on MDC") },
            systemProperty = { key -> props[key] ?: "" },
        )

        assertFalse(probe.discover())
        assertTrue(probe.mdcAvm)
        assertEquals(-1, probe.cameraId)
    }

    @Test fun `r2 p1-2 - DeadObjectException during close on reopen aborts second open`() {
        FakeBmm.count = 1
        FakeBmm.validTags = "pano_h"
        FakeBmm.ids = mapOf("pano_h" to 1)
        val surface = mockk<Surface>(relaxed = true)
        val probe = probeWith(emptyMap())

        assertTrue(probe.discover())
        assertTrue(probe.openWarm(mapOf(0 to surface)))
        assertEquals(1, AVMCamera.openCalls)

        AVMCamera.stopError = DeadObjectException("bmmcameraserver died on reopen")
        assertFalse(probe.openWarm(mapOf(0 to surface)))
        assertTrue(probe.daemonDied)
        assertEquals(1, AVMCamera.openCalls)
    }

    @Test fun `r2 p2-1 - DeadObjectException in setProbeSurface attach and detach latches daemonDied`() {
        FakeBmm.count = 1
        FakeBmm.validTags = "pano_h"
        FakeBmm.ids = mapOf("pano_h" to 1)
        val surface = mockk<Surface>(relaxed = true)
        val probeSurface = mockk<Surface>(relaxed = true)

        val attachProbe = probeWith(emptyMap())
        assertTrue(attachProbe.discover())
        assertTrue(attachProbe.openWarm(mapOf(0 to surface)))
        AVMCamera.addPreviewError = DeadObjectException("died on addPreviewSurface")
        assertFalse(attachProbe.setProbeSurface(3, probeSurface, attach = true))
        assertTrue(attachProbe.daemonDied)

        AVMCamera.reset()

        val detachProbe = probeWith(emptyMap())
        assertTrue(detachProbe.discover())
        assertTrue(detachProbe.openWarm(mapOf(0 to surface)))
        assertTrue(detachProbe.setProbeSurface(3, probeSurface, attach = true))
        AVMCamera.rmPreviewError = DeadObjectException("died on rmPreviewSurface")
        detachProbe.setProbeSurface(3, probeSurface, attach = false)
        assertTrue(detachProbe.daemonDied)
    }

    private companion object {
        const val FIXTURE_PATH = "native-stack-fixtures/blindspot-552-leopard8-pano10000.txt"
        const val PROP_CAM_SORT = "vendor.vehicle.config.cam_sort"
        const val PROP_CAM_INFO_AVM = "vendor.vehicle.config.camInfo.avm"
    }
}

/** Configurable BmmCameraInfo stand-in for Leopard 8 discovery tests. */
@Suppress("UnusedParameter", "FunctionOnlyReturningConstant")
private object FakeBmm {
    var count: Int = 0
    var validTags: String = ""
    var ids: Map<String, Int> = emptyMap()

    fun reset() {
        count = 0
        validTags = ""
        ids = emptyMap()
    }

    @JvmStatic fun getCameraNumbers(): Int = count

    @JvmStatic fun getValidCameraTag(): String = validTags

    @JvmStatic fun getCameraId(tag: String): Int = ids[tag] ?: -1

    @JvmStatic fun getDefaultPreviewWidth(id: Int): Int = 1280

    @JvmStatic fun getDefaultPreviewHeight(id: Int): Int = 720
}
