package com.bydmate.app.ui.widget

import com.bydmate.app.domain.usage.RealRange
import com.bydmate.app.domain.usage.RealRangeCalculator
import com.bydmate.app.domain.usage.RealRangeStatus
import java.util.Locale

/** Text templates of the widget range lines. [DEFAULT] must equal `strings_widget_range.xml`. */
internal data class WidgetRangeTemplates(
    val headline: String,
    val parts: String,
    val band: String,
    val battery: String,
    val petrol: String,
    val lastKnown: String,
) {
    companion object {
        val DEFAULT = WidgetRangeTemplates(
            headline = "%1\$d km",
            parts = "%1\$d battery · %2\$d petrol",
            band = "likely %1\$d–%2\$d",
            battery = "Battery %1\$d km",
            petrol = "Petrol %1\$d km",
            lastKnown = "last known",
        )
    }
}

/**
 * Lines of the hybrid widget. Small uses [headline] and [parts]. Large adds [band], [batteryLine]
 * and [petrolLine]. [valueText] is the bare number for a hero that sets its unit apart.
 */
internal data class WidgetRangeLines(
    val valueText: String,
    val headline: String,
    val parts: String?,
    val band: String?,
    val batteryLine: String?,
    val petrolLine: String?,
    val lastKnown: Boolean,
    val lastKnownText: String,
)

internal fun widgetRangeLines(
    range: RealRange?,
    t: WidgetRangeTemplates = WidgetRangeTemplates.DEFAULT,
): WidgetRangeLines {
    fun fmt(template: String, a: Int, b: Int? = null): String =
        if (b == null) String.format(Locale.ROOT, template, a) else String.format(Locale.ROOT, template, a, b)
    val combined = range?.combinedKm?.let(RealRangeCalculator::roundCombined)
    val battery = range?.electric?.km?.let(RealRangeCalculator::roundElectric)
    val petrol = range?.petrol?.km?.let(RealRangeCalculator::roundElectric)
    val low = range?.combinedLowKm?.let(RealRangeCalculator::roundCombined)
    val high = range?.combinedHighKm?.let(RealRangeCalculator::roundCombined)
    return WidgetRangeLines(
        valueText = combined?.toString() ?: "~—",
        headline = combined?.let { fmt(t.headline, it) } ?: "—",
        parts = if (battery != null && petrol != null) fmt(t.parts, battery, petrol) else null,
        band = if (combined != null && low != null && high != null) fmt(t.band, low, high) else null,
        batteryLine = battery?.let { fmt(t.battery, it) },
        petrolLine = petrol?.let { fmt(t.petrol, it) },
        lastKnown = range?.status == RealRangeStatus.LAST_KNOWN,
        lastKnownText = t.lastKnown,
    )
}
