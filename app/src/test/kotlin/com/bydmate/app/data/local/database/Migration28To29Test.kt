package com.bydmate.app.data.local.database

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.bydmate.app.di.AppModule
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class Migration28To29Test {

    private val dbName = "migration-test-28-29.db"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun `schema version is 29`() {
        assertEquals(29, AppDatabase.SCHEMA_VERSION)
    }

    @Test
    fun `28 to 29 preserves data and creates all hot-path indexes while replacing trip_id index`() {
        helper.createDatabase(dbName, 28).use(::seedV28Rows)

        val migrated = helper.runMigrationsAndValidate(dbName, 29, true, AppModule.MIGRATION_28_29)
        try {
            val indexes = readIndexNames(migrated)
            val expectedAdded = listOf(
                "index_trip_points_trip_id_timestamp",
                "index_trip_points_timestamp",
                "index_cell_snapshots_day_key_timestamp",
                "index_cell_snapshots_honest_timestamp",
                "index_idle_drains_start_ts",
                "index_charge_points_timestamp",
                "index_trips_end_ts",
                "index_trips_cost",
            )
            for (idx in expectedAdded) {
                assertTrue("Missing expected index $idx in $indexes", idx in indexes)
            }
            assertFalse(
                "Legacy index_trip_points_trip_id should have been dropped",
                "index_trip_points_trip_id" in indexes,
            )

            assertV28RowsPreserved(migrated)
        } finally {
            migrated.close()
        }
    }

    private fun seedV28Rows(old: androidx.sqlite.db.SupportSQLiteDatabase) {
        old.execSQL(
            "INSERT INTO trips (id, start_ts, end_ts, distance_km, kwh_consumed, cost, source) " +
                "VALUES (10, 1000, 2000, 15.5, 2.8, NULL, 'energydata')",
        )
        old.execSQL(
            "INSERT INTO trip_points (trip_id, timestamp, lat, lon, speed_kmh) " +
                "VALUES (0, 1500, 53.9, 27.56, 55.0)",
        )
        old.execSQL(
            "INSERT INTO charges (id, start_ts, end_ts, soc_start, soc_end, kwh_charged, type, status, merged_count, cost_manual) " +
                "VALUES (20, 3000, 6000, 30, 80, 35.0, 'AC', 'COMPLETED', 0, 0)",
        )
        old.execSQL(
            "INSERT INTO charge_points (charge_id, timestamp, power_kw, soc) " +
                "VALUES (20, 3500, 11.0, 40)",
        )
        old.execSQL(
            "INSERT INTO cell_snapshots (timestamp, day_key, slot, cell_count, cells_mv_blob, temps_c_blob, " +
                "min_mv, max_mv, median_mv, delta_mv, min_cell_idx, max_cell_idx, honest) " +
                "VALUES (4000, '2026-12-28', 'REST', 2, X'01020304', X'14', 3290, 3300, 3295, 10, 0, 1, 1)",
        )
        old.execSQL(
            "INSERT INTO idle_drains (start_ts, end_ts, soc_start, soc_end, kwh_consumed) " +
                "VALUES (5000, 7000, 70, 69, 0.5)",
        )
    }

    private fun readIndexNames(db: androidx.sqlite.db.SupportSQLiteDatabase): Set<String> {
        val indexes = mutableSetOf<String>()
        db.query("SELECT name FROM sqlite_master WHERE type = 'index'").use { c ->
            while (c.moveToNext()) {
                indexes.add(c.getString(0))
            }
        }
        return indexes
    }

    private fun assertV28RowsPreserved(migrated: androidx.sqlite.db.SupportSQLiteDatabase) {
        migrated.query("SELECT distance_km, kwh_consumed FROM trips WHERE id = 10").use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertEquals(15.5, c.getDouble(0), 1e-6)
            assertEquals(2.8, c.getDouble(1), 1e-6)
        }
        migrated.query("SELECT trip_id, timestamp FROM trip_points").use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertEquals(0L, c.getLong(0))
            assertEquals(1500L, c.getLong(1))
        }
        migrated.query("SELECT charge_id, timestamp FROM charge_points").use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertEquals(20L, c.getLong(0))
            assertEquals(3500L, c.getLong(1))
        }
        migrated.query("SELECT day_key, honest FROM cell_snapshots").use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertEquals("2026-12-28", c.getString(0))
            assertEquals(1, c.getInt(1))
        }
        migrated.query("SELECT start_ts, kwh_consumed FROM idle_drains").use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertEquals(5000L, c.getLong(0))
            assertEquals(0.5, c.getDouble(1), 1e-6)
        }
    }

    @Test
    fun `withMigrations upgrades v28 database to v29 and serves Room DAOs`() = runBlocking {
        helper.createDatabase(dbName, 28).use { old ->
            old.execSQL(
                "INSERT INTO trips (id, start_ts, end_ts, distance_km, kwh_consumed, cost, source) " +
                    "VALUES (1, 10000, 20000, 12.0, 2.4, NULL, 'energydata')",
            )
            old.execSQL(
                "INSERT INTO trip_points (trip_id, timestamp, lat, lon) VALUES (0, 15000, 53.9, 27.5)",
            )
        }

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = AppModule.withMigrations(
            Room.databaseBuilder(ctx, AppDatabase::class.java, dbName).allowMainThreadQueries(),
        ).build()
        try {
            val uncosted = db.tripDao().getTripsWithoutCost()
            assertEquals(1, uncosted.size)
            assertEquals(1L, uncosted.single().id)

            val range = db.tripPointDao().unattachedRange()
            assertEquals(15000L, range?.minTs)
            assertEquals(15000L, range?.maxTs)
        } finally {
            db.close()
        }
    }
}
