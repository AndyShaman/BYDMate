package com.bydmate.app.ui.yearinreview

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.bydmate.app.domain.yearinreview.YearRole

/** Minimalist Canvas vector icons for all 15 [YearRole] archetypes plus the fact lightning bolt. */
internal object YearInReviewRoleIcons {

    private const val STROKE_RATIO = 0.07f

    fun draw(canvas: Canvas, role: YearRole, bounds: RectF, accentColor: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.STROKE
            strokeWidth = (bounds.width() * STROKE_RATIO).coerceAtLeast(3f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val ops = iconSpecs.getValue(role)
        for (op in ops) {
            drawOp(canvas, bounds, paint, op)
        }
    }

    /** Draws a solid lightning bolt icon used before each highlight fact row. */
    fun drawFactBolt(canvas: Canvas, bounds: RectF, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        val path = buildPolyPath(
            bounds = bounds,
            pts = floatArrayOf(
                0.62f, 0.04f,
                0.12f, 0.54f,
                0.46f, 0.54f,
                0.34f, 0.96f,
                0.88f, 0.44f,
                0.54f, 0.44f,
            ),
            closed = true,
        )
        canvas.drawPath(path, paint)
    }

    private fun drawOp(canvas: Canvas, b: RectF, paint: Paint, op: IconOp) {
        when (op) {
            is IconOp.Poly -> canvas.drawPath(buildPolyPath(b, op.pts, op.closed), paint)
            is IconOp.Line -> canvas.drawLine(
                x(b, op.x1),
                y(b, op.y1),
                x(b, op.x2),
                y(b, op.y2),
                paint,
            )
            is IconOp.Circle -> canvas.drawCircle(
                x(b, op.cx),
                y(b, op.cy),
                b.width() * op.r,
                paint,
            )
            is IconOp.Arc -> canvas.drawArc(
                RectF(x(b, op.l), y(b, op.t), x(b, op.r), y(b, op.b)),
                op.startAngle,
                op.sweepAngle,
                false,
                paint,
            )
            is IconOp.Cubic -> {
                val path = Path().apply {
                    moveTo(x(b, op.sx), y(b, op.sy))
                    for (seg in op.segments) {
                        cubicTo(
                            x(b, seg[0]),
                            y(b, seg[1]),
                            x(b, seg[2]),
                            y(b, seg[3]),
                            x(b, seg[4]),
                            y(b, seg[5]),
                        )
                    }
                    if (op.closed) close()
                }
                canvas.drawPath(path, paint)
            }
        }
    }

    private fun buildPolyPath(bounds: RectF, pts: FloatArray, closed: Boolean): Path = Path().apply {
        moveTo(x(bounds, pts[0]), y(bounds, pts[1]))
        var i = 2
        while (i + 1 < pts.size) {
            lineTo(x(bounds, pts[i]), y(bounds, pts[i + 1]))
            i += 2
        }
        if (closed) close()
    }

    private fun x(b: RectF, nx: Float): Float = b.left + b.width() * nx
    private fun y(b: RectF, ny: Float): Float = b.top + b.height() * ny

    private val iconSpecs: Map<YearRole, List<IconOp>> = mapOf(
        YearRole.FIRST_MILES to listOf(
            IconOp.Line(0.24f, 0.86f, 0.24f, 0.14f),
            IconOp.Poly(floatArrayOf(0.24f, 0.16f, 0.82f, 0.30f, 0.24f, 0.48f), closed = true),
            IconOp.Line(0.12f, 0.86f, 0.86f, 0.86f),
        ),
        YearRole.HYBRID_TRICKSTER to listOf(
            IconOp.Poly(
                floatArrayOf(0.44f, 0.12f, 0.14f, 0.54f, 0.34f, 0.54f, 0.24f, 0.88f, 0.54f, 0.44f, 0.34f, 0.44f),
                closed = true,
            ),
            IconOp.Cubic(
                sx = 0.74f,
                sy = 0.28f,
                segments = listOf(
                    floatArrayOf(0.92f, 0.54f, 0.92f, 0.84f, 0.74f, 0.84f),
                    floatArrayOf(0.56f, 0.84f, 0.56f, 0.54f, 0.74f, 0.28f),
                ),
                closed = true,
            ),
        ),
        YearRole.ALL_RANGE_TANK to listOf(
            IconOp.Poly(
                floatArrayOf(0.50f, 0.10f, 0.84f, 0.24f, 0.80f, 0.58f, 0.50f, 0.90f, 0.20f, 0.58f, 0.16f, 0.24f),
                closed = true,
            ),
            IconOp.Poly(
                floatArrayOf(0.50f, 0.32f, 0.64f, 0.50f, 0.50f, 0.68f, 0.36f, 0.50f),
                closed = true,
            ),
        ),
        YearRole.ECO_NINJA to listOf(
            IconOp.Poly(
                floatArrayOf(0.46f, 0.10f, 0.12f, 0.52f, 0.34f, 0.52f, 0.24f, 0.88f, 0.54f, 0.44f, 0.34f, 0.44f),
                closed = true,
            ),
            IconOp.Cubic(
                sx = 0.56f,
                sy = 0.86f,
                segments = listOf(
                    floatArrayOf(0.54f, 0.56f, 0.72f, 0.46f, 0.90f, 0.46f),
                    floatArrayOf(0.90f, 0.74f, 0.76f, 0.88f, 0.56f, 0.86f),
                ),
                closed = true,
            ),
            IconOp.Line(0.56f, 0.86f, 0.78f, 0.60f),
        ),
        YearRole.KILOWATT_BOSS to listOf(
            IconOp.Poly(
                floatArrayOf(0.62f, 0.08f, 0.20f, 0.54f, 0.48f, 0.54f, 0.36f, 0.92f, 0.80f, 0.44f, 0.52f, 0.44f),
                closed = true,
            ),
        ),
        YearRole.HIGHWAY_VOYAGER to listOf(
            IconOp.Line(0.14f, 0.88f, 0.38f, 0.16f),
            IconOp.Line(0.86f, 0.88f, 0.62f, 0.16f),
            IconOp.Line(0.24f, 0.16f, 0.76f, 0.16f),
            IconOp.Line(0.50f, 0.28f, 0.50f, 0.40f),
            IconOp.Line(0.50f, 0.52f, 0.50f, 0.66f),
            IconOp.Line(0.50f, 0.76f, 0.50f, 0.88f),
        ),
        YearRole.NIGHT_PHANTOM to listOf(
            IconOp.Cubic(
                sx = 0.48f,
                sy = 0.14f,
                segments = listOf(
                    floatArrayOf(0.14f, 0.18f, 0.08f, 0.72f, 0.44f, 0.86f),
                    floatArrayOf(0.66f, 0.92f, 0.84f, 0.78f, 0.88f, 0.62f),
                    floatArrayOf(0.60f, 0.70f, 0.38f, 0.44f, 0.48f, 0.14f),
                ),
                closed = true,
            ),
            IconOp.Poly(
                floatArrayOf(0.76f, 0.14f, 0.60f, 0.38f, 0.72f, 0.38f, 0.66f, 0.56f, 0.86f, 0.32f, 0.74f, 0.32f),
                closed = true,
            ),
        ),
        YearRole.DAWN_DRIVER to listOf(
            IconOp.Line(0.10f, 0.76f, 0.90f, 0.76f),
            IconOp.Arc(0.24f, 0.50f, 0.76f, 1.02f, 180f, 180f),
            IconOp.Line(0.50f, 0.36f, 0.50f, 0.16f),
            IconOp.Line(0.26f, 0.48f, 0.16f, 0.34f),
            IconOp.Line(0.74f, 0.48f, 0.84f, 0.34f),
        ),
        YearRole.WEEKEND_KING to listOf(
            IconOp.Poly(
                floatArrayOf(0.14f, 0.72f, 0.14f, 0.34f, 0.34f, 0.52f, 0.50f, 0.22f, 0.66f, 0.52f, 0.86f, 0.34f, 0.86f, 0.72f),
                closed = true,
            ),
            IconOp.Line(0.14f, 0.84f, 0.86f, 0.84f),
        ),
        YearRole.MOBILE_LOUNGE to listOf(
            IconOp.Poly(floatArrayOf(0.14f, 0.56f, 0.14f, 0.82f, 0.86f, 0.82f, 0.86f, 0.56f), closed = false),
            IconOp.Poly(floatArrayOf(0.24f, 0.58f, 0.24f, 0.46f, 0.76f, 0.46f, 0.76f, 0.58f), closed = false),
            IconOp.Arc(0.22f, 0.14f, 0.78f, 0.54f, 225f, 90f),
            IconOp.Arc(0.34f, 0.24f, 0.66f, 0.48f, 225f, 90f),
        ),
        YearRole.FAST_CHARGE_HUNTER to listOf(
            IconOp.Arc(0.10f, 0.10f, 0.90f, 0.90f, -45f, 290f),
            IconOp.Poly(
                floatArrayOf(0.54f, 0.22f, 0.32f, 0.54f, 0.50f, 0.54f, 0.44f, 0.80f, 0.68f, 0.46f, 0.50f, 0.46f),
                closed = true,
            ),
        ),
        YearRole.HOME_CHARGER_ZEN to listOf(
            IconOp.Poly(floatArrayOf(0.10f, 0.48f, 0.50f, 0.14f, 0.90f, 0.48f), closed = false),
            IconOp.Poly(floatArrayOf(0.20f, 0.42f, 0.20f, 0.86f, 0.80f, 0.86f, 0.80f, 0.42f), closed = false),
            IconOp.Poly(
                floatArrayOf(0.53f, 0.36f, 0.38f, 0.58f, 0.50f, 0.58f, 0.46f, 0.76f, 0.62f, 0.54f, 0.50f, 0.54f),
                closed = true,
            ),
        ),
        YearRole.CITY_SPRINTER to listOf(
            IconOp.Poly(floatArrayOf(0.12f, 0.84f, 0.12f, 0.46f, 0.34f, 0.46f, 0.34f, 0.84f), closed = false),
            IconOp.Poly(floatArrayOf(0.34f, 0.84f, 0.34f, 0.20f, 0.64f, 0.20f, 0.64f, 0.84f), closed = false),
            IconOp.Poly(floatArrayOf(0.64f, 0.84f, 0.64f, 0.38f, 0.88f, 0.38f, 0.88f, 0.84f), closed = false),
            IconOp.Line(0.08f, 0.84f, 0.92f, 0.84f),
        ),
        YearRole.NONSTOP_DRIVER to listOf(
            IconOp.Cubic(
                sx = 0.50f,
                sy = 0.50f,
                segments = listOf(
                    floatArrayOf(0.34f, 0.20f, 0.10f, 0.24f, 0.10f, 0.50f),
                    floatArrayOf(0.10f, 0.76f, 0.34f, 0.80f, 0.50f, 0.50f),
                    floatArrayOf(0.66f, 0.20f, 0.90f, 0.24f, 0.90f, 0.50f),
                    floatArrayOf(0.90f, 0.76f, 0.66f, 0.80f, 0.50f, 0.50f),
                ),
                closed = false,
            ),
        ),
        YearRole.STEADY_FORCE to listOf(
            IconOp.Circle(0.50f, 0.50f, 0.38f),
            IconOp.Cubic(
                sx = 0.22f,
                sy = 0.50f,
                segments = listOf(
                    floatArrayOf(0.34f, 0.30f, 0.42f, 0.30f, 0.50f, 0.50f),
                    floatArrayOf(0.58f, 0.70f, 0.66f, 0.70f, 0.78f, 0.50f),
                ),
                closed = false,
            ),
        ),
    )

    private sealed interface IconOp {
        class Poly(val pts: FloatArray, val closed: Boolean) : IconOp
        data class Line(val x1: Float, val y1: Float, val x2: Float, val y2: Float) : IconOp
        data class Circle(val cx: Float, val cy: Float, val r: Float) : IconOp
        data class Arc(
            val l: Float,
            val t: Float,
            val r: Float,
            val b: Float,
            val startAngle: Float,
            val sweepAngle: Float,
        ) : IconOp

        class Cubic(val sx: Float, val sy: Float, val segments: List<FloatArray>, val closed: Boolean) : IconOp
    }
}
