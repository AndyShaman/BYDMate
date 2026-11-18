package com.bydmate.app.data.local.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import kotlinx.coroutines.CancellationException
import com.bydmate.app.data.local.dao.BatterySnapshotDao
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.ChargePointDao
import com.bydmate.app.data.local.dao.CounterSnapshotDao
import com.bydmate.app.data.local.dao.IdleDrainDao
import com.bydmate.app.data.local.dao.OdometerSampleDao
import com.bydmate.app.data.local.dao.PlaceDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.dao.SettingsDao
import com.bydmate.app.data.local.dao.TariffPeriodDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.dao.TripTombstoneDao
import com.bydmate.app.data.local.dao.VehicleWriteLogDao
import com.bydmate.app.data.local.entity.BatterySnapshotEntity
import com.bydmate.app.data.local.entity.LastStateEntity
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.local.entity.ChargePointEntity
import com.bydmate.app.data.local.entity.CounterSnapshotEntity
import com.bydmate.app.data.local.entity.IdleDrainEntity
import com.bydmate.app.data.local.entity.OdometerSampleEntity
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.RuleLogEntity
import com.bydmate.app.data.local.entity.SettingEntity
import com.bydmate.app.data.local.entity.TariffPeriodEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripPointEntity
import com.bydmate.app.data.local.entity.TripTombstoneEntity
import com.bydmate.app.data.local.entity.VehicleWriteLogEntity

import com.bydmate.app.data.local.entity.*
import com.bydmate.app.data.local.dao.*

@Database(
    entities = [
        TripEntity::class,
        TripPointEntity::class,
        ChargeEntity::class,
        ChargePointEntity::class,
        SettingEntity::class,
        IdleDrainEntity::class,
        BatterySnapshotEntity::class,
        RuleEntity::class,
        RuleLogEntity::class,
        PlaceEntity::class,
        OdometerSampleEntity::class,
        LastStateEntity::class,
        VehicleWriteLogEntity::class,
        TripTombstoneEntity::class,
        TariffPeriodEntity::class,
        CounterSnapshotEntity::class,
        DrivingUsageWindowEntity::class, UsageCheckpointEntity::class, UsageCoverageGapEntity::class
    ],
    version = 24,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {

    companion object {
        /** Current Room schema version. Must match the import com.bydmate.app.data.local.entity.*
import com.bydmate.app.data.local.dao.*

@Database(version = ...) annotation above. */
        const val SCHEMA_VERSION = 24
    }

    private val openLock = Any()
    private var retiredForRestore = false
    private val guardedOpenHelper: SupportSQLiteOpenHelper by lazy {
        val delegate = super.openHelper
        object : SupportSQLiteOpenHelper by delegate {
            override val writableDatabase
                get() = synchronized(openLock) {
                    checkRestoreState()
                    delegate.writableDatabase
                }

            override val readableDatabase
                get() = synchronized(openLock) {
                    checkRestoreState()
                    delegate.readableDatabase
                }
        }
    }

    override val openHelper: SupportSQLiteOpenHelper get() = guardedOpenHelper

    // Closing the framework helper alone permits old references to reopen the new file.
    internal fun closeForRestore() {
        synchronized(openLock) { retiredForRestore = true }
        try {
            close()
        } catch (failure: Exception) {
            reopenAfterFailedRestore()
            throw failure
        }
    }

    internal fun reopenAfterFailedRestore() {
        synchronized(openLock) { retiredForRestore = false }
    }

    private fun checkRestoreState() {
        if (retiredForRestore) throw CancellationException("Database closed for configuration restore")
    }

    abstract fun drivingUsageWindowDao(): DrivingUsageWindowDao
    abstract fun usageCheckpointDao(): UsageCheckpointDao
    abstract fun usageCoverageGapDao(): UsageCoverageGapDao
    abstract fun tripDao(): TripDao
    abstract fun tripPointDao(): TripPointDao
    abstract fun chargeDao(): ChargeDao
    abstract fun chargePointDao(): ChargePointDao
    abstract fun settingsDao(): SettingsDao
    abstract fun idleDrainDao(): IdleDrainDao
    abstract fun batterySnapshotDao(): BatterySnapshotDao
    abstract fun ruleDao(): RuleDao
    abstract fun ruleLogDao(): RuleLogDao
    abstract fun placeDao(): PlaceDao
    abstract fun odometerSampleDao(): OdometerSampleDao
    abstract fun lastStateDao(): LastStateDao
    abstract fun vehicleWriteLogDao(): VehicleWriteLogDao
    abstract fun tripTombstoneDao(): TripTombstoneDao
    abstract fun tariffPeriodDao(): TariffPeriodDao
    abstract fun counterSnapshotDao(): CounterSnapshotDao
}
