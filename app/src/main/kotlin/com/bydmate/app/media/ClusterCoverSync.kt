package com.bydmate.app.media

import com.bydmate.app.helper.ClusterCoverPolicy
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.media.ClusterMusicSync.Outcome

/**
 * Pure JVM state machine for the cluster music card's album cover (#425), parallel to
 * [ClusterMusicSync]. Never touches or delays the text card; a cover refusal or unsupported
 * firmware latches [unsupported] so the bridge stops encoding PNGs and calling the daemon.
 */
class ClusterCoverSync(
    private val port: Port,
    private val onUnsupported: ((reason: String) -> Unit)? = null,
) {

    /** Daemon reply: [outcome] is HelperBinderProtocol.COVER_*, [detail] is raw sendInfo result. */
    data class Reply(val outcome: Int, val detail: Int = 0)

    /** Helper IPC seam; null reply means daemon unreachable or too old (not a refusal). */
    interface Port {
        suspend fun set(png: ByteArray): Reply?
        suspend fun reassert(): Reply?
        suspend fun clear(): Reply?
    }

    @Volatile var dirty: Boolean = false
        private set

    @Volatile var sends: Int = 0
        private set

    @Volatile var displayedHash: String? = null
        private set

    @Volatile var unsupported: Boolean = false
        private set

    private var displayedKey: String? = null
    private var consecutiveRefusals: Int = 0
    private var clearPending: Boolean = false

    /**
     * Advances cover state after a [ClusterMusicSync] step / watch / reassert / release.
     * [shownTrack] is the key of the track currently shown on the text card, or null when none.
     */
    suspend fun onStep(outcome: Outcome, shownTrack: String?, png: ByteArray?) {
        if (unsupported) return
        when (outcome) {
            Outcome.HANDED_OFF -> {
                // Never send "default" on hand-off: the stock player sends its own cover.
                resetLocal()
            }
            Outcome.REASSERTED, Outcome.SOURCE_REASSERTED, Outcome.SESSIONS_REASSERTED -> {
                if (dirty && displayedHash != null) {
                    applyReply(port.reassert())
                    clearIfLatched()
                }
            }
            Outcome.CLEARED -> {
                if (dirty) tryClear()
            }
            else -> handleSteady(outcome, shownTrack, png)
        }
    }

    /**
     * A UI7 watch or non-UI7 reassert step: it carries no picture, so it only reasserts, clears
     * or hands off; a track change waits for the poll, which knows whether the track has a cover.
     */
    suspend fun onWatch(outcome: Outcome, shownTrack: String?) {
        if (shownTrack != null && outcome !in WATCH_OUTCOMES) return
        onStep(outcome, shownTrack, null)
    }

    private suspend fun handleSteady(outcome: Outcome, shownTrack: String?, png: ByteArray?) {
        if (shownTrack == null) {
            if (dirty) tryClear()
            return
        }
        if (png != null) {
            val hash = ClusterCoverPolicy.sha256Hex(png)
            if (hash == displayedHash) {
                displayedKey = shownTrack
                clearPending = false
                return
            }
            trySet(shownTrack, png, hash)
            return
        }
        // A track other than the one whose cover is shown: the watch or the reassert may have
        // shown it first, so the poll sees NONE / TICKED and must still drop the old cover.
        val newTrack = outcome == Outcome.SHOWN || shownTrack != displayedKey
        if (dirty && (newTrack || clearPending)) tryClear()
    }

    private suspend fun trySet(shownTrack: String, png: ByteArray, hash: String) {
        val reply = port.set(png) ?: return
        if (reply.outcome == HelperBinderProtocol.COVER_OK) {
            displayedKey = shownTrack
            displayedHash = hash
            dirty = true
            clearPending = false
            sends++
            consecutiveRefusals = 0
            return
        }
        applyReply(reply)
        clearIfLatched()
    }

    /** A latch stops every later call, so a cover still shown goes back to the stock note once. */
    private suspend fun clearIfLatched() {
        if (!unsupported || !dirty) return
        port.clear()
        resetLocal()
    }

    private suspend fun tryClear() {
        val reply = port.clear()
        if (reply == null) {
            clearPending = true
            return
        }
        if (reply.outcome == HelperBinderProtocol.COVER_OK) {
            consecutiveRefusals = 0
            resetLocal()
            return
        }
        applyReply(reply)
        if (unsupported) resetLocal()
    }

    private fun applyReply(reply: Reply?) {
        if (reply == null) return
        when (reply.outcome) {
            HelperBinderProtocol.COVER_OK -> consecutiveRefusals = 0
            HelperBinderProtocol.COVER_UNSUPPORTED -> latchUnsupported("unsupported")
            HelperBinderProtocol.COVER_REFUSED, HelperBinderProtocol.COVER_FAILED -> {
                consecutiveRefusals++
                if (consecutiveRefusals >= MAX_REFUSALS) {
                    latchUnsupported("refused($consecutiveRefusals)")
                }
            }
        }
    }

    private fun latchUnsupported(reason: String) {
        if (unsupported) return
        unsupported = true
        onUnsupported?.invoke(reason)
    }

    private fun resetLocal() {
        dirty = false
        clearPending = false
        displayedHash = null
        displayedKey = null
    }

    /** Compact diagnostic line for `ClusterMusicBridge.dumpLines()` (no track titles or URIs). */
    fun dumpLine(): String {
        val state = when {
            unsupported -> "unsupported"
            displayedHash != null -> "shown"
            else -> "default"
        }
        return "cover=$state dirty=$dirty sends=$sends"
    }

    companion object {
        const val MAX_REFUSALS = 3
        private val WATCH_OUTCOMES = setOf(
            Outcome.REASSERTED, Outcome.SOURCE_REASSERTED, Outcome.SESSIONS_REASSERTED,
            Outcome.CLEARED, Outcome.HANDED_OFF,
        )
    }
}
