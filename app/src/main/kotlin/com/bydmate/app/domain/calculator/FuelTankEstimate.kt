package com.bydmate.app.domain.calculator

import kotlin.math.roundToInt

/**
 * Estimated remaining fuel and volume to fill up, derived linearly from the car's
 * reported fuel percentage (0..100) and the owner-configured tank capacity in liters.
 */
data class FuelTankEstimate(
    val remainingLiters: Int,
    val toFullLiters: Int,
)

object FuelTankMath {
    const val MIN_TANK_LITERS = 20.0
    const val MAX_TANK_LITERS = 150.0

    /**
     * Parses a user-entered fuel tank volume in liters.
     * Returns null when blank, non-numeric, or outside [MIN_TANK_LITERS]..[MAX_TANK_LITERS].
     */
    fun parseTankLiters(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val parsed = raw.trim().replace(',', '.').toDoubleOrNull() ?: return null
        if (!parsed.isFinite() || parsed < MIN_TANK_LITERS || parsed > MAX_TANK_LITERS) return null
        return parsed
    }

    /**
     * Estimates remaining liters and liters to full tank, or returns null when [fuelPercent]
     * is missing/out of 0..100 or [tankLiters] is missing/invalid.
     * Ensures `remainingLiters + toFullLiters == tankLiters.roundToInt()`.
     */
    fun estimate(fuelPercent: Int?, tankLiters: Double?): FuelTankEstimate? {
        if (fuelPercent == null || fuelPercent !in 0..100) return null
        if (tankLiters == null || !tankLiters.isFinite()) return null
        if (tankLiters < MIN_TANK_LITERS || tankLiters > MAX_TANK_LITERS) return null
        val totalRounded = tankLiters.roundToInt()
        val remaining = (tankLiters * fuelPercent / 100.0).roundToInt().coerceIn(0, totalRounded)
        val toFull = (totalRounded - remaining).coerceAtLeast(0)
        return FuelTankEstimate(remainingLiters = remaining, toFullLiters = toFull)
    }
}
