package com.bydmate.app.di

import com.bydmate.app.diagnostics.DiagnosticLogCapture
import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.bydmate.app.data.automation.RuleInserts
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.local.dao.BatterySnapshotDao
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.ChargePointDao
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.OdometerSampleDao
import com.bydmate.app.data.local.dao.PlaceDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.dao.TripTombstoneDao
import com.bydmate.app.data.local.dao.VehicleWriteLogDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.loop.CadenceConfig
import com.bydmate.app.data.loop.SharedAdaptiveLoop
import com.bydmate.app.data.nativestack.ParsReader
import com.bydmate.app.data.trips.TripRecorder
import com.bydmate.app.domain.calculator.OdometerConsumptionBuffer
import com.bydmate.app.domain.calculator.RangeAvgSource
import com.bydmate.app.domain.calculator.ManualRangeCalculator
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.domain.calculator.SocInterpolator
import com.bydmate.app.domain.calculator.SocInterpolatorPrefs
import com.bydmate.app.domain.calculator.SocInterpolatorPrefsImpl
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    internal val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS idle_drains (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    start_ts INTEGER NOT NULL,
                    end_ts INTEGER,
                    soc_start INTEGER,
                    soc_end INTEGER,
                    kwh_consumed REAL
                )
            """)
        }
    }

    internal val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // TripEntity: battery temp + cost
            db.execSQL("ALTER TABLE trips ADD COLUMN bat_temp_avg REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN bat_temp_max REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN bat_temp_min REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN cost REAL")
            // ChargeEntity: battery temp + avg power
            db.execSQL("ALTER TABLE charges ADD COLUMN bat_temp_avg REAL")
            db.execSQL("ALTER TABLE charges ADD COLUMN bat_temp_max REAL")
            db.execSQL("ALTER TABLE charges ADD COLUMN bat_temp_min REAL")
            db.execSQL("ALTER TABLE charges ADD COLUMN avg_power_kw REAL")
            // ChargePointEntity: battery temp per sample
            db.execSQL("ALTER TABLE charge_points ADD COLUMN bat_temp INTEGER")
        }
    }

    internal val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // ChargeEntity: session status, cell voltages, 12V, ext temp, merge count
            db.execSQL("ALTER TABLE charges ADD COLUMN status TEXT NOT NULL DEFAULT 'COMPLETED'")
            db.execSQL("ALTER TABLE charges ADD COLUMN cell_voltage_min REAL")
            db.execSQL("ALTER TABLE charges ADD COLUMN cell_voltage_max REAL")
            db.execSQL("ALTER TABLE charges ADD COLUMN voltage_12v REAL")
            db.execSQL("ALTER TABLE charges ADD COLUMN exterior_temp INTEGER")
            db.execSQL("ALTER TABLE charges ADD COLUMN merged_count INTEGER NOT NULL DEFAULT 0")
            // TripEntity: exterior temp
            db.execSQL("ALTER TABLE trips ADD COLUMN exterior_temp INTEGER")
        }
    }

    internal val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Indices for faster queries
            db.execSQL("CREATE INDEX IF NOT EXISTS index_trips_start_ts ON trips(start_ts)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_charges_start_ts ON charges(start_ts)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_charges_status ON charges(status)")
            // Battery degradation tracking table
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS battery_snapshots (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    timestamp INTEGER NOT NULL,
                    odometer_km REAL,
                    soc_start INTEGER NOT NULL,
                    soc_end INTEGER NOT NULL,
                    kwh_charged REAL NOT NULL,
                    calculated_capacity_kwh REAL,
                    soh_percent REAL,
                    cell_delta_v REAL,
                    bat_temp_avg REAL,
                    charge_id INTEGER
                )
            """)
            db.execSQL("CREATE INDEX IF NOT EXISTS index_battery_snapshots_timestamp ON battery_snapshots(timestamp)")
        }
    }

    internal val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE trips ADD COLUMN source TEXT NOT NULL DEFAULT 'live'")
            db.execSQL("ALTER TABLE trips ADD COLUMN byd_id INTEGER")
        }
    }

    // Remove FOREIGN KEY from trip_points — tripId=0 (GPS before trip match) caused
    // SQLITE_CONSTRAINT_FOREIGNKEY (code 787), losing all GPS points
    internal val MIGRATION_6_7 = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS trip_points_new (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    trip_id INTEGER NOT NULL,
                    timestamp INTEGER NOT NULL,
                    lat REAL NOT NULL,
                    lon REAL NOT NULL,
                    speed_kmh REAL
                )
            """)
            db.execSQL("INSERT INTO trip_points_new SELECT * FROM trip_points")
            db.execSQL("DROP TABLE trip_points")
            db.execSQL("ALTER TABLE trip_points_new RENAME TO trip_points")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_trip_points_trip_id ON trip_points(trip_id)")
        }
    }

    internal val MIGRATION_7_8 = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS automation_rules (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    trigger_logic TEXT NOT NULL DEFAULT 'AND',
                    triggers TEXT NOT NULL,
                    actions TEXT NOT NULL,
                    cooldown_seconds INTEGER NOT NULL DEFAULT 60,
                    require_park INTEGER NOT NULL DEFAULT 0,
                    confirm_before_execute INTEGER NOT NULL DEFAULT 0,
                    last_triggered_at INTEGER,
                    trigger_count INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )
            """)
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS automation_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    rule_id INTEGER NOT NULL,
                    rule_name TEXT NOT NULL,
                    triggered_at INTEGER NOT NULL,
                    triggers_snapshot TEXT NOT NULL,
                    actions_result TEXT NOT NULL,
                    success INTEGER NOT NULL
                )
            """)
            db.execSQL("CREATE INDEX IF NOT EXISTS index_automation_log_triggered_at ON automation_log(triggered_at)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_automation_log_rule_id ON automation_log(rule_id)")
        }
    }

    internal val MIGRATION_8_9 = object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS places (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    name TEXT NOT NULL,
                    lat REAL NOT NULL,
                    lon REAL NOT NULL,
                    radius_m INTEGER NOT NULL,
                    created_at INTEGER NOT NULL
                )
            """)
        }
    }

    internal val MIGRATION_9_10 = object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "ALTER TABLE automation_rules ADD COLUMN fire_once_per_trip INTEGER NOT NULL DEFAULT 0"
            )
        }
    }

    internal val MIGRATION_10_11 = object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS odometer_samples (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    mileage_km REAL NOT NULL,
                    total_elec_kwh REAL,
                    soc_percent INTEGER,
                    session_id INTEGER,
                    timestamp INTEGER NOT NULL
                )
            """)
            db.execSQL("CREATE INDEX IF NOT EXISTS index_odometer_samples_mileage_km ON odometer_samples(mileage_km)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_odometer_samples_session_id ON odometer_samples(session_id)")
        }
    }

    internal val MIGRATION_11_12 = object : Migration(11, 12) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // v12: autoservice catch-up trace + baseline source.
            // 4 new fields on existing 'charges' table — see spec section 5.1.
            db.execSQL("ALTER TABLE charges ADD COLUMN lifetime_kwh_at_start REAL")
            db.execSQL("ALTER TABLE charges ADD COLUMN lifetime_kwh_at_finish REAL")
            db.execSQL("ALTER TABLE charges ADD COLUMN gun_state INTEGER")
            db.execSQL("ALTER TABLE charges ADD COLUMN detection_source TEXT")

            // One-shot cleanup of unfinished sessions left by the removed
            // ChargeTracker. COMPLETED sessions stay in history.
            db.execSQL("DELETE FROM charges WHERE status IN ('SUSPENDED', 'ACTIVE')")
        }
    }

    internal val MIGRATION_12_13 = object : Migration(12, 13) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Hot-path indices: byd_id is looked up per record in HistoryImporter's
            // sync loop; trip_points.timestamp is used by attachToTrip and the
            // GPS-thinning query.
            db.execSQL("CREATE INDEX IF NOT EXISTS index_trips_byd_id ON trips(byd_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_trip_points_timestamp ON trip_points(timestamp)")
        }
    }

    internal val MIGRATION_13_14 = object : Migration(13, 14) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS last_state (
                    id INTEGER NOT NULL PRIMARY KEY,
                    ts INTEGER NOT NULL,
                    soc INTEGER,
                    mileage REAL,
                    ignition INTEGER,
                    open_trip_id INTEGER,
                    trip_start_ts INTEGER,
                    trip_start_soc INTEGER,
                    trip_start_mileage REAL,
                    energydata_available INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
        }
    }

    // Internal so Migration14To15Test can reference it directly.
    internal val MIGRATION_14_15 = object : Migration(14, 15) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS vehicle_write_log (
                    id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
                    ts INTEGER NOT NULL,
                    actionName TEXT NOT NULL,
                    dev INTEGER NOT NULL,
                    fid INTEGER NOT NULL,
                    requested INTEGER NOT NULL,
                    readback INTEGER,
                    status INTEGER NOT NULL,
                    error TEXT,
                    validated INTEGER NOT NULL DEFAULT 0
                )
            """.trimIndent())
        }
    }

    internal val MIGRATION_15_16 = object : Migration(15, 16) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE last_state ADD COLUMN total_elec REAL")
            db.execSQL("ALTER TABLE last_state ADD COLUMN trip_start_total_elec REAL")
        }
    }

    internal val MIGRATION_16_17 = object : Migration(16, 17) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE automation_rules ADD COLUMN play_sound INTEGER NOT NULL DEFAULT 0")
            // Rules that used the audible notification action keep sounding via the new
            // per-rule flag. Must run BEFORE the kind rewrite below.
            db.execSQL("""UPDATE automation_rules SET play_sound = 1 WHERE actions LIKE '%"kind":"notification_sound"%'""")
            db.execSQL("""UPDATE automation_rules SET actions = replace(replace(actions, '"kind":"notification_sound"', '"kind":"notification"'), '"kind":"notification_silent"', '"kind":"notification"')""")
        }
    }

    internal val MIGRATION_17_18 = object : Migration(17, 18) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS trip_tombstones (byd_id INTEGER NOT NULL PRIMARY KEY)")
        }
    }

    internal val MIGRATION_18_19 = object : Migration(18, 19) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE trips ADD COLUMN exterior_temp_end INTEGER")
            db.execSQL("ALTER TABLE trip_points ADD COLUMN altitude REAL")
        }
    }

    internal val MIGRATION_19_20 = object : Migration(19, 20) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS `tariff_periods` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `start_ts` INTEGER NOT NULL,
                    `home_rate` REAL NOT NULL,
                    `dc_rate` REAL NOT NULL,
                    `ac_loss_pct` REAL NOT NULL,
                    `dc_loss_pct` REAL NOT NULL,
                    `trip_rule` TEXT NOT NULL
                )
            """.trimIndent())
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_tariff_periods_start_ts` ON `tariff_periods` (`start_ts`)")
            db.execSQL("ALTER TABLE charges ADD COLUMN meter_kwh REAL")
            db.execSQL("ALTER TABLE charges ADD COLUMN cost_manual INTEGER NOT NULL DEFAULT 0")
            // Seed the first period (start_ts = 0, covers the whole history) from the flat
            // settings the user already has. Existing `cost` values stay exactly as they are;
            // a recalculation only happens when the user adds or edits a period later.
            // The default only wins when the stored value is blank or not a number: a tariff of
            // 0 is legitimate (free charging at work) and must survive the upgrade. A numeric
            // string holds at least one digit and nothing outside digits and dots.
            db.execSQL("""
                INSERT INTO tariff_periods (start_ts, home_rate, dc_rate, ac_loss_pct, dc_loss_pct, trip_rule)
                SELECT 0,
                    COALESCE((SELECT CAST(REPLACE(value, ',', '.') AS REAL) FROM settings
                              WHERE key = 'home_tariff'
                                AND REPLACE(value, ',', '.') GLOB '*[0-9]*'
                                AND REPLACE(value, ',', '.') NOT GLOB '*[^0-9.]*'), 0.20),
                    COALESCE((SELECT CAST(REPLACE(value, ',', '.') AS REAL) FROM settings
                              WHERE key = 'dc_tariff'
                                AND REPLACE(value, ',', '.') GLOB '*[0-9]*'
                                AND REPLACE(value, ',', '.') NOT GLOB '*[^0-9.]*'), 0.73),
                    10.0, 5.0,
                    COALESCE((SELECT value FROM settings
                              WHERE key = 'trip_cost_tariff' AND value IS NOT NULL AND value != ''), 'home')
                WHERE NOT EXISTS (SELECT 1 FROM tariff_periods)
            """.trimIndent())
        }
    }

    internal val MIGRATION_20_21 = object : Migration(20, 21) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE trips ADD COLUMN odometer_start_km REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN odometer_end_km REAL")
        }
    }

    internal val MIGRATION_21_22 = object : Migration(21, 22) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE last_state ADD COLUMN trip_start_exterior_temp INTEGER")
        }
    }

    /** DM-i hybrid (#184): fuel columns on trips, the open trip's start counters, counter snapshots. */
    internal val MIGRATION_22_23 = object : Migration(22, 23) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE trips ADD COLUMN fuel_liters REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN hev_km REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN fuel_total_start REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN fuel_total_end REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN mileage_hev_start REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN mileage_hev_end REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN fuel_cost REAL")
            db.execSQL("ALTER TABLE tariff_periods ADD COLUMN fuel_price_per_liter REAL")
            db.execSQL("ALTER TABLE last_state ADD COLUMN trip_start_fuel_total REAL")
            db.execSQL("ALTER TABLE last_state ADD COLUMN trip_start_mileage_hev REAL")
            db.execSQL("ALTER TABLE last_state ADD COLUMN on_ts INTEGER")
            db.execSQL("ALTER TABLE last_state ADD COLUMN on_fuel_total REAL")
            db.execSQL("ALTER TABLE last_state ADD COLUMN on_mileage_hev REAL")
            db.execSQL("ALTER TABLE last_state ADD COLUMN on_mileage REAL")
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS counter_snapshots (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    ts INTEGER NOT NULL,
                    fuel_total REAL,
                    mileage_hev REAL,
                    mileage_ev REAL,
                    odometer REAL,
                    reason TEXT NOT NULL
                )
            """.trimIndent())
            db.execSQL("CREATE INDEX IF NOT EXISTS index_counter_snapshots_ts ON counter_snapshots(ts)")
        }
    }

    internal val MIGRATION_23_24 = object : Migration(23, 24) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE last_state ADD COLUMN on_total_elec REAL")
            db.execSQL("ALTER TABLE last_state ADD COLUMN on_soc INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN odometer_start_provenance TEXT")
            db.execSQL("ALTER TABLE trips ADD COLUMN odometer_end_provenance TEXT")
            db.execSQL("ALTER TABLE trips ADD COLUMN fuel_distance_matched_amount REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN electric_distance_matched_amount REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN engine_distance_matched_amount REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN engine_covered_km REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN engine_covered_ms INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN usage_drive_id TEXT")
            db.execSQL("ALTER TABLE trips ADD COLUMN usage_leg_id TEXT")
            db.execSQL("ALTER TABLE trips ADD COLUMN fuel_covered_km REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN fuel_covered_ms INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN electric_covered_km REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN electric_covered_ms INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN usage_coverage_flags INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_reset_source TEXT")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_fuel_known_subtotal REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_fuel_covered_km REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_fuel_covered_ms INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_fuel_missing_interval INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_fuel_distance_matched_amount REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_electric_known_subtotal REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_electric_covered_km REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_electric_covered_ms INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_electric_missing_interval INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_electric_distance_matched_amount REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_engine_distance_amount REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_engine_distance_covered_km REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_engine_distance_covered_ms INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_engine_distance_provenance TEXT")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_engine_distance_matched_amount REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_distance_known_subtotal REAL")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_duration_ms INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_distance_missing_interval INTEGER")
            db.execSQL("ALTER TABLE trips ADD COLUMN observed_duration_missing_interval INTEGER")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_trips_usage_drive_id_usage_leg_id ON trips (usage_drive_id, usage_leg_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_trips_end_ts ON trips (end_ts)")
            db.execSQL("CREATE TABLE IF NOT EXISTS `driving_usage_windows` (`id` TEXT NOT NULL, `profile_id` TEXT NOT NULL, `drive_id` TEXT NOT NULL, `source` TEXT NOT NULL, `start_ts` INTEGER NOT NULL, `end_ts` INTEGER NOT NULL, `start_monotonic_ms` INTEGER, `end_monotonic_ms` INTEGER, `observation_run_id` TEXT, `distance_km` REAL NOT NULL, `observed_ms` INTEGER NOT NULL, `low_km` REAL NOT NULL, `medium_km` REAL NOT NULL, `high_km` REAL NOT NULL, `stationary_ms` INTEGER NOT NULL, `moving_ms` INTEGER NOT NULL, `mean_moving_speed_kmh` REAL, `temperature_sum_c_ms` REAL, `temperature_ms` INTEGER NOT NULL, `soc_start` INTEGER, `soc_end` INTEGER, `min_soc` INTEGER, `max_soc` INTEGER, `drive_completed` INTEGER NOT NULL DEFAULT 0, `fuel_liters` REAL, `electric_kwh` REAL, `energy_provenance` TEXT NOT NULL, `quality_flags` INTEGER NOT NULL, `policy_version` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_driving_usage_windows_drive_id` ON `driving_usage_windows` (`drive_id`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_driving_usage_windows_start_ts` ON `driving_usage_windows` (`start_ts`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_driving_usage_windows_end_ts` ON `driving_usage_windows` (`end_ts`)")
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_driving_usage_windows_profile_id_drive_id_source_start_ts_end_ts` ON `driving_usage_windows` (`profile_id`, `drive_id`, `source`, `start_ts`, `end_ts`)")
            db.execSQL("CREATE TABLE IF NOT EXISTS `usage_checkpoints` (`drive_id` TEXT NOT NULL, `leg_id` TEXT NOT NULL, `installation_id` TEXT NOT NULL, `generation` INTEGER NOT NULL, `profile_id` TEXT, `start_ts` INTEGER NOT NULL, `end_ts` INTEGER, `odometer_start_km` REAL, `odometer_end_km` REAL, `odometer_start_provenance` TEXT NOT NULL, `odometer_end_provenance` TEXT NOT NULL, `status` TEXT NOT NULL, `recording_source` TEXT NOT NULL DEFAULT 'unknown', `last_producer_ms` INTEGER, `last_wall_ts` INTEGER, `fuel_first_counter` REAL, `fuel_last_counter` REAL, `fuel_known_subtotal` REAL, `fuel_covered_km` REAL, `fuel_covered_ms` INTEGER, `fuel_missing_interval` INTEGER NOT NULL DEFAULT 0, `fuel_ownership` TEXT NOT NULL, `fuel_owning_trip_id` INTEGER, `electric_first_counter` REAL, `electric_last_counter` REAL, `electric_known_subtotal` REAL, `electric_covered_km` REAL, `electric_covered_ms` INTEGER, `electric_missing_interval` INTEGER NOT NULL DEFAULT 0, `electric_ownership` TEXT NOT NULL, `electric_owning_trip_id` INTEGER, `engine_distance_start` REAL, `engine_distance_end` REAL, `engine_distance_amount` REAL, `engine_distance_covered_km` REAL, `engine_distance_covered_ms` INTEGER, `engine_distance_provenance` TEXT NOT NULL, `latest_soc` INTEGER, `latest_rpm` INTEGER, `latest_fuel_counter` REAL, `low_km` REAL, `medium_km` REAL, `high_km` REAL, `stationary_ms` INTEGER, `moving_ms` INTEGER, `temperature_sum_c_ms` REAL, `temperature_ms` INTEGER, `fresh_rpm_count` INTEGER NOT NULL DEFAULT 0, `fresh_fuel_count` INTEGER NOT NULL DEFAULT 0, `fresh_soc_count` INTEGER NOT NULL DEFAULT 0, `fresh_hev_count` INTEGER NOT NULL DEFAULT 0, `sampling_gap_count` INTEGER NOT NULL DEFAULT 0, `rejection_counts_json` TEXT NOT NULL DEFAULT '{}', `last_rejection_reason` TEXT, `observation_run_id` TEXT, PRIMARY KEY(`drive_id`, `leg_id`))")
            db.execSQL("ALTER TABLE usage_checkpoints ADD COLUMN frame_revision INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE usage_checkpoints ADD COLUMN frame_writer_id TEXT")
            db.execSQL("ALTER TABLE usage_checkpoints ADD COLUMN frame_base_revision INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE usage_checkpoints ADD COLUMN frame_base_writer_id TEXT")
            db.execSQL("ALTER TABLE usage_checkpoints ADD COLUMN distance_known_subtotal REAL")
            db.execSQL("ALTER TABLE usage_checkpoints ADD COLUMN observed_duration_ms INTEGER")
            db.execSQL("ALTER TABLE usage_checkpoints ADD COLUMN distance_missing_interval INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE usage_checkpoints ADD COLUMN duration_missing_interval INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE usage_checkpoints ADD COLUMN fuel_distance_matched_amount REAL")
            db.execSQL("ALTER TABLE usage_checkpoints ADD COLUMN electric_distance_matched_amount REAL")
            db.execSQL("ALTER TABLE usage_checkpoints ADD COLUMN engine_distance_matched_amount REAL")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_usage_checkpoints_drive_id` ON `usage_checkpoints` (`drive_id`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_usage_checkpoints_start_ts` ON `usage_checkpoints` (`start_ts`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_usage_checkpoints_end_ts` ON `usage_checkpoints` (`end_ts`)")
            db.execSQL("CREATE TABLE IF NOT EXISTS `usage_coverage_gaps` (`id` TEXT NOT NULL, `profile_id` TEXT, `drive_id` TEXT NOT NULL, `start_ts` INTEGER NOT NULL, `end_ts` INTEGER NOT NULL, `affected_metrics` INTEGER NOT NULL, `reason` TEXT NOT NULL, `related_trip_id` INTEGER, `leg_id` TEXT, `recording_source` TEXT, `installation_id` TEXT, `odometer_start_km` REAL, `odometer_end_km` REAL, `odometer_start_provenance` TEXT, `odometer_end_provenance` TEXT, PRIMARY KEY(`id`))")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_usage_coverage_gaps_drive_id` ON `usage_coverage_gaps` (`drive_id`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_usage_coverage_gaps_start_ts` ON `usage_coverage_gaps` (`start_ts`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_usage_coverage_gaps_end_ts` ON `usage_coverage_gaps` (`end_ts`)")
        }
    }

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AppDatabase {
        return withMigrations(
            Room.databaseBuilder(
                context,
                AppDatabase::class.java,
                "bydmate.db"
            )
        )
            .build()
    }

    /** Every production migration: the app database and a restored archive of an older schema share them. */
    fun withMigrations(builder: RoomDatabase.Builder<AppDatabase>): RoomDatabase.Builder<AppDatabase> =
        builder.addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21, MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24)

    @Provides
    @Singleton
    fun provideHybridUsageRepository(
        db: AppDatabase,
        bridge: com.bydmate.app.data.repository.UsageLiveBridge,
        diagnosticCapture: DiagnosticLogCapture,
    ): com.bydmate.app.data.repository.HybridUsageRepository =
        com.bydmate.app.data.repository.HybridUsageRepository(db, bridge, diagnosticCapture = diagnosticCapture)

    // Hilt supplies each dependency of the service binding factory.
    @Provides
    @Suppress("LongParameterList")
    fun provideUsageTrackingServiceBindingFactory(
        @ApplicationContext context: Context,
        db: AppDatabase,
        profiles: com.bydmate.app.data.repository.UsageProfileRepository,
        recorder: TripRecorder,
        bridge: com.bydmate.app.data.repository.UsageLiveBridge,
        diagnosticCapture: DiagnosticLogCapture,
        rates: com.bydmate.app.data.repository.RealRangeRatesStore,
    ): com.bydmate.app.service.UsageTrackingServiceBindingFactory =
        com.bydmate.app.service.UsageTrackingServiceBindingFactory(context, db, profiles, recorder, bridge,
            diagnosticCapture = diagnosticCapture, rates = rates)

    @Provides fun provideTripDao(db: AppDatabase): TripDao = db.tripDao()
    @Provides fun provideTripPointDao(db: AppDatabase): TripPointDao = db.tripPointDao()
    @Provides fun provideChargeDao(db: AppDatabase): ChargeDao = db.chargeDao()
    @Provides fun provideChargePointDao(db: AppDatabase): ChargePointDao = db.chargePointDao()
    @Provides fun provideSettingsDao(db: AppDatabase): SettingsDao = db.settingsDao()
    @Provides fun provideIdleDrainDao(db: AppDatabase): IdleDrainDao = db.idleDrainDao()
    @Provides fun provideBatterySnapshotDao(db: AppDatabase): BatterySnapshotDao = db.batterySnapshotDao()
    @Provides fun provideRuleDao(db: AppDatabase): RuleDao = db.ruleDao().also { RuleInserts.bind(it, db) }
    @Provides fun provideRuleLogDao(db: AppDatabase): RuleLogDao = db.ruleLogDao()
    @Provides fun providePlaceDao(db: AppDatabase): PlaceDao = db.placeDao()
    @Provides fun provideOdometerSampleDao(db: AppDatabase): OdometerSampleDao = db.odometerSampleDao()
    @Provides @Singleton
    fun provideLastStateDao(db: AppDatabase): LastStateDao = db.lastStateDao()

    @Provides
    fun provideVehicleWriteLogDao(db: AppDatabase): VehicleWriteLogDao = db.vehicleWriteLogDao()

    @Provides
    fun provideEndSnapshotSource(impl: com.bydmate.app.ui.settings.RecordingEndSnapshot): com.bydmate.app.diagnostics.EndSnapshotSource = impl

    @Provides
    fun provideTripTombstoneDao(db: AppDatabase): TripTombstoneDao = db.tripTombstoneDao()

    @Provides
    fun provideTariffPeriodDao(db: AppDatabase): TariffPeriodDao = db.tariffPeriodDao()

    @Provides
    fun provideCounterSnapshotDao(db: AppDatabase): com.bydmate.app.data.local.dao.CounterSnapshotDao =
        db.counterSnapshotDao()

    @Provides
    @Singleton
    fun provideOdometerConsumptionBuffer(
        dao: OdometerSampleDao,
        tripRepository: com.bydmate.app.data.repository.TripRepository,
    ): OdometerConsumptionBuffer = OdometerConsumptionBuffer(
        dao = dao,
        fallbackEmaProvider = { tripRepository.getEmaConsumption() },
    )

    @Provides
    @Singleton
    fun provideSocInterpolatorPrefs(@ApplicationContext ctx: Context): SocInterpolatorPrefs =
        SocInterpolatorPrefsImpl(ctx)

    @Provides
    @Singleton
    fun provideSocInterpolator(
        prefs: SocInterpolatorPrefs,
    ): SocInterpolator = SocInterpolator(persistence = prefs)

    @Provides
    @Singleton
    fun provideManualRangeCalculator(): ManualRangeCalculator = ManualRangeCalculator()

    @Provides
    @Singleton
    fun provideRangeCalculator(
        rangeAvgSource: RangeAvgSource,
        settingsRepository: SettingsRepository,
        socInterpolator: SocInterpolator,
        manualRangeCalculator: ManualRangeCalculator,
    ): RangeCalculator = RangeCalculator(
        buffer = rangeAvgSource,
        capacityProvider = { settingsRepository.getBatteryCapacity() },
        socInterpolator = socInterpolator,
        manualCalculator = manualRangeCalculator,
        methodProvider = { settingsRepository.getRangeCalcMethod() },
        manualTableProvider = { settingsRepository.getManualRangeTable() },
    )

    @Provides
    @Singleton
    fun provideLocalePreferences(@ApplicationContext context: Context): LocalePreferences =
        LocalePreferences(context)

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    @Provides
    @Singleton
    fun provideAdbOnDeviceClient(
        @ApplicationContext context: Context,
        keyStore: com.bydmate.app.data.autoservice.AdbKeyStore
    ): com.bydmate.app.data.autoservice.AdbOnDeviceClient =
        com.bydmate.app.data.autoservice.AdbOnDeviceClientImpl(context, keyStore)

    @Provides
    @Singleton
    fun provideAutoserviceClient(
        adb: com.bydmate.app.data.autoservice.AdbOnDeviceClient
    ): com.bydmate.app.data.autoservice.AutoserviceClient =
        com.bydmate.app.data.autoservice.AutoserviceClientImpl(adb)

    @Provides
    @Singleton
    fun provideSharedAdaptiveLoop(
        parsReader: ParsReader,
        lastStateDao: LastStateDao,
        energyDataReader: EnergyDataReader,
    ): SharedAdaptiveLoop = SharedAdaptiveLoop(
        parsReader = parsReader,
        lastStateDao = lastStateDao,
        energyDataReader = energyDataReader,
        cadence = CadenceConfig.default(),
    )

    @Provides
    @Singleton
    fun provideTripTracker(
        tripPointDao: TripPointDao,
    ): com.bydmate.app.domain.tracker.TripTracker =
        com.bydmate.app.domain.tracker.TripTracker(tripPointDao = tripPointDao)

    @Provides
    @Singleton
    fun provideEnergyDataDeadDetector(
        @ApplicationContext ctx: Context,
        energyDataReader: EnergyDataReader,
    ): com.bydmate.app.data.local.EnergyDataDeadDetector =
        com.bydmate.app.data.local.EnergyDataDeadDetector(
            reader = energyDataReader,
            store = com.bydmate.app.data.local.EnergyDataLivenessStorePrefs(
                ctx.getSharedPreferences("energydata_liveness", Context.MODE_PRIVATE)
            ),
        )

    @Provides
    @Singleton
    @Suppress("LongParameterList") // one parameter per injected dependency
    fun provideTripRecorder(
        @ApplicationContext context: Context,
        db: AppDatabase,
        tripDao: TripDao,
        lastStateDao: LastStateDao,
        energyDataReader: EnergyDataReader,
        deadDetector: com.bydmate.app.data.local.EnergyDataDeadDetector,
        settingsRepository: SettingsRepository,
        vehicleKindMonitor: com.bydmate.app.data.nativestack.VehicleKindMonitor,
    ): TripRecorder = TripRecorder(
        tripDao = tripDao,
        lastStateDao = lastStateDao,
        energyDataReader = energyDataReader,
        deadDetector = deadDetector,
        batteryCapacityKwh = { settingsRepository.getBatteryCapacity() },
        kind = { vehicleKindMonitor.kind.value },
        writeHybridTrip = { trip -> com.bydmate.app.data.usage.UsageTripWriter(db) { com.bydmate.app.data.repository.AdaptiveUsageRepository.installationId(context) }.insert(trip) },
    )

    @Provides
    @Singleton
    fun provideHelperClient(): com.bydmate.app.data.vehicle.HelperClient =
        com.bydmate.app.data.vehicle.HelperClientImpl()

    @Provides
    @Singleton
    fun provideWriteAllowlist(@ApplicationContext context: Context): com.bydmate.app.data.vehicle.WriteAllowlist =
        com.bydmate.app.data.vehicle.WriteAllowlist.loadProduction {
            context.assets.open("competitor-actions.json").bufferedReader().use { it.readText() }
        }

    @Provides
    @Singleton
    fun provideSeatChannelStore(@ApplicationContext ctx: Context): com.bydmate.app.data.vehicle.SeatChannelStore =
        com.bydmate.app.data.vehicle.SeatChannelStorePrefs(ctx.getSharedPreferences("seat_channel", Context.MODE_PRIVATE))

    @Provides
    @Singleton
    fun provideSeatCommandJournal(@ApplicationContext ctx: Context): com.bydmate.app.data.vehicle.SeatCommandJournal =
        com.bydmate.app.data.vehicle.SeatCommandJournal(
            ctx.getSharedPreferences(
                com.bydmate.app.data.vehicle.SeatCommandJournal.PREFS_NAME, Context.MODE_PRIVATE)
        )

    /** The one journal instance the projection object and the camera both write into (#135). */
    @Provides
    @Singleton
    fun provideClusterJournal(@ApplicationContext ctx: Context): com.bydmate.app.cluster.ClusterJournal =
        com.bydmate.app.cluster.ClusterJournal.shared(ctx)

    @Provides
    @Singleton
    fun provideWindowChannelStore(@ApplicationContext ctx: Context): com.bydmate.app.data.vehicle.WindowChannelStore =
        com.bydmate.app.data.vehicle.WindowChannelStorePrefs(ctx.getSharedPreferences("window_channel", Context.MODE_PRIVATE))

    @Provides
    @Singleton
    fun provideVehicleApi(
        parsReader: com.bydmate.app.data.nativestack.ParsReader,
        autoservice: com.bydmate.app.data.autoservice.AutoserviceClient,
        helper: com.bydmate.app.data.vehicle.HelperClient,
        allowlist: com.bydmate.app.data.vehicle.WriteAllowlist,
        writeLogDao: VehicleWriteLogDao,
        seatChannelStore: com.bydmate.app.data.vehicle.SeatChannelStore,
        windowChannelStore: com.bydmate.app.data.vehicle.WindowChannelStore,
        seatCommandJournal: com.bydmate.app.data.vehicle.SeatCommandJournal,
    ): com.bydmate.app.data.vehicle.VehicleApi =
        com.bydmate.app.data.vehicle.VehicleApiImpl(
            parsReader, autoservice, helper, allowlist, writeLogDao, seatChannelStore, windowChannelStore,
            seatCommandJournal,
        )

    @Provides
    @Singleton
    fun provideBackupManager(
        @ApplicationContext ctx: Context,
        db: AppDatabase,
        strings: com.bydmate.app.util.AppStrings,
        usageLiveBridge: com.bydmate.app.data.repository.UsageLiveBridge,
        diagnosticCapture: DiagnosticLogCapture,
    ): BackupManager = BackupManager(
        context = ctx,
        appDatabase = db,
        strings = strings,
        preferences = BackupManager.PreferenceSelection(BackupManager.PREFS_FILES, BackupManager.EXCLUDED_PREFS_KEYS),
        usageLiveBridge = usageLiveBridge,
        diagnosticCapture = diagnosticCapture,
    )

    @Provides
    @Singleton
    @Suppress("LongParameterList")
    fun providePostRestoreCheck(
        @ApplicationContext ctx: Context,
        settingsRepository: SettingsRepository,
        helperBootstrap: com.bydmate.app.data.vehicle.HelperBootstrap,
        helperClient: com.bydmate.app.data.vehicle.HelperClient,
        polishModelManager: com.bydmate.app.voice.PolishModelManager,
        ttsModelManager: com.bydmate.app.voice.TtsModelManager,
    ): com.bydmate.app.data.backup.PostRestoreCheck = com.bydmate.app.data.backup.PostRestoreCheck(
        state = ctx.getSharedPreferences(com.bydmate.app.data.backup.PostRestoreCheck.PREFS_NAME, Context.MODE_PRIVATE),
        probes = com.bydmate.app.data.backup.AndroidPostRestoreProbes(
            ctx, settingsRepository, helperBootstrap, helperClient, polishModelManager, ttsModelManager,
        ),
    )

    @Provides
    @Singleton
    fun provideHelperBootstrap(
        adb: com.bydmate.app.data.autoservice.AdbOnDeviceClient,
        helper: com.bydmate.app.data.vehicle.HelperClient,
        @dagger.hilt.android.qualifiers.ApplicationContext context: android.content.Context,
    ): com.bydmate.app.data.vehicle.HelperBootstrap =
        com.bydmate.app.data.vehicle.HelperBootstrap(adb, helper, context)

    @Provides
    @Singleton
    fun provideAdbRestorePreferences(
        @ApplicationContext ctx: Context,
    ): com.bydmate.app.data.autoservice.AdbRestorePreferences =
        com.bydmate.app.data.autoservice.AdbRestorePreferencesImpl(ctx)

    /** Long-lived scope for ADB-restore retries — they must outlive the screen that started them. */
    @Provides
    @Singleton
    @com.bydmate.app.data.autoservice.AdbRestoreScope
    fun provideAdbRestoreScope(): kotlinx.coroutines.CoroutineScope =
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    @Provides
    @Singleton
    fun provideAdbRestoreSystem(
        impl: com.bydmate.app.data.autoservice.AndroidAdbRestoreSystem,
    ): com.bydmate.app.data.autoservice.AdbRestoreSystem = impl

    @Provides
    @Singleton
    fun provideCloudOverWifiPreferences(
        @ApplicationContext ctx: Context,
    ): com.bydmate.app.data.autoservice.CloudOverWifiPreferences =
        com.bydmate.app.data.autoservice.CloudOverWifiPreferencesImpl(ctx)

    @Provides
    @Singleton
    fun provideCloudOverWifiSystem(
        impl: com.bydmate.app.data.autoservice.AndroidCloudOverWifiSystem,
    ): com.bydmate.app.data.autoservice.CloudOverWifiSystem = impl

    @Provides
    @Singleton
    fun provideSplitPreferences(
        @ApplicationContext ctx: Context,
    ): com.bydmate.app.split.SplitPreferences =
        com.bydmate.app.split.SplitPreferencesImpl(ctx)

    @Provides
    @Singleton
    fun provideSplitJournal(
        @ApplicationContext ctx: Context,
    ): com.bydmate.app.split.SplitJournal =
        com.bydmate.app.split.SplitJournalImpl(com.bydmate.app.split.PrefsSplitJournalStore(ctx))

    @Provides
    @Singleton
    fun provideSplitBackdrop(
        controller: com.bydmate.app.split.SplitOverlayController,
    ): com.bydmate.app.split.SplitBackdrop = controller

    @Provides
    @Singleton
    fun provideSplitSessionManager(
        helper: com.bydmate.app.data.vehicle.HelperClient,
        prefs: com.bydmate.app.split.SplitPreferences,
        backdrop: com.bydmate.app.split.SplitBackdrop,
        @javax.inject.Named("io") dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        @ApplicationContext ctx: Context,
        bootstrap: com.bydmate.app.data.vehicle.HelperBootstrap,
        journal: com.bydmate.app.split.SplitJournal,
    ): com.bydmate.app.split.SplitSessionManager = com.bydmate.app.split.SplitSessionManager(
        helper = helper,
        prefs = prefs,
        backdrop = backdrop,
        scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + dispatcher
        ),
        onFreeformLive = { com.bydmate.app.cluster.ClusterProjectionManager.clearSplitRebootHint(ctx) },
        nowMs = android.os.SystemClock::elapsedRealtime,
        mediaSource = com.bydmate.app.split.ProductionMediaSessionSource(ctx),
        applyCalibratedBounds = { taskId, displayId ->
            com.bydmate.app.cluster.ClusterProjectionManager.applyCalibratedBoundsToTask(taskId, displayId, ctx, helper)
        },
        // W6-F1 FIX-B: end our own cluster projection of a pane app before the split places it,
        // so the projection is not left reporting FULLSCREEN with an orphaned overlay/VD.
        // Lock order SSM.mutex → CPM.mutex, same as applyCalibratedBounds.
        endClusterProjection = { pkg ->
            com.bydmate.app.cluster.ClusterProjectionManager.endProjectionForPkg(pkg, ctx, helper, bootstrap)
        },
        journal = journal,
        // Alternative to our freeform split for firmwares that gate the freeform flag (#139).
        // Only reached while the native-mode switch is on; off for the whole fleet by default.
        nativeLauncher = com.bydmate.app.split.NativeSplitLauncher(ctx, journal),
        // The firmware's own 3:7 split (OTA V1.6). isApplicable() is false on every other
        // firmware, so this is inert for the rest of the fleet.
        split37 = com.bydmate.app.split.Split37Engine(
            helper = helper,
            journal = journal,
            nowMs = android.os.SystemClock::elapsedRealtime,
            // Only an app the user could have started from a launcher is adopted into a pane. The
            // engine asks on every tick for as long as a foreign package sits on top of the panes,
            // so the PackageManager answer is remembered per package.
            isLauncherApp = java.util.concurrent.ConcurrentHashMap<String, Boolean>().let { cache ->
                { pkg: String ->
                    cache.getOrPut(pkg) { ctx.packageManager.getLaunchIntentForPackage(pkg) != null }
                }
            },
            ownPackage = ctx.packageName,
        ),
        // #139: BOOT_COUNT only moves on a real boot, so it is what proves the reboot the hint
        // asked for has happened and freeform is still unavailable. -1 keeps the verdict inert.
        verdict = com.bydmate.app.split.SplitFreeformVerdict(
            ctx.getSharedPreferences(
                com.bydmate.app.cluster.ClusterProjectionManager.PREFS_NAME, Context.MODE_PRIVATE,
            ),
            bootCount = {
                runCatching {
                    android.provider.Settings.Global.getInt(
                        ctx.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1,
                    )
                }.getOrDefault(-1)
            },
        ),
    ).also { mgr ->
        // Wire departure-grace callback so ClusterProjectionManager can notify SplitSessionManager
        // before a direct-projection cluster send (Q1 / F-1). onBeforeClusterSend lives on the
        // process-level object (static); @Singleton ensures a single registration (no stale-ref risk).
        // Lock order: CPM.mutex → [beginClusterSend lock-free] — no SSM.mutex acquired here.
        com.bydmate.app.cluster.ClusterProjectionManager.onBeforeClusterSend = { pkg ->
            mgr.beginClusterSend(pkg)
        }
        // F-1/D-3: release the departure grace when the whole projection pipeline terminates without
        // placing the task on the cluster (terminal VD failures: surface timeout, createVd fail,
        // launchAndForce=false, exception). UNAVAILABLE/FAILED from tryDirectProjection do NOT
        // call this — grace must survive the VD-fallback which can run for up to ~22s total.
        com.bydmate.app.cluster.ClusterProjectionManager.onClusterSendFailed = { pkg ->
            mgr.endClusterSend(pkg)
        }
    }

}
