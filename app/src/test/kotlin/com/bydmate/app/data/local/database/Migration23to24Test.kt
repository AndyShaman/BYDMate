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
    @Test fun `migration preserves old trip and leaves edge provenance unknown`() {
        val name = "migration-trip-edge-provenance.db"
        helper.createDatabase(name, 23).use { db ->
            db.execSQL("INSERT INTO trips (id, start_ts, end_ts, odometer_start_km, odometer_end_km) VALUES (1, 100, 200, 10.0, 20.0)")
        }
        helper.runMigrationsAndValidate(name, 24, true, AppModule.MIGRATION_23_24).use { db ->
            db.query("SELECT odometer_start_km, odometer_end_km, odometer_start_provenance, odometer_end_provenance FROM trips WHERE id=1").use { c ->
                assertTrue(c.moveToFirst()); assertEquals(10.0, c.getDouble(0), 0.0); assertEquals(20.0, c.getDouble(1), 0.0)
                assertTrue(c.isNull(2)); assertTrue(c.isNull(3))
            }
        }
    }

    @Test fun `migration creates persistent observation diagnostics`() {
        val name = "migration-observation-diagnostics.db"
        helper.createDatabase(name, 23).close()
        helper.runMigrationsAndValidate(name, 24, true, AppModule.MIGRATION_23_24).use { db ->
            db.execSQL("""INSERT INTO usage_checkpoints (drive_id, leg_id, installation_id, generation, start_ts,
                odometer_start_provenance, odometer_end_provenance, status, fuel_ownership,
                electric_ownership, engine_distance_provenance)
                VALUES ('defaults','l','i',1,10,'missing','missing','active','unknown','unknown','missing')""")
            db.query("SELECT distance_known_subtotal, observed_duration_ms, distance_missing_interval, duration_missing_interval, fuel_distance_matched_amount, electric_distance_matched_amount, engine_distance_matched_amount FROM usage_checkpoints WHERE drive_id = 'defaults'").use { c ->
                assertTrue(c.moveToFirst()); assertTrue(c.isNull(0)); assertTrue(c.isNull(1)); assertEquals(0, c.getInt(2)); assertEquals(0, c.getInt(3)); (4..6).forEach { assertTrue(c.isNull(it)) }
            }
            db.execSQL("UPDATE usage_checkpoints SET distance_known_subtotal=12.5, observed_duration_ms=1000, distance_missing_interval=1, duration_missing_interval=1, fuel_distance_matched_amount=0.5, electric_distance_matched_amount=1.5, engine_distance_matched_amount=2.5 WHERE drive_id='defaults'")
            db.query("SELECT distance_known_subtotal, observed_duration_ms, distance_missing_interval, duration_missing_interval, fuel_distance_matched_amount, electric_distance_matched_amount, engine_distance_matched_amount FROM usage_checkpoints WHERE drive_id = 'defaults'").use { c ->
                assertTrue(c.moveToFirst()); assertEquals(12.5, c.getDouble(0), 0.0); assertEquals(1000, c.getInt(1)); assertEquals(1, c.getInt(2)); assertEquals(1, c.getInt(3)); assertEquals(0.5, c.getDouble(4), 0.0); assertEquals(1.5, c.getDouble(5), 0.0); assertEquals(2.5, c.getDouble(6), 0.0)
            }
            db.query("SELECT frame_revision, frame_writer_id, frame_base_revision, frame_base_writer_id FROM usage_checkpoints WHERE drive_id = 'defaults'").use { c ->
                assertTrue(c.moveToFirst()); assertEquals(0L, c.getLong(0)); assertTrue(c.isNull(1)); assertEquals(0L, c.getLong(2)); assertTrue(c.isNull(3))
            }
            db.query("SELECT profile_id FROM usage_checkpoints WHERE drive_id = 'defaults'").use { c -> assertTrue(c.moveToFirst()); assertTrue(c.isNull(0)) }
            db.execSQL("INSERT INTO usage_coverage_gaps (id, drive_id, start_ts, end_ts, affected_metrics, reason) VALUES ('g','d',10,20,7,'unknown')")
            db.query("SELECT profile_id, leg_id FROM usage_coverage_gaps WHERE id='g'").use { c -> assertTrue(c.moveToFirst()); assertTrue(c.isNull(0)); assertTrue(c.isNull(1)) }
            db.query("SELECT recording_source FROM usage_checkpoints WHERE drive_id = 'defaults'").use { c -> assertTrue(c.moveToFirst()); assertEquals("unknown", c.getString(0)) }
            db.query("SELECT fresh_rpm_count, fresh_fuel_count, fresh_soc_count, fresh_hev_count, sampling_gap_count, rejection_counts_json, last_rejection_reason, observation_run_id FROM usage_checkpoints WHERE drive_id = 'defaults'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(listOf  (0, 0, 0, 0, 0), (0..4).map(c::getInt))
                assertEquals("{}", c.getString(5))
                assertTrue(c.isNull(6)); assertTrue(c.isNull(7))
            }
            db.execSQL("""INSERT INTO usage_checkpoints (drive_id, leg_id, installation_id, generation, start_ts,
                odometer_start_provenance, odometer_end_provenance, status, fuel_ownership,
                electric_ownership, engine_distance_provenance, fresh_rpm_count, fresh_fuel_count,
                fresh_soc_count, fresh_hev_count, sampling_gap_count, rejection_counts_json,
                last_rejection_reason, observation_run_id)
                VALUES ('d','l','i',1,10,'missing','missing','active','unknown','unknown',
                'missing',2,3,4,5,6,'{"GAP":6}','GAP','run')""")
            db.query("SELECT fresh_rpm_count, fresh_fuel_count, fresh_soc_count, fresh_hev_count, sampling_gap_count, rejection_counts_json, last_rejection_reason, observation_run_id FROM usage_checkpoints WHERE drive_id = 'd'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(listOf(2, 3, 4, 5, 6), (0..4).map(c::getInt))
                assertEquals("{\"GAP\":6}", c.getString(5))
                assertEquals("GAP", c.getString(6))
                assertEquals("run", c.getString(7))
            }
            db.execSQL("""INSERT INTO driving_usage_windows (id, profile_id, drive_id, source, start_ts, end_ts,
                distance_km, observed_ms, low_km, medium_km, high_km, stationary_ms, moving_ms,
                temperature_ms, energy_provenance, quality_flags, policy_version, mean_moving_speed_kmh)
                VALUES ('w','p','d','electric',10,20,5,1000,5,0,0,0,1000,0,'missing',0,1,42.5)""")
            db.query("SELECT mean_moving_speed_kmh FROM driving_usage_windows WHERE id = 'w'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(42.5, c.getDouble(0), 0.0)
            }
            db.query("SELECT start_monotonic_ms, end_monotonic_ms, observation_run_id FROM driving_usage_windows WHERE id = 'w'").use { c ->
                assertTrue(c.moveToFirst())
                assertTrue(c.isNull(0)); assertTrue(c.isNull(1)); assertTrue(c.isNull(2))
            }
            db.execSQL("UPDATE driving_usage_windows SET start_monotonic_ms=123, end_monotonic_ms=456, observation_run_id='run' WHERE id='w'")
            db.query("SELECT start_monotonic_ms, end_monotonic_ms, observation_run_id FROM driving_usage_windows WHERE id = 'w'").use { c ->
                assertTrue(c.moveToFirst()); assertEquals(123L, c.getLong(0)); assertEquals(456L, c.getLong(1)); assertEquals("run", c.getString(2))
            }
        }
    }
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
            db.query("SELECT fuel_distance_matched_amount, electric_distance_matched_amount, engine_distance_matched_amount, engine_covered_km, engine_covered_ms FROM trips").use { c ->
                while (c.moveToNext()) (0..4).forEach { assertTrue(c.isNull(it)) }
            }
            db.query("SELECT observed_fuel_known_subtotal, observed_fuel_missing_interval, observed_electric_known_subtotal, observed_engine_distance_provenance, observed_distance_known_subtotal, observed_duration_ms FROM trips").use { c ->
                while (c.moveToNext()) for (i in 0 until c.columnCount) assertTrue(c.isNull(i))
            }
            db.query("SELECT value FROM settings WHERE `key` = 'trip1_reset_ts'").use { c -> c.moveToFirst(); assertEquals("123", c.getString(0)) }
            db.query("SELECT fuel_total FROM counter_snapshots").use { c -> c.moveToFirst(); assertEquals(42.0, c.getDouble(0), 0.0) }
            db.query("SELECT home_rate FROM tariff_periods").use { c -> c.moveToFirst(); assertEquals(0.2, c.getDouble(0), 0.0) }
        }
    }
}
