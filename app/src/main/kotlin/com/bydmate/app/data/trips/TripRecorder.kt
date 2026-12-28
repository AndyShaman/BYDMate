package com.bydmate.app.data.trips

import com.bydmate.app.data.local.EnergyDataDeadDetector
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.TripEnergySanity
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.LastStateEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.DiParsData
import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.roundToLong

@Singleton
class TripRecorder @Inject @Suppress("LongParameterList") constructor( // injected dependencies + test clocks
    private val tripDao: TripDao,
    private val lastStateDao: LastStateDao,
    private val energyDataReader: EnergyDataReader,
    private val deadDetector: EnergyDataDeadDetector,
    private val batteryCapacityKwh: suspend () -> Double,
    private val now: () -> Long = { System.currentTimeMillis() },
    /** Car type; every DM-i branch below is behind HYBRID, EV and UNKNOWN take the old path. */
    private val kind: () -> VehicleKind = { VehicleKind.UNKNOWN },
    private val sohPercentProvider: suspend () -> Double? = { null },
    private val onTripSaved: () -> Unit = {},
) {
    // In-memory mirror of last_state.open_trip_*; rebuilt at cold-start from DAO.
    internal data class Open(
        val startTs: Long,
        val startSoc: Int?,
        val startMileage: Double?,
        val startTotalElec: Double? = null,
        /** Outside temperature when the trip opened, °C. */
        val startExteriorTemp: Int? = null,
        /** DM-i only: lifetime fuel counter at open, L. */
        val startFuelTotal: Double? = null,
        /** DM-i only: engine odometer at open, km. */
        val startMileageHev: Double? = null,
    )
    internal var open: Open? = null

    /** Lightweight in-memory snapshot of the currently running DRIVE leg for all cars
     *  (including passive energydata cars where [open] stays null). */
    internal data class LiveLeg(
        val startTs: Long,
        val startTotalElec: Double?,
        val observedEdge: Boolean = true,
    )

    @Volatile
    private var liveLeg: LiveLeg? = null

    private var sawIgnitionOff: Boolean = false

    internal fun currentLeg(): LiveLeg? =
        open?.let { LiveLeg(it.startTs, it.startTotalElec, observedEdge = true) } ?: liveLeg

    private val hybridEdge = HybridIgnitionEdge()
    /** DM-i: the trip's end edge, one ON tick with its time, counters and odometer. */
    private val endEdge = ReadableOnTick()

    private var lastPersistedOn: PersistedLastOn? = null
    private var wasHybridOn = false

    private var nullPowerStreak = 0
    private suspend fun ignitionOn(data: DiParsData): Boolean {
        if (kind() == VehicleKind.HYBRID) {
            val nowMs = now()
            val prevOn = wasHybridOn
            val on = hybridEdge.update(data, nowMs)
            wasHybridOn = on
            val isOnTick = on && hybridEdge.lastOnMs == nowMs
            endEdge.update(data, nowMs, isOnTick = isOnTick)
            lastPersistedOn = maybePersistHybridLastOn(
                lastStateDao, endEdge, lastPersistedOn, nowMs,
                isTransition = !prevOn && on, isOnTick = isOnTick,
            )
            return on
        }
        if (data.powerState != null) { nullPowerStreak = 0; return data.powerState == 2 }
        nullPowerStreak++
        val fallback = nullPowerStreak >= 5
        return fallback && (data.gear == 4 || ((data.speed ?: 0) > 0))
    }

    suspend fun consume(data: DiParsData) {
        val ignitionOn = ignitionOn(data)
        // Issue #63: feed the dead-leftover detector on every tick, even while passive —
        // it is the only component that can flip this device to native recording.
        deadDetector.onTick(ignitionOn, data.mileage)
        val confirmedOff = isConfirmedOff(data, ignitionOn, kind() == VehicleKind.HYBRID, nullPowerStreak)
        val openedNow = when {
            ignitionOn && liveLeg == null -> now().also {
                liveLeg = LiveLeg(it, data.totalElecConsumption, observedEdge = sawIgnitionOff)
            }
            confirmedOff -> {
                sawIgnitionOff = true
                liveLeg = null
                null
            }
            else -> null
        }
        val active = !energyDataReader.isAvailable() || deadDetector.isDead()
        if (!active) return  // passive on live energydata — never write trips or open-trip state

        val cur = open
        when {
            cur == null && ignitionOn -> openTrip(data, openedNow ?: now())
            cur != null && !ignitionOn -> close(cur, data)
        }
    }

    private suspend fun openTrip(data: DiParsData, startTs: Long) {
        val hybrid = kind() == VehicleKind.HYBRID
        val startFuel = if (hybrid) data.fuelTotalL else null
        val startHev = if (hybrid) data.mileageHevKm?.toDouble() else null
        open = Open(startTs, data.soc, data.mileage, data.totalElecConsumption, data.exteriorTemp, startFuel, startHev)
        Log.i(TAG, "trip open: ts=$startTs soc=${data.soc} ext_temp=${data.exteriorTemp}")
        // Spec §96-100: persist open trip to last_state so cold-start can resume.
        val updated = lastStateDao.openTrip(
            startTs = startTs,
            startSoc = data.soc,
            startMileage = data.mileage,
            startTotalElec = data.totalElecConsumption,
            startExteriorTemp = data.exteriorTemp,
            now = startTs,
        )
        if (updated == 0) {
            // Very-first-ever tick before the loop has written a snapshot: create the row
            // (snapshot columns default/NULL -- the loop's own write for this same tick
            // fills them in) then retry the trip-columns-only UPDATE, so this fallback
            // cannot clobber a snapshot written concurrently by SharedAdaptiveLoop.
            lastStateDao.insertSnapshotRowIfAbsent(
                ts = startTs, soc = null, mileage = null, totalElec = null,
                ignition = null, energydataAvailable = 0,
            )
            lastStateDao.openTrip(
                startTs = startTs,
                startSoc = data.soc,
                startMileage = data.mileage,
                startTotalElec = data.totalElecConsumption,
                startExteriorTemp = data.exteriorTemp,
                now = startTs,
            )
        }
        if (hybrid) lastStateDao.setOpenTripCounters(startFuel, startHev)
    }

    /**
     * BMS lifetime-consumption counter (0.1 kWh granularity) beats the integer SOC
     * delta (1% SOC = ~0.7 kWh quantum — issue #53: dashes on short trips, inflated
     * per-100km on others). Negative/zero delta (counter reset or unsupported fid)
     * falls back to the SOC estimate, and so does a delta no drive can reach: after a 12 V
     * power cut the counter can come back as a jump of the whole lifetime figure (#428,
     * 54300 kWh on a 0,2 km trip). Only the absolute ceiling applies here, never the per-100
     * one: hours parked with the heater on before a short drive are an honest high figure.
     * A DM-i hybrid gets no SOC estimate: the engine charges
     * the pack on the way, so a SOC delta is not what the trip drew (null instead).
     */
    @Suppress("LongParameterList") // start/end counter + SOC + pack capacity/SoH
    private fun computeKwh(
        startElec: Double?,
        endElec: Double?,
        startSoc: Int?,
        endSoc: Int?,
        cap: Double,
        sohPercent: Double?,
    ): Pair<Double?, String?> {
        if (startElec != null && endElec != null) {
            val elecDelta = endElec - startElec
            if (elecDelta > 0) {
                if (TripEnergySanity.isPlausible(elecDelta, tripKm = null)) {
                    return elecDelta to TripEnergySource.BMS_COUNTER
                }
                Log.w(TAG, "trip kwh implausible: elec=$startElec/$endElec delta=$elecDelta " +
                    "soc=$startSoc->$endSoc -> SOC estimate")
            }
        }
        if (kind() == VehicleKind.HYBRID) return null to null
        val est = TripEnergySanity.socEstimate(startSoc, endSoc, cap, sohPercent)
        return est to (if (est != null) TripEnergySource.SOC_ESTIMATE else null)
    }

    /**
     * Odometer delta of one trip, or null when the two readings cannot belong to the same
     * drive: the odometer scale changed under an open trip (the firmware catalog resolved
     * mid-session and moved the odometer fid) or the baseline came from a startup race.
     * The trip itself is still recorded, only the distance is dropped.
     */
    private fun plausibleDistance(start: Double?, end: Double?): Double? {
        if (start == null || end == null) return null
        val delta = (end - start).coerceAtLeast(0.0)
        if (delta > MAX_PLAUSIBLE_TRIP_KM) {
            Log.w(TAG, "trip distance implausible: start=$start end=$end delta=$delta → dropped")
            return null
        }
        return delta
    }

    /**
     * DM-i fuel columns of one trip from the counters at its two edges: raw readings as read,
     * litres only for a delta in [0, [MAX_TRIP_LITERS]], engine km only for a delta in
     * [0, distance + 1]. A missing edge leaves the derived value null. Not HYBRID: all null.
     */
    private fun fuelColumns(
        startFuel: Double?,
        endFuel: Double?,
        startHev: Double?,
        endHev: Double?,
        distanceKm: Double?,
    ): TripFuel {
        if (kind() != VehicleKind.HYBRID) return TripFuel()
        return TripFuel(
            fuelLiters = TripFuel.liters(startFuel, endFuel),
            hevKm = TripFuel.hevKm(startHev, endHev, distanceKm),
            fuelTotalStart = startFuel,
            fuelTotalEnd = endFuel,
            mileageHevStart = startHev,
            mileageHevEnd = endHev,
        )
    }

    private suspend fun close(open: Open, end: DiParsData) {
        val cap = batteryCapacityKwh()
        val soh = sohPercentProvider()
        // The end edge is one ON tick, whose time is also the trip's endTs: the confirming tick
        // comes OFF_AFTER_MS later, with the car off and its counters no longer the trip's.
        val edgeMs = endEdge.tickMs?.takeIf { it >= open.startTs }
        // DM-i: the confirming tick may carry no BMS counter any more; the edge's one is the trip's.
        val edgeElec = if (kind() == VehicleKind.HYBRID) edgeMs?.let { endEdge.totalElecConsumption } else null
        val endElec = end.totalElecConsumption ?: edgeElec
        val (kwh, energySource) = computeKwh(open.startTotalElec, endElec, open.startSoc, end.soc, cap, soh)
        val distance = plausibleDistance(open.startMileage, end.mileage)
        val per100 = if (kwh != null && distance != null && distance > 0) kwh / distance * 100.0 else null
        val (odoStart, odoEnd) = odometerPair(open.startMileage, end.mileage)
        val fuel = fuelColumns(
            open.startFuelTotal, edgeMs?.let { endEdge.fuelTotalL },
            open.startMileageHev, edgeMs?.let { endEdge.mileageHevKm }, distance,
        )
        tripDao.insert(
            TripEntity(
                startTs = open.startTs,
                // The hybrid edge drops OFF_AFTER_MS after the car stopped; the trip ends at the
                // last tick the car was on, not at the moment the silence was confirmed.
                endTs = if (kind() == VehicleKind.HYBRID) {
                    edgeMs ?: hybridEdge.lastOnMs.takeIf { it >= open.startTs } ?: now()  // resumed, no live tick
                } else {
                    now()
                },
                distanceKm = distance,
                kwhConsumed = kwh,
                kwhPer100km = per100,
                socStart = open.startSoc,
                socEnd = end.soc,
                exteriorTemp = open.startExteriorTemp,
                exteriorTempEnd = end.exteriorTemp,
                odometerStartKm = odoStart,
                odometerEndKm = odoEnd,
                source = TripSource.NATIVE_POLLING,
                fuelLiters = fuel.fuelLiters,
                hevKm = fuel.hevKm,
                fuelTotalStart = fuel.fuelTotalStart,
                fuelTotalEnd = fuel.fuelTotalEnd,
                mileageHevStart = fuel.mileageHevStart,
                mileageHevEnd = fuel.mileageHevEnd,
                energySource = energySource,
            )
        )
        onTripSaved()
        if (kind() == VehicleKind.HYBRID) {
            Log.i(TAG, "trip close fuel: l=${fuel.fuelLiters} hev=${fuel.hevKm} " +
                "total=${fuel.fuelTotalStart}/${fuel.fuelTotalEnd} hevOdo=${fuel.mileageHevStart}/${fuel.mileageHevEnd} " +
                "elec=${open.startTotalElec}/$endElec closeElec=${end.totalElecConsumption}")
        }
        Log.i(TAG, "trip close: km=$distance kwh=$kwh " +
            "ext_temp=${open.startExteriorTemp}/${end.exteriorTemp} odo=$odoStart/$odoEnd")
        this.open = null
        endEdge.clear()
        lastPersistedOn = null
        lastStateDao.clearOpenTrip()
    }

    /** Call once before subscribing to the loop. */
    suspend fun reconcileColdStart() {
        val state = lastStateDao.getCurrent() ?: return
        if (state.openTripId == null || state.tripStartTs == null) return
        val gap = now() - state.ts
        val active = !energyDataReader.isAvailable() || deadDetector.isDead()
        val staleGap = 5 * 60 * 1_000L
        if (gap < staleGap) {
            if (active) {
                open = Open(
                    state.tripStartTs, state.tripStartSoc, state.tripStartMileage,
                    state.tripStartTotalElec, state.tripStartExteriorTemp,
                    state.tripStartFuelTotal, state.tripStartMileageHev,
                )
                // The new edge starts off with an empty odometer window; without the seed the
                // first silent tick would close the trip that was running a moment ago.
                if (kind() == VehicleKind.HYBRID) {
                    wasHybridOn = true
                    lastPersistedOn = resumeHybrid(hybridEdge, endEdge, state, now())
                }
                Log.i(TAG, "trip resume (cold start): ts=${state.tripStartTs} ext_temp=${state.tripStartExteriorTemp}")
            }
            return
        }
        if (active) closeStaleColdStart(state, state.tripStartTs)
        lastStateDao.clearOpenTrip()
    }

    private suspend fun closeStaleColdStart(state: LastStateEntity, tripStartTs: Long) {
        val (kwh, energySource) = computeKwh(
            state.tripStartTotalElec, state.totalElec, state.tripStartSoc, state.soc,
            batteryCapacityKwh(), sohPercentProvider(),
        )
        val distance = plausibleDistance(state.tripStartMileage, state.mileage)
        val per100 = if (kwh != null && distance != null && distance > 0) kwh / distance * 100.0 else null
        val (odoStart, odoEnd) = odometerPair(state.tripStartMileage, state.mileage)
        // DM-i: the end edge is the last ON tick TripRecorder kept in last_state. One older than
        // the trip's start belongs to another trip: no end edge then, so no litres, never a guess.
        val lastOn = lastOnOfOpenTrip(state, kind() == VehicleKind.HYBRID)
        val fuel = fuelColumns(
            state.tripStartFuelTotal, lastOn?.onFuelTotal, state.tripStartMileageHev, lastOn?.onMileageHev, distance,
        )
        tripDao.insert(
            TripEntity(
                startTs = tripStartTs,
                endTs = lastOn?.onTs ?: state.ts,
                distanceKm = distance,
                kwhConsumed = kwh,
                kwhPer100km = per100,
                socStart = state.tripStartSoc,
                socEnd = state.soc,
                exteriorTemp = state.tripStartExteriorTemp,
                odometerStartKm = odoStart,
                odometerEndKm = odoEnd,
                source = TripSource.NATIVE_POLLING,
                fuelLiters = fuel.fuelLiters,
                hevKm = fuel.hevKm,
                fuelTotalStart = fuel.fuelTotalStart,
                fuelTotalEnd = fuel.fuelTotalEnd,
                mileageHevStart = fuel.mileageHevStart,
                mileageHevEnd = fuel.mileageHevEnd,
                energySource = energySource,
            )
        )
        onTripSaved()
        if (kind() == VehicleKind.HYBRID) {
            Log.i(TAG, "trip close fuel (cold start): onTs=${state.onTs} used=${lastOn != null} " +
                "l=${fuel.fuelLiters} hev=${fuel.hevKm} total=${fuel.fuelTotalStart}/${fuel.fuelTotalEnd}")
        }
        Log.i(TAG, "trip close (cold start): km=$distance " +
            "ext_temp=${state.tripStartExteriorTemp} odo=$odoStart/$odoEnd")
    }

    internal companion object {
        private const val TAG = "TripRecorder"
        /** Min interval between persisted DM-i setLastOn writes while driving. */
        const val SET_LAST_ON_INTERVAL_MS = 15_000L
    }
}

/** Upper bound of a single trip's distance; above it the odometer delta is a
 *  scale change or a bad baseline, not a drive. */
private const val MAX_PLAUSIBLE_TRIP_KM = 1500.0

/** Startup guard: the odometer fid reads 0 before the car reports it. */
private const val MIN_VALID_ODOMETER_KM = 1.0

/**
 * Odometer at both ends of a trip, rounded to 0.1 km. A reading under 1 km is the startup
 * zero, not the odometer; a pair further apart than a plausible drive belongs to two
 * different odometer scales, so neither end is trusted.
 */
private fun odometerPair(start: Double?, end: Double?): Pair<Double?, Double?> {
    val s = start?.takeIf { it >= MIN_VALID_ODOMETER_KM }
    val e = end?.takeIf { it >= MIN_VALID_ODOMETER_KM }
    if (s != null && e != null && abs(e - s) > MAX_PLAUSIBLE_TRIP_KM) return null to null
    return s?.let(::round1) to e?.let(::round1)
}

/** DM-i: [state] when its last ON tick belongs to the open trip; null on another car or for an older tick. */
private fun lastOnOfOpenTrip(state: LastStateEntity, hybrid: Boolean): LastStateEntity? =
    state.takeIf { hybrid && it.onTs != null && it.tripStartTs != null && it.onTs >= it.tripStartTs }

private fun round1(v: Double): Double = (v * 10.0).roundToLong() / 10.0


private data class PersistedLastOn(
    val writeMs: Long,
    val edgeMs: Long,
    val fuelTotalL: Double?,
    val mileageHevKm: Double?,
    val odometerKm: Double?,
) {
    fun matches(edge: ReadableOnTick, currentEdgeMs: Long): Boolean =
        edgeMs == currentEdgeMs &&
            fuelTotalL == edge.fuelTotalL &&
            mileageHevKm == edge.mileageHevKm &&
            odometerKm == edge.odometerKm
}

/**
 * DM-i: persists [endEdge] to `last_state` on the first ON tick / ignition transition, every
 * [TripRecorder.SET_LAST_ON_INTERVAL_MS] while the car stays ON (even if counters are stationary,
 * so a sudden power cut while idling still has a fresh `onTs`), and immediately on the first
 * non-ON tick when any timestamp or counter update is unpersisted. Subsequent silent OFF ticks
 * with unchanged [endEdge] perform zero writes.
 */
@Suppress("LongParameterList") // DAO + edge + cache + clock + edge flags
private suspend fun maybePersistHybridLastOn(
    lastStateDao: LastStateDao,
    endEdge: ReadableOnTick,
    prev: PersistedLastOn?,
    nowMs: Long,
    isTransition: Boolean,
    isOnTick: Boolean,
): PersistedLastOn? {
    val edgeMs = endEdge.tickMs ?: return prev
    if (prev != null && prev.matches(endEdge, edgeMs)) return prev
    val shouldWrite = when {
        prev == null || isTransition -> true
        !isOnTick -> true
        else -> nowMs - prev.writeMs !in 0L until TripRecorder.SET_LAST_ON_INTERVAL_MS
    }
    if (!shouldWrite) return prev
    com.bydmate.app.diagnostics.PerfMetrics.recordSqlWrite()
    lastStateDao.setLastOn(edgeMs, endEdge.fuelTotalL, endEdge.mileageHevKm, endEdge.odometerKm)
    return PersistedLastOn(nowMs, edgeMs, endEdge.fuelTotalL, endEdge.mileageHevKm, endEdge.odometerKm)
}

/**
 * DM-i resume after a process restart. The trip was running when the old process died: the
 * ignition edge starts on, so the OFF silence counts from [nowMs] instead of closing the trip on
 * the first tick. The end edge the old process saved comes back too: silent ticks alone then
 * close the trip at that tick with its litres instead of with none.
 */
private fun resumeHybrid(
    edge: HybridIgnitionEdge,
    endEdge: ReadableOnTick,
    state: LastStateEntity,
    nowMs: Long,
): PersistedLastOn? {
    edge.seedOn(nowMs)
    val saved = lastOnOfOpenTrip(state, hybrid = true) ?: return null
    val onTs = saved.onTs ?: return null
    endEdge.seed(onTs, saved.onFuelTotal, saved.onMileageHev, saved.onMileage)
    return PersistedLastOn(onTs, onTs, saved.onFuelTotal, saved.onMileageHev, saved.onMileage)
}

/** Distinguishes an unread/cold `powerState == null` or moving tick from a confirmed ACC/OFF state. */
private fun isConfirmedOff(
    data: DiParsData,
    ignitionOn: Boolean,
    hybrid: Boolean,
    nullPowerStreak: Int,
): Boolean {
    if (ignitionOn) return false
    if ((data.speed ?: 0) > 0 || data.gear == 4) return false
    return if (hybrid) {
        data.powerState != null && (data.engineRpm == null || data.engineRpm <= 0)
    } else {
        data.powerState != null || nullPowerStreak >= 5
    }
}
