package com.bydmate.app.ui.dashboard

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.data.repository.CurrentDriveUsage
import com.bydmate.app.data.usage.UsageMetric
import com.bydmate.app.domain.usage.MetricCoverage

@ConsistentCopyVisibility
data class HybridPetrolPresentation internal constructor(
    val litres: Double,
    val litresPer100Km: Double?,
    val litresPartial: Boolean,
    val ratePartial: Boolean,
)

internal fun CurrentDriveUsage?.livePetrolPresentation(): HybridPetrolPresentation? =
    this?.takeIf { it.cut != null && it.completedAtMs == null }?.wholeDrive?.metrics?.petrolPresentation()

internal fun Map<UsageMetric, MetricCoverage>.petrolPresentation(): HybridPetrolPresentation? {
    val fuel = get(UsageMetric.FUEL)?.takeIf { it.amountKnown } ?: return null
    val distance = get(UsageMetric.DISTANCE)
    val rate = fuel.per100Km()?.takeIf { it.isFinite() }
    val unmatchedLitres = fuel.amount - (fuel.distanceMatchedAmount ?: 0.0)
    val unmatchedKm = (distance?.takeIf { it.amountKnown }?.amount ?: 0.0) - fuel.coveredKm
    return HybridPetrolPresentation(
        litres = fuel.amount,
        litresPer100Km = rate,
        litresPartial = fuel.hasUnknown,
        ratePartial = rate != null && (fuel.hasUnknown || distance?.hasUnknown == true ||
            unmatchedLitres > 1e-6 || unmatchedKm > 1e-6),
    )
}

internal fun HybridPetrolPresentation?.petrolLitresText(context: Context): String =
    this?.let { context.qualifyPetrol(context.getString(R.string.dashboard_petrol_litres_value, it.litres), it.litresPartial) }
        ?: context.getString(R.string.dashboard_petrol_unavailable)

internal fun HybridPetrolPresentation?.petrolRateText(context: Context): String =
    this?.litresPer100Km?.let {
        context.qualifyPetrol(context.getString(R.string.dashboard_petrol_rate_value, it), ratePartial)
    } ?: context.getString(R.string.dashboard_petrol_unavailable)

internal fun Context.qualifyPetrol(value: String, partial: Boolean): String =
    if (partial) getString(R.string.dashboard_petrol_partial_value, value) else value
