@file:Suppress("MatchingDeclarationName")

package com.bydmate.app.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * Semantic color tokens for BYDMate Design System v5 (Dark and Light themes).
 * Flat value-only @Immutable class (no collections) for Compose Strong Skipping Mode.
 */
@Immutable
@Suppress("LongParameterList")
data class BydColors(
    val isLight: Boolean,
    val navyDark: Color,
    val navyDeep: Color,
    val navyMid: Color,
    val cardSurface: Color,
    val cardSurfaceElevated: Color,
    val cardBorder: Color,
    val divider: Color,
    val barTrack: Color,
    val accentGreen: Color,
    val accentGreenBg: Color,
    val accentGreenBorder: Color,
    val onAccent: Color,
    val accentBlue: Color,
    val accentBlueBg: Color,
    val accentOrange: Color,
    val accentTeal: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val socGreen: Color,
    val socYellow: Color,
    val socYellowBg: Color,
    val socYellowBorder: Color,
    val socRed: Color,
    val socRedBg: Color,
    val socRedBorder: Color,
    val onDanger: Color,
    val consumptionGood: Color,
    val consumptionMid: Color,
    val consumptionBad: Color,
    val chartGrid: Color,
    val navBarBackground: Color,
    val navIndicator: Color,
    val navInactive: Color,
    val scrim: Color,
)

val DarkBydColors = BydColors(
    isLight = false,
    navyDark = Color(0xFF0A1628),
    navyDeep = Color(0xFF0D1B2A),
    navyMid = Color(0xFF1B2838),
    cardSurface = Color(0xFF162032),
    cardSurfaceElevated = Color(0xFF1D2940),
    cardBorder = Color(0xFF2A3A52),
    divider = Color(0xFF26354D),
    barTrack = Color(0xFF1B2838),
    accentGreen = Color(0xFF4ADE80),
    accentGreenBg = Color(0x214ADE80),
    accentGreenBorder = Color(0x594ADE80),
    onAccent = Color(0xFF0A1628),
    accentBlue = Color(0xFF60A5FA),
    accentBlueBg = Color(0x2460A5FA),
    accentOrange = Color(0xFFFB923C),
    accentTeal = Color(0xFF2DD4BF),
    textPrimary = Color(0xFFE2E8F0),
    textSecondary = Color(0xFF94A3B8),
    textMuted = Color(0xFF64748B),
    socGreen = Color(0xFF4ADE80),
    socYellow = Color(0xFFFBBF24),
    socYellowBg = Color(0x24FBBF24),
    socYellowBorder = Color(0x6BFBBF24),
    socRed = Color(0xFFEF4444),
    socRedBg = Color(0x26EF4444),
    socRedBorder = Color(0x73EF4444),
    onDanger = Color(0xFF0A1628),
    consumptionGood = Color(0xFF4ADE80),
    consumptionMid = Color(0xFFFBBF24),
    consumptionBad = Color(0xFFEF4444),
    chartGrid = Color(0xFF1E3048),
    navBarBackground = Color(0xFF0F1923),
    navIndicator = Color(0xFF1B3A4B),
    navInactive = Color(0xFF64748B),
    scrim = Color(0xB8050A14),
)

val LightBydColors = BydColors(
    isLight = true,
    navyDark = Color(0xFFE8EEF5),
    navyDeep = Color(0xFFDFE7F0),
    navyMid = Color(0xFFEDF2F7),
    cardSurface = Color(0xFFFFFFFF),
    cardSurfaceElevated = Color(0xFFF4F7FB),
    cardBorder = Color(0xFFCBD5E1),
    divider = Color(0xFFE2E8F0),
    barTrack = Color(0xFFE2E8F0),
    accentGreen = Color(0xFF15803D),
    accentGreenBg = Color(0x1C15803D),
    accentGreenBorder = Color(0x5915803D),
    onAccent = Color(0xFFFFFFFF),
    accentBlue = Color(0xFF1D4ED8),
    accentBlueBg = Color(0x1A1D4ED8),
    accentOrange = Color(0xFFC2410C),
    accentTeal = Color(0xFF0F766E),
    textPrimary = Color(0xFF0F172A),
    textSecondary = Color(0xFF475569),
    textMuted = Color(0xFF64748B),
    socGreen = Color(0xFF15803D),
    socYellow = Color(0xFFB45309),
    socYellowBg = Color(0x1CB45309),
    socYellowBorder = Color(0x61B45309),
    socRed = Color(0xFFB91C1C),
    socRedBg = Color(0x1CB91C1C),
    socRedBorder = Color(0x61B91C1C),
    onDanger = Color(0xFFFFFFFF),
    consumptionGood = Color(0xFF15803D),
    consumptionMid = Color(0xFFB45309),
    consumptionBad = Color(0xFFB91C1C),
    chartGrid = Color(0xFFCBD5E1),
    navBarBackground = Color(0xFFF8FAFC),
    navIndicator = Color(0x1F15803D),
    navInactive = Color(0xFF64748B),
    scrim = Color(0x850F172A),
)

/** Theme tokens for the seasonal Dashboard entry button (Variant 2B snowflake badge). */
@Immutable
data class SeasonalBadgeColors(
    val circleFill: Color,
    val circleBorder: Color,
    val halo: Color,
    val snowflake: Color,
    val label: Color,
)

val DarkSeasonalBadgeColors = SeasonalBadgeColors(
    circleFill = Color(0x9E0E2238),
    circleBorder = Color(0x577DD3FC),
    halo = Color(0x337DD3FC),
    snowflake = Color(0xFFBAE6FD),
    label = Color(0xFFFBBF24),
)

val LightSeasonalBadgeColors = SeasonalBadgeColors(
    circleFill = Color(0xD9FFFFFF),
    circleBorder = Color(0x610284C7),
    halo = Color(0x280284C7),
    snowflake = Color(0xFF0284C7),
    label = Color(0xFF9A4D00),
)

fun seasonalBadgeColors(isLight: Boolean): SeasonalBadgeColors =
    if (isLight) LightSeasonalBadgeColors else DarkSeasonalBadgeColors

/** Tokens of the floating widget's "Calm" theme: a translucent card, so most of them carry alpha. */
@Immutable
data class WidgetCalmColors(
    val fillStart: Color,
    val fillEnd: Color,
    val highlight: Color,
    val text: Color,
    val icon: Color,
    val divider: Color,
)

val DarkWidgetCalmColors = WidgetCalmColors(
    fillStart = Color(0xBD0C182E),
    fillEnd = Color(0x80142A4C),
    highlight = Color(0xBFFFFFFF),
    text = Color(0xEBFFFFFF),
    icon = Color(0xB3FFFFFF),
    divider = Color(0x14FFFFFF),
)

val LightWidgetCalmColors = WidgetCalmColors(
    fillStart = Color(0xCCECF1F8),
    fillEnd = Color(0xA8FFFFFF),
    highlight = Color(0xFFFFFFFF),
    text = Color(0xFF0F172A),
    icon = Color(0xA60F172A),
    divider = Color(0x140F172A),
)

fun widgetCalmColors(isLight: Boolean): WidgetCalmColors =
    if (isLight) LightWidgetCalmColors else DarkWidgetCalmColors

/** Theme-aware color tokens for the holiday persona unlock celebration modal and confetti. */
data class HolidayUnlockColors(
    val scrim: Color,
    val topGlow: Color,
    val gold: Color,
    val goldBg: Color,
    val goldBorder: Color,
    val santaAccent: Color,
    val onSantaAccent: Color,
    val santaBg: Color,
    val santaBorder: Color,
    val reindeerAccent: Color,
    val reindeerBg: Color,
    val reindeerBorder: Color,
    val quoteBg: Color,
    val snow: Color,
    val confetti: List<Color>,
)

val DarkHolidayUnlockColors = HolidayUnlockColors(
    scrim = Color(0xBD03070E),
    topGlow = Color(0x40F7BA1E),
    gold = Color(0xFFF7BA1E),
    goldBg = Color(0x24F7BA1E),
    goldBorder = Color(0x6BF7BA1E),
    santaAccent = Color(0xFFD63B2A),
    onSantaAccent = Color(0xFFFFFFFF),
    santaBg = Color(0x1FFF6B57),
    santaBorder = Color(0x61FF6B57),
    reindeerAccent = Color(0xFF3DDC84),
    reindeerBg = Color(0x1F3DDC84),
    reindeerBorder = Color(0x613DDC84),
    quoteBg = Color(0x36000000),
    snow = Color(0xFFFFFFFF),
    confetti = listOf(
        Color(0xFFF7BA1E),
        Color(0xFF3DDC84),
        Color(0xFFFF6B57),
        Color(0xFF5BE4FF),
        Color(0xFFFFFFFF),
        Color(0xFFFFE07A),
    ),
)

val LightHolidayUnlockColors = HolidayUnlockColors(
    scrim = Color(0x7A101926),
    topGlow = Color(0x33F7BA1E),
    gold = Color(0xFF9A6200),
    goldBg = Color(0x29F7BA1E),
    goldBorder = Color(0x66B87900),
    santaAccent = Color(0xFFC93B2B),
    onSantaAccent = Color(0xFFFFFFFF),
    santaBg = Color(0x14C93B2B),
    santaBorder = Color(0x4DC93B2B),
    reindeerAccent = Color(0xFF138A4B),
    reindeerBg = Color(0x14138A4B),
    reindeerBorder = Color(0x4D138A4B),
    quoteBg = Color(0xCCFFFFFF),
    snow = Color(0xFFFFFFFF),
    confetti = listOf(
        Color(0xFFE09F00),
        Color(0xFF138A4B),
        Color(0xFFD94332),
        Color(0xFF0284C7),
        Color(0xFFFFFFFF),
        Color(0xFFF59E0B),
    ),
)

fun holidayUnlockColors(isLight: Boolean): HolidayUnlockColors =
    if (isLight) LightHolidayUnlockColors else DarkHolidayUnlockColors
