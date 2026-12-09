package com.bydmate.app.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.domain.usage.RealRangeEstimates
import com.bydmate.app.domain.usage.RealRangePolicy
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.initial
import com.bydmate.app.domain.usage.seedFromTrips
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

enum class ProfileCase { NONE, UNCONFIRMED_HERE, OTHER_INSTALLATION, CONFIRMED_HERE }

data class RangeSetupValues(
    val engineStartPercent: Int,
    val tankLitres: Double,
    val fullBatteryKm: Double,
    val fullTankKm: Double,
)

data class SeedSummary(val atMs: Long, val electricTrips: Int, val petrolTrips: Int, val skippedTrips: Int)

/** Range setup: confirms the vehicle profile, writes the starting rates and seeds them from trip history once. */
@Singleton
class RangeSetupRepository(
    private val db: AppDatabase,
    private val profiles: UsageProfileRepository,
    private val rates: RealRangeRatesStore,
    private val installation: () -> String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Inject constructor(
        db: AppDatabase,
        profiles: UsageProfileRepository,
        rates: RealRangeRatesStore,
        @ApplicationContext context: Context,
    ) : this(db, profiles, rates, { AdaptiveUsageRepository.installationId(context) })

    private val settings = db.settingsDao()

    suspend fun profileCase(): ProfileCase = profileCaseOf(profiles.get(), installation())

    suspend fun currentValues(): RangeSetupValues {
        val p = profiles.get()
        val row = p?.let { rates.getFor(it.id) }
        return RangeSetupValues(
            engineStartPercent = p?.batteryReservePercent ?: RealRangePolicy.DEFAULT_ENGINE_START_PERCENT,
            tankLitres = p?.usableTankLiters ?: RealRangePolicy.DEFAULT_TANK_LITRES,
            fullBatteryKm = row?.estimates?.fullBatteryKm ?: RealRangePolicy.DEFAULT_FULL_BATTERY_KM,
            fullTankKm = row?.estimates?.fullTankKm ?: RealRangePolicy.DEFAULT_FULL_TANK_KM,
        )
    }

    suspend fun seedSummary(): SeedSummary? {
        val raw = settings.get(SEED_KEY)?.takeIf(String::isNotBlank) ?: return null
        return runCatching {
            JSONObject(raw).let {
                SeedSummary(it.getLong("atMs"), it.getInt("electricTrips"), it.getInt("petrolTrips"), it.getInt("skippedTrips"))
            }
        }.getOrNull()
    }

    suspend fun save(values: RangeSetupValues, sameCar: Boolean?) {
        db.withTransaction {
            val existing = profiles.get()
            val install = installation()
            val case = profileCaseOf(existing, installation())
            var differentCar = false
            val profile: UsageProfile = when (case) {
                ProfileCase.NONE -> profiles.createNew(install, values)
                ProfileCase.UNCONFIRMED_HERE -> profiles.confirmExisting(install, existing!!, values)
                ProfileCase.OTHER_INSTALLATION -> {
                    requireNotNull(sameCar) { "Answer whether this is the same car" }
                    if (sameCar) {
                        val oldRates = rates.get()
                        val p = profiles.confirmExisting(install, existing!!, values)
                        if (oldRates?.profileId == existing.id) rates.update { it?.copy(profileId = p.id) }
                        p
                    } else {
                        profiles.confirmNewVehicle(existing)
                        differentCar = true
                        profiles.createNew(install, values)
                    }
                }
                ProfileCase.CONFIRMED_HERE -> {
                    val p = existing!!
                    val next = p.copy(
                        revision = p.revision + 1,
                        batteryReservePercent = values.engineStartPercent,
                        usableTankLiters = values.tankLitres,
                        gaugeEligibility = FuelGaugeEligibility.APPROXIMATE,
                    )
                    profiles.save(next, acceptApproximateGauge = true)
                    next
                }
            }
            writeRates(profile, values)
            if (settings.get(SEED_KEY).isNullOrBlank()) {
                if (differentCar) {
                    settings.set(SettingEntity(SEED_KEY, seedMarkerJson(SeedSummary(now(), 0, 0, 0))))
                } else {
                    val current = rates.getFor(profile.id)!!
                    val seeded = seedFromTrips(current, db.tripDao().getAllSnapshot(), values.engineStartPercent)
                    rates.update { seeded.rates.copy(learningSinceMs = seeded.earliestTripMs ?: now()) }
                    val summary = SeedSummary(now(), seeded.electricTrips, seeded.petrolTrips, seeded.skippedTrips)
                    settings.set(SettingEntity(SEED_KEY, seedMarkerJson(summary)))
                }
            }
        }
    }

    suspend fun resetLearning() {
        val p = profiles.get()
        rates.update { row ->
            row?.let {
                RealRangeRates.initial(
                    it.profileId, it.estimates,
                    p?.batteryReservePercent ?: RealRangePolicy.DEFAULT_ENGINE_START_PERCENT,
                    p?.usableTankLiters ?: RealRangePolicy.DEFAULT_TANK_LITRES,
                    p?.petrolReservePercent ?: RealRangePolicy.DEFAULT_PETROL_RESERVE_PERCENT,
                    now(),
                )
            }
        }
    }

    suspend fun dismissPrompt() {
        settings.set(SettingEntity(DISMISSED_KEY, "1"))
    }

    fun observePromptNeeded(): Flow<Boolean> =
        combine(profiles.observe(), rates.observe(), settings.observe(DISMISSED_KEY)) { p, row, dismissed ->
            val done = profileCaseOf(p, installation()) == ProfileCase.CONFIRMED_HERE && row != null && row.profileId == p?.id
            !done && dismissed != "1"
        }

    fun observeSetupDone(): Flow<Boolean> =
        combine(profiles.observe(), rates.observe()) { p, row ->
            profileCaseOf(p, installation()) == ProfileCase.CONFIRMED_HERE && row != null && row.profileId == p?.id
        }

    /** Create the rates row for [p], or store the new estimates; sources with no learning follow them. */
    private suspend fun writeRates(p: UsageProfile, v: RangeSetupValues) {
        val estimates = RealRangeEstimates(v.fullBatteryKm, v.fullTankKm)
        val reserve = p.petrolReservePercent ?: RealRangePolicy.DEFAULT_PETROL_RESERVE_PERCENT
        val fresh = RealRangeRates.initial(p.id, estimates, v.engineStartPercent, v.tankLitres, reserve, now())
        rates.update { row ->
            if (row == null || row.profileId != p.id) {
                fresh
            } else {
                row.copy(
                    estimates = estimates,
                    electric = if (row.electric.all.learnedKm == 0.0) {
                        row.electric.copy(all = row.electric.all.copy(rate = fresh.electric.all.rate))
                    } else row.electric,
                    petrol = if (row.petrol.all.learnedKm == 0.0) {
                        row.petrol.copy(all = row.petrol.all.copy(rate = fresh.petrol.all.rate))
                    } else row.petrol,
                )
            }
        }
    }

    private companion object {
        const val SEED_KEY = "real_range_trip_seed_v1"
        const val DISMISSED_KEY = "real_range_setup_dismissed"
    }
}

private fun profileCaseOf(p: UsageProfile?, installation: String): ProfileCase = when {
    p == null -> ProfileCase.NONE
    p.installationId != installation -> ProfileCase.OTHER_INSTALLATION
    !p.confirmed -> ProfileCase.UNCONFIRMED_HERE
    else -> ProfileCase.CONFIRMED_HERE
}

private suspend fun UsageProfileRepository.createNew(install: String, v: RangeSetupValues): UsageProfile {
    val first = UsageProfile(
        UUID.randomUUID().toString(), install, 1, true, v.engineStartPercent, v.tankLitres,
        RealRangePolicy.DEFAULT_PETROL_RESERVE_PERCENT, null, null, null, UsageConditions.AUTO,
    )
    save(first)
    val second = first.copy(revision = 2, gaugeEligibility = FuelGaugeEligibility.APPROXIMATE)
    save(second, acceptApproximateGauge = true)
    return second
}

private suspend fun UsageProfileRepository.confirmExisting(install: String, existing: UsageProfile, v: RangeSetupValues): UsageProfile {
    val p = confirmSameVehicle(install, existing, existing.id)
    val next = p.copy(
        revision = p.revision + 1,
        batteryReservePercent = v.engineStartPercent,
        usableTankLiters = v.tankLitres,
        petrolReservePercent = p.petrolReservePercent ?: RealRangePolicy.DEFAULT_PETROL_RESERVE_PERCENT,
        gaugeEligibility = FuelGaugeEligibility.APPROXIMATE,
    )
    save(next, acceptApproximateGauge = true)
    return next
}

private fun seedMarkerJson(s: SeedSummary): String = JSONObject()
    .put("atMs", s.atMs).put("electricTrips", s.electricTrips)
    .put("petrolTrips", s.petrolTrips).put("skippedTrips", s.skippedTrips)
    .toString()
