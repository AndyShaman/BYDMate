package com.bydmate.app.helper

import android.content.Context
import android.os.Parcel
import com.bydmate.app.data.vehicle.NativeAssistant
import com.bydmate.app.util.readSystemProperty

/**
 * Privileged Android system settings, permissions, accessibility, input, backlight, hotspot,
 * and native voice-assistant Binder verbs for [HelperDaemon].
 */
internal fun handleSystemControlTransact(
    code: Int,
    data: Parcel,
    reply: Parcel?,
    systemContext: Context?,
    daemonUserId: Int,
): Boolean = when (code) {
    HelperBinderProtocol.TX_GRANT_OVERLAY_PERMISSION -> SystemControlHandlers.grantOverlay(reply, daemonUserId)
    HelperBinderProtocol.TX_GRANT_READ_LOGS -> SystemControlHandlers.grantReadLogs(reply, daemonUserId)
    HelperBinderProtocol.TX_SET_HOTSPOT -> SystemControlHandlers.setHotspotTransact(data, reply, systemContext)
    HelperBinderProtocol.TX_SET_SCREEN_BACKLIGHT ->
        SystemControlHandlers.setScreenBacklightTransact(data, reply, systemContext)
    HelperBinderProtocol.TX_SET_AUTO_VOICE -> SystemControlHandlers.setAutoVoiceTransact(data, reply)
    HelperBinderProtocol.TX_ENABLE_ACCESSIBILITY,
    HelperBinderProtocol.TX_RECOVER_ACCESSIBILITY -> SystemControlHandlers.accessibilityTransact(code, reply, daemonUserId)
    HelperBinderProtocol.TX_PUT_GLOBAL_SETTING,
    HelperBinderProtocol.TX_GET_GLOBAL_SETTING -> SystemControlHandlers.globalSettingTransact(code, data, reply)
    HelperBinderProtocol.TX_ENABLE_NOTIFICATION_LISTENER,
    HelperBinderProtocol.TX_DISALLOW_NOTIFICATION_LISTENER ->
        SystemControlHandlers.notificationListenerTransact(code, reply, daemonUserId)
    HelperBinderProtocol.TX_PRESS_BACK,
    HelperBinderProtocol.TX_PRESS_HOME -> SystemControlHandlers.pressKeyTransact(code, reply)
    HelperBinderProtocol.TX_SET_APP_HIDDEN -> SystemControlHandlers.setAppHiddenTransact(data, reply)
    else -> false
}

private object SystemControlHandlers {
    fun grantOverlay(reply: Parcel?, daemonUserId: Int): Boolean = runCatching {
        // Narrow, hardcoded — NOT a generic shell passthrough. Two appops:
        // SYSTEM_ALERT_WINDOW lets us draw the cluster overlay; PROJECT_MEDIA gates
        // third-party access to the fission screen-projection display (without it
        // DisplayManager.getDisplay(clusterId) returns null in our process). Mirrors
        // OpenBYD AppConstants two-grant.
        val pkg = HelperBinderProtocol.APP_PACKAGE
        val r1 = shExec(ShellUser.appopsSet("\"\$1\"", "SYSTEM_ALERT_WINDOW", "allow", daemonUserId), pkg)
        val r2 = shExec(ShellUser.appopsSet("\"\$1\"", "PROJECT_MEDIA", "allow", daemonUserId), pkg)
        val ok = r1.code == 0 && r2.code == 0
        reply?.writeInt(if (ok) 0 else -1)
        reply?.writeInt(0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun grantReadLogs(reply: Parcel?, daemonUserId: Int): Boolean = runCatching {
        // Narrow, hardcoded target — NOT a generic pm passthrough. READ_LOGS is a
        // development permission (grantable via pm grant); it maps to the "log" gid,
        // which the app process picks up on its NEXT start (gids are set at fork).
        val r = shExec(
            ShellUser.pmGrant("\"\$1\"", "android.permission.READ_LOGS", daemonUserId),
            HelperBinderProtocol.APP_PACKAGE,
        )
        reply?.writeInt(if (r.code == 0) 0 else -1)
        reply?.writeInt(0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun setHotspotTransact(data: Parcel, reply: Parcel?, systemContext: Context?): Boolean = runCatching {
        val enable = data.readInt() != 0
        val ok = if (systemContext != null) setHotspot(systemContext, enable) else false
        reply?.writeInt(if (ok) 0 else -1)
        reply?.writeInt(0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun setScreenBacklightTransact(data: Parcel, reply: Parcel?, systemContext: Context?): Boolean {
        val on = runCatching { data.readInt() != 0 }.getOrDefault(true)
        val result = setScreenBacklight(on, android.os.SystemClock.uptimeMillis()) {
            systemContext?.getSystemService(Context.POWER_SERVICE) ?: error("no system Context")
        }
        reply?.writeInt(result.outcome)
        reply?.writeInt(result.status)
        reply?.writeString(result.detail)
        return true
    }

    fun setAutoVoiceTransact(data: Parcel, reply: Parcel?): Boolean {
        val active = runCatching { data.readInt() != 0 }.getOrDefault(false)
        val result = setAutoVoiceActive(active, { readSystemProperty(EXT_AMP_TYPE_PROP) }, ::audioServiceProxy)
        reply?.writeInt(result.outcome)
        reply?.writeString(result.detail)
        return true
    }

    fun accessibilityTransact(code: Int, reply: Parcel?, daemonUserId: Int): Boolean = runCatching {
        val ok = if (code == HelperBinderProtocol.TX_ENABLE_ACCESSIBILITY) {
            enableAccessibilityService(daemonUserId).also { granted ->
                // Only reached when the app found the service NOT running: snapshot the
                // framework's own view so a field log names the exact state (#a11y DiLink 4).
                // Off the binder thread: a slow dumpsys must not delay the reply (the client
                // holds its mutex and a 15 s budget; a late reply would read as reassert=false).
                logA11yFrameworkStateAsync(granted)
            }
        } else {
            recoverAccessibilityService(daemonUserId)
        }
        reply?.writeInt(if (ok) 0 else -1)
        reply?.writeInt(0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun globalSettingTransact(code: Int, data: Parcel, reply: Parcel?): Boolean = runCatching {
        if (code == HelperBinderProtocol.TX_PUT_GLOBAL_SETTING) {
            val key = data.readString() ?: ""
            val value = data.readInt()
            // Hardcoded whitelist (globalSettingAllowed) — shell uid holds
            // WRITE_SECURE_SETTINGS, so `settings put global` sticks; this is the
            // privilege boundary and must not trust the caller, so both key AND value
            // are bounded there. NOT a generic settings passthrough.
            val ok = if (globalSettingAllowed(key, value)) {
                shExec("settings put global \"\$1\" \"\$2\"", key, value.toString()).code == 0
            } else {
                false
            }
            reply?.writeInt(if (ok) 0 else -1)
            reply?.writeInt(0)
        } else {
            val value = readGlobalSetting(data.readString() ?: "")
            reply?.writeInt(if (value != null) 0 else -1)
            reply?.writeInt(value ?: 0)
        }
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun notificationListenerTransact(code: Int, reply: Parcel?, daemonUserId: Int): Boolean =
        if (code == HelperBinderProtocol.TX_ENABLE_NOTIFICATION_LISTENER) {
            runCatching {
                val ok = enableNotificationListener(daemonUserId)
                reply?.writeInt(if (ok) 0 else -1)
                reply?.writeInt(0)
                true
            }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }
        } else {
            runCatching {
                // Our own listener only: the component is the protocol constant, nothing from
                // the caller. Revokes the approval so the following allow makes NMS bind anew.
                val result = shExec(
                    "cmd notification disallow_listener \"\$1\"",
                    HelperBinderProtocol.NOTIFICATION_LISTENER_COMPONENT,
                )
                android.util.Log.i("bydmate_helper", "TX_DISALLOW_NOTIFICATION_LISTENER code=${result.code}")
                reply?.writeInt(if (result.code == 0) 0 else -1)
                true
            }.getOrElse { reply?.writeInt(-1); true }
        }

    fun pressKeyTransact(code: Int, reply: Parcel?): Boolean = runCatching {
        // Fixed key codes (KEYCODE_BACK=4, KEYCODE_HOME=3), nothing from the caller.
        val isBack = code == HelperBinderProtocol.TX_PRESS_BACK
        val result = shExec(if (isBack) "input keyevent 4" else "input keyevent 3")
        val label = if (isBack) "TX_PRESS_BACK" else "TX_PRESS_HOME"
        android.util.Log.i("bydmate_helper", "$label code=${result.code}")
        reply?.writeInt(if (result.code == 0) 0 else -1)
        reply?.writeInt(0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun setAppHiddenTransact(data: Parcel, reply: Parcel?): Boolean = runCatching {
        val pkg = data.readString() ?: ""
        val hidden = data.readInt()    // 1 = disable, 0 = enable
        // Hardcoded — ONLY the native BYD voice assistant family. Fully reversible
        // (pm enable) and touches no firmware. NOT a generic package-disable passthrough;
        // the caller may only name the launcher package or com.byd.vrassistant.
        // Validate the flag daemon-side too — a privileged shell-uid op must not
        // trust the caller. Only 0/1 are a defined state; reject anything else.
        val ok = if (pkg == "com.byd.vrassistant" && hidden in 0..1) {
            // The stock voice UI of Android 10 head units (DiLink 3.0), a single
            // package; the app asks for it only there and only when it is installed.
            // Same disable-user / enable pair as below, reversible.
            val cmd = if (hidden == 1) "pm disable-user --user 0" else "pm enable"
            shExec("$cmd \"\$1\"", pkg).code == 0
        } else if (pkg == NativeAssistant.AUTOVOICE && hidden in 0..1) {
            // `pm disable-user --user 0` force-stops the package and disables its
            // components so the framework stops routing the steering voice button to it.
            // `pm hide` left the already-running system assistant alive — the wheel
            // button still woke it. The competitor uses disable-user and suppresses the
            // assistant 100%; reversed with `pm enable`.
            val cmd = if (hidden == 1) "pm disable-user --user 0" else "pm enable"
            // The native assistant ships as a package FAMILY on Leopard 3: the launcher
            // (com.byd.autovoice), the wake/recognition engine (.engine) that actually
            // services the wheel mic button, and TTS output (.tts). Disabling only the
            // launcher leaves the wheel button live, so we disable the whole family.
            // Siblings come from NativeAssistant.AUTOVOICE_FAMILY, never caller input.
            // Success is gated on BOTH the launcher and the wake engine; TTS is
            // output-only and best-effort.
            val primaryOk = shExec("$cmd \"\$1\"", pkg).code == 0
            val engineOk = shExec("$cmd \"\$1\"", NativeAssistant.AUTOVOICE_ENGINE).code == 0
            shExec("$cmd \"\$1\"", NativeAssistant.AUTOVOICE_TTS)
            primaryOk && engineOk
        } else {
            false
        }
        reply?.writeInt(if (ok) 0 else -1)
        reply?.writeInt(0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }
}

/**
 * Enables or disables the Wi-Fi hotspot (TETHERING_WIFI = 0) via reflection.
 *
 * Ported from verified autovoice InterconnectionApiImpl (methods f()/l()). Requires
 * TETHER_PRIVILEGED which the shell uid holds. Needs on-car validation.
 *
 * Primary: android.net.BydTetheringInterface (hidden framework class on DiLink head units).
 * Legacy fallback: ConnectivityManager.startTethering/stopTethering via reflection
 * (deprecated API present on older builds).
 */
internal fun setHotspot(ctx: Context, enable: Boolean): Boolean {
    return try {
        // Primary path: BydTetheringInterface (hidden framework class, not in SDK).
        val bydCls = Class.forName("android.net.BydTetheringInterface")
        val bydInstance = bydCls.getMethod("getInstance", Context::class.java).invoke(null, ctx)
        if (enable) {
            // TetheringManager.TetheringRequest.Builder(0 = TETHERING_WIFI).build()
            val builderCls = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
            val builder = builderCls.getConstructor(Int::class.javaPrimitiveType).newInstance(0)
            val request = builderCls.getMethod("build").invoke(builder)
            val requestCls = Class.forName("android.net.TetheringManager\$TetheringRequest")
            val callbackCls = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
            // Build a no-op Proxy matching the verified autovoice pattern (inner class a in
            // InterconnectionApiImpl.java): logging-only onTetheringStarted/onTetheringFailed.
            // Passing null risks an NPE inside the BYD framework wrapper on the callback dispatch.
            val noOpCallback = java.lang.reflect.Proxy.newProxyInstance(
                callbackCls.classLoader,
                arrayOf(callbackCls)
            ) { _, _, _ -> null }
            // startTethering(TetheringRequest, Executor, StartTetheringCallback).
            // Autovoice passes (Executor) null here, but strict AOSP TetheringManager rejects a
            // null executor; a direct executor satisfies both a strict forwarder and a tolerant
            // BYD wrapper, and only ever runs the no-op callback dispatch.
            val directExecutor = java.util.concurrent.Executor { it.run() }
            bydCls.getMethod("startTethering", requestCls,
                java.util.concurrent.Executor::class.java, callbackCls)
                .invoke(bydInstance, request, directExecutor, noOpCallback)
        } else {
            // stopTethering(int type) — 0 = TETHERING_WIFI
            bydCls.getMethod("stopTethering", Int::class.javaPrimitiveType)
                .invoke(bydInstance, 0)
        }
        true
    } catch (primary: Throwable) {
        System.err.println("WARN: BydTetheringInterface failed, trying CM legacy: ${primary.message}")
        // Legacy fallback: ConnectivityManager.startTethering/stopTethering via reflection.
        try {
            val cm = ctx.getSystemService("connectivity") ?: return false
            if (enable) {
                val callbackCls = Class.forName("android.net.ConnectivityManager\$OnStartTetheringCallback")
                // OnStartTetheringCallback is an abstract CLASS (not an interface), so Proxy
                // cannot help. Autovoice used dexmaker to subclass it, which is unavailable here.
                // Stock AOSP ConnectivityManager.startTethering begins with
                // Objects.requireNonNull(callback, "OnStartTetheringCallback cannot be null."),
                // so this call will always throw on stock builds. Kept only as a last-resort
                // attempt for non-AOSP ROM variants that tolerate a null callback; accepted risk.
                cm.javaClass.getDeclaredMethod("startTethering",
                    Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, callbackCls)
                    .invoke(cm, 0, false, null)
            } else {
                val m = cm.javaClass.getDeclaredMethod("stopTethering", Int::class.javaPrimitiveType)
                m.isAccessible = true
                m.invoke(cm, 0)
            }
            true
        } catch (legacy: Throwable) {
            System.err.println("WARN: CM hotspot legacy fallback failed: ${legacy.message}")
            false
        }
    }
}

private val GLOBAL_SETTING_KEYS = setOf("sentrymode_enabled_switch", "enable_freeform_support", "auto_time_zone")

/**
 * Settings.Global whitelist for TX_PUT_GLOBAL_SETTING: the sentry-mode master switch, the
 * freeform windowing flag (direct cluster projection; the framework reads it once at boot) and
 * the automatic time zone switch (the user's time zone lock, #379: 0 = network zone ignored).
 * Values are bounded to 0/1. Anything else is rejected before any shell command runs.
 */
internal fun globalSettingAllowed(key: String, value: Int): Boolean =
    key in GLOBAL_SETTING_KEYS && value in 0..1

/** Keys [HelperBinderProtocol.TX_GET_GLOBAL_SETTING] may read back: the write whitelist's keys. */
internal fun globalSettingReadable(key: String): Boolean =
    key in GLOBAL_SETTING_KEYS

/** How long the read below waits for `settings get global` before it gives up on it. */
internal const val GLOBAL_SETTING_READ_TIMEOUT_MS = 2000L

/** A settings value is a handful of bytes; anything longer is not one and is not worth buffering. */
private const val GLOBAL_SETTING_READ_MAX_BYTES = 256

/**
 * Read side of [globalSettingAllowed]: the same narrow key set, so this stays a sentry/freeform
 * channel and not a generic settings passthrough. The shell call is bounded — this runs on the
 * binder thread the app blocks on, and a `settings` that never returns would pin it (and the
 * helper mutex behind it) forever. Not whitelisted, not a number, or the bound expired -> null,
 * and the caller refuses the toggle instead of guessing a state.
 */
internal fun readGlobalSetting(key: String): Int? {
    if (!globalSettingReadable(key)) return null
    val out = runCatching {
        shExecBounded("settings get global \"\$1\"", GLOBAL_SETTING_READ_TIMEOUT_MS, GLOBAL_SETTING_READ_MAX_BYTES, key)
    }.getOrElse { return null }
    return parseGlobalSettingValue(out)
}

/** First line of `settings get global` as an Int; "null", noise or a `[timeout …]` marker -> null. */
internal fun parseGlobalSettingValue(output: String): Int? =
    output.lineSequence().firstOrNull()?.trim()?.toIntOrNull()
