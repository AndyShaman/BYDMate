package com.bydmate.app.data.nativestack

import java.util.concurrent.atomic.AtomicBoolean

/**
 * #536: On DM 4.0 / DM 5.0 hybrids (Tang L DM-p, Leopard Titanium 7 DMO, Qin L DM-i), the EV
 * motor/inverter GB FIDs (dev 1039) return -40 or stale garbage while the `_DM40_464` family
 * carries live temperatures. Once a hybrid poll reads any in-range `_DM40_464` temperature, the
 * whole 4-field family switches to `_DM40_464` for the rest of the process and EV push updates for
 * those fields are suppressed.
 */
object HybridMotorTemps {

    /** EV snapshot fields replaced as a whole family once [dm40Active] is latched. */
    val EV_FIELDS: Set<String> = setOf(
        "motorTempFront",
        "motorTempRear",
        "inverterTempFront",
        "inverterTempRear",
    )

    /** DM 4.0 / DM 5.0 hybrid-only fields appended to [FidMap.hybrid]. */
    val DM40_FIELDS: Set<String> = setOf(
        "motorTempFrontDm40",
        "motorTempRearDm40",
        "inverterTempFrontDm40",
        "inverterTempRearDm40",
    )

    private val active = AtomicBoolean(false)

    /** Process-wide latch set once a confirmed hybrid poll reads a live `_DM40_464` temp. */
    val dm40Active: Boolean
        get() = active.get()

    /** Selected temperatures for one snapshot after whole-family DM40/EV resolution. */
    internal data class Selection(
        val motorTempFront: Int?,
        val motorTempRear: Int?,
        val inverterTempFront: Int?,
        val inverterTempRear: Int?,
    ) {
        val hasAny: Boolean
            get() = motorTempFront != null ||
                motorTempRear != null ||
                inverterTempFront != null ||
                inverterTempRear != null
    }

    /** Latches [dm40Active] and returns true only on the false -> true transition. */
    internal fun activate(): Boolean = active.compareAndSet(false, true)

    internal fun reset() {
        active.set(false)
    }

    /**
     * Picks either the whole `_DM40_464` family or the whole EV family for a poll snapshot.
     *
     * Non-hybrid fetches — including an in-flight `HYBRID` poll whose `VehicleKindMonitor`
     * switched to `EV` before snapshot assembly — always use the EV family and, when
     * [rememberSticky] is true, clear [dm40Active] so a `HYBRID -> EV` transition resumes EV
     * motor/inverter push updates. On a confirmed hybrid fetch, any in-range `_DM40_464` reading
     * switches all four fields to `_DM40_464` and (when [rememberSticky] is true) latches
     * [dm40Active] with a Dekker-style post-latch [isHybridNow] check against `VehicleKindMonitor`
     * (which writes `_kind.value = EV` before calling [reset]), eliminating even a multi-threaded
     * preemption window between the two. Shadow snapshots (`rememberSticky = false` in VALIDATING)
     * never mutate the latch.
     */
    internal fun select(
        decoded: Map<String, Any?>,
        rememberSticky: Boolean,
        isHybridNow: () -> Boolean,
    ): Selection {
        val isHybrid = isHybridNow() && DM40_FIELDS.any { it in decoded }
        if (!isHybrid) {
            if (rememberSticky) reset()
            return evSelection(decoded)
        }
        val dm40 = dm40Selection(decoded)
        val hasLiveDm40 = dm40.hasAny
        if (rememberSticky && hasLiveDm40) {
            val transitioned = activate()
            // Dekker-style post-latch check: VehicleKindMonitor writes _kind.value = EV
            // before calling reset(), so observing !isHybridNow() here undoes any late latch.
            if (!isHybridNow()) {
                reset()
                return evSelection(decoded)
            }
            if (transitioned) logDm40Activated(dm40)
        }
        if (hasLiveDm40 || dm40Active) {
            if (isHybridNow()) return dm40
            if (rememberSticky) reset()
        }
        return evSelection(decoded)
    }

    private fun dm40Selection(decoded: Map<String, Any?>): Selection = Selection(
        motorTempFront = guardTemp(decoded, "motorTempFrontDm40", "motorTempFront"),
        motorTempRear = guardTemp(decoded, "motorTempRearDm40", "motorTempRear"),
        inverterTempFront = guardTemp(decoded, "inverterTempFrontDm40", "inverterTempFront"),
        inverterTempRear = guardTemp(decoded, "inverterTempRearDm40", "inverterTempRear"),
    )

    private fun evSelection(decoded: Map<String, Any?>): Selection = Selection(
        motorTempFront = guardTemp(decoded, "motorTempFront", "motorTempFront"),
        motorTempRear = guardTemp(decoded, "motorTempRear", "motorTempRear"),
        inverterTempFront = guardTemp(decoded, "inverterTempFront", "inverterTempFront"),
        inverterTempRear = guardTemp(decoded, "inverterTempRear", "inverterTempRear"),
    )

    private fun logDm40Activated(dm40: Selection) {
        android.util.Log.i(
            "NativeParsReader",
            "hybrid motor/inverter temps switched to _DM40_464 " +
                "(mF=${dm40.motorTempFront} mR=${dm40.motorTempRear} " +
                "iF=${dm40.inverterTempFront} iR=${dm40.inverterTempRear})",
        )
    }

    private fun guardTemp(decoded: Map<String, Any?>, decodedKey: String, guardField: String): Int? =
        (decoded[decodedKey] as? Int)?.let { FieldGuards.int(guardField, it) }
}
