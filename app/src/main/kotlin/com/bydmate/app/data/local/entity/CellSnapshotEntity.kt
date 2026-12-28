package com.bydmate.app.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One stored reading of every cell of the pack: the automatic REST / WARM captures and the
 * driver's MANUAL one from the cells window. Voltages and temperatures are packed by
 * CellBlobCodec; the summary columns let the history be read without decoding them. [honest]
 * says the car stood parked, off the charger, in the 20..80 % SOC band with little current.
 *
 * A plain class, not a data class: the blobs are arrays, which a generated equals would compare
 * by identity.
 */
@Suppress("LongParameterList") // one constructor parameter per table column
@Entity(
    tableName = "cell_snapshots",
    indices = [
        Index(value = ["timestamp"]),
        Index(value = ["day_key", "timestamp"]),
        Index(value = ["honest", "timestamp"]),
    ]
)
class CellSnapshotEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    @ColumnInfo(name = "day_key") val dayKey: String,
    val slot: String,
    val soc: Int? = null,
    @ColumnInfo(name = "bat_temp_avg") val batTempAvg: Int? = null,
    @ColumnInfo(name = "bat_temp_min") val batTempMin: Int? = null,
    @ColumnInfo(name = "bat_temp_max") val batTempMax: Int? = null,
    @ColumnInfo(name = "current_a") val currentA: Double? = null,
    @ColumnInfo(name = "hv_voltage_v") val hvVoltageV: Double? = null,
    @ColumnInfo(name = "cell_count") val cellCount: Int,
    @ColumnInfo(name = "cells_mv_blob") val cellsMvBlob: ByteArray,
    @ColumnInfo(name = "temps_c_blob") val tempsCBlob: ByteArray,
    @ColumnInfo(name = "min_mv") val minMv: Int,
    @ColumnInfo(name = "max_mv") val maxMv: Int,
    @ColumnInfo(name = "median_mv") val medianMv: Int,
    @ColumnInfo(name = "delta_mv") val deltaMv: Int,
    @ColumnInfo(name = "min_cell_idx") val minCellIdx: Int,
    @ColumnInfo(name = "max_cell_idx") val maxCellIdx: Int,
    val honest: Boolean,
)
