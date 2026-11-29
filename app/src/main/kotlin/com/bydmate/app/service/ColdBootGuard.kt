package com.bydmate.app.service

import android.app.Service

/**
 * Keeps a service started by a cold boot ([AutostartTrace.isColdBoot]) only while the screen is on
 * and the firmware is not in quickboot-off. After reboot,bydcloud on a parked car the screen can
 * still read as awake when BOOT_COMPLETED arrives; the service then held its wake lock and GPS
 * until the driver came back (#441, #491, case 197). Any other start (a car wake or the user
 * opening the app) or driving disarms the guard, so a normal drive or a mid-drive head-unit
 * restart is never cut short.
 * [armed] and [stopped] are volatile: written on the main thread (and [onPoll] on the poll thread),
 * read from any thread.
 */
internal class ColdBootGuard {
    companion object {
        const val DRIVING_KMH = 10.0
    }

    @Volatile var armed = false
        private set

    @Volatile private var stopped = false

    /** [first] is the start that created the service. Returns true when the service should stop now. */
    fun onStart(
        coldBoot: Boolean,
        first: Boolean,
        interactive: Boolean,
        quickBootOff: Boolean = false,
    ): Boolean {
        if (!coldBoot) armed = false else if (first) armed = true
        val stop = armed && (!interactive || quickBootOff)
        if (stop) stopped = true
        return stop
    }

    /** Driving disarms the guard; null or lower speed does nothing. */
    fun onSpeed(kmh: Double?) {
        if (kmh != null && kmh >= DRIVING_KMH) armed = false
    }

    /** Returns true when the service should stop now. */
    fun onScreenOff(interactive: Boolean, quickBootOff: Boolean = false): Boolean {
        val stop = armed && (!interactive || quickBootOff)
        if (stop) stopped = true
        return stop
    }

    /** Poll backup when ACTION_SCREEN_OFF never arrives. Returns true when the service should stop now. */
    fun onPoll(quickBootOff: Boolean): Boolean {
        val stop = armed && quickBootOff
        if (stop) stopped = true
        return stop
    }

    /** START_NOT_STICKY while armed so a null-intent system restart cannot drop the guard. */
    fun startResult(): Int = if (armed) Service.START_NOT_STICKY else Service.START_STICKY

    /** False once this guard triggered a stop, so onDestroy does not schedule a restart. */
    fun restartOnDestroy(): Boolean = !stopped
}
