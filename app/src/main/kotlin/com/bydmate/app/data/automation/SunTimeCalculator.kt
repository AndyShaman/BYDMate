package com.bydmate.app.data.automation

import android.location.Location
import androidx.annotation.VisibleForTesting
import org.shredzone.commons.suncalc.SunTimes
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

enum class TimeOfDay { DAY, NIGHT, DAWN, DUSK }

object SunTimeCalculator {

    // Within +/-45 minutes of sunrise -> dawn; within +/-45 minutes of sunset -> dusk.
    private const val TRANSITION_MINUTES = 45L
    private const val TRANSITION_MS = TRANSITION_MINUTES * 60_000L
    private const val SECONDS_PER_DAY = 86_400L
    private const val MILLIS_PER_SECOND = 1_000L
    private const val NANOS_PER_MILLI = 1_000_000L
    // 1/20 degree (~5.5 km latitude) spatial cache bucket.
    private const val GRID_SCALE = 20.0
    private const val CACHE_CAPACITY = 4

    private class SolarTimes(
        val riseMs: Long?,
        val setMs: Long?,
        val alwaysUp: Boolean,
        val alwaysDown: Boolean,
    )

    private class DayCacheEntry(
        val localDate: LocalDate,
        val zoneId: ZoneId,
        val latBucket: Int,
        val lonBucket: Int,
        val times: SolarTimes,
    ) {
        val epochDay: Long = localDate.toEpochDay()

        fun matches(localDate: LocalDate, zoneId: ZoneId, latBucket: Int, lonBucket: Int): Boolean =
            this.latBucket == latBucket &&
                this.lonBucket == lonBucket &&
                (this.zoneId === zoneId || this.zoneId == zoneId) &&
                (this.localDate === localDate || this.localDate == localDate)
    }

    private val cacheLock = Any()
    private val lru = arrayOfNulls<DayCacheEntry>(CACHE_CAPACITY)

    @Volatile
    private var lastEntry: DayCacheEntry? = null

    @VisibleForTesting
    internal val computeCount = AtomicInteger(0)

    @VisibleForTesting
    internal fun clearCache() {
        synchronized(cacheLock) {
            lru.fill(null)
            lastEntry = null
            computeCount.set(0)
        }
    }

    fun currentPhase(location: Location, now: ZonedDateTime = ZonedDateTime.now()): TimeOfDay {
        val localDate = now.toLocalDate()
        val zoneId = now.zone
        val latBucket = (location.latitude * GRID_SCALE).toInt()
        val lonBucket = (location.longitude * GRID_SCALE).toInt()

        val hot = lastEntry
        val entry = if (hot != null && hot.matches(localDate, zoneId, latBucket, lonBucket)) {
            hot
        } else {
            lookupOrCompute(location, now, localDate, latBucket, lonBucket)
        }

        val localTime = now.toLocalTime()
        val epochSec = entry.epochDay * SECONDS_PER_DAY + localTime.toSecondOfDay() - now.offset.totalSeconds
        val nowMs = epochSec * MILLIS_PER_SECOND + (localTime.nano / NANOS_PER_MILLI)
        return phaseFromTimes(entry.times, nowMs)
    }

    private fun phaseFromTimes(times: SolarTimes, nowMs: Long): TimeOfDay {
        val rise = times.riseMs
        val set = times.setMs
        if (rise != null && abs(nowMs - rise) < TRANSITION_MS) return TimeOfDay.DAWN
        if (set != null && abs(nowMs - set) < TRANSITION_MS) return TimeOfDay.DUSK
        if (times.alwaysUp) return TimeOfDay.DAY
        if (times.alwaysDown) return TimeOfDay.NIGHT
        return if (isSunAbove(rise, set, nowMs)) TimeOfDay.DAY else TimeOfDay.NIGHT
    }

    private fun isSunAbove(rise: Long?, set: Long?, nowMs: Long): Boolean = when {
        rise != null && set != null ->
            (rise < set && nowMs in rise..set) ||
                (rise > set && (nowMs >= rise || nowMs <= set))
        rise != null -> nowMs >= rise
        set != null -> nowMs <= set
        else -> false
    }

    private fun lookupOrCompute(
        location: Location,
        now: ZonedDateTime,
        localDate: LocalDate,
        latBucket: Int,
        lonBucket: Int,
    ): DayCacheEntry {
        val zoneId = now.zone
        findInLru(localDate, zoneId, latBucket, lonBucket)?.let { return it }

        val computed = computeDayEntry(location, localDate, zoneId, latBucket, lonBucket)
        synchronized(cacheLock) {
            for (i in 0 until CACHE_CAPACITY) {
                val existing = lru[i] ?: break
                if (existing.matches(localDate, zoneId, latBucket, lonBucket)) {
                    promoteToFront(i, existing)
                    lastEntry = existing
                    return existing
                }
            }
            for (i in CACHE_CAPACITY - 1 downTo 1) {
                lru[i] = lru[i - 1]
            }
            lru[0] = computed
            lastEntry = computed
        }
        return computed
    }

    private fun findInLru(localDate: LocalDate, zoneId: ZoneId, latBucket: Int, lonBucket: Int): DayCacheEntry? =
        synchronized(cacheLock) {
            for (i in 0 until CACHE_CAPACITY) {
                val candidate = lru[i] ?: break
                if (candidate.matches(localDate, zoneId, latBucket, lonBucket)) {
                    promoteToFront(i, candidate)
                    lastEntry = candidate
                    return@synchronized candidate
                }
            }
            null
        }

    private fun promoteToFront(index: Int, entry: DayCacheEntry) {
        for (i in index downTo 1) {
            lru[i] = lru[i - 1]
        }
        lru[0] = entry
    }

    private fun computeDayEntry(
        location: Location,
        localDate: LocalDate,
        zoneId: ZoneId,
        latBucket: Int,
        lonBucket: Int,
    ): DayCacheEntry {
        computeCount.incrementAndGet()
        val sunTimes = SunTimes.compute()
            .at(location.latitude, location.longitude)
            .on(localDate)
            .timezone(zoneId)
            .oneDay()
            .execute()
        val times = SolarTimes(
            riseMs = sunTimes.rise?.toInstant()?.toEpochMilli(),
            setMs = sunTimes.set?.toInstant()?.toEpochMilli(),
            alwaysUp = sunTimes.isAlwaysUp,
            alwaysDown = sunTimes.isAlwaysDown,
        )
        return DayCacheEntry(localDate, zoneId, latBucket, lonBucket, times)
    }
}
