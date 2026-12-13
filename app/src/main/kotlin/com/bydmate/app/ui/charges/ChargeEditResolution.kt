package com.bydmate.app.ui.charges

import com.bydmate.app.data.local.entity.ChargeEntity
import java.util.Locale
import kotlin.math.abs

/**
 * Pure kWh/source resolver for [ChargeEditDialog].
 *
 * Preserves BMS-measured [ChargeEntity.kwhCharged] and [ChargeEntity.detectionSource] when the
 * user edits unrelated fields (date, type, tariff, meter) without touching SOC or kWh.
 * Switches to a SOC-derived estimate when SOC was edited, the charge had no kWh yet, or a
 * SOC-derived charge needs recalculation after a battery capacity change.
 */
internal object ChargeEditResolution {

    data class Resolved(
        val kwhCharged: Double?,
        val kwhChargedSoc: Double?,
        val usingSocEstimate: Boolean,
        val detectionSource: String?,
    )

    data class SocEditReset(
        val kwhText: String,
        val kwhEdited: Boolean,
    )

    fun onSocFieldChanged(
        original: ChargeEntity,
        @Suppress("UNUSED_PARAMETER") currentKwhText: String,
    ): SocEditReset = SocEditReset(
        kwhText = original.kwhCharged?.let { "%.2f".format(Locale.US, it) } ?: "",
        kwhEdited = false,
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
        val capacityRecalc = needsCapacityRecalc(original, computedSocKwh, kwhEdited)
        if (computedSocKwh != null && shouldUseSocEstimate(original, socChanged, capacityRecalc)) {
            return Resolved(
                kwhCharged = computedSocKwh,
                kwhChargedSoc = computedSocKwh,
                usingSocEstimate = true,
                detectionSource = socEstimateSource(original.detectionSource, capacityRecalc, socChanged),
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

    private fun needsCapacityRecalc(
        original: ChargeEntity,
        computedSocKwh: Double?,
        kwhEdited: Boolean,
    ): Boolean {
        if (kwhEdited || computedSocKwh == null) return false
        return isSocDerivedSource(original.detectionSource) &&
            abs(computedSocKwh - (original.kwhCharged ?: 0.0)) > 0.01
    }

    private fun shouldUseSocEstimate(
        original: ChargeEntity,
        socChanged: Boolean,
        capacityRecalc: Boolean,
    ): Boolean = socChanged || original.kwhCharged == null || capacityRecalc

    private fun socEstimateSource(
        originalSource: String?,
        capacityRecalc: Boolean,
        socChanged: Boolean,
    ): String? = when {
        capacityRecalc && !socChanged -> originalSource
        originalSource == "manual" -> "manual"
        else -> "manual_soc"
    }

    private fun isSocDerivedSource(source: String?): Boolean =
        source == "manual_soc" || source == "soc_estimate"

    private fun socEstimateKwh(socStart: Int?, socEnd: Int?, batteryCapacityKwh: Double): Double? =
        if (socStart != null && socEnd != null && socEnd > socStart) {
            (socEnd - socStart) / 100.0 * batteryCapacityKwh
        } else {
            null
        }
}
