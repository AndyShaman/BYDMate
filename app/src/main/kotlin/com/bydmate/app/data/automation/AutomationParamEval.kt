package com.bydmate.app.data.automation

import com.bydmate.app.data.remote.DiParsData
import kotlin.math.abs

/**
 * Single source of truth for reading and comparing vehicle parameters in automation rules.
 * Shared by [AutomationEngine] and the live condition badges in the automation editor (#551).
 */
internal object AutomationParamEval {

    // ADAS ACC/ICC/NOA active mode codes (#383): 3..7 (5 = throttle override).
    private const val CRUISE_ACTIVE_MIN = 3
    private const val CRUISE_ACTIVE_MAX = 7
    private const val EQUALITY_EPSILON = 0.01

    fun compare(actual: Double, op: String, expected: Double): Boolean = when (op) {
        ">" -> actual > expected
        "<" -> actual < expected
        ">=" -> actual >= expected
        "<=" -> actual <= expected
        "==" -> abs(actual - expected) < EQUALITY_EPSILON
        "!=" -> abs(actual - expected) >= EQUALITY_EPSILON
        else -> false
    }

    @Suppress("CyclomaticComplexMethod") // one branch per supported vehicle parameter
    fun read(
        data: DiParsData,
        param: String,
        rangeKm: Double? = null,
        driveModeValue: ((Int?, Int?) -> Int?)? = null,
    ): Double? = when (param) {
        "Speed" -> data.speed?.toDouble()
        "SOC" -> data.soc?.toDouble()
        "ExtTemp" -> data.exteriorTemp?.toDouble()
        "InsideTemp" -> data.insideTemp?.toDouble()
        "ChargingStatus" -> data.chargingStatus?.toDouble()
        "Gear" -> data.gear?.toDouble()
        "ACStatus" -> data.acStatus?.toDouble()
        "ACTemp" -> data.acTemp?.toDouble()
        "FanLevel" -> data.fanLevel?.toDouble()
        "ACCirc" -> data.acCirc?.toDouble()
        "DoorFL" -> data.doorFL?.toDouble()
        "DoorFR" -> data.doorFR?.toDouble()
        "DoorRL" -> data.doorRL?.toDouble()
        "DoorRR" -> data.doorRR?.toDouble()
        "WindowFL" -> data.windowFL?.toDouble()
        "WindowFR" -> data.windowFR?.toDouble()
        "WindowRL" -> data.windowRL?.toDouble()
        "WindowRR" -> data.windowRR?.toDouble()
        "Sunroof" -> data.sunroof?.toDouble()
        "Trunk" -> data.trunk?.toDouble()
        "Hood" -> data.hood?.toDouble()
        "SeatbeltFL" -> data.seatbeltFL?.toDouble()
        "SeatbeltFR" -> data.seatbeltFR?.toDouble()
        "SeatbeltRL" -> data.seatbeltRL?.toDouble()
        "SeatbeltRM" -> data.seatbeltRM?.toDouble()
        "SeatbeltRR" -> data.seatbeltRR?.toDouble()
        "OccupancyFL" -> data.occupancyFL?.toDouble()
        "OccupancyFR" -> data.occupancyFR?.toDouble()
        "OccupancyRL" -> data.occupancyRL?.toDouble()
        "OccupancyRM" -> data.occupancyRM?.toDouble()
        "OccupancyRR" -> data.occupancyRR?.toDouble()
        "LightLevel" -> data.lightLevel?.toDouble()
        "KeyBattery" -> data.keyBatteryStatus?.toDouble()
        "LockFL" -> data.lockFL?.toDouble()
        "TirePressFL" -> data.tirePressFL?.toDouble()
        "TirePressFR" -> data.tirePressFR?.toDouble()
        "TirePressRL" -> data.tirePressRL?.toDouble()
        "TirePressRR" -> data.tirePressRR?.toDouble()
        "DriveMode" -> (driveModeValue?.invoke(data.driveMode, data.driveModeTarget) ?: data.driveMode)?.toDouble()
        "WorkMode" -> data.workMode?.toDouble()
        "AutoPark" -> data.autoPark?.toDouble()
        "Rain" -> data.rain?.toDouble()
        "LightLow" -> data.lightLow?.toDouble()
        "DRL" -> data.drl?.toDouble()
        "TurnSignal" -> data.turnSignal?.toDouble()
        "cruise_active" -> data.cruiseMode?.let { if (it in CRUISE_ACTIVE_MIN..CRUISE_ACTIVE_MAX) 1.0 else 0.0 }
        "MaxBatTemp" -> data.maxBatTemp?.toDouble()
        "AvgBatTemp" -> data.avgBatTemp?.toDouble()
        "MinBatTemp" -> data.minBatTemp?.toDouble()
        "Power" -> data.power
        "Mileage" -> data.mileage
        "Voltage12V" -> data.voltage12v
        "MinCellVoltage" -> data.minCellVoltage
        "MaxCellVoltage" -> data.maxCellVoltage
        "RangeKm" -> rangeKm
        else -> null
    }
}
