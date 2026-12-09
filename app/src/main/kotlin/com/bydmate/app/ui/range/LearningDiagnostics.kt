package com.bydmate.app.ui.range

import com.bydmate.app.data.local.dao.UsageWindowCount
import com.bydmate.app.data.repository.ProfileCase
import com.bydmate.app.data.repository.SeedSummary
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.UsageSource
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ScreenMetrics(val widthPx: Int, val heightPx: Int, val density: Float, val densityDpi: Int, val fontScale: Float)

/**
 * Plain, copyable text that shows whether range learning works on the car: profile state, stored
 * learning windows, the trip-history seed, the current rates and the screen metrics.
 */
internal object LearningDiagnostics {

    @Suppress("LongParameterList") // one input per diagnostics line
    fun format(
        case: ProfileCase,
        profileRevision: Long?,
        counts: List<UsageWindowCount>,
        rates: RealRangeRates?,
        seed: SeedSummary?,
        screen: ScreenMetrics,
        nowWallMs: Long,
    ): List<String> = buildList {
        add("profile: ${case.name} rev ${profileRevision ?: "-"}")
        add(windowsLine("electric", counts.filter { it.source == UsageSource.ELECTRIC.name }, nowWallMs))
        add(windowsLine("petrol", counts.filter { it.source == UsageSource.PETROL.name }, nowWallMs))
        add("learned window ids: ${rates?.learnedWindowIds?.size ?: 0}")
        add(
            if (seed == null) {
                "seed: not run"
            } else {
                "seed: ${seed.electricTrips} electric, ${seed.petrolTrips} petrol, ${seed.skippedTrips} skipped trips at ${date(seed.atMs)}"
            },
        )
        if (rates == null) {
            add("electric rate: none")
            add("petrol rate: none")
        } else {
            val e = rates.electric.all
            val p = rates.petrol.all
            add("electric rate: ${fmt("%.2f", 1.0 / e.rate)} km per 1% (${fmt("%.0f", e.learnedKm)} km)")
            add("petrol rate: ${fmt("%.1f", p.rate * 100.0)} L/100 km (${fmt("%.0f", p.learnedKm)} km)")
        }
        add(
            "screen: ${screen.widthPx}x${screen.heightPx} px, density ${screen.density} " +
                "(${screen.densityDpi} dpi), font scale ${screen.fontScale}",
        )
    }

    private fun windowsLine(name: String, counts: List<UsageWindowCount>, nowWallMs: Long): String {
        val completed = counts.filter { it.completed }.sumOf { it.count }
        val open = counts.filterNot { it.completed }.sumOf { it.count }
        val latest = counts.mapNotNull { it.latestEndTs }.maxOrNull()
        return "windows $name: $completed completed, $open open, latest ${latest?.let { age(nowWallMs - it) } ?: "none"}"
    }

    private fun age(ms: Long): String {
        val minutes = (ms / 60_000L).coerceAtLeast(0)
        return when {
            minutes < 60 -> "$minutes min ago"
            minutes < 24 * 60 -> "${minutes / 60} h ago"
            else -> "${minutes / (24 * 60)} d ago"
        }
    }

    private fun date(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))

    private fun fmt(pattern: String, value: Double): String = String.format(Locale.US, pattern, value)
}
