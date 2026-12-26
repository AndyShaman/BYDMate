package com.bydmate.app.data.local.dao

import androidx.room.InvalidationTracker
import androidx.room.RoomDatabase
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.diagnostics.PerfMetrics
import java.util.concurrent.atomic.AtomicLong

/**
 * Lock-free in-memory cache for [RuleDao.getEnabled].
 *
 * Avoids holding any mutex across Room DAO calls (eliminating AB-BA deadlocks with outer
 * `db.withTransaction` blocks such as [com.bydmate.app.data.automation.RuleInserts]).
 * Uses a monotonic [generation] stamp to discard stale reads racing with writes, bypasses the
 * cache while an outer Room transaction is active, and observes Room's [InvalidationTracker] so
 * committed transactions invalidate the cache immediately after commit.
 */
class CachingRuleDao(
    private val delegate: RuleDao,
    private val db: RoomDatabase? = null,
) : RuleDao by delegate {

    private data class CacheSnapshot(val generation: Long, val rules: List<RuleEntity>)

    private val generation = AtomicLong(0L)
    @Volatile private var cached: CacheSnapshot? = null

    init {
        db?.invalidationTracker?.addObserver(
            object : InvalidationTracker.Observer(TABLE_NAME) {
                override fun onInvalidated(tables: Set<String>) {
                    invalidate()
                }
            }
        )
    }

    internal fun invalidate() {
        generation.incrementAndGet()
        cached = null
    }

    private fun inOuterTransaction(): Boolean = db?.inTransaction() == true

    override suspend fun getEnabled(): List<RuleEntity> {
        if (inOuterTransaction()) {
            PerfMetrics.recordSqlRead()
            return delegate.getEnabled()
        }
        val genBefore = generation.get()
        cached?.let { snap ->
            if (snap.generation == genBefore) return snap.rules
        }
        PerfMetrics.recordSqlRead()
        val loaded = delegate.getEnabled()
        if (!inOuterTransaction() && generation.get() == genBefore) {
            cached = CacheSnapshot(genBefore, loaded)
        }
        return loaded
    }

    override suspend fun insert(rule: RuleEntity): Long {
        invalidate()
        PerfMetrics.recordSqlWrite()
        return try {
            delegate.insert(rule)
        } finally {
            invalidate()
        }
    }

    override suspend fun update(rule: RuleEntity) {
        invalidate()
        PerfMetrics.recordSqlWrite()
        try {
            delegate.update(rule)
        } finally {
            invalidate()
        }
    }

    override suspend fun delete(rule: RuleEntity) {
        invalidate()
        PerfMetrics.recordSqlWrite()
        try {
            delegate.delete(rule)
        } finally {
            invalidate()
        }
    }

    override suspend fun updateLastTriggered(id: Long, ts: Long) {
        invalidate()
        PerfMetrics.recordSqlWrite()
        try {
            delegate.updateLastTriggered(id, ts)
        } finally {
            invalidate()
        }
    }

    override suspend fun setEnabled(id: Long, enabled: Boolean) {
        invalidate()
        PerfMetrics.recordSqlWrite()
        try {
            delegate.setEnabled(id, enabled)
        } finally {
            invalidate()
        }
    }

    private companion object {
        const val TABLE_NAME = "automation_rules"
    }
}
