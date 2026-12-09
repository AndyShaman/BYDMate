package com.bydmate.app.domain.usage

import org.json.JSONArray
import org.json.JSONObject

/** Thresholds and defaults of the learned real-range model. */
object RealRangePolicy {
    const val ELECTRIC_D_KM = 150.0
    const val PETROL_D_KM = 600.0
    const val ELECTRIC_BAND_MIN_KM = 30.0
    const val PETROL_BAND_MIN_KM = 100.0
    const val ELECTRIC_LEARNED_KM = 150.0
    const val PETROL_LEARNED_KM = 600.0
    const val SIGMA_MIN_WINDOWS = 5
    const val ELECTRIC_VARIANCE_MIN_SOC = 10
    const val ROUGH_FRACTION = 0.20
    const val INPUT_MAX_AGE_MS = 60_000L
    const val SEED_MAX_HEV_FRACTION = 0.05
    const val SEED_MIN_SOC_DROP = 10
    const val SEED_PETROL_START_MARGIN = 2
    const val OUTSIDE_MIN_C = -50.0
    const val OUTSIDE_MAX_C = 70.0
    const val CAR_FUEL_FULL_MIN_PERCENT = 97
    const val DEFAULT_ENGINE_START_PERCENT = 30
    const val DEFAULT_TANK_LITRES = 83.0
    const val DEFAULT_PETROL_RESERVE_PERCENT = 3
    const val DEFAULT_FULL_BATTERY_KM = 80.0
    const val DEFAULT_FULL_TANK_KM = 800.0
}

enum class TemperatureBand(val label: String) {
    BELOW_MINUS_10("below −10 °C"),
    MINUS_10_TO_0("−10 to 0 °C"),
    ZERO_TO_10("0 to 10 °C"),
    TEN_TO_20("10 to 20 °C"),
    ABOVE_20("above 20 °C");

    companion object {
        fun of(c: Double): TemperatureBand = when {
            c < -10.0 -> BELOW_MINUS_10
            c < 0.0 -> MINUS_10_TO_0
            c < 10.0 -> ZERO_TO_10
            c < 20.0 -> TEN_TO_20
            else -> ABOVE_20
        }
    }
}

/** [rate] is consumption: battery % per km (electric) or litres per km (petrol). */
data class LearnedRate(
    val rate: Double,
    val variance: Double,
    val learnedKm: Double,
    val windows: Int,
    val varianceWindows: Int,
)

/** A band is absent from [bands] until its first window. */
data class SourceRates(val all: LearnedRate, val bands: Map<TemperatureBand, LearnedRate>)

data class RealRangeEstimates(val fullBatteryKm: Double, val fullTankKm: Double)

data class CarFullSnapshot(val evFullKm: Int?, val fuelFullKm: Int?)

data class LastKnownPart(val km: Double, val lowKm: Double, val highKm: Double, val rough: Boolean)

/** Raw km; rounding happens at display. */
data class LastKnownRange(val electric: LastKnownPart, val petrol: LastKnownPart, val atWallMs: Long)

data class RealRangeRates(
    val version: Int = 1,
    val profileId: String,
    val estimates: RealRangeEstimates,
    val electric: SourceRates,
    val petrol: SourceRates,
    val learnedWindowIds: Set<String>,
    val learnedDrives: Int,
    val learningSinceMs: Long,
    val lastKnown: LastKnownRange?,
    val carFull: CarFullSnapshot,
) {
    companion object
}

/** What [seedFromTrips] learned from the stored trips. */
data class SeedResult(
    val rates: RealRangeRates,
    val electricTrips: Int,
    val petrolTrips: Int,
    val skippedTrips: Int,
    val earliestTripMs: Long?,
)

@Suppress("LongParameterList") // one flat input per Range setup answer
fun RealRangeRates.Companion.initial(
    profileId: String,
    estimates: RealRangeEstimates,
    engineStartPercent: Int,
    tankLitres: Double,
    petrolReservePercent: Int,
    nowMs: Long,
): RealRangeRates {
    val electricRate = (100 - engineStartPercent) / estimates.fullBatteryKm
    val petrolRate = (tankLitres * (100 - petrolReservePercent) / 100.0) / estimates.fullTankKm
    return RealRangeRates(
        profileId = profileId,
        estimates = estimates,
        electric = SourceRates(LearnedRate(electricRate, 0.0, 0.0, 0, 0), emptyMap()),
        petrol = SourceRates(LearnedRate(petrolRate, 0.0, 0.0, 0, 0), emptyMap()),
        learnedWindowIds = emptySet(),
        learnedDrives = 0,
        learningSinceMs = nowMs,
        lastKnown = null,
        carFull = CarFullSnapshot(null, null),
    )
}

object RealRangeRatesCodec {
    fun encode(r: RealRangeRates): String = JSONObject().apply {
        put("version", r.version)
        put("profileId", r.profileId)
        put("fullBatteryKm", r.estimates.fullBatteryKm)
        put("fullTankKm", r.estimates.fullTankKm)
        put("electric", encodeSource(r.electric))
        put("petrol", encodeSource(r.petrol))
        put("learnedWindowIds", JSONArray(r.learnedWindowIds.toList()))
        put("learnedDrives", r.learnedDrives)
        put("learningSinceMs", r.learningSinceMs)
        put("lastKnown", r.lastKnown?.let(::encodeLastKnown) ?: JSONObject.NULL)
        put("evFullKm", r.carFull.evFullKm ?: JSONObject.NULL)
        put("fuelFullKm", r.carFull.fuelFullKm ?: JSONObject.NULL)
    }.toString()

    fun decode(raw: String): RealRangeRates? {
        if (raw.isBlank()) return null
        return try {
            val j = JSONObject(raw)
            if (j.getInt("version") != 1) return null
            val fullBattery = j.getDouble("fullBatteryKm")
            val fullTank = j.getDouble("fullTankKm")
            if (!fullBattery.isPositiveFinite() || !fullTank.isPositiveFinite()) return null
            val ids = j.getJSONArray("learnedWindowIds")
            val drives = j.getInt("learnedDrives")
            if (drives < 0) return null
            RealRangeRates(
                version = 1,
                profileId = j.getString("profileId"),
                estimates = RealRangeEstimates(fullBattery, fullTank),
                electric = decodeSource(j.getJSONObject("electric")) ?: return null,
                petrol = decodeSource(j.getJSONObject("petrol")) ?: return null,
                learnedWindowIds = (0 until ids.length()).map { ids.getString(it) }.toSet(),
                learnedDrives = drives,
                learningSinceMs = j.getLong("learningSinceMs"),
                lastKnown = if (j.isNull("lastKnown")) null else decodeLastKnown(j.getJSONObject("lastKnown")) ?: return null,
                carFull = CarFullSnapshot(
                    if (j.isNull("evFullKm")) null else j.getInt("evFullKm"),
                    if (j.isNull("fuelFullKm")) null else j.getInt("fuelFullKm"),
                ),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeRate(r: LearnedRate) = JSONObject().apply {
        put("rate", r.rate); put("variance", r.variance); put("learnedKm", r.learnedKm)
        put("windows", r.windows); put("varianceWindows", r.varianceWindows)
    }

    private fun decodeRate(j: JSONObject): LearnedRate? {
        val rate = j.getDouble("rate")
        val variance = j.getDouble("variance")
        val km = j.getDouble("learnedKm")
        val windows = j.getInt("windows")
        val varianceWindows = j.getInt("varianceWindows")
        if (!rate.isPositiveFinite()) return null
        if (!variance.isNonNegativeFinite() || !km.isNonNegativeFinite()) return null
        if (windows < 0 || varianceWindows < 0) return null
        return LearnedRate(rate, variance, km, windows, varianceWindows)
    }

    private fun encodeSource(s: SourceRates) = JSONObject().apply {
        put("all", encodeRate(s.all))
        put("bands", JSONObject().apply { s.bands.forEach { (band, rate) -> put(band.name, encodeRate(rate)) } })
    }

    private fun decodeSource(j: JSONObject): SourceRates? {
        val all = decodeRate(j.getJSONObject("all")) ?: return null
        val bandsJson = j.getJSONObject("bands")
        val bands = mutableMapOf<TemperatureBand, LearnedRate>()
        for (name in bandsJson.keys()) {
            val band = TemperatureBand.entries.firstOrNull { it.name == name } ?: continue
            bands[band] = decodeRate(bandsJson.getJSONObject(name)) ?: return null
        }
        return SourceRates(all, bands)
    }

    private fun encodePart(p: LastKnownPart) = JSONObject().apply {
        put("km", p.km); put("lowKm", p.lowKm); put("highKm", p.highKm); put("rough", p.rough)
    }

    private fun decodePart(j: JSONObject): LastKnownPart? {
        val km = j.getDouble("km"); val low = j.getDouble("lowKm"); val high = j.getDouble("highKm")
        if (listOf(km, low, high).any { !it.isNonNegativeFinite() }) return null
        return LastKnownPart(km, low, high, j.getBoolean("rough"))
    }

    private fun encodeLastKnown(l: LastKnownRange) = JSONObject().apply {
        put("electric", encodePart(l.electric)); put("petrol", encodePart(l.petrol)); put("atWallMs", l.atWallMs)
    }

    private fun decodeLastKnown(j: JSONObject): LastKnownRange? {
        val e = decodePart(j.getJSONObject("electric")) ?: return null
        val p = decodePart(j.getJSONObject("petrol")) ?: return null
        return LastKnownRange(e, p, j.getLong("atWallMs"))
    }
}

private fun Double.isPositiveFinite(): Boolean = isFinite() && this > 0.0

private fun Double.isNonNegativeFinite(): Boolean = isFinite() && this >= 0.0
