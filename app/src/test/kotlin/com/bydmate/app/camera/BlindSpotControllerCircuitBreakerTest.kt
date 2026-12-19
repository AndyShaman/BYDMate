package com.bydmate.app.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.AVMCamera
import android.os.DeadObjectException
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.cluster.ClusterJournal
import com.bydmate.app.data.camera.CameraStateMonitor
import com.bydmate.app.data.push.FidPushChannel
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.diagnostics.TraceRecorder
import com.bydmate.app.helper.push.FidPushEvent
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * Regression tests for issue #552: once bmmcameraserver dies (`DeadObjectException` or vendor
 * event 1002 `server-died`) or fails to open 3 times in a row, the controller trips a session
 * circuit breaker so subsequent blinkers never crash-loop the camera daemon.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class BlindSpotControllerCircuitBreakerTest {

    @get:Rule val trace = TraceRecorder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = context.getSharedPreferences(BlindSpotPreferences.PREFS_NAME, Context.MODE_PRIVATE)
    private val helper: HelperClient = mockk(relaxed = true)
    private val nativeCamera = MutableStateFlow(false)
    private val monitor: CameraStateMonitor = mockk(relaxed = true) { every { active } returns nativeCamera }
    private val pushEvents = MutableSharedFlow<FidPushEvent>(extraBufferCapacity = 16)
    private val fidPush: FidPushChannel = mockk(relaxed = true) { every { events } returns pushEvents }
    private val scope = CoroutineScope(SupervisorJob())
    private lateinit var controller: BlindSpotController
    private val fed = mutableSetOf<TextureView>()

    @Volatile private var blink = BLINK_OFF
    @Volatile private var gear = GEAR_D

    @Before fun setUp() {
        prefs.edit().clear().putBoolean(BlindSpotPreferences.KEY_ENABLED, true).commit()
        AVMCamera.reset()
        coEvery { helper.readBatch(any()) } answers {
            listOf(0 to blink, 0 to java.lang.Float.floatToRawIntBits(40f), 0 to gear, 0 to 0, 0 to 0)
        }
        controller = BlindSpotController(
            context,
            BlindSpotPreferences(context),
            helper,
            ClusterJournal(context.getSharedPreferences("cluster_journal_test", Context.MODE_PRIVATE)),
            monitor,
            fidPush,
        )
        controller.start(scope)
        controller.onPollSnapshot(snapshot(speedKmh = 40, currentGear = GEAR_D))
    }

    private fun snapshot(speedKmh: Int, currentGear: Int): DiParsData = mockk {
        every { speed } returns speedKmh
        every { this@mockk.gear } returns currentGear
    }

    @After fun tearDown() {
        controller.stop()
        idle(Duration.ofMillis(10))
        scope.cancel()
        AVMCamera.reset()
    }

    private fun events() = trace.events().map { it.replace(ID, "").replace(SPACES, " ") }

    private fun openAttempts() = events().count { it.startsWith("camera open ") }

    private fun idle(step: Duration) = controller.idleWithCameraThread(step)

    private fun ticks(n: Int, feedFrames: Boolean = true) = repeat(n) {
        textureViews().forEach { view ->
            val listener = view.surfaceTextureListener ?: return@forEach
            if (fed.add(view)) listener.onSurfaceTextureAvailable(SurfaceTexture(0), 1280, 480)
            if (!feedFrames) return@forEach
            val texture = SurfaceTexture(0)
            listener.onSurfaceTextureUpdated(texture)
            listener.onSurfaceTextureUpdated(texture)
        }
        idle(TICK)
    }

    @Suppress("UNCHECKED_CAST")
    private fun textureViews(): List<TextureView> {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        val roots = global.getDeclaredField("mViews").apply { isAccessible = true }.get(instance) as List<View>
        return roots.flatMap { findTextures(it) }
    }

    private fun findTextures(view: View): List<TextureView> = when (view) {
        is TextureView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { findTextures(view.getChildAt(it)) }
        else -> emptyList()
    }

    @Test fun `issue 552 - DeadObjectException on open trips circuit breaker across fresh blinkers`() {
        AVMCamera.openError = DeadObjectException("bmmcameraserver died")

        blink = BLINK_LEFT
        ticks(WARM_TICKS)
        assertEquals(1, openAttempts())

        blink = BLINK_OFF
        ticks(OFF_WAIT_TICKS)

        blink = BLINK_LEFT
        ticks(WARM_TICKS)

        blink = BLINK_OFF
        ticks(OFF_WAIT_TICKS)

        blink = BLINK_RIGHT
        ticks(WARM_TICKS)

        assertEquals(1, openAttempts())
    }

    @Test fun `issue 552 - vendor server-died event 1002 trips circuit breaker`() {
        blink = BLINK_LEFT
        ticks(WARM_TICKS, feedFrames = true)
        assertEquals(1, openAttempts())

        val cam = AVMCamera.last
        assertNotNull(cam)
        cam!!.fire(SERVER_DIED_EVENT)

        // Stop feeding frames so the stall timeout triggers teardown.
        ticks(STALL_TICKS, feedFrames = false)

        blink = BLINK_OFF
        ticks(OFF_WAIT_TICKS, feedFrames = false)

        blink = BLINK_LEFT
        ticks(WARM_TICKS, feedFrames = true)

        assertEquals(1, openAttempts())
    }

    @Test fun `issue 552 - three consecutive open failures trip session circuit breaker`() {
        AVMCamera.openError = RuntimeException("vendor busy")

        repeat(4) {
            blink = BLINK_LEFT
            ticks(WARM_TICKS)
            blink = BLINK_OFF
            ticks(OFF_WAIT_TICKS)
        }

        assertEquals(3, openAttempts())
    }

    @Test fun `r1 f1 - server-died 1002 followed by reverse then drive still blocks next blinker`() {
        blink = BLINK_LEFT
        ticks(WARM_TICKS, feedFrames = true)
        assertEquals(1, openAttempts())

        AVMCamera.last!!.fire(SERVER_DIED_EVENT)
        gear = GEAR_R
        ticks(3, feedFrames = false)

        gear = GEAR_D
        blink = BLINK_OFF
        ticks(OFF_WAIT_TICKS, feedFrames = false)

        blink = BLINK_LEFT
        ticks(WARM_TICKS, feedFrames = true)

        assertEquals(1, openAttempts())
    }

    @Test fun `r1 f1 - hal-died 1010 followed by cooldown teardown still blocks next blinker`() {
        blink = BLINK_LEFT
        ticks(WARM_TICKS, feedFrames = true)
        assertEquals(1, openAttempts())

        AVMCamera.last!!.fire(HAL_DIED_EVENT)
        blink = BLINK_OFF
        ticks(COOL_DOWN_TICKS, feedFrames = false)

        blink = BLINK_LEFT
        ticks(WARM_TICKS, feedFrames = true)

        assertEquals(1, openAttempts())
    }

    @Test fun `r1 f2 - cancelling fast loop during 3rd open failure teardown still trips circuit breaker`() {
        AVMCamera.openError = RuntimeException("vendor busy")
        val reverseSnapshot = snapshot(speedKmh = 0, currentGear = GEAR_R)
        val driveSnapshot = snapshot(speedKmh = 40, currentGear = GEAR_D)

        repeat(2) {
            blink = BLINK_LEFT
            ticks(WARM_TICKS)
            blink = BLINK_OFF
            ticks(OFF_WAIT_TICKS)
        }
        assertEquals(2, openAttempts())

        AVMCamera.onOpenAttempt = {
            Handler(Looper.getMainLooper()).postAtFrontOfQueue {
                controller.onPollSnapshot(reverseSnapshot)
            }
        }
        blink = BLINK_LEFT
        ticks(WARM_TICKS)
        AVMCamera.onOpenAttempt = null
        assertEquals(3, openAttempts())

        controller.onPollSnapshot(driveSnapshot)
        blink = BLINK_OFF
        ticks(OFF_WAIT_TICKS)
        blink = BLINK_LEFT
        ticks(WARM_TICKS)

        assertEquals(3, openAttempts())
    }

    @Test fun `r1 f3 - DeadObjectException during close trips circuit breaker for subsequent blinkers`() {
        blink = BLINK_LEFT
        ticks(WARM_TICKS, feedFrames = true)
        assertEquals(1, openAttempts())

        AVMCamera.stopError = DeadObjectException("bmmcameraserver died in stopPreview")
        gear = GEAR_R
        ticks(3, feedFrames = false)

        AVMCamera.stopError = null
        gear = GEAR_D
        blink = BLINK_OFF
        ticks(OFF_WAIT_TICKS, feedFrames = false)

        blink = BLINK_LEFT
        ticks(WARM_TICKS, feedFrames = true)

        assertEquals(1, openAttempts())
    }

    @Test fun `r1 - valid frame resets consecutive open failure count`() {
        AVMCamera.openError = RuntimeException("transient")
        repeat(2) {
            blink = BLINK_LEFT
            ticks(WARM_TICKS)
            blink = BLINK_OFF
            ticks(OFF_WAIT_TICKS)
        }
        assertEquals(2, openAttempts())

        AVMCamera.openError = null
        blink = BLINK_LEFT
        ticks(WARM_TICKS, feedFrames = true)
        assertEquals(3, openAttempts())

        blink = BLINK_OFF
        ticks(COOL_DOWN_TICKS, feedFrames = false)

        AVMCamera.openError = RuntimeException("transient")
        repeat(2) {
            blink = BLINK_LEFT
            ticks(WARM_TICKS)
            blink = BLINK_OFF
            ticks(OFF_WAIT_TICKS)
        }
        assertEquals(5, openAttempts())
    }

    @Test fun `r2 p1-1 - cancelling fast loop after successful open still closes camera`() {
        val reverseSnapshot = snapshot(speedKmh = 0, currentGear = GEAR_R)
        AVMCamera.openError = null
        AVMCamera.onOpenAttempt = {
            Handler(Looper.getMainLooper()).postAtFrontOfQueue {
                controller.onPollSnapshot(reverseSnapshot)
            }
        }

        blink = BLINK_LEFT
        ticks(WARM_TICKS, feedFrames = false)
        AVMCamera.onOpenAttempt = null

        assertEquals(1, AVMCamera.openCalls)
        assertTrue(
            "expected opened camera to be closed, closeCalls=${AVMCamera.closeCalls}",
            AVMCamera.closeCalls >= 1,
        )
        assertTrue(
            "expected camera close trace event, got ${events()}",
            events().any { it.startsWith("camera close ") },
        )
    }

    private companion object {
        const val BLINK_OFF = 1
        const val BLINK_LEFT = 2
        const val BLINK_RIGHT = 4
        const val GEAR_R = 2
        const val GEAR_D = 4
        const val SERVER_DIED_EVENT = 1002
        const val HAL_DIED_EVENT = 1010
        val ID = Regex(" #\\d+")
        val SPACES = Regex(" +")
        val TICK: Duration = Duration.ofMillis(150)
        const val WARM_TICKS = 6
        /** > 1.5 s frame stall timeout so the shown window triggers teardown. */
        const val STALL_TICKS = 15
        /** > 5 s so the loop clears the signal and passes RETRY_DELAY_MS (3 s). */
        const val OFF_WAIT_TICKS = 35
        /** 11.25 s > 10 s COOL_DOWN_MS so normal cooldown tears down the camera. */
        const val COOL_DOWN_TICKS = 75
    }
}
