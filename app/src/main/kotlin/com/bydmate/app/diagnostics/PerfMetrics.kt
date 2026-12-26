package com.bydmate.app.diagnostics

import android.os.SystemClock
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight process-wide performance counters (Wave 0).
 *
 * Uses lock-free atomics only so hot paths (1 Hz poll tick, push callbacks, SQL helpers) pay near-zero
 * overhead. Emits at most one compact summary line per [SUMMARY_INTERVAL_MS] on tag [TAG] (whitelisted
 * in [LogRecorder]) so field logs from weak head units (DiLink 3.0) show real before/after numbers:
 * poll transport split (batch vs ADB fallback), fetch/tick latency, hot-path SQL counts, push rate,
 * and cold-start time to first vehicle snapshot.
 */
object PerfMetrics {

    enum class PollTransport { BATCH, ADB, VALIDATING, NONE }

    const val TAG = "PerfMetrics"
    const val SUMMARY_INTERVAL_MS = 60_000L

    private val processStartElapsedMs = AtomicLong(-1L)
    private val firstDataLatencyMs = AtomicLong(-1L)
    private val lastSummaryElapsedMs = AtomicLong(0L)

    private val pollBatch = AtomicLong(0L)
    private val pollAdb = AtomicLong(0L)
    private val pollValidating = AtomicLong(0L)
    private val pollNone = AtomicLong(0L)

    private val fetchMsSum = AtomicLong(0L)
    private val fetchMsMax = AtomicLong(0L)
    private val tickCount = AtomicLong(0L)
    private val tickMsSum = AtomicLong(0L)
    private val tickMsMax = AtomicLong(0L)

    private val sqlReads = AtomicLong(0L)
    private val sqlWrites = AtomicLong(0L)

    private val pushBursts = AtomicLong(0L)
    private val pushEvents = AtomicLong(0L)
    private val pushApplied = AtomicLong(0L)

    fun markProcessStart(elapsedMs: Long = this.elapsedMs) {
        if (processStartElapsedMs.compareAndSet(-1L, elapsedMs)) {
            lastSummaryElapsedMs.set(elapsedMs)
        }
    }

    fun markFirstSnapshot(elapsedMs: Long = this.elapsedMs) {
        val start = processStartElapsedMs.get()
        if (start < 0L) return
        val delta = (elapsedMs - start).coerceAtLeast(0L)
        firstDataLatencyMs.compareAndSet(-1L, delta)
    }

    fun recordPollFetch(durationMs: Long, transport: PollTransport) {
        val clamped = durationMs.coerceAtLeast(0L)
        when (transport) {
            PollTransport.BATCH -> pollBatch.incrementAndGet()
            PollTransport.ADB -> pollAdb.incrementAndGet()
            PollTransport.VALIDATING -> pollValidating.incrementAndGet()
            PollTransport.NONE -> pollNone.incrementAndGet()
        }
        fetchMsSum.addAndGet(clamped)
        updateMax(fetchMsMax, clamped)
        if (transport != PollTransport.NONE) markFirstSnapshot()
    }

    fun recordTickProcess(durationMs: Long) {
        val clamped = durationMs.coerceAtLeast(0L)
        tickCount.incrementAndGet()
        tickMsSum.addAndGet(clamped)
        updateMax(tickMsMax, clamped)
    }

    fun recordSqlRead(count: Int = 1) {
        if (count > 0) sqlReads.addAndGet(count.toLong())
    }

    fun recordSqlWrite(count: Int = 1) {
        if (count > 0) sqlWrites.addAndGet(count.toLong())
    }

    fun recordPushBurst(events: Int) {
        if (events <= 0) return
        pushBursts.incrementAndGet()
        pushEvents.addAndGet(events.toLong())
    }

    fun recordPushApplied() {
        pushApplied.incrementAndGet()
    }

    /**
     * Emits and resets the rolling window counters once [SUMMARY_INTERVAL_MS] has elapsed.
     * Returns the emitted line, or null when the interval has not elapsed or no samples arrived.
     */
    fun maybeEmitSummary(
        nowElapsedMs: Long = elapsedMs,
        sink: (String) -> Unit = ::defaultLogSink,
    ): String? {
        val prev = lastSummaryElapsedMs.get()
        if (prev == 0L) {
            lastSummaryElapsedMs.compareAndSet(0L, nowElapsedMs)
            return null
        }
        val windowMs = nowElapsedMs - prev
        if (windowMs < SUMMARY_INTERVAL_MS) return null
        if (!lastSummaryElapsedMs.compareAndSet(prev, nowElapsedMs)) return null

        val batch = pollBatch.getAndSet(0L)
        val adb = pollAdb.getAndSet(0L)
        val validating = pollValidating.getAndSet(0L)
        val none = pollNone.getAndSet(0L)
        val polls = batch + adb + validating + none
        val fSum = fetchMsSum.getAndSet(0L)
        val fMax = fetchMsMax.getAndSet(0L)
        val ticks = tickCount.getAndSet(0L)
        val tSum = tickMsSum.getAndSet(0L)
        val tMax = tickMsMax.getAndSet(0L)
        val reads = sqlReads.getAndSet(0L)
        val writes = sqlWrites.getAndSet(0L)
        val bursts = pushBursts.getAndSet(0L)
        val events = pushEvents.getAndSet(0L)
        val applied = pushApplied.getAndSet(0L)
        val totalActivity = polls + ticks + reads + writes + bursts
        if (totalActivity == 0L) return null

        val firstData = firstDataLatencyMs.get().let { if (it >= 0L) "${it}ms" else "-" }
        val fetchAvg = if (polls > 0L) fSum / polls else 0L
        val tickAvg = if (ticks > 0L) tSum / ticks else 0L
        val denom = ticks.coerceAtLeast(polls).coerceAtLeast(1L)
        val readsPerTick = String.format(Locale.US, "%.1f", reads.toDouble() / denom)
        val line = "perf ${windowMs / 1_000L}s: firstData=$firstData " +
            "polls=$polls(batch=$batch adb=$adb val=$validating nil=$none) " +
            "fetch=$fetchAvg/${fMax}ms tick=$tickAvg/${tMax}ms " +
            "sql=${reads}r/${writes}w(${readsPerTick}r/tick) " +
            "push=${bursts}b/${events}e/${applied}a"
        sink(line)
        return line
    }

    internal fun resetForTest(nowElapsedMs: Long = 0L) {
        processStartElapsedMs.set(-1L)
        firstDataLatencyMs.set(-1L)
        lastSummaryElapsedMs.set(nowElapsedMs)
        pollBatch.set(0L)
        pollAdb.set(0L)
        pollValidating.set(0L)
        pollNone.set(0L)
        fetchMsSum.set(0L)
        fetchMsMax.set(0L)
        tickCount.set(0L)
        tickMsSum.set(0L)
        tickMsMax.set(0L)
        sqlReads.set(0L)
        sqlWrites.set(0L)
        pushBursts.set(0L)
        pushEvents.set(0L)
        pushApplied.set(0L)
    }

    internal val elapsedMs: Long
        get() = safeElapsedRealtimeMs()
}

private fun safeElapsedRealtimeMs(): Long =
    runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }

private fun defaultLogSink(line: String) {
    runCatching { Log.i(PerfMetrics.TAG, line) }
}

private fun updateMax(target: AtomicLong, candidate: Long) {
    while (true) {
        val current = target.get()
        if (candidate <= current || target.compareAndSet(current, candidate)) return
    }
}
