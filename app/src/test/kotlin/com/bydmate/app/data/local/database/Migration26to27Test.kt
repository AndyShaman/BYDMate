package com.bydmate.app.data.local.database

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.bydmate.app.di.AppModule
import com.bydmate.app.domain.battery.CellBlobCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class Migration26to27Test {

    private val dbName = "migration-test-26-27.db"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun `26 to 27 preserves battery_snapshots rows with null 12v and ext_temp and accepts daily row`() {
        helper.createDatabase(dbName, 26).use { old ->
            old.execSQL(
                "INSERT INTO battery_snapshots " +
                    "(id, timestamp, odometer_km, soc_start, soc_end, kwh_charged, soh_percent, cell_delta_v, bat_temp_avg) " +
                    "VALUES (1, 1000, 12000.0, 20, 80, 40.0, 99.0, 0.015, 20.0)",
            )
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 27, true, AppModule.MIGRATION_26_27)

        migrated.query(
            "SELECT id, timestamp, odometer_km, soc_start, soc_end, kwh_charged, soh_percent, " +
                "cell_delta_v, bat_temp_avg, voltage_12v, ext_temp " +
                "FROM battery_snapshots WHERE id = 1",
        ).use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertEquals(1L, c.getLong(0))
            assertEquals(1000L, c.getLong(1))
            assertEquals(12000.0, c.getDouble(2), 1e-9)
            assertEquals(20, c.getInt(3))
            assertEquals(80, c.getInt(4))
            assertEquals(40.0, c.getDouble(5), 1e-9)
            assertEquals(99.0, c.getDouble(6), 1e-9)
            assertEquals(0.015, c.getDouble(7), 1e-9)
            assertEquals(20.0, c.getDouble(8), 1e-9)
            assertTrue(c.isNull(9))
            assertTrue(c.isNull(10))
        }

        migrated.execSQL(
            "INSERT INTO battery_snapshots " +
                "(timestamp, soc_start, soc_end, kwh_charged, soh_percent, charge_id, voltage_12v, ext_temp) " +
                "VALUES (2000, 60, 60, 0.0, 95.0, NULL, 12.3, -5)",
        )
        migrated.query(
            "SELECT charge_id, kwh_charged, voltage_12v, ext_temp, soh_percent " +
                "FROM battery_snapshots WHERE timestamp = 2000",
        ).use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertTrue(c.isNull(0))
            assertEquals(0.0, c.getDouble(1), 1e-9)
            assertEquals(12.3, c.getDouble(2), 1e-9)
            assertEquals(-5, c.getInt(3))
            assertEquals(95.0, c.getDouble(4), 1e-9)
        }
        migrated.close()
    }

    @Test
    fun `26 to 27 creates cell_snapshots table accepting CellBlobCodec blobs`() {
        helper.createDatabase(dbName, 26).close()

        val migrated = helper.runMigrationsAndValidate(dbName, 27, true, AppModule.MIGRATION_26_27)

        migrated.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'cell_snapshots'").use { c ->
            assertEquals("cell_snapshots table must exist", 1, c.count)
        }

        val cells = intArrayOf(3301, 3305, 3298, 3310)
        val temps = intArrayOf(-5, 18, 19)
        val values = ContentValues().apply {
            put("cells_mv_blob", CellBlobCodec.encodeCellsMv(cells))
            put("temps_c_blob", CellBlobCodec.encodeTempsC(temps))
        }

        val columns = populateRequiredCellSnapshotColumns(migrated, values)
        assertTrue("cells_mv_blob column missing", "cells_mv_blob" in columns)
        assertTrue("temps_c_blob column missing", "temps_c_blob" in columns)

        val rowId = migrated.insert("cell_snapshots", SQLiteDatabase.CONFLICT_ABORT, values)
        assertTrue("insert into cell_snapshots failed", rowId > 0L)

        migrated.query("SELECT cells_mv_blob, temps_c_blob FROM cell_snapshots").use { c ->
            assertEquals(1, c.count)
            c.moveToFirst()
            assertArrayEquals(cells, CellBlobCodec.decodeCellsMv(c.getBlob(0)))
            assertArrayEquals(temps, CellBlobCodec.decodeTempsC(c.getBlob(1)))
        }
        migrated.close()
    }

    private fun populateRequiredCellSnapshotColumns(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        values: ContentValues,
    ): Set<String> {
        val columns = mutableSetOf<String>()
        db.query("PRAGMA table_info(cell_snapshots)").use { c ->
            val nameIdx = c.getColumnIndexOrThrow("name")
            val typeIdx = c.getColumnIndexOrThrow("type")
            val notNullIdx = c.getColumnIndexOrThrow("notnull")
            val dfltIdx = c.getColumnIndexOrThrow("dflt_value")
            val pkIdx = c.getColumnIndexOrThrow("pk")
            while (c.moveToNext()) {
                val col = c.getString(nameIdx)
                columns += col
                val required = c.getInt(notNullIdx) == 1 && c.getInt(pkIdx) == 0 && c.isNull(dfltIdx)
                if (required && col != "cells_mv_blob" && col != "temps_c_blob") {
                    putDefaultForType(values, col, c.getString(typeIdx))
                }
            }
        }
        return columns
    }

    private fun putDefaultForType(values: ContentValues, col: String, rawType: String) {
        when (rawType.uppercase()) {
            "INTEGER" -> values.put(col, 1L)
            "REAL" -> values.put(col, 0.0)
            "BLOB" -> values.put(col, ByteArray(0))
            else -> values.put(col, "REST")
        }
    }
}
