package com.bydmate.app.data.repository

import com.bydmate.app.domain.usage.RealRange
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** One active writer for the factual service stream. A lease is never reused across runs. */
@Singleton
class UsageLiveBridge @Inject constructor() {
    internal data class Publication(val owner: ServiceRun, val live: UsageLiveMetrics?)

    private val mutable = MutableStateFlow<Publication?>(null)
    internal val publications = mutable.asStateFlow()
    private val range = MutableStateFlow<RealRange?>(null)
    /** Live real-range estimate. Separate from [Publication] so per-second changes do not trigger Room re-reads. */
    val realRange: StateFlow<RealRange?> = range.asStateFlow()
    private val lock = Any()
    private var issued = 0L
    private var activated = 0L

    internal fun newServiceRun(): ServiceRun = synchronized(lock) { ServiceRun(++issued) }

    /** Retire every issued lease before restoring history or runtime state. */
    internal fun invalidate() {
        synchronized(lock) {
            activated = issued
            mutable.value = null
            range.value = null
        }
    }

    inner class ServiceRun internal constructor(private val epoch: Long) {
        private var closed = false

        internal fun start() {
            synchronized(lock) {
                if (closed || epoch <= activated) return
                activated = epoch
                mutable.value = Publication(this, null)
            }
        }

        internal fun publish(live: UsageLiveMetrics?) {
            synchronized(lock) {
                if (mutable.value?.owner === this) mutable.value = Publication(this, live)
            }
        }

        internal fun publishRange(value: RealRange?) {
            synchronized(lock) {
                if (mutable.value?.owner === this) range.value = value
            }
        }

        internal fun close() {
            synchronized(lock) {
                closed = true
                if (mutable.value?.owner === this) {
                    mutable.value = null
                    range.value = null
                }
            }
        }
    }
}
