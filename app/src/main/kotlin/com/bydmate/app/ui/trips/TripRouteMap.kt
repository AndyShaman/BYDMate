package com.bydmate.app.ui.trips

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Log
import android.view.MotionEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import com.bydmate.app.BYDMateApp
import com.bydmate.app.R
import com.bydmate.app.data.local.entity.TripPointEntity
import com.bydmate.app.ui.theme.BydColors
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.DarkBydColors
import com.bydmate.app.util.Gcj02Converter
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.Projection
import org.osmdroid.views.overlay.Overlay
import kotlin.math.abs

/** Border of the route fit, px, as before. */
private const val FIT_BORDER_PX = 48
private const val CHUNK_SIZE = 64
private const val MIN_PIXEL_STEP = 2.0f
private const val MIN_PIXEL_STEP_SQ = MIN_PIXEL_STEP * MIN_PIXEL_STEP
private const val COLOR_BREAK_MIN_PX = 0.5f
private const val COLOR_BREAK_MIN_PX_SQ = COLOR_BREAK_MIN_PX * COLOR_BREAK_MIN_PX
private const val COLOR_DIFF_THRESHOLD = 12
private const val TAP_THRESHOLD_DP = 50f
private const val TAP_VERTEX_PAD_PX = 8f
private const val TAP_TAIL_CLUSTER_PX_SQ = (MIN_PIXEL_STEP + 2f) * (MIN_PIXEL_STEP + 2f)
private const val MAX_MERCATOR_LAT = 85.0
private const val VIEW_GEO_PAD_FRACTION = 0.15
private const val VIEW_GEO_PAD_MIN_DEG = 0.0005

/** Builds the map [GeoPoint] list once per trip/tileSource, applying GCJ-02 only for Amap. */
internal fun buildTripGeoPoints(points: List<TripPointEntity>, tileSource: String): List<GeoPoint> {
    val isAmap = tileSource == "amap"
    val out = ArrayList<GeoPoint>(points.size)
    for (i in 0 until points.size) {
        val p = points[i]
        if (isAmap) {
            val (lat, lon) = Gcj02Converter.wgs84ToGcj02(p.lat, p.lon)
            out.add(GeoPoint(lat, lon))
        } else {
            out.add(GeoPoint(p.lat, p.lon))
        }
    }
    return out
}

@Composable
internal fun TripRouteMap(
    data: ScrubData,
    state: ScrubState,
    tileSource: String,
    topInsetPx: Int,
    precomputedGeoPoints: List<GeoPoint>? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val points = data.points

    // Reuses off-main precomputed GeoPoints when available; falls back for previews/tests.
    val geoPoints = precomputedGeoPoints ?: remember(points, tileSource) {
        buildTripGeoPoints(points, tileSource)
    }

    val mapView = remember(tileSource) {
        MapView(context).apply {
            setTileSource(
                if (tileSource == "amap") BYDMateApp.AmapTileSource else TileSourceFactory.MAPNIK
            )
            setMultiTouchControls(true)
            zoomController.setVisibility(
                org.osmdroid.views.CustomZoomButtonsController.Visibility.NEVER
            )
        }
    }
    val fontScale = LocalDensity.current.fontScale
    val themeColors = BydTheme.colors
    val overlay = remember(mapView) { TripRouteOverlay(context.resources.displayMetrics.density, fontScale, themeColors) }
    val speedLabel = data.maxSpeedIndex?.let {
        stringResource(R.string.trip_scrub_map_max_speed, Math.round(points[it].speedKmh ?: 0.0))
    }
    val regenLabel = data.maxRegenIndex?.takeIf { data.hasPower }?.let { i ->
        points[i].batteryPowerW?.let { stringResource(R.string.trip_scrub_map_max_regen, Math.round(abs(it) / 1000.0)) }
    }

    DisposableEffect(mapView) {
        mapView.onResume()
        onDispose {
            mapView.onPause()
            mapView.onDetach()
        }
    }

    key(tileSource) {
        AndroidView(
            factory = {
                mapView.overlays.clear()
                mapView.overlays.add(overlay)
                mapView
            },
            modifier = modifier,
            update = { map ->
                overlay.applyTheme(themeColors, fontScale)
                overlay.geoPoints = geoPoints
                overlay.colors = if (state.metric == ScrubMetric.CONSUMPTION) data.consumptionColors else data.speedColors
                overlay.maxSpeedIndex = data.maxSpeedIndex
                overlay.speedLabel = speedLabel
                overlay.maxRegenIndex = if (regenLabel != null) data.maxRegenIndex else null
                overlay.regenLabel = regenLabel
                overlay.cursor = state.cursor.coerceIn(0, geoPoints.lastIndex)
                overlay.range = if (state.rangeMode) state.range else null
                overlay.rangeMode = state.rangeMode
                overlay.onTouch = { state.playing = false }
                overlay.onTap = { i ->
                    if (state.rangeMode) setRangeMode(state, false)
                    state.cursor = i
                }

                // Fit the route once per points list, never on cursor moves; waits for the
                // values panel to be measured so the route lands under it.
                if (overlay.fittedFor !== geoPoints && geoPoints.size >= 2 && topInsetPx > 0) {
                    overlay.fittedFor = geoPoints
                    map.post { fitRoute(map, geoPoints, topInsetPx) }
                }
                map.invalidate()
            }
        )
    } // key(tileSource)
}

/** Zooms to the route, stretched north by the part of the map the values panel covers. */
@Suppress("TooGenericExceptionCaught") // as before: any osmdroid failure falls back to centering, now logged
private fun fitRoute(map: MapView, geoPoints: List<GeoPoint>, topInsetPx: Int) {
    try {
        val b = BoundingBox.fromGeoPoints(geoPoints)
        val pad = TripScrub.northPadFraction(map.height, FIT_BORDER_PX, topInsetPx)
        val bbox = BoundingBox(b.latNorth + (b.latNorth - b.latSouth) * pad, b.lonEast, b.latSouth, b.lonWest)
        map.zoomToBoundingBox(bbox, true, FIT_BORDER_PX)
        Log.d(SCRUB_TAG, "fit: map=${map.width}x${map.height} panelBottom=$topInsetPx northPad=${"%.2f".format(pad)}")
    } catch (e: Exception) {
        Log.w(SCRUB_TAG, "fit failed: ${e.message}")
        map.controller.setCenter(geoPoints.first())
    }
}

private fun colorDiffersMeaningfully(c1: Int, c2: Int): Boolean {
    if (c1 == c2) return false
    val dr = abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF))
    val dg = abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF))
    val db = abs((c1 and 0xFF) - (c2 and 0xFF))
    return dr + dg + db >= COLOR_DIFF_THRESHOLD
}

private fun createStrokePaint(width: Float, color: Int): Paint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = width
        this.color = color
    }

/** Precomputed chunk AABBs for O(1) geographic viewport culling of offscreen route stretches. */
private class GeoChunkIndex(
    val geoPointsRef: List<GeoPoint>,
    val minLat: DoubleArray,
    val maxLat: DoubleArray,
    val minLon: DoubleArray,
    val maxLon: DoubleArray,
    val cosMaxAbsLat: Double,
) {
    val size: Int = geoPointsRef.size
    val chunkCount: Int = minLat.size

    fun overlaps(chunk: Int, viewMinLat: Double, viewMaxLat: Double, viewMinLon: Double, viewMaxLon: Double): Boolean =
        maxLat[chunk] >= viewMinLat &&
            minLat[chunk] <= viewMaxLat &&
            maxLon[chunk] >= viewMinLon &&
            minLon[chunk] <= viewMaxLon

    companion object {
        fun build(geoPoints: List<GeoPoint>): GeoChunkIndex {
            val n = geoPoints.size
            val chunks = (n + CHUNK_SIZE - 1) / CHUNK_SIZE
            val minLat = DoubleArray(chunks)
            val maxLat = DoubleArray(chunks)
            val minLon = DoubleArray(chunks)
            val maxLon = DoubleArray(chunks)
            var maxAbsLat = 0.0
            for (c in 0 until chunks) {
                val start = c * CHUNK_SIZE
                val end = minOf(n - 1, start + CHUNK_SIZE - 1)
                // Include start - 1 so segment (start - 1 -> start) stays inside chunk c's AABB.
                val from = if (start > 0) start - 1 else 0
                var loLat = Double.POSITIVE_INFINITY
                var hiLat = Double.NEGATIVE_INFINITY
                var loLon = Double.POSITIVE_INFINITY
                var hiLon = Double.NEGATIVE_INFINITY
                for (i in from..end) {
                    val p = geoPoints[i]
                    val lat = p.latitude
                    val lon = p.longitude
                    if (lat < loLat) loLat = lat
                    if (lat > hiLat) hiLat = lat
                    if (lon < loLon) loLon = lon
                    if (lon > hiLon) hiLon = lon
                    val absLat = abs(lat)
                    if (absLat > maxAbsLat) maxAbsLat = absLat
                }
                minLat[c] = loLat
                maxLat[c] = hiLat
                minLon[c] = loLon
                maxLon[c] = hiLon
            }
            val cosLat = Math.cos(Math.toRadians(maxAbsLat.coerceAtMost(MAX_MERCATOR_LAT))).coerceAtLeast(0.01)
            return GeoChunkIndex(geoPoints, minLat, maxLat, minLon, maxLon, cosLat)
        }
    }
}

/** Reusable primitive storage for visible decimated track vertices (shared with fast tap lookup). */
private class DecimatedTrackBuffer {
    var idx = IntArray(256)
    var x = FloatArray(256)
    var y = FloatArray(256)
    var color = IntArray(256)
    var breakBefore = BooleanArray(256)
    var count = 0

    fun clear() {
        count = 0
    }

    fun add(origIdx: Int, px: Float, py: Float, argb: Int, isBreak: Boolean) {
        if (count == idx.size) {
            val newCap = idx.size * 2
            idx = idx.copyOf(newCap)
            x = x.copyOf(newCap)
            y = y.copyOf(newCap)
            color = color.copyOf(newCap)
            breakBefore = breakBefore.copyOf(newCap)
        }
        val k = count++
        idx[k] = origIdx
        x[k] = px
        y[k] = py
        color[k] = argb
        breakBefore[k] = isBreak
    }
}

/** Zero-allocation snapshot of every input that affects the cached static track bitmap. */
private class StaticCacheKey {
    private var geoPointsRef: List<GeoPoint>? = null
    private var geoPointsSize = 0
    private var colorsRef: IntArray? = null
    private var colorsSize = 0
    private var rangeMode = false
    private var hasRange = false
    private var rangeFirst = 0
    private var rangeLast = 0

    private var viewLeft = 0
    private var viewTop = 0
    private var viewWidth = 0
    private var viewHeight = 0
    private var zoomBits = 0L
    private var centerLatBits = 0L
    private var centerLonBits = 0L
    private var offsetX = 0L
    private var offsetY = 0L
    private var orientationBits = 0

    private var accentGreen = 0
    private var onAccent = 0
    private var textPrimary = 0
    private var cardSurface = 0
    private var accentOrange = 0
    private var accentBlue = 0
    private var fontScaleBits = 0
    private var maxSpeedIndex = -1
    private var speedLabel: String? = null
    private var maxRegenIndex = -1
    private var regenLabel: String? = null

    fun matches(overlay: TripRouteOverlay, projection: Projection, viewRect: Rect): Boolean =
        matchesData(overlay) &&
            matchesCamera(projection, viewRect) &&
            matchesTheme(overlay.themeColors) &&
            matchesMarkers(overlay)

    fun matchesCamera(projection: Projection, viewRect: Rect): Boolean {
        val center = projection.currentCenter
        return viewLeft == viewRect.left &&
            viewTop == viewRect.top &&
            viewWidth == viewRect.width() &&
            viewHeight == viewRect.height() &&
            zoomBits == java.lang.Double.doubleToRawLongBits(projection.zoomLevel) &&
            centerLatBits == java.lang.Double.doubleToRawLongBits(center.latitude) &&
            centerLonBits == java.lang.Double.doubleToRawLongBits(center.longitude) &&
            offsetX == projection.offsetX &&
            offsetY == projection.offsetY &&
            orientationBits == java.lang.Float.floatToRawIntBits(projection.orientation)
    }

    private fun matchesData(overlay: TripRouteOverlay): Boolean {
        val r = overlay.range
        return geoPointsRef === overlay.geoPoints &&
            geoPointsSize == overlay.geoPoints.size &&
            colorsRef === overlay.colors &&
            colorsSize == overlay.colors.size &&
            rangeMode == overlay.rangeMode &&
            hasRange == (r != null) &&
            (r == null || (rangeFirst == r.first && rangeLast == r.last))
    }

    private fun matchesTheme(c: BydColors): Boolean =
        accentGreen == c.accentGreen.toArgb() &&
            onAccent == c.onAccent.toArgb() &&
            textPrimary == c.textPrimary.toArgb() &&
            cardSurface == c.cardSurface.toArgb() &&
            accentOrange == c.accentOrange.toArgb() &&
            accentBlue == c.accentBlue.toArgb()

    private fun matchesMarkers(overlay: TripRouteOverlay): Boolean =
        fontScaleBits == java.lang.Float.floatToRawIntBits(overlay.currentFontScale) &&
            maxSpeedIndex == (overlay.maxSpeedIndex ?: -1) &&
            speedLabel == overlay.speedLabel &&
            maxRegenIndex == (overlay.maxRegenIndex ?: -1) &&
            regenLabel == overlay.regenLabel

    fun update(overlay: TripRouteOverlay, projection: Projection, viewRect: Rect) {
        geoPointsRef = overlay.geoPoints
        geoPointsSize = overlay.geoPoints.size
        colorsRef = overlay.colors
        colorsSize = overlay.colors.size
        val r = overlay.range
        rangeMode = overlay.rangeMode
        hasRange = r != null
        rangeFirst = r?.first ?: 0
        rangeLast = r?.last ?: 0

        viewLeft = viewRect.left
        viewTop = viewRect.top
        viewWidth = viewRect.width()
        viewHeight = viewRect.height()
        val center = projection.currentCenter
        zoomBits = java.lang.Double.doubleToRawLongBits(projection.zoomLevel)
        centerLatBits = java.lang.Double.doubleToRawLongBits(center.latitude)
        centerLonBits = java.lang.Double.doubleToRawLongBits(center.longitude)
        offsetX = projection.offsetX
        offsetY = projection.offsetY
        orientationBits = java.lang.Float.floatToRawIntBits(projection.orientation)

        val c = overlay.themeColors
        accentGreen = c.accentGreen.toArgb()
        onAccent = c.onAccent.toArgb()
        textPrimary = c.textPrimary.toArgb()
        cardSurface = c.cardSurface.toArgb()
        accentOrange = c.accentOrange.toArgb()
        accentBlue = c.accentBlue.toArgb()
        fontScaleBits = java.lang.Float.floatToRawIntBits(overlay.currentFontScale)
        maxSpeedIndex = overlay.maxSpeedIndex ?: -1
        speedLabel = overlay.speedLabel
        maxRegenIndex = overlay.maxRegenIndex ?: -1
        regenLabel = overlay.regenLabel
    }
}

/** Mutable scan cursor shared across chunks during track decimation and viewport culling. */
private class TrackDecimationCursor(
    overlay: TripRouteOverlay,
    viewRect: Rect,
    margin: Float,
    val pxPerDegLon: Double,
    val maxPxPerDegLat: Double,
) {
    val lastIdx: Int = overlay.geoPoints.size - 1
    val rangeStart: Int
    val rangeEnd: Int
    val maxSpeedIdx: Int = overlay.maxSpeedIndex ?: -1
    val maxRegenIdx: Int = overlay.maxRegenIndex ?: -1
    val minX: Float = viewRect.left - margin
    val maxX: Float = viewRect.right + margin
    val minY: Float = viewRect.top - margin
    val maxY: Float = viewRect.bottom + margin

    init {
        val r = overlay.range
        if (overlay.rangeMode && r != null && r.last > r.first) {
            rangeStart = r.first.coerceIn(0, lastIdx)
            rangeEnd = r.last.coerceIn(0, lastIdx)
        } else {
            rangeStart = -1
            rangeEnd = -1
        }
    }

    var hasLast = false
    var lastKeptIdx = -1
    var lastLat = 0.0
    var lastLon = 0.0
    var lastX = 0f
    var lastY = 0f
    var lastColor = 0
    var lastEmitted = false
    var prevChunkSkipped = true

    fun isMandatory(i: Int): Boolean =
        i == 0 || i == lastIdx || i == rangeStart || i == rangeEnd || i == maxSpeedIdx || i == maxRegenIdx

    fun resetOnSkip() {
        hasLast = false
        lastEmitted = false
        prevChunkSkipped = true
    }

    fun segmentVisible(sx: Float, sy: Float): Boolean =
        !(maxOf(lastX, sx) < minX || minOf(lastX, sx) > maxX || maxOf(lastY, sy) < minY || minOf(lastY, sy) > maxY)

    fun recordLast(i: Int, p: GeoPoint, sx: Float, sy: Float, color: Int) {
        hasLast = true
        lastKeptIdx = i
        lastLat = p.latitude
        lastLon = p.longitude
        lastX = sx
        lastY = sy
        lastColor = color
    }
}

/** Handles chunk culling, screen-space decimation, batched path rendering, and offscreen bitmap reuse. */
private class TripTrackCache(private val density: Float) {
    private val trackPath = Path()
    private val rangePath = Path()
    private val segmentPath = Path()
    private val outlinePaint = createStrokePaint(14f, Color.argb(180, 0, 0, 0))
    private val segmentPaint = createStrokePaint(8f, Color.WHITE)
    private val rangePaint = createStrokePaint(24f, Color.argb(89, 255, 255, 255))

    private var chunkIndex: GeoChunkIndex? = null
    val decBuffer = DecimatedTrackBuffer()
    val key = StaticCacheKey()
    var bitmap: Bitmap? = null
        private set
    var bitmapCanvas: Canvas? = null
        private set
    var valid = false

    fun ensureBitmap(width: Int, height: Int): Canvas {
        val current = bitmap
        val invalid = current == null || current.isRecycled
        val sizeMismatch = !invalid && (current!!.width != width || current.height != height)
        if (invalid || sizeMismatch) {
            current?.recycle()
            val fresh = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap = fresh
            bitmapCanvas = Canvas(fresh)
        } else {
            current!!.eraseColor(Color.TRANSPARENT)
        }
        return bitmapCanvas!!
    }

    fun recycle() {
        bitmap?.recycle()
        bitmap = null
        bitmapCanvas = null
        valid = false
    }

    fun buildAndDrawTrack(
        canvas: Canvas,
        overlay: TripRouteOverlay,
        projection: Projection,
        viewRect: Rect,
        screen: Point,
    ) {
        val geoPoints = overlay.geoPoints
        val colors = overlay.colors
        val cur = chunkIndex
        val index = if (cur != null && cur.geoPointsRef === geoPoints && cur.size == geoPoints.size) {
            cur
        } else {
            GeoChunkIndex.build(geoPoints).also { chunkIndex = it }
        }
        decBuffer.clear()

        val pxPerDegLon = projection.worldMapSize / 360.0
        val maxPxPerDegLat = pxPerDegLon / index.cosMaxAbsLat
        // Keep visible segment margin >= tap threshold + vertex pad so a route just outside
        // the viewport edge remains tappable inside the 50dp hit radius at any screen density.
        val margin = maxOf(32f, TAP_THRESHOLD_DP * density + TAP_VERTEX_PAD_PX)
        val state = TrackDecimationCursor(
            overlay = overlay,
            viewRect = viewRect,
            margin = margin,
            pxPerDegLon = pxPerDegLon,
            maxPxPerDegLat = maxPxPerDegLat,
        )

        val bb = projection.boundingBox
        val lonSpan = bb.lonEast - bb.lonWest
        val cullChunks = lonSpan >= 0.0 && lonSpan < 180.0
        val marginDegLat = if (maxPxPerDegLat > 0.0) margin / maxPxPerDegLat else 0.0
        val marginDegLon = if (pxPerDegLon > 0.0) margin / pxPerDegLon else 0.0
        val latPad = maxOf(abs(bb.latNorth - bb.latSouth) * VIEW_GEO_PAD_FRACTION, VIEW_GEO_PAD_MIN_DEG, marginDegLat)
        val lonPad = maxOf(abs(lonSpan) * VIEW_GEO_PAD_FRACTION, VIEW_GEO_PAD_MIN_DEG, marginDegLon)
        val viewMinLat = minOf(bb.latSouth, bb.latNorth) - latPad
        val viewMaxLat = maxOf(bb.latSouth, bb.latNorth) + latPad
        val viewMinLon = bb.lonWest - lonPad
        val viewMaxLon = bb.lonEast + lonPad

        for (c in 0 until index.chunkCount) {
            if (cullChunks && !index.overlaps(c, viewMinLat, viewMaxLat, viewMinLon, viewMaxLon)) {
                state.resetOnSkip()
                continue
            }
            projectChunk(c, geoPoints, colors, projection, screen, state)
        }

        if (state.rangeStart >= 0) drawRangeHighlight(canvas, state.rangeStart, state.rangeEnd)
        drawOutline(canvas)
        drawColoredSegments(canvas)
    }

    @Suppress("LongParameterList") // internal hot-loop chunk projector sharing reusable buffers
    private fun projectChunk(
        chunk: Int,
        geoPoints: List<GeoPoint>,
        colors: IntArray,
        projection: Projection,
        screen: Point,
        state: TrackDecimationCursor,
    ) {
        val start = chunk * CHUNK_SIZE
        val end = minOf(state.lastIdx, start + CHUNK_SIZE - 1)
        if (state.prevChunkSkipped && start > 0) {
            val prevIdx = start - 1
            val prevPoint = geoPoints[prevIdx]
            projection.toPixels(prevPoint, screen)
            state.recordLast(prevIdx, prevPoint, screen.x.toFloat(), screen.y.toFloat(), colors[prevIdx])
            state.lastEmitted = false
        }
        state.prevChunkSkipped = false

        for (i in start..end) {
            val p = geoPoints[i]
            val color = colors[i]
            val mandatory = state.isMandatory(i)
            val skipGeo = !mandatory && state.hasLast && canSkipByGeoBound(p, color, state)
            if (!skipGeo) {
                projection.toPixels(p, screen)
                val sx = screen.x.toFloat()
                val sy = screen.y.toFloat()
                val dx = sx - state.lastX
                val dy = sy - state.lastY
                val d2 = dx * dx + dy * dy
                val skipScreen = !mandatory && state.hasLast &&
                    d2 < MIN_PIXEL_STEP_SQ &&
                    (d2 < COLOR_BREAK_MIN_PX_SQ || !colorDiffersMeaningfully(color, state.lastColor))
                if (!skipScreen) {
                    emitIfVisible(i, sx, sy, color, state)
                    state.recordLast(i, p, sx, sy, color)
                }
            }
        }
    }

    private fun canSkipByGeoBound(p: GeoPoint, color: Int, state: TrackDecimationCursor): Boolean {
        val geoPx = abs(p.longitude - state.lastLon) * state.pxPerDegLon +
            abs(p.latitude - state.lastLat) * state.maxPxPerDegLat
        return geoPx < MIN_PIXEL_STEP &&
            (geoPx < COLOR_BREAK_MIN_PX || !colorDiffersMeaningfully(color, state.lastColor))
    }

    private fun emitIfVisible(i: Int, sx: Float, sy: Float, color: Int, state: TrackDecimationCursor) {
        if (!state.hasLast) return
        if (state.segmentVisible(sx, sy)) {
            if (!state.lastEmitted) {
                decBuffer.add(state.lastKeptIdx, state.lastX, state.lastY, state.lastColor, isBreak = true)
            }
            decBuffer.add(i, sx, sy, color, isBreak = false)
            state.lastEmitted = true
        } else {
            state.lastEmitted = false
        }
    }

    private fun drawRangeHighlight(canvas: Canvas, rangeStart: Int, rangeEnd: Int) {
        val count = decBuffer.count
        if (count < 2) return
        rangePath.reset()
        var hasSegs = false
        var inSubpath = false
        for (k in 1 until count) {
            if (decBuffer.breakBefore[k]) {
                inSubpath = false
                continue
            }
            if (decBuffer.idx[k - 1] >= rangeStart && decBuffer.idx[k] <= rangeEnd) {
                if (!inSubpath) {
                    rangePath.moveTo(decBuffer.x[k - 1], decBuffer.y[k - 1])
                    inSubpath = true
                }
                rangePath.lineTo(decBuffer.x[k], decBuffer.y[k])
                hasSegs = true
            } else {
                inSubpath = false
            }
        }
        if (hasSegs) canvas.drawPath(rangePath, rangePaint)
    }

    private fun drawOutline(canvas: Canvas) {
        val count = decBuffer.count
        if (count < 2) return
        trackPath.reset()
        for (k in 0 until count) {
            if (decBuffer.breakBefore[k]) {
                trackPath.moveTo(decBuffer.x[k], decBuffer.y[k])
            } else {
                trackPath.lineTo(decBuffer.x[k], decBuffer.y[k])
            }
        }
        canvas.drawPath(trackPath, outlinePaint)
    }

    private fun drawColoredSegments(canvas: Canvas) {
        val count = decBuffer.count
        if (count < 2) return
        segmentPath.reset()
        var batchColor = 0
        var batchOpen = false
        for (k in 1 until count) {
            if (decBuffer.breakBefore[k]) {
                if (batchOpen) {
                    segmentPaint.color = batchColor
                    canvas.drawPath(segmentPath, segmentPaint)
                    segmentPath.reset()
                    batchOpen = false
                }
                continue
            }
            val c = decBuffer.color[k - 1]
            if (!batchOpen) {
                batchColor = c
                segmentPath.moveTo(decBuffer.x[k - 1], decBuffer.y[k - 1])
                segmentPath.lineTo(decBuffer.x[k], decBuffer.y[k])
                batchOpen = true
            } else if (!colorDiffersMeaningfully(c, batchColor)) {
                segmentPath.lineTo(decBuffer.x[k], decBuffer.y[k])
            } else {
                segmentPaint.color = batchColor
                canvas.drawPath(segmentPath, segmentPaint)
                segmentPath.reset()
                batchColor = c
                segmentPath.moveTo(decBuffer.x[k - 1], decBuffer.y[k - 1])
                segmentPath.lineTo(decBuffer.x[k], decBuffer.y[k])
            }
        }
        if (batchOpen) {
            segmentPaint.color = batchColor
            canvas.drawPath(segmentPath, segmentPaint)
            segmentPath.reset()
        }
    }

    @Suppress("LongParameterList") // internal fast-tap resolver sharing reusable Point
    fun findNearestTapIndex(
        geoPoints: List<GeoPoint>,
        projection: Projection,
        tapX: Float,
        tapY: Float,
        threshold: Float,
        screen: Point,
    ): Int {
        val viewRect = projection.screenRect
        val thresholdSq = threshold * threshold
        if (decBuffer.count > 0 && key.matchesCamera(projection, viewRect)) {
            return findExactTapFromDecimated(decBuffer, geoPoints, projection, tapX, tapY, threshold, thresholdSq, screen)
        }
        return refineTapWindow(geoPoints, projection, screen, tapX, tapY, geoPoints.indices, thresholdSq)
    }
}

private class TapSearchState(val tapX: Float, val tapY: Float) {
    var best = -1
    var bestD2 = Float.MAX_VALUE
    var lastScanned = -1

    fun offer(index: Int, sx: Float, sy: Float) {
        val dx = sx - tapX
        val dy = sy - tapY
        val d2 = dx * dx + dy * dy
        if (d2 < bestD2) {
            bestD2 = d2
            best = index
        }
    }
}

@Suppress("LongParameterList") // exact tap search bounded by decimated visible vertices
private fun findExactTapFromDecimated(
    decBuffer: DecimatedTrackBuffer,
    geoPoints: List<GeoPoint>,
    projection: Projection,
    tapX: Float,
    tapY: Float,
    threshold: Float,
    thresholdSq: Float,
    screen: Point,
): Int {
    val count = decBuffer.count
    var bestVertexD2 = Float.MAX_VALUE
    for (k in 0 until count) {
        val vdx = decBuffer.x[k] - tapX
        val vdy = decBuffer.y[k] - tapY
        val d2 = vdx * vdx + vdy * vdy
        if (d2 < bestVertexD2) bestVertexD2 = d2
    }
    val maxMiss = threshold + TAP_VERTEX_PAD_PX
    if (bestVertexD2 > maxMiss * maxMiss) return -1

    // Every skipped point stays within MIN_PIXEL_STEP of its decimated vertex, and bestVertexD2
    // upper-bounds the true minimum distance. By triangle inequality only vertices within
    // min(threshold, sqrt(bestVertexD2)) + TAP_VERTEX_PAD_PX can own the global nearest point.
    val searchRadius = minOf(threshold, kotlin.math.sqrt(bestVertexD2)) + TAP_VERTEX_PAD_PX
    val searchRadiusSq = searchRadius * searchRadius
    val state = TapSearchState(tapX, tapY)
    for (k in 0 until count) {
        val vx = decBuffer.x[k]
        val vy = decBuffer.y[k]
        val vdx = vx - tapX
        val vdy = vy - tapY
        if (vdx * vdx + vdy * vdy > searchRadiusSq) continue

        val spanLo = if (k > 0 && !decBuffer.breakBefore[k]) decBuffer.idx[k - 1] else decBuffer.idx[k]
        val isBreakEnd = k + 1 >= count || decBuffer.breakBefore[k + 1]
        val spanHi = if (!isBreakEnd) decBuffer.idx[k + 1] else decBuffer.idx[k]
        scanTapSpan(geoPoints, projection, screen, spanLo, spanHi, state)
        if (isBreakEnd) scanTailCluster(geoPoints, projection, screen, spanHi + 1, vx, vy, state)
    }
    return if (state.best >= 0 && state.bestD2 <= thresholdSq) state.best else -1
}

@Suppress("LongParameterList") // internal tap span projector sharing reusable Point
private fun scanTapSpan(
    geoPoints: List<GeoPoint>,
    projection: Projection,
    screen: Point,
    spanLo: Int,
    spanHi: Int,
    state: TapSearchState,
) {
    val start = maxOf(spanLo, state.lastScanned + 1)
    for (i in start..spanHi) {
        projection.toPixels(geoPoints[i], screen)
        state.offer(i, screen.x.toFloat(), screen.y.toFloat())
    }
    if (spanHi > state.lastScanned) state.lastScanned = spanHi
}

@Suppress("LongParameterList") // scans points skipped after a break-end vertex within 2px cluster
private fun scanTailCluster(
    geoPoints: List<GeoPoint>,
    projection: Projection,
    screen: Point,
    firstAfterBreak: Int,
    vx: Float,
    vy: Float,
    state: TapSearchState,
) {
    var i = maxOf(firstAfterBreak, state.lastScanned + 1)
    while (i < geoPoints.size) {
        projection.toPixels(geoPoints[i], screen)
        val sx = screen.x.toFloat()
        val sy = screen.y.toFloat()
        state.offer(i, sx, sy)
        state.lastScanned = i
        val cdx = sx - vx
        val cdy = sy - vy
        if (cdx * cdx + cdy * cdy > TAP_TAIL_CLUSTER_PX_SQ) break
        i++
    }
}

@Suppress("LongParameterList") // internal tap refinement helper sharing reusable Point
private fun refineTapWindow(
    geoPoints: List<GeoPoint>,
    projection: Projection,
    screen: Point,
    tapX: Float,
    tapY: Float,
    range: IntRange,
    thresholdSq: Float,
): Int {
    var best = -1
    var bestD2 = Float.MAX_VALUE
    for (i in range) {
        projection.toPixels(geoPoints[i], screen)
        val dx = screen.x - tapX
        val dy = screen.y - tapY
        val d2 = dx * dx + dy * dy
        if (d2 < bestD2) {
            bestD2 = d2
            best = i
        }
    }
    return if (best >= 0 && bestD2 <= thresholdSq) best else -1
}

/**
 * The whole trip in one osmdroid overlay: cached static track bitmap (outline, colored segments,
 * start/end pins, max speed / max regen markers) plus the live cursor arrow on top.
 * Play/scrub frames blit the cached bitmap + draw the cursor; pan/zoom frames cull offscreen
 * chunks, decimate sub-2px steps, and batch consecutive same-color segments into paths.
 */
internal class TripRouteOverlay(
    private val density: Float,
    fontScale: Float,
    initialColors: BydColors = DarkBydColors,
) : Overlay() {
    var geoPoints: List<GeoPoint> = emptyList()
    var colors: IntArray = IntArray(0)
    var cursor = 0
    var rangeMode = false
    var range: IntRange? = null
    var maxSpeedIndex: Int? = null
    var speedLabel: String? = null
    var maxRegenIndex: Int? = null
    var regenLabel: String? = null
    var onTap: (Int) -> Unit = {}
    var onTouch: () -> Unit = {}
    var fittedFor: List<GeoPoint>? = null

    internal var themeColors: BydColors = initialColors
        private set
    internal var currentFontScale: Float = fontScale
        private set
    internal var staticRenderCount: Int = 0
        private set
    internal var directRenderCount: Int = 0
        private set
    internal val cachedBitmapForTest: Bitmap?
        get() = trackCache.bitmap

    private val trackCache = TripTrackCache(density)
    private val lastCameraKey = StaticCacheKey()
    private var hasLastCamera = false
    private val screen = Point()
    private val rect = RectF()
    private var heading = 0f
    private var cursorGlowArgb = initialColors.accentGreen.copy(alpha = 0.18f).toArgb()
    private var cursorCacheValid = false
    private var cachedCursorIndex = -1
    private var cachedCursorX = 0f
    private var cachedCursorY = 0f

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val pinTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = initialColors.onAccent.toArgb()
        textSize = 12f * density * fontScale
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = initialColors.textPrimary.toArgb()
        textSize = 12f * density * fontScale
        textAlign = Paint.Align.CENTER
        typeface = Typeface.MONOSPACE
    }
    // The mock's arrow, pointing along +x, in px.
    private val arrow = Path().apply {
        moveTo(14f * density, 0f)
        lineTo(-10f * density, -10f * density)
        lineTo(-5f * density, 0f)
        lineTo(-10f * density, 10f * density)
        close()
    }

    fun applyTheme(colors: BydColors, fontScale: Float) {
        themeColors = colors
        currentFontScale = fontScale
        cursorGlowArgb = colors.accentGreen.copy(alpha = 0.18f).toArgb()
        labelPaint.color = colors.textPrimary.toArgb()
        pinTextPaint.textSize = 12f * density * fontScale
        labelPaint.textSize = 12f * density * fontScale
    }

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        val n = geoPoints.size
        if (shadow || n < 2 || colors.size != n) return
        val projection = mapView.projection
        val viewRect = projection.screenRect
        val bw = viewRect.width()
        val bh = viewRect.height()
        if (bw <= 0 || bh <= 0) return

        val bitmapReady = trackCache.valid &&
            trackCache.bitmap?.isRecycled == false &&
            trackCache.key.matches(this, projection, viewRect)
        if (bitmapReady) {
            canvas.drawBitmap(trackCache.bitmap!!, viewRect.left.toFloat(), viewRect.top.toFloat(), null)
        } else if (hasLastCamera && !lastCameraKey.matchesCamera(projection, viewRect)) {
            // Active pan/zoom: draw decimated+culled batched paths directly without thrashing the offscreen bitmap.
            drawStaticContents(canvas, projection, viewRect)
            trackCache.key.update(this, projection, viewRect)
            trackCache.valid = false
            lastCameraKey.update(this, projection, viewRect)
            cursorCacheValid = false
            directRenderCount++
        } else {
            renderStaticLayer(projection, viewRect, bw, bh)
            lastCameraKey.update(this, projection, viewRect)
            hasLastCamera = true
            canvas.drawBitmap(trackCache.bitmap!!, viewRect.left.toFloat(), viewRect.top.toFloat(), null)
        }
        if (!rangeMode) drawCursor(canvas, cursor.coerceIn(0, n - 1), projection)
    }

    private fun renderStaticLayer(projection: Projection, viewRect: Rect, bw: Int, bh: Int) {
        val targetCanvas = trackCache.ensureBitmap(bw, bh)
        val shifted = viewRect.left != 0 || viewRect.top != 0
        if (shifted) {
            targetCanvas.save()
            targetCanvas.translate(-viewRect.left.toFloat(), -viewRect.top.toFloat())
        }
        drawStaticContents(targetCanvas, projection, viewRect)
        if (shifted) targetCanvas.restore()

        trackCache.key.update(this, projection, viewRect)
        trackCache.valid = true
        cursorCacheValid = false
        staticRenderCount++
    }

    private fun drawStaticContents(targetCanvas: Canvas, projection: Projection, viewRect: Rect) {
        trackCache.buildAndDrawTrack(targetCanvas, this, projection, viewRect, screen)
        drawPin(targetCanvas, projection, 0, themeColors.accentGreen.toArgb(), themeColors.onAccent.toArgb(), "A")
        drawPin(targetCanvas, projection, geoPoints.lastIndex, themeColors.textPrimary.toArgb(), themeColors.cardSurface.toArgb(), "B")
        maxSpeedIndex?.let { i ->
            speedLabel?.let { drawMarker(targetCanvas, projection, i, it, themeColors.accentOrange.toArgb(), below = false) }
        }
        maxRegenIndex?.let { i ->
            regenLabel?.let { drawMarker(targetCanvas, projection, i, it, themeColors.accentBlue.toArgb(), below = true) }
        }
    }

    @Suppress("LongParameterList") // matches original pin signature + projection
    private fun drawPin(
        canvas: Canvas,
        projection: Projection,
        i: Int,
        fillColor: Int,
        textColor: Int,
        letter: String,
    ) {
        projection.toPixels(geoPoints[i], screen)
        val x = screen.x.toFloat()
        val y = screen.y.toFloat()
        fillPaint.color = fillColor
        canvas.drawCircle(x, y, 11f * density, fillPaint)
        ringPaint.color = themeColors.cardSurface.toArgb()
        ringPaint.strokeWidth = 3f * density
        canvas.drawCircle(x, y, 11f * density, ringPaint)
        pinTextPaint.color = textColor
        canvas.drawText(letter, x, y + 4.5f * density, pinTextPaint)
    }

    /** Dot and a framed label: above-right for max speed, below-left for max regen. */
    @Suppress("LongParameterList") // matches original marker signature + projection
    private fun drawMarker(
        canvas: Canvas,
        projection: Projection,
        i: Int,
        label: String,
        color: Int,
        below: Boolean,
    ) {
        projection.toPixels(geoPoints[i], screen)
        val x = screen.x.toFloat()
        val y = screen.y.toFloat()
        fillPaint.color = color
        canvas.drawCircle(x, y, 4f * density, fillPaint)
        val w = labelPaint.measureText(label) + 14f * density
        val left = if (below) x - 8f * density - w else x + 8f * density
        val top = if (below) y + 6f * density else y - 26f * density
        rect.set(left, top, left + w, top + 20f * density)
        fillPaint.color = themeColors.cardSurface.toArgb()
        canvas.drawRoundRect(rect, 5f * density, 5f * density, fillPaint)
        ringPaint.color = color
        ringPaint.strokeWidth = 1f * density
        canvas.drawRoundRect(rect, 5f * density, 5f * density, ringPaint)
        canvas.drawText(label, rect.centerX(), rect.bottom - 6f * density, labelPaint)
    }

    private fun drawCursor(canvas: Canvas, i: Int, projection: Projection) {
        val x: Float
        val y: Float
        if (cursorCacheValid && cachedCursorIndex == i) {
            x = cachedCursorX
            y = cachedCursorY
        } else {
            val n = geoPoints.size
            val a = maxOf(0, i - 2)
            val b = minOf(n - 1, i + 2)
            projection.toPixels(geoPoints[a], screen)
            val ax = screen.x.toFloat()
            val ay = screen.y.toFloat()
            projection.toPixels(geoPoints[b], screen)
            val bx = screen.x.toFloat()
            val by = screen.y.toFloat()
            val dx = bx - ax
            val dy = by - ay
            // Standing still keeps the last heading instead of snapping to east.
            if (dx * dx + dy * dy > 1f) {
                heading = Math.toDegrees(Math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
            }
            if (i == a) {
                x = ax
                y = ay
            } else if (i == b) {
                x = bx
                y = by
            } else {
                projection.toPixels(geoPoints[i], screen)
                x = screen.x.toFloat()
                y = screen.y.toFloat()
            }
            cachedCursorIndex = i
            cachedCursorX = x
            cachedCursorY = y
            cursorCacheValid = true
        }
        fillPaint.color = cursorGlowArgb
        canvas.drawCircle(x, y, 22f * density, fillPaint)
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(heading)
        fillPaint.color = Color.WHITE
        canvas.drawPath(arrow, fillPaint)
        ringPaint.color = Color.BLACK
        ringPaint.strokeWidth = 2.5f * density
        canvas.drawPath(arrow, ringPaint)
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent, mapView: MapView): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) onTouch()
        return false
    }

    override fun onSingleTapConfirmed(event: MotionEvent, mapView: MapView): Boolean {
        val n = geoPoints.size
        if (n == 0) return false
        val best = trackCache.findNearestTapIndex(
            geoPoints = geoPoints,
            projection = mapView.projection,
            tapX = event.x,
            tapY = event.y,
            threshold = TAP_THRESHOLD_DP * density,
            screen = screen,
        )
        if (best >= 0) {
            onTap(best)
            mapView.invalidate()
            return true
        }
        return false
    }

    override fun onDetach(mapView: MapView?) {
        super.onDetach(mapView)
        trackCache.recycle()
        hasLastCamera = false
        cursorCacheValid = false
    }
}
