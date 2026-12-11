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
class EmulatorCarModel {

    /** The semantic store; writes land here, reads come back from here. */
    private val store = EmulatorValues(INITIAL_VALUES)

    /** (device, fid) → entry, over every READ address the app knows, hybrid included, plus the
     *  emulator-only fields (wiper service read-back, cabin lights on their SET addresses). */
    private val byAddress: Map<Pair<Int, Int>, FidEntry> =
        (FidMap.all + FidMap.hybrid + WIPER_SERVICE_ENTRY + INTERIOR_LIGHT_ENTRY + AMBIENT_LIGHT_ENTRY)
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
        return encodeRaw(entry, store.get(entry.field))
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
        val entry = byAddress[dev to fid] ?: WRITE_ALIASES[dev to fid] ?: return CommandResult.UNKNOWN_FIELD
        if (entry.field !in WRITABLE_FIELDS) return CommandResult.REFUSED
        if (commandPolicy?.invoke(dev, fid, raw) == false) return CommandResult.REFUSED
        val semantic = decodeRaw(entry, raw)
        val previous = store.get(entry.field)
        store.set(entry.field, semantic)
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

    private fun encodeRaw(entry: FidEntry, semantic: Double): Int = WireCodec.encodeRaw(entry, semantic)

    /** The inverse of [encodeRaw] for getInt fields; float fields never accept writes. */
    private fun decodeRaw(entry: FidEntry, raw: Int): Double = WireCodec.decodeRaw(entry, raw)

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
            "workMode" to 0.0,
            "powerState" to POWER_STATE_ON,
            "cruiseMode" to 2.0,
            // Climate extras + seats
            "acDefrostFront" to 0.0,
            "acWindMode" to 0.0,
            "acCtrlMode" to 0.0,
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
            WIPER_SERVICE_DEV,
            WIPER_SERVICE_STATE_FID,
            5,
            Decoder.INT_ENUM,
            symbol = "SET_FRONT_WINDSCREEN_WIPER_OVERHAUL_STATE",
        )
        private const val WIPER_SERVICE_DEV = 1023
        private const val WIPER_SERVICE_STATE_FID = 1196425244
        private const val WIPER_SERVICE_SET_FID = 1330642972

        /** Write addresses that resolve to their read-back twin's field (wiper service SET). */
        private val WRITE_ALIASES: Map<Pair<Int, Int>, FidEntry> = mapOf(
            (WIPER_SERVICE_DEV to WIPER_SERVICE_SET_FID) to WIPER_SERVICE_ENTRY,
        )

        /**
         * Emulator-only fields: cabin lights of the same dev=1023 carve-out family
         * (WriteAllowlist, live-validated on leopard3 2026-05-29; CommandTranslator
         * interior_light_on/off and ambient_light_on/off). The плафон writes raw 1=off 2=on;
         * the ambient lamp is the brightness word with the app's +1 shift: raw 1 = off
         * (level 0), 2..5 = levels 1..4. Both entries sit on the SET addresses themselves —
         * FidMap has no STATE read-back for them, so write and pseudo-read share the address.
         */
        private val INTERIOR_LIGHT_ENTRY = FidEntry(
            "interiorLight",
            CABIN_LIGHT_DEV,
            INTERIOR_LIGHT_SET_FID,
            5,
            Decoder.INT_ENUM,
            symbol = "SET_INSIDE_LIGHT_STATE_SET",
        )
        private val AMBIENT_LIGHT_ENTRY = FidEntry(
            "ambientLight",
            CABIN_LIGHT_DEV,
            AMBIENT_LIGHT_SET_FID,
            5,
            Decoder.INT_RAW,
            symbol = "SET_INTERIOR_ATMOSPHERE_LAMP_BRIGHTNESS_SET",
        )
        private const val CABIN_LIGHT_DEV = 1023
        private const val INTERIOR_LIGHT_SET_FID = 1330643002
        private const val AMBIENT_LIGHT_SET_FID = 1069547536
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
