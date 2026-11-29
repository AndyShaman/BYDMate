package com.bydmate.app.service

import com.bydmate.app.diagnostics.TraceSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The autostart trace lines exist to answer, from one user dump, what started the service and
 * whether our own a11y recovery killed the process. Their values must be short code words that
 * survive the trace sanitizer as written.
 */
class AutostartTraceTest {

    @Test fun `a broadcast action is named by its last segment`() {
        assertEquals("BOOT_COMPLETED", AutostartTrace.actionName("android.intent.action.BOOT_COMPLETED"))
        assertEquals("MY_PACKAGE_REPLACED", AutostartTrace.actionName("android.intent.action.MY_PACKAGE_REPLACED"))
        assertEquals("RECOVER_START", AutostartTrace.actionName(BootReceiver.ACTION_RECOVER_START))
    }

    @Test fun `a missing action is unknown`() {
        assertEquals("unknown", AutostartTrace.actionName(null))
        assertEquals("unknown", AutostartTrace.actionName(""))
    }

    @Test fun `a null start intent is the sticky restart`() {
        assertEquals("sticky_restart", AutostartTrace.startTrigger(intentPresent = false, extra = null))
    }

    @Test fun `a start intent without a trigger is unknown`() {
        assertEquals("unknown", AutostartTrace.startTrigger(intentPresent = true, extra = null))
        assertEquals("unknown", AutostartTrace.startTrigger(intentPresent = true, extra = ""))
    }

    @Test fun `a start intent carries its trigger through`() {
        assertEquals("activity", AutostartTrace.startTrigger(intentPresent = true, extra = AutostartTrace.TRIGGER_ACTIVITY))
        assertEquals("worker:BOOT_COMPLETED", AutostartTrace.startTrigger(true, "worker:BOOT_COMPLETED"))
    }

    @Test fun `the worker trigger names who enqueued it`() {
        assertEquals("worker:BOOT_COMPLETED", AutostartTrace.workerTrigger("BOOT_COMPLETED"))
        assertEquals("worker:service_destroyed", AutostartTrace.workerTrigger(AutostartTrace.SOURCE_SERVICE_DESTROYED))
        assertEquals("worker:unknown", AutostartTrace.workerTrigger(null))
    }

    @Test fun `the direct fallback names the broadcast that needed it`() {
        assertEquals("boot_direct:USER_PRESENT", AutostartTrace.directFallbackTrigger("android.intent.action.USER_PRESENT"))
    }

    @Test fun `re-asserts print one digit per try, a dash when none was needed`() {
        assertEquals("-", AutostartTrace.reasserts(emptyList()))
        assertEquals("10", AutostartTrace.reasserts(listOf(true, false)))
    }

    @Test fun `trigger values pass the trace sanitizer unchanged`() {
        listOf(
            AutostartTrace.workerTrigger("MY_PACKAGE_REPLACED"),
            AutostartTrace.directFallbackTrigger("android.intent.action.QUICKBOOT_POWERON"),
            AutostartTrace.startTrigger(false, null),
            AutostartTrace.TRIGGER_A11Y,
            AutostartTrace.TRIGGER_WELCOME,
            AutostartTrace.SOURCE_TASK_REMOVED,
            AutostartTrace.KEY_COLD_BOOT, "cold_boot_guard", "screen_off_at_start",
        ).forEach { assertEquals(it, TraceSanitizer.value(it)) }
    }

    /** DiLink 5.0 Utils.startAccOn puts from_quickboot=true on the BOOT_COMPLETED of every car wake. */
    @Test fun `a boot without the quickboot flag is cold, a car wake is not`() {
        val boot = "android.intent.action.BOOT_COMPLETED"
        assertEquals(true, AutostartTrace.isColdBoot(boot, fromQuickboot = false))
        assertEquals(false, AutostartTrace.isColdBoot(boot, fromQuickboot = true))
        assertEquals("from_quickboot", AutostartTrace.EXTRA_FROM_QUICKBOOT)
    }

    @Test fun `other broadcasts are never a cold boot`() {
        for (action in listOf("android.intent.action.MY_PACKAGE_REPLACED", BootReceiver.ACTION_RECOVER_START, null)) {
            assertEquals("$action", false, AutostartTrace.isColdBoot(action, fromQuickboot = false))
        }
    }

    // A null-intent restart after a process kill loses the cold_boot extra: on Android 12 it is
    // guarded like a cold boot, so a parked reboot cannot slip past the guard that way.
    @Test fun `a sticky restart is a cold boot only on Android 12`() {
        assertTrue(AutostartTrace.serviceColdBoot(sdk = 32, hasIntent = false, coldBootExtra = false))
        assertTrue(AutostartTrace.serviceColdBoot(sdk = 31, hasIntent = false, coldBootExtra = false))
        assertFalse(AutostartTrace.serviceColdBoot(sdk = 29, hasIntent = false, coldBootExtra = false))
        assertFalse(AutostartTrace.serviceColdBoot(sdk = 33, hasIntent = false, coldBootExtra = false))
    }

    @Test fun `a start intent is a cold boot only when it carries the cold_boot extra`() {
        assertTrue(AutostartTrace.serviceColdBoot(sdk = 32, hasIntent = true, coldBootExtra = true))
        assertFalse(AutostartTrace.serviceColdBoot(sdk = 32, hasIntent = true, coldBootExtra = false))
        assertFalse(AutostartTrace.serviceColdBoot(sdk = 29, hasIntent = true, coldBootExtra = false))
    }

    @Test fun `coldBootGuardApplies is true only on Android 12`() {
        assertEquals(false, AutostartTrace.coldBootGuardApplies(29))
        assertEquals(false, AutostartTrace.coldBootGuardApplies(30))
        assertEquals(true, AutostartTrace.coldBootGuardApplies(31))
        assertEquals(true, AutostartTrace.coldBootGuardApplies(32))
        assertEquals(false, AutostartTrace.coldBootGuardApplies(33))
        assertEquals(false, AutostartTrace.coldBootGuardApplies(34))
    }

    @Test fun `quickBootOff constants match the DiLink 5 system property`() {
        assertEquals("sys.shutdown.requested", AutostartTrace.PROP_SHUTDOWN_REQUESTED)
        assertEquals("QuickBoot", AutostartTrace.VALUE_QUICKBOOT)
    }

    @Test fun `isQuickBootOff is true only on Android 12 when shutdown property is exact QuickBoot`() {
        assertEquals(true, AutostartTrace.isQuickBootOff(31, "QuickBoot"))
        assertEquals(true, AutostartTrace.isQuickBootOff(32, "QuickBoot"))
        assertEquals(false, AutostartTrace.isQuickBootOff(30, "QuickBoot"))
        assertEquals(false, AutostartTrace.isQuickBootOff(33, "QuickBoot"))
        assertEquals(false, AutostartTrace.isQuickBootOff(31, null))
        assertEquals(false, AutostartTrace.isQuickBootOff(31, ""))
        assertEquals(false, AutostartTrace.isQuickBootOff(31, "0userrequested"))
        assertEquals(false, AutostartTrace.isQuickBootOff(31, "quickboot"))
    }
}
