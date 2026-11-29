package com.bydmate.app.service

import android.app.Service
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * After reboot,bydcloud the screen can still read as awake when the service starts; the service
 * then held its wake lock and GPS until morning. A cold-boot service stops when the screen goes
 * off; a car wake or the user opening the app keeps it like any other.
 */
class ColdBootGuardTest {

    @Test fun `a cold-boot service stops when the screen goes off`() {
        val guard = ColdBootGuard()
        assertFalse(guard.onStart(coldBoot = true, first = true, interactive = true))
        assertTrue(guard.onScreenOff(interactive = false))
    }

    @Test fun `a cold-boot service that starts on a dark screen stops at once`() {
        assertTrue(ColdBootGuard().onStart(coldBoot = true, first = true, interactive = false))
    }

    @Test fun `a service started any other way keeps running when the screen goes off`() {
        val guard = ColdBootGuard()
        assertFalse(guard.onStart(coldBoot = false, first = true, interactive = false))
        assertFalse(guard.onScreenOff(interactive = false))
    }

    @Test fun `a car wake or the app opening after a cold boot disarms the guard`() {
        val guard = ColdBootGuard()
        guard.onStart(coldBoot = true, first = true, interactive = true)
        assertFalse(guard.onStart(coldBoot = false, first = false, interactive = true))
        assertFalse(guard.onScreenOff(interactive = false))
    }

    @Test fun `a cold boot reaching an already running service does not arm it`() {
        val guard = ColdBootGuard()
        guard.onStart(coldBoot = false, first = true, interactive = true)
        assertFalse(guard.onStart(coldBoot = true, first = false, interactive = false))
        assertFalse(guard.onScreenOff(interactive = false))
    }

    @Test fun `driving speed disarms the guard`() {
        assertEquals(10.0, ColdBootGuard.DRIVING_KMH, 0.0)

        val fast = ColdBootGuard()
        fast.onStart(coldBoot = true, first = true, interactive = true)
        fast.onSpeed(20.0)
        assertFalse(fast.onScreenOff(interactive = false))

        val threshold = ColdBootGuard()
        threshold.onStart(coldBoot = true, first = true, interactive = true)
        threshold.onSpeed(10.0)
        assertFalse(threshold.onScreenOff(interactive = false))
    }

    @Test fun `gps jitter or missing speed does not disarm the guard`() {
        val guard = ColdBootGuard()
        guard.onStart(coldBoot = true, first = true, interactive = true)
        guard.onSpeed(3.0)
        guard.onSpeed(null)
        assertTrue(guard.onScreenOff(interactive = false))
    }

    @Test fun `a late screen off while the screen is already on does not stop`() {
        val guard = ColdBootGuard()
        guard.onStart(coldBoot = true, first = true, interactive = true)
        assertFalse(guard.onScreenOff(interactive = true))
        assertTrue(guard.onScreenOff(interactive = false))
    }

    @Test fun `a cold-boot service stops at once during quickBootOff even with the screen on`() {
        val guard = ColdBootGuard()
        assertTrue(guard.onStart(coldBoot = true, first = true, interactive = true, quickBootOff = true))
        assertTrue(guard.armed)
    }

    @Test fun `a cold-boot service with screen on and quickBootOff false arms without stopping`() {
        val guard = ColdBootGuard()
        assertFalse(guard.onStart(coldBoot = true, first = true, interactive = true, quickBootOff = false))
        assertTrue(guard.armed)
    }

    @Test fun `a non-cold start during quickBootOff does not stop and is not armed`() {
        val guard = ColdBootGuard()
        assertFalse(guard.onStart(coldBoot = false, first = true, interactive = true, quickBootOff = true))
        assertFalse(guard.armed)
    }

    @Test fun `an armed guard stops on screen event during quickBootOff even with the screen on`() {
        val guard = ColdBootGuard()
        guard.onStart(coldBoot = true, first = true, interactive = true, quickBootOff = false)
        assertTrue(guard.onScreenOff(interactive = true, quickBootOff = true))
    }

    @Test fun `an unarmed guard does not stop on screen event even with dark screen and quickBootOff`() {
        val guard = ColdBootGuard()
        assertFalse(guard.onScreenOff(interactive = false, quickBootOff = true))
    }

    @Test fun `driving disarms the guard before onPoll checks quickBootOff`() {
        val guard = ColdBootGuard()
        guard.onStart(coldBoot = true, first = true, interactive = true, quickBootOff = false)
        guard.onSpeed(10.0)
        assertFalse(guard.onPoll(quickBootOff = true))
    }

    @Test fun `an armed guard stops on poll when quickBootOff is true and stays up when false`() {
        val guard = ColdBootGuard()
        guard.onStart(coldBoot = true, first = true, interactive = true, quickBootOff = false)
        assertFalse(guard.onPoll(quickBootOff = false))
        assertTrue(guard.onPoll(quickBootOff = true))
    }

    @Test fun `startResult is START_NOT_STICKY while armed and START_STICKY after a non-cold start`() {
        val guard = ColdBootGuard()
        guard.onStart(coldBoot = true, first = true, interactive = true, quickBootOff = false)
        assertEquals(Service.START_NOT_STICKY, guard.startResult())

        guard.onStart(coldBoot = false, first = false, interactive = true)
        assertEquals(Service.START_STICKY, guard.startResult())
    }

    @Test fun `restartOnDestroy is true unless the guard itself triggered a stop`() {
        val fresh = ColdBootGuard()
        assertTrue(fresh.restartOnDestroy())

        val normal = ColdBootGuard()
        normal.onStart(coldBoot = false, first = true, interactive = true)
        assertTrue(normal.restartOnDestroy())

        val stoppedOnStart = ColdBootGuard()
        assertTrue(stoppedOnStart.onStart(coldBoot = true, first = true, interactive = true, quickBootOff = true))
        assertFalse(stoppedOnStart.restartOnDestroy())

        val stoppedOnScreenOff = ColdBootGuard()
        stoppedOnScreenOff.onStart(coldBoot = true, first = true, interactive = true, quickBootOff = false)
        assertTrue(stoppedOnScreenOff.onScreenOff(interactive = true, quickBootOff = true))
        assertFalse(stoppedOnScreenOff.restartOnDestroy())

        val stoppedOnPoll = ColdBootGuard()
        stoppedOnPoll.onStart(coldBoot = true, first = true, interactive = true, quickBootOff = false)
        assertTrue(stoppedOnPoll.onPoll(quickBootOff = true))
        assertFalse(stoppedOnPoll.restartOnDestroy())
    }
}
