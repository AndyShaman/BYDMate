package com.bydmate.app.ui.widget

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bydmate.app.ui.components.socColor as componentsSocColor
import com.bydmate.app.ui.theme.BydColors
import com.bydmate.app.ui.theme.widgetCalmColors

/**
 * Look of the floating widget. Geometry, rows and tap zones are the same in every theme.
 * A new theme needs an entry here, its [widgetStyle] and [widgetOutline] branches and a label in
 * Settings; the picker lists [entries] by itself.
 */
enum class WidgetTheme(val key: String, val defaultAlpha: Float) {
    CLASSIC("classic", defaultAlpha = 1.0f),
    CALM("calm", defaultAlpha = 0.62f),
    ;

    companion object {
        fun fromKey(key: String?): WidgetTheme? = entries.firstOrNull { it.key == key }
    }
}

/** The selected theme with the opacity the user set for it. */
data class WidgetLook(val theme: WidgetTheme, val alpha: Float)

/** What is drawn along the edge of the widget card. */
internal enum class WidgetOutline { STATUS_STATIC, STATUS_SNAKE, NONE, CRITICAL, LISTENING_PULSE }

internal fun widgetOutline(theme: WidgetTheme, status: Status, listening: Boolean): WidgetOutline = when (theme) {
    WidgetTheme.CLASSIC -> if (listening) WidgetOutline.STATUS_SNAKE else WidgetOutline.STATUS_STATIC
    WidgetTheme.CALM -> when {
        listening -> WidgetOutline.LISTENING_PULSE
        status == Status.CRIT -> WidgetOutline.CRITICAL
        else -> WidgetOutline.NONE
    }
}

/**
 * Least opacity the card may have in [status]. Red and yellow have next to no contrast on a see-through
 * card over a light map, so calm gets denser exactly when it has something to warn about.
 */
internal fun widgetAlphaFloor(theme: WidgetTheme, status: Status): Float = when (theme) {
    WidgetTheme.CLASSIC -> 0f
    WidgetTheme.CALM -> when (status) {
        Status.WARN -> 0.9f
        Status.CRIT -> 1f
        Status.OK, Status.NO_DATA -> 0f
    }
}

/** Everything the widget and its buttons paint with, resolved for one theme and one day/night mode. */
@Immutable
internal data class WidgetStyle(
    /** Opacity of the whole widget, text included. */
    val contentAlpha: Float,
    val cardFill: Brush,
    val cornerRadius: Dp,
    val horizontalPadding: Dp,
    val elevation: Dp,
    /** Thin light line along the top edge, drawn only while there is no outline. Null = none. */
    val topHighlight: Color?,
    val divider: Color,
    val text: Color,
    val unit: Color,
    val icon: Color,
    val fuelIcon: Color,
    val warn: Color,
    val crit: Color,
    val listening: Color,
    /** True: SOC is always coloured and 12V never is. False: only an out-of-range value takes a colour. */
    val socAlwaysColored: Boolean,
    /** True: the consumption figure takes the trend colour. False: only the arrow does. */
    val trendColorsValue: Boolean,
    val fontFamily: FontFamily,
    val tabularDigits: Boolean,
    val serviceWeight: FontWeight?,
    val socWeight: FontWeight,
    val rangeWeight: FontWeight,
    val unitWeight: FontWeight,
    val buttonFill: Brush,
    val buttonBorder: Color?,
    val buttonContent: Color,
    /** How far a button travels while sliding out. A see-through card must not show it underneath. */
    val buttonSlide: Dp,
    private val palette: BydColors,
) {
    fun socColor(soc: Int?): Color = when {
        !socAlwaysColored -> valueColor(socStatus(soc), normal = text)
        soc == null -> palette.textMuted
        // Same coloring as DashboardScreen's SOC ring and the widget border (BatteryThresholds).
        else -> componentsSocColor(soc, palette)
    }

    fun v12Color(v12: Double?): Color =
        if (socAlwaysColored) text else valueColor(v12Status(v12), normal = text)

    fun v12IconColor(v12: Double?): Color =
        if (socAlwaysColored) icon else valueColor(v12Status(v12), normal = icon)

    private fun valueColor(status: Status, normal: Color): Color = when (status) {
        Status.WARN -> warn
        Status.CRIT -> crit
        Status.OK, Status.NO_DATA -> normal
    }
}

/** [alpha] is the opacity slider: classic fades as a whole, calm fades its card and keeps the text readable. */
internal fun widgetStyle(
    theme: WidgetTheme,
    colors: BydColors,
    alpha: Float = theme.defaultAlpha,
): WidgetStyle = when (theme) {
    WidgetTheme.CLASSIC -> classicStyle(colors, alpha)
    WidgetTheme.CALM -> calmStyle(colors, alpha)
}

/** Scales a fill's [designed] alpha: unchanged at the theme default, solid at 1, towards clear below. */
internal fun calmFillAlpha(designed: Float, alpha: Float): Float {
    val default = WidgetTheme.CALM.defaultAlpha
    return if (alpha <= default) designed * alpha / default
    else designed + (1f - designed) * (alpha - default) / (1f - default)
}

private fun classicStyle(colors: BydColors, alpha: Float) = WidgetStyle(
    contentAlpha = alpha,
    cardFill = SolidColor(colors.cardSurface),
    cornerRadius = 14.dp,
    horizontalPadding = 14.dp,
    elevation = 8.dp,
    topHighlight = null,
    divider = colors.divider,
    text = colors.textPrimary,
    unit = colors.textPrimary,
    icon = colors.textMuted,
    fuelIcon = colors.accentOrange,
    warn = colors.socYellow,
    crit = colors.socRed,
    listening = colors.accentBlue,
    socAlwaysColored = true,
    trendColorsValue = true,
    fontFamily = FontFamily.Monospace,
    tabularDigits = false,
    serviceWeight = null,
    socWeight = FontWeight.Bold,
    rangeWeight = FontWeight.ExtraBold,
    unitWeight = FontWeight.SemiBold,
    buttonFill = SolidColor(colors.cardSurfaceElevated),
    buttonBorder = colors.cardBorder,
    buttonContent = colors.accentGreen,
    buttonSlide = WidgetButtonLayout.BUTTON_DP.dp,
    palette = colors,
)

/** Translucent card without a border: closer to the head unit's own home screen cards. */
private fun calmStyle(colors: BydColors, alpha: Float): WidgetStyle {
    val calm = widgetCalmColors(colors.isLight)
    // Bottom left to top right; an infinite coordinate resolves to the size of the card.
    val fill = Brush.linearGradient(
        colors = listOf(calm.fillStart, calm.fillEnd).map { it.copy(alpha = calmFillAlpha(it.alpha, alpha)) },
        start = Offset(0f, Float.POSITIVE_INFINITY),
        end = Offset(Float.POSITIVE_INFINITY, 0f),
    )
    return WidgetStyle(
        contentAlpha = 1f,
        cardFill = fill,
        cornerRadius = 16.dp,
        horizontalPadding = 16.dp,
        elevation = 0.dp,
        topHighlight = calm.highlight,
        divider = calm.divider,
        text = calm.text,
        unit = calm.icon,
        icon = calm.icon,
        fuelIcon = calm.icon,
        warn = colors.socYellow,
        crit = colors.socRed,
        listening = colors.accentBlue,
        socAlwaysColored = false,
        trendColorsValue = false,
        fontFamily = FontFamily.Default,
        tabularDigits = true,
        serviceWeight = FontWeight.Medium,
        socWeight = FontWeight.SemiBold,
        rangeWeight = FontWeight.Bold,
        unitWeight = FontWeight.Medium,
        buttonFill = fill,
        buttonBorder = null,
        buttonContent = calm.text,
        buttonSlide = WidgetButtonLayout.GAP_DP.dp,
        palette = colors,
    )
}
