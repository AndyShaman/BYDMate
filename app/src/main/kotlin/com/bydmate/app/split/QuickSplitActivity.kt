package com.bydmate.app.split

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.ui.overlay.OverlayNotificationManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Home-screen "Waze + Pocket Casts" icon: a trampoline with no UI that starts
 * [QuickSplitShortcut.PAIR] and gets out of the way.
 *
 * It finishes at once, before the firmware's split toggle fires, so its translucent task never
 * sits in a pane. The start itself runs in [SplitSessionManager]'s own scope; [scope] only waits
 * for the result to report a failure.
 */
@AndroidEntryPoint
class QuickSplitActivity : ComponentActivity() {

    @Inject lateinit var sessionManager: SplitSessionManager
    @Inject lateinit var helperBootstrap: HelperBootstrap

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appContext = applicationContext
        val manager = sessionManager
        val bootstrap = helperBootstrap
        finish()
        scope.launch {
            try {
                val result = manager.start(QuickSplitShortcut.PAIR)
                val message = QuickSplitShortcut.errorMessage(
                    result = result,
                    freeformUnsupported = manager.freeformUnsupported(),
                    adbBlocked = result == SplitStartResult.LAUNCH_FAILED && !bootstrap.isHealthy() &&
                        bootstrap.lastSpawnFailure()?.reason == HelperBootstrap.SpawnFailReason.ADB_UNREACHABLE,
                ) ?: return@launch
                OverlayNotificationManager.show(appContext, appContext.getString(message), "")
            } catch (e: Exception) {
                Log.w(TAG, "quick split failed", e)
            }
        }
    }

    private companion object {
        const val TAG = "QuickSplitActivity"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    }
}
