package com.bydmate.app.domain.calculator

import android.util.Log
import com.bydmate.app.data.repository.SettingsRepository
import javax.inject.Singleton

/** Test-friendly seam: production binding is RangeAvgSource. */
interface ConsumptionAvgSource {
    suspend fun recentAvgConsumption(): Double = recentAvgConsumption(null)
    suspend fun recentAvgConsumption(exteriorTempC: Int?): Double = recentAvgConsumption()
}

/**
 * Intermediate values produced by the range estimation.
 *
 *   rangeKm       = remainingKwh / avgKwhPer100 * 100
 *   remainingKwh  = SOC * capacityKwh / 100 - carryOver
 */
data class RangeEstimate(
    val rangeKm: Double,
    val avgKwhPer100: Double,
    val capacityKwh: Double,
    val remainingKwh: Double,
)

@Singleton
@Suppress("LongParameterList") // injected providers + test seams
class RangeCalculator(
    private val buffer: ConsumptionAvgSource,
    private val capacityProvider: suspend () -> Double,
    private val socInterpolator: SocInterpolator,
    private val manualCalculator: ManualRangeCalculator = ManualRangeCalculator(),
    private val methodProvider: suspend () -> String = { SettingsRepository.RANGE_CALC_AUTO },
    private val manualTableProvider: suspend () -> List<SettingsRepository.ManualRangePoint> = { emptyList() },
    private val effectiveCapacityProvider: suspend (nominalCapacityKwh: Double) -> Double = { it },
) {
    /**
     * Returns full estimation breakdown, or null when inputs are insufficient.
     *
     * When SettingsRepository.KEY_RANGE_CALC_METHOD is "manual", delegates to
     * [ManualRangeCalculator] (a user-edited temperature table) instead of the
     * historical/live consumption blend below. [batteryTempC] is only consulted
     * in that mode, and the table can only be applied when it is known: without a
     * battery temperature (or with a table the manual calculator rejects) we fall
     * back to the automatic estimate silently rather than guessing a temperature.
     *
     *   remaining_kwh = SOC * cap / 100 - socInterpolator.carryOver(totalElec, soc)
     *   range_km      = remaining_kwh / recent_avg * 100
     */
    suspend fun estimateDetailed(
        soc: Int?,
        totalElecKwh: Double?,
        batteryTempC: Int? = null,
        exteriorTempC: Int? = null,
    ): RangeEstimate? {
        if (methodProvider() == SettingsRepository.RANGE_CALC_MANUAL && batteryTempC != null) {
            manualCalculator.estimateDetailed(
                soc = soc,
                temperatureC = batteryTempC,
                table = manualTableProvider(),
                fallbackCapacityKwh = capacityProvider(),
            )?.let { return it }
        }
        return estimateAuto(soc, totalElecKwh, exteriorTempC)
    }

    private suspend fun estimateAuto(
        soc: Int?,
        totalElecKwh: Double?,
        exteriorTempC: Int?,
    ): RangeEstimate? {
        if (soc == null || soc !in 1..100) return null
        val nominalCap = capacityProvider()
        // Capacity is a free-form user setting: outside the sane EV range it is a
        // typo, not a battery (also rejects NaN/Infinity via the range check).
        if (nominalCap !in CAPACITY_SANE_KWH) return null
        val cap = effectiveCapacityProvider(nominalCap)
        if (!cap.isFinite() || cap <= 0.0) return null
        val avg = buffer.recentAvgConsumption(exteriorTempC)
        if (!avg.isFinite() || avg <= 0.0) return null
        val carry = saneCarryOver(totalElecKwh, soc, cap) ?: return null
        val remainingKwh = (soc / 100.0) * cap - carry
        if (!remainingKwh.isFinite() || remainingKwh <= 0.0) return null
        val rangeKm = remainingKwh / avg * 100.0
        if (!rangeKm.isFinite()) return null
        return RangeEstimate(
            rangeKm = rangeKm,
            avgKwhPer100 = avg,
            capacityKwh = cap,
            remainingKwh = remainingKwh,
        )
    }

    private fun saneCarryOver(totalElecKwh: Double?, soc: Int, cap: Double): Double? {
        val carry = socInterpolator.carryOver(totalElecKwh, soc)
        if (!carry.isFinite()) return null
        // carry is the energy spent since the last 1% SOC step, so it cannot sanely exceed a
        // few percent of capacity. A single odometer/counter glitch can otherwise hand back
        // carry close to the full capacity, zeroing remainingKwh on an otherwise normal drive.
        if (carry > cap * CARRY_SANE_FRACTION) {
            Log.w(TAG, "carryOver=$carry exceeds sane bound (cap=$cap); treating as 0")
            return 0.0
        }
        return carry
    }

    /** Returns estimated range in km, or null when inputs are insufficient. */
    suspend fun estimate(
        soc: Int?,
        totalElecKwh: Double?,
        batteryTempC: Int? = null,
        exteriorTempC: Int? = null,
    ): Double? = estimateDetailed(soc, totalElecKwh, batteryTempC, exteriorTempC)?.rangeKm

    companion object {
        private const val TAG = "RangeCalculator"

        /** Plausible EV battery capacity bounds for the user-entered setting, kWh. */
        val CAPACITY_SANE_KWH = 1.0..1000.0

        /** carryOver above this fraction of capacity is a counter glitch, not real energy spent
         *  since the last SOC step (~1% of capacity, plus headroom). */
        const val CARRY_SANE_FRACTION = 0.03
    }
}
