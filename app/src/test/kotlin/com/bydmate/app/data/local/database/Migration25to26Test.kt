package com.bydmate.app.data.local.database

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.bydmate.app.di.AppModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class Migration25to26Test {

    private val dbName = "migration-test-25-26.db"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java
    )

    @Test
    fun `25 to 26 preserves trip rows and adds nullable energy_source column`() {
        helper.createDatabase(dbName, 25).use { old ->
            old.execSQL(
                "INSERT INTO trips (id, start_ts, end_ts, distance_km, kwh_consumed, source) " +
                    "VALUES (1, 1000, 2000, 42.5, 8.1, 'energydata')"
            )
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 26, true, AppModule.MIGRATION_25_26)

        migrated.query(
            "SELECT id, start_ts, end_ts, distance_km, kwh_consumed, source, energy_source " +
                "FROM trips ORDER BY id"
        ).use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertEquals(1L, c.getLong(0))
            assertEquals(1000L, c.getLong(1))
            assertEquals(2000L, c.getLong(2))
            assertEquals(42.5, c.getDouble(3), 1e-9)
            assertEquals(8.1, c.getDouble(4), 1e-9)
            assertEquals("energydata", c.getString(5))
            assertTrue(c.isNull(6))
        }
        migrated.close()
    }
}
