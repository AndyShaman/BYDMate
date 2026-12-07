package com.bydmate.app.emulator

import com.bydmate.app.data.autoservice.AutoserviceClient
import com.bydmate.app.data.autoservice.BatteryReading
import com.bydmate.app.data.autoservice.ChargingReading
import com.bydmate.app.data.autoservice.SentinelDecoder
import com.bydmate.app.data.nativestack.FidAddresses

/**
 * The [AutoserviceClient] the emulator binds instead of [com.bydmate.app.data.autoservice.AutoserviceClientImpl]:
 * the real one reaches the car through on-device ADB (`service call autoservice`), which exists
 * on no tablet. The emulator answers the same small read surface from the shared
 * [EmulatorCarModel], so the battery/charging snapshots and the VehicleApi reads keep their
 * exact semantics — including the sentinel filtering the callers rely on.
 *
 * Bound once at graph build (AppModule); toggling emulation applies after an app restart, which
 * the settings row says.
 */
class EmulatorAutoservice(private val model: EmulatorCarModel) : AutoserviceClient {

    /** The car is always "there" in emulation — the probe callers gate their ticks on it. */
    override suspend fun isAvailable(): Boolean = true

    override suspend fun getInt(dev: Int, fid: Int): Int? =
        model.rawWord(dev, fid)?.let { SentinelDecoder.decodeInt(it) }

    /** No sentinel filtering, exactly like the real raw read: sentinels travel as themselves. */
    override suspend fun getIntRaw(dev: Int, fid: Int): Int? = model.rawWord(dev, fid)

    override suspend fun getFloat(dev: Int, fid: Int): Float? =
        model.rawWord(dev, fid)?.let { SentinelDecoder.parseFloatFromShellInt(it) }

    override suspend fun readBatterySnapshot(): BatteryReading? {
        val mileage = FidAddresses.of("mileage")
        suspend fun int(field: String): Int? = FidAddresses.of(field).let { getInt(it.device, it.fid) }
        suspend fun float(field: String): Float? = FidAddresses.of(field).let { getFloat(it.device, it.fid) }
        return BatteryReading(
            sohPercent = int("soh")?.toFloat(),
            socPercent = float("soc"),
            lifetimeKwh = float("totalElecConsumption"),
            lifetimeMileageKm = getInt(mileage.device, mileage.fid)
                ?.let { (it * FidAddresses.scale("mileage")).toFloat() },
            voltage12v = float("voltage12v"),
            readAtMs = System.currentTimeMillis(),
        )
    }

    override suspend fun readChargingSnapshot(): ChargingReading? {
        suspend fun int(field: String): Int? = FidAddresses.of(field).let { getInt(it.device, it.fid) }
        suspend fun float(field: String): Float? = FidAddresses.of(field).let { getFloat(it.device, it.fid) }
        return ChargingReading(
            gunConnectState = int("chargeGunState"),
            chargingType = int("chargingType"),
            chargeBatteryVoltV = int("chargeBatteryVolt"),
            batteryType = int("batteryType"),
            chargingCapacityKwh = float("chargingCapacity"),
            bmsState = int("bmsState"),
            readAtMs = System.currentTimeMillis(),
            chargerConnectState = int("chargerConnectState"),
            chargeConnectIndicator = int("chargeConnectIndicator"),
        )
    }
}
