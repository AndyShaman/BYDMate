package com.bydmate.app.ui.dashboard

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.domain.usage.RealRange
import com.bydmate.app.domain.usage.RealRangeCalculator
import com.bydmate.app.domain.usage.RealRangeEvidence
import com.bydmate.app.domain.usage.RealRangePart
import com.bydmate.app.domain.usage.RealRangeStatus
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class HomeSourceLine(val title: String, val detail: String?, val kmText: String, val carText: String?)

data class HomeHero(
    val heroText: String?,
    val bandText: String?,
    val evidenceLabel: String?,
    val statusText: String?,
    val electric: HomeSourceLine?,
    val petrol: HomeSourceLine?,
    val temperatureText: String?,
)

enum class HomeDriveKind { THIS_DRIVE, LAST_DRIVE, NONE }

data class HomeDrive(
    val kind: HomeDriveKind,
    val title: String?,
    val distanceText: String?,
    val durationText: String?,
    val batteryText: String?,
    val petrolText: String?,
    val consumptionText: String?,
)

/** Pure text for the Home range block. Strings come from `strings_home.xml`. */
fun homeHero(context: Context, state: DashboardUiState, nowMs: Long): HomeHero {
    if (state.vehicleKind != VehicleKind.HYBRID) {
        val km = state.estimatedRangeKm ?: return waitingHero(context)
        return HomeHero(context.getString(R.string.home_hero_km, km.roundToInt()), null, null, null, null, null, null)
    }
    val range = state.realRange ?: return waitingHero(context)
    val combined = range.combinedKm
    val electric = range.electric
    val petrol = range.petrol
    if (range.status == RealRangeStatus.WAITING) return waitingHero(context)
    if (combined == null || electric == null || petrol == null) return waitingHero(context)
    val live = range.status == RealRangeStatus.LIVE
    return HomeHero(
        heroText = context.getString(R.string.home_hero_km, RealRangeCalculator.roundCombined(combined)),
        bandText = bandText(context, range, electric, petrol),
        evidenceLabel = evidenceLabel(context, electric, petrol),
        statusText = if (live) null else context.getString(
            R.string.home_last_known, agoText(context, range.lastKnownAtWallMs, nowMs),
        ),
        electric = HomeSourceLine(
            title = context.getString(R.string.home_source_battery),
            detail = if (live) batteryDetail(context, state) else null,
            kmText = context.getString(R.string.home_source_km, RealRangeCalculator.roundElectric(electric.km)),
            carText = electric.carKm?.let { context.getString(R.string.home_source_car, it) },
        ),
        petrol = HomeSourceLine(
            title = context.getString(R.string.home_source_petrol),
            detail = if (live) petrolDetail(context, state) else null,
            kmText = context.getString(R.string.home_source_km, RealRangeCalculator.roundElectric(petrol.km)),
            carText = petrol.carKm?.let { context.getString(R.string.home_source_car, it) },
        ),
        temperatureText = temperatureText(context, state, range),
    )
}

private fun waitingHero(context: Context) =
    HomeHero(null, null, null, context.getString(R.string.home_waiting), null, null, null)

private fun bandText(context: Context, range: RealRange, e: RealRangePart, p: RealRangePart): String? {
    val low = range.combinedLowKm ?: return null
    val high = range.combinedHighKm ?: return null
    val lo = RealRangeCalculator.roundCombined(low)
    val hi = RealRangeCalculator.roundCombined(high)
    val rough = e.rough || p.rough
    val band = context.getString(if (rough) R.string.home_band_rough else R.string.home_band_likely, lo, hi)
    val carE = e.carKm
    val carP = p.carKm
    return if (carE != null && carP != null) {
        context.getString(R.string.home_band_with_car, band, carE + carP)
    } else band
}

/** The label follows the source that knows less: the hero is only as good as its weaker half. */
private fun evidenceLabel(context: Context, e: RealRangePart, p: RealRangePart): String {
    val weaker = if (e.evidence.ordinal <= p.evidence.ordinal) e else p
    val km = String.format(Locale.US, "%,d", weaker.learnedKm.roundToInt())
    return when (weaker.evidence) {
        RealRangeEvidence.YOUR_ESTIMATE -> context.getString(R.string.home_evidence_estimate)
        RealRangeEvidence.LEARNING -> context.getString(R.string.home_evidence_learning, km)
        RealRangeEvidence.LEARNED -> context.getString(R.string.home_evidence_learned, km)
    }
}

private fun agoText(context: Context, atMs: Long?, nowMs: Long): String {
    val minutes = if (atMs == null) 0L else ((nowMs - atMs) / 60_000L).coerceAtLeast(0L)
    return when {
        minutes < 60 -> context.getString(R.string.home_ago_minutes, minutes.toInt())
        minutes < 24 * 60 -> context.getString(R.string.home_ago_hours, (minutes / 60).toInt())
        else -> context.getString(R.string.home_ago_days, (minutes / (24 * 60)).toInt())
    }
}

private fun batteryDetail(context: Context, state: DashboardUiState): String? {
    val soc = state.soc ?: return null
    val stops = state.rangeEngineStartPercent ?: return null
    return context.getString(R.string.home_battery_detail, soc, stops)
}

private fun petrolDetail(context: Context, state: DashboardUiState): String? {
    val fuel = state.fuelPercent ?: return null
    val tank = state.rangeTankLitres ?: return null
    return context.getString(R.string.home_petrol_detail, fuel, (fuel / 100.0 * tank).roundToInt())
}

private fun temperatureText(context: Context, state: DashboardUiState, range: RealRange): String? {
    val effect = range.temperatureEffectPercent ?: return null
    val outside = state.exteriorTemp ?: return null
    if (effect == 0) return null
    return context.getString(
        if (effect > 0) R.string.home_temperature_shorter else R.string.home_temperature_longer,
        outside, abs(effect),
    )
}

/** Drive block under the range: this drive while a session runs, otherwise the last recorded one. */
fun homeDrive(context: Context, state: DashboardUiState, nowMs: Long): HomeDrive {
    val hybrid = state.vehicleKind == VehicleKind.HYBRID
    val startedAt = state.sessionStartedAt
    if (startedAt != null) return DriveBlock.thisDrive(context, state, startedAt, nowMs, hybrid)
    val trip = state.lastTrip
    if (!hybrid || trip == null) return HomeDrive(HomeDriveKind.NONE, null, null, null, null, null, null)
    return DriveBlock.lastDrive(context, trip)
}

/** The two shapes of the drive block. */
private object DriveBlock {
    fun thisDrive(context: Context, state: DashboardUiState, startedAt: Long, nowMs: Long, hybrid: Boolean): HomeDrive {
        val distance = state.tripDistanceKm
        val distanceText = distance?.let { context.getString(R.string.home_drive_km, it.roundToInt()) }
        val duration = durationText(context, startedAt, nowMs)
        if (!hybrid) {
            return HomeDrive(
                HomeDriveKind.THIS_DRIVE, context.getString(R.string.home_drive_this), distanceText, duration,
                null, null,
                state.consumption?.let { context.getString(R.string.home_drive_consumption, String.format(Locale.US, "%.1f", it)) },
            )
        }
        val engine = state.currentEngineKm
        val battery = if (distance != null && engine != null) (distance - engine).coerceAtLeast(0.0) else distance
        val petrolText = engine?.let {
            context.getString(
                R.string.home_drive_km_litres, it.roundToInt(),
                String.format(Locale.US, "%.1f", state.currentPetrol?.litres ?: 0.0),
            )
        }
        return HomeDrive(
            HomeDriveKind.THIS_DRIVE, context.getString(R.string.home_drive_this), distanceText, duration,
            battery?.let { context.getString(R.string.home_drive_km, it.roundToInt()) }, petrolText, null,
        )
    }

    fun lastDrive(context: Context, trip: TripEntity): HomeDrive {
        val socDrop = if (trip.socStart != null && trip.socEnd != null) trip.socStart - trip.socEnd else null
        val km = trip.distanceKm ?: 0.0
        val batteryKm = (km - (trip.hevKm ?: 0.0)).coerceAtLeast(0.0).roundToInt()
        return HomeDrive(
            HomeDriveKind.LAST_DRIVE, context.getString(R.string.home_drive_last),
            trip.distanceKm?.let { context.getString(R.string.home_drive_km, it.roundToInt()) }, null,
            if (socDrop != null) context.getString(R.string.home_drive_km_percent, batteryKm, socDrop)
            else context.getString(R.string.home_drive_km, batteryKm),
            trip.hevKm?.let {
                context.getString(
                    R.string.home_drive_km_litres, it.roundToInt(), String.format(Locale.US, "%.1f", trip.fuelLiters ?: 0.0),
                )
            },
            null,
        )
    }

    private fun durationText(context: Context, startedAt: Long, nowMs: Long): String {
        val totalMin = ((nowMs - startedAt) / 60_000L).toInt().coerceAtLeast(0)
        return if (totalMin >= 60) context.getString(R.string.home_drive_duration_hours, totalMin / 60, totalMin % 60)
        else context.getString(R.string.home_drive_duration_minutes, totalMin)
    }
}
