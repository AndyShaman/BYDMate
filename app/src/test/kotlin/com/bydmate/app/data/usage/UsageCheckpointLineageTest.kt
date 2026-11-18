package com.bydmate.app.data.usage

import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class UsageCheckpointLineageTest {
    private fun initial() = UsageCheckpointEntity("drive", "leg", "install", 1, 0,
        odometerStartProvenance = "MISSING", odometerEndProvenance = "MISSING", status = "active",
        fuelOwnership = "LIVE", electricOwnership = "LIVE", engineDistanceProvenance = "MISSING")
    private fun frame(t: Long) = UsageObservationFrame("run", t, t, 0.0, 1.0, 1.0, 1.0)

    @Test fun writerFramesProveOrderAndRestoration() {
        val baseline = initial()
        val writer = UsageCheckpointWriter(baseline)
        val first = writer.observe(frame(0)).checkpoint
        val second = writer.observe(frame(1000)).checkpoint
        val resumed = UsageCheckpointWriter(second).observe(frame(0)).checkpoint
        assertEquals(CheckpointRelation.LIVE_DESCENDANT, checkpointRelation(first, second))
        assertEquals(CheckpointRelation.STORED_DESCENDANT, checkpointRelation(second, first))
        assertEquals(CheckpointRelation.EQUIVALENT, checkpointRelation(second, second))
        assertEquals(CheckpointRelation.LIVE_DESCENDANT, checkpointRelation(second, resumed))
        assertEquals(CheckpointRelation.LIVE_DESCENDANT, checkpointRelation(first, resumed))
        assertEquals(CheckpointRelation.LIVE_DESCENDANT, checkpointRelation(baseline, first))
    }

    @Test fun unrelatedAndInvalidMetadataNeverProvesOrder() {
        val writer = UsageCheckpointWriter(initial())
        val first = writer.observe(frame(0)).checkpoint
        val second = writer.observe(frame(1000)).checkpoint
        val staleBranch = UsageCheckpointWriter(first).observe(frame(0)).checkpoint
        assertEquals(CheckpointRelation.UNPROVEN, checkpointRelation(second, staleBranch))
        assertEquals(CheckpointRelation.UNPROVEN, checkpointRelation(first, second.copy(legId = "other")))
        assertEquals(CheckpointRelation.UNPROVEN, checkpointRelation(first, second.copy(driveId = "other")))
        assertEquals(CheckpointRelation.UNPROVEN, checkpointRelation(first, second.copy(installationId = "other")))
        assertEquals(CheckpointRelation.UNPROVEN, checkpointRelation(first.copy(profileId = "a"), second.copy(profileId = "b")))
        assertEquals(CheckpointRelation.UNPROVEN, checkpointRelation(first, second.copy(frameWriterId = null)))
        assertEquals(CheckpointRelation.UNPROVEN, checkpointRelation(first, second.copy(frameRevision = -1)))
        assertEquals(CheckpointRelation.UNPROVEN, checkpointRelation(first, second.copy(frameBaseRevision = second.frameRevision)))
        assertEquals(CheckpointRelation.UNPROVEN, checkpointRelation(first, first.copy(fuelKnownSubtotal = 99.0)))
    }
}
