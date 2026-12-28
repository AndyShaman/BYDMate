package com.bydmate.app.perf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.RectF
import com.bydmate.app.data.local.entity.TripPointEntity
import com.bydmate.app.ui.theme.DarkBydColors
import com.bydmate.app.ui.trips.ScrubData
import com.bydmate.app.ui.trips.TripRouteOverlay
import com.bydmate.app.ui.trips.TripScrub
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.Projection
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX05TripMapScrubBenchTest {

    private class BenchCanvas : Canvas() {
        val drawLineCalls = AtomicLong(0)
        val drawPathCalls = AtomicLong(0)
        val drawBitmapCalls = AtomicLong(0)

        fun reset() {
            drawLineCalls.set(0)
            drawPathCalls.set(0)
            drawBitmapCalls.set(0)
        }

        override fun drawLine(startX: Float, startY: Float, stopX: Float, stopY: Float, paint: Paint) {
            drawLineCalls.incrementAndGet()
        }

        override fun drawPath(path: Path, paint: Paint) {
            drawPathCalls.incrementAndGet()
        }

        override fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) {
            drawBitmapCalls.incrementAndGet()
        }

        override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
            // Ignored in line/path/bitmap benchmarks
        }

        override fun drawRoundRect(rect: RectF, rx: Float, ry: Float, paint: Paint) {
            // Ignored in line/path/bitmap benchmarks
        }

        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            // Ignored in line/path/bitmap benchmarks
        }
    }

    private data class FrameRunStats(
        val frameMs: List<Double>,
        val toPixels: Long,
        val drawLines: Long,
        val drawPaths: Long,
        val drawBitmaps: Long,
    )

    @Test
    fun b05_tripMapAndScrubRendering_50kPoints() {
        val points = synthesize50kTripPoints()
        assertEquals(50_000, points.size)

        // Classload warmup on 2 points so Robolectric SandboxClassLoader instrumentation is excluded
        ScrubData(points.subList(0, 2))

        val allocBeforeScrub = BaselineMetrics.threadAllocatedBytes()
        val tScrub0 = System.nanoTime()
        val scrubData = ScrubData(points)
        val scrubTotalMs = (System.nanoTime() - tScrub0) / 1_000_000.0
        val scrubAllocMb = (BaselineMetrics.threadAllocatedBytes() - allocBeforeScrub) / (1024.0 * 1024.0)

        val dist = scrubData.dist
        val tCons0 = System.nanoTime()
        val fastConsColors = TripScrub.trackConsumptionColors(points, dist)
        val consColorsMs = (System.nanoTime() - tCons0) / 1_000_000.0
        verifyConsumptionParity(points, dist, fastConsColors, scrubData.consumptionColors)

        val overlay = createBenchOverlay(points, scrubData)
        val toPixelsCalls = AtomicLong(0)
        var currentProjection = newCountingProjection(13.0, GeoPoint(53.95, 27.58), toPixelsCalls)
        val mapView = mockk<MapView>()
        every { mapView.projection } answers { currentProjection }
        val canvas = BenchCanvas()

        // Warmup 2 frames (builds static cache once)
        repeat(2) {
            overlay.cursor = it * 100
            overlay.draw(canvas, mapView, false)
        }
        assertEquals("Warmup should build static bitmap cache once", 1, overlay.staticRenderCount)

        val playStats = measurePlayFrames(overlay, canvas, mapView, toPixelsCalls)
        val panStats = measurePanFrames(overlay, canvas, mapView, toPixelsCalls) { proj ->
            currentProjection = proj
        }
        overlay.onDetach(mapView)

        assertBenchGuards(playStats, panStats)
        emitScrubMetrics(scrubTotalMs, scrubAllocMb, consColorsMs)
        emitOverlayMetrics(playStats, panStats)
    }

    private fun verifyConsumptionParity(
        points: List<TripPointEntity>,
        dist: DoubleArray,
        fast: IntArray,
        scrubColors: IntArray,
    ) {
        val ref = IntArray(points.size) {
            TripScrub.consumptionColor(
                TripScrub.localConsumption(points, dist, it, TripScrub.TRACK_WINDOW_M, TripScrub.TRACK_MIN_KMH)
            )
        }
        assertArrayEquals("trackConsumptionColors must be bit-identical to localConsumption", ref, fast)
        assertArrayEquals("ScrubData.consumptionColors must match trackConsumptionColors", ref, scrubColors)
    }

    private fun createBenchOverlay(points: List<TripPointEntity>, scrubData: ScrubData): TripRouteOverlay =
        TripRouteOverlay(2.0f, 1.0f, DarkBydColors).apply {
            geoPoints = points.map { GeoPoint(it.lat, it.lon) }
            colors = scrubData.consumptionColors
            maxSpeedIndex = scrubData.maxSpeedIndex
            speedLabel = "100 km/h"
            maxRegenIndex = scrubData.maxRegenIndex
            regenLabel = "25 kW"
        }

    private fun newCountingProjection(zoom: Double, center: GeoPoint, counter: AtomicLong): Projection =
        object : Projection(zoom, 1280, 720, center, 0f, true, true, 0, 0) {
            override fun toPixels(pIn: org.osmdroid.api.IGeoPoint?, reuse: Point?): Point {
                counter.incrementAndGet()
                return super.toPixels(pIn, reuse)
            }
        }

    private fun measurePlayFrames(
        overlay: TripRouteOverlay,
        canvas: BenchCanvas,
        mapView: MapView,
        toPixelsCalls: AtomicLong,
    ): FrameRunStats {
        toPixelsCalls.set(0)
        canvas.reset()
        val times = ArrayList<Double>(50)
        for (frame in 0 until 50) {
            overlay.cursor = (frame * 1000).coerceAtMost(49_999)
            val t0 = System.nanoTime()
            overlay.draw(canvas, mapView, false)
            times.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        return FrameRunStats(times, toPixelsCalls.get(), canvas.drawLineCalls.get(), canvas.drawPathCalls.get(), canvas.drawBitmapCalls.get())
    }

    private fun measurePanFrames(
        overlay: TripRouteOverlay,
        canvas: BenchCanvas,
        mapView: MapView,
        toPixelsCalls: AtomicLong,
        setProjection: (Projection) -> Unit,
    ): FrameRunStats {
        toPixelsCalls.set(0)
        canvas.reset()
        val times = ArrayList<Double>(10)
        for (frame in 0 until 10) {
            val center = GeoPoint(53.95 + frame * 0.005, 27.58 + frame * 0.005)
            setProjection(newCountingProjection(13.0 + frame * 0.2, center, toPixelsCalls))
            val t0 = System.nanoTime()
            overlay.draw(canvas, mapView, false)
            times.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        return FrameRunStats(times, toPixelsCalls.get(), canvas.drawLineCalls.get(), canvas.drawPathCalls.get(), canvas.drawBitmapCalls.get())
    }

    private fun assertBenchGuards(play: FrameRunStats, pan: FrameRunStats) {
        assertEquals("Play frames must use 0 drawLine calls", 0L, play.drawLines)
        assertEquals("Play frames must blit cached bitmap once per frame", 50L, play.drawBitmaps)
        assertTrue("Play 50 frames must call toPixels <= 200 times, got ${play.toPixels}", play.toPixels <= 200L)
        assertEquals("Pan frames must use 0 drawLine calls", 0L, pan.drawLines)
        assertTrue("Pan 10 frames must call toPixels < 50,000 times, got ${pan.toPixels}", pan.toPixels < 50_000L)
    }

    private fun emitScrubMetrics(scrubTotalMs: Double, scrubAllocMb: Double, consColorsMs: Double) {
        BaselineMetrics.emit("B05_SCRUB", "points", 50_000)
        BaselineMetrics.emit("B05_SCRUB", "scrubData_total_ms", BaselineMetrics.fmt2(scrubTotalMs))
        BaselineMetrics.emit("B05_SCRUB", "scrubData_alloc_mb", BaselineMetrics.fmt2(scrubAllocMb))
        BaselineMetrics.emit("B05_SCRUB", "consumptionColors_ms", BaselineMetrics.fmt2(consColorsMs))
    }

    private fun emitOverlayMetrics(play: FrameRunStats, pan: FrameRunStats) {
        BaselineMetrics.emit("B05_OVERLAY", "play_50frames_total_ms", BaselineMetrics.fmt2(play.frameMs.sum()))
        BaselineMetrics.emit("B05_OVERLAY", "play_frame_median_ms", BaselineMetrics.fmt3(BaselineMetrics.median(play.frameMs)))
        BaselineMetrics.emit("B05_OVERLAY", "play_frame_p95_ms", BaselineMetrics.fmt3(BaselineMetrics.percentile(play.frameMs, 95.0)))
        BaselineMetrics.emit("B05_OVERLAY", "play_50frames_toPixels_calls", play.toPixels)
        BaselineMetrics.emit("B05_OVERLAY", "play_50frames_drawLine_calls", play.drawLines)
        BaselineMetrics.emit("B05_OVERLAY", "play_50frames_drawPath_calls", play.drawPaths)
        BaselineMetrics.emit("B05_OVERLAY", "play_50frames_drawBitmap_calls", play.drawBitmaps)
        BaselineMetrics.emit("B05_OVERLAY", "pan_10frames_total_ms", BaselineMetrics.fmt2(pan.frameMs.sum()))
        BaselineMetrics.emit("B05_OVERLAY", "pan_frame_median_ms", BaselineMetrics.fmt2(BaselineMetrics.median(pan.frameMs)))
        BaselineMetrics.emit("B05_OVERLAY", "pan_10frames_toPixels_calls", pan.toPixels)
        BaselineMetrics.emit("B05_OVERLAY", "pan_10frames_drawLine_calls", pan.drawLines)
        BaselineMetrics.emit("B05_OVERLAY", "pan_10frames_drawPath_calls", pan.drawPaths)
    }

    private fun synthesize50kTripPoints(): List<TripPointEntity> {
        val out = ArrayList<TripPointEntity>(50_000)
        var lat = 53.90
        var lon = 27.56
        var ts = 1_750_000_000_000L
        var energyWh = 0.0
        for (i in 0 until 50_000) {
            val cycle = i % 1200
            val speedKmh = when {
                cycle < 600 -> 100.0
                cycle < 1020 -> 7.0
                else -> 0.0
            }
            val distM = speedKmh / 3.6
            lat += distM / 111_000.0
            lon += (distM * 0.2) / 65_000.0
            val powerW = when {
                speedKmh == 100.0 -> if (i % 40 == 0) -25_000.0 else 18_000.0
                speedKmh == 7.0 -> 3_500.0
                else -> 600.0
            }
            energyWh += powerW / 3600.0
            out.add(
                TripPointEntity(
                    id = i + 1L,
                    tripId = 1L,
                    timestamp = ts,
                    lat = lat,
                    lon = lon,
                    speedKmh = speedKmh,
                    altitude = 210.0 + (i % 50) * 0.1,
                    batteryPowerW = powerW,
                    batteryEnergyWh = energyWh,
                    energyRun = 1L,
                )
            )
            ts += 1000L
        }
        return out
    }
}
