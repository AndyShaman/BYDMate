package com.bydmate.app.data.repository

import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.SettingEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

enum class UsageConditions { AUTO, LOW, MIXED, HIGH }
enum class FuelGaugeEligibility { APPROXIMATE, DISABLED }

data class UsageProfile(
    val id: String,
    val installationId: String,
    val revision: Long,
    val confirmed: Boolean,
    val batteryReservePercent: Int?,
    val usableTankLiters: Double?,
    val petrolReservePercent: Int?,
    val gaugeEligibility: FuelGaugeEligibility?,
    val gaugeDisabledReason: String?,
    val gaugeValidatedAt: Long?,
    val conditions: UsageConditions,
)

/** The entire profile is one settings row, so observers and readers see one coherent revision. */
@Singleton
class UsageProfileRepository @Inject constructor(private val db: AppDatabase) {
    private val dao = db.settingsDao()
    private val key = "usage_profile_v1"
    suspend fun get(): UsageProfile? = dao.get(key)?.let(::decode)
    fun observe(): Flow<UsageProfile?> = dao.observe(key).map { it?.let(::decode) }

    suspend fun save(profile: UsageProfile, confirmedVehicleChange: Boolean = false, acceptApproximateGauge: Boolean = false) {
        require(runCatching { UUID.fromString(profile.id) }.isSuccess)
        require(profile.installationId.isNotBlank() && profile.revision >= 0)
        require(profile.batteryReservePercent == null || profile.batteryReservePercent in 0..99)
        require(profile.petrolReservePercent == null || profile.petrolReservePercent in 0..99)
        require(profile.usableTankLiters == null || (profile.usableTankLiters.isFinite() && profile.usableTankLiters > 0 && profile.usableTankLiters <= 200))
        require(profile.gaugeEligibility != FuelGaugeEligibility.APPROXIMATE || (profile.confirmed && profile.usableTankLiters != null))
        require(profile.gaugeEligibility != FuelGaugeEligibility.DISABLED || !profile.gaugeDisabledReason.isNullOrBlank())
        db.withTransaction {
            val previous = get()
            if (profile.gaugeEligibility == FuelGaugeEligibility.APPROXIMATE &&
                (previous?.gaugeEligibility != FuelGaugeEligibility.APPROXIMATE || previous.usableTankLiters != profile.usableTankLiters)) {
                require(acceptApproximateGauge)
            }
            if (previous != null && (previous.id != profile.id || previous.installationId != profile.installationId)) {
                require(confirmedVehicleChange && profile.confirmed)
                db.drivingUsageWindowDao().deleteAll()
            }
            if (previous != null && previous.id == profile.id) require(profile.revision > previous.revision)
            dao.set(SettingEntity(key, encode(profile)))
        }
    }

    private fun encode(p: UsageProfile): String = JSONObject().apply {
        put("id", p.id); put("installationId", p.installationId); put("revision", p.revision); put("confirmed", p.confirmed)
        put("batteryReservePercent", p.batteryReservePercent ?: JSONObject.NULL); put("usableTankLiters", p.usableTankLiters ?: JSONObject.NULL)
        put("petrolReservePercent", p.petrolReservePercent ?: JSONObject.NULL); put("gaugeEligibility", p.gaugeEligibility?.name ?: JSONObject.NULL)
        put("gaugeDisabledReason", p.gaugeDisabledReason ?: JSONObject.NULL); put("gaugeValidatedAt", p.gaugeValidatedAt ?: JSONObject.NULL); put("conditions", p.conditions.name)
    }.toString()
    private fun decode(raw: String): UsageProfile = JSONObject(raw).let { j ->
        UsageProfile(j.getString("id"), j.getString("installationId"), j.getLong("revision"), j.getBoolean("confirmed"),
            if (j.isNull("batteryReservePercent")) null else j.getInt("batteryReservePercent"),
            if (j.isNull("usableTankLiters")) null else j.getDouble("usableTankLiters"),
            if (j.isNull("petrolReservePercent")) null else j.getInt("petrolReservePercent"),
            if (j.isNull("gaugeEligibility")) null else FuelGaugeEligibility.valueOf(j.getString("gaugeEligibility")),
            if (j.isNull("gaugeDisabledReason")) null else j.getString("gaugeDisabledReason"),
            if (j.isNull("gaugeValidatedAt")) null else j.getLong("gaugeValidatedAt"), UsageConditions.valueOf(j.getString("conditions")))
    }
}
