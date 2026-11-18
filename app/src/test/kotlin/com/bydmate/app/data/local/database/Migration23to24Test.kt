package com.bydmate.app.data.local.database

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.bydmate.app.di.AppModule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class Migration23to24Test {
    @get:Rule val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java)
    @Test fun `migration preserves trips counters settings and tariffs with unknown coverage`() {
        val name = "migration-23-24.db"
        helper.createDatabase(name, 23).use { db ->
            db.execSQL("INSERT INTO trips (start_ts, end_ts, distance_km, kwh_consumed, source) VALUES (100, 200, 12, 3, 'live')")
            db.execSQL("INSERT INTO trips (start_ts, end_ts, distance_km, fuel_liters, hev_km, source) VALUES (300, 400, 40, 4, 30, 'energydata')")
            db.execSQL("INSERT INTO settings (`key`, value) VALUES ('trip1_reset_ts', '123')")
            db.execSQL("INSERT INTO counter_snapshots (ts, fuel_total, reason) VALUES (500, 42, 'ignition_on')")
            db.execSQL("INSERT INTO tariff_periods (start_ts, home_rate, dc_rate, ac_loss_pct, dc_loss_pct, trip_rule) VALUES (0, 0.2, 0.73, 10, 5, 'home')")
        }
        helper.runMigrationsAndValidate(name, 24, true, AppModule.MIGRATION_23_24).use { db ->
            db.query("SELECT count(*), sum(distance_km), sum(fuel_liters), count(fuel_covered_km) FROM trips").use { c -> c.moveToFirst(); assertEquals(2, c.getInt(0)); assertEquals(52.0, c.getDouble(1), 0.0); assertEquals(4.0, c.getDouble(2), 0.0); assertEquals(0, c.getInt(3)) }
            db.query("SELECT value FROM settings WHERE `key` = 'trip1_reset_ts'").use { c -> c.moveToFirst(); assertEquals("123", c.getString(0)) }
            db.query("SELECT fuel_total FROM counter_snapshots").use { c -> c.moveToFirst(); assertEquals(42.0, c.getDouble(0), 0.0) }
            db.query("SELECT home_rate FROM tariff_periods").use { c -> c.moveToFirst(); assertEquals(0.2, c.getDouble(0), 0.0) }
        }
    }
}
