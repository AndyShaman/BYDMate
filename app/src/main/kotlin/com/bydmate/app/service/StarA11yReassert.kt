package com.bydmate.app.service

import android.util.Log
import com.bydmate.app.data.autoservice.AdbRestoreManager
import kotlin.coroutines.cancellation.CancellationException

/**
 * Re-assert step of the star a11y grant. The daemon path goes first, unchanged for every car where
 * it works. When it fails on Android 11+, the app lists the service itself with
 * WRITE_SECURE_SETTINGS: on a car whose ADB dies on reboot the daemon is down until the ADB
 * restore's dialog is confirmed, and this service is what confirms it (#440). Android 10 keeps the
 * daemon-only path, because its stuck-binding recovery reads every re-assert as the daemon's answer.
 * The need is read again before the app's own write: the owner can switch the ADB restore off meanwhile.
 */
@Suppress("TooGenericExceptionCaught") // whatever the daemon path throws, the app's own write still gets its turn
internal suspend fun reassertStarA11y(
    sdkInt: Int,
    daemon: suspend () -> Boolean,
    stillNeeded: suspend () -> Boolean,
    inProcess: () -> Boolean,
): Boolean {
    val viaDaemon = try {
        daemon()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "star a11y: daemon re-assert threw ${e.javaClass.simpleName}: ${e.message}")
        false
    }
    if (viaDaemon || sdkInt < AdbRestoreManager.MIN_SDK) return viaDaemon
    if (!stillNeeded()) {
        Log.i(TAG, "star a11y: daemon re-assert failed, service no longer needed, in-process skipped")
        return false
    }
    val viaApp = inProcess()
    Log.i(TAG, "star a11y: daemon re-assert failed, in-process -> $viaApp")
    return viaApp
}

private const val TAG = "GrantSelfHeal"
