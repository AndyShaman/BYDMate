package com.bydmate.app.data.repository

import com.bydmate.app.data.local.dao.PlaceDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.diagnostics.PerfMetrics
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlaceRepository @Inject constructor(
    private val placeDao: PlaceDao,
    private val ruleDao: RuleDao
) {
    private val cacheMutex = Mutex()
    @Volatile private var cachedPlaces: List<PlaceEntity>? = null

    fun getAll(): Flow<List<PlaceEntity>> = placeDao.getAll()

    suspend fun getAllSnapshot(): List<PlaceEntity> {
        cachedPlaces?.let { return it }
        return cacheMutex.withLock {
            cachedPlaces?.let { return@withLock it }
            PerfMetrics.recordSqlRead()
            placeDao.getAllSnapshot().also { cachedPlaces = it }
        }
    }

    suspend fun getById(id: Long): PlaceEntity? = placeDao.getById(id)

    suspend fun insert(place: PlaceEntity): Long = cacheMutex.withLock {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            placeDao.insert(place).also { cachedPlaces = null }
        }
    }

    suspend fun update(place: PlaceEntity) = cacheMutex.withLock {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            placeDao.update(place)
            cachedPlaces = null
        }
    }

    suspend fun delete(place: PlaceEntity) = cacheMutex.withLock {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            placeDao.delete(place)
            cachedPlaces = null
        }
    }

    /** Emits on every change of the rules table: place usage counts follow it. */
    fun ruleChanges(): Flow<List<RuleEntity>> = ruleDao.getAll()

    /** Returns how many automation rules reference this place (via place_enter/place_exit triggers). */
    suspend fun countRulesUsingPlace(placeId: Long): Int = ruleDao.countRulesUsingPlace(placeId)
}
