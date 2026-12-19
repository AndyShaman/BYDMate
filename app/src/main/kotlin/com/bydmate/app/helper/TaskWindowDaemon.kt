package com.bydmate.app.helper

import android.os.IBinder
import android.os.Parcel

/**
 * Task, windowing, freeform, and app-launch Binder verbs for [HelperDaemon].
 * Keeps all ActivityTaskManager / ActivityManager task operations behind one domain entry point.
 */
internal fun handleTaskWindowTransact(
    code: Int,
    data: Parcel,
    reply: Parcel?,
    daemonUserId: Int,
): Boolean = when (code) {
    HelperBinderProtocol.TX_GET_TASK_ID -> TaskWindowHandlers.getTaskId(data, reply)
    HelperBinderProtocol.TX_MOVE_TASK_TO_DISPLAY -> TaskWindowHandlers.moveTaskToDisplay(data, reply)
    HelperBinderProtocol.TX_SET_TASK_BOUNDS,
    HelperBinderProtocol.TX_SET_FOCUSED_TASK -> TaskWindowHandlers.boundsOrFocus(code, data, reply)
    HelperBinderProtocol.TX_SET_TASK_WINDOWING_MODE,
    HelperBinderProtocol.TX_SET_TASK_SPLIT_PRIMARY -> handleWindowingModeTransact(code, data, reply)
    HelperBinderProtocol.TX_LAUNCH_APP,
    HelperBinderProtocol.TX_LAUNCH_AND_FORCE -> TaskWindowHandlers.launch(code, data, reply)
    HelperBinderProtocol.TX_GET_TASK_STATE -> TaskWindowHandlers.getTaskState(data, reply)
    HelperBinderProtocol.TX_APP_SPLIT_SUPPORTED -> TaskWindowHandlers.appSplitSupported(data, reply)
    HelperBinderProtocol.TX_LAUNCH_FREEFORM -> TaskWindowHandlers.launchFreeform(data, reply)
    HelperBinderProtocol.TX_FORCE_STOP -> TaskWindowHandlers.forceStop(data, reply, daemonUserId)
    HelperBinderProtocol.TX_GET_TOP_PACKAGE,
    HelperBinderProtocol.TX_GET_TOP_TASK -> TaskWindowHandlers.topTask(code, reply)
    HelperBinderProtocol.TX_RAISE_FREEFORM_TASK -> TaskWindowHandlers.raiseFreeformTask(data, reply)
    else -> false
}

// Trailing activityType int: absent when the caller predates the split touch fix ->
// legacy RECENTS. Values other than STANDARD are coerced to RECENTS (conservative).
internal fun readTrailingPaneType(data: Parcel): Int {
    val raw = if (data.dataAvail() > 0) data.readInt() else ACTIVITY_TYPE_RECENTS
    return if (raw == ACTIVITY_TYPE_STANDARD) ACTIVITY_TYPE_STANDARD else ACTIVITY_TYPE_RECENTS
}

// Trailing preferredTaskId int of TX_GET_TASK_STATE / TX_RAISE_FREEFORM_TASK:
// absent on older clients -> -1 (no task id preference).
internal fun readTrailingPreferredTaskId(data: Parcel): Int {
    val raw = if (data.dataAvail() >= 4) data.readInt() else -1
    return if (raw > 0) raw else -1
}

// Trailing preferredDisplayId int of TX_GET_TASK_STATE:
// absent on older clients -> -1 (no display preference; 0 is a valid displayId).
internal fun readTrailingPreferredDisplayId(data: Parcel): Int {
    val raw = if (data.dataAvail() >= 4) data.readInt() else -1
    return if (raw >= 0) raw else -1
}

/**
 * Force-stops [packageName] via IActivityManager.forceStopPackage(pkg, userId=0).
 * Shell uid holds FORCE_STOP_PACKAGES. Fail-soft: any reflection failure throws (caller wraps
 * in runCatching). Used before freeform re-launch to clear a stale fullscreen invisible task
 * that resists windowing-mode changes (on-car: pressing Home leaves the app in fullscreen/invisible
 * state; am start --windowingMode 5 cannot coerce it; only force-stop + fresh start succeeds).
 *
 * Hidden-API note: daemon runs under app_process — reflection without HiddenApiBypass is fine.
 */
internal fun forceStopPackage(packageName: String, userId: Int = 0) {
    val amCls = Class.forName("android.app.ActivityManager")
    val iAm = checkNotNull(amCls.getMethod("getService").invoke(null)) {
        "ActivityManager.getService() returned null"
    }
    iAm.javaClass.getMethod("forceStopPackage", String::class.java, Int::class.javaPrimitiveType)
        .invoke(iAm, packageName, userId)
}

/**
 * Queries IStatusBarService.isAppSuportSplit (BYD extension, transaction code 82) for [packageName].
 * Shell uid holds STATUS_BAR, so this transact is permitted on DiLink head units.
 * Returns 0 or 1 on success; -1 when the statusbar service is unavailable or the call throws.
 */
private fun queryStatusBarSplitSupport(packageName: String): Int = runCatching {
    val smCls = Class.forName("android.os.ServiceManager")
    val statusBar: IBinder = smCls.getMethod("getService", String::class.java)
        .invoke(null, "statusbar") as? IBinder
        ?: return@runCatching -1
    val req = Parcel.obtain()
    val rep = Parcel.obtain()
    try {
        req.writeInterfaceToken("com.android.internal.statusbar.IStatusBarService")
        req.writeString(packageName)
        // transact returns false when the service does not handle this code (BYD extension absent).
        // An empty reply in that case would let readException/readInt silently return 0 -> wrong false.
        if (!statusBar.transact(82, req, rep, 0)) return@runCatching -1
        rep.readException()
        rep.readInt()
    } finally {
        req.recycle()
        rep.recycle()
    }
}.getOrElse { -1 }

private object TaskWindowHandlers {
    fun getTaskId(data: Parcel, reply: Parcel?): Boolean = runCatching {
        val pkg = data.readString() ?: ""
        val taskId = findTaskId(pkg)
        reply?.writeInt(0)
        reply?.writeInt(taskId)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun moveTaskToDisplay(data: Parcel, reply: Parcel?): Boolean {
        var logTaskId = -1
        var logDisplayId = -1
        return runCatching {
            val taskId = data.readInt()
            logTaskId = taskId
            val displayId = data.readInt()
            logDisplayId = displayId
            moveTaskToDisplayReflect(taskId, displayId)
            reply?.writeInt(0)
            reply?.writeInt(0)
            true
        }.getOrElse { t ->
            android.util.Log.w(
                "bydmate_helper",
                "TX_MOVE_TASK_TO_DISPLAY failed task=$logTaskId display=$logDisplayId",
                t,
            )
            reply?.writeInt(-1)
            reply?.writeInt(0)
            true
        }
    }

    fun boundsOrFocus(code: Int, data: Parcel, reply: Parcel?): Boolean {
        if (code == HelperBinderProtocol.TX_SET_TASK_BOUNDS) {
            return runCatching {
                val taskId = data.readInt()
                val l = data.readInt()
                val t = data.readInt()
                val r = data.readInt()
                val b = data.readInt()
                setTaskBoundsReflect(taskId, l, t, r, b)
                reply?.writeInt(0)
                reply?.writeInt(0)
                true
            }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }
        }
        var logTaskId = -1
        return runCatching {
            val taskId = data.readInt()
            logTaskId = taskId
            setFocusedTaskReflect(taskId)
            reply?.writeInt(0)
            reply?.writeInt(0)
            true
        }.getOrElse { t ->
            android.util.Log.w("bydmate_helper", "TX_SET_FOCUSED_TASK failed task=$logTaskId", t)
            reply?.writeInt(-1)
            reply?.writeInt(0)
            true
        }
    }

    fun launch(code: Int, data: Parcel, reply: Parcel?): Boolean = runCatching {
        val ok = if (code == HelperBinderProtocol.TX_LAUNCH_APP) {
            com.bydmate.app.helper.launchApp(data.readString() ?: "")
        } else {
            val pkg = data.readString() ?: ""
            val displayId = data.readInt()
            val width = data.readInt()
            val height = data.readInt()
            com.bydmate.app.helper.launchAndForce(pkg, displayId, width, height)
        }
        reply?.writeInt(if (ok) 0 else -1)
        reply?.writeInt(0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun getTaskState(data: Parcel, reply: Parcel?): Boolean = runCatching {
        val pkg = data.readString() ?: ""
        val preferredTaskId = readTrailingPreferredTaskId(data)
        val preferredDisplayId = readTrailingPreferredDisplayId(data)
        val state = findTaskState(pkg, preferredTaskId, preferredDisplayId)
        reply?.writeInt(0)                           // status = ok
        reply?.writeInt(state?.taskId ?: -1)         // -1 = no running task
        reply?.writeInt(state?.windowingMode ?: 0)
        reply?.writeInt(state?.left ?: 0)
        reply?.writeInt(state?.top ?: 0)
        reply?.writeInt(state?.right ?: 0)
        reply?.writeInt(state?.bottom ?: 0)
        // 7th int (additive): displayId. Old clients read only 6 ints and ignore the
        // trailing value (parcel reads are sequential). New client against an old daemon
        // sees no 7th int and defaults to 0 (main display; feature auto-disarms).
        reply?.writeInt(state?.displayId ?: 0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun appSplitSupported(data: Parcel, reply: Parcel?): Boolean = runCatching {
        val pkg = data.readString() ?: ""
        val result = queryStatusBarSplitSupport(pkg)
        if (result < 0) {
            reply?.writeInt(-1)
            reply?.writeInt(0)
        } else {
            reply?.writeInt(0)
            reply?.writeInt(result)
        }
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun launchFreeform(data: Parcel, reply: Parcel?): Boolean {
        // Parcel reads can throw too, so the log operands are captured as they arrive.
        var logPkg = ""
        var logDisplayId = -1
        return runCatching {
            val pkg = data.readString() ?: ""
            logPkg = pkg
            val displayId = data.readInt()
            logDisplayId = displayId
            val l = data.readInt()
            val t = data.readInt()
            val r = data.readInt()
            val b = data.readInt()
            val status = com.bydmate.app.helper.launchFreeform(
                pkg, displayId, l, t, r, b, readTrailingPaneType(data),
            )
            reply?.writeInt(status)
            reply?.writeInt(0)
            true
        }.getOrElse { t ->
            android.util.Log.w(
                "bydmate_helper",
                "TX_LAUNCH_FREEFORM failed pkg=$logPkg display=$logDisplayId",
                t,
            )
            reply?.writeInt(-1)
            reply?.writeInt(0)
            true
        }
    }

    fun forceStop(data: Parcel, reply: Parcel?, daemonUserId: Int): Boolean = runCatching {
        val pkg = data.readString() ?: ""
        forceStopPackage(pkg, if (pkg == HelperBinderProtocol.APP_PACKAGE) daemonUserId else 0)
        reply?.writeInt(0)
        reply?.writeInt(0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun topTask(code: Int, reply: Parcel?): Boolean =
        if (code == HelperBinderProtocol.TX_GET_TOP_PACKAGE) {
            runCatching {
                val pkg = topTaskPackage() ?: ""
                reply?.writeInt(0)
                reply?.writeString(pkg)
                true
            }.getOrElse { reply?.writeInt(-1); reply?.writeString(""); true }
        } else {
            runCatching {
                val info = topTaskInfo()
                if (info == null) {
                    reply?.writeInt(-1)
                } else {
                    reply?.writeInt(0)
                    reply?.writeString(info.pkg)
                    reply?.writeInt(info.taskId)
                    reply?.writeInt(info.windowingMode)
                    reply?.writeInt(info.activityType)
                    reply?.writeInt(info.displayId)
                    // Last: a client that predates the field stops reading before it.
                    reply?.writeInt(info.visible)
                }
                true
            }.getOrElse { reply?.writeInt(-1); true }
        }

    fun raiseFreeformTask(data: Parcel, reply: Parcel?): Boolean = runCatching {
        val pkg = data.readString() ?: ""
        val displayId = data.readInt()
        val paneType = readTrailingPaneType(data)
        val preferredTaskId = readTrailingPreferredTaskId(data)
        val ok = raiseFreeformTaskCore(
            pkg, displayId, paneType, ::resolveLaunchComponent, amShell,
            taskIdForPackage = { p ->
                findTaskState(p, preferredTaskId, preferredDisplayId = displayId)
                    ?.takeIf { it.displayId == displayId }
                    ?.taskId ?: -1
            },
            getActivityType = ::taskActivityType,
            sleep = { ms -> Thread.sleep(ms) },
            // Enables the non-destructive freeform probe before a retype remove.
            stateOf = { ti -> taskModeState(ti) },
        )
        reply?.writeInt(if (ok) 0 else -1)
        reply?.writeInt(0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }
}
