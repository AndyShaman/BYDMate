package com.bydmate.app.data.repository

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** One active writer for the factual service stream. A lease is never reused across runs. */
@Singleton
class UsageLiveBridge @Inject constructor() {
    internal data class Publication(val owner: ServiceRun, val live: UsageLiveMetrics?)

    private val mutable = MutableStateFlow<Publication?>(null)
    internal val publications = mutable.asStateFlow()
    private val lock = Any()
    private var issued = 0L
    private var activated = 0L

    internal fun newServiceRun(): ServiceRun = synchronized(lock) { ServiceRun(++issued) }

    /** Step 7B can invalidate issued leases before replacing history or runtime state. */
    internal fun invalidate() {
        synchronized(lock) {
            activated = issued
            mutable.value = null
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

        internal fun close() {
            synchronized(lock) {
                closed = true
                if (mutable.value?.owner === this) mutable.value = null
            }
        }
    }
}
