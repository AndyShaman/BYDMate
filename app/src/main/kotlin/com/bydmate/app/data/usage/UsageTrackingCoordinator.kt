package com.bydmate.app.data.usage

import com.bydmate.app.diagnostics.expandedSession
import com.bydmate.app.diagnostics.DiagnosticLogCapture
import com.bydmate.app.diagnostics.DiagnosticOutcome
import com.bydmate.app.diagnostics.recordUsageTracking
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.repository.AdaptiveUsageRepository
import com.bydmate.app.data.trips.TripRecorder
import com.bydmate.app.domain.usage.UsagePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One ordered stream shared by recorder boundary callbacks and service observations. */
class UsageTrackingCoordinator(
    private val repository: AdaptiveUsageRepository,
    private val elapsed: () -> Long,
    private val diagnosticCapture: DiagnosticLogCapture?,
) {
    constructor(repository: AdaptiveUsageRepository, elapsed: () -> Long) : this(repository, elapsed, null)
    private val mutex = Mutex()
    private val pending = ArrayDeque<suspend () -> Unit>()
    private val opens = mutableMapOf<Pair<Long, Long>, UsageLegIdentity>()
    private val openQueued = mutableSetOf<Pair<Long, Long>>()
    private val missedOpens = mutableSetOf<Pair<Long, Long>>()
    private val closeQueued = mutableSetOf<Triple<Long, Long, Long>>()
    private var watermark = 0L
    private var running = false
    private var samplingGapPending = false

    suspend fun startRun() = mutex.withLock {
        watermark = elapsed()
        diagnosticCapture.recordUsageTracking("run_start") { repository.startRun() }
        pending.clear(); opens.clear(); openQueued.clear(); closeQueued.clear(); missedOpens.clear(); samplingGapPending = false
        running = true
    }

    /** Equal millisecond timestamps cannot prove the producer read began after this run. */
    fun isAfterRunStart(snapshot: TimedSnapshot): Boolean = running && snapshot.measuredAtElapsedMs > watermark &&
        elapsed() - snapshot.measuredAtElapsedMs in 0..UsagePolicy.MAX_SAMPLE_AGE_MS

    private fun requiredSlots() = if (samplingGapPending) 2 else 1
    private fun addPending(operation: suspend () -> Unit) {
        check(pending.size + requiredSlots() <= 256) { "Usage coordinator queue is full" }
        if (samplingGapPending) {
            val session = diagnosticCapture?.expandedSession()
            pending.addLast { diagnosticCapture.recordUsageTracking("disconnect", session) { repository.disconnect() } }
            samplingGapPending = false
        }
        pending.addLast(operation)
    }
    private suspend fun awaitBoundarySpace() {
        while (pending.size + requiredSlots() > 256) {
            attempt()
            if (pending.size + requiredSlots() > 256) delay(1000)
        }
    }

    private suspend fun drain() {
        while (pending.isNotEmpty()) {
            pending.first().invoke()
            pending.removeFirst()
        }
    }
    private suspend fun attempt() {
        try { drain() } catch (e: CancellationException) { throw e } catch (_: Exception) { /* retained for retry */ }
    }
    private suspend fun queue(operation: suspend () -> Unit) = mutex.withLock {
        if (!running) return@withLock
        awaitBoundarySpace()
        addPending(operation)
        attempt()
    }

    /** Call after the recorder has consumed this same sample; passive is its returned source. */
    suspend fun sample(snapshot: TimedSnapshot, sessionStartMs: Long?, passive: Boolean, passiveEndWallMs: Long? = null, passiveIgnitionOn: Boolean? = null, freshOnEvidence: Boolean = true) = mutex.withLock {
        if (!running) return@withLock
        if (pending.isNotEmpty()) attempt()
        if (pending.isNotEmpty()) {
            samplingGapPending = true
            error("Usage boundary is pending; observation was not accepted")
        }
        if (pending.size + (if (samplingGapPending) 2 else 1) > 256) attempt()
        if (pending.size + (if (samplingGapPending) 2 else 1) > 256) {
            samplingGapPending = true
            error("Usage coordinator queue is full; observation was not accepted")
        }
        addPending {
            if (!passive) repository.closePassive()
            repository.sample(snapshot, sessionStartMs, passive, passiveEndWallMs, passiveIgnitionOn, freshOnEvidence)
        }
        attempt()
    }

    /** Make hooks for the same producer sample and existing service session start. */
    fun hooks(sessionStartMs: Long, snapshot: TimedSnapshot): TripRecorder.UsageHooks = object : TripRecorder.UsageHooks {
        override suspend fun open(startMs: Long, resumed: Boolean): UsageLegIdentity? = mutex.withLock {
            if (!running) return@withLock null
            val key = sessionStartMs to startMs
            val age = elapsed() - snapshot.measuredAtElapsedMs
            if (snapshot.measuredAtWallMs == null || snapshot.measuredAtElapsedMs < watermark || age !in 0..UsagePolicy.MAX_SAMPLE_AGE_MS) {
                missedOpens.add(key)
                return@withLock null
            }
            if (key !in opens && key !in openQueued) {
                awaitBoundarySpace()
                openQueued.add(key)
                val session = diagnosticCapture?.expandedSession()
                addPending {
                    val resume = resumed || key in missedOpens
                    diagnosticCapture.recordUsageTracking(if (resume) "drive_resume" else "drive_open", session) {
                        repository.closePassive()
                        opens[key] = repository.openNative(sessionStartMs, startMs, resume)
                        openQueued.remove(key)
                    }
                }
            }
            attempt()
            opens[key]
        }
        override suspend fun close(startMs: Long, endMs: Long) = mutex.withLock {
            if (!running) return@withLock
            val closeKey = Triple(sessionStartMs, startMs, endMs)
            if (closeKey !in closeQueued) {
                awaitBoundarySpace()
                closeQueued.add(closeKey)
                val session = diagnosticCapture?.expandedSession()
                addPending {
                    diagnosticCapture.recordUsageTracking("drive_close", session, outcome = ::presenceOutcome) {
                        repository.closeNative(startMs, endMs).also {
                            opens.remove(sessionStartMs to startMs)
                            closeQueued.remove(closeKey)
                        }
                    }
                }
            }
            attempt()
        }
        override suspend fun sourceChanged(startMs: Long, endMs: Long) = mutex.withLock {
            if (!running) return@withLock
            val closeKey = Triple(sessionStartMs, startMs, endMs)
            if (closeKey !in closeQueued) {
                awaitBoundarySpace()
                closeQueued.add(closeKey)
                val session = diagnosticCapture?.expandedSession()
                addPending {
                    diagnosticCapture.recordUsageTracking("source_changed", session, outcome = ::presenceOutcome) {
                        repository.closeNative(startMs, endMs, modeChange = true).also {
                            opens.remove(sessionStartMs to startMs)
                            closeQueued.remove(closeKey)
                        }
                    }
                }
            }
            attempt()
        }
        override suspend fun abandon(startMs: Long) = mutex.withLock {
            if (!running) return@withLock
            awaitBoundarySpace()
            val session = diagnosticCapture?.expandedSession()
            addPending {
                diagnosticCapture.recordUsageTracking("drive_abandon", session, outcome = ::presenceOutcome) {
                    repository.abandonNative(startMs).also { opens.remove(sessionStartMs to startMs) }
                }
            }
            attempt()
        }
        override suspend fun prior(startMs: Long): UsageLegIdentity? = mutex.withLock {
            try { drain(); repository.priorNativeIdentity(startMs) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
    }
    /** Cold finalization looks up only an already persisted identity, without a new session. */
    fun priorHooks(): TripRecorder.UsageHooks = object : TripRecorder.UsageHooks {
        override suspend fun open(startMs: Long, resumed: Boolean): UsageLegIdentity? = null
        override suspend fun close(startMs: Long, endMs: Long) = Unit
        override suspend fun prior(startMs: Long): UsageLegIdentity? = mutex.withLock {
            try { drain(); repository.priorNativeIdentity(startMs) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
    }
    suspend fun closePassive() = queue { repository.closePassive() }

    suspend fun disconnect() {
        val session = diagnosticCapture?.expandedSession()
        queue { diagnosticCapture.recordUsageTracking("disconnect", session) { repository.disconnect() } }
    }

    suspend fun closeDrive(sessionStartMs: Long, endMs: Long) {
        val session = diagnosticCapture?.expandedSession()
        queue {
            diagnosticCapture.recordUsageTracking<Boolean>("drive_close", session, outcome = {
                if (it) DiagnosticOutcome.SUCCESS else DiagnosticOutcome.SKIPPED
            }) {
                val tracked = repository.hasTrackedDrive(sessionStartMs)
                if (tracked) repository.closeDrive(sessionStartMs, endMs)
                tracked
            }
        }
    }

    private fun presenceOutcome(leg: UsageLegIdentity?): DiagnosticOutcome =
        if (leg == null) DiagnosticOutcome.SKIPPED else DiagnosticOutcome.SUCCESS
    private suspend fun queueGapBeforeFlush() {
        if (samplingGapPending) {
            awaitBoundarySpace()
            addPending { }
        }
    }
    private suspend fun flushLocked() = diagnosticCapture.recordUsageTracking("flush") {
        queueGapBeforeFlush()
        drain()
        repository.retry()
    }

    /** Fail to the caller if anything remains pending. */
    suspend fun flush() = mutex.withLock { flushLocked() }

    suspend fun stopRun() = mutex.withLock {
        diagnosticCapture.recordUsageTracking("run_stop") {
            flushLocked()
            repository.stopRun()
            running = false
        }
    }
}
