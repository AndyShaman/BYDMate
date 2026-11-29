package com.bydmate.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A restart enqueued by onTaskRemoved / onDestroy must not bring the service (and its wake lock)
 * back on a parked car: the screen is off then. Every other source starts as before.
 */
class ServiceStartWorkerGateTest {

    @Test fun `task_removed with the screen off is skipped`() {
        assertFalse(ServiceStartWorker.shouldStart(AutostartTrace.SOURCE_TASK_REMOVED, interactive = false))
    }

    @Test fun `service_destroyed with the screen off is skipped`() {
        assertFalse(ServiceStartWorker.shouldStart(AutostartTrace.SOURCE_SERVICE_DESTROYED, interactive = false))
    }

    @Test fun `task_removed and service_destroyed start when the screen is on`() {
        assertTrue(ServiceStartWorker.shouldStart(AutostartTrace.SOURCE_TASK_REMOVED, interactive = true))
        assertTrue(ServiceStartWorker.shouldStart(AutostartTrace.SOURCE_SERVICE_DESTROYED, interactive = true))
    }

    @Test fun `other sources start whether the screen is on or off`() {
        val others = listOf(
            "BOOT_COMPLETED", "USER_PRESENT", "MY_PACKAGE_REPLACED",
            "RECOVER_START", BootReceiver.ACTION_RECOVER_START, "something_new", "", null,
        )
        for (source in others) {
            assertTrue("$source off", ServiceStartWorker.shouldStart(source, interactive = false))
            assertTrue("$source on", ServiceStartWorker.shouldStart(source, interactive = true))
        }
    }

    /** reboot,bydcloud on a parked car (#441, #491, case 197): the service held its wake lock till morning. */
    @Test fun `a cold boot with the screen off is skipped`() {
        assertFalse(ServiceStartWorker.shouldStart("BOOT_COMPLETED", interactive = false, coldBoot = true))
    }

    /** The user restarted the head unit in the car: the screen is on, the service must run. */
    @Test fun `a cold boot with the screen on starts`() {
        assertTrue(ServiceStartWorker.shouldStart("BOOT_COMPLETED", interactive = true, coldBoot = true))
        assertTrue(ServiceStartWorker.shouldStart("BOOT_COMPLETED", interactive = true, coldBoot = true, quickBootOff = false))
    }

    /** Sentry Mode wakes the screen without turning the car on: sys.shutdown.requested stays QuickBoot. */
    @Test fun `a cold boot during quickBootOff is skipped even with the screen on`() {
        assertFalse(ServiceStartWorker.shouldStart("BOOT_COMPLETED", interactive = true, coldBoot = true, quickBootOff = true))
    }

    @Test fun `task_removed and service_destroyed during quickBootOff are skipped even with the screen on`() {
        assertFalse(ServiceStartWorker.shouldStart(AutostartTrace.SOURCE_TASK_REMOVED, interactive = true, quickBootOff = true))
        assertFalse(ServiceStartWorker.shouldStart(AutostartTrace.SOURCE_SERVICE_DESTROYED, interactive = true, quickBootOff = true))
    }

    // A Sentry Mode wake turns the screen on and sends USER_PRESENT on a locked car.
    @Test fun `USER_PRESENT during quickBootOff is skipped with the screen on or off`() {
        assertFalse(ServiceStartWorker.shouldStart("USER_PRESENT", interactive = true, quickBootOff = true))
        assertFalse(ServiceStartWorker.shouldStart("USER_PRESENT", interactive = false, quickBootOff = true))
    }

    @Test fun `USER_PRESENT without quickBootOff starts as before`() {
        assertTrue(ServiceStartWorker.shouldStart("USER_PRESENT", interactive = true, quickBootOff = false))
        assertTrue(ServiceStartWorker.shouldStart("USER_PRESENT", interactive = false, quickBootOff = false))
    }

    @Test fun `other sources still start during quickBootOff regardless of screen state`() {
        val others = listOf(
            "BOOT_COMPLETED", "MY_PACKAGE_REPLACED",
            "RECOVER_START", BootReceiver.ACTION_RECOVER_START, "something_new", "", null,
        )
        for (source in others) {
            assertTrue("$source off quickBootOff", ServiceStartWorker.shouldStart(source, interactive = false, coldBoot = false, quickBootOff = true))
            assertTrue("$source on quickBootOff", ServiceStartWorker.shouldStart(source, interactive = true, coldBoot = false, quickBootOff = true))
        }
    }
}
