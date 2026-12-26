package com.bydmate.app.data.local.dao

import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.diagnostics.PerfMetrics
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * In-memory cache for [RuleDao.getEnabled], synchronously invalidated on every write through this
 * DAO. Eliminates the per-tick and per-push SQLite query in [com.bydmate.app.data.automation.AutomationEngine]
 * without introducing async-Flow staleness after rule edits.
 */
class CachingRuleDao(private val delegate: RuleDao) : RuleDao by delegate {

    private val mutex = Mutex()
    @Volatile private var cachedEnabled: List<RuleEntity>? = null

    override suspend fun getEnabled(): List<RuleEntity> {
        cachedEnabled?.let { return it }
        return mutex.withLock {
            cachedEnabled?.let { return@withLock it }
            PerfMetrics.recordSqlRead()
            delegate.getEnabled().also { cachedEnabled = it }
        }
    }

    override suspend fun insert(rule: RuleEntity): Long = mutex.withLock {
        PerfMetrics.recordSqlWrite()
        delegate.insert(rule).also { cachedEnabled = null }
    }

    override suspend fun update(rule: RuleEntity) = mutex.withLock {
        PerfMetrics.recordSqlWrite()
        delegate.update(rule)
        cachedEnabled = null
    }

    override suspend fun delete(rule: RuleEntity) = mutex.withLock {
        PerfMetrics.recordSqlWrite()
        delegate.delete(rule)
        cachedEnabled = null
    }

    override suspend fun updateLastTriggered(id: Long, ts: Long) = mutex.withLock {
        PerfMetrics.recordSqlWrite()
        delegate.updateLastTriggered(id, ts)
        cachedEnabled = null
    }

    override suspend fun setEnabled(id: Long, enabled: Boolean) = mutex.withLock {
        PerfMetrics.recordSqlWrite()
        delegate.setEnabled(id, enabled)
        cachedEnabled = null
    }
}
