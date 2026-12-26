package com.bydmate.app.data.vehicle

import android.graphics.Rect
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import com.bydmate.app.data.autoservice.SentinelDecoder
import com.bydmate.app.data.nativestack.FidAddresses
import com.bydmate.app.diagnostics.DumpDiagnostics
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.helper.HelperBinderHolder
import com.bydmate.app.helper.DisplayDevice
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.helper.cells.CellListenResult
import com.bydmate.app.helper.cells.CellStreamSnapshot
import com.bydmate.app.helper.cells.readCellListenReply
import com.bydmate.app.helper.cells.readCellStreamSnapshot
import com.bydmate.app.helper.dtc.DtcScanStatus
import com.bydmate.app.helper.dtc.FirmwareStatus
import com.bydmate.app.helper.dtc.TpmsPlanEntry
import com.bydmate.app.helper.dtc.TpmsStatus
import com.bydmate.app.helper.dtc.readDtcScanStatus
import com.bydmate.app.helper.dtc.readFirmwareStatus
import com.bydmate.app.helper.dtc.readTpmsStatus
import com.bydmate.app.helper.offreport.OffReportStatus
import com.bydmate.app.helper.offreport.readOffReportStatus
import com.bydmate.app.helper.offreport.writeOffReportArm
import com.bydmate.app.helper.push.FID_REC_NO_ERROR
import com.bydmate.app.helper.push.FidPushResult
import com.bydmate.app.helper.push.FidPushStatus
import com.bydmate.app.helper.push.FidPushSub
import com.bydmate.app.helper.push.FidRecStart
import com.bydmate.app.helper.push.FidRecStatus
import com.bydmate.app.helper.push.readResultTable
import com.bydmate.app.helper.push.readRecStatus
import com.bydmate.app.helper.push.readStatusTable
import com.bydmate.app.helper.push.writeRecStartRequest
import com.bydmate.app.helper.push.writeSubscribeRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Looks the daemon up in ServiceManager by name. Null when it was never registered — which is
 * the normal state on firmwares that refuse addService to the shell domain (#64/#148), where the
 * daemon reaches us through [HelperBinderHolder] instead. Shared with the diagnostic dump so both
 * report the same transport.
 *
 * The hidden-API exemption for android.os.ServiceManager is installed in BYDMateApp.onCreate.
 */
internal fun helperServiceBinder(): IBinder? = try {
    val sm = Class.forName("android.os.ServiceManager")
    (sm.getMethod("getService", String::class.java)
        .invoke(null, HelperBinderProtocol.SERVICE_NAME) as? IBinder)
} catch (e: Exception) {
    Log.w("HelperClient", "getService failed: ${e.message}"); null
}

/** One autoservice read request for HelperClient.readBatch: transact code (5=getInt, 7=getFloat bits), device, fid. */
data class BatchReadItem(val tx: Int, val dev: Int, val fid: Int)

/**
 * TX_HUD_NAVI_STATUS answer: [outcome] is HelperBinderProtocol.HUD_NAVI_CALLED / _ABSENT / _THREW,
 * [sdkReturn] what sendAutoNaviStatus returned when it was called.
 */
data class HudNaviReply(val outcome: Int, val sdkReturn: Int) {
    /** The SDK took the status: called, and answered a non-negative code. */
    val accepted: Boolean get() = outcome == HelperBinderProtocol.HUD_NAVI_CALLED && sdkReturn >= 0
}

/**
 * TX_SET_SCREEN_BACKLIGHT answer: [outcome] is one of HelperBinderProtocol.SCREEN_BACKLIGHT_*,
 * [status] the last getPowerScreenStatus read (0 = off, 1 = on, -1 = none), [detail] the method
 * the daemon found and its reads, or the exception.
 */
data class ScreenBacklightReply(val outcome: Int, val status: Int, val detail: String)

/**
 * TX_SET_AUTO_VOICE answer (#353): [outcome] is one of HelperBinderProtocol.AUTO_VOICE_*, [detail]
 * the amp type the daemon read and the call it made, or the exception.
 */
data class AutoVoiceReply(val outcome: Int, val detail: String)

/** Result of TX_SET_CLUSTER_COVER: outcome is HelperBinderProtocol.COVER_*, detail is raw sendInfo return. */
data class ClusterCoverReply(val outcome: Int, val detail: Int = 0)

/** One TX_HUD_SDK call: the instrument SDK method way 3 makes after its raw writes, as OpenBYD does. */
sealed class HudSdkCall(val method: Int, val sdkName: String) {
    data class Guidance(val turnKind: Int, val distanceM: Int) :
        HudSdkCall(HelperBinderProtocol.HUD_SDK_GUIDANCE, "sendSimpleGuidanceInfo")
    data class PathName(val name: String) : HudSdkCall(HelperBinderProtocol.HUD_SDK_PATH_NAME, "sendNextPathName")
    data class RestRoute(val hours: Int, val minutes: Int, val mileageM: Long) :
        HudSdkCall(HelperBinderProtocol.HUD_SDK_REST_ROUTE, "sendRestRouteInfo")

    /** The request after the method selector, in the order the daemon reads it. */
    fun writeTo(p: Parcel) {
        p.writeInt(method)
        when (this) {
            is Guidance -> { p.writeInt(turnKind); p.writeInt(distanceM) }
            is PathName -> p.writeString(name)
            is RestRoute -> { p.writeInt(hours); p.writeInt(minutes); p.writeLong(mileageM) }
        }
    }
}

/**
 * Windowing state of a running task as reported by TX_GET_TASK_STATE.
 * [taskId] == -1 means the package has no running task (other fields are 0 in that case).
 * [displayId] is the Android display the task lives on: 0 = main screen, 2 = cluster fission
 * display on Leopard 3. Defaults to 0 when talking to an old daemon that does not send the 7th
 * int — the "departed" branch in SplitSessionManager is gated on displayId != 0, so it
 * auto-disarms against old daemons without any other configuration.
 */
data class SplitTaskState(
    val taskId: Int,
    val windowingMode: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val displayId: Int = 0,
)

/**
 * Outcome of a TX_SET_DISPLAY_DENSITY call. [ok] is the daemon's status for the `wm density`
 * write; [readback] is what `wm density -d <id>` printed right after it (empty against a daemon
 * that predates the readback, or when the command printed nothing). Diagnostic only — no caller
 * branches on the readback, it goes into the cluster journal.
 */
data class DensityResult(val ok: Boolean, val readback: String = "")

/**
 * WindowManager-side readback of the cluster displays (TX_CLUSTER_WM_DIAG), for the dump only.
 * [displays] is one `init=…` line per display, [taskConfig] the projected activity's last
 * reported configuration (or a single "(no ActivityRecord for …)" line).
 */
data class ClusterWmDiag(val displays: List<String>, val taskConfig: List<String>)

/**
 * Read-only diagnostic extras collected by the daemon for the dump header and sections
 * (TX_DUMP_DIAG_EXTRAS, Wave 1B): running PIDs of our app, filtered `/proc/bus/input/devices`
 * lines, and — when requested on a11y desync — filtered `dumpsys accessibility` /
 * `dumpsys activity services` lines.
 */
data class DumpDiagExtras(
    val runningPids: List<Int>,
    val inputDevices: List<String>,
    val a11yLines: List<String>,
)

/**
 * Raw read-only head-unit metrics read directly from procfs/sysfs by the helper daemon
 * (TX_READ_HU_METRICS, Wave 3B).
 */
data class HuRawMetrics(
    val procStatLine: String,
    val procMeminfoRaw: String,
    val thermalZonesRaw: String,
)

/**
 * One root task of the vehicle's native 3:7 split, as reported by TX_SPLIT37_AREA_INFO.
 * [rootTaskId] is the reparent target for [HelperClient.split37MoveTask]; the bounds are the
 * pane geometry the firmware itself gave that root (the narrow pane keeps its width across a swap).
 */
data class Split37Root(
    val rootTaskId: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/**
 * Snapshot of the native split areas (TX_SPLIT37_AREA_INFO).
 * [areaMode] is getScreenAreaInfoForMulti(): 3 = split on screen, 4 = fullscreen, -1 unreadable.
 * A pane is null when the firmware reports no root for that area or its bounds are unreadable.
 */
data class Split37AreaInfo(
    val areaMode: Int,
    val narrow: Split37Root?,
    val wide: Split37Root?,
    val full: Split37Root?,
)

/**
 * Diagnostic snapshot of one native split root and one task in it (TX_SPLIT37_ROOT_STATE), for
 * the journal only. Components are short flattened names (`pkg/.Activity`); every field is null
 * when the daemon could not read it. [children] are (taskId, name) in the framework's order.
 */
data class Split37RootState(
    val rootTop: String?,
    val rootVisible: Boolean?,
    val children: List<Pair<Int, String>>?,
    val taskVisible: Boolean?,
    val taskTop: String?,
)

/** Sanity cap on TX_SPLIT37_ROOT_STATE children: a pane root holds a handful of tasks. */
private const val MAX_SPLIT37_ROOT_CHILDREN = 64

/** Parses a TX_SPLIT37_ROOT_STATE reply; null on a non-OK status or a truncated parcel. */
private fun readSplit37RootState(reply: Parcel): Split37RootState? {
    if (reply.dataAvail() < 4) return null
    if (reply.readInt() != HelperBinderProtocol.SPLIT37_OK) return null
    val rootTop = reply.readString()
    if (reply.dataAvail() < 8) return null
    val rootVisible = visibilityFlag(reply.readInt())
    val count = reply.readInt()
    // A count past any real root is a foreign or corrupt parcel, not children to allocate.
    if (count > MAX_SPLIT37_ROOT_CHILDREN) return null
    val children = if (count < 0) null else List(count) {
        if (reply.dataAvail() < 4) return null
        reply.readInt() to reply.readString().orEmpty()
    }
    if (reply.dataAvail() < 4) return null
    val taskVisible = visibilityFlag(reply.readInt())
    val taskTop = reply.readString()
    return Split37RootState(
        rootTop?.takeIf { it.isNotEmpty() },
        rootVisible,
        children,
        taskVisible,
        taskTop?.takeIf { it.isNotEmpty() },
    )
}

/** Daemon visibility flag: 1 / 0, anything else (-1) = not read. */
private fun visibilityFlag(value: Int): Boolean? = when (value) {
    1 -> true
    0 -> false
    else -> null
}

/** Result of the daemon's direct freeform launch (TX_LAUNCH_FREEFORM). */
enum class FreeformLaunchResult { OK, UNAVAILABLE, FAILED }

/**
 * Outcome of TX_RAISE_FREEFORM_TASK, distinguishing the two failure modes the plain Boolean
 * [HelperClient.raiseFreeformTask] collapses into `false` (W6-F1 FIX-A):
 *
 *  - [REFUSED] — the daemon replied with a non-accepted status: it handled the TX but the
 *    `am start` raise did not run cleanly.
 *  - [NO_REPLY] — no usable reply at all: the daemon does not know the TX (pre-Task-N build),
 *    the binder call timed out, or the binder was dead.
 *  - [RAISED] — the daemon confirmed the raise command ran without error.
 *
 * Declaration order is deliberate: the conservative outcome comes first, so any default-valued
 * or partially initialised instance degrades to "treat as failure" rather than to a false success.
 */
enum class RaiseOutcome { REFUSED, NO_REPLY, RAISED }

/**
 * Snapshot of the top root task on display 0 as reported by TX_GET_TOP_TASK (Q3 / F-3).
 * [pkg] is the package name (from topActivity/baseActivity ComponentName).
 * [windowingMode] and [activityType] come from WindowConfiguration.
 * [displayId] is the Android display the task lives on: 0 = main, 2 = cluster fission on L3.
 * [visible] is RunningTaskInfo.isVisible; null when the daemon did not report it (one too old to
 * write the field, or a ROM without it) — the daemon lists MRU tasks, so a task nobody can see is
 * in there too, and a caller that cares must treat null as "do not know".
 * Null from [HelperClient.getTopTask] when the daemon is unreachable, too old (pre-Q3 daemon
 * makes transact return false → null), or no running task is found.
 */
data class TopTaskInfo(
    val pkg: String,
    val taskId: Int,
    val windowingMode: Int,
    val activityType: Int,
    val displayId: Int,
    val visible: Boolean? = null,
)

/**
 * Result of [HelperClient.dumpFids]. Distinguishes three failure kinds so
 * callers can surface honest error messages.
 */
sealed class DumpFidsResult {
    /** Dump assembled successfully from all chunks. */
    data class Success(val dump: String) : DumpFidsResult()

    /** Binder transact could not be completed on the first chunk — daemon unreachable,
     *  timed out, rejected (old daemon pre-Q4), or dead. */
    object BinderAbsent : DumpFidsResult()

    /** Daemon returned a non-zero status code, or chunked assembly was aborted mid-way
     *  (transact failed after at least one successful chunk). [detail] is a short
     *  technical description (e.g. "status=-1 at chunk 0" or "transact failed at chunk 2"). */
    data class ReadError(val detail: String) : DumpFidsResult()
}

/**
 * Thrown by [HelperClient.writeStatus] when its [beforeSend][HelperClient.writeStatus] guard
 * refuses the send from inside the transport lock, right before the transact. Lets
 * [VehicleApiImpl.doWriteOutcome] tell a guard refusal apart from every other write failure
 * (daemon unreachable, exception) without overloading the raw status int.
 */
class WriteGuardRefused : Exception()

/**
 * Reader handed to [HelperClient.writeStatus]'s beforeSend guard: a live speed re-check must go
 * through the daemon, not ADB — ADB's AutoserviceClient shares a `@Synchronized` monitor with
 * every other in-flight ADB call, and a guard blocked on THAT monitor cannot be interrupted by its
 * own [runInterruptible]/timeout, holding the write's transport mutex past its budget while every
 * unrelated helper call queues behind it (2026-09-27, review round 3). [HelperClientImpl] binds
 * this straight to its already-held transport lock (via `transactBodyUnlocked`), never to
 * [HelperClient.readBatch] — that would try to re-take the (non-reentrant) mutex the guard is
 * already running inside and deadlock.
 */
fun interface LockedReader {
    /** tx=7 (getFloat bits) read of [dev]/[fid]; null on any failure or sentinel bits — decoded
     *  exactly like NativeParsReader decodes a tx=7 batch reply. */
    suspend fun readFloat(dev: Int, fid: Int): Float?

    /** tx=5 (getInt) read of [dev]/[fid]: the raw value with error codes kept, as
     *  [HelperClient.read] gives it; null when the read failed. A reader that serves only the
     *  speed (a test fake) reads nothing here. */
    suspend fun readInt(dev: Int, fid: Int): Int? = null
}

/**
 * Client for the in-vehicle helper daemon registered as the `bydmate_helper`
 * binder service (ServiceManager.getService + IBinder.transact).
 *
 * read()/write()/isAlive() return null/false on any failure: daemon not
 * registered, dead binder, transact rejected by the daemon's uid gate, or
 * an autoservice error. Callers must treat null/false as "channel
 * unavailable, retry later".
 *
 * The hidden-API exemption for android.os.ServiceManager is installed in
 * BYDMateApp.onCreate — do NOT add HiddenApiBypass here.
 */
interface HelperClient {
    suspend fun read(dev: Int, fid: Int, tx: Int = 5): Long?

    /**
     * Reads all [items] through the daemon in ONE binder round-trip (TX_READ_BATCH).
     * Returns (status, value) per item in request order — raw, no sentinel filtering
     * (callers apply SentinelDecoder exactly as they would to a single read).
     * Null on any failure: daemon unreachable, timeout, old daemon without batch
     * support, count mismatch, or items outside [1, MAX_BATCH_ITEMS]. Never partial.
     */
    suspend fun readBatch(items: List<BatchReadItem>): List<Pair<Int, Int>>?
    suspend fun write(dev: Int, fid: Int, value: Int): Boolean
    /**
     * Raw autoservice setInt status (1 real, 0 no-op, <0 error, null daemon unreachable).
     * [beforeSend], when given, runs inside the transport mutex, immediately before EACH
     * transact attempt — a dead-binder retry re-checks it too, so no queue wait and no stale
     * verdict from before a retry can separate the check from the actual send. It is handed a
     * [LockedReader] bound to this same already-held lock, so a last-instant re-check reads a
     * live value through the daemon instead of a separate (and separately blockable) ADB call.
     * The guard gets its own bounded budget (GUARD_TIMEOUT_MS, well under the shared timeout) so
     * it cannot hold the mutex for long either. A false return, or a guard that does not finish
     * in time, skips the transact entirely and [writeStatus] throws [WriteGuardRefused].
     */
    suspend fun writeStatus(dev: Int, fid: Int, value: Int, beforeSend: (suspend (LockedReader) -> Boolean)? = null): Int?
    suspend fun isAlive(): Boolean

    /** Creates a VirtualDisplay backed by [surface]; returns its displayId (>0) or null. */
    suspend fun createVirtualDisplay(
        name: String, width: Int, height: Int, density: Int, flags: Int, surface: Surface,
    ): Int?
    suspend fun releaseVirtualDisplay(displayId: Int): Boolean
    suspend fun launchApp(packageName: String): Boolean
    /** Task id of [packageName]'s running task, or null if not running / channel unavailable. */
    suspend fun getTaskId(packageName: String): Int?
    suspend fun moveTaskToDisplay(taskId: Int, displayId: Int): Boolean
    suspend fun setTaskBounds(taskId: Int, left: Int, top: Int, right: Int, bottom: Int): Boolean
    suspend fun setFocusedTask(taskId: Int): Boolean
    /** [activityType] applies to the freeform direction only (see [HelperBinderProtocol.PANE_TYPE_STANDARD]);
     *  the fullscreen direction ignores it, hence the legacy RECENTS default. */
    suspend fun setTaskWindowingMode(
        taskId: Int, windowingMode: Int, activityType: Int = HelperBinderProtocol.PANE_TYPE_RECENTS,
    ): Boolean

    /**
     * Docks [taskId] into Android 10 split-screen-primary (windowing mode 3) (#385).
     * Always false on SDK > 29 (without calling the daemon), on any failure, or on an older daemon.
     */
    suspend fun setTaskSplitPrimary(taskId: Int): Boolean = false
    /**
     * Narrow appops grant to our own package: SYSTEM_ALERT_WINDOW (draw the cluster overlay)
     * and PROJECT_MEDIA (third-party access to the fission screen-projection display, else
     * getDisplay(clusterId) returns null). Returns true only if both grants succeed.
     */
    suspend fun grantOverlayPermission(): Boolean

    /** Self-grant android.permission.READ_LOGS via the daemon (development permission) so the
     *  in-app log recorder sees the daemon's logcat lines. Effective on the next process start. */
    suspend fun grantReadLogs(): Boolean
    /** Launches [packageName] on [displayId] and pins it (move+bounds+focus loop). Long-running. */
    suspend fun launchAndForce(packageName: String, displayId: Int, width: Int, height: Int): Boolean
    /**
     * Enables our steering-wheel accessibility service via the daemon (force re-bind of our entry in
     * Settings.Secure enabled_accessibility_services, never clobbering other apps' services). DiLink
     * has no a11y settings UI, so this is how the star-control toggle self-enables key filtering.
     */
    suspend fun enableAccessibilityService(): Boolean

    /**
     * Android 10 recovery for the a11y service parked in AccessibilityManagerService's
     * mBindingServices (DiLink 3.0/4.0 quickboot force-stop): the daemon force-stops our package,
     * re-enables the service and restarts our foreground service. Our own process dies mid-call,
     * so false (timeout / dead binder) is the normal outcome, not a failure signal.
     */
    suspend fun recoverAccessibilityService(): Boolean

    /**
     * Asks the daemon for one read-only cluster-display diagnostic snapshot (props, display lists,
     * projection services, SurfaceControl visibility) written to the daemon's logcat tag. Used on
     * cars where the cluster projection display never resolves, so an ordinary user log explains
     * why. Collection only: the daemon writes nothing and invokes no projection call.
     */
    suspend fun logClusterDisplayDiag(): Boolean

    /**
     * The firmware's full display inventory as the daemon reads it under shell uid (#194).
     * Needed on firmwares that whitelist DisplayManager per app, where the app uid sees display 0
     * only and the cluster surface is invisible to [android.hardware.display.DisplayManager].
     * Null when the daemon is unreachable, too old to know the TX, or answered a failure status;
     * an empty list means the dump carried no display at all.
     */
    suspend fun listDisplays(): List<DisplayDevice>?

    /**
     * DiLink 3.0: asks the daemon to create the cluster projection display (auto_container
     * sendInfo 16 -> pause -> 35, see [com.bydmate.app.helper.ClusterActivation]). Returns a
     * HelperBinderProtocol.CLUSTER_ACTIVATION_* outcome; UNSUPPORTED also for a daemon too old to
     * know the TX; null when the daemon did not answer in time (commands may have gone out).
     * The default keeps test doubles and foreign implementations on the "unsupported" side.
     */
    suspend fun activateClusterDisplay(): Int? = HelperBinderProtocol.CLUSTER_ACTIVATION_UNSUPPORTED

    /** Write [value] to Settings.Global [key] via `settings put global` under shell uid.
     *  Daemon-whitelisted to sentrymode_enabled_switch and enable_freeform_support. */
    suspend fun putGlobalSetting(key: String, value: Int): Boolean

    /** Reads Settings.Global [key] back through the daemon; null when it is unreadable or the
     *  daemon is too old to answer. Same whitelist as [putGlobalSetting]. */
    suspend fun getGlobalSetting(key: String): Int?

    /** Disable ([hidden]=true) or re-enable the native BYD assistant family via `pm disable-user/enable`
     *  under shell uid. Daemon-whitelisted to com.byd.autovoice (+ .engine/.tts) and
     *  com.byd.vrassistant. Reversible. */
    suspend fun setAppHidden(packageName: String, hidden: Boolean): Boolean

    /**
     * Enables our MediaSessionListenerService stub via the daemon (force re-bind of our entry in
     * Settings.Secure enabled_notification_listeners, never clobbering other apps' listeners).
     * Grants MediaSessionManager.getActiveSessions() access, needed for real Yandex Music playback
     * control. Mirrors enableAccessibilityService.
     */
    suspend fun enableNotificationListenerAccess(): Boolean

    /** First half of the listener rebind (#325): disallows our own listener through the daemon;
     *  [enableNotificationListenerAccess] gives it back. False on an old daemon without the op. */
    suspend fun disallowNotificationListener(): Boolean = false

    /** The «Назад» action: one system Back key press through the daemon. False on an old daemon. */
    suspend fun pressBack(): Boolean = false

    /** The «Домой» action: one system Home key press through the daemon. False on an old daemon. */
    suspend fun pressHome(): Boolean = false

    /** Powers the cluster compositor on/off via auto_container (Wave P). True on daemon status 0. */
    suspend fun setClusterContainerMode(on: Boolean): Boolean

    /** Enable or disable the Wi-Fi hotspot (TETHERING_WIFI) via the daemon (shell uid holds
     *  TETHER_PRIVILEGED). True on daemon status 0. Needs on-car validation. */
    suspend fun setHotspot(enable: Boolean): Boolean

    /** Central screen backlight on / off inside the daemon (TX_SET_SCREEN_BACKLIGHT, #275). Null
     *  when the daemon is unreachable or too old to know the transaction; [isAlive] tells the
     *  two apart. */
    suspend fun setScreenBacklight(on: Boolean): ScreenBacklightReply?

    /** Stock-assistant voice duck state inside the daemon (TX_SET_AUTO_VOICE, #353).
     *  Null when the daemon is unreachable; AUTO_VOICE_UNSUPPORTED when it is too old to know
     *  the transaction. */
    suspend fun setAutoVoiceActive(active: Boolean): AutoVoiceReply?

    /** Starts the daemon's manual fault-code scan (TX_DTC_SCAN_START): 0 started, 1 busy, -1 refused,
     *  -2 daemon too old to know the code; null when the daemon is unreachable. */
    suspend fun dtcScanStart(gearDev: Int, gearFid: Int): Int? = null

    /** State and raw answers of the fault-code scan (TX_DTC_SCAN_STATUS); null when unreachable. */
    suspend fun dtcScanStatus(): DtcScanStatus? = null

    /** Starts the daemon's erase of the stored codes of [addrs] (TX_DTC_ERASE_START): 0 started,
     *  1 busy, -1 refused, -2 daemon too old to know the code; null when the daemon is unreachable. */
    suspend fun dtcEraseStart(gearDev: Int, gearFid: Int, speedDev: Int, speedFid: Int, addrs: IntArray): Int? = null

    /** Starts the daemon's read of the tyre-sensor IDs (TX_TPMS_READ_START): 0 started, 1 busy,
     *  -1 refused, -2 daemon too old to know the code; null when the daemon is unreachable. */
    suspend fun tpmsReadStart(gearDev: Int, gearFid: Int): Int? = null

    /** Starts the daemon's write of [plan] (TX_TPMS_WRITE_START), sent once with no retry on a dead
     *  binder: 0 started, 1 busy, -1 refused, -2 daemon too old; null when unreachable. */
    suspend fun tpmsWriteStart(gearDev: Int, gearFid: Int, speedDev: Int, speedFid: Int, plan: List<TpmsPlanEntry>): Int? = null

    /** Starts the daemon's tyre access probe (TX_TPMS_PROBE_START), sent once: replies as [tpmsWriteStart]. */
    suspend fun tpmsProbeStart(gearDev: Int, gearFid: Int, speedDev: Int, speedFid: Int): Int? = null

    /** State and raw answers of the last tyre job (TX_DIAG_JOB_STATUS); null when unreachable. */
    suspend fun tpmsStatus(): TpmsStatus? = null

    /** Firmware check start (TX 70): 0 ok, 1 busy, -1 refused, -2 not handled (old daemon); null unreachable. */
    suspend fun firmwareStart(gearDev: Int, gearFid: Int): Int? = null

    /** State and raw answers of the last firmware check (TX_DIAG_JOB_STATUS, firmware part); null when unreachable. */
    suspend fun firmwareStatus(): FirmwareStatus? = null

    /**
     * Direct freeform launch: find-or-launch [packageName], switch its task to freeform,
     * move it to [displayId] with the given window bounds and focus it. UNAVAILABLE = the
     * freeform switch was rejected (enable_freeform_support not active yet; takes effect after
     * a head-unit reboot) — callers fall back to the VirtualDisplay pipeline. Long-running.
     *
     * [activityType] decides how the task is typed: [HelperBinderProtocol.PANE_TYPE_STANDARD]
     * for split panes (own root task → own input shield), [HelperBinderProtocol.PANE_TYPE_RECENTS]
     * for cluster projection (no freeform caption).
     */
    suspend fun launchFreeform(
        packageName: String, displayId: Int, left: Int, top: Int, right: Int, bottom: Int,
        activityType: Int,
    ): FreeformLaunchResult

    /** `wm density` override on a NON-default display via the daemon; [density] 0 = reset.
     *  Maps the projection scale regulator onto the real cluster display in direct mode.
     *  The result carries the daemon's `wm density -d <id>` readback for the cluster journal. */
    suspend fun setDisplayDensity(displayId: Int, density: Int): DensityResult

    /**
     * WindowManager's own view of the displays plus the projected activity's last reported
     * configuration, read by the daemon under shell uid for the diagnostic dump ([projectedPkg]
     * decides which ActivityRecord is looked up). Null when the daemon is unreachable or too old
     * to know the transaction. Diagnostic only: nothing is written on the car.
     */
    suspend fun clusterWmDiag(projectedPkg: String): ClusterWmDiag?

    /**
     * Reads the windowing state (taskId, windowingMode, bounds, displayId) for [packageName]'s
     * running task. Selection order when multiple tasks exist: [preferredTaskId] (> 0) first, then
     * [preferredDisplayId] (>= 0), then MRU fallback.
     * Returns null when the daemon is unreachable or the call fails (status ≠ 0).
     * Returns a [SplitTaskState] with taskId == -1 when no task is running for that package.
     */
    suspend fun getTaskState(
        packageName: String,
        preferredTaskId: Int = -1,
        preferredDisplayId: Int = -1,
    ): SplitTaskState?

    /**
     * Queries the BYD statusbar extension (IStatusBarService tx 82) to check whether
     * [packageName] is eligible for split-screen on this head unit.
     * Returns null when the channel is unavailable (daemon unreachable, exception in statusbar call).
     */
    suspend fun isAppSplitSupported(packageName: String): Boolean?

    /**
     * Force-stops [packageName] via IActivityManager.forceStopPackage (shell uid holds
     * FORCE_STOP_PACKAGES). Clears a stale fullscreen task before a freeform re-launch so the
     * daemon's resolveOrLaunchTask creates a fresh task that accepts freeform windowing.
     * Returns true on daemon status 0; false on failure or daemon unreachable (fail-soft).
     */
    suspend fun forceStop(packageName: String): Boolean

    /**
     * Version code the running daemon was compiled with (BuildConfig.VERSION_CODE, frozen at spawn
     * time since CLASSPATH is fixed to the APK that spawned it). Returns null when the daemon is
     * unreachable, the binder transact fails, or the daemon is too old to handle TX_GET_VERSION
     * (an old daemon makes transact return false, which propagates as null). Used by
     * HelperBootstrap to detect stale daemons after an APK update.
     */
    suspend fun daemonVersion(): Long?

    /**
     * Tells the daemon this process now holds its Binder, so it stops re-announcing it by
     * broadcast (#64/#148). Returns the daemon's status (0 = registered), or null against a
     * daemon too old for TX_REGISTER_CLIENT — non-fatal, that daemon just keeps re-announcing.
     */
    suspend fun registerClient(): Int?

    /**
     * Returns the package name of the currently foreground (top-of-stack) task, or null when the
     * daemon is unreachable, transact fails, or the daemon pre-dates TX_GET_TOP_PACKAGE (an old
     * daemon makes transact return false → null, which the media-key poll treats as "not
     * mediacenter → skip"). An empty string means no top task found. Used by the media-key
     * reroute guard to reliably detect when com.byd.mediacenter has actually surfaced, as opposed
     * to merely residing in recents with WINDOWING_MODE_FULLSCREEN (its background state).
     */
    suspend fun getTopTaskPackage(): String?

    /**
     * Non-blocking variant of [getTopTaskPackage]: uses [kotlinx.coroutines.sync.Mutex.tryLock]
     * instead of waiting. Returns null immediately when the HelperClient mutex is already held by
     * a concurrent call (e.g. [setFocusedTask] inside [SplitSessionManager.reAssertSplitZOrder]).
     * Used by the 10 Hz media-key poll tick so it never queues behind a 2 s Binder timeout.
     */
    suspend fun getTopTaskPackageOrSkip(): String?

    /**
     * Raises the pane task for [pkg] to front via the daemon's `am start --windowingMode 5
     * [--activityType 3] --display [displayId] -n <component>` path, relaunching it if its
     * activityType diverges from [activityType]. Returns true when the daemon confirms the
     * raise command ran without error.
     *
     * An old daemon without TX_RAISE_FREEFORM_TASK makes transact return false → returns false.
     * Callers (reAssertSplitZOrder) treat false as "fall back to setFocusedTask" so 386-era
     * behavior is preserved when talking to a pre-Task-N daemon.
     */
    suspend fun raiseFreeformTask(
        pkg: String,
        displayId: Int = 0,
        activityType: Int,
        preferredTaskId: Int = -1,
    ): Boolean

    /**
     * Same call as [raiseFreeformTask], but reports WHY a raise did not happen (W6-F1 FIX-A).
     * [SplitSessionManager]'s restart path needs the distinction: a daemon that refused the raise
     * and a daemon that never answered both mean "this task will not come to front", and handing
     * the same live pane task to [launchFreeform] would silently report success while the pane
     * stays behind the backdrop. See [RaiseOutcome].
     */
    suspend fun raiseFreeformTaskDetailed(
        pkg: String,
        displayId: Int = 0,
        activityType: Int,
        preferredTaskId: Int = -1,
    ): RaiseOutcome

    /**
     * Reflects all static int/long constants out of the BYD SDK classes
     * (android.hardware.bydauto.BYDAutoFeatureIds + BYDAutoConstants and their inner classes)
     * via the daemon and assembles them as sorted "ClassName.FIELD=value" lines joined with `\n`.
     *
     * Uses chunked TX_DUMP_FIDS transport (Q4) to avoid the binder transaction size limit.
     * Returns [DumpFidsResult.BinderAbsent] when the daemon is unreachable, timed out, or too
     * old (pre-Q4 daemon makes transact return false on the first chunk).
     * Returns [DumpFidsResult.ReadError] when the daemon signals a non-zero status code or when
     * assembly is aborted mid-way.
     * Returns [DumpFidsResult.Success] with an empty string on non-BYD firmware (classes absent).
     * The dump contains only SDK constant names/values: no VIN, no location, no personal data.
     */
    suspend fun dumpFids(): DumpFidsResult

    /**
     * Returns the windowing state of the top root task on the primary display via the daemon's
     * TX_GET_TOP_TASK handler (Q3 / F-3). Used by SplitSessionManager to detect when a foreign
     * fullscreen app has covered the active split session.
     *
     * Returns null when the daemon is unreachable, too old (pre-Q3 daemon makes transact return
     * false → null, so COVERED detection auto-disarms against old daemons), or no task is found.
     */
    suspend fun getTopTask(): TopTaskInfo?

    /**
     * Raises the vehicle's native 3:7 split (TX_SPLIT37_ENTER) and returns the area mode read
     * right after the call: 3 = split is on screen, 4 = still fullscreen.
     *
     * Null on any transport failure and on a daemon that does not know the verb (an old daemon
     * makes transact return false) — callers must read null as "daemon outdated / native split
     * unavailable through this channel", never as a firmware verdict about the split itself.
     * Null also covers every non-OK daemon status: SPLIT37_FAILED and SPLIT37_UNSUPPORTED are
     * indistinguishable here, the two are told apart only in the daemon's log.
     */
    suspend fun split37Enter(): Int?

    /**
     * Geometry of the native split areas (TX_SPLIT37_AREA_INFO): the narrow pane, the wide pane
     * and the fullscreen root, plus the current area mode. Null on any transport failure or on any
     * non-OK daemon status — SPLIT37_FAILED and SPLIT37_UNSUPPORTED (firmware without the split
     * surface) both arrive as null, the two are told apart only in the daemon's log.
     */
    suspend fun split37AreaInfo(): Split37AreaInfo?

    /**
     * Reparents [taskId] into the native split root [rootTaskId] and, when [bounds] is a non-empty
     * rect, resizes the task to it (TX_SPLIT37_MOVE_TASK). Pass null to move without resizing.
     * [toTop] false parks the task at the bottom of the root instead of raising it — the first half
     * of the bounce that gives a task already living in that root a new order.
     * False on any transport failure and on any non-OK daemon status (SPLIT37_FAILED and
     * SPLIT37_UNSUPPORTED are indistinguishable here — see the daemon's log).
     */
    suspend fun split37MoveTask(
        taskId: Int,
        rootTaskId: Int,
        bounds: Rect?,
        toTop: Boolean = true,
    ): Boolean

    /**
     * Area [taskId] currently lives in (TX_SPLIT37_TASK_AREA): 1 = narrow pane, 2 = wide pane,
     * 4 = fullscreen (the task escaped the split). Null on any transport failure and on any non-OK
     * status (SPLIT37_FAILED and SPLIT37_UNSUPPORTED are indistinguishable here — see the log).
     */
    suspend fun split37TaskArea(taskId: Int): Int?

    /**
     * Swaps the two split sides (TX_SPLIT37_SWAP). The roots keep their sizes, so the narrow pane
     * simply changes edge. False on any transport failure and on any non-OK daemon status
     * (SPLIT37_FAILED and SPLIT37_UNSUPPORTED are indistinguishable here — see the daemon's log).
     */
    suspend fun split37Swap(): Boolean

    /**
     * Switches the split container mode (TX_SPLIT37_CHANGE_MODE): 102 hands the whole screen to the
     * wide container, which is how the split leaves the screen. Returns the area mode read right
     * after the call: 1 = only the narrow container, 2 = only the wide one, 3 = split, 4 = fullscreen.
     *
     * Null on any transport failure and on a daemon that does not know the verb (an old daemon makes
     * transact return false), exactly like [split37Enter] — callers must read null as "daemon
     * outdated", never as a firmware verdict. Null also covers every non-OK daemon status.
     */
    suspend fun split37ChangeMode(mode: Int): Int?

    /**
     * What stands in the split root [rootTaskId] and whether [taskId] is visible
     * (TX_SPLIT37_ROOT_STATE) — a read for the journal, never a decision input. Null on any
     * transport failure, any non-OK status and on a daemon that does not know the verb.
     */
    suspend fun split37RootState(rootTaskId: Int, taskId: Int): Split37RootState?

    /**
     * Installs the fid push subscription (TX_PUSH_SUBSCRIBE): [callback] is the app binder the
     * daemon pushes events to, [subs] the resolved fid/device pairs. Returns the daemon's
     * per-fid outcome table, or null when the daemon is unreachable or does not know the verb.
     */
    suspend fun pushSubscribe(callback: IBinder, subs: List<FidPushSub>): List<FidPushResult>?

    /** Live push counters for the dump (TX_PUSH_STATUS); null when the daemon is unreachable. */
    suspend fun pushStatus(): FidPushStatus?

    /**
     * Starts the diagnostic fid recorder (TX_REC_START) over [devices], or over every known device
     * when the array is empty. Returns how many devices were attempted and how many fids came back
     * registered, or null when the daemon is unreachable or does not know the verb.
     */
    suspend fun recStart(devices: IntArray): FidRecStart?

    /** Stops the recorder (TX_REC_STOP). False on any transport failure. */
    suspend fun recStop(): Boolean

    /** Live recorder counters (TX_REC_STATUS); null when the daemon is unreachable. */
    suspend fun recStatus(): FidRecStatus?

    /**
     * Arms the power-off Telegram report (TX_OFFREPORT_ARM); [lateMark] is the line a report
     * delivered later carries, with `{{time}}`. False when the daemon is unreachable or too old to
     * know the verb; [isAlive] tells the two apart.
     */
    suspend fun offReportArm(id: String, token: String, chatId: Long, text: String, lateMark: String): Boolean

    /**
     * Drops the armed power-off report and the pending ones (TX_OFFREPORT_DISARM). False on any
     * transport failure, and while the daemon could not delete every pending file.
     */
    suspend fun offReportDisarm(): Boolean

    /** Where report [id] stands in the daemon (TX_OFFREPORT_STATUS); null when there is no answer. */
    suspend fun offReportStatus(id: String): OffReportStatus?

    /**
     * Arms or disarms the power-off wiper raise in the daemon (TX_OFF_WIPER_ARM), passing the
     * resolved gear and speed read addresses. False when the daemon is unreachable or too old to
     * know the verb.
     */
    suspend fun offWiperArm(armed: Boolean): Boolean = false

    /**
     * BYDAutoInstrumentDevice.sendAutoNaviStatus([status]) inside the daemon (TX_HUD_NAVI_STATUS);
     * [HelperBinderProtocol.HUD_NAVI_PROBE] only asks whether the firmware has the method. Null
     * when the daemon is unreachable or too old to know the transaction; [isAlive] tells the two
     * apart.
     */
    suspend fun hudNaviStatus(status: Int): HudNaviReply?

    /** Way 3's instrument SDK [call] inside the daemon (TX_HUD_SDK); null when the daemon is
     *  unreachable or too old to know the transaction. */
    suspend fun hudSdk(call: HudSdkCall): HudNaviReply?

    /** Raw autoservice setBuffer status (transact 14); null when the daemon is unreachable or too old. */
    suspend fun writeBufferStatus(dev: Int, fid: Int, bytes: ByteArray): Int?

    /** Sets the cluster music card cover art from raw PNG bytes (TX_SET_CLUSTER_COVER, #425).
     *  Null when the daemon is unreachable or too old to handle the transaction. */
    suspend fun setClusterCover(png: ByteArray): ClusterCoverReply? = null

    /** Re-sends the last cover path without re-transferring PNG bytes (TX_SET_CLUSTER_COVER, #425). */
    suspend fun reassertClusterCover(): ClusterCoverReply? = null

    /** Clears the cluster music card cover back to "default" and removes staged PNGs (#425). */
    suspend fun clearClusterCover(): ClusterCoverReply? = null

    /**
     * Read-only diagnostic extras for the dump header and sections (TX_DUMP_DIAG_EXTRAS, Wave 1B).
     * When [includeA11y] is false, the daemon skips the two accessibility dumpsys calls.
     * Null when the daemon is unreachable or too old to know the transaction.
     */
    suspend fun dumpDiagExtras(includeA11y: Boolean): DumpDiagExtras? = null

    /**
     * Read-only head-unit metrics from procfs/sysfs via the helper daemon (TX_READ_HU_METRICS, Wave 3B).
     * Null when the daemon is unreachable or too old to know the transaction.
     */
    suspend fun readHuMetrics(): HuRawMetrics? = null

    /**
     * Read-only bounded top-process snapshot via the helper daemon (TX_READ_TOP_PROCS, Wave 3B).
     * Null when the daemon is unreachable or too old to know the transaction.
     */
    suspend fun readTopProcs(): String? = null

    /**
     * Starts or stops the daemon's read-only per-cell stream (TX_CELL_STREAM_LISTEN). Null when
     * the daemon is unreachable or too old to know the transaction.
     */
    suspend fun cellStreamListen(enable: Boolean): CellListenResult? = null

    /**
     * The cells the daemon's stream assembled so far (TX_CELL_STREAM_SNAPSHOT); every call keeps
     * the stream alive. Null when the daemon is unreachable, too old, or failed.
     */
    suspend fun cellStreamSnapshot(declaredCellCount: Int = 0, declaredTempCount: Int = 0): CellStreamSnapshot? = null
}

@Singleton
@Suppress("LargeClass") // every app call into the shell-uid daemon, one transaction each
open class HelperClientImpl @Inject constructor() : HelperClient {
    private val mutex = PriorityMutex()
    @Volatile private var cached: IBinder? = null
    /** Last transport reported by [noteSource] — kept so the log line is printed only on change. */
    @Volatile private var lastSource: String? = null
    /** The daemon binder the trace last reported, so it records a change, not every lookup. */
    @Volatile private var tracedBinder: IBinder? = null
    /** Which write lines reach logcat: every sparse write, a streaming fid once a minute. */
    private val writeLogGate = WriteLogGate()

    /** Test seam: invoked right before every attempt to acquire [mutex] in [transactParsed],
     *  i.e. right before the write path takes the lock — lets a test observe "about to enter the
     *  queue" deterministically instead of racing a countdown placed before the whole call
     *  (2026-09-27, review round 3). No-op in production. */
    @Volatile internal var onBeforeLock: (() -> Unit)? = null

    /** Test seam: read-only view of whether [mutex] is currently held, so a test can prove a
     *  guard read ran WHILE the transport lock was held, by ordering rather than by a wall-clock
     *  wait (2026-09-27, review round 5). No production behaviour depends on this. */
    internal val transportLockedForTest: Boolean get() = mutex.isLocked

    /** Bound to [transactBodyUnlocked] (never [readBatch]) so a guard's beforeSend can read a
     *  live value through the daemon without re-taking the mutex it is already running inside. */
    private val lockedReader = object : LockedReader {
        override suspend fun readFloat(dev: Int, fid: Int): Float? =
            readLocked(tx = 7, dev, fid)?.let(SentinelDecoder::parseFloatFromShellInt) // 7 = getFloat bits
        override suspend fun readInt(dev: Int, fid: Int): Int? = readLocked(tx = 5, dev, fid)
    }

    /** Intermediate holder for one TX_DUMP_FIDS chunk reply (chunked transport, Q4). */
    private data class DumpChunkReply(val status: Int, val totalLength: Int, val bytes: ByteArray?)

    override suspend fun read(dev: Int, fid: Int, tx: Int): Long? =
        transact(HelperBinderProtocol.TX_READ) { it.writeInt(tx); it.writeInt(dev); it.writeInt(fid) }
            ?.let { (status, value) -> if (readAccepted(status)) value.toLong() else null }

    override suspend fun readBatch(items: List<BatchReadItem>): List<Pair<Int, Int>>? {
        if (items.isEmpty() || items.size > HelperBinderProtocol.MAX_BATCH_ITEMS) return null
        return transactParsed(
            HelperBinderProtocol.TX_READ_BATCH,
            writeArgs = { p ->
                p.writeInt(items.size)
                items.forEach { p.writeInt(it.tx); p.writeInt(it.dev); p.writeInt(it.fid) }
            },
            timeoutMs = BATCH_TIMEOUT_MS,
        ) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed null
            val n = reply.readInt()
            if (n != items.size || reply.dataAvail() < n * 8) return@transactParsed null
            List(n) { reply.readInt() to reply.readInt() }
        }
    }

    override suspend fun writeStatus(dev: Int, fid: Int, value: Int, beforeSend: (suspend (LockedReader) -> Boolean)?): Int? {
        val status = transactParsed(HelperBinderProtocol.TX_WRITE, {
            it.writeInt(dev); it.writeInt(fid); it.writeInt(value)
        }, beforeSend = beforeSend) { reply -> if (reply.dataAvail() >= 4) reply.readInt() else null }
        // status forwarded from the autoservice setInt return code: 1 = real action,
        // 0 = accepted no-op (fid ineffective on this trim), <0 = error, null =
        // daemon unreachable. INFO so a "green" automation that physically did
        // nothing (no-op) is distinguishable from one that actually moved the actuator.
        // Streaming writers (music card progress, HUD guidance) get a line a minute (WriteLogGate).
        val accepted = status != null && writeAccepted(status)
        writeLogGate.onWrite("$dev:$fid", status, accepted, SystemClock.elapsedRealtime())?.let { quiet ->
            Log.i(TAG, "write dev=$dev fid=$fid value=$value status=$status accepted=$accepted" +
                if (quiet > 0) " (+$quiet unlogged)" else "")
        }
        return status
    }

    override suspend fun write(dev: Int, fid: Int, value: Int): Boolean =
        writeStatus(dev, fid, value)?.let { writeAccepted(it) } ?: false

    override suspend fun isAlive(): Boolean =
        transact(HelperBinderProtocol.TX_PING) { }
            ?.let { (status, _) -> readAccepted(status) } ?: false

    override suspend fun createVirtualDisplay(
        name: String, width: Int, height: Int, density: Int, flags: Int, surface: Surface,
    ): Int? = transactParsed(HelperBinderProtocol.TX_CREATE_VIRTUAL_DISPLAY, { d ->
        d.writeString(name); d.writeInt(width); d.writeInt(height); d.writeInt(density); d.writeInt(flags)
        surface.writeToParcel(d, 0)
    }) { reply ->
        val status = if (reply.dataAvail() >= 4) reply.readInt() else return@transactParsed null
        val id = if (reply.dataAvail() >= 4) reply.readInt() else -1
        if (readAccepted(status) && id > 0) id else null
    }

    override suspend fun releaseVirtualDisplay(displayId: Int): Boolean =
        statusOk(HelperBinderProtocol.TX_RELEASE_VIRTUAL_DISPLAY) { it.writeInt(displayId) }

    override suspend fun launchApp(packageName: String): Boolean =
        statusOk(HelperBinderProtocol.TX_LAUNCH_APP) { it.writeString(packageName) }

    override suspend fun getTaskId(packageName: String): Int? =
        transact(HelperBinderProtocol.TX_GET_TASK_ID) { it.writeString(packageName) }
            ?.let { (status, value) -> if (readAccepted(status) && value > 0) value else null }

    override suspend fun moveTaskToDisplay(taskId: Int, displayId: Int): Boolean =
        statusOk(HelperBinderProtocol.TX_MOVE_TASK_TO_DISPLAY) { it.writeInt(taskId); it.writeInt(displayId) }

    override suspend fun setTaskBounds(taskId: Int, left: Int, top: Int, right: Int, bottom: Int): Boolean =
        statusOk(HelperBinderProtocol.TX_SET_TASK_BOUNDS) {
            it.writeInt(taskId); it.writeInt(left); it.writeInt(top); it.writeInt(right); it.writeInt(bottom)
        }

    override suspend fun setFocusedTask(taskId: Int): Boolean =
        statusOk(HelperBinderProtocol.TX_SET_FOCUSED_TASK) { it.writeInt(taskId) }

    // FORCE_TIMEOUT_MS, not the default 2s: on ROMs without the binder API (DiLink 5 removed
    // setTaskWindowingMode with AOSP S) the daemon restores fullscreen by removing the stack and
    // relaunching via `am start` with a settle pause — well over the 2s default.
    override suspend fun setTaskWindowingMode(taskId: Int, windowingMode: Int, activityType: Int): Boolean =
        transactParsed(HelperBinderProtocol.TX_SET_TASK_WINDOWING_MODE, {
            it.writeInt(taskId); it.writeInt(windowingMode); it.writeInt(activityType)
        }, timeoutMs = FORCE_TIMEOUT_MS) { reply ->
            val status = if (reply.dataAvail() >= 4) reply.readInt() else return@transactParsed false
            readAccepted(status)
        } ?: false

    override suspend fun setTaskSplitPrimary(taskId: Int): Boolean {
        val sdk = android.os.Build.VERSION.SDK_INT
        if (sdk > SPLIT_PRIMARY_MAX_SDK) {
            Log.i(TAG, "setTaskSplitPrimary task=$taskId ok=false (sdk=$sdk)")
            return false
        }
        val ok = if (taskId <= 0) {
            false
        } else {
            transactParsed(HelperBinderProtocol.TX_SET_TASK_SPLIT_PRIMARY, { it.writeInt(taskId) }) { reply ->
                reply.dataAvail() >= 4 && reply.readInt() == 0
            } ?: false
        }
        Log.i(TAG, "setTaskSplitPrimary task=$taskId ok=$ok")
        return ok
    }

    override suspend fun grantOverlayPermission(): Boolean =
        statusOk(HelperBinderProtocol.TX_GRANT_OVERLAY_PERMISSION) { }

    override suspend fun grantReadLogs(): Boolean =
        statusOk(HelperBinderProtocol.TX_GRANT_READ_LOGS) { }

    override suspend fun launchAndForce(packageName: String, displayId: Int, width: Int, height: Int): Boolean =
        transactParsed(HelperBinderProtocol.TX_LAUNCH_AND_FORCE, { d ->
            d.writeString(packageName); d.writeInt(displayId); d.writeInt(width); d.writeInt(height)
        }, timeoutMs = FORCE_TIMEOUT_MS) { reply ->
            val status = if (reply.dataAvail() >= 4) reply.readInt() else return@transactParsed false
            readAccepted(status)
        } ?: false

    // FORCE_TIMEOUT_MS, not the default 2s: the daemon does a 200ms re-bind pause plus several
    // `settings` process spawns, which can outrun REQ_TIMEOUT_MS on a cold device. status 0 = ok.
    override suspend fun enableAccessibilityService(): Boolean =
        transactParsed(HelperBinderProtocol.TX_ENABLE_ACCESSIBILITY, { }, timeoutMs = FORCE_TIMEOUT_MS) { reply ->
            val status = if (reply.dataAvail() >= 4) reply.readInt() else return@transactParsed false
            status == 0
        } ?: false

    // The daemon force-stops us as its first step, so this call almost never returns: a timeout or
    // a dead binder is the expected path and needs no logging noise. status 0 = recovery finished.
    override suspend fun recoverAccessibilityService(): Boolean =
        transactParsed(HelperBinderProtocol.TX_RECOVER_ACCESSIBILITY, { }, timeoutMs = FORCE_TIMEOUT_MS) { reply ->
            val status = if (reply.dataAvail() >= 4) reply.readInt() else return@transactParsed false
            status == 0
        } ?: false

    // FORCE_TIMEOUT_MS, not the default 2s: the snapshot spawns a handful of dumpsys processes and
    // can take several seconds on a cold head unit. status 0 = snapshot logged.
    override suspend fun logClusterDisplayDiag(): Boolean =
        transactParsed(HelperBinderProtocol.TX_CLUSTER_DISPLAY_DIAG, { }) { reply ->
            val status = if (reply.dataAvail() >= 4) reply.readInt() else return@transactParsed false
            status == 0
        } ?: false

    // LIST_DISPLAYS_TIMEOUT_MS, not the default 2s: the daemon spawns `dumpsys display`, whose
    // own bound is 4s, and a cold DiLink can take most of it.
    override suspend fun listDisplays(): List<DisplayDevice>? =
        transactParsed(HelperBinderProtocol.TX_LIST_DISPLAYS, { }, timeoutMs = LIST_DISPLAYS_TIMEOUT_MS) { reply ->
            if (reply.dataAvail() < 8) return@transactParsed null
            val status = reply.readInt()
            val count = reply.readInt()
            if (status != 0 || count < 0) return@transactParsed null
            val out = ArrayList<DisplayDevice>(count)
            repeat(count) {
                // A truncated reply (foreign transport, old daemon) must not be read as an
                // inventory that simply lacks the cluster: bail out to null instead.
                if (reply.dataAvail() <= 0) return@transactParsed null
                val id = reply.readInt()
                val name = reply.readString() ?: ""
                val width = reply.readInt()
                val height = reply.readInt()
                val densityDpi = reply.readInt()
                val ownerPkg = reply.readString().orEmpty()
                val ownerUid = reply.readInt()
                val flags = reply.readString().orEmpty()
                out += DisplayDevice(
                    id, name, width, height, densityDpi,
                    ownerPkg.ifEmpty { null }, ownerUid,
                    flags.split(",").filter { f -> f.isNotBlank() },
                )
            }
            out
        }

    override suspend fun putGlobalSetting(key: String, value: Int): Boolean =
        statusOk(HelperBinderProtocol.TX_PUT_GLOBAL_SETTING) {
            it.writeString(key); it.writeInt(value)
        }

    override suspend fun getGlobalSetting(key: String): Int? =
        transact(HelperBinderProtocol.TX_GET_GLOBAL_SETTING) { it.writeString(key) }
            ?.let { (status, value) -> if (readAccepted(status)) value else null }

    override suspend fun activateClusterDisplay(): Int? =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(CLUSTER_ACTIVATION_TIMEOUT_MS) {
                onBeforeLock?.invoke()
                mutex.withLock {
                    transactBodyUnlocked(
                        HelperBinderProtocol.TX_ACTIVATE_CLUSTER_DISPLAY, { },
                        notHandled = HelperBinderProtocol.CLUSTER_ACTIVATION_UNSUPPORTED,
                        // A retry on a dead binder would send the sequence twice.
                        attempts = 1,
                    ) { reply ->
                        if (reply.dataAvail() < 8) return@transactBodyUnlocked null
                        val status = reply.readInt()
                        val outcome = reply.readInt()
                        if (readAccepted(status)) outcome else null
                    }
                }
            }
        }

    override suspend fun setClusterContainerMode(on: Boolean): Boolean =
        statusOk(HelperBinderProtocol.TX_SET_CLUSTER_MODE) { it.writeInt(if (on) 1 else 0) }

    override suspend fun setHotspot(enable: Boolean): Boolean =
        statusOk(HelperBinderProtocol.TX_SET_HOTSPOT) { it.writeInt(if (enable) 1 else 0) }

    override suspend fun setScreenBacklight(on: Boolean): ScreenBacklightReply? =
        transactParsed(HelperBinderProtocol.TX_SET_SCREEN_BACKLIGHT, { it.writeInt(if (on) 1 else 0) }) { reply ->
            if (reply.dataAvail() < 8) return@transactParsed null
            ScreenBacklightReply(reply.readInt(), reply.readInt(), reply.readString().orEmpty())
        }

    // Only the wait for the channel is bounded, not the transact: a timeout cannot interrupt a
    // blocking binder.transact, it would only drop an answer the daemon already gave, and a lost
    // APPLIED leaves AutoVoiceDuck's media fallback on for the whole session (#353). The caller
    // (AutoVoiceDuck's own queue) waits for the real reply; a dead daemon fails the transact at once.
    override suspend fun setAutoVoiceActive(active: Boolean): AutoVoiceReply? =
        withContext(Dispatchers.IO) {
            if (withTimeoutOrNull(AUTO_VOICE_LOCK_WAIT_MS) { mutex.lock() } == null) {
                Log.w(TAG, "setAutoVoiceActive: helper channel busy for ${AUTO_VOICE_LOCK_WAIT_MS}ms, not sent")
                return@withContext null
            }
            try {
                // A daemon started by an older APK does not handle the code: same as a firmware
                // without the method for the caller (fallback, verdict cached, marker cleared).
                transactBodyUnlocked(
                    HelperBinderProtocol.TX_SET_AUTO_VOICE, { it.writeInt(if (active) 1 else 0) },
                    notHandled = AutoVoiceReply(HelperBinderProtocol.AUTO_VOICE_UNSUPPORTED, "daemon does not handle TX_SET_AUTO_VOICE"),
                ) { reply ->
                    if (reply.dataAvail() < 4) return@transactBodyUnlocked null
                    AutoVoiceReply(reply.readInt(), reply.readString().orEmpty())
                }
            } finally {
                mutex.unlock()
            }
        }

    // Two-stage budget instead of the single transactParsed timeout: the daemon plans its own work
    // against FORCE_TIMEOUT_MS (~9.5s cold-start launch retry loop, then the pin loop, the grace
    // poll and a fullscreen restore), so the queue wait behind another slow call must not eat into
    // it — a launch that waited 4s for the channel would otherwise leave the daemon 11s and time
    // out mid-placement. Waiting for the channel gets MUTEX_WAIT_MS, the transact gets the full
    // FORCE_TIMEOUT_MS from the moment the daemon can start; worst case for the caller is the sum.
    override suspend fun launchFreeform(
        packageName: String, displayId: Int, left: Int, top: Int, right: Int, bottom: Int,
        activityType: Int,
    ): FreeformLaunchResult =
        withContext(Dispatchers.IO) {
            if (withTimeoutOrNull(MUTEX_WAIT_MS) { mutex.lock() } == null) {
                Log.w(TAG, "launchFreeform: helper channel busy for ${MUTEX_WAIT_MS}ms, giving up")
                return@withContext FreeformLaunchResult.FAILED
            }
            try {
                withTimeoutOrNull(FORCE_TIMEOUT_MS) {
                    transactBodyUnlocked(HelperBinderProtocol.TX_LAUNCH_FREEFORM, { d ->
                        d.writeString(packageName); d.writeInt(displayId)
                        d.writeInt(left); d.writeInt(top); d.writeInt(right); d.writeInt(bottom)
                        d.writeInt(activityType)
                    }) { reply ->
                        if (reply.dataAvail() < 4) return@transactBodyUnlocked FreeformLaunchResult.FAILED
                        when (reply.readInt()) {
                            0 -> FreeformLaunchResult.OK
                            -2 -> FreeformLaunchResult.UNAVAILABLE
                            else -> FreeformLaunchResult.FAILED
                        }
                    }
                } ?: FreeformLaunchResult.FAILED
            } finally {
                mutex.unlock()
            }
        }

    override suspend fun setDisplayDensity(displayId: Int, density: Int): DensityResult =
        transactParsed(HelperBinderProtocol.TX_SET_DISPLAY_DENSITY, {
            it.writeInt(displayId); it.writeInt(density)
        }) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed DensityResult(false)
            val status = reply.readInt()
            if (reply.dataAvail() >= 4) reply.readInt()   // reserved second int
            // 3rd field (additive): an old daemon sends nothing here, and readString on an empty
            // parcel is what we must never call — hence the explicit dataAvail guard.
            val readback = if (reply.dataAvail() > 0) reply.readString().orEmpty() else ""
            DensityResult(readAccepted(status), readback)
        } ?: DensityResult(false)

    // WM_DIAG_TIMEOUT_MS: the daemon runs two bounded dumpsys calls (4 s each) back to back.
    override suspend fun clusterWmDiag(projectedPkg: String): ClusterWmDiag? =
        transactParsed(HelperBinderProtocol.TX_CLUSTER_WM_DIAG, { it.writeString(projectedPkg) },
            timeoutMs = WM_DIAG_TIMEOUT_MS) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed null
            if (reply.readInt() != 0) return@transactParsed null
            val displays = reply.readString().orEmpty()
            val taskConfig = reply.readString().orEmpty()
            ClusterWmDiag(
                displays.lines().filter { it.isNotBlank() },
                taskConfig.lines().filter { it.isNotBlank() },
            )
        }

    override suspend fun getTaskState(
        packageName: String,
        preferredTaskId: Int,
        preferredDisplayId: Int,
    ): SplitTaskState? =
        transactParsed(HelperBinderProtocol.TX_GET_TASK_STATE, { d ->
            d.writeString(packageName)
            // Trailing args: an old daemon stops after packageName and keeps MRU lookup.
            d.writeInt(preferredTaskId)
            d.writeInt(preferredDisplayId)
        }) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed null
            val status = reply.readInt()
            if (status != 0) return@transactParsed null
            // Expect taskId + windowingMode + l + t + r + b = 6 ints = 24 bytes.
            if (reply.dataAvail() < 24) return@transactParsed null
            val taskId = reply.readInt()
            val windowingMode = reply.readInt()
            val left = reply.readInt()
            val top = reply.readInt()
            val right = reply.readInt()
            val bottom = reply.readInt()
            // 7th int (additive, Task M): displayId. Old daemon sends only 6 ints;
            // when no bytes remain we default to 0 (main display) so the "departed"
            // branch in SplitSessionManager auto-disarms against old daemons.
            val displayId = if (reply.dataAvail() >= 4) reply.readInt() else 0
            SplitTaskState(taskId, windowingMode, left, top, right, bottom, displayId)
        }

    override suspend fun isAppSplitSupported(packageName: String): Boolean? =
        transactParsed(HelperBinderProtocol.TX_APP_SPLIT_SUPPORTED, { it.writeString(packageName) }) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed null
            val status = reply.readInt()
            if (status != 0) return@transactParsed null
            if (reply.dataAvail() < 4) return@transactParsed null
            reply.readInt() != 0
        }

    override suspend fun forceStop(packageName: String): Boolean =
        statusOk(HelperBinderProtocol.TX_FORCE_STOP) { it.writeString(packageName) }

    override suspend fun daemonVersion(): Long? =
        transact(HelperBinderProtocol.TX_GET_VERSION) { }
            ?.let { (status, value) -> if (readAccepted(status)) value.toLong() else null }

    override suspend fun registerClient(): Int? {
        val rc = transactParsed(HelperBinderProtocol.TX_REGISTER_CLIENT,
            { it.writeStrongBinder(clientToken) }) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed null
            reply.readInt()
        }
        Log.i(TAG, "registerClient rc=$rc")
        return rc
    }

    override suspend fun getTopTaskPackage(): String? =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(REQ_TIMEOUT_MS) {
                mutex.withLock { transactTopPackageBodyUnlocked() }
            }
        }

    override suspend fun getTopTaskPackageOrSkip(): String? {
        if (!mutex.tryLock()) return null
        return try {
            withContext(Dispatchers.IO) {
                withTimeoutOrNull(REQ_TIMEOUT_MS) { transactTopPackageBodyUnlocked() }
            }
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Shared transact body for [TX_GET_TOP_PACKAGE][HelperBinderProtocol.TX_GET_TOP_PACKAGE].
     * Assumes [mutex] is already held by the caller — call from inside [getTopTaskPackage]'s
     * [mutex.withLock] or [getTopTaskPackageOrSkip]'s [mutex.tryLock]/finally block.
     * Returns the top package name, empty string (no top task), or null on any failure.
     */
    private suspend fun transactTopPackageBodyUnlocked(): String? =
        transactBodyUnlocked(HelperBinderProtocol.TX_GET_TOP_PACKAGE, { }) { reply ->
            if (reply.dataAvail() < 4) return@transactBodyUnlocked null
            if (reply.readInt() != 0) return@transactBodyUnlocked null
            reply.readString()
        }

    // RAISE_TIMEOUT_MS, not the default 2s: the daemon side spawns two processes
    // (cmd package resolve-activity + am start) — each can outrun REQ_TIMEOUT_MS on cold
    // DiLink hardware. 4.5 s covers both comfortably; FORCE_TIMEOUT_MS (15 s) is wrong
    // here because this call runs inside the session mutex on every reroute.
    override suspend fun raiseFreeformTask(
        pkg: String,
        displayId: Int,
        activityType: Int,
        preferredTaskId: Int,
    ): Boolean =
        raiseFreeformTaskDetailed(pkg, displayId, activityType, preferredTaskId) == RaiseOutcome.RAISED

    // transactParsed already separates the two failure modes: null = no usable reply (unknown TX
    // on an old daemon, timeout, dead binder), false = the daemon replied with a rejected status.
    // The plain Boolean API collapses both into false; this variant keeps them apart (FIX-A).
    override suspend fun raiseFreeformTaskDetailed(
        pkg: String,
        displayId: Int,
        activityType: Int,
        preferredTaskId: Int,
    ): RaiseOutcome {
        val accepted: Boolean? = transactParsed(HelperBinderProtocol.TX_RAISE_FREEFORM_TASK, {
            it.writeString(pkg)
            it.writeInt(displayId)
            it.writeInt(activityType)
            // Trailing arg: an old daemon stops after activityType.
            it.writeInt(preferredTaskId)
        }, timeoutMs = RAISE_TIMEOUT_MS) { reply ->
            val status = if (reply.dataAvail() >= 4) reply.readInt() else return@transactParsed false
            readAccepted(status)
        }
        return when (accepted) {
            true -> RaiseOutcome.RAISED
            false -> RaiseOutcome.REFUSED
            null -> RaiseOutcome.NO_REPLY
        }
    }

    override suspend fun dumpFids(): DumpFidsResult {
        val assembler = ByteArrayOutputStream()
        var offset = 0
        var totalLength = -1
        var chunkIndex = 0
        while (true) {
            val chunkReply: DumpChunkReply? = transactParsed(
                HelperBinderProtocol.TX_DUMP_FIDS,
                { it.writeInt(offset) },
                timeoutMs = DUMP_FIDS_TIMEOUT_MS,
            ) { p ->
                if (p.dataAvail() < 8) return@transactParsed null
                // C-3: wrap readInt + createByteArray in runCatching. An old-format daemon writes
                // writeString (not a byte array) for TX_DUMP_FIDS; Robolectric strict-mode Parcel
                // throws when readInt() encounters a String item, propagating through transactParsed's
                // generic catch-all → null → BinderAbsent at chunkIndex=0. By catching here we
                // return a sentinel ReadError status (-998) instead of null, so the BinderAbsent
                // branch is never taken. On real Android (raw bytes), readInt just reads 4 bytes
                // regardless of encoding, so the outer runCatching is a no-op in production.
                runCatching {
                    val statusField = p.readInt()
                    val totalLengthField = p.readInt()
                    val bytes = runCatching { p.createByteArray() }.getOrNull()
                    DumpChunkReply(statusField, totalLengthField, bytes)
                }.getOrElse { DumpChunkReply(-998, 0, null) }
            }
            when {
                chunkReply == null ->
                    return if (chunkIndex == 0) DumpFidsResult.BinderAbsent
                    else DumpFidsResult.ReadError("transact failed at chunk $chunkIndex (assembled $offset/$totalLength bytes)")
                chunkReply.status != 0 ->
                    return DumpFidsResult.ReadError("status=${chunkReply.status} at chunk $chunkIndex")
                else -> {
                    if (totalLength < 0) totalLength = chunkReply.totalLength
                    // null bytes with status=0 means the payload was malformed (e.g. old-format
                    // daemon whose string could not be parsed as a byte array, or createByteArray
                    // returned null for an oversized length). Treat as ReadError: 65 no-progress
                    // loops until the guard fires is wasteful; totalLength==0 would give
                    // Success("") — a false positive empty-dump result. (C-3-R1)
                    if (chunkReply.bytes == null) return DumpFidsResult.ReadError(
                        "malformed reply at chunk $chunkIndex: null byte array with status=0")
                    val b = chunkReply.bytes
                    assembler.write(b)
                    offset += b.size
                    chunkIndex++
                    if (totalLength >= 0 && offset >= totalLength) break
                    if (chunkIndex > MAX_DUMP_CHUNKS) {
                        return DumpFidsResult.ReadError("loop guard: assembled $offset/$totalLength bytes after $chunkIndex chunks")
                    }
                }
            }
        }
        return DumpFidsResult.Success(assembler.toByteArray().toString(Charsets.UTF_8))
    }

    override suspend fun getTopTask(): TopTaskInfo? =
        transactParsed(HelperBinderProtocol.TX_GET_TOP_TASK, { }) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed null
            val status = reply.readInt()
            if (status != 0) return@transactParsed null
            val pkg = reply.readString() ?: return@transactParsed null
            // taskId + windowingMode + activityType + displayId = 4 ints = 16 bytes
            if (reply.dataAvail() < 16) return@transactParsed null
            val taskId = reply.readInt()
            val windowingMode = reply.readInt()
            val activityType = reply.readInt()
            val displayId = reply.readInt()
            // Trailing visibility flag: absent on a daemon that predates it, -1 when the ROM has
            // no isVisible field. Both are "unknown" (null), never a synthesised true.
            val visible = if (reply.dataAvail() >= 4) {
                when (reply.readInt()) {
                    1 -> true
                    0 -> false
                    else -> null
                }
            } else {
                null
            }
            TopTaskInfo(pkg, taskId, windowingMode, activityType, displayId, visible)
        }

    override suspend fun split37Enter(): Int? =
        transactParsed(HelperBinderProtocol.TX_SPLIT37_ENTER, { }) { reply ->
            if (reply.dataAvail() < 8) return@transactParsed null
            val status = reply.readInt()
            val areaMode = reply.readInt()
            if (status == HelperBinderProtocol.SPLIT37_OK) areaMode else null
        }

    override suspend fun split37AreaInfo(): Split37AreaInfo? =
        transactParsed(HelperBinderProtocol.TX_SPLIT37_AREA_INFO, { }) { reply ->
            if (reply.dataAvail() < 8) return@transactParsed null
            val status = reply.readInt()
            val areaMode = reply.readInt()
            if (status != HelperBinderProtocol.SPLIT37_OK) return@transactParsed null
            // 3 areas × (rootTaskId + 4 bounds ints) = 60 bytes; the daemon writes them even on
            // its failure paths, so a short reply here means a truncated/foreign transport.
            if (reply.dataAvail() < 60) return@transactParsed null
            val narrow = readSplit37Root(reply)
            val wide = readSplit37Root(reply)
            val full = readSplit37Root(reply)
            Split37AreaInfo(areaMode, narrow, wide, full)
        }

    // RAISE_TIMEOUT_MS, not the default 2s: this verb spawns `am stack move-task`, and a process
    // spawn can outrun REQ_TIMEOUT_MS on cold DiLink hardware (same reasoning as raiseFreeformTask).
    override suspend fun split37MoveTask(
        taskId: Int,
        rootTaskId: Int,
        bounds: Rect?,
        toTop: Boolean,
    ): Boolean =
        transactParsed(HelperBinderProtocol.TX_SPLIT37_MOVE_TASK, { d ->
            d.writeInt(taskId); d.writeInt(rootTaskId)
            // A null rect is written as an empty one — the daemon skips the resize on right<=left.
            d.writeInt(bounds?.left ?: 0); d.writeInt(bounds?.top ?: 0)
            d.writeInt(bounds?.right ?: 0); d.writeInt(bounds?.bottom ?: 0)
            // Trailing arg: an old daemon simply never reads it and keeps moving tasks on top.
            d.writeInt(if (toTop) 1 else 0)
        }, timeoutMs = RAISE_TIMEOUT_MS) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed false
            reply.readInt() == HelperBinderProtocol.SPLIT37_OK
        } ?: false

    override suspend fun split37TaskArea(taskId: Int): Int? =
        transactParsed(HelperBinderProtocol.TX_SPLIT37_TASK_AREA, { it.writeInt(taskId) }) { reply ->
            if (reply.dataAvail() < 8) return@transactParsed null
            val status = reply.readInt()
            val areaId = reply.readInt()
            if (status == HelperBinderProtocol.SPLIT37_OK) areaId else null
        }

    override suspend fun split37Swap(): Boolean =
        transactParsed(HelperBinderProtocol.TX_SPLIT37_SWAP, { }) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed false
            reply.readInt() == HelperBinderProtocol.SPLIT37_OK
        } ?: false

    override suspend fun split37ChangeMode(mode: Int): Int? =
        transactParsed(HelperBinderProtocol.TX_SPLIT37_CHANGE_MODE, { it.writeInt(mode) }) { reply ->
            if (reply.dataAvail() < 8) return@transactParsed null
            val status = reply.readInt()
            val areaMode = reply.readInt()
            if (status == HelperBinderProtocol.SPLIT37_OK) areaMode else null
        }

    override suspend fun split37RootState(rootTaskId: Int, taskId: Int): Split37RootState? =
        transactParsed(HelperBinderProtocol.TX_SPLIT37_ROOT_STATE, { d ->
            d.writeInt(rootTaskId); d.writeInt(taskId)
        }, parse = ::readSplit37RootState)

    /** Reads one (rootTaskId, l, t, r, b) block of a TX_SPLIT37_AREA_INFO reply; null = area absent. */
    private fun readSplit37Root(reply: Parcel): Split37Root? {
        val rootTaskId = reply.readInt()
        val left = reply.readInt()
        val top = reply.readInt()
        val right = reply.readInt()
        val bottom = reply.readInt()
        return if (rootTaskId < 0) null else Split37Root(rootTaskId, left, top, right, bottom)
    }

    override suspend fun setAppHidden(packageName: String, hidden: Boolean): Boolean =
        statusOk(HelperBinderProtocol.TX_SET_APP_HIDDEN) {
            it.writeString(packageName); it.writeInt(if (hidden) 1 else 0)
        }

    // FORCE_TIMEOUT_MS, not the default 2s: mirrors enableAccessibilityService (200ms re-bind
    // pause plus several `settings` process spawns). status 0 = ok.
    override suspend fun enableNotificationListenerAccess(): Boolean =
        transactParsed(HelperBinderProtocol.TX_ENABLE_NOTIFICATION_LISTENER, { }, timeoutMs = FORCE_TIMEOUT_MS) { reply ->
            val status = if (reply.dataAvail() >= 4) reply.readInt() else return@transactParsed false
            status == 0
        } ?: false

    // FORCE_TIMEOUT_MS like the allow above: one `cmd` process spawn, slow on a cold head unit.
    override suspend fun disallowNotificationListener(): Boolean =
        transactParsed(HelperBinderProtocol.TX_DISALLOW_NOTIFICATION_LISTENER, { }, timeoutMs = FORCE_TIMEOUT_MS) { reply ->
            if (reply.dataAvail() >= 4) reply.readInt() == 0 else false
        } ?: false

    // FORCE_TIMEOUT_MS: `input` starts a process of its own, slow on a cold head unit. status 0 = sent.
    override suspend fun pressBack(): Boolean =
        transactParsed(HelperBinderProtocol.TX_PRESS_BACK, { }, timeoutMs = FORCE_TIMEOUT_MS) { reply ->
            if (reply.dataAvail() >= 4) reply.readInt() == 0 else false
        } ?: false

    override suspend fun pressHome(): Boolean =
        transactParsed(HelperBinderProtocol.TX_PRESS_HOME, { }, timeoutMs = FORCE_TIMEOUT_MS) { reply ->
            if (reply.dataAvail() >= 4) reply.readInt() == 0 else false
        } ?: false

    override suspend fun pushSubscribe(callback: IBinder, subs: List<FidPushSub>): List<FidPushResult>? =
        transactParsed(HelperBinderProtocol.TX_PUSH_SUBSCRIBE, { p ->
            p.writeStrongBinder(callback)
            writeSubscribeRequest(p, subs)
        }) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed null
            if (reply.readInt() != 0) return@transactParsed null
            readResultTable(reply)
        }

    override suspend fun pushStatus(): FidPushStatus? =
        transactParsed(HelperBinderProtocol.TX_PUSH_STATUS, { }) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed null
            if (reply.readInt() != 0) return@transactParsed null
            readStatusTable(reply)
        }

    override suspend fun recStart(devices: IntArray): FidRecStart? =
        transactParsed(
            HelperBinderProtocol.TX_REC_START,
            { p -> writeRecStartRequest(p, devices) },
            // Registering every fid of ~45 devices is dozens of vendor calls, well past the 2s
            // default; the recorder is diagnostic, so waiting is cheaper than a false "unreachable".
            timeoutMs = FORCE_TIMEOUT_MS,
        ) { reply ->
            if (reply.dataAvail() < 12) return@transactParsed null
            if (reply.readInt() != 0) return@transactParsed null
            FidRecStart(reply.readInt(), reply.readInt(), reply.readString().orEmpty().ifEmpty { FID_REC_NO_ERROR })
        }

    override suspend fun recStop(): Boolean =
        statusOk(HelperBinderProtocol.TX_REC_STOP) { }

    override suspend fun recStatus(): FidRecStatus? =
        transactParsed(HelperBinderProtocol.TX_REC_STATUS, { }) { reply ->
            if (reply.dataAvail() < 4) return@transactParsed null
            if (reply.readInt() != 0) return@transactParsed null
            readRecStatus(reply)
        }

    // transactParsed's path, plus the notHandled answer: a daemon spawned by an older APK does
    // not know the code (transact returns false) and the caller tells that apart from unreachable.
    override suspend fun dtcScanStart(gearDev: Int, gearFid: Int): Int? =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(REQ_TIMEOUT_MS) {
                onBeforeLock?.invoke()
                mutex.withLock {
                    transactBodyUnlocked(
                        HelperBinderProtocol.TX_DTC_SCAN_START, { it.writeInt(gearDev); it.writeInt(gearFid) },
                        notHandled = DTC_SCAN_NOT_HANDLED,
                    ) { if (it.dataAvail() < 4) null else it.readInt() }
                }
            }
        }

    override suspend fun dtcScanStatus(): DtcScanStatus? =
        transactParsed(HelperBinderProtocol.TX_DTC_SCAN_STATUS, { }, parse = ::readDtcScanStatus)

    // dtcScanStart's path: an older daemon answers notHandled, which the caller reports as outdated.
    override suspend fun dtcEraseStart(gearDev: Int, gearFid: Int, speedDev: Int, speedFid: Int, addrs: IntArray): Int? =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(REQ_TIMEOUT_MS) {
                onBeforeLock?.invoke()
                mutex.withLock {
                    transactBodyUnlocked(
                        HelperBinderProtocol.TX_DTC_ERASE_START,
                        { p ->
                            p.writeInt(gearDev); p.writeInt(gearFid)
                            p.writeInt(speedDev); p.writeInt(speedFid)
                            p.writeIntArray(addrs)
                        },
                        notHandled = DTC_SCAN_NOT_HANDLED,
                    ) { if (it.dataAvail() < 4) null else it.readInt() }
                }
            }
        }

    // dtcScanStart's path: an older daemon answers notHandled, which the caller reports as outdated.
    override suspend fun tpmsReadStart(gearDev: Int, gearFid: Int): Int? =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(REQ_TIMEOUT_MS) {
                onBeforeLock?.invoke()
                mutex.withLock {
                    transactBodyUnlocked(
                        HelperBinderProtocol.TX_TPMS_READ_START, { it.writeInt(gearDev); it.writeInt(gearFid) },
                        notHandled = DTC_SCAN_NOT_HANDLED,
                    ) { if (it.dataAvail() < 4) null else it.readInt() }
                }
            }
        }

    // As tpmsReadStart, but one attempt only: a write start is never sent twice by the transport.
    override suspend fun tpmsWriteStart(
        gearDev: Int, gearFid: Int, speedDev: Int, speedFid: Int, plan: List<TpmsPlanEntry>,
    ): Int? =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(REQ_TIMEOUT_MS) {
                onBeforeLock?.invoke()
                mutex.withLock {
                    transactBodyUnlocked(
                        HelperBinderProtocol.TX_TPMS_WRITE_START,
                        { p ->
                            p.writeInt(gearDev); p.writeInt(gearFid)
                            p.writeInt(speedDev); p.writeInt(speedFid)
                            p.writeInt(plan.size)
                            plan.forEach { p.writeInt(it.did); p.writeInt(it.expectedOld); p.writeInt(it.newId) }
                        },
                        notHandled = DTC_SCAN_NOT_HANDLED,
                        attempts = 1,
                    ) { if (it.dataAvail() < 4) null else it.readInt() }
                }
            }
        }

    // As tpmsWriteStart: one attempt, a probe costs a security attempt on the block.
    override suspend fun tpmsProbeStart(gearDev: Int, gearFid: Int, speedDev: Int, speedFid: Int): Int? =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(REQ_TIMEOUT_MS) {
                onBeforeLock?.invoke()
                mutex.withLock {
                    transactBodyUnlocked(
                        HelperBinderProtocol.TX_TPMS_PROBE_START,
                        { p -> p.writeInt(gearDev); p.writeInt(gearFid); p.writeInt(speedDev); p.writeInt(speedFid) },
                        notHandled = DTC_SCAN_NOT_HANDLED,
                        attempts = 1,
                    ) { if (it.dataAvail() < 4) null else it.readInt() }
                }
            }
        }

    override suspend fun tpmsStatus(): TpmsStatus? =
        transactParsed(HelperBinderProtocol.TX_DIAG_JOB_STATUS, { }, parse = ::readTpmsStatus)

    // dtcScanStart's path: an older daemon answers notHandled, which the caller reports as outdated.
    override suspend fun firmwareStart(gearDev: Int, gearFid: Int): Int? =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(REQ_TIMEOUT_MS) {
                onBeforeLock?.invoke()
                mutex.withLock {
                    transactBodyUnlocked(
                        HelperBinderProtocol.TX_FW_READ_START, { it.writeInt(gearDev); it.writeInt(gearFid) },
                        notHandled = DTC_SCAN_NOT_HANDLED,
                    ) { if (it.dataAvail() < 4) null else it.readInt() }
                }
            }
        }

    override suspend fun firmwareStatus(): FirmwareStatus? =
        transactParsed(HelperBinderProtocol.TX_DIAG_JOB_STATUS, { }, parse = ::readFirmwareStatus)

    override suspend fun offReportArm(id: String, token: String, chatId: Long, text: String, lateMark: String): Boolean =
        transactParsed(
            HelperBinderProtocol.TX_OFFREPORT_ARM,
            { p -> writeOffReportArm(p, id, token, chatId, text, lateMark) },
            // The daemon only stores the report and answers; registration and reads run on its
            // worker, so the call holds the shared channel for a few ms, never a vendor call.
        ) { reply -> reply.dataAvail() >= 4 && reply.readInt() == 0 } ?: false

    override suspend fun offReportDisarm(): Boolean =
        transactParsed(HelperBinderProtocol.TX_OFFREPORT_DISARM, { }) { reply ->
            reply.dataAvail() >= 4 && reply.readInt() == 0
        } ?: false

    override suspend fun offReportStatus(id: String): OffReportStatus? =
        transactParsed(HelperBinderProtocol.TX_OFFREPORT_STATUS, { it.writeString(id) }) { reply ->
            if (reply.dataAvail() < 4 || reply.readInt() != 0) return@transactParsed null
            readOffReportStatus(reply)
        }

    override suspend fun offWiperArm(armed: Boolean): Boolean {
        val gear = FidAddresses.of("gear")
        val speed = FidAddresses.of("speed")
        return transactParsed(
            HelperBinderProtocol.TX_OFF_WIPER_ARM,
            { p ->
                p.writeInt(if (armed) 1 else 0)
                p.writeInt(gear.device)
                p.writeInt(gear.fid)
                p.writeInt(speed.device)
                p.writeInt(speed.fid)
            },
        ) { reply -> reply.dataAvail() >= 4 && reply.readInt() == 0 } ?: false
    }

    override suspend fun hudNaviStatus(status: Int): HudNaviReply? {
        val reply = transact(HelperBinderProtocol.TX_HUD_NAVI_STATUS) { it.writeInt(status) }
            ?.let { (outcome, sdkReturn) -> HudNaviReply(outcome, sdkReturn) }
        Log.i(TAG, "hudNaviStatus status=$status outcome=${reply?.outcome} ret=${reply?.sdkReturn}")
        return reply
    }

    // No line per call: way 3 counts the answers and logs them once per route.
    override suspend fun hudSdk(call: HudSdkCall): HudNaviReply? =
        transact(HelperBinderProtocol.TX_HUD_SDK) { call.writeTo(it) }
            ?.let { (outcome, sdkReturn) -> HudNaviReply(outcome, sdkReturn) }

    override suspend fun writeBufferStatus(dev: Int, fid: Int, bytes: ByteArray): Int? {
        val status = transact(HelperBinderProtocol.TX_WRITE_BUFFER) {
            it.writeInt(dev); it.writeInt(fid); it.writeByteArray(bytes)
        }?.first
        // Same raw autoservice status convention as writeStatus, forwarded untouched; null also
        // covers a daemon too old to know TX_WRITE_BUFFER (transact returns false).
        val accepted = status != null && writeAccepted(status)
        writeLogGate.onWrite("buf:$dev:$fid", status, accepted, SystemClock.elapsedRealtime())?.let { quiet ->
            Log.i(TAG, "writeBuffer dev=$dev fid=$fid bytes=${bytes.size} status=$status accepted=$accepted" +
                if (quiet > 0) " (+$quiet unlogged)" else "")
        }
        return status
    }

    override suspend fun setClusterCover(png: ByteArray): ClusterCoverReply? {
        if (png.isEmpty() || png.size > HelperBinderProtocol.MAX_COVER_PNG_BYTES) {
            return ClusterCoverReply(HelperBinderProtocol.COVER_FAILED)
        }
        return transactClusterCover(HelperBinderProtocol.COVER_OP_SET, png)
    }

    override suspend fun reassertClusterCover(): ClusterCoverReply? =
        transactClusterCover(HelperBinderProtocol.COVER_OP_REASSERT, null)

    override suspend fun clearClusterCover(): ClusterCoverReply? =
        transactClusterCover(HelperBinderProtocol.COVER_OP_CLEAR, null)

    override suspend fun dumpDiagExtras(includeA11y: Boolean): DumpDiagExtras? =
        transactParsed(
            HelperBinderProtocol.TX_DUMP_DIAG_EXTRAS,
            { it.writeInt(if (includeA11y) 1 else 0) },
            timeoutMs = if (includeA11y) DUMP_DIAG_EXTRAS_A11Y_TIMEOUT_MS else DUMP_DIAG_EXTRAS_TIMEOUT_MS,
        ) { reply ->
            if (reply.dataAvail() < 4 || reply.readInt() != 0) return@transactParsed null
            val pidsRaw = reply.readString().orEmpty()
            val inputDevicesRaw = reply.readString().orEmpty()
            val a11yLinesRaw = reply.readString().orEmpty()
            DumpDiagExtras(
                runningPids = DumpDiagnostics.parsePidofOutput(pidsRaw),
                inputDevices = inputDevicesRaw.lines().filter { it.isNotBlank() },
                a11yLines = a11yLinesRaw.lines().filter { it.isNotBlank() },
            )
        }

    override suspend fun readHuMetrics(): HuRawMetrics? =
        transactParsed(
            HelperBinderProtocol.TX_READ_HU_METRICS,
            { },
            timeoutMs = HU_METRICS_TIMEOUT_MS,
        ) { reply ->
            if (reply.dataAvail() < 4 || reply.readInt() != 0) return@transactParsed null
            HuRawMetrics(
                procStatLine = reply.readString().orEmpty(),
                procMeminfoRaw = reply.readString().orEmpty(),
                thermalZonesRaw = reply.readString().orEmpty(),
            )
        }

    override suspend fun readTopProcs(): String? =
        transactParsed(
            HelperBinderProtocol.TX_READ_TOP_PROCS,
            { },
            timeoutMs = HU_TOP_PROCS_TIMEOUT_MS,
        ) { reply ->
            if (reply.dataAvail() < 4 || reply.readInt() != 0) return@transactParsed null
            reply.readString().orEmpty()
        }

    override suspend fun cellStreamListen(enable: Boolean): CellListenResult? =
        transactParsed(HelperBinderProtocol.TX_CELL_STREAM_LISTEN, { it.writeInt(if (enable) 1 else 0) }) { reply ->
            readCellListenReply(reply)
        }.also { Log.i(TAG, "cellStreamListen enable=$enable -> ${it?.status} ${it?.detail.orEmpty()}") }

    override suspend fun cellStreamSnapshot(declaredCellCount: Int, declaredTempCount: Int): CellStreamSnapshot? =
        transactParsed(
            HelperBinderProtocol.TX_CELL_STREAM_SNAPSHOT,
            { p -> p.writeInt(declaredCellCount); p.writeInt(declaredTempCount) },
        ) { reply ->
            if (reply.dataAvail() < 4 || reply.readInt() != 0) return@transactParsed null
            readCellStreamSnapshot(reply)
        }

    private suspend fun transactClusterCover(op: Int, png: ByteArray?): ClusterCoverReply? =
        transactParsed(HelperBinderProtocol.TX_SET_CLUSTER_COVER, { p ->
            p.writeInt(op)
            if (op == HelperBinderProtocol.COVER_OP_SET) p.writeByteArray(png)
        }) { reply ->
            if (reply.dataAvail() < 8) return@transactParsed null
            ClusterCoverReply(outcome = reply.readInt(), detail = reply.readInt())
        }

    /** (status,value) reply; true iff status == 0. Shared by the boolean projection ops. */
    private suspend fun statusOk(code: Int, writeArgs: (Parcel) -> Unit): Boolean =
        transact(code, writeArgs)?.let { (status, _) -> readAccepted(status) } ?: false

    /** Returns the parsed reply or null on any failure. Retries ONCE on a dead cached binder. */
    private suspend fun <T> transactParsed(
        code: Int,
        writeArgs: (Parcel) -> Unit,
        timeoutMs: Long = REQ_TIMEOUT_MS,
        beforeSend: (suspend (LockedReader) -> Boolean)? = null,
        parse: (Parcel) -> T?,
    ): T? =
        withContext(Dispatchers.IO) {
            withTimeoutOrNull(timeoutMs) {
                onBeforeLock?.invoke()
                mutex.withLock(priorityForTransaction(code)) {
                    transactBodyUnlocked(code, writeArgs, beforeSend, parse = parse)
                }
            }
        }

    /**
     * Shared transact body. Assumes [mutex] is already held by the caller.
     * Returns the parsed reply or null on any failure; retries ONCE on a dead cached binder.
     * [beforeSend], when given, is checked right after the binder is resolved and immediately
     * before EACH transact attempt below — the retry on a dead binder re-checks it too, so a
     * verdict from before the retry never reaches the second send (2026-09-27, review round 2).
     * It is handed [lockedReader], bound to THIS already-held lock via a direct
     * [transactBodyUnlocked] call, never [readBatch] (which would re-take the mutex and deadlock).
     * [notHandled] is returned instead of null when the daemon refuses the code (uid gate, or a
     * daemon too old to know it). [attempts] = 1 sends at most once: no retry on a dead binder.
     */
    @Suppress("LongParameterList") // the shared transport's knobs, all but code and parse defaulted
    private suspend fun <T> transactBodyUnlocked(
        code: Int,
        writeArgs: (Parcel) -> Unit,
        beforeSend: (suspend (LockedReader) -> Boolean)? = null,
        notHandled: T? = null,
        attempts: Int = 2,
        parse: (Parcel) -> T?,
    ): T? {
        repeat(attempts) { attempt ->
            val binder = ensureBinder() ?: return null
            if (beforeSend != null && !runGuard { beforeSend(lockedReader) }) throw WriteGuardRefused()
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(HelperBinderProtocol.DESCRIPTOR)
                writeArgs(data)
                val ok = binder.transact(code, data, reply, 0)
                if (!ok) return notHandled                    // uid gate rejected / not handled
                return parse(reply)
            } catch (e: DeadObjectException) {
                cached = null                                 // stale binder; loop re-resolves once
                if (attempt == attempts - 1) { Log.w(TAG, "binder dead after retry: ${e.message}"); return null }
            } catch (e: Exception) {
                Log.w(TAG, "transact failed: ${e.message}"); return null
            } finally {
                data.recycle(); reply.recycle()
            }
        }
        return null
    }

    /**
     * Runs [beforeSend] under its own [GUARD_TIMEOUT_MS] budget, well under the shared
     * [REQ_TIMEOUT_MS]: a guard slow to decide (e.g. a laggy speed read) must not hold this
     * mutex for the whole shared write budget, and a caller waiting behind it must not see that
     * slowness surface as a generic "helper unreachable" — a guard that does not finish in time
     * is refused exactly like a plain false return (2026-09-27, review round 2).
     */
    private suspend fun runGuard(beforeSend: suspend () -> Boolean): Boolean =
        withTimeoutOrNull(GUARD_TIMEOUT_MS) { beforeSend() } ?: false

    /**
     * [LockedReader]'s implementation: a single-item TX_READ_BATCH round-trip, same wire format
     * [readBatch] uses, but through [transactBodyUnlocked] directly — [readBatch] goes through
     * [transactParsed], which would try to re-take [mutex] and deadlock, since this only ever
     * runs from inside a beforeSend guard that is already holding it. Returns the raw word of
     * an accepted read; the float side decodes it exactly like NativeParsReader decodes a tx=7
     * batch reply: sentinel bits -> null.
     *
     * This read is a synchronous binder transact exactly like every other helper call made under
     * this mutex, including the write that follows it; [withTimeoutOrNull] cannot interrupt a
     * blocked `binder.transact`, so a hung daemon/autoservice holds the mutex here the same way it
     * would during the write itself. Accepted (2026-09-27, review round 5), not a new failure class.
     */
    private suspend fun readLocked(tx: Int, dev: Int, fid: Int): Int? =
        transactBodyUnlocked(HelperBinderProtocol.TX_READ_BATCH, { p ->
            p.writeInt(1)
            p.writeInt(tx); p.writeInt(dev); p.writeInt(fid)
        }) { reply ->
            if (reply.dataAvail() < 4 || reply.readInt() != 1 || reply.dataAvail() < 8) {
                return@transactBodyUnlocked null
            }
            val status = reply.readInt()
            val word = reply.readInt()
            if (readAccepted(status)) word else null
        }

    /** (status, value) wrapper used by read/write/ping. */
    private suspend fun transact(code: Int, writeArgs: (Parcel) -> Unit): Pair<Int, Int>? =
        transactParsed(code, writeArgs) { reply ->
            val status = if (reply.dataAvail() >= 4) reply.readInt() else return@transactParsed null
            val value = if (reply.dataAvail() >= 4) reply.readInt() else 0
            status to value
        }

    private fun ensureBinder(): IBinder? {
        cached?.takeIf { it.isBinderAlive }?.let { return it }
        return resolveBinder()?.also { cached = it }.also(::traceBinder)
    }

    /** Trace: the daemon went away, came up, or both (it restarted between two lookups). */
    private fun traceBinder(binder: IBinder?) {
        val was = tracedBinder
        if (binder === was) return
        tracedBinder = binder
        if (was != null) Trace.event(TraceArea.APP, "helper-lost")
        if (binder != null) Trace.event(TraceArea.APP, "helper-connected", "via" to lastSource)
    }

    /**
     * Production: look the daemon up by name, and fall back to the binder it broadcast to us
     * when the lookup is empty (H2, #64/#148 — on qti/trinket the daemon is never allowed to
     * register a name). Overridable so tests can inject a fake IBinder.
     */
    internal open fun resolveBinder(): IBinder? {
        serviceManagerBinder()?.let { noteSource("servicemanager"); return it }
        val fromBroadcast = HelperBinderHolder.binder?.takeIf { it.isBinderAlive } ?: return null
        noteSource("broadcast")
        return fromBroadcast
    }

    /** ServiceManager lookup by name. Separate seam so the broadcast fallback can be tested. */
    internal open fun serviceManagerBinder(): IBinder? = helperServiceBinder()

    /** One line per change of transport — the daemon is resolved on every reconnect. */
    private fun noteSource(source: String) {
        if (lastSource == source) return
        lastSource = source
        Log.i(TAG, "binder source: $source")
    }

    companion object {
        /**
         * The daemon forwards the raw autoservice transact return code in status.
         * Validated on Leopard 3 2026-05-28:
         *   setInt real action → status = 1
         *   setInt no-op       → status = 0
         *   getInt success     → status = 0 (value follows)
         *   error / no reply   → status < 0 (-1 daemon exception, -999 no reply data)
         *
         * A write is accepted on status >= 0 (using == 0 marked every real action
         * as a failure). A read is accepted only on status == 0.
         * See HelperClientStatusTest.
         */
        /** Our end of TX_REGISTER_CLIENT: the daemon links to this Binder's death to learn that
         *  our process is gone. Process-wide and lazy — it must outlive every client instance,
         *  and constructing it eagerly would drag android.os.Binder into plain JVM tests. */
        private val clientToken: android.os.Binder by lazy { android.os.Binder() }

        internal fun writeAccepted(status: Int): Boolean = status >= 0
        internal fun readAccepted(status: Int): Boolean = status == 0

        private const val TAG = "HelperClient"
        private const val REQ_TIMEOUT_MS = 2000L
        /** The start verbs' answer (dtc scan / erase, tpms read / write, firmware) from a daemon that does not know the code. */
        private const val DTC_SCAN_NOT_HANDLED = -2
        /** Budget for a [writeStatus] beforeSend guard (e.g. DriveModeChannel's terrain speed
         *  re-check): well under REQ_TIMEOUT_MS so a slow guard cannot hold the transport mutex
         *  for the whole shared write budget, or make a caller behind it wait the full 2 s just
         *  to be told the helper looked "unreachable" (2026-09-27, review round 2). 1 s fits one
         *  on-device `service call` speed read over ADB with room for load; a tighter budget would
         *  refuse terrain switches whenever the read is merely slow. */
        private const val GUARD_TIMEOUT_MS = 1_000L
        /** Budget for one daemon-side forcing op. For TX_LAUNCH_FREEFORM it is counted from the
         *  moment the channel is held, and the daemon spends it as: launch retry loop (~9.5s on a
         *  cold start) + pin loop + grace poll sleeps, capped by its GRACE_DEADLINE_MS = 11.5s, plus
         *  a ~3s fullscreen restore on the failure path — ~14.5s worst case; the remaining ~0.5s
         *  covers the reply and the bounded, unbudgeted tail of the last poll (re-resolve, at most
         *  one re-pin, re-read). */
        private const val FORCE_TIMEOUT_MS = 15000L
        /** How long [launchFreeform] waits for the channel before giving up. Separate from
         *  FORCE_TIMEOUT_MS so a queued launch still gets the full daemon budget; the caller's
         *  worst case is the sum (20s), which the split/cluster callers absorb fail-soft. */
        private const val MUTEX_WAIT_MS = 5_000L
        /** How long [setAutoVoiceActive] waits for the channel; NO_ANSWER after that, which
         *  AutoVoiceDuck retries for an off call. */
        private const val AUTO_VOICE_LOCK_WAIT_MS = 5_000L
        /** TX_READ_BATCH budget: 58 in-process transacts typically take ~100 ms; 5 s is a 50× margin. */
        const val BATCH_TIMEOUT_MS = 5_000L
        /** TX_RAISE_FREEFORM_TASK budget: two shell spawns (resolve-activity + am start).
         *  4.5 s comfortably covers ~2 × 1.5 s worst-case on cold DiLink hardware, while
         *  staying well below the reroute reaction budget. FORCE_TIMEOUT_MS (15 s) would be
         *  wrong since this call runs inside the session mutex on every media-key reroute. */
        private const val RAISE_TIMEOUT_MS = 4_500L
        /** TX_DUMP_FIDS budget: daemon loads SDK classes + iterates all declared fields + marshals
         *  the joined string. 4.5 s matches RAISE_TIMEOUT_MS (same cold-DiLink baseline); no mutex
         *  is held during this call so the budget can be generous. Applied PER chunk transact. */
        private const val DUMP_FIDS_TIMEOUT_MS = 4_500L

        /** TX_LIST_DISPLAYS budget: one `dumpsys display` under the daemon's own 4 s bound,
         *  plus marshalling. Runs inside a projection attempt, so it must not sit on the
         *  default 2 s and report "no cluster display" on a merely slow head unit. */
        private const val LIST_DISPLAYS_TIMEOUT_MS = 5_000L
        /** TX_ACTIVATE_CLUSTER_DISPLAY worst case under the daemon's own bounds: `service check`
         *  2 s + sendInfo(16) on both service names 2 x 2 s + the 3 s gap + sendInfo(35) on both
         *  names 2 x 2 s = 13 s, plus up to 0.5 s reader join per timed-out spawn (5 x 0.5 s). */
        private const val CLUSTER_ACTIVATION_TIMEOUT_MS = 16_000L

        /** TX_CLUSTER_WM_DIAG budget: two `dumpsys` calls under the daemon's own 4 s bound each,
         *  plus marshalling. Dump-only, so a generous budget costs nothing at runtime. */
        private const val WM_DIAG_TIMEOUT_MS = 10_000L

        /** TX_DUMP_DIAG_EXTRAS budgets: fast path (`pidof` 1.5 s + direct procfs read) vs a11y
         *  desync path (adds two bounded `dumpsys` calls, 3 s each). */
        private const val DUMP_DIAG_EXTRAS_TIMEOUT_MS = 3_000L
        private const val DUMP_DIAG_EXTRAS_A11Y_TIMEOUT_MS = 12_000L

        /** TX_READ_HU_METRICS (zero-fork direct file reads) & TX_READ_TOP_PROCS (2.5 s bounded top). */
        private const val HU_METRICS_TIMEOUT_MS = 2_000L
        private const val HU_TOP_PROCS_TIMEOUT_MS = 3_500L

        /** Safety cap on the number of TX_DUMP_FIDS loop iterations (chunks). 64 × 64 KiB = 4 MiB,
         *  far above any realistic SDK catalog size; guards against a misbehaving daemon. */
        private const val MAX_DUMP_CHUNKS = 64

        /** Highest Android SDK level where TX_SET_TASK_SPLIT_PRIMARY is allowed (#385). */
        private const val SPLIT_PRIMARY_MAX_SDK = 29
    }
}

private val BACKGROUND_HELPER_TRANSACTIONS: Set<Int> = setOf(
    HelperBinderProtocol.TX_READ_BATCH,
    HelperBinderProtocol.TX_READ_TOP_PROCS,
    HelperBinderProtocol.TX_READ_HU_METRICS,
    HelperBinderProtocol.TX_CELL_STREAM_LISTEN,
    HelperBinderProtocol.TX_CELL_STREAM_SNAPSHOT,
    HelperBinderProtocol.TX_CLUSTER_DISPLAY_DIAG,
    HelperBinderProtocol.TX_CLUSTER_WM_DIAG,
    HelperBinderProtocol.TX_PUSH_STATUS,
    HelperBinderProtocol.TX_REC_STATUS,
    HelperBinderProtocol.TX_DTC_SCAN_STATUS,
    HelperBinderProtocol.TX_DIAG_JOB_STATUS,
    HelperBinderProtocol.TX_OFFREPORT_STATUS,
    HelperBinderProtocol.TX_DUMP_DIAG_EXTRAS,
)

internal fun priorityForTransaction(code: Int): PriorityMutex.Priority =
    if (code in BACKGROUND_HELPER_TRANSACTIONS) {
        PriorityMutex.Priority.BACKGROUND
    } else {
        PriorityMutex.Priority.INTERACTIVE
    }
