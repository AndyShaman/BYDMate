package com.bydmate.app.emulator

import com.bydmate.app.data.nativestack.Decoder
import com.bydmate.app.data.nativestack.FidEntry
import com.bydmate.app.data.nativestack.FidMap
import kotlin.math.roundToLong

/**
 * The virtual car's state: one plausible value per [FidMap] field and the raw wire encoding
 * every helper-protocol read and write goes through. The car is parked and stays parked — it
 * changes only through [applyWrite] (commands the app sends, and later the external controller
 * of stage 2, which owns the physics: a drive, a charge, doors and everything else).
 *
 * The wire contract it implements is the autoservice transact the daemon forwards: tx=5 getInt
 * answers the raw int (with the decoder's own encoding — battery temps carry the -40 CAN offset,
 * scaled fids carry the reciprocal of their scale), tx=7 getFloat answers the float bits. The
 * address table is built from the compiled [FidMap] constants: on an emulated car the firmware
 * catalog never arrives (the dump comes back empty), so
 * [com.bydmate.app.data.nativestack.FidAddresses] keeps the same constants and the addresses
 * always line up.
 *
 * Everything here is plain JVM on purpose — no android.* imports — so the encoding round-trips
 * (raw word → [com.bydmate.app.data.nativestack.ParamDecoder]) are unit-testable without
 * Robolectric.
 */
class EmulatorCarModel(saved: Map<String, Double> = emptyMap()) {

    /** The semantic store; writes land here, reads come back from here. A persisted snapshot
     *  (EmulatorPrefs.loadModelState) rides on top of the seeds: keys the seeds know restore
     *  their saved value, unknown/missing keys keep the seed — so a newly added field always
     *  has a plausible value even in an old snapshot. */
    private val store = EmulatorValues(
        if (saved.isEmpty()) INITIAL_VALUES else INITIAL_VALUES + saved.filterKeys { it in INITIAL_VALUES },
    )

    init {
        // A restored snapshot can end with the car «driving» while parked (the last test left
        // speed 80 in gear P). A real car never restarts mid-motion: on P the speed and
        // everything derived from it start at zero.
        if (store.get("gear") == 1.0 && store.get("speed") > 0.0) {
            store.set("speed", 0.0)
            store.set("motorRpmFront", 0.0)
            store.set("motorRpmRear", 0.0)
            store.set("motorCurrentFront", 0.0)
            store.set("motorCurrentRear", 0.0)
            store.set("hvCurrent", 0.0)
        }
    }

    /** (device, fid) → entry, over every READ address the app knows, hybrid included, plus the
     *  emulator-only fields (wiper service read-back, cabin lights on their SET addresses). */
    private val byAddress: Map<Pair<Int, Int>, FidEntry> =
        (FidMap.all + FidMap.hybrid + EXTRA_ENTRIES)
            .associateBy { it.device to it.fid }

    /** Every field name the car knows; the bridge's writes are refused outside it. */
    private val knownFields: Set<String> = byAddress.values.map { it.field }.toSet()

    // ---------------------------------------------------------------- reads

    /**
     * The raw wire word an autoservice getInt/getFloat answers for [dev]/[fid], or null when the
     * address is unknown to [FidMap] (the daemon would forward the autoservice error status; the
     * emulator's binder turns null into that error status).
     */
    fun rawWord(dev: Int, fid: Int): Int? {
        val entry = byAddress[dev to fid] ?: return null
        return WireCodec.encodeRaw(entry, store.get(entry.field))
    }

    /** Semantic value at an autoservice address, for the push events' double lane. */
    fun semantic(dev: Int, fid: Int): Double? =
        byAddress[dev to fid]?.let { store.get(it.field) }

    /** The semantic value of a field, for the snapshot builders (battery/charging reads). */
    fun value(field: String): Double = store.get(field)

    // ---------------------------------------------------------------- writes

    /**
     * What a write through the car path ended as. [ACTED] and [NOOP] map to the autoservice
     * setInt statuses the app accepts (1 = real action, 0 = accepted no-op); [UNKNOWN_FIELD]
     * and [REFUSED] are errors (<0) for the caller.
     */
    enum class CommandResult { ACTED, NOOP, UNKNOWN_FIELD, REFUSED }

    /** One write the car path received, for the bridge's command journal. */
    data class CommandEvent(val dev: Int, val fid: Int, val raw: Int, val result: CommandResult)

    /**
     * Set by the bridge: a refuse-mode hook. When it returns false the write is rejected
     * before touching the store — "the car refuses" for testing the app's failure paths.
     * Null (the default) means every writable write is allowed.
     */
    @Volatile
    var commandPolicy: ((dev: Int, fid: Int, raw: Int) -> Boolean)? = null

    /** Set by the bridge: every car-path write lands here, journal side. */
    @Volatile
    var commandListener: ((CommandEvent) -> Unit)? = null

    /**
     * Applies a raw write word to the field living at [dev]/[fid] — the app-side path, guarded:
     * only command fields ([WRITABLE_FIELDS]) may move, and [commandPolicy] can refuse. The
     * result maps to the autoservice write statuses: ACTED = 1 (real action), NOOP = 0
     * (accepted no-op), UNKNOWN_FIELD and REFUSED = -1 (error).
     */
    fun applyWrite(dev: Int, fid: Int, raw: Int): CommandResult {
        val result = writeResult(dev, fid, raw)
        commandListener?.invoke(CommandEvent(dev, fid, raw, result))
        return result
    }

    private fun writeResult(dev: Int, fid: Int, raw: Int): CommandResult {
        val cmd = COMMAND_WRITES[dev to fid]
        val entry = byAddress[dev to fid] ?: WRITE_ALIASES[dev to fid]
        if (cmd == null && entry == null) return CommandResult.UNKNOWN_FIELD
        val field = cmd?.field ?: entry!!.field
        if (field !in WRITABLE_FIELDS) return CommandResult.REFUSED
        if (commandPolicy?.invoke(dev, fid, raw) == false) return CommandResult.REFUSED
        val semantic: Double = when {
            cmd != null -> cmd.transform(raw) ?: return CommandResult.NOOP
            else -> WireCodec.decodeRaw(entry!!, raw)
        }
        if (semantic.isNaN()) return CommandResult.REFUSED
        val previous = store.get(field)
        store.set(field, semantic)
        syncReadbackTwin(store, field, semantic)
        return if (previous != semantic) CommandResult.ACTED else CommandResult.NOOP
    }

    // ------------------------------------------------------- bridge (stage 2)

    /**
     * The bridge-side write: full access, by field name, in semantic units. The external
     * controller OWNS the car — it may move every field, including the static-car quantities
     * (speed, soc, mileage) the app-side guard [WRITABLE_FIELDS] protects. Unknown names are
     * refused so a panel typo cannot invent fields.
     */
    fun setSemantic(field: String, value: Double): Boolean {
        if (field !in knownFields) return false
        store.set(field, value)
        return true
    }

    /**
     * The self-describing field catalog the panel renders from: every READ address the app
     * knows (poll wave, extras, hybrid), deduplicated by name. Adding a FidMap entry tomorrow
     * makes it appear in the panel automatically.
     */
    // TODO(описания полей): когда дойдёт до подсказок в таблице «Все поля», добавить в
    //  FieldCatalogEntry поле description — русские расшифровки енумов для тултипа панели
    //  (gear 1=P 2=R 3=N 4=D; powerState 0=OFF 1=ON 2=DRIVE; drl 1=вкл 2=выкл, 0=invalid;
    //  chargeGunState 1=нет 2=AC 3=DC 4=AC+DC 5=VTOL; bmsState 1=заряжает 2=финиш 13=пауза;
    //  chargingType 1=default 2=AC 3=VTOG 4=GB/T DC 5=GB/T AC; wiperService 1=подняты 2=опущены;
    //  interiorLight 1=выкл 2=вкл; ambientLight raw=уровень+1 — и по остальным полям FidMap),
    //  собрать из словаря в fieldCatalog() и пробросить в EmulatorBridge.catalogJson().
    //  Панельная заготовка — FIELD_HINTS в assets/emulator/index.html; тексты держать в одном
    //  месте, чтобы панель и модель не разошлись.
    fun fieldCatalog(): List<FieldCatalogEntry> =
        byAddress.values
            .distinctBy { it.field }
            .sortedWith(compareBy({ it.device }, { it.field }))
            .map { FieldCatalogEntry(it.field, it.device, it.fid, it.transact, it.decoder.name, it.scale) }

    /** Every field value, for the bridge's connect-time snapshot. */
    fun snapshot(): Map<String, Double> = store.snapshot()

    /** One catalog row of the bridge protocol. */
    data class FieldCatalogEntry(
        val field: String,
        val device: Int,
        val fid: Int,
        val transact: Int,
        val decoder: String,
        val scale: Double,
        // TODO(описания полей): val description: String? = null — сюда же, см. TODO у fieldCatalog()
    )

    // ------------------------------------------------------------- encoding

    private companion object {
        // --- enums (gear codes per AutomationCatalog.kt: 1=P 2=R 3=N 4=D; powerState per
        // LoopState.kt: 0=OFF 1=ON 2=DRIVE; gun per GunStateEdgeDetector: 1=none, 2+=connected)
        const val GEAR_P = 1.0
        const val POWER_STATE_ON = 1.0
        const val GUN_NONE = 1.0
        const val BMS_IDLE = 0.0
        const val SOH = 97.0
        const val HV_VOLTAGE = 368.0

        /**
         * Initial parked state, EV Leopard-3-plausible. Hybrid fields carry their EV sentinel
         * words (FidMap comments: 255/2046/8191/1048575) — VehicleKindDetector reads them as an
         * EV and the hybrid UI stays out of the way.
         */
        val INITIAL_VALUES: Map<String, Double> = mapOf(
            // Core energy + drive
            "soc" to 72.0,
            "speed" to 0.0,
            "mileage" to 41230.5,
            "power" to 0.0,
            "totalElecConsumption" to 8234.6,
            "batteryRemainKwh" to 51.2,
            "voltage12v" to 13.6,
            // Battery cells
            "maxCellVoltage" to 3.912,
            "minCellVoltage" to 3.867,
            // Gear + charging
            "gear" to GEAR_P,
            "chargeGunState" to GUN_NONE,
            "bmsState" to BMS_IDLE,
            // Climate
            "acStatus" to 0.0,
            "acTemp" to 22.0,
            "fanLevel" to 0.0,
            "acCirc" to 0.0,
            "insideTemp" to 21.0,
            "exteriorTemp" to 8.0,
            // Body
            "hood" to 0.0,
            "doorFL" to 0.0,
            "doorFR" to 0.0,
            "doorRL" to 0.0,
            "doorRR" to 0.0,
            "windowFL" to 0.0,
            "windowFR" to 0.0,
            "windowRL" to 0.0,
            "windowRR" to 0.0,
            "windowRRGen3" to 0.0,
            "sunroof" to 0.0,
            "trunk" to 2.0,
            "frontTrunk" to 2.0,
            "lockFL" to 2.0,
            // Safety
            "seatbeltFL" to 0.0,
            "seatbeltFR" to 0.0,
            "seatbeltRL" to 0.0,
            "seatbeltRM" to 0.0,
            "seatbeltRR" to 0.0,
            "rearBeltSettingRL" to 0.0,
            "rearBeltSettingRM" to 0.0,
            "rearBeltSettingRR" to 0.0,
            "occupancyFL" to 1.0,
            "occupancyFR" to 1.0,
            "occupancyRL" to 1.0,
            "occupancyRM" to 1.0,
            "occupancyRR" to 1.0,
            // Tires
            "tirePressFL" to 252.0,
            "tirePressFR" to 250.0,
            "tirePressRL" to 248.0,
            "tirePressRR" to 251.0,
            "tyreTempFL" to 32.0,
            "tyreTempFR" to 31.0,
            "tyreTempRL" to 30.0,
            "tyreTempRR" to 31.0,
            // Lights
            "lightLow" to 0.0,
            "lightSide" to 0.0,
            "lightHigh" to 0.0,
            "drl" to 2.0,
            "turnSignal" to 1.0,
            "lightLevel" to 5.0,
            // Modes
            "driveMode" to 3.0,
            "driveModeTarget" to 3.0,
            // support-флаги ИНВЕРТИРОВАНЫ: 0 = режим поддержан (канал требует flagValue == 0)
            "driveModeSupportNormal" to 0.0, "driveModeSupportEco" to 0.0,
            "driveModeSupportSport" to 0.0, "driveModeSupportSnow" to 0.0,
            "driveModeSupportSand" to 0.0, "driveModeSupportMud" to 0.0,
            "driveModeSupportMountain" to 0.0, "driveModeSupportRock" to 0.0,
            "driveModeSupportSmart" to 0.0,
            "workMode" to 0.0,
            "powerState" to POWER_STATE_ON,
            "cruiseMode" to 2.0,
            // Climate extras + seats
            "acDefrostFront" to 0.0,
            "acWindMode" to 0.0,
            "acCtrlMode" to 1.0,
            "acVentilation" to 0.0,
            "seatHeatDriver" to 0.0,
            "seatVentDriver" to 0.0,
            "seatHeatPassenger" to 0.0,
            "seatVentPassenger" to 0.0,
            "seatVentStatusDriver" to 0.0,
            "seatHeatStatusDriver" to 0.0,
            "seatConfigVentLf" to 1.0,
            "seatConfigHeatLf" to 1.0,
            "seatHasDriverVent" to 1.0,
            "seatHasDriverHeat" to 1.0,
            // Tech panel
            "insulationKohm" to 500.0,
            "motorTempFront" to 24.0,
            "motorTempRear" to 26.0,
            "inverterTempFront" to 31.0,
            "inverterTempRear" to 33.0,
            // DM 4.0 / DM 5.0 twin family (#536): same device and decoder, mirrors the GB values
            "motorTempFrontDm40" to 24.0,
            "motorTempRearDm40" to 26.0,
            "inverterTempFrontDm40" to 31.0,
            "inverterTempRearDm40" to 33.0,
            "hvVoltage" to HV_VOLTAGE,
            "hvCurrent" to 0.0,
            "motorRpmFront" to 0.0,
            "motorRpmRear" to 0.0,
            "motorCurrentFront" to 0.0,
            "motorCurrentRear" to 0.0,
            "bmsMaxChargeKw" to 88.0,
            "bmsMaxDischargeAllowKw" to 135.0,
            "bmsMaxDischargeKw" to 98.0,
            "compressorW" to 0.0,
            "maxBatTemp" to 23.0,
            "minBatTemp" to 19.0,
            "pedalAccel" to 0.0,
            "pedalBrake" to 0.0,
            "keyBatteryStatus" to 0.0,
            "wiperRelay" to 0.0,
            "autoWipers" to 1.0,
            "wiperService" to 2.0,
            "wiperServiceHas" to 2.0,
            // состояния, в которые пишет приложение (правила/«Тестовый запуск»):
            "sunshade" to 1.0,
            "rearDefrost" to 0.0,
            "seatHeatRL" to 0.0,
            "seatHeatRR" to 0.0,
            "rearLogoLight" to 2.0,
            "hudOn" to 2.0,
            "spoiler" to 2.0,
            "batteryPreheat" to 2.0,
            "batteryPreheatConfig" to 0.0,
            "batteryPreheatStatus" to 2.0,
            "batteryPreheatPermit" to 0.0,
            "fridgeMode" to 1.0,
            "fridgeTemp" to 13.0,
            "steeringHeat" to 1.0,
            // конфиг 6 = 5 уровней (мэппинг канала: 2/5 → 3, 3/6 → 5); gear 0 = уровень не задан
            "steeringHeatLevels" to 6.0,
            "steeringHeatLevel" to 0.0,
            "steeringHeatGear" to 0.0,
            "interiorLight" to 1.0,
            "ambientLight" to 1.0,
            // Charging extras (AutoserviceClient snapshots)
            "soh" to SOH,
            "lifetimeAvgPhm" to 16.8,
            "chargingType" to 1.0,
            "chargeBatteryVolt" to HV_VOLTAGE,
            "batteryType" to 1.0,
            "chargingCapacity" to 7.0,
            "chargerConnectState" to 0.0,
            "chargeConnectIndicator" to 0.0,
            // ADAS blind spots
            "bsdLeft" to 0.0,
            "bsdRight" to 0.0,
            // Seat diagnostics candidates
            "seatCandPassengerVentStatus" to 0.0,
            "seatCandPassengerHeatStatus" to 0.0,
            "seatCand3ceVentStatusDriver" to 0.0,
            "seatCand3ceHeatStatusDriver" to 0.0,
            "seatCand3ceVentLevelDriver" to 0.0,
            "seatCand3ceHeatLevelDriver" to 0.0,
            "seatCandLrseVentStatusRl" to 0.0,
            "seatCandLrseHeatStatusRl" to 0.0,
            "seatCandLrseVentStatusRr" to 0.0,
            "seatCandLrseHeatStatusRr" to 0.0,
            "seatCandLrseLevel1" to 0.0,
            "seatCandLrseLevel2" to 0.0,
            "seatCandLrseLevel3" to 0.0,
            "seatCandLrseLevel4" to 0.0,
            // Hybrid fields at their EV sentinels (FidMap comments)
            "fuelPercent" to 255.0,
            "fuelRangeKm" to 2046.0,
            "fuelTotalL" to 0.0,
            "mileageHevKm" to 1048575.0,
            "mileageEvKm" to 1048575.0,
            "engineRpm" to 8191.0,
            "evRangeKm" to 295.0,
        )

        /** Fields the external controller (and the app's own commands) may change; a write to
         *  anything else is refused in [applyWrite]. Gear codes: 1=P 2=R 3=N 4=D. */
        val WRITABLE_FIELDS: Set<String> = setOf(
            "gear",
            "acStatus", "acTemp", "fanLevel", "acCirc", "acDefrostFront", "acWindMode", "acCtrlMode",
            "insideTemp", "exteriorTemp",
            "doorFL", "doorFR", "doorRL", "doorRR",
            "windowFL", "windowFR", "windowRL", "windowRR", "windowRRGen3", "sunroof",
            "trunk", "frontTrunk", "lockFL",
            "lightLow", "lightSide", "lightHigh", "drl", "turnSignal",
            "wiperService", "interiorLight", "ambientLight",
            "seatHeatDriver", "seatVentDriver", "seatHeatPassenger", "seatVentPassenger",
            "sunshade", "rearDefrost", "acVentilation", "seatHeatRL", "seatHeatRR",
            "rearLogoLight", "hudOn", "spoiler", "batteryPreheat",
            "fridgeMode", "fridgeTemp", "steeringHeat", "steeringHeatLevel", "steeringHeatLevels",
            "driveMode", "driveModeTarget",
        )

        /**
         * Emulator-only field: front wiper service position — «雨刮维修模式» (CommandTranslator:
         * wiper_service_up / wiper_service_park), the raise the real car's automation does at
         * negative temperature before parking. Outside [FidMap] on purpose: the real app's poll
         * and push must not learn a new address. 1 = raised vertical, 2 = parked. The STATE
         * address answers reads; the SET address — what the app actually writes — is aliased
         * onto the same field in [WRITE_ALIASES].
         */
        private val WIPER_SERVICE_ENTRY = FidEntry(
            "wiperService",
            1023,
            1196425244,
            5,
            Decoder.INT_ENUM,
            symbol = "SET_FRONT_WINDSCREEN_WIPER_OVERHAUL_STATE",
        )

        /** Write addresses that resolve to their read-back twin's field (wiper service SET). */
        private val WRITE_ALIASES: Map<Pair<Int, Int>, FidEntry> = mapOf(
            (1023 to 1330642972) to WIPER_SERVICE_ENTRY,
        )

        /**
         * Emulator-only state entries for fields the app writes by command addresses that are
         * NOT read addresses in FidMap (rule actions, «Тестовый запуск»): rear-window/mirror
         * defrost, climate auto, rear seat heat, rear logo light, HUD, spoiler, battery preheat,
         * fridge, steering wheel heat (+level), sunshade. INT_RAW: semantic = raw word, exactly
         * what the WriteAllowlist entry sends. Kept out of FidMap on purpose.
         */
        /**
         * Emulator-only fields: cabin lights of the same dev=1023 carve-out family
         * (WriteAllowlist, live-validated on leopard3 2026-05-29; CommandTranslator
         * interior_light_on/off and ambient_light_on/off). The плафон writes raw 1=off 2=on;
         * the ambient lamp is the brightness word with the app's +1 shift: raw 1 = off
         * (level 0), 2..5 = levels 1..4. Both entries sit on the SET addresses themselves —
         * FidMap has no STATE read-back for them, so write and pseudo-read share the address.
         */
        private val EXTRA_ENTRIES = listOf(
            WIPER_SERVICE_ENTRY, // нужен как val: на него ссылается WRITE_ALIASES
            FidEntry("wiperServiceHas", 1023, -951058404, 5, Decoder.INT_RAW,
                symbol = "SET_HAS_FRONT_WINDSCREEN_WIPER_OVERHAUL"),
            FidEntry("interiorLight", 1023, 1330643002, 5, Decoder.INT_ENUM,
                symbol = "SET_INSIDE_LIGHT_STATE_SET"),
            FidEntry("ambientLight", 1023, 1069547536, 5, Decoder.INT_RAW,
                symbol = "SET_INTERIOR_ATMOSPHERE_LAMP_BRIGHTNESS_SET"),
            FidEntry("rearDefrost", 1000, 501219357, 5, Decoder.INT_RAW, symbol = "Ac.AC_DEFROST_REAR"),
            FidEntry("sunshade", 1001, 1125122060, 5, Decoder.INT_RAW, symbol = "Setting.SET_SUNSHADE"),
            FidEntry("acVentilation", 1000, 501219394, 5, Decoder.INT_RAW, symbol = "Ac.AC_VENTILATION_STATE_SET"),
            FidEntry("seatHeatRL", 1001, 1125122091, 5, Decoder.INT_RAW, symbol = "Setting.SET_REAR_LEFT_SEAT_HEAT"),
            FidEntry("seatHeatRR", 1001, 1125122099, 5, Decoder.INT_RAW, symbol = "Setting.SET_REAR_RIGHT_SEAT_HEAT"),
            FidEntry("rearLogoLight", 1004, 1324621876, 5, Decoder.INT_RAW, symbol = "Light.LIGHT_REAR_GLOW_LOGO_STATE_SET"),
            FidEntry("hudOn", 1023, 1276174371, 5, Decoder.INT_RAW, symbol = "Setting.SET_HUD"),
            FidEntry("spoiler", 1023, 1276182582, 5, Decoder.INT_RAW, symbol = "Bodywork.SET_SPOILER"),
            FidEntry("batteryPreheat", 1009, 1324617774, 5, Decoder.INT_RAW, symbol = "Battery.SET_BATTERY_PREHEAT"),
            FidEntry("batteryPreheatConfig", 1009, 879755304, 5, Decoder.INT_RAW, symbol = "Battery.SET_BATTERY_PREHEAT_CONFIG"),
            FidEntry("batteryPreheatStatus", 1009, 879755302, 5, Decoder.INT_RAW, symbol = "Battery.SET_BATTERY_PREHEAT_STATUS"),
            FidEntry("batteryPreheatPermit", 1009, 1151336468, 5, Decoder.INT_RAW, symbol = "Battery.SET_BATTERY_PREHEAT_PERMIT"),
            FidEntry("fridgeMode", 1023, 850427920, 5, Decoder.INT_RAW, symbol = "Setting.SET_FRIDGE_MODE"),
            FidEntry("fridgeTemp", 1023, 850427928, 5, Decoder.INT_RAW, symbol = "Setting.SET_FRIDGE_TEMP"),
            FidEntry("steeringHeat", 1023, 1116733454, 5, Decoder.INT_RAW, symbol = "Setting.SET_STEERING_WHEEL_HEAT_STATE"),
            FidEntry("steeringHeatLevels", 1023, 1116733496, 5, Decoder.INT_RAW, symbol = "Setting.SET_STEERING_WHEEL_HEAT_LEVEL_COUNT"),
            FidEntry("steeringHeatLevel", 1023, 1276256274, 5, Decoder.INT_RAW, symbol = "Setting.SET_STEERING_WHEEL_HEAT_LEVEL"),
            // readback текущего уровня: канал уровня подтверждает запись чтением этого фида
            FidEntry("steeringHeatGear", 1023, 1116733465, 5, Decoder.INT_RAW, symbol = "Setting.SET_AUTO_STEER_WHEEL_HEATING_GEAR"),
            // support-флаги режимов движения (DriveModeChannel читает перед записью) и флотация (target=10)
            FidEntry("driveModeSupportNormal", 1023, 1219518497, 5, Decoder.INT_RAW, symbol = "Setting.SET_SUPPORT_NORMAL"),
            FidEntry("driveModeSupportEco", 1023, 1219518496, 5, Decoder.INT_RAW, symbol = "Setting.SET_SUPPORT_ECO"),
            FidEntry("driveModeSupportSport", 1023, 1219518498, 5, Decoder.INT_RAW, symbol = "Setting.SET_SUPPORT_SPORT"),
            FidEntry("driveModeSupportSnow", 1023, 1219518499, 5, Decoder.INT_RAW, symbol = "Setting.SET_SUPPORT_SNOW"),
            FidEntry("driveModeSupportSand", 1023, 1219518501, 5, Decoder.INT_RAW, symbol = "Setting.SET_SUPPORT_SAND"),
            FidEntry("driveModeSupportMud", 1023, 1219518500, 5, Decoder.INT_RAW, symbol = "Setting.SET_SUPPORT_MUD"),
            FidEntry("driveModeSupportMountain", 1023, 1219518502, 5, Decoder.INT_RAW, symbol = "Setting.SET_SUPPORT_MOUNTAIN"),
            FidEntry("driveModeSupportRock", 1023, 1219518503, 5, Decoder.INT_RAW, symbol = "Setting.SET_SUPPORT_ROCK"),
            FidEntry("driveModeSupportSmart", 1023, 1219518505, 5, Decoder.INT_RAW, symbol = "Setting.SET_SUPPORT_SMART"),
        )

        /** Одна командная запись: поле модели + пересчёт raw в semantic.
         *  null = NOOP (например, «стоп» — позиция не меняется), NaN = REFUSED. */
        private class CommandWrite(val field: String, val transform: (Int) -> Double?)

        private fun identity(raw: Int): Double = raw.toDouble()

        /**
         * Все командные записи приложения, чьи адреса не совпадают с read-адресами FidMap:
         * окна (короткая форма + процентный путь Leopard 3), переключатели/уровни сидений,
         * люк (1=открыть 2=закрыть 3=откинуть 4=стоп 5=подъём 6=комфорт), аварийка
         * (1=вкл -> turnSignal=6, 0=выкл -> 1). Поля, у которых командный адрес совпадает с
         * read-адресом (DRL, климат, замки/багажники по EXTRA_ENTRIES), идут обычным
         * byAddress-путём.
         */
        private val COMMAND_WRITES: Map<Pair<Int, Int>, CommandWrite> = mapOf(
            // окна: короткая форма (1=открыть -> 100%, 2=закрыть -> 0%)
            (1001 to 1125122104) to CommandWrite("windowFL") { raw -> when (raw) { 1 -> 100.0; 2 -> 0.0; else -> Double.NaN } },
            (1001 to 1125122107) to CommandWrite("windowFR") { raw -> when (raw) { 1 -> 100.0; 2 -> 0.0; else -> Double.NaN } },
            (1001 to 1125122112) to CommandWrite("windowRL") { raw -> when (raw) { 1 -> 100.0; 2 -> 0.0; else -> Double.NaN } },
            (1001 to 1125122115) to CommandWrite("windowRR") { raw -> when (raw) { 1 -> 100.0; 2 -> 0.0; else -> Double.NaN } },
            // окна: процентный путь (0..100 = позиция, 255 = стоп — позиция не меняется)
            (1001 to 1276219408) to CommandWrite("windowFL") { raw -> if (raw == 255) null else if (raw in 0..100) raw.toDouble() else Double.NaN },
            (1001 to 1276219416) to CommandWrite("windowRL") { raw -> if (raw == 255) null else if (raw in 0..100) raw.toDouble() else Double.NaN },
            (1001 to 1276219424) to CommandWrite("windowFR") { raw -> if (raw == 255) null else if (raw in 0..100) raw.toDouble() else Double.NaN },
            (1001 to 1276219432) to CommandWrite("windowRR") { raw -> if (raw == 255) null else if (raw in 0..100) raw.toDouble() else Double.NaN },
            // климат: командные адреса отличаются от read-адресов (FidMap)
            (1000 to 501219336) to CommandWrite("acWindMode") { raw -> if (raw in 1..5) raw.toDouble() else Double.NaN },
            (1000 to 501219340) to CommandWrite("fanLevel") { raw -> if (raw in 0..7) raw.toDouble() else Double.NaN },
            // автоклимат ИНВЕРТИРОВАН: 0=включить авто (acCtrlMode=1 авто), 1=ручной (=2)
            (1000 to 501219352) to CommandWrite("acCtrlMode") { raw -> when (raw) { 0 -> 1.0; 1 -> 2.0; else -> Double.NaN } },
            (1000 to 501219355) to CommandWrite("acCirc") { raw -> if (raw == 1) 1.0 else if (raw == 0) 0.0 else Double.NaN },
            (1000 to 501219364) to CommandWrite("acStatus") { raw -> if (raw == 1) 1.0 else if (raw == 0) 0.0 else Double.NaN },
            (1000 to 501219368) to CommandWrite("acTemp") { raw -> if (raw in 0..100) raw.toDouble() else Double.NaN },
            // сиденья: переключатели (1=вкл, 0=выкл), fallback-канал (1=вкл), уровни (1..5)
            (1000 to 1276248080) to CommandWrite("seatVentDriver") { raw -> when (raw) { 1, 2 -> 1.0; 0 -> 0.0; else -> Double.NaN } },
            (1000 to 1276248084) to CommandWrite("seatHeatDriver") { raw -> when (raw) { 1, 2 -> 1.0; 0 -> 0.0; else -> Double.NaN } },
            (1000 to 1276248088) to CommandWrite("seatVentPassenger") { raw -> when (raw) { 1, 2 -> 1.0; 0 -> 0.0; else -> Double.NaN } },
            (1000 to 1276248092) to CommandWrite("seatHeatPassenger") { raw -> when (raw) { 1, 2 -> 1.0; 0 -> 0.0; else -> Double.NaN } },
            (1000 to 1276252176) to CommandWrite("seatVentDriver", ::identity),
            (1000 to 1276252180) to CommandWrite("seatHeatDriver", ::identity),
            (1000 to 1276252184) to CommandWrite("seatVentPassenger", ::identity),
            (1000 to 1276252188) to CommandWrite("seatHeatPassenger", ::identity),
            // обогрев руля: командный адрес (1023) и fallback dev=1000 (тот же fid): 2=вкл, 1=выкл
            (1023 to 944767029) to CommandWrite("steeringHeat") { raw -> when (raw) { 2 -> 2.0; 1 -> 1.0; else -> Double.NaN } },
            (1000 to 944767029) to CommandWrite("steeringHeat") { raw -> when (raw) { 2 -> 2.0; 1 -> 1.0; else -> Double.NaN } },
            (1001 to 1125122064) to CommandWrite("seatVentDriver") { raw -> if (raw == 1) 1.0 else Double.NaN },
            (1001 to 1125122068) to CommandWrite("seatHeatDriver") { raw -> if (raw == 1) 1.0 else Double.NaN },
            (1001 to 1125122072) to CommandWrite("seatVentPassenger") { raw -> if (raw == 1) 1.0 else Double.NaN },
            (1001 to 1125122076) to CommandWrite("seatHeatPassenger") { raw -> if (raw == 1) 1.0 else Double.NaN },
            // люк: 1=открыть (100%), 2=закрыть (0%), 3=откинуть (25%), 4=стоп, 5=подъём (10%), 6=комфорт (80%)
            (1001 to 1125122056) to CommandWrite("sunroof") { raw -> when (raw) { 1 -> 100.0; 2 -> 0.0; 3 -> 25.0; 4 -> null; 5 -> 10.0; 6 -> 80.0; else -> Double.NaN } },
            // обдув лобового: 1=вкл, 0=выкл (AC_DEFROST_FRONT_STATE_SET; действие «Обдув лобового»)
            (1000 to 501219362) to CommandWrite("acDefrostFront") { raw -> when (raw) { 1 -> 1.0; 0 -> 0.0; else -> Double.NaN } },
            // багажник: SET_VOICE_CTRL_BACK_DOOR_SET (канал багажника): 1=открыть, 3=закрыть
            (1001 to 1125122080) to CommandWrite("trunk") { raw -> when (raw) { 1 -> 1.0; 3 -> 2.0; else -> Double.NaN } },
            // замки: 1=открыть (lockFL=открыт), 2=закрыть
            (1001 to 1276141590) to CommandWrite("lockFL") { raw -> when (raw) { 1 -> 1.0; 2 -> 2.0; else -> Double.NaN } },
            // передний багажник: 1=открыть, 3=закрыть
            (1001 to 1276182560) to CommandWrite("frontTrunk") { raw -> when (raw) { 1 -> 1.0; 3 -> 2.0; else -> Double.NaN } },
            // аварийка: 1=вкл (turnSignal=6), 0=выкл (turnSignal=1)
            (1004 to 871366669) to CommandWrite("turnSignal") { raw -> when (raw) { 1 -> 6.0; 0 -> 1.0; else -> Double.NaN } },
            // ДХО: 1=вкл, 2=выкл (командный адрес 1125122118; read-back drl — на 1231040528)
            (1004 to 1125122118) to CommandWrite("drl") { raw -> when (raw) { 1 -> 1.0; 2 -> 2.0; else -> Double.NaN } },
            // спойлер: авто-режим -> состояние 3 (перед/зад/авто)
            (1023 to 1276182596) to CommandWrite("spoiler") { raw -> if (raw == 1) 3.0 else Double.NaN },
            // режимы движения: 1=обычный 2=ECO 3=спорт 4=снег 5=песок 6=грязь 7=горы 8=скалы 21=умный
            (1023 to 1276260400) to CommandWrite("driveMode", ::identity),
        )

    }
}

/**
 * Follow-up writes keeping read-back twins in sync: the app's channels confirm execution by
 * READING a twin field (battery preheat status, steering wheel heat gear, drive mode target),
 * so every command landing on the primary field moves its twin too.
 */
private fun syncReadbackTwin(store: EmulatorValues, field: String, semantic: Double) {
    // канал прогрева батареи после записи перечитывает статус: вкл → heating (1), выкл → finished (2)
    if (field == "batteryPreheat") {
        store.set("batteryPreheatStatus", if (semantic == 1.0) 1.0 else 2.0)
    }
    // канал уровня руля подтверждает запись чтением гир-fid: текущий уровень = записанному
    if (field == "steeringHeatLevel") {
        store.set("steeringHeatGear", semantic)
    }
    // канал режимов движения подтверждает смену чтением цели: цель следует за командой
    if (field == "driveMode") {
        store.set("driveModeTarget", semantic)
    }
}

/**
 * The raw wire codec of the emulated car: semantic value ↔ autoservice reply word, the same
 * encodings [com.bydmate.app.data.nativestack.ParamDecoder] decodes. File-private: the model is
 * its only user.
 */
private object WireCodec {

    fun encodeRaw(entry: FidEntry, semantic: Double): Int = when (entry.transact) {
        TRANSACT_GET_FLOAT -> floatBits(semantic)
        else -> intRaw(entry, semantic)
    }

    fun decodeRaw(entry: FidEntry, raw: Int): Double = when (entry.decoder) {
        Decoder.INT_TEMP_C_OFS40 -> (raw - TEMP_OFFSET_40).toDouble()
        Decoder.INT_SCALED -> raw * entry.scale
        else -> raw.toDouble()
    }

    /** The int word of a getFloat reply: the IEEE-754 bits of the value. */
    private fun floatBits(value: Double): Int = value.toFloat().toRawBits()

    /**
     * The int word of a getInt reply: battery temps add the -40 CAN offset back, scaled fids
     * carry the reciprocal of their scale, everything else travels as the integer it decodes to.
     */
    private fun intRaw(entry: FidEntry, semantic: Double): Int = when (entry.decoder) {
        Decoder.INT_TEMP_C_OFS40 -> (semantic.toLong() + TEMP_OFFSET_40).toInt()
        Decoder.INT_SCALED -> (semantic / entry.scale).roundToLong().toInt()
        else -> semantic.roundToLong().toInt()
    }

    private const val TRANSACT_GET_FLOAT = 7
    private const val TEMP_OFFSET_40 = 40L
}
