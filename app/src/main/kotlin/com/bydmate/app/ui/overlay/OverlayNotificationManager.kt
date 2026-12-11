package com.bydmate.app.ui.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.bydmate.app.R
import com.bydmate.app.ui.theme.BYDMateOverlayTheme
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.util.appLocalizedContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object OverlayNotificationManager {

    private const val TAG = "OverlayNotif"
    private const val AUTO_DISMISS_MS = 15_000L

    fun canShow(context: Context): Boolean = Settings.canDrawOverlays(context)

    suspend fun show(context: Context, title: String, text: String): Boolean {
        if (!canShow(context)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted — cannot show overlay")
            return false
        }
        return withContext(Dispatchers.Main) {
            try {
                renderOverlay(context, title, text)
                true
            } catch (e: Exception) {
                Log.e(TAG, "show failed: ${e.message}")
                false
            }
        }
    }

    private fun renderOverlay(context: Context, title: String, text: String) {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val lifecycleOwner = OverlayLifecycleOwner()
        lifecycleOwner.onCreate()

        val composeView = ComposeView(context).apply {
            // Dispose on view detach to avoid attach-vs-onDestroy race (see ListeningOverlay).
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
        }
        composeView.setViewTreeLifecycleOwner(lifecycleOwner)
        composeView.setViewTreeSavedStateRegistryOwner(lifecycleOwner)

        var dismissed = false
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        val dismiss: () -> Unit = {
            if (!dismissed) {
                dismissed = true
                try {
                    // removeView must precede onDestroy: detach triggers composition dispose,
                    // so the recomposer is torn down cleanly before the lifecycle is destroyed.
                    wm.removeView(composeView)
                    lifecycleOwner.onDestroy()
                } catch (e: Exception) {
                    Log.w(TAG, "dismiss failed: ${e.message}")
                }
            }
        }

        val closeCd = context.appLocalizedContext().getString(R.string.trip_detail_close)
        composeView.setContent {
            BYDMateOverlayTheme(context = context, applyFontScale = true) {
                val colors = BydTheme.colors
                Row(
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .widthIn(min = 320.dp, max = 540.dp)
                        .background(colors.cardSurface, RoundedCornerShape(10.dp))
                        .border(1.dp, colors.cardBorder, RoundedCornerShape(10.dp))
                        .clickable { dismiss() }
                        .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 4.dp)
                    ) {
                        Text(
                            text = title,
                            fontSize = 15.sp,
                            color = colors.accentGreen
                        )
                        if (text.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = text,
                                fontSize = 13.sp,
                                color = colors.textPrimary
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .semantics {
                                role = Role.Button
                                contentDescription = closeCd
                            }
                            .clickable(role = Role.Button) { dismiss() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = null,
                            tint = colors.textSecondary,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }

        wm.addView(composeView, params)
        Handler(Looper.getMainLooper()).postDelayed(dismiss, AUTO_DISMISS_MS)
    }

    /** Rule-level chime: played once per rule firing by AutomationEngine when rule.playSound. */
    fun playNotificationSound(context: Context) {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            RingtoneManager.getRingtone(context, uri)?.play()
        } catch (e: Exception) {
            Log.w(TAG, "sound failed: ${e.message}")
        }
    }
}
