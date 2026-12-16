package com.bydmate.app.data.nativestack

data class FidEntry(
    val field: String,      // matches DiParsData property name
    val device: Int,
    val fid: Int,
    val transact: Int,      // 5 = getInt, 7 = getFloat
    val decoder: Decoder,
    val scale: Double = 1.0, // used only when decoder == INT_SCALED
    /**
     * Scale to use INSTEAD of [scale] when the resolver moved this field to a catalog
     * address (outcome CATALOG). Null = the same scale applies either way.
     */
    val catalogScale: Double? = null,
    /**
     * Name of this address in the firmware's own fid catalog
     * (`Prefix.FIELD` as printed by the daemon's fid dump, e.g.
     * `Statistic.STATISTIC_ELEC_PERCENTAGE`). Derived by reverse lookup of [fid]
     * in the Leopard 3 catalog — see scripts/native-stack/fid-symbols.py.
     * The BYD SDK computes fid values per platform, so on another head unit the
     * same symbol carries a different number; [FidResolver] uses it to find that
     * number. Null = the constant has no catalog symbol on Leopard 3 and can only
     * ever be used as-is.
     */
    val symbol: String? = null,
    /**
     * Fallback catalog symbol used when the primary [symbol] source fails, answers a sentinel,
     * or reads outside its decoder envelope.
     *
     * Some modules answer the same logical signal on more than one device: on the Di150VCP the
     * Tyre module (dev 1016) intermittently corrupts the high byte (257 → 1025/1537/2305), while
     * the Instrument module (dev 1007) carries per-wheel kPa values (#513). On PSI/bar clusters
     * Instrument reports display units instead of kPa (#539), so [FidResolver] always probes
     * [symbol] first and falls back to [preferredSymbol] only when the primary source fails.
     * Null = no fallback symbol.
     */
    val preferredSymbol: String? = null,
)

/**
 * Static map: each DiParsData property → autoservice address + decoder.
 * Addresses came from scripts/native-stack/fid-candidates.yaml status=validated
 * entries (validation suite); the `symbol` column is filled by reverse lookup in
 * the Leopard 3 catalog with scripts/native-stack/fid-symbols.py. Edited by hand —
 * there is no code generator for this file.
 *
 * [entries] is the polling set read on every tick (order and size are part of the
 * daemon batch contract, cap 128). [extra] holds READ addresses used outside the
 * poll loop; both share [FidEntry] so one resolver covers every read the app does.
 */
object FidMap {
    val entries: List<FidEntry> = listOf(
        // Core energy + drive
        FidEntry("soc",                  1014, 1246777400,   7, Decoder.FLOAT_PERCENT, symbol = "Statistic.STATISTIC_ELEC_PERCENTAGE"),
        FidEntry("speed",                1013, -1807745016,  7, Decoder.FLOAT_KW, symbol = "Speed.SPEED_AUTO_SPEED"),
        // Our own fid reports tenths of a km; the catalog address reports whole km on the
        // firmwares that move it (Song Plus: raw 86357 = 86357 km).
        FidEntry("mileage",              1014, 1246765072,   5, Decoder.INT_SCALED,  scale = 0.1, catalogScale = 1.0, symbol = "Statistic.STATISTIC_TOTAL_MILEAGE"),
        FidEntry("power",                1012, 339738656,    5, Decoder.INT_RAW, symbol = "Engine.ENGINE_POWER"),
        FidEntry("totalElecConsumption", 1014, 1032871984,   7, Decoder.FLOAT_KWH, symbol = "Statistic.STATISTIC_TOTAL_ELEC_CONSUMPTION"),
        // Energy left in the pack as the BMS itself reports it (72.0 kWh at 100% SOC / 95% SoH
        // on Leopard 3, 2026-09-20). Float-only fid: transact 5 answers -10013.
        FidEntry("batteryRemainKwh",     1005, 882901008,    7, Decoder.FLOAT_KWH, symbol = "Power.POWER_BATTERY_REMAIN_ELECTRICITY"),
        FidEntry("voltage12v",           1001, 1128267816,   7, Decoder.FLOAT_VOLT, symbol = "Ota.OTA_BATTERY_POWER_VOLTAGE"),
        // Battery
        FidEntry("maxCellVoltage",       1014, 1147142192,   5, Decoder.INT_SCALED,  scale = 0.001, symbol = "Statistic.STATISTIC_HIGHEST_BATTERY_VOLTAGE"),
        FidEntry("minCellVoltage",       1014, 1147142160,   5, Decoder.INT_SCALED,  scale = 0.001, symbol = "Statistic.STATISTIC_LOWEST_BATTERY_VOLTAGE"),
        // Gear + state
        FidEntry("gear",                 1011, 555745336,    5, Decoder.INT_ENUM, symbol = "Gearbox.GEARBOX_AUTO_MODE_TYPE"),
        FidEntry("chargeGunState",       1009, 876609586,    5, Decoder.INT_ENUM, symbol = "Charging.CHARGING_GUN_CONNECT_STATE"),
        FidEntry("bmsState",             1009, 876609560,    5, Decoder.INT_ENUM, symbol = "Charging.CHARGING_BATTERRY_DEVICE_STATE"),  // 1=CHARGING, 2=FINISH, 13=PAUSE
        // Climate
        FidEntry("acStatus",             1000, 1077936144,   5, Decoder.INT_ENUM, symbol = "Ac.AC_POWER_STATE"),
        FidEntry("acTemp",               1000, 1077936168,   5, Decoder.INT_TEMP_C, symbol = "Ac.AC_TEMP_MAIN"),
        FidEntry("fanLevel",             1000, 1077936156,   5, Decoder.INT_RAW, symbol = "Ac.AC_WIND_LEVEL"),
        FidEntry("acCirc",               1000, 1077936148,   5, Decoder.INT_ENUM, symbol = "Ac.AC_CYCLE_MODE"),
        FidEntry("insideTemp",           1000, 1031798832,   5, Decoder.INT_TEMP_C, symbol = "Ac.AC_TEMP_INSIDE"),
        FidEntry("exteriorTemp",         1000, 1077936184,   5, Decoder.INT_TEMP_C, symbol = "Ac.AC_TEMP_OUT"),
        // Body
        FidEntry("hood",                 1001, 692060188,    5, Decoder.INT_ENUM, symbol = "Bodywork.BODYWORK_HOOD"),
        // Safety
        FidEntry("seatbeltFL",           1007, 692060184,    5, Decoder.INT_ENUM, symbol = "Instrument.INSTRUMENT_DD_MAIN_SAFETYBELT_STATE"),
        // Tires. The Tyre module (dev 1016, kPa) is always tried first so PSI/bar clusters
        // never switch to Instrument display units (#539). On the Di150VCP where Tyre corrupts
        // the high byte (257 → 1025/1537/2305, #513), FidResolver falls back to the per-wheel
        // Instrument symbols (100..600 kPa envelope).
        FidEntry("tirePressFL",          1016, -1728052956,  5, Decoder.INT_KPA,
            symbol = "Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT",
            preferredSymbol = "Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE"),
        FidEntry("tirePressFR",          1016, -1728052952,  5, Decoder.INT_KPA,
            symbol = "Tyre.TYRE_PRESSURE_VALUE_RIGHT_FRONT",
            preferredSymbol = "Instrument.INSTRUMENT_2IN1_RF_TYRE_PRESSURE"),
        FidEntry("tirePressRL",          1016, -1728052948,  5, Decoder.INT_KPA,
            symbol = "Tyre.TYRE_PRESSURE_VALUE_LEFT_REAR",
            preferredSymbol = "Instrument.INSTRUMENT_2IN1_LB_TYRE_PRESSURE"),
        FidEntry("tirePressRR",          1016, -1728052944,  5, Decoder.INT_KPA,
            symbol = "Tyre.TYRE_PRESSURE_VALUE_RIGHT_REAR",
            preferredSymbol = "Instrument.INSTRUMENT_2IN1_RB_TYRE_PRESSURE"),
        // Lights
        FidEntry("lightLow",             1004, 950009866,    5, Decoder.INT_ENUM, symbol = "Light.LIGHT_LOW_BEAM_LIGHT"),
        FidEntry("drl",                  1004, 1231040528,   5, Decoder.INT_ENUM, symbol = "Light.LIGHT_CMD_DAY_RUNNING_LIGHT_STATE"),
        // Live Leopard 3 2026-07-31: 1=off, 2=left, 4=right, 6=hazard (mask stays put while blinking)
        FidEntry("turnSignal",           1004, 950009900,    5, Decoder.INT_ENUM, symbol = "Light.LIGHT_TURN_SIGNAL_LIGHT"),
        // Graduated from yaml status=candidate without formal D+ snap validation.
        // Smoke on real DiLink will surface sentinel returns or wrong values.
        // If a field shows sentinel/garbage in UI after upgrade — pull the fid from FidMap.
        // Battery temps carry a -40 CAN offset (raw 51 → 11°C). Validated against
        // D+ 10/11/11 and the competitor config offsets {-40} on Leopard 3 2026-05-29.
        FidEntry("maxBatTemp",           1014, 1148190752,   5, Decoder.INT_TEMP_C_OFS40, symbol = "Statistic.STATISTIC_HIGHEST_BATTERY_TEMP"),
        FidEntry("minBatTemp",           1014, 1148190736,   5, Decoder.INT_TEMP_C_OFS40, symbol = "Statistic.STATISTIC_LOWEST_BATTERY_TEMP"),
        FidEntry("powerState",           1023, 315621408,    5, Decoder.INT_ENUM, symbol = "Setting.SET_VEHICLE_STATE"),
        FidEntry("doorFL",               1001, 692060168,    5, Decoder.INT_ENUM, symbol = "Bodywork.BODYWORK_LEFT_HAND_FRONT_DOOR"),
        FidEntry("doorFR",               1001, 692060170,    5, Decoder.INT_ENUM, symbol = "Bodywork.BODYWORK_RIGHT_HAND_FRONT_DOOR"),
        FidEntry("doorRL",               1001, 692060172,    5, Decoder.INT_ENUM, symbol = "Bodywork.BODYWORK_LEFT_HAND_REAR_DOOR"),
        FidEntry("doorRR",               1001, 692060174,    5, Decoder.INT_ENUM, symbol = "Bodywork.BODYWORK_RIGHT_HAND_REAR_DOOR"),
        FidEntry("windowFL",             1001, 947912728,    5, Decoder.INT_PERCENT, symbol = "Bodywork.BODYWORK_WINDOW_LEFT_FRONT_PERCENT"),
        // Two L3 symbols carry 1267728400; the window one is the obvious pick (the other
        // is Setting.SET_CAR_R_VIEW, an unrelated HMI flag that happens to share the value).
        FidEntry("windowFR",             1001, 1267728400,   5, Decoder.INT_PERCENT, symbol = "Bodywork.BODYWORK_WINDOW_RIGHT_FRONT_PERCENT"),
        FidEntry("windowRL",             1001, 947912736,    5, Decoder.INT_PERCENT, symbol = "Bodywork.BODYWORK_WINDOW_LEFT_REAR_PERCENT"),
        FidEntry("windowRR",             1001, 947912752,    5, Decoder.INT_PERCENT, symbol = "Bodywork.BODYWORK_WINDOW_RIGHT_REAR_PERCENT"),
        // DiLink 3.0 catalogs expose the RR window percent under a different fid
        // (BODYWORK_WINDOW_RIGHT_REAR_PERCENT 0x4b900018). Same semantics, read as a
        // fallback when the DiLink 5.0 fid above returns a link error (#79).
        // Symbol matches windowRR above: without it the collision guard in FidResolver
        // treats this address as belonging to a different, unnamed entry and rejects
        // windowRR's catalog candidate on DiLink 3.0 (#216).
        FidEntry("windowRRGen3",         1001, 1267728408,   5, Decoder.INT_PERCENT, symbol = "Bodywork.BODYWORK_WINDOW_RIGHT_REAR_PERCENT"),
        // Percent fid (live Leopard 3 2026-07-30): 0=closed, 7=vent detent, 50=half, 100=open
        FidEntry("sunroof",              1001, 1101004808,   5, Decoder.INT_PERCENT, symbol = "Bodywork.BODYWORK_MOON_ROOF_OPEN_PERCENT"),
        // Tailgate position, same enum family as frontTrunk below: 2=closed, 1=open,
        // anything else = moving. Only the closed value was seen on-car (the Leopard 3
        // tailgate is manual, the command just unlatches it).
        FidEntry("trunk",                1001, 1074790416,   5, Decoder.INT_ENUM, symbol = "Bodywork.BODYWORK_BACKDOOR_CURRENT_POSITION"),
        // Front trunk position, measured on-car 2026-09-15: 2=closed, 3=moving, 1=open
        // (open runs 2→3→1, close runs 1→3→2).
        FidEntry("frontTrunk",           1001, 1156579344,   5, Decoder.INT_ENUM, symbol = "Bodywork.BODYWORK_FRONT_HATCH_CURRENT_POSITION"),
        FidEntry("lockFL",               1032, 1081081864,   5, Decoder.INT_ENUM, symbol = "Ota.OTA_LF_DOOR_LOCK"),
        FidEntry("driveMode",            1006, 555745294,    5, Decoder.INT_ENUM, symbol = "Energy.ENERGY_OPERATION_MODE"),
        // The mode the car actually runs (1 N, 2 E, 3 S, 4 SNOW, 5 SAND, 6 MUD, 7 MOUNTAIN,
        // 21 SMART, 10 flotation), the fid DriveModeChannel verifies its writes with. driveMode
        // above reads 3 on every terrain mode (Leopard 3 2026-09-27), this one tells them apart.
        FidEntry("driveModeTarget",      1023, 255852712,    5, Decoder.INT_ENUM, symbol = "Setting.SETTING_TARGET_DRIVING_MODE"),
        // Ambiguous on L3: ENERGY_MODE_INSTRUMENT and its _44 twin hold the same value.
        // The plain name is the one the SDK getter uses.
        FidEntry("workMode",             1006, 874512420,    5, Decoder.INT_ENUM, symbol = "Energy.ENERGY_MODE_INSTRUMENT"),
        // Voice agent Phase 0 (2026-07-02): validated yaml entries, previously unwired.
        // Climate extras
        FidEntry("acDefrostFront",       1000, 1077936150,   5, Decoder.INT_ENUM, symbol = "Ac.AC_DEFROST_FRONT_STATE"),
        FidEntry("acWindMode",           1000, 1077936152,   5, Decoder.INT_ENUM, symbol = "Ac.AC_WIND_MODE"),
        FidEntry("acCtrlMode",           1000, 1077936146,   5, Decoder.INT_ENUM, symbol = "Ac.AC_CTRL_MODE"),
        // Seat heat/vent levels (READ keys, dev=1000; 0=off, 1..5=level)
        FidEntry("seatHeatDriver",       1000, 702545948,    5, Decoder.INT_RAW, symbol = "Ac.AC_MAIN_DRIVE_SEAT_HEATING_LEVEL"),
        FidEntry("seatVentDriver",       1000, 702545944,    5, Decoder.INT_RAW, symbol = "Ac.AC_MAIN_DRIVE_SEAT_VENTILATING_LEVEL"),
        FidEntry("seatHeatPassenger",    1000, 711983132,    5, Decoder.INT_RAW, symbol = "Ac.AC_PASSENGER_SEAT_HEATING_LEVEL"),
        FidEntry("seatVentPassenger",    1000, 711983128,    5, Decoder.INT_RAW, symbol = "Ac.AC_PASSENGER_SEAT_VENTILATING_LEVEL"),
        // Lights
        FidEntry("lightSide",            1004, 950009864,    5, Decoder.INT_ENUM, symbol = "Light.LIGHT_SIDE_LIGHT"),
        FidEntry("lightHigh",            1004, 950009868,    5, Decoder.INT_ENUM, symbol = "Light.LIGHT_HIGH_BEAM_LIGHT"),
        // Sensors wave (validated live on Leopard 3, 2026-07-07;
        // probe: .research/probe/sensors-probe-2026-07-07.sh)
        // Passenger belt, the signal that lights the cluster lamp (Leopard 3 2026-09-27): 0=unbuckled,
        // 1=buckled. The old dev 1042 fid 315621439 blinked 0/1 every ~1.2 s in any state.
        FidEntry("seatbeltFR",       1007, 638582811,   5, Decoder.INT_ENUM, symbol = "Instrument.INSTRUMENT_DD_DEPUTY_SAFETYBELT_STATE"),
        // Rear belts, same encoding as the passenger one by analogy; not yet seen changing on the
        // car. The dev 1023 trio below is the second candidate set, read only for the belt probe line.
        FidEntry("seatbeltRL",       1007, 638582812,   5, Decoder.INT_ENUM, symbol = "Instrument.INSTRUMENT_DD_REAR_LEFT_SAFETYBELT_STATE"),
        FidEntry("seatbeltRM",       1007, 638582813,   5, Decoder.INT_ENUM, symbol = "Instrument.INSTRUMENT_DD_REAR_MID_SAFETYBELT_STATE"),
        FidEntry("seatbeltRR",       1007, 638582814,   5, Decoder.INT_ENUM, symbol = "Instrument.INSTRUMENT_DD_REAR_RIGHT_SAFETYBELT_STATE"),
        FidEntry("rearBeltSettingRL", 1023, 824180746,  5, Decoder.INT_RAW, symbol = "Setting.SETTING_LEFT_REAR_ROW_SAFETYBELT_STATUS"),
        FidEntry("rearBeltSettingRM", 1023, 824180750,  5, Decoder.INT_RAW, symbol = "Setting.SETTING_CENTER_REAR_ROW_SAFETYBELT_STATUS"),
        FidEntry("rearBeltSettingRR", 1023, 824180748,  5, Decoder.INT_RAW, symbol = "Setting.SETTING_RIGHT_REAR_ROW_SAFETYBELT_STATUS"),
        FidEntry("occupancyFL",      1042, 824180800,   5, Decoder.INT_ENUM, symbol = "Safety.SAFETY_BELT_PASSENGER_COMMAND_FRONT_ROW_SEAT_LEFT"),  // 1=free, 2=occupied (NOT 0/1!)
        FidEntry("occupancyFR",      1042, 824180758,   5, Decoder.INT_ENUM, symbol = "Safety.SAFETY_BELT_PASSENGER_COMMAND_FRONT_ROW_SEAT_RIGHT"),
        FidEntry("occupancyRL",      1042, 824180760,   5, Decoder.INT_ENUM, symbol = "Safety.SAFETY_BELT_PASSENGER_COMMAND_SECOND_ROW_SEAT_LEFT"),
        FidEntry("occupancyRM",      1042, 824180762,   5, Decoder.INT_ENUM, symbol = "Safety.SAFETY_BELT_PASSENGER_COMMAND_SECOND_ROW_SEAT_MID"),
        FidEntry("occupancyRR",      1042, 824180764,   5, Decoder.INT_ENUM, symbol = "Safety.SAFETY_BELT_PASSENGER_COMMAND_SECOND_ROW_SEAT_RIGHT"),
        // Ambiguous on L3 (Charging.CHARGING_IG4_RELAY_STATUS shares the value); the entry
        // reads dev=1043 = SENSOR, so SENSOR_LIGHT is the symbol that belongs to it.
        FidEntry("lightLevel",       1043, 315621396,   5, Decoder.INT_RAW, symbol = "Sensor.SENSOR_LIGHT"),   // 1=dark .. 5=bright
        FidEntry("keyBatteryStatus", 1014, 402653200,   5, Decoder.INT_ENUM, symbol = "Statistic.STATISTIC_KEY_BATTERY_LEVEL"),  // 0=ok, non-zero=low
        FidEntry("wiperRelay",       1046, 1336934438,  5, Decoder.INT_ENUM, symbol = "Wiper.WIPER_RELAY_STATE"),  // 0=idle, non-zero=wiping
        FidEntry("autoWipers",       1046, 321912862,   5, Decoder.INT_ENUM, symbol = "Setting.SET_AUTO_RAIN_WIPER_SWITCH"),  // 1=rain-sensing wipe enabled
        // Tech panel wave (2026-09-05). Raw ints; the range checks live in
        // NativeParsReader.assembleSnapshot (motor/inverter temps exceed the -50..80
        // envelope INT_TEMP_C enforces). Battery temp extremes and the AC on/off flag
        // are already mapped above as maxBatTemp/minBatTemp/acStatus.
        FidEntry("insulationKohm",     1039, 1134559256,  5, Decoder.INT_RAW, symbol = "Gb.GB_BMC_INSULATION_VALUE"),   // kΩ between HV pack and body
        FidEntry("motorTempFront",     1039, 1154482192,  5, Decoder.INT_RAW, symbol = "Gb.GB_FRONT_MOTOR_TEMP"),
        FidEntry("motorTempRear",      1039, 1155530768,  5, Decoder.INT_RAW, symbol = "Gb.GB_TREAR_MOTOR_TEMP"),
        FidEntry("inverterTempFront",  1039, 1154482184,  5, Decoder.INT_RAW, symbol = "Gb.GB_FRONT_MOTOR_IPM_TEMP"),
        FidEntry("inverterTempRear",   1039, 1155530760,  5, Decoder.INT_RAW, symbol = "Gb.GB_REAR_MOTOR_IPM_TEMP"),
        FidEntry("hvVoltage",          1009, 1145045000,  5, Decoder.INT_RAW, symbol = "Charging.CHARGING_CHARGE_BATTERY_VOLT"),
        FidEntry("hvCurrent",          1009, 1145045016,  7, Decoder.FLOAT_AMP, symbol = "Charging.CHARGING_CHARGE_CURRENT"), // negative = charging (#153)
        // Proven on the car 2026-09-14: 0.0 parked, 7.9 A front / 45.3 A rear under load.
        // Shared bus voltage, so the pair drives the front/rear power split in «Техника».
        FidEntry("motorCurrentFront",  1009, 1186988040,  7, Decoder.FLOAT_AMP, symbol = "Charging.CHARGING_DRIVER_MOTOR_CURRENT"),
        FidEntry("motorCurrentRear",   1009, 1186988056,  7, Decoder.FLOAT_AMP, symbol = "Charging.CHARGING_REAR_DRIVER_MOTOR_CURRENT"),
        FidEntry("bmsMaxChargeKw",     1014, 877658136,   5, Decoder.INT_SCALED, scale = 0.1, symbol = "Statistic.STATISTIC_MAX_CHARGE_POWER_ALLOW"),
        FidEntry("bmsMaxDischargeAllowKw", 1014, 877658120, 5, Decoder.INT_SCALED, scale = 0.1, symbol = "Statistic.STATISTIC_MAX_DISCHARGE_POWER_ALLOW"),
        FidEntry("bmsMaxDischargeKw",  1014, 1145045048,  5, Decoder.INT_RAW, symbol = "Statistic.STATISTIC_BATTERY_AVAILABLE_POWER"),
        FidEntry("motorRpmFront",      1012, 1141899272,  5, Decoder.INT_RAW, symbol = "Engine.ENGINE_FRONT_MOTOR_SPEED"),
        FidEntry("motorRpmRear",       1012, 621805576,   5, Decoder.INT_RAW, symbol = "Engine.ENGINE_REAR_MOTOR_SPEED"),
        FidEntry("compressorW",        1000, 1031798840,  5, Decoder.INT_RAW, symbol = "Power.POWER_COMPRESSOR_CONSUME_POWER"),
        FidEntry("tyreTempFL",         1007, 1246797848,  5, Decoder.INT_RAW, symbol = "Instrument.INSTRUMENT_2IN1_LF_TYRE_TEMPERATURE"),
        FidEntry("tyreTempFR",         1007, 1246797860,  5, Decoder.INT_RAW, symbol = "Instrument.INSTRUMENT_2IN1_RF_TYRE_TEMPERATURE"),
        FidEntry("tyreTempRL",         1007, 1246797872,  5, Decoder.INT_RAW, symbol = "Instrument.INSTRUMENT_2IN1_LB_TYRE_TEMPERATURE"),
        FidEntry("tyreTempRR",         1007, 1246797884,  5, Decoder.INT_RAW, symbol = "Instrument.INSTRUMENT_2IN1_RB_TYRE_TEMPERATURE"),
        FidEntry("pedalAccel",         1013, 874512392,   5, Decoder.INT_RAW, symbol = "Speed.SPEED_ACCELERATOR_S"),
        FidEntry("pedalBrake",         1013, 874512400,   5, Decoder.INT_RAW, symbol = "Speed.SPEED_BRAKE_S"),
        // Backup "plug inserted" candidates (2026-09-15 drive): both moved in step with
        // gunConnectState on a shut-down car. Read for diagnostics only — the charging
        // detector keeps using gunConnectState until a measurement on a running car with
        // the plug in says what these two report there.
        FidEntry("chargerConnectState",    1009, 89128973,  5, Decoder.INT_RAW, symbol = "Charging.CHARGING_CHARGER_CONNECT_STATE"),
        FidEntry("chargeConnectIndicator", 1007, 710934572, 5, Decoder.INT_RAW, symbol = "Instrument.INSTRUMENT_2IN1_FAULT_POWER_BATTERY_CHARGE_CONNECT_INDICATOR"),
        // ADAS ACC/ICC/NOA mode (#383): 3..7 = active cruise (5 = throttle override), 2 = off.
        FidEntry("cruiseMode",             1038, 852492340, 5, Decoder.INT_ENUM, symbol = "Adas.ADAS_ACC_MODE"),
    )

    /**
     * READ addresses used outside the poll loop: the one-shot snapshots in
     * AutoserviceClient, the push subscriptions, and the seat
     * diagnostics block of the dump. They never enter the daemon batch the
     * poll loop sends, but they are resolved by the same [FidResolver].
     */
    val extra: List<FidEntry> = listOf(
        // AutoserviceClient snapshots (were FidRegistry constants)
        FidEntry("soh",                 1014, 1145045032,   5, Decoder.INT_PERCENT, symbol = "Statistic.STATISTIC_BATTERY_HEALTHY_INDEX"),
        FidEntry("lifetimeAvgPhm",      1014, 1246761008,   7, Decoder.FLOAT_KWH, symbol = "Statistic.STATISTIC_TOTAL_ELEC_CON_PHM"),
        FidEntry("chargingType",        1009, 876609592,    5, Decoder.INT_ENUM, symbol = "Charging.CHARGING_TYPE"),
        // Stale constant (returns a sentinel on Leopard 3): the canonical address of this
        // symbol is the one hvVoltage already reads. Left as the fallback on purpose — the
        // resolver replaces it wherever the catalog knows the symbol.
        FidEntry("chargeBatteryVolt",   1009, -1442840491,  5, Decoder.INT_RAW, symbol = "Charging.CHARGING_CHARGE_BATTERY_VOLT"),
        FidEntry("batteryType",         1009, -1728053169,  5, Decoder.INT_ENUM, symbol = "Charging.CHARGING_BATTERY_TYPE"),
        FidEntry("chargingCapacity",    1009, 666894360,    7, Decoder.FLOAT_KWH, symbol = "Charging.CHARGING_CAPACITY"),
        // Push subscriptions only (no poll counterpart). dev=1038 (ADAS) is the catalog
        // device these symbols belong to, and the one the push listener registers on.
        FidEntry("bsdLeft",             1038, 1098907664,   5, Decoder.INT_ENUM, symbol = "Adas.ADAS_RIGHT_RADAR_LCA_WARNINGLEFT"),
        FidEntry("bsdRight",            1038, 1098907666,   5, Decoder.INT_ENUM, symbol = "Adas.ADAS_RIGHT_RADAR_LCA_WARNINGRIGHT"),
        // Seat diagnostics block of the dump (SeatsDiagnostics). Read-only candidates;
        // the levels the poll loop already reads stay in [entries] and are shared.
        FidEntry("seatVentStatusDriver", 1000, 702545928,   5, Decoder.INT_RAW, symbol = "Ac.AC_MAIN_DRIVE_SEAT_VENTILATING_STATUS"),
        FidEntry("seatHeatStatusDriver", 1000, 702545932,   5, Decoder.INT_RAW, symbol = "Ac.AC_MAIN_DRIVE_SEAT_HEATING_STATUS"),
        FidEntry("seatConfigVentLf",     1000, 715132952,   5, Decoder.INT_RAW, symbol = "Ac.AC_LF_SEAT_VENTILATION_CONFIG"),
        FidEntry("seatConfigHeatLf",     1000, 715132955,   5, Decoder.INT_RAW, symbol = "Ac.AC_LF_SEAT_HEATING_CONFIG"),
        // Ambiguous on L3 (SET_HAS_SEAT_HEATING_AND_VENTILATING shares the value); the
        // per-function symbol is the one the trim flag belongs to.
        FidEntry("seatHasDriverVent",    1023, -811597816,  5, Decoder.INT_RAW, symbol = "Setting.SET_HAS_DRIVER_SEAT_VENTILATING"),
        FidEntry("seatHasDriverHeat",    1023, -811597813,  5, Decoder.INT_RAW, symbol = "Setting.SET_HAS_DRIVER_SEAT_HEATING"),
        FidEntry("seatCandPassengerVentStatus", 1000, 711983112, 5, Decoder.INT_RAW, symbol = "Ac.AC_PASSENGER_SEAT_VENTILATING_STATUS"),
        FidEntry("seatCandPassengerHeatStatus", 1000, 711983116, 5, Decoder.INT_RAW, symbol = "Ac.AC_PASSENGER_SEAT_HEATING_STATUS"),
        FidEntry("seatCand3ceVentStatusDriver", 1000, 1021313032, 5, Decoder.INT_RAW, symbol = "Ac.AC_MAIN_DRIVE_SEAT_VENTILATING_STATUS_3CE_hal_only"),
        FidEntry("seatCand3ceHeatStatusDriver", 1000, 1021313034, 5, Decoder.INT_RAW, symbol = "Ac.AC_MAIN_DRIVE_SEAT_HEATING_STATUS_3CE_hal_only"),
        FidEntry("seatCand3ceVentLevelDriver",  1000, 1021313044, 5, Decoder.INT_RAW, symbol = "Ac.AC_MAIN_DRIVE_SEAT_VENTILATING_LEVEL_3CE_hal_only"),
        FidEntry("seatCand3ceHeatLevelDriver",  1000, 1021313048, 5, Decoder.INT_RAW, symbol = "Ac.AC_MAIN_DRIVE_SEAT_HEATING_LEVEL_3CE_hal_only"),
        FidEntry("seatCandLrseVentStatusRl",    1000, 412180522,  5, Decoder.INT_RAW, symbol = "Ac.AC_LRSE_REAR_LEFT_SEAT_VENTILATING_STATUS_SET_hal_only"),
        FidEntry("seatCandLrseHeatStatusRl",    1000, 412180526,  5, Decoder.INT_RAW, symbol = "Ac.AC_LRSE_REAR_LEFT_SEAT_HEATING_STATUS_SET_hal_only"),
        FidEntry("seatCandLrseVentStatusRr",    1000, 412180528,  5, Decoder.INT_RAW, symbol = "Ac.AC_LRSE_REAR_RIGHT_SEAT_VENTILATING_STATUS_SET_hal_only"),
        FidEntry("seatCandLrseHeatStatusRr",    1000, 412180532,  5, Decoder.INT_RAW, symbol = "Ac.AC_LRSE_REAR_RIGHT_SEAT_HEATING_STATUS_SET_hal_only"),
        FidEntry("seatCandLrseLevel1",          1000, 412180536,  5, Decoder.INT_RAW, symbol = "Ac.AC_LRSE_REAR_LEFT_SEAT_VENTILATING_LEVEL_SET_hal_only"),
        FidEntry("seatCandLrseLevel2",          1000, 412180540,  5, Decoder.INT_RAW, symbol = "Ac.AC_LRSE_REAR_LEFT_SEAT_HEATING_LEVEL_SET_hal_only"),
        FidEntry("seatCandLrseLevel3",          1000, 412180544,  5, Decoder.INT_RAW, symbol = "Ac.AC_LRSE_REAR_RIGHT_SEAT_VENTILATING_LEVEL_SET_hal_only"),
        FidEntry("seatCandLrseLevel4",          1000, 412180548,  5, Decoder.INT_RAW, symbol = "Ac.AC_LRSE_REAR_RIGHT_SEAT_HEATING_LEVEL_SET_hal_only"),
    )

    /**
     * DM-i hybrid READ set (#184). NativeParsReader appends it to the poll batch only when the
     * car is confirmed HYBRID, so an EV batch keeps its exact length and order. Kept out of
     * [all] so the main resolution, the push fields and every EV read stay as they were; it has
     * its own table ([FidAddresses.hybrid]), which moves a field to its catalog address only
     * where the compiled one answers an error (old fid numbering, Tang DM 2021, #394).
     * engineRpm has no symbol: Engine.ENGINE_SPEED is a different number on the Tang.
     * Order is part of the batch contract: the reply tail lines up with this list.
     */
    val hybrid: List<FidEntry> = listOf(
        FidEntry("fuelPercent",  1014, 1246785600, 5, Decoder.INT_PERCENT,     // EV: 255
            symbol = "Statistic.STATISTIC_FUEL_PERCENTAGE"),
        FidEntry("fuelRangeKm",  1014, 1246773304, 5, Decoder.INT_RANGE_KM,    // EV: 2046
            symbol = "Statistic.STATISTIC_FUEL_DRIVING_RANGE"),
        FidEntry("fuelTotalL",   1014, 1246760976, 7, Decoder.FLOAT_LITERS,    // 0.1 L step
            symbol = "Statistic.STATISTIC_TOTAL_FUEL_CONSUMPTION"),
        FidEntry("mileageHevKm", 1014, 1246773264, 5, Decoder.INT_RAW,         // EV: 1048575
            symbol = "Statistic.STATISTIC_MILEAGE_HEV"),
        FidEntry("mileageEvKm",  1014, 1246773284, 5, Decoder.INT_RAW,         // EV: 1048575
            symbol = "Statistic.STATISTIC_MILEAGE_EV"),
        FidEntry("engineRpm",    1012, 339738642,  5, Decoder.INT_RPM),       // EV: 8191
        // STATISTIC_ELEC_DRIVING_RANGE, the named twin of STATISTIC_FUEL_DRIVING_RANGE above
        // (BYD OpenAPI, Statistic dev 1014): the EV range. On an EV it equals the cluster range
        // (Leopard 3: 413 km); the fuel twin matches the cockpit on a Leopard 5 (#184). Not yet
        // read on a hybrid: an absent value is the 2046 word and shows as a dash.
        FidEntry("evRangeKm",    1014, 1246765118, 5, Decoder.INT_RANGE_KM,
            symbol = "Statistic.STATISTIC_ELEC_DRIVING_RANGE"),
        // DM 4.0 / DM 5.0 hybrid motor & inverter temperatures (#536): the EV GB FIDs report
        // -40 or stale garbage on DM-i/DM-p/DMO while the _DM40_464 family carries live readings.
        // Kept with symbol = null: the compiled FIDs are identical across DiLink 4/5.0/5.1 and
        // Qin L DM-i, and leaving them unnamed prevents FidResolver from probing DM40 on
        // EV/UNKNOWN cars or adopting DiLink 3 stub indices (676..701 / 919..945) or flat-only
        // aliases on DM 3.0 head units.
        FidEntry("motorTempFrontDm40",    1039, 1178624024, 5, Decoder.INT_RAW),
        FidEntry("motorTempRearDm40",     1039, 1178624040, 5, Decoder.INT_RAW),
        FidEntry("inverterTempFrontDm40", 1039, 1178624016, 5, Decoder.INT_RAW),
        FidEntry("inverterTempRearDm40",  1039, 1178624032, 5, Decoder.INT_RAW),
    )

    /**
     * Day/Night theme READ entry, resolved apart from [all] (like [hybrid]) so the main EV table
     * size and push subscriptions stay unchanged while [FidAddresses.of] still serves the resolved
     * address for this head unit.
     */
    val theme: List<FidEntry> = listOf(
        FidEntry("lightDayNightMode", 1004, 0x3A700042, 5, Decoder.INT_ENUM,
            symbol = "Light.LIGHT_DAY_NIGHT_MODE_STATUS"),
    )

    /** Every READ address the app knows, polled or not. */
    val all: List<FidEntry> = entries + extra

    val byField: Map<String, FidEntry> = all.associateBy { it.field }
}
