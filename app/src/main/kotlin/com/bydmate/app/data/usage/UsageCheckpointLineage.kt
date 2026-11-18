package com.bydmate.app.data.usage

import com.bydmate.app.data.local.entity.UsageCheckpointEntity

enum class CheckpointRelation { EQUIVALENT, LIVE_DESCENDANT, STORED_DESCENDANT, UNPROVEN }

/** Proof applies only to these two checkpoint frames, not to arbitrary frames from either writer. */
fun checkpointRelation(stored: UsageCheckpointEntity, live: UsageCheckpointEntity): CheckpointRelation {
    if (stored.installationId.isBlank() || stored.driveId.isBlank() || stored.legId.isBlank() ||
        stored.installationId != live.installationId || stored.driveId != live.driveId ||
        stored.legId != live.legId || stored.profileId != live.profileId ||
        stored.profileId?.isBlank() == true || !stored.validVersion() || !live.validVersion()) {
        return CheckpointRelation.UNPROVEN
    }
    if (stored == live) return CheckpointRelation.EQUIVALENT
    if (stored.frameWriterId != null && stored.frameWriterId == live.frameWriterId) {
        if (stored.frameBaseRevision != live.frameBaseRevision || stored.frameBaseWriterId != live.frameBaseWriterId) {
            return CheckpointRelation.UNPROVEN
        }
        return when {
            live.frameRevision > stored.frameRevision -> CheckpointRelation.LIVE_DESCENDANT
            stored.frameRevision > live.frameRevision -> CheckpointRelation.STORED_DESCENDANT
            else -> CheckpointRelation.UNPROVEN
        }
    }
    return when {
        live.descendsFrom(stored) -> CheckpointRelation.LIVE_DESCENDANT
        stored.descendsFrom(live) -> CheckpointRelation.STORED_DESCENDANT
        else -> CheckpointRelation.UNPROVEN
    }
}

private fun UsageCheckpointEntity.validVersion(): Boolean {
    if (frameRevision < 0 || frameBaseRevision < 0 || frameWriterId?.isBlank() == true ||
        frameBaseWriterId?.isBlank() == true) return false
    if (frameWriterId == null) return frameRevision == 0L && frameBaseRevision == 0L && frameBaseWriterId == null
    return frameRevision > frameBaseRevision &&
        ((frameBaseRevision == 0L && frameBaseWriterId == null) ||
            (frameBaseRevision > 0L && frameBaseWriterId != null && frameBaseWriterId != frameWriterId))
}

private fun UsageCheckpointEntity.descendsFrom(ancestor: UsageCheckpointEntity): Boolean =
    frameWriterId != null && frameBaseWriterId == ancestor.frameWriterId &&
        if (ancestor.frameWriterId == null) frameBaseRevision == 0L && ancestor.frameRevision == 0L
        else frameBaseRevision >= ancestor.frameRevision
