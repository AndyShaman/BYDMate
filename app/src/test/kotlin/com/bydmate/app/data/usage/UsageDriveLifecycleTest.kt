package com.bydmate.app.data.usage

import org.junit.Assert.*
import org.junit.Test

class UsageDriveLifecycleTest {
    @Test fun nativeLegsAreDistinctAndCloseKeepsIdentity() {
        var n = 0
        val lifecycle = UsageDriveLifecycle("installation") { "leg-${++n}" }
        val first = lifecycle.openNative(100, 101)
        assertEquals(first, lifecycle.closeNative(101))
        val second = lifecycle.openNative(100, 102)
        assertEquals(first.driveId, second.driveId)
        assertNotEquals(first.legId, second.legId)
    }

    @Test fun recoveryRequiresUniqueExactCheckpoint() {
        val lifecycle = UsageDriveLifecycle("installation") { "fresh" }
        val saved = UsageRecoveryCheckpoint("installation", 101, UsageLegIdentity(lifecycle.driveId(100), "saved", 101, true))
        assertEquals("saved", lifecycle.openNative(100, 101, listOf(saved)).legId)
        lifecycle.closeNative(101)
        assertEquals("fresh", lifecycle.openNative(100, 101, listOf(saved, saved)).legId)
    }
    @Test fun recoveryRejectsWrongInstallationAndStart() {
        val lifecycle = UsageDriveLifecycle("installation") { "fresh" }
        val identity = UsageLegIdentity(lifecycle.driveId(100), "saved", 101, false)
        assertEquals("fresh", lifecycle.openNative(100, 101, listOf(UsageRecoveryCheckpoint("other", 101, identity))).legId)
        lifecycle.closeNative(101)
        assertEquals("fresh", lifecycle.openNative(100, 101, listOf(UsageRecoveryCheckpoint("installation", 102, identity))).legId)
    }
    @Test fun passiveThenNativeBoundariesStaySeparate() {
        val lifecycle = UsageDriveLifecycle("installation") { java.util.UUID.randomUUID().toString() }
        val data = com.bydmate.app.data.remote.diParsData(powerState = 2)
        val passive = lifecycle.observePassive(100, data, 10).opened!!
        assertEquals(passive, lifecycle.closePassive())
        val native = lifecycle.openNative(100, 200)
        assertEquals(passive.driveId, native.driveId)
        assertNotEquals(passive.legId, native.legId)
        assertNull(lifecycle.closeNative(201))
        assertEquals(native, lifecycle.closeNative(200))
    }
    @Test fun resumedOpenMarksMissingIntervalEvenWhenIdentityIsRecovered() {
        val lifecycle = UsageDriveLifecycle("installation") { "fresh" }
        val saved = UsageRecoveryCheckpoint("installation", 101, UsageLegIdentity(lifecycle.driveId(100), "saved", 101, false))
        assertTrue(lifecycle.openNative(100, 101, listOf(saved), resumed = true).missingInterval)
        lifecycle.closeNative(101)
        assertTrue(lifecycle.openNative(100, 101, resumed = true).missingInterval)
        lifecycle.closeNative(101)
        assertFalse(lifecycle.openNative(100, 102).missingInterval)
    }
}
