package com.bydmate.app.keypage

import javax.inject.Inject
import javax.inject.Singleton

/** Handle for a single running [KeyPageServer] session managed by [KeyPageSessions]. */
class KeyPageSession internal constructor(
    val port: Int,
    internal val server: KeyPageServer,
) {
    val token: String get() = server.token
    val isRunning: Boolean get() = server.isRunning

    internal fun stop() = server.stop()
}

/**
 * Ensures at most one phone key-entry HTTP server runs across the entire app at any time.
 * Starting a new session closes the superseded one; stopping a stale handle is a no-op.
 */
@Singleton
class KeyPageSessions @Inject constructor() {

    private val lock = Any()
    private var current: KeyPageSession? = null

    fun start(
        slot: KeySlot,
        texts: KeyPageTexts,
        onSubmit: suspend (KeySubmission) -> KeyDecision,
        onEnded: (EndReason) -> Unit,
        bindHost: String = KeyPageServer.DEFAULT_BIND_HOST,
    ): KeyPageSession = synchronized(lock) {
        val previous = current
        current = null
        previous?.stop()

        var createdServer: KeyPageServer? = null
        val server = KeyPageServer(
            slot = slot,
            onSubmit = onSubmit,
            onEnded = { reason ->
                synchronized(lock) {
                    if (current?.server === createdServer) current = null
                }
                onEnded(reason)
            },
            texts = texts,
            bindHost = bindHost,
        )
        createdServer = server
        val port = server.start()
        KeyPageSession(port = port, server = server).also { current = it }
    }

    /** Stops [session] only while it is still the active session; stale handles are ignored. */
    fun stop(session: KeyPageSession) {
        val toStop = synchronized(lock) {
            if (current !== session) return
            current = null
            session
        }
        toStop.stop()
    }
}
