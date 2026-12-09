package com.bydmate.app.emulator

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.helper.HelperBinderHolder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Brings the emulator up (or notes why not) at app start, and owns its coroutine scope.
 *
 * The one integration act of the whole emulator is [HelperBinderHolder.installEmulator]:
 * HelperClient's binder resolution falls through to the holder whenever ServiceManager has no
 * daemon (its broadcast-fallback seam), so a binder parked there is indistinguishable from a
 * broadcast-delivered daemon — every consumer downstream (bootstrap, poll, push, writes, the
 * status line) runs the car path unmodified.
 *
 * Called once from BYDMateApp.onCreate, before anything starts resolving the helper.
 */
@Singleton
class EmulatorInstaller @Inject constructor(
    private val model: EmulatorCarModel,
    @ApplicationContext private val context: Context,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bridge = EmulatorBridge(model, context)

    /** True while the emulator's binder is parked in the holder. */
    @Volatile
    var active: Boolean = false
        private set

    fun ensureInstalled() {
        if (active) return
        if (!EmulatorPrefs.shouldEngage(context)) return
        val binder = EmulatorBinder(model, scope)
        HelperBinderHolder.installEmulator(binder)
        // The panel server is convenience, not the car path: a busy port must not break the
        // emulator itself, so its start failure degrades to a log line.
        runCatching { bridge.start() }
            .onFailure { Log.w(TAG, "bridge unavailable: ${it.message}") }
        active = true
        Log.i(TAG, "emulator binder installed (transport=emulator)")
        Trace.event(TraceArea.APP, "emulator", "result" to "installed")
    }

    companion object {
        private const val TAG = "Emulator"
    }
}
