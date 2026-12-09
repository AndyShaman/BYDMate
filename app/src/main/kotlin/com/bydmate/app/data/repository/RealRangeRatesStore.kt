package com.bydmate.app.data.repository

import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.RealRangeRatesCodec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Learned real-range rates, kept as one settings row so they survive the usage-window retention. */
@Singleton
class RealRangeRatesStore @Inject constructor(private val db: AppDatabase) {
    private val dao = db.settingsDao()

    suspend fun get(): RealRangeRates? = dao.get(KEY)?.let(RealRangeRatesCodec::decode)

    fun observe(): Flow<RealRangeRates?> = dao.observe(KEY).map { it?.let(RealRangeRatesCodec::decode) }

    /** Null when the stored row belongs to another vehicle profile. */
    suspend fun getFor(profileId: String): RealRangeRates? = get()?.takeIf { it.profileId == profileId }

    /** Read, transform and write in one transaction so concurrent writers never lose fields. */
    suspend fun update(transform: (RealRangeRates?) -> RealRangeRates?) {
        db.withTransaction {
            val next = transform(get())
            dao.set(SettingEntity(KEY, next?.let(RealRangeRatesCodec::encode) ?: ""))
        }
    }

    suspend fun clear() {
        dao.set(SettingEntity(KEY, ""))
    }

    companion object {
        const val KEY = "real_range_rates_v1"
    }
}
