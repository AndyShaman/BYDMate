package com.bydmate.app.ui.tech

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.ui.components.bydGlassSurface
import com.bydmate.app.ui.theme.BydTheme
import kotlin.math.roundToInt

/** Height of the car silhouette; its viewport is 160 x 260, so 1 viewport unit = 0.5 dp. */
private val CAR_HEIGHT = 130.dp
internal const val CAR_VIEWPORT_W = 160f
internal const val CAR_VIEWPORT_H = 260f

/** Wheel rectangles in viewport units (x, top, bottom), front then rear axle; width 22, rx 5. */
private const val WHEEL_W = 22f
private const val WHEEL_RX = 5f
private const val FRONT_TOP = 42f
private const val FRONT_BOTTOM = 90f
private const val REAR_TOP = 170f
private const val REAR_BOTTOM = 220f

/** Leader lines, viewport units: from the wheel side outwards at the axle's height. */
internal const val FRONT_LEAD_Y = 66f
internal const val REAR_LEAD_Y = 195f
private const val LEAD_REACH = 36f

/** Distance from the car's centre line to the inner edge of each tile. */
private val TILE_GAP = 62.dp

/**
 * Top view of the car (mock car B): a line runs from each wheel to its tile, so it is plain
 * which wheel each pressure belongs to. Tiles size to their text, so both lines show at any font
 * scale; the block grows when the tiles outgrow the car. Click handling lives on the parent section.
 */
@Composable
internal fun TyreTopView(state: TechPanelUiState) {
    val deviates = TechPanelVisuals.tyreDeviates(
        listOf(state.tirePressFL, state.tirePressFR, state.tirePressRL, state.tirePressRR)
    )
    Layout(
        content = {
            CarTopImage(deviates.map { if (it) WheelTint.WARN else WheelTint.NORMAL })
            TyreTile(state.tirePressFL, state.tyreTempFL, deviates[0], state.pressureUnit)
            TyreTile(state.tirePressFR, state.tyreTempFR, deviates[1], state.pressureUnit)
            TyreTile(state.tirePressRL, state.tyreTempRL, deviates[2], state.pressureUnit)
            TyreTile(state.tirePressRR, state.tyreTempRR, deviates[3], state.pressureUnit)
        },
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
    ) { measurables, constraints ->
        val placeables = measurables.map { it.measure(Constraints()) }
        val car = placeables[0]
        val tiles = placeables.drop(1)
        val k = car.height / CAR_VIEWPORT_H
        val frontY = FRONT_LEAD_Y * k
        val rearY = REAR_LEAD_Y * k
        // Tall tiles (font 1,3) may reach past the car: move the car down and grow instead of clipping.
        val top = maxOf(0f, tiles[0].height / 2f - frontY, tiles[1].height / 2f - frontY)
        val height = maxOf(
            car.height + top,
            rearY + top + tiles[2].height / 2f,
            rearY + top + tiles[3].height / 2f,
        )
        val centre = constraints.maxWidth / 2
        val gap = TILE_GAP.roundToPx()
        layout(constraints.maxWidth, height.roundToInt()) {
            fun y(axle: Float, h: Int) = (axle + top - h / 2f).roundToInt()
            car.place(centre - car.width / 2, top.roundToInt())
            tiles[0].place(centre - gap - tiles[0].width, y(frontY, tiles[0].height))
            tiles[1].place(centre + gap, y(frontY, tiles[1].height))
            tiles[2].place(centre - gap - tiles[2].width, y(rearY, tiles[2].height))
            tiles[3].place(centre + gap, y(rearY, tiles[3].height))
        }
    }
}

/** How a wheel of the drawing is coloured: as the car, yellow for a deviating tyre, blue for one to be written. */
internal enum class WheelTint { NORMAL, WARN, CHANGE }

private class CarTopPaths {
    val body: Path = PathParser().parsePathString(CAR_PATH_BODY).toPath()
    val windshieldFront: Path = PathParser().parsePathString(CAR_PATH_WINDSHIELD_FRONT).toPath()
    val windshieldRear: Path = PathParser().parsePathString(CAR_PATH_WINDSHIELD_REAR).toPath()
    val roof: Path = PathParser().parsePathString(CAR_PATH_ROOF).toPath()
    val lights: Path = PathParser().parsePathString(CAR_PATH_LIGHTS).toPath()
    val mirrors: Path = PathParser().parsePathString(CAR_PATH_MIRRORS).toPath()
}

/**
 * The silhouette with the leader lines under it and the wheels over it, wheels in the tile colour;
 * [leadReach] is the line length in viewport units.
 */
@Composable
internal fun CarTopImage(tints: List<WheelTint>, height: Dp = CAR_HEIGHT, leadReach: Float = LEAD_REACH) {
    val colors = BydTheme.colors
    val polish = BydTheme.polish
    val paths = remember { CarTopPaths() }
    val bodyBrush = remember(colors) {
        Brush.verticalGradient(
            colors = if (colors.isLight) {
                listOf(colors.navyMid, colors.cardSurfaceElevated)
            } else {
                listOf(colors.cardSurfaceElevated, colors.cardSurface)
            },
            startY = 2f,
            endY = 258f,
        )
    }
    val hoodSpecularBrush = remember(polish) {
        Brush.linearGradient(
            0f to polish.carSpecular,
            0.55f to Color.Transparent,
            start = Offset(-56f, 8f),
            end = Offset(56f, 128f),
        )
    }
    val glassFill = if (colors.isLight) colors.cardBorder else colors.textMuted.copy(alpha = 0.45f)
    val roofFill = if (colors.isLight) colors.cardSurfaceElevated else colors.navyMid
    val mirrorFill = if (colors.isLight) colors.navyMid else colors.cardSurfaceElevated

    Canvas(
        modifier = Modifier.size(width = height * (CAR_VIEWPORT_W / CAR_VIEWPORT_H), height = height),
    ) {
        val k = size.height / CAR_VIEWPORT_H
        val line = 2f * k
        for (y in listOf(FRONT_LEAD_Y, REAR_LEAD_Y)) {
            drawLine(colors.cardBorder, Offset(0f, y * k), Offset(-leadReach * k, y * k), line)
            drawLine(colors.cardBorder, Offset(size.width, y * k), Offset(size.width + leadReach * k, y * k), line)
        }
        withTransform({
            scale(scaleX = k, scaleY = k, pivot = Offset.Zero)
            translate(left = CAR_VIEWPORT_W / 2f, top = 0f)
        }) {
            // Two-layer 2.5D ground drop shadow extending visibly past body flanks and rear bumper
            withTransform({
                translate(top = CAR_SHADOW_OUTER_OFFSET_Y)
                scale(
                    scaleX = CAR_SHADOW_OUTER_SCALE_X,
                    scaleY = CAR_SHADOW_OUTER_SCALE_Y,
                    pivot = Offset(0f, CAR_VIEWPORT_H / 2f),
                )
            }) {
                drawPath(
                    paths.body,
                    color = polish.carGroundShadow.copy(alpha = polish.carGroundShadow.alpha * CAR_SHADOW_OUTER_ALPHA),
                )
            }
            withTransform({
                translate(top = CAR_SHADOW_INNER_OFFSET_Y)
                scale(
                    scaleX = CAR_SHADOW_INNER_SCALE_X,
                    scaleY = CAR_SHADOW_INNER_SCALE_Y,
                    pivot = Offset(0f, CAR_VIEWPORT_H / 2f),
                )
            }) {
                drawPath(paths.body, color = polish.carGroundShadow)
            }
            drawPath(paths.body, brush = bodyBrush)
            clipPath(paths.body) {
                drawRect(
                    brush = hoodSpecularBrush,
                    topLeft = Offset(-64f, 2f),
                    size = Size(128f, 128f),
                )
            }
            drawPath(paths.body, color = polish.glassBorder, style = Stroke(width = 2f, join = StrokeJoin.Round))
            drawPath(paths.windshieldFront, color = glassFill)
            drawPath(paths.windshieldRear, color = glassFill)
            drawPath(paths.roof, color = roofFill)
            drawPath(paths.lights, color = colors.textMuted, style = Stroke(width = 2f, cap = StrokeCap.Round))
            drawPath(paths.mirrors, color = mirrorFill)
            drawPath(paths.mirrors, color = colors.cardBorder, style = Stroke(width = 2f, join = StrokeJoin.Round))
        }
        val wheels = listOf(
            0f to (FRONT_TOP to FRONT_BOTTOM),
            CAR_VIEWPORT_W - WHEEL_W to (FRONT_TOP to FRONT_BOTTOM),
            0f to (REAR_TOP to REAR_BOTTOM),
            CAR_VIEWPORT_W - WHEEL_W to (REAR_TOP to REAR_BOTTOM),
        )
        wheels.forEachIndexed { i, (x, ys) ->
            val topLeft = Offset(x * k, ys.first * k)
            val wheel = Size(WHEEL_W * k, (ys.second - ys.first) * k)
            val radius = CornerRadius(WHEEL_RX * k)
            val (fill, stroke) = when (tints[i]) {
                WheelTint.WARN -> colors.socYellow.copy(alpha = WHEEL_FILL_ALPHA) to colors.socYellow
                WheelTint.CHANGE -> colors.accentBlue.copy(alpha = WHEEL_FILL_ALPHA) to colors.accentBlue
                WheelTint.NORMAL -> colors.navyMid to colors.cardBorder
            }
            drawRoundRect(fill, topLeft, wheel, radius)
            drawRoundRect(stroke, topLeft, wheel, radius, style = Stroke(line))
        }
    }
}

private const val CAR_PATH_BODY =
    "M-58,44C-52,14 -30,2 0,2C30,2 52,14 58,44L63,80L64,190L60,225" +
        "C56,248 40,258 0,258C-40,258 -56,248 -60,225L-64,190L-63,80Z"
private const val CAR_PATH_WINDSHIELD_FRONT =
    "M-44,84C-30,74 30,74 44,84L40,112C20,106 -20,106 -40,112Z"
private const val CAR_PATH_WINDSHIELD_REAR =
    "M-40,178C-20,184 20,184 40,178L44,204C30,212 -30,212 -44,204Z"
private const val CAR_PATH_ROOF =
    "M-38,118C-20,114 20,114 38,118L38,172C20,176 -20,176 -38,172Z"
private const val CAR_PATH_LIGHTS =
    "M-46,30C-40,22 -30,16 -18,13M46,30C40,22 30,16 18,13" +
        "M-48,246C-40,250 -28,252 -18,252M48,246C40,250 28,252 18,252"
private const val CAR_PATH_MIRRORS =
    "M-63,92L-74,94C-77,96 -74,101 -70,101L-63,101Z" +
        "M63,92L74,94C77,96 74,101 70,101L63,101Z"
private const val WHEEL_FILL_ALPHA = 0.45f
private const val CAR_SHADOW_OUTER_SCALE_X = 1.20f
private const val CAR_SHADOW_OUTER_SCALE_Y = 1.02f
private const val CAR_SHADOW_OUTER_OFFSET_Y = 3f
private const val CAR_SHADOW_OUTER_ALPHA = 0.45f
private const val CAR_SHADOW_INNER_SCALE_X = 1.11f
private const val CAR_SHADOW_INNER_SCALE_Y = 1.015f
private const val CAR_SHADOW_INNER_OFFSET_Y = 2f

private const val KPA_PER_BAR = 100.0

/** Formats kPa tyre pressure in the chosen unit; bar keeps the original 2-decimal string, psi is whole. */
@Composable
internal fun formatTyrePressure(pressureKpa: Int?, unit: TyrePressureUnit.Unit): String {
    val bar = pressureKpa?.let { it / KPA_PER_BAR } ?: return DASH
    return when (unit) {
        TyrePressureUnit.Unit.BAR -> stringResource(R.string.tech_value_tyre_pressure, bar)
        TyrePressureUnit.Unit.PSI -> stringResource(
            R.string.tech_value_tyre_pressure_psi,
            TyrePressureUnit.convert(bar, unit).roundToInt(),
        )
    }
}

@Composable
private fun TyreTile(pressureKpa: Int?, tempC: Int?, deviates: Boolean, pressureUnit: TyrePressureUnit.Unit) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier
            .height(IntrinsicSize.Min)
            .bydGlassSurface(
                cornerRadius = 10.dp,
                accentWash = if (deviates) colors.socYellowBg else null,
                borderOverride = if (deviates) colors.socYellowBorder else null,
            )
    ) {
        Box(
            modifier = Modifier
                .width(4.dp)
                .fillMaxHeight()
                .background(if (deviates) colors.socYellow else colors.accentGreen)
        )
        Column(modifier = Modifier.padding(start = 8.dp, end = 10.dp, top = 3.dp, bottom = 3.dp)) {
            Text(
                formatTyrePressure(pressureKpa, pressureUnit),
                color = colors.textPrimary,
                fontSize = 13.sp,
                // Tight lines as in the mock: the theme's 22sp would push front and rear tiles
                // into each other at font scale 1,3.
                lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
            Text(
                tempC?.let { stringResource(R.string.tech_value_deg, it) } ?: DASH,
                color = colors.textSecondary,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
            )
        }
    }
}
