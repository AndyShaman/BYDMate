package com.bydmate.app.data.usage

import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.trips.HybridIgnitionEdge
import java.util.UUID

data class UsageLegIdentity(val driveId: String, val legId: String, val nativeOpenStartMs: Long?, val recovered: Boolean, val missingInterval: Boolean = false)
data class UsageRecoveryCheckpoint(val installationId: String, val nativeOpenStartMs: Long, val identity: UsageLegIdentity)
data class UsageLifecycleChange(val opened: UsageLegIdentity? = null, val closed: UsageLegIdentity? = null)

/** Call all methods in the same ordered stream as observations. */
class UsageDriveLifecycle(private val installationId: String, private val nextId: () -> String = { UUID.randomUUID().toString() }) {
    private var current: UsageLegIdentity? = null
    private var passiveEdge = HybridIgnitionEdge()
    val currentLeg get() = current
    fun driveId(sessionStartMs: Long): String = UUID.nameUUIDFromBytes("$installationId:$sessionStartMs".toByteArray(Charsets.UTF_8)).toString()
    fun openNative(sessionStartMs: Long, nativeOpenStartMs: Long, recovered: List<UsageRecoveryCheckpoint> = emptyList(), resumed: Boolean = false): UsageLegIdentity {
        check(current == null) { "Close the current leg before opening another" }
        val drive = driveId(sessionStartMs)
        val matches = recovered.filter { it.installationId == installationId && it.nativeOpenStartMs == nativeOpenStartMs && it.identity.nativeOpenStartMs == nativeOpenStartMs && it.identity.driveId == drive }
        return (matches.singleOrNull()?.identity?.copy(recovered = true) ?: UsageLegIdentity(drive, nextId(), nativeOpenStartMs, false)).copy(missingInterval = resumed).also { current = it }
    }
    fun closeNative(nativeOpenStartMs: Long): UsageLegIdentity? = current?.takeIf { it.nativeOpenStartMs == nativeOpenStartMs }?.also { current = null }
    fun observePassive(sessionStartMs: Long, data: DiParsData, elapsedMs: Long, ignitionOn: Boolean? = null): UsageLifecycleChange {
        if (current?.nativeOpenStartMs != null) return UsageLifecycleChange()
        val on = ignitionOn ?: passiveEdge.update(data, elapsedMs)
        if (on && current == null) return UsageLegIdentity(driveId(sessionStartMs), nextId(), null, false).let { current = it; UsageLifecycleChange(opened = it) }
        if (!on && current != null) return UsageLifecycleChange(closed = current).also { current = null }
        return UsageLifecycleChange()
    }
    fun closePassive(): UsageLegIdentity? = current?.takeIf { it.nativeOpenStartMs == null }?.also { current = null; passiveEdge = HybridIgnitionEdge() }
}
