package com.bydmate.app.ui.charges

import com.bydmate.app.data.local.entity.ChargeEntity

/**
 * Pure kWh/source resolver for [ChargeEditDialog].
 *
 * Preserves BMS-measured [ChargeEntity.kwhCharged] and [ChargeEntity.detectionSource] when the
 * user edits unrelated fields (date, type, tariff, meter) without touching SOC or kWh.
 * Switches to a SOC-derived estimate only when SOC was edited or the charge had no kWh yet.
 */
internal object ChargeEditResolution {

    data class Resolved(
        val kwhCharged: Double?,
        val kwhChargedSoc: Double?,
        val usingSocEstimate: Boolean,
        val detectionSource: String?,
    )

    @Suppress("LongParameterList") // pure resolver taking all dialog energy inputs
    fun resolve(
        original: ChargeEntity,
        socStart: Int?,
        socEnd: Int?,
        enteredKwh: Double?,
        kwhEdited: Boolean,
        batteryCapacityKwh: Double,
    ): Resolved {
        val socChanged = socStart != original.socStart || socEnd != original.socEnd
        val computedSocKwh = socEstimateKwh(socStart, socEnd, batteryCapacityKwh)
        if (computedSocKwh != null && (socChanged || original.kwhCharged == null)) {
            return Resolved(
                kwhCharged = computedSocKwh,
                kwhChargedSoc = computedSocKwh,
                usingSocEstimate = true,
                detectionSource = if (original.detectionSource == "manual") "manual" else "manual_soc",
            )
        }
        val manualKwh = kwhEdited || socChanged
        return Resolved(
            kwhCharged = if (manualKwh) enteredKwh else original.kwhCharged,
            kwhChargedSoc = if (socChanged) computedSocKwh else original.kwhChargedSoc,
            usingSocEstimate = false,
            detectionSource = if (manualKwh) "manual" else original.detectionSource,
        )
    }

    private fun socEstimateKwh(socStart: Int?, socEnd: Int?, batteryCapacityKwh: Double): Double? =
        if (socStart != null && socEnd != null && socEnd > socStart) {
            (socEnd - socStart) / 100.0 * batteryCapacityKwh
        } else {
            null
        }
}
