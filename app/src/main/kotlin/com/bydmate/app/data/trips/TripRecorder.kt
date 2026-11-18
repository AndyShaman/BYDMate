package com.bydmate.app.data.trips

import com.bydmate.app.data.local.EnergyDataDeadDetector
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.LastStateEntity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.DiParsData
import android.util.Log
import com.bydmate.app.data.usage.UsageLegIdentity
import kotlinx.coroutines.CancellationException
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
    private val writeHybridTrip: suspend (TripEntity) -> Long = { tripDao.insert(it) },
) {
    interface UsageHooks {
        suspend fun open(startMs: Long, resumed: Boolean): UsageLegIdentity?
        suspend fun close(startMs: Long, endMs: Long)
        suspend fun sourceChanged(startMs: Long, endMs: Long) = close(startMs, endMs)
        suspend fun abandon(startMs: Long) = Unit
        suspend fun prior(startMs: Long): UsageLegIdentity? = null
    }

    enum class Source { NATIVE, PASSIVE }

    /** Result of the most recent hybrid ignition observation, including passive source ticks. */
    val hybridFreshOnEvidence: Boolean get() = hybridEdge.freshOnEvidence
    var hybridIgnitionOn: Boolean = false
        private set
    var hybridLastOnMs: Long? = null
        private set
    var hybridLastNativeEndMs: Long? = null
        private set

    private suspend fun <T> usage(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "usage callback failed", e)
        null
    }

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
        var usageIdentity: UsageLegIdentity? = null,
        var resumed: Boolean = false,
    )
    internal var open: Open? = null

    private var lastNativeData: DiParsData? = null
    private var resumedState: LastStateEntity? = null
    private data class NativeEdge(val time: Long?, val fuel: Double?, val hev: Double?, val totalElec: Double?, val soc: Int?)
    private var lastNativeEdge: NativeEdge? = null
    private val hybridEdge = HybridIgnitionEdge()
    /** DM-i: the trip's end edge, one ON tick with its time, counters and odometer. */
    private val endEdge = ReadableOnTick()

    private var nullPowerStreak = 0
    private suspend fun ignitionOn(data: DiParsData): Boolean {
        if (kind() == VehicleKind.HYBRID) {
            val nowMs = now()
            val on = hybridEdge.update(data, nowMs)
            if (endEdge.update(data, nowMs, isOnTick = hybridEdge.freshOnEvidence)) {
                // Kept in last_state too, where the next cold start finds the trip's end edge.
                lastStateDao.setLastOn(nowMs, endEdge.fuelTotalL, endEdge.mileageHevKm, endEdge.odometerKm, endEdge.totalElec, endEdge.soc)
            }
            return on
        }
        if (data.powerState != null) { nullPowerStreak = 0; return data.powerState == 2 }
        nullPowerStreak++
        val fallback = nullPowerStreak >= 5
        return fallback && (data.gear == 4 || ((data.speed ?: 0) > 0))
    }

    suspend fun consume(data: DiParsData, hooks: UsageHooks? = null): Source {
        val previousNativeEdge = lastNativeEdge
        hybridLastNativeEndMs = null
        val ignitionOn = ignitionOn(data)
        if (kind() == VehicleKind.HYBRID) {
            hybridIgnitionOn = ignitionOn
            hybridLastOnMs = hybridEdge.lastOnMs.takeIf { it > 0 }
        }
        // Issue #63: feed the dead-leftover detector on every tick, even while passive —
        // it is the only component that can flip this device to native recording.
        deadDetector.onTick(ignitionOn, data.mileage)
        val active = !energyDataReader.isAvailable() || deadDetector.isDead()
        if (!active) {
            // A native row cannot own observations from a later passive source.
            val cur = open
            val saved = resumedState
            val previous = lastNativeData ?: saved?.let {
                data.copy(soc = it.soc, mileage = it.mileage, totalElecConsumption = it.totalElec, exteriorTemp = null)
            }
            if (hooks != null && kind() == VehicleKind.HYBRID && cur != null && previous != null) {
                if (cur.usageIdentity == null) cur.usageIdentity = usage { hooks.open(cur.startTs, cur.resumed) }
                val edgeTime = previousNativeEdge?.time
                if (edgeTime != null && edgeTime >= cur.startTs) {
                    close(cur, previous, hooks, previousNativeEdge)
                } else {
                    usage { hooks.abandon(cur.startTs) }
                    open = null
                    endEdge.clear()
                    lastStateDao.clearOpenTrip()
                }
                resumedState = null
            }
            lastNativeData = null
            lastNativeEdge = null
            return Source.PASSIVE
        }

        lastNativeData = data
        resumedState = null
        lastNativeEdge = NativeEdge(endEdge.tickMs, endEdge.fuelTotalL, endEdge.mileageHevKm, endEdge.totalElec, endEdge.soc)
        val cur = open
        if (cur != null && cur.usageIdentity == null && hooks != null) {
            cur.usageIdentity = usage { hooks.open(cur.startTs, cur.resumed) }
        }
        when {
            cur == null && ignitionOn -> openTrip(data, hooks)
            cur != null && !ignitionOn -> close(cur, data, hooks)
        }
        return Source.NATIVE
    }

    private suspend fun openTrip(data: DiParsData, hooks: UsageHooks?) {
        val startTs = now()
        val hybrid = kind() == VehicleKind.HYBRID
        val startFuel = if (hybrid) data.fuelTotalL else null
        val startHev = if (hybrid) data.mileageHevKm?.toDouble() else null
        open = Open(startTs, data.soc, data.mileage, data.totalElecConsumption, data.exteriorTemp, startFuel, startHev, resumed = hybrid && hooks == null)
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
            if (hybrid && endEdge.tickMs == startTs) {
                lastStateDao.setLastOn(startTs, endEdge.fuelTotalL, endEdge.mileageHevKm, endEdge.odometerKm, endEdge.totalElec, endEdge.soc)
            }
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
        if (hooks != null) open?.let { it.usageIdentity = usage { hooks.open(startTs, false) } }
    }

    /**
     * BMS lifetime-consumption counter (0.1 kWh granularity) beats the integer SOC
     * delta (1% SOC = ~0.7 kWh quantum — issue #53: dashes on short trips, inflated
     * per-100km on others). Negative/zero delta (counter reset or unsupported fid)
     * falls back to the SOC estimate. A DM-i hybrid gets no SOC estimate: the engine charges
     * the pack on the way, so a SOC delta is not what the trip drew (null instead).
     */
    private fun computeKwh(startElec: Double?, endElec: Double?, startSoc: Int?, endSoc: Int?, cap: Double): Double? {
        if (startElec != null && endElec != null) {
            val elecDelta = endElec - startElec
            if (elecDelta > 0) return elecDelta
        }
        if (kind() == VehicleKind.HYBRID) return null
        val socDelta = (startSoc ?: 0) - (endSoc ?: 0)
        return if (socDelta > 0) socDelta / 100.0 * cap else null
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

    private fun round1(v: Double): Double = (v * 10.0).roundToLong() / 10.0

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

    private suspend fun close(open: Open, end: DiParsData, hooks: UsageHooks?, sourceSwitchEdge: NativeEdge? = null) {
        val cap = batteryCapacityKwh()
        val hybrid = kind() == VehicleKind.HYBRID
        val validEdge = (sourceSwitchEdge?.time ?: endEdge.tickMs)?.let { it >= open.startTs } == true
        val endElec = if (hybrid) { if (validEdge) (sourceSwitchEdge?.totalElec ?: if (sourceSwitchEdge == null) endEdge.totalElec else null) else null } else end.totalElecConsumption
        val endSoc = if (hybrid) { if (validEdge) (sourceSwitchEdge?.soc ?: if (sourceSwitchEdge == null) endEdge.soc else null) else null } else end.soc
        val kwh = computeKwh(open.startTotalElec, endElec, open.startSoc, endSoc, cap)
        val distance = plausibleDistance(open.startMileage, end.mileage)
        val per100 = if (kwh != null && distance != null && distance > 0) kwh / distance * 100.0 else null
        val (odoStart, odoEnd) = odometerPair(open.startMileage, end.mileage)
        // The end edge is one ON tick, whose time is also the trip's endTs: the confirming tick
        // comes OFF_AFTER_MS later, with the car off and its counters no longer the trip's.
        val edgeMs = (sourceSwitchEdge?.time ?: endEdge.tickMs)?.takeIf { it >= open.startTs }
        val fuel = fuelColumns(
            open.startFuelTotal, edgeMs?.let { if (sourceSwitchEdge != null) sourceSwitchEdge.fuel else endEdge.fuelTotalL },
            open.startMileageHev, edgeMs?.let { if (sourceSwitchEdge != null) sourceSwitchEdge.hev else endEdge.mileageHevKm }, distance,
        )
        val endTs = if (kind() == VehicleKind.HYBRID) {
            edgeMs ?: hybridEdge.lastOnMs.takeIf { it >= open.startTs } ?: now()
        } else now()
        if (kind() == VehicleKind.HYBRID) {
            hybridLastNativeEndMs = edgeMs ?: hybridEdge.lastOnMs.takeIf { it >= open.startTs }
        }
        if (hooks != null) usage {
            if (sourceSwitchEdge != null) hooks.sourceChanged(open.startTs, endTs) else hooks.close(open.startTs, endTs)
        }
        insertFinalized(
            TripEntity(
                startTs = open.startTs,
                // The hybrid edge drops OFF_AFTER_MS after the car stopped; the trip ends at the
                // last tick the car was on, not at the moment the silence was confirmed.
                endTs = endTs,
                usageDriveId = open.usageIdentity?.driveId,
                usageLegId = open.usageIdentity?.legId,
                distanceKm = distance,
                kwhConsumed = kwh,
                kwhPer100km = per100,
                socStart = open.startSoc,
                socEnd = endSoc,
                exteriorTemp = open.startExteriorTemp,
                exteriorTempEnd = end.exteriorTemp,
                odometerStartKm = odoStart,
                odometerEndKm = odoEnd,
                odometerStartProvenance = if (!hybrid) null else if (odoStart != null) "observed" else "missing",
                odometerEndProvenance = if (!hybrid) null else if (odoEnd == null) "missing" else if (sourceSwitchEdge == null && edgeMs != null && end.mileage == endEdge.odometerKm) "observed" else null,
                source = TripSource.NATIVE_POLLING,
                fuelLiters = fuel.fuelLiters,
                hevKm = fuel.hevKm,
                fuelTotalStart = fuel.fuelTotalStart,
                fuelTotalEnd = fuel.fuelTotalEnd,
                mileageHevStart = fuel.mileageHevStart,
                mileageHevEnd = fuel.mileageHevEnd,
            )
        )
        if (kind() == VehicleKind.HYBRID) {
            Log.i(TAG, "trip close fuel: l=${fuel.fuelLiters} hev=${fuel.hevKm} " +
                "total=${fuel.fuelTotalStart}/${fuel.fuelTotalEnd} hevOdo=${fuel.mileageHevStart}/${fuel.mileageHevEnd}")
        }
        Log.i(TAG, "trip close: km=$distance kwh=$kwh " +
            "ext_temp=${open.startExteriorTemp}/${end.exteriorTemp} odo=$odoStart/$odoEnd")
        this.open = null
        endEdge.clear()
        lastStateDao.clearOpenTrip()
    }

    private suspend fun insertFinalized(trip: TripEntity): Long =
        if (kind() == VehicleKind.HYBRID) writeHybridTrip(trip) else tripDao.insert(trip)

    /** Call once before subscribing to the loop. */
    suspend fun reconcileColdStart(hooks: UsageHooks? = null) {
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
                    resumed = true,
                )
                // The new edge starts off with an empty odometer window; without the seed the
                // first silent tick would close the trip that was running a moment ago.
                if (kind() == VehicleKind.HYBRID) {
                    resumeHybrid(hybridEdge, endEdge, state, now())
                    resumedState = state
                    lastNativeEdge = NativeEdge(endEdge.tickMs, endEdge.fuelTotalL, endEdge.mileageHevKm, endEdge.totalElec, endEdge.soc)
                }
                Log.i(TAG, "trip resume (cold start): ts=${state.tripStartTs} ext_temp=${state.tripStartExteriorTemp}")
            }
            return
        }
        if (active) {
            val lastOn = lastOnOfOpenTrip(state, kind() == VehicleKind.HYBRID)
            val coherentLatest = lastOn != null && state.ts == lastOn.onTs
            val endElec = if (kind() == VehicleKind.HYBRID) lastOn?.onTotalElec ?: state.totalElec.takeIf { coherentLatest } else state.totalElec
            val endSoc = if (kind() == VehicleKind.HYBRID) lastOn?.onSoc ?: state.soc.takeIf { coherentLatest } else state.soc
            val kwh = computeKwh(state.tripStartTotalElec, endElec, state.tripStartSoc, endSoc, batteryCapacityKwh())
            val distance = plausibleDistance(state.tripStartMileage, state.mileage)
            val per100 = if (kwh != null && distance != null && distance > 0) kwh / distance * 100.0 else null
            val (odoStart, odoEnd) = odometerPair(state.tripStartMileage, state.mileage)
            // DM-i: the end edge is the last ON tick TripRecorder kept in last_state. One older than
            // the trip's start belongs to another trip: no end edge then, so no litres, never a guess.
            val fuel = fuelColumns(
                state.tripStartFuelTotal, lastOn?.onFuelTotal, state.tripStartMileageHev, lastOn?.onMileageHev, distance,
            )
            val prior = hooks?.let { usage { it.prior(state.tripStartTs) } }
            insertFinalized(
                TripEntity(
                    startTs = state.tripStartTs,
                    usageDriveId = prior?.driveId,
                    usageLegId = prior?.legId,
                    endTs = lastOn?.onTs ?: state.ts,
                    distanceKm = distance,
                    kwhConsumed = kwh,
                    kwhPer100km = per100,
                    socStart = state.tripStartSoc,
                    socEnd = endSoc,
                    exteriorTemp = state.tripStartExteriorTemp,
                    odometerStartKm = odoStart,
                    odometerEndKm = odoEnd,
                    odometerStartProvenance = if (kind() != VehicleKind.HYBRID) null else if (odoStart != null) "observed" else "missing",
                    odometerEndProvenance = if (kind() != VehicleKind.HYBRID) null else if (odoEnd == null) "missing" else if (coherentLatest) "observed" else null,
                    source = TripSource.NATIVE_POLLING,
                    fuelLiters = fuel.fuelLiters,
                    hevKm = fuel.hevKm,
                    fuelTotalStart = fuel.fuelTotalStart,
                    fuelTotalEnd = fuel.fuelTotalEnd,
                    mileageHevStart = fuel.mileageHevStart,
                    mileageHevEnd = fuel.mileageHevEnd,
                )
            )
            if (kind() == VehicleKind.HYBRID) {
                Log.i(TAG, "trip close fuel (cold start): onTs=${state.onTs} used=${lastOn != null} " +
                    "l=${fuel.fuelLiters} hev=${fuel.hevKm} total=${fuel.fuelTotalStart}/${fuel.fuelTotalEnd}")
            }
            Log.i(TAG, "trip close (cold start): km=$distance " +
                "ext_temp=${state.tripStartExteriorTemp} odo=$odoStart/$odoEnd")
        }
        lastStateDao.clearOpenTrip()
    }

    private companion object {
        const val TAG = "TripRecorder"

        /** Upper bound of a single trip's distance; above it the odometer delta is a
         *  scale change or a bad baseline, not a drive. */
        const val MAX_PLAUSIBLE_TRIP_KM = 1500.0

        /** Startup guard: the odometer fid reads 0 before the car reports it. */
        const val MIN_VALID_ODOMETER_KM = 1.0
    }
}

/** DM-i: [state] when its last ON tick belongs to the open trip; null on another car or for an older tick. */
private fun lastOnOfOpenTrip(state: LastStateEntity, hybrid: Boolean): LastStateEntity? =
    state.takeIf { hybrid && it.onTs != null && it.tripStartTs != null && it.onTs >= it.tripStartTs }


/**
 * DM-i resume after a process restart. The trip was running when the old process died: the
 * ignition edge starts on, so the OFF silence counts from [nowMs] instead of closing the trip on
 * the first tick. The end edge the old process saved comes back too: silent ticks alone then
 * close the trip at that tick with its litres instead of with none.
 */
private fun resumeHybrid(edge: HybridIgnitionEdge, endEdge: ReadableOnTick, state: LastStateEntity, nowMs: Long) {
    edge.seedOn(nowMs)
    val saved = lastOnOfOpenTrip(state, hybrid = true) ?: return
    val onTs = saved.onTs ?: return
    endEdge.seed(onTs, saved.onFuelTotal, saved.onMileageHev, saved.onMileage, saved.onTotalElec ?: saved.totalElec.takeIf { saved.ts == onTs }, saved.onSoc ?: saved.soc.takeIf { saved.ts == onTs })
}
