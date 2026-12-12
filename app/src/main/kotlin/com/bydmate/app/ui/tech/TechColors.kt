package com.bydmate.app.ui.tech

import androidx.compose.ui.graphics.Color
import com.bydmate.app.domain.BatteryThresholds
import com.bydmate.app.domain.battery.BatteryCalibration
import com.bydmate.app.ui.theme.BydColors
import com.bydmate.app.ui.theme.DarkBydColors

/**
 * Colour cues for the technical readings, moved here 1:1 from the battery-health dialog
 * the «Техника» screen replaced.
 *
 * Cell imbalance is gated to the LFP plateau (SOC 20-80%) where the delta is actually
 * diagnostic — BYD's own HV battery check runs in this band with a 90 mV threshold. Near
 * full charge the leader cell hits the voltage knee first while the rest sit lower, so a
 * large delta there is normal LFP physics, not a defect; the value stays neutral outside
 * the band to avoid false "battery problem" alarms (issue #113).
 */
internal fun cellDeltaColor(
    delta: Double?,
    soc: Int?,
    colors: BydColors = DarkBydColors,
): Color {
    if (delta == null) return colors.textPrimary
    if (soc == null || soc !in 20..80) return colors.textPrimary
    // Round to millivolt precision so exact 50/90 mV boundaries survive IEEE 754
    // subtraction noise (3.43 - 3.34 = 0.0899999…).
    val mv = Math.round(delta * 1000.0) / 1000.0
    return when {
        mv < 0.050 -> colors.accentGreen
        mv < 0.090 -> colors.socYellow
        else -> colors.socRed
    }
}

/**
 * Low-voltage colour cue for the minimum cell. BYD Blade is LFP: the pack sits on a flat
 * ~3.2 V plateau and only drops past the "knee" below ~3.0 V/cell, with the BMS cutoff
 * around 2.5 V. A weak / imbalanced cell dips into the knee first, which is the early
 * warning for the sudden ~10% → 0 SOC collapse users report.
 */
internal fun cellMinVoltageColor(
    min: Double?,
    colors: BydColors = DarkBydColors,
): Color = when {
    min == null -> colors.textPrimary
    min >= 3.0 -> colors.accentGreen
    min >= 2.8 -> colors.socYellow
    else -> colors.socRed
}

/** Full-charge and calibration rows (#359): the level's green/yellow/red, neutral when unknown. */
internal fun calibrationLevelColor(
    level: BatteryCalibration.Level?,
    colors: BydColors = DarkBydColors,
): Color = when (level) {
    null -> colors.textPrimary
    BatteryCalibration.Level.GOOD -> colors.accentGreen
    BatteryCalibration.Level.WARN -> colors.socYellow
    BatteryCalibration.Level.BAD -> colors.socRed
}

/** LFP calendar-aging cue (approved mock): <65 green, 65-85 yellow, >85 red. */
internal fun avgSocColor(
    v: Int?,
    colors: BydColors = DarkBydColors,
): Color = when {
    v == null -> colors.textPrimary
    v < 65 -> colors.accentGreen
    v <= 85 -> colors.socYellow
    else -> colors.socRed
}

/** Insulation resistance in МОм: ≥1 healthy, 0.5-1 watch, below that the pack leaks to the body. */
internal fun insulationColor(
    mohm: Double?,
    colors: BydColors = DarkBydColors,
): Color = when {
    mohm == null -> colors.textPrimary
    mohm >= 1.0 -> colors.accentGreen
    mohm >= 0.5 -> colors.socYellow
    else -> colors.socRed
}

/** 12 V bus, the shared [BatteryThresholds] every screen uses. */
internal fun voltage12vColor(
    v: Double?,
    colors: BydColors = DarkBydColors,
): Color = when {
    v == null -> colors.textPrimary
    v < BatteryThresholds.V12_CRIT -> colors.socRed
    v < BatteryThresholds.V12_WARN -> colors.socYellow
    else -> colors.accentGreen
}

/** Battery temperature, the same rule as the home screen: cold or warm yellow, overheated red. */
internal fun batTempColor(
    tempC: Int?,
    colors: BydColors = DarkBydColors,
): Color = when (tempC?.let { BatteryThresholds.batTempSeverity(it) }) {
    null -> colors.textPrimary
    2 -> colors.socRed
    1 -> colors.socYellow
    else -> colors.accentGreen
}
