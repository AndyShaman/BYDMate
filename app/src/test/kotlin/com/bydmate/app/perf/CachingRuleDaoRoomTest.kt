package com.bydmate.app.perf

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.RuleInserts
import com.bydmate.app.data.local.dao.CachingRuleDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.RuleEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Real Room integration test for [CachingRuleDao] verifying zero AB-BA deadlocks with
 * `db.withTransaction` ([RuleInserts]) and post-commit/rollback cache consistency.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CachingRuleDaoRoomTest {

    private lateinit var db: AppDatabase
    private lateinit var cachingDao: CachingRuleDao

    @Before fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        cachingDao = CachingRuleDao(db.ruleDao(), db)
        RuleInserts.bind(cachingDao, db)
    }

    @After fun tearDown() {
        db.close()
    }

    @Test fun `concurrent withTransaction inserts and setEnabled never deadlock and stay consistent`() = runBlocking {
        val seedId = cachingDao.insert(RuleEntity(name = "seed", triggers = "[]", actions = "[]", enabled = true))
        assertEquals(1, cachingDao.getEnabled().size)

        val jobs = listOf(
            launch(Dispatchers.IO) {
                repeat(15) { i ->
                    RuleInserts.insertAllWithinLimit(
                        cachingDao,
                        listOf(RuleEntity(name = "tx-$i", triggers = "[]", actions = "[]", enabled = true)),
                        limit = 100,
                    )
                }
            },
            launch(Dispatchers.IO) {
                repeat(20) { i ->
                    cachingDao.setEnabled(seedId, i % 2 == 0)
                    cachingDao.getEnabled()
                }
            },
        )
        jobs.joinAll()

        val enabled = cachingDao.getEnabled()
        val direct = db.ruleDao().getEnabled()
        assertEquals("cached enabled set must match Room after concurrent tx + writes", direct.map { it.id }.toSet(), enabled.map { it.id }.toSet())
        assertTrue(enabled.size >= 15)
    }

    @Test fun `rolled-back transaction bypasses cache inside tx and never pollutes cache after rollback`() = runBlocking {
        cachingDao.insert(RuleEntity(name = "keep", triggers = "[]", actions = "[]", enabled = true))
        assertEquals(listOf("keep"), cachingDao.getEnabled().map { it.name })

        var insideTxNames: List<String> = emptyList()
        runCatching {
            db.withTransaction {
                // Insert via cachingDao and read via cachingDao inside the transaction:
                // if inOuterTransaction() bypass is broken, getEnabled() caches the uncommitted
                // row and serves it even after rollback (since Room InvalidationTracker does not
                // fire on rollback).
                cachingDao.insert(RuleEntity(name = "rolled-back", triggers = "[]", actions = "[]", enabled = true))
                insideTxNames = cachingDao.getEnabled().map { it.name }
                error("force rollback")
            }
        }

        assertEquals(
            "getEnabled() inside an outer Room transaction must see uncommitted rows",
            setOf("keep", "rolled-back"),
            insideTxNames.toSet(),
        )
        assertEquals(
            "rolled-back row read inside tx must never remain cached after rollback",
            listOf("keep"),
            cachingDao.getEnabled().map { it.name },
        )
    }

    @Test fun `getEnabled inside an outer transaction bypasses warm cache even for direct DAO writes`() = runBlocking {
        // Synchronous query executor ensures seed commit's InvalidationTracker refresh completes
        // before warming the cache (zero background thread timing flake).
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val syncDb = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .build()
        try {
            val txDao = CachingRuleDao(syncDb.ruleDao(), syncDb)
            txDao.insert(RuleEntity(name = "keep", triggers = "[]", actions = "[]", enabled = true))
            assertEquals(listOf("keep"), txDao.getEnabled().map { it.name })

            var insideTxNames: List<String> = emptyList()
            runCatching {
                syncDb.withTransaction {
                    // Direct write via Room's underlying DAO leaves the warm cache intact;
                    // getEnabled() must bypass the cache while inOuterTransaction() is true.
                    syncDb.ruleDao().insert(RuleEntity(name = "tx-direct", triggers = "[]", actions = "[]", enabled = true))
                    insideTxNames = txDao.getEnabled().map { it.name }
                    error("force rollback")
                }
            }

            assertEquals(
                "inOuterTransaction() must bypass warm cache on entry",
                setOf("keep", "tx-direct"),
                insideTxNames.toSet(),
            )
            assertEquals(listOf("keep"), txDao.getEnabled().map { it.name })
        } finally {
            syncDb.close()
        }
    }
}
