package com.bydmate.app.domain.battery

import com.bydmate.app.data.vehicle.VehicleApi
import com.bydmate.app.data.repository.BatteryHealthRepository
import com.bydmate.app.data.repository.SettingsRepository
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Aggregated battery view: SoH and lifetime counters for Dashboard, the Tech panel,
 * Charges and the agent's vehicle state. Only `refresh()` (call-on-demand).
 */
data class BatteryState(
    val socNow: Float?,
    val sohPercent: Float?,
    val lifetimeKm: Float?,
    val lifetimeKwh: Float?,
    /** True when the autoservice client returned at least one real value. */
    val autoserviceAvailable: Boolean,
    /** Last positive BMS lifetime counter seen (this read or remembered from an earlier one). */
    val lifetimeKwhLastKnown: Float? = null,
) {
    /** The counter the full-cycle count uses: the live one, else the remembered one. */
    val lifetimeKwhForCycles: Float?
        get() = lifetimeKwh?.takeIf { it >= MIN_COUNTER_KWH } ?: lifetimeKwhLastKnown?.takeIf { it >= MIN_COUNTER_KWH }

    companion object {
        /** Below 1 kWh is not a lifetime counter: a link-error word read as a float is ~9e-41. */
        const val MIN_COUNTER_KWH = 1f
    }
}

@Singleton
class BatteryStateRepository @Inject constructor(
    private val vehicleApi: VehicleApi,
    private val batteryHealth: BatteryHealthRepository,
    private val settings: SettingsRepository,
) {
    @Volatile
    private var lastState: BatteryState? = null

    /** Last [BatteryState] produced by [refresh], or null before the first read. */
    fun cached(): BatteryState? = lastState

    suspend fun refresh(): BatteryState {
        if (!vehicleApi.isAvailable()) {
            return BatteryState(
                null, null, null, null, autoserviceAvailable = false,
                lifetimeKwhLastKnown = settings.getBmsLifetimeKwhLast(),
            ).also { lastState = it }
        }
        val r = vehicleApi.readBatterySnapshot()
            ?: return BatteryState(
                null, null, null, null, autoserviceAvailable = false,
                lifetimeKwhLastKnown = settings.getBmsLifetimeKwhLast(),
            ).also { lastState = it }

        val freshKwh = r.lifetimeKwh?.takeIf { it >= BatteryState.MIN_COUNTER_KWH }
        if (freshKwh != null) settings.setBmsLifetimeKwhLast(freshKwh)

        // The newest valid SoH, not the newest row: a daily 12 V row without SoH must not hide it.
        val sohFromSnapshot = batteryHealth.getLastSoh()?.toFloat()
        return BatteryState(
            socNow = r.socPercent,
            sohPercent = r.sohPercent ?: sohFromSnapshot,
            lifetimeKm = r.lifetimeMileageKm,
            lifetimeKwh = r.lifetimeKwh,
            autoserviceAvailable = true,
            lifetimeKwhLastKnown = freshKwh ?: settings.getBmsLifetimeKwhLast(),
        ).also { lastState = it }
    }
}
