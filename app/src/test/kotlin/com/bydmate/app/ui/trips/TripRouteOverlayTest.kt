package com.bydmate.app.ui.trips

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.RectF
import android.view.MotionEvent
import com.bydmate.app.ui.theme.DarkBydColors
import com.bydmate.app.ui.theme.LightBydColors
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.Projection
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TripRouteOverlayTest {

    private class CountingCanvas : Canvas() {
        var drawLines = 0
        var drawPaths = 0
        var drawBitmaps = 0

        override fun drawLine(startX: Float, startY: Float, stopX: Float, stopY: Float, paint: Paint) {
            drawLines++
        }

        override fun drawPath(path: Path, paint: Paint) {
            drawPaths++
        }

        override fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) {
            drawBitmaps++
        }

        override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
            // Ignored in draw count assertions
        }

        override fun drawRoundRect(rect: RectF, rx: Float, ry: Float, paint: Paint) {
            // Ignored in draw count assertions
        }

        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            // Ignored in draw count assertions
        }
    }

    private fun sampleTrack(n: Int = 2_000): Pair<List<GeoPoint>, IntArray> {
        val pts = List(n) { i ->
            GeoPoint(53.90 + i * 0.00005, 27.56 + i * 0.00002)
        }
        val colors = IntArray(n) { i ->
            if (i < n / 2) 0xFF4ADE80.toInt() else 0xFFF97316.toInt()
        }
        return pts to colors
    }

    private fun countingProjection(
        zoom: Double = 13.0,
        size: Pair<Int, Int> = 1280 to 720,
        center: GeoPoint = GeoPoint(53.95, 27.58),
        orientation: Float = 0f,
        counter: AtomicInteger = AtomicInteger(0),
    ): Projection = object : Projection(zoom, size.first, size.second, center, orientation, true, true, 0, 0) {
        override fun toPixels(pIn: org.osmdroid.api.IGeoPoint?, reuse: Point?): Point {
            counter.incrementAndGet()
            return super.toPixels(pIn, reuse)
        }
    }

    @Test
    fun `cursor-only Play frames reuse cached static bitmap without rebuilding track or calling drawLine`() {
        val (pts, colors) = sampleTrack(5_000)
        val overlay = TripRouteOverlay(2.0f, 1.0f, DarkBydColors).apply {
            geoPoints = pts
            this.colors = colors
            maxSpeedIndex = 1000
            speedLabel = "90 km/h"
            maxRegenIndex = 2000
            regenLabel = "15 kW"
        }
        val toPixels = AtomicInteger(0)
        val projection = countingProjection(counter = toPixels)
        val mapView = mockk<MapView>(relaxed = true)
        every { mapView.projection } returns projection
        val canvas = CountingCanvas()

        // First draw builds static bitmap
        overlay.cursor = 0
        overlay.draw(canvas, mapView, false)
        assertEquals(1, overlay.staticRenderCount)
        assertEquals(1, canvas.drawBitmaps)
        assertEquals(0, canvas.drawLines)
        val initialBitmap = overlay.cachedBitmapForTest
        assertNotNull(initialBitmap)

        // 20 cursor-only frames: zero static rebuilds, zero drawLine, <= 3 toPixels per frame
        toPixels.set(0)
        canvas.drawBitmaps = 0
        canvas.drawLines = 0
        for (i in 1..20) {
            overlay.cursor = i * 200
            overlay.draw(canvas, mapView, false)
        }
        assertEquals("Cursor moves must never rebuild static track", 1, overlay.staticRenderCount)
        assertEquals(20, canvas.drawBitmaps)
        assertEquals(0, canvas.drawLines)
        assertTrue("Expected <= 60 toPixels for 20 cursor moves, got ${toPixels.get()}", toPixels.get() <= 60)
        assertSame(initialBitmap, overlay.cachedBitmapForTest)

        // Same cursor redrawn again: 0 toPixels
        toPixels.set(0)
        overlay.draw(canvas, mapView, false)
        assertEquals("Redraw with identical cursor and camera must do 0 toPixels", 0, toPixels.get())

        overlay.onDetach(mapView)
    }

    @Test
    fun `cache invalidates on theme, fontScale, range, colors, and label changes while reusing bitmap`() {
        val (pts, colors) = sampleTrack(500)
        val overlay = TripRouteOverlay(2.0f, 1.0f, DarkBydColors).apply {
            geoPoints = pts
            this.colors = colors
            maxSpeedIndex = 100
            speedLabel = "80 km/h"
            maxRegenIndex = 200
            regenLabel = "12 kW"
        }
        val mapView = mockk<MapView>(relaxed = true)
        every { mapView.projection } returns countingProjection()
        val canvas = CountingCanvas()

        overlay.draw(canvas, mapView, false)
        assertEquals(1, overlay.staticRenderCount)
        val firstBitmap = overlay.cachedBitmapForTest!!

        overlay.applyTheme(LightBydColors, 1.0f)
        overlay.draw(canvas, mapView, false)
        assertEquals(2, overlay.staticRenderCount)
        assertSame("Same viewport size must reuse Bitmap instance", firstBitmap, overlay.cachedBitmapForTest)

        overlay.applyTheme(LightBydColors, 1.3f)
        overlay.draw(canvas, mapView, false)
        assertEquals(3, overlay.staticRenderCount)

        overlay.rangeMode = true
        overlay.range = 50..250
        overlay.draw(canvas, mapView, false)
        assertEquals(4, overlay.staticRenderCount)

        overlay.colors = IntArray(pts.size) { 0xFF3B82F6.toInt() }
        overlay.draw(canvas, mapView, false)
        assertEquals(5, overlay.staticRenderCount)

        overlay.speedLabel = "95 km/h"
        overlay.draw(canvas, mapView, false)
        assertEquals(6, overlay.staticRenderCount)

        overlay.onDetach(mapView)
    }

    @Test
    fun `cache invalidates on camera and viewport size changes and recycles bitmap on detach`() {
        val (pts, colors) = sampleTrack(500)
        val overlay = TripRouteOverlay(2.0f, 1.0f, DarkBydColors).apply {
            geoPoints = pts
            this.colors = colors
        }
        var currentProj = countingProjection()
        val mapView = mockk<MapView>(relaxed = true)
        every { mapView.projection } answers { currentProj }
        val canvas = CountingCanvas()

        overlay.draw(canvas, mapView, false)
        assertEquals(1, overlay.staticRenderCount)
        val firstBitmap = overlay.cachedBitmapForTest!!

        // Active camera moves draw directly without thrashing the offscreen bitmap
        currentProj = countingProjection(zoom = 14.0)
        overlay.draw(canvas, mapView, false)
        assertEquals(1, overlay.directRenderCount)

        currentProj = countingProjection(zoom = 14.0, center = GeoPoint(53.96, 27.59))
        overlay.draw(canvas, mapView, false)
        assertEquals(2, overlay.directRenderCount)

        // Once camera settles at same viewport size (1280x720), static bitmap is rebuilt & reused
        overlay.draw(canvas, mapView, false)
        assertEquals(2, overlay.staticRenderCount)
        assertSame(firstBitmap, overlay.cachedBitmapForTest)

        // Orientation change invalidates camera too
        currentProj = countingProjection(zoom = 14.0, center = GeoPoint(53.96, 27.59), orientation = 15f)
        overlay.draw(canvas, mapView, false)
        assertEquals(3, overlay.directRenderCount)

        // Viewport size change + settle reallocates bitmap and recycles old one
        currentProj = countingProjection(zoom = 14.0, size = 800 to 600, center = GeoPoint(53.96, 27.59))
        overlay.draw(canvas, mapView, false)
        overlay.draw(canvas, mapView, false)
        assertEquals(3, overlay.staticRenderCount)
        val resizedBitmap = overlay.cachedBitmapForTest!!
        assertNotSame(firstBitmap, resizedBitmap)
        assertTrue("Replaced bitmap must be recycled", firstBitmap.isRecycled)
        assertEquals(800, resizedBitmap.width)
        assertEquals(600, resizedBitmap.height)

        overlay.onDetach(mapView)
        assertTrue("onDetach must recycle cached bitmap", resizedBitmap.isRecycled)
        assertNull(overlay.cachedBitmapForTest)

        overlay.draw(canvas, mapView, false)
        assertEquals(4, overlay.staticRenderCount)
        assertNotNull(overlay.cachedBitmapForTest)
        assertFalse(overlay.cachedBitmapForTest!!.isRecycled)

        overlay.onDetach(mapView)
    }

    @Test
    fun `onSingleTapConfirmed reuses cached decimated vertices and avoids full track projection scan`() {
        val (pts, colors) = sampleTrack(10_000)
        val overlay = TripRouteOverlay(2.0f, 1.0f, DarkBydColors).apply {
            geoPoints = pts
            this.colors = colors
        }
        val toPixels = AtomicInteger(0)
        val proj = countingProjection(zoom = 13.0, center = pts[1_000], counter = toPixels)
        val mapView = mockk<MapView>(relaxed = true)
        every { mapView.projection } returns proj
        val canvas = CountingCanvas()

        overlay.draw(canvas, mapView, false)

        // Tap right on point 1_000
        val targetPx = proj.toPixels(pts[1_000], null)
        var tappedIndex = -1
        overlay.onTap = { tappedIndex = it }
        toPixels.set(0)

        val hitEvent = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_UP, targetPx.x.toFloat(), targetPx.y.toFloat(), 0)
        val handled = overlay.onSingleTapConfirmed(hitEvent, mapView)
        hitEvent.recycle()

        assertTrue("Tap on visible track must be handled", handled)
        assertTrue("Tapped index $tappedIndex should be close to 1000", kotlin.math.abs(tappedIndex - 1_000) <= 5)
        assertTrue("Fast tap must do << 10,000 toPixels (got ${toPixels.get()})", toPixels.get() <= 200)

        // Tap far away from the track: 0 toPixels calls!
        toPixels.set(0)
        val missEvent = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_UP, 5f, 5f, 0)
        val missHandled = overlay.onSingleTapConfirmed(missEvent, mapView)
        missEvent.recycle()

        assertFalse("Tap far from track must return false", missHandled)
        assertEquals("Miss far from cached decimated track must do 0 toPixels", 0, toPixels.get())

        overlay.onDetach(mapView)
    }

    @Test
    fun `onSingleTapConfirmed selects exact nearest index inside a dense 200-point same-color run`() {
        // 200 consecutive same-color points packed within ~1.8 px between vertices 0 and 201,
        // far wider than the old TAP_REFINE_RADIUS=64 cap.
        val pts = ArrayList<GeoPoint>(210)
        val baseLat = 53.90
        val baseLon = 27.56
        for (i in 0..200) {
            pts.add(GeoPoint(baseLat + i * 0.0000004, baseLon + i * 0.0000004))
        }
        // Then move noticeably away so vertex 201+ is emitted
        for (i in 1..9) {
            pts.add(GeoPoint(baseLat + 0.00008 + i * 0.001, baseLon + 0.00008 + i * 0.001))
        }
        val colors = IntArray(pts.size) { 0xFF4ADE80.toInt() }
        val overlay = TripRouteOverlay(2.0f, 1.0f, DarkBydColors).apply {
            geoPoints = pts
            this.colors = colors
        }
        val proj = countingProjection(zoom = 14.0, center = pts[100])
        val mapView = mockk<MapView>(relaxed = true)
        every { mapView.projection } returns proj
        overlay.draw(CountingCanvas(), mapView, false)

        val targetPx = proj.toPixels(pts[110], null)
        // Compute exact brute-force baseline winner
        val p = Point()
        var expected = -1
        var bestD2 = Float.MAX_VALUE
        for (i in pts.indices) {
            proj.toPixels(pts[i], p)
            val dx = p.x - targetPx.x.toFloat()
            val dy = p.y - targetPx.y.toFloat()
            val d2 = dx * dx + dy * dy
            if (d2 < bestD2) {
                bestD2 = d2
                expected = i
            }
        }

        var actual = -1
        overlay.onTap = { actual = it }
        val hit = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_UP, targetPx.x.toFloat(), targetPx.y.toFloat(), 0)
        assertTrue(overlay.onSingleTapConfirmed(hit, mapView))
        hit.recycle()

        assertEquals("Tap inside dense >64-point run must match exact brute-force index", expected, actual)
        overlay.onDetach(mapView)
    }

    @Test
    fun `onSingleTapConfirmed at viewport edge still hits route segment 35px outside viewRect at density 1`() {
        val center = GeoPoint(53.90, 27.56)
        val proj = countingProjection(zoom = 14.0, size = 400 to 400, center = center)
        // Build a visible left segment around x=40..80, an intermediate waypoint far offscreen
        // (x=520, y=520) so the connecting segment does NOT cross viewRect into rightA, and an
        // offscreen right segment ~35px beyond the right edge (x ~ 435), still inside the 50px
        // tap radius of x=395.
        val leftA = proj.fromPixels(40, 200)
        val leftB = proj.fromPixels(80, 200)
        val farOff1 = proj.fromPixels(80, 520)
        val farOff2 = proj.fromPixels(520, 520)
        val rightA = proj.fromPixels(435, 180)
        val rightB = proj.fromPixels(435, 220)
        val pts = listOf(
            GeoPoint(leftA.latitude, leftA.longitude),
            GeoPoint(leftB.latitude, leftB.longitude),
            GeoPoint(farOff1.latitude, farOff1.longitude),
            GeoPoint(farOff2.latitude, farOff2.longitude),
            GeoPoint(rightA.latitude, rightA.longitude),
            GeoPoint(rightB.latitude, rightB.longitude),
        )
        val overlay = TripRouteOverlay(1.0f, 1.0f, DarkBydColors).apply {
            geoPoints = pts
            colors = IntArray(pts.size) { 0xFF4ADE80.toInt() }
        }
        val mapView = mockk<MapView>(relaxed = true)
        every { mapView.projection } returns proj
        overlay.draw(CountingCanvas(), mapView, false)

        val tapX = 395f
        val tapY = 200f
        val p = Point()
        var expected = -1
        var bestD2 = Float.MAX_VALUE
        for (i in pts.indices) {
            proj.toPixels(pts[i], p)
            val dx = p.x - tapX
            val dy = p.y - tapY
            val d2 = dx * dx + dy * dy
            if (d2 < bestD2) {
                bestD2 = d2
                expected = i
            }
        }
        assertTrue("Offscreen point must lie within 50px tap threshold", bestD2 <= 50f * 50f)

        var actual = -1
        overlay.onTap = { actual = it }
        val hit = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_UP, tapX, tapY, 0)
        assertTrue("Edge tap within 50dp of offscreen route must succeed", overlay.onSingleTapConfirmed(hit, mapView))
        hit.recycle()

        assertEquals("Edge tap must match brute-force index", expected, actual)
        overlay.onDetach(mapView)
    }
}
