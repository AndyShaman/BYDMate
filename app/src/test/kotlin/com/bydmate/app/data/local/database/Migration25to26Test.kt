package com.bydmate.app.data.local.database

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.trips.TripEnergySource
import com.bydmate.app.di.AppModule
import com.bydmate.app.domain.calculator.RangeHistoryMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun `25 to 26 legacy null energy_source rows do not pollute effectiveCapacityKwh`() {
        helper.createDatabase(dbName, 25).use { old ->
            for (i in 1..5) {
                val startTs = i * 100_000L
                old.execSQL(
                    "INSERT INTO trips (id, start_ts, end_ts, distance_km, kwh_consumed, soc_start, soc_end, source) " +
                        "VALUES ($i, $startTs, ${startTs + 50_000L}, 20.0, 7.29, 80, 70, 'energydata')"
                )
            }
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 26, true, AppModule.MIGRATION_25_26)
        for (i in 6..10) {
            val startTs = i * 100_000L
            migrated.execSQL(
                "INSERT INTO trips (id, start_ts, end_ts, distance_km, kwh_consumed, soc_start, soc_end, source, energy_source) " +
                    "VALUES ($i, $startTs, ${startTs + 50_000L}, 20.0, 6.2, 80, 70, 'energydata', '${TripEnergySource.ENERGYDATA}')"
            )
        }

        val trips = mutableListOf<TripEntity>()
        migrated.query(
            "SELECT id, start_ts, end_ts, distance_km, kwh_consumed, soc_start, soc_end, energy_source " +
                "FROM trips ORDER BY start_ts ASC"
        ).use { c ->
            while (c.moveToNext()) {
                trips += TripEntity(
                    id = c.getLong(0),
                    startTs = c.getLong(1),
                    endTs = c.getLong(2),
                    distanceKm = c.getDouble(3),
                    kwhConsumed = c.getDouble(4),
                    socStart = c.getInt(5),
                    socEnd = c.getInt(6),
                    energySource = if (c.isNull(7)) null else c.getString(7),
                )
            }
        }
        migrated.close()

        assertEquals(10, trips.size)
        trips.take(5).forEach { assertNull(it.energySource) }
        trips.drop(5).forEach { assertEquals(TripEnergySource.ENERGYDATA, it.energySource) }
        assertEquals(
            62.0,
            RangeHistoryMath.effectiveCapacityKwh(trips, nominalCapacityKwh = 72.9, sohPercent = 95.0),
            1e-6,
        )
    }
}
