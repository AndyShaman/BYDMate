package com.bydmate.app.helper

import android.os.IBinder

/**
 * Wire contract shared by the in-app binder client (HelperClientImpl) and the
 * shell-uid daemon (HelperDaemon). The daemon registers under SERVICE_NAME via
 * ServiceManager.addService; the app reaches it with ServiceManager.getService +
 * IBinder.transact.
 *
 * Parcel layout (after data.writeInterfaceToken(DESCRIPTOR) on the request):
 *   TX_PING  : request (no args)                       -> reply: writeInt(status=0)
 *   TX_READ  : writeInt(tx), writeInt(dev), writeInt(fid)
 *                                                        -> reply: writeInt(status), writeInt(value)
 *   TX_WRITE : writeInt(dev), writeInt(fid), writeInt(value)
 *                                                        -> reply: writeInt(status), writeInt(value)
 *   TX_CREATE_VIRTUAL_DISPLAY : writeString(name), writeInt(width), writeInt(height),
 *                               writeInt(density), writeInt(flags), Surface.writeToParcel(surface)
 *       -> reply: writeInt(status), writeInt(displayId)   // status 0 = ok, displayId>0
 *   TX_RELEASE_VIRTUAL_DISPLAY : writeInt(displayId)      -> reply: writeInt(status), writeInt(0)
 *   TX_LAUNCH_APP : writeString(packageName)              -> reply: writeInt(status), writeInt(0)
 *   TX_GET_TASK_ID : writeString(packageName)             -> reply: writeInt(status), writeInt(taskId)  // taskId -1 = not found
 *   TX_MOVE_TASK_TO_DISPLAY : writeInt(taskId), writeInt(displayId)   -> reply: writeInt(status), writeInt(0)
 *   TX_SET_TASK_BOUNDS : writeInt(taskId), writeInt(left), writeInt(top), writeInt(right), writeInt(bottom)
 *       -> reply: writeInt(status), writeInt(0)
 *   TX_SET_FOCUSED_TASK : writeInt(taskId)                -> reply: writeInt(status), writeInt(0)
 *   TX_SET_TASK_WINDOWING_MODE : writeInt(taskId), writeInt(windowingMode), writeInt(activityType)
 *       -> reply: writeInt(status), writeInt(0)
 *       activityType = trailing int, absent on old clients -> RECENTS (see PANE_TYPE_*).
 *   TX_GRANT_OVERLAY_PERMISSION : (no args)               -> reply: writeInt(status), writeInt(0)
 *   TX_LAUNCH_AND_FORCE : writeString(packageName), writeInt(displayId), writeInt(width), writeInt(height)
 *       -> reply: writeInt(status), writeInt(0)           // status 0 = redirection completed
 *   TX_ENABLE_ACCESSIBILITY : (no args)                   -> reply: writeInt(status), writeInt(0)  // status 0 = our a11y service enabled
 *   TX_RECOVER_ACCESSIBILITY : (no args)                  -> reply: writeInt(status), writeInt(0)  // status 0 = re-enabled after force-stop
 *   TX_CLUSTER_DISPLAY_DIAG : (no args)                   -> reply: writeInt(status), writeInt(0)  // 0 = snapshot thread started, 1 = already ran this daemon lifetime; snapshot is async
 *       Side effect only: read-only cluster-display diagnostics logged under tag bydmate_helper.
 *       The caller normally never receives this reply: the daemon force-stops the calling
 *       package as the first step, so the client's binder call dies with its process.
 *   TX_PUT_GLOBAL_SETTING : writeString(key), writeInt(value)
 *       -> reply: writeInt(status), writeInt(0)   // status 0 = settings put global succeeded; -1 = not whitelisted / failed
 *   TX_SET_APP_HIDDEN : writeString(packageName), writeInt(hidden: 1=disable 0=enable)
 *       -> reply: writeInt(status), writeInt(0)   // status 0 = ok; -1 = not whitelisted / failed
 *   TX_ENABLE_NOTIFICATION_LISTENER : (no args)           -> reply: writeInt(status), writeInt(0)  // status 0 = our listener stub enabled
 *   TX_DISALLOW_NOTIFICATION_LISTENER : (no args)         -> reply: writeInt(status)  // status 0 = our listener stub disallowed (#325 rebind)
 *   TX_PRESS_BACK : (no args)                             -> reply: writeInt(status), writeInt(0)  // status 0 = system Back key sent
 *   TX_PRESS_HOME : (no args)                             -> reply: writeInt(status), writeInt(0)  // status 0 = system Home key sent
 *   TX_SET_CLUSTER_MODE: [int on(0|1)] -> [int status]; status 0 = ok.
 *   TX_GET_TASK_STATE : writeString(packageName), writeInt(preferredTaskId), writeInt(preferredDisplayId)
 *       preferredTaskId = trailing int (<=0 or absent on old clients -> no task id preference).
 *       preferredDisplayId = trailing int (<0 or absent on old clients -> no display preference).
 *       -> reply: writeInt(status), then on status 0:
 *          writeInt(taskId)   // -1 = no running task
 *          writeInt(windowingMode), writeInt(left), writeInt(top), writeInt(right), writeInt(bottom)
 *          writeInt(displayId) // 7th int (additive; absent on old daemons -> 0)
 *          All six leading ints are always present when status == 0; taskId -1 means not running (others = 0).
 *   TX_APP_SPLIT_SUPPORTED : writeString(packageName)
 *       -> reply: writeInt(status), writeInt(supported)   // status -1 on exception; supported 0|1
 *   TX_GET_VERSION : (no args)
 *       -> reply: writeInt(status=0), writeInt(versionCode)  // BuildConfig.VERSION_CODE frozen at spawn time
 *       An old daemon without this handler makes transact return false → client treats it as null.
 *   TX_GET_TOP_PACKAGE : (no args)
 *       -> reply: writeInt(status=0), writeString(packageName)  // "" when no top task
 *       An old daemon without this handler makes transact return false → client returns null.
 *   TX_RAISE_FREEFORM_TASK : writeString(packageName), writeInt(displayId), writeInt(activityType), writeInt(preferredTaskId)
 *       -> reply: writeInt(status), writeInt(0)  // status 0 = ok; -1 = failed/component unresolved
 *       activityType = trailing int, absent on old clients → RECENTS (see PANE_TYPE_*).
 *       preferredTaskId = trailing int, <=0 or absent on old clients -> match task on displayId.
 *       An old daemon without this handler makes transact return false → client returns false.
 *   TX_REGISTER_CLIENT : writeStrongBinder(clientBinder)   -> reply: writeInt(status=0)
 *   TX_DUMP_FIDS : (no args)
 *       -> reply: writeInt(status), writeString(dump)  // status 0 = ok; -1 = reflection failed
 *       dump = sorted "ClassName.FIELD_NAME=value" lines joined with \n; empty string on non-BYD firmware.
 *       An old daemon without this handler makes transact return false → client returns null.
 *
 * Projection status: 0 = success, <0 = error/unavailable. Surface is written LAST so a
 * marshalling test can assert the scalar args without round-tripping the Surface.
 *
 * status/value carry the raw autoservice transact result (see HelperDaemon).
 */
object HelperBinderProtocol {
    const val SERVICE_NAME = "bydmate_helper"
    const val DESCRIPTOR = "com.bydmate.app.helper.IHelper"

    /**
     * Broadcast delivery of the daemon's IBinder — the H2 fallback for firmwares where
     * ServiceManager.addService is refused for the shell domain (qti/trinket, DiLink 3.0,
     * #64/#148). Same channel D+ (aps_diplus) uses on those cars: the daemon never registers
     * a service name, it hands its Binder to the app in a broadcast extra.
     *
     * The receiver must stay exported (the sender is the shell uid, not us), so the app
     * authenticates the intent by three independent facts: the spawn token it generated for
     * THIS spawn, the binder's interface descriptor, and — afterwards — the version the daemon
     * reports over TX_GET_VERSION.
     */
    const val ACTION_BINDER = "com.bydmate.app.helper.BINDER"
    const val RECEIVER_CLASS = "com.bydmate.app.helper.HelperBinderReceiver"

    /** Extras of [ACTION_BINDER]: one Bundle (a Binder cannot be an Intent extra directly). */
    const val EXTRA_BUNDLE = "helper"
    const val KEY_BINDER = "binder"
    const val KEY_TOKEN = "token"
    const val KEY_VERSION = "version"   // Long — BuildConfig.VERSION_CODE of the spawning APK
    const val KEY_PID = "pid"

    const val TX_PING = IBinder.FIRST_CALL_TRANSACTION       // 1
    const val TX_READ = IBinder.FIRST_CALL_TRANSACTION + 1   // 2
    const val TX_WRITE = IBinder.FIRST_CALL_TRANSACTION + 2  // 3
    // tx 4, 5 retired (diagnostic listDisplays / getInstrumentFeature) — slots left as gaps.

    const val TX_CREATE_VIRTUAL_DISPLAY = IBinder.FIRST_CALL_TRANSACTION + 5    // 6
    const val TX_RELEASE_VIRTUAL_DISPLAY = IBinder.FIRST_CALL_TRANSACTION + 6   // 7
    const val TX_LAUNCH_APP = IBinder.FIRST_CALL_TRANSACTION + 7                // 8
    const val TX_GET_TASK_ID = IBinder.FIRST_CALL_TRANSACTION + 8               // 9
    const val TX_MOVE_TASK_TO_DISPLAY = IBinder.FIRST_CALL_TRANSACTION + 9      // 10
    const val TX_SET_TASK_BOUNDS = IBinder.FIRST_CALL_TRANSACTION + 10          // 11
    const val TX_SET_FOCUSED_TASK = IBinder.FIRST_CALL_TRANSACTION + 11         // 12
    const val TX_SET_TASK_WINDOWING_MODE = IBinder.FIRST_CALL_TRANSACTION + 12  // 13
    const val TX_GRANT_OVERLAY_PERMISSION = IBinder.FIRST_CALL_TRANSACTION + 13 // 14
    const val TX_LAUNCH_AND_FORCE = IBinder.FIRST_CALL_TRANSACTION + 14         // 15
    const val TX_ENABLE_ACCESSIBILITY = IBinder.FIRST_CALL_TRANSACTION + 15     // 16
    const val TX_PUT_GLOBAL_SETTING = IBinder.FIRST_CALL_TRANSACTION + 16       // 17
    const val TX_SET_APP_HIDDEN = IBinder.FIRST_CALL_TRANSACTION + 17           // 18
    const val TX_ENABLE_NOTIFICATION_LISTENER = IBinder.FIRST_CALL_TRANSACTION + 18  // 19
    /** Cluster compositor power via the auto_container service (Wave P). [int on] -> [int status]. */
    val TX_SET_CLUSTER_MODE = IBinder.FIRST_CALL_TRANSACTION + 19

    /**
     * Batched autoservice read. Request: int count, then count × (int tx, int dev, int fid).
     * Reply: int count, then count × (int status, int value) — same (status, value)
     * convention as TX_READ, one pair per requested triple, in request order.
     * count outside [1, MAX_BATCH_ITEMS] → reply is a single int 0 (no pairs).
     * Added in wave L; an older daemon returns false for this code (unknown
     * transaction → Binder.onTransact default), which the client treats as
     * "batch unsupported" and falls back to per-fid reads.
     */
    val TX_READ_BATCH: Int = IBinder.FIRST_CALL_TRANSACTION + 20

    /** Direct freeform launch for cluster projection and split panes: [String pkg, int displayId,
     *  int left, int top, int right, int bottom, int activityType] -> [int status (0 ok, -2 freeform
     *  unavailable, -1 failed), int 0]. activityType = trailing int, absent on old clients →
     *  RECENTS (see PANE_TYPE_*). */
    val TX_LAUNCH_FREEFORM: Int = IBinder.FIRST_CALL_TRANSACTION + 21          // 22

    /** `wm density` override on a NON-default display: [int displayId, int density
     *  (0 = reset)] -> [int status, int 0, String readback]. Maps the projection scale regulator
     *  onto the real cluster display in direct mode. The readback is what `wm density -d <id>`
     *  prints right after the write (`Physical density: N; Override density: M`) — additive
     *  trailing field, old clients read the two ints and stop, and a new client against an old
     *  daemon finds no bytes left and reads it as empty. */
    val TX_SET_DISPLAY_DENSITY: Int = IBinder.FIRST_CALL_TRANSACTION + 22      // 23

    /** `pm grant` of android.permission.READ_LOGS to our own package (development permission,
     *  hardcoded target) so the in-app log recorder sees the daemon's logcat lines.
     *  (no args) -> [int status, int 0]. */
    val TX_GRANT_READ_LOGS: Int = IBinder.FIRST_CALL_TRANSACTION + 23          // 24

    /** Enable (1) or disable (0) the Wi-Fi hotspot via BydTetheringInterface / ConnectivityManager
     *  reflection (TETHERING_WIFI = 0). Requires TETHER_PRIVILEGED held by shell uid.
     *  Request: [int enable: 1=on, 0=off] -> [int status (0=ok, -1=fail), int 0]. */
    val TX_SET_HOTSPOT: Int = IBinder.FIRST_CALL_TRANSACTION + 24              // 25

    /** Reads windowing state (taskId, windowingMode, bounds) for a package via ActivityTaskManager.
     *  Request: [String pkg] -> [int status (0=ok/-1=error), int taskId (-1=not running),
     *  int windowingMode, int left, int top, int right, int bottom].
     *  All seven ints are present when status == 0; taskId -1 means no running task (others = 0). */
    val TX_GET_TASK_STATE: Int = IBinder.FIRST_CALL_TRANSACTION + 25           // 26

    /** Queries IStatusBarService.isAppSuportSplit (BYD extension, tx 82) for split-screen eligibility.
     *  Request: [String pkg] -> [int status (0=ok/-1=exception), int supported (0|1)]. */
    val TX_APP_SPLIT_SUPPORTED: Int = IBinder.FIRST_CALL_TRANSACTION + 26      // 27

    /** Force-stops [packageName] via IActivityManager.forceStopPackage (shell uid holds
     *  FORCE_STOP_PACKAGES). Used before freeform re-launch to clear a stale fullscreen task
     *  that resists windowing-mode changes (on-car: Home+relaunch leaves task mode=1 invisible).
     *  Request: [String pkg] -> [int status (0=ok/-1=failed), int 0]. */
    val TX_FORCE_STOP: Int = IBinder.FIRST_CALL_TRANSACTION + 27               // 28

    /** Returns the versionCode the daemon was compiled with (BuildConfig.VERSION_CODE, frozen at
     *  spawn time since CLASSPATH is fixed to the APK at spawn). The client uses this to detect
     *  stale daemons that survived an APK update. (no args) -> [int status (0=ok), int versionCode].
     *  An old daemon without this handler makes transact return false → client returns null. */
    val TX_GET_VERSION: Int = IBinder.FIRST_CALL_TRANSACTION + 28              // 29

    /** Returns the package name of the foreground (top-of-stack) task via getTasks reflection.
     *  Used by the media-key reroute guard to detect when com.byd.mediacenter has surfaced over
     *  an active split without a per-package fullscreen-mode query that is false for backgrounded
     *  tasks. (no args) -> [int status (0=ok/-1=error), String packageName ("" when no top task)].
     *  An old daemon without this handler makes transact return false → client returns null. */
    val TX_GET_TOP_PACKAGE: Int = IBinder.FIRST_CALL_TRANSACTION + 29          // 30

    /**
     * Raises an existing freeform task to front via `am start --windowingMode 5
     * [--activityType 3] --display <displayId> -n <component>`, relaunching it when its live
     * activityType diverges from the requested one. Used by reAssertSplitZOrder to
     * recover split pane Z-order after a steering-wheel media key event (Task N: up to 391
     * recents-typed pane tasks nested under a shared root task, so setFocusedRootTask on a leaf id
     * was a no-op; panes are STANDARD from 392, but the raise stays the primary path).
     *
     * Request: [String pkg, int displayId, int activityType]
     * Reply:   [int status (0=ok, -1=failed/unresolved), int 0]
     *
     * An old daemon without this handler makes transact return false → client returns false
     * and falls back to setFocusedTask (386-era behavior). New TX only; no changes to prior codes.
     */
    val TX_RAISE_FREEFORM_TASK: Int = IBinder.FIRST_CALL_TRANSACTION + 30      // 31

    /**
     * Reflects all static int/long constants from android.hardware.bydauto.BYDAutoFeatureIds
     * and BYDAutoConstants (and their declared inner classes) via plain reflection.
     * Returns sorted "ClassName.FIELD=value" lines joined with \n; empty string on firmware
     * without the BYD SDK classes (non-BYD Android). No hidden-API bypass needed: the daemon
     * runs under app_process where hidden-API enforcement is inactive.
     *
     * Chunked transport (v2, Q4): the full dump may exceed the ~1 MB binder transaction limit.
     * Request:  int offset  (0-based byte offset into the UTF-8 encoded dump string; send 0 first)
     * Reply:    int status  (0 = ok, -1 = reflection / internal error)
     *           int totalLength  (total UTF-8 byte count; fixed across chunks for one sequence)
     *           byte[] chunk     (up to [DUMP_CHUNK_MAX] bytes starting at [offset])
     * Client loops: send next offset = previous offset + chunk.size; stop when offset >= totalLength.
     * Daemon builds the full dump on offset==0 and caches it (@Volatile); subsequent offsets reuse
     * the cache.
     * On old daemons (pre-Q4) transact returns false → client returns [DumpFidsResult.BinderAbsent].
     */
    val TX_DUMP_FIDS: Int = IBinder.FIRST_CALL_TRANSACTION + 31               // 32

    /**
     * Returns the windowing state of the top root task on the primary display (display 0).
     * Used by SplitSessionManager to detect when a foreign fullscreen app has covered the split
     * session (COVERED teardown, Q3 / F-3). Uses the same getTasks reflection surface as
     * TX_GET_TASK_STATE and TX_GET_TOP_PACKAGE.
     *
     * (no args) -> [int status (0=ok/-1=error/no task), String pkg, int taskId,
     *               int windowingMode, int activityType, int displayId]
     *
     * An old daemon without this handler makes transact return false → client returns null,
     * and SplitSessionManager skips COVERED detection that tick (fail-safe).
     */
    val TX_GET_TOP_TASK: Int = IBinder.FIRST_CALL_TRANSACTION + 32            // 33

    /**
     * Enters the vehicle's native 3:7 split via IActivityTaskManager.enterSplitMode() (BYD
     * extension, present only on platformized firmware — ro.build.ui_platformized=1, OTA V1.6).
     *
     * (no args) -> [int status (see SPLIT37_*), int areaMode]
     * areaMode is re-read with getScreenAreaInfoForMulti() AFTER the call: 3 = split on screen,
     * 4 = fullscreen (the split did not come up), -1 = unreadable.
     *
     * An old daemon without this handler makes transact return false → client returns null,
     * which the split engine reads as "daemon outdated", never as a firmware verdict.
     */
    val TX_SPLIT37_ENTER: Int = IBinder.FIRST_CALL_TRANSACTION + 33          // 34

    /**
     * Geometry of the native split areas: area 1 (narrow pane), 2 (wide pane), 4 (fullscreen),
     * in that order. Root ids come from getRootTaskIdByAreaId(areaId), bounds from the matching
     * entry of getAllRootTaskInfos().
     *
     * (no args) -> [int status (see SPLIT37_*), int areaMode,
     *               then 3 × (int rootTaskId, int left, int top, int right, int bottom)]
     * A root that has no id or is not listed by getAllRootTaskInfos is reported as
     * rootTaskId -1 with zero bounds.
     */
    val TX_SPLIT37_AREA_INFO: Int = IBinder.FIRST_CALL_TRANSACTION + 34      // 35

    /**
     * Reparents a task into a native split root: `am stack move-task <taskId> <rootTaskId> true|false`
     * (= activity_task tx 54 moveTaskToRootTask; MANAGE_ACTIVITY_TASKS is held by shell uid),
     * followed by a resize to the given bounds when the rect is non-empty (right>left && bottom>top).
     *
     * Request: [int taskId, int rootTaskId, int left, int top, int right, int bottom, int toTop]
     * Reply:   [int status (see SPLIT37_*), int 0]
     * toTop = trailing int (1 = onTop, 0 = to the bottom of the root), absent on old clients → 1.
     * A move into the root the task already lives in does not change its order, so the engine
     * bounces such a task through the fullscreen root with toTop = 0 before moving it back on top.
     */
    val TX_SPLIT37_MOVE_TASK: Int = IBinder.FIRST_CALL_TRANSACTION + 35      // 36

    /**
     * Area a task currently lives in, via getTaskAreaIdForMulti(taskId): 1 = narrow pane,
     * 2 = wide pane, 4 = fullscreen (the task escaped the split).
     *
     * Request: [int taskId] -> [int status (see SPLIT37_*), int areaId (-1 when unreadable)]
     */
    val TX_SPLIT37_TASK_AREA: Int = IBinder.FIRST_CALL_TRANSACTION + 36      // 37

    /**
     * Swaps the two split sides via SwapSplitPosition() (exact name, capital S). The root tasks
     * keep their sizes — the narrow root stays narrow and moves to the other edge.
     *
     * (no args) -> [int status (see SPLIT37_*), int 0]
     */
    val TX_SPLIT37_SWAP: Int = IBinder.FIRST_CALL_TRANSACTION + 37           // 38

    /**
     * Switches the split container mode via changeSplitScreenMode(mode): 101 = the narrow (primary)
     * container takes the whole screen, 102 = the wide (second) one does, i.e. the split leaves the
     * screen with the firmware's own slider handle at the edge. This is how a session ends — moving
     * the tasks out by hand leaves the firmware in the split with one empty pane.
     *
     * Request: [int mode] -> [int status (see SPLIT37_*), int areaMode]
     * areaMode is re-read with getScreenAreaInfoForMulti() AFTER the call: 1 = only the narrow
     * container on screen, 2 = only the wide one, 3 = split, 4 = fullscreen, -1 = unreadable.
     *
     * An old daemon without this handler makes transact return false → client returns null, which
     * the split engine reads as "daemon outdated" and falls back to the move-to-fullscreen-root path.
     */
    val TX_SPLIT37_CHANGE_MODE: Int = IBinder.FIRST_CALL_TRANSACTION + 38    // 39

    /**
     * Recovers the steering-wheel accessibility service on Android 10 (DiLink 3.0/4.0) after the
     * firmware's quickboot force-stop at ignition off: AccessibilityManagerService parks our
     * component in UserState.mBindingServices and skips it on every settings rewrite, so
     * TX_ENABLE_ACCESSIBILITY reports success while the framework never binds. The daemon
     * force-stops com.bydmate.app (PackageMonitor.onHandleForceStop is the only in-framework path
     * that clears mBindingServices), re-enables the service and restarts our foreground service.
     *
     * (no args) -> [int status (0 = re-enabled, -1 = failed), int 0]
     * The caller normally never sees the reply: its own process is force-stopped mid-call, so a
     * timeout / dead binder is the expected outcome, not an error.
     */
    val TX_RECOVER_ACCESSIBILITY: Int = IBinder.FIRST_CALL_TRANSACTION + 39  // 40

    /**
     * Read-only diagnostic snapshot for cars where the cluster projection display never resolves
     * (DiLink 3/4, issue #182): firmware props, the display lists of DisplayManager and
     * SurfaceFlinger, the projection-related services and which SurfaceControl methods exist under
     * shell uid. Collection only — no auto_container command, no SurfaceControl invocation, no
     * settings write. The output goes to logcat under the `bydmate_helper` tag the app's log
     * recorder already captures, so an ordinary user log carries it.
     *
     * (no args) -> [int status (0 = snapshot logged, -1 = failed), int 0]
     */
    val TX_CLUSTER_DISPLAY_DIAG: Int = IBinder.FIRST_CALL_TRANSACTION + 40  // 41

    /**
     * Full display inventory read out of `dumpsys display` under shell uid (issue #194).
     * The projection needs it on firmwares where BYD whitelisted DisplayManager per app and the
     * app uid sees display 0 only, so [com.bydmate.app.cluster.ClusterProjectionManager]'s own
     * lookup finds no cluster surface. Read-only: one dumpsys, nothing is written or invoked.
     * Synchronous and not rate-limited (unlike TX_CLUSTER_DISPLAY_DIAG, which spawns a whole
     * snapshot): the caller needs the answer inside one projection attempt.
     *
     * (no args) -> [int status (0 = ok, -1 = failed), int count, then per display:
     *   int displayId, String name, int width, int height, int densityDpi,
     *   String ownerPkg ("" when none), int ownerUid (-1 when none),
     *   String flags (comma-separated, "" when none)]
     */
    val TX_LIST_DISPLAYS: Int = IBinder.FIRST_CALL_TRANSACTION + 41  // 42

    /**
     * WindowManager-side readback for the cluster scale investigation (direct mode, DiLink 4.0):
     * what `dumpsys window displays` says about every display's density (`init=…` line, which
     * carries the `base=` override when one is in force) and what configuration the projected
     * app's activity last reported (`mLastReportedConfiguration`, i.e. the dpi the app itself
     * received). `dumpsys display` alone cannot answer either question — it prints the display
     * device density, not the WindowManager override. Read-only: two bounded dumpsys calls.
     *
     * Request: [String projectedPkg ("" = skip the activity lookup)]
     * Reply:   [int status (0 = ok, -1 = failed), String wmDisplays, String navTaskConfig]
     * Both strings are newline-joined, already capped lines; empty when nothing matched.
     * An old daemon without this handler makes transact return false → client returns null.
     */
    val TX_CLUSTER_WM_DIAG: Int = IBinder.FIRST_CALL_TRANSACTION + 42  // 43

    /**
     * Registers the app process with the daemon so it stops re-announcing its Binder
     * (broadcast transport only, #64/#148). The app sends a plain Binder of its own; the daemon
     * links to its death and resumes the re-announce timer when the app process goes away.
     *
     * Request: [IBinder client] -> [int status (0 = registered)]
     * An old daemon without this handler makes transact return false → client returns null and
     * simply keeps receiving one broadcast per re-announce interval.
     */
    val TX_REGISTER_CLIENT: Int = IBinder.FIRST_CALL_TRANSACTION + 43  // 44

    /**
     * Installs the fid push subscription: the daemon registers vendor listeners for the given fids
     * and pushes every event back over [TX_PUSH_EVENT]. A repeated call replaces the whole
     * subscription (the previous listeners are unregistered first).
     *
     * Each fid travels with its device because the app owns the resolved fid catalog and the daemon
     * does not — see FidPushWire.
     *
     * Request: [IBinder callback, int count, count × (int fid, int device)]
     * Reply:   [int status (0 = ok, -1 = failed), int count, count × (int fid, int device, String outcome)]
     * outcome is "OK", "unsupported", or the exception the registration threw.
     * An old daemon without this handler makes transact return false → client returns null.
     */
    val TX_PUSH_SUBSCRIBE: Int = IBinder.FIRST_CALL_TRANSACTION + 44  // 45

    /** Drops every push listener and the callback. (no args) -> [int status, int unregistered]. */
    val TX_PUSH_UNSUBSCRIBE: Int = IBinder.FIRST_CALL_TRANSACTION + 45  // 46

    /**
     * Live state of the subscription for the diagnostic dump.
     *
     * (no args) -> [int status (0 = ok), int count,
     *   count × (int fid, int device, String outcome, int events, int lastIntValue,
     *            double lastDoubleValue, long lastTsElapsed),
     *   int callbackAlive (0|1), int deliverErrors, int packets, int events, int coalesced]
     */
    val TX_PUSH_STATUS: Int = IBinder.FIRST_CALL_TRANSACTION + 46  // 47

    /**
     * The one transaction that runs daemon → app, on the plain Binder the app hands over with
     * [TX_PUSH_SUBSCRIBE]. Sent FLAG_ONEWAY, so the daemon never blocks on the app.
     *
     * One transact carries a whole flush of the daemon's coalescing buffer — the last value of
     * every fid that moved in the window, never more than one event per subscribed fid.
     *
     * Request: [int count, count × (int fid, int intValue, double doubleValue, long tsElapsed)]
     * under [PUSH_CALLBACK_DESCRIPTOR]. No reply.
     */
    val TX_PUSH_EVENT: Int = IBinder.FIRST_CALL_TRANSACTION + 47  // 48

    /** Interface token of [TX_PUSH_EVENT] — the app's callback binder, not the daemon's stub. */
    const val PUSH_CALLBACK_DESCRIPTOR = "com.bydmate.app.helper.push.callback"

    /**
     * Starts the diagnostic fid recorder: the daemon registers a listener of its own on every fid
     * of the given devices and logs each changed value under the `FidRec` tag. An empty device
     * list means every device the daemon knows a listener class for. Independent of the push
     * subscription — starting or stopping a recording never touches it.
     *
     * Request: [int count, count × int device]  (count above MAX_REC_DEVICES is read as empty)
     * Reply:   [int status (0 = ok, -1 = failed), int devices, int registeredFids]
     * An old daemon without this handler makes transact return false → client returns null.
     */
    val TX_REC_START: Int = IBinder.FIRST_CALL_TRANSACTION + 48  // 49

    /** Unregisters every recorder listener. (no args) -> [int status, int devicesUnregistered]. */
    val TX_REC_STOP: Int = IBinder.FIRST_CALL_TRANSACTION + 49  // 50

    /**
     * Live state of the recorder for the diagnostic dump and the broadcast answer.
     *
     * (no args) -> [int status (0 = ok), int running (0|1), int totalEvents,
     *   int deviceCount, deviceCount × (int device, int registered, int total, int filtered,
     *                                   int events, String error),
     *   int topCount, topCount × (int fid, String symbol, int events, int lastIntValue,
     *                             double lastDoubleValue)]
     */
    val TX_REC_STATUS: Int = IBinder.FIRST_CALL_TRANSACTION + 50  // 51

    /**
     * Reads one Settings.Global key under shell uid (`settings get global`), the read side of
     * [TX_PUT_GLOBAL_SETTING] and bounded by the same key whitelist. Feeds the sentry toggle,
     * which has to know the current state before it can flip it.
     *
     * Request: [String key] -> [int status (0 = ok, -1 = not readable / not whitelisted),
     *   int value]. An old daemon without this handler makes transact return false → the client
     * returns null and the toggle reports an unknown state instead of guessing.
     */
    val TX_GET_GLOBAL_SETTING: Int = IBinder.FIRST_CALL_TRANSACTION + 51  // 52

    /**
     * Arms the power-off Telegram report (3.19): the daemon keeps it and sends it itself when its
     * own listener on the power fids sees the car switched off (see helper/offreport). A repeated
     * call replaces the report. The handler only stores it and answers: the listener registration
     * (retried every 30 s while a fid is missing) and the priming reads run on the daemon's worker.
     * An arm also lets the daemon deliver the reports still pending from earlier power-offs.
     *
     * Request: [String id, String token, long chatId, String text with `{{time}}`,
     *   String lateMark with `{{time}}` (the «(записано в HH:MM)» line of a pending delivery)]
     * Reply:   [int status (0 = armed, -1 = refused / failed)]
     * An old daemon without this handler makes transact return false → the client returns false,
     * and the app, finding the daemon alive, logs it as outdated.
     */
    val TX_OFFREPORT_ARM: Int = IBinder.FIRST_CALL_TRANSACTION + 52  // 53

    /**
     * Drops the armed report and every pending one (the report was switched off or the bot
     * disconnected). (no args) -> [int status (0 = ok, the pending files are gone; 1 = a file could
     * not be deleted, ask again)]. Outcomes already kept stay.
     */
    val TX_OFFREPORT_DISARM: Int = IBinder.FIRST_CALL_TRANSACTION + 53  // 54

    /**
     * Where one report id stands (unknown / armed / sending / sent / failed, with the power-off
     * time), plus what is armed now, the last delivery outcome whatever its id, each power fid's
     * registration state and how many reports wait on disk — for the app's dump.
     *
     * Request: [String id] -> Reply: [int status (0 = ok), OffReportStatus (see OffReportWire)]
     */
    val TX_OFFREPORT_STATUS: Int = IBinder.FIRST_CALL_TRANSACTION + 54  // 55

    /**
     * HUD navigation status (HUD wave 1, #198): BYDAutoInstrumentDevice.sendAutoNaviStatus(status)
     * called reflectively inside the daemon. From the app uid the SDK answers
     * `SecurityException: [setInt] permission deny!`; under the shell uid it goes through.
     *
     * Request: [int status (0..4; [HUD_NAVI_PROBE] = only say whether the method exists)]
     * Reply:   [int outcome (HUD_NAVI_CALLED / HUD_NAVI_ABSENT / HUD_NAVI_THREW), int sdkReturn]
     * An old daemon without this handler makes transact return false → the client returns null,
     * and the app, finding the daemon alive, logs it as outdated and writes the fid raw instead.
     */
    val TX_HUD_NAVI_STATUS: Int = IBinder.FIRST_CALL_TRANSACTION + 55  // 56

    /**
     * autoservice setBuffer (tx 14): the instrument's road-name field takes a byte buffer, not an
     * int. Ported from the archived CAN probe (test/hud-can-probe); the bytes go out as given.
     *
     * Request: [int dev, int fid, byte[] bytes] -> Reply: [int status, int 0] (raw autoservice status)
     * An old daemon without this handler makes transact return false → the client returns null.
     */
    val TX_WRITE_BUFFER: Int = IBinder.FIRST_CALL_TRANSACTION + 56  // 57

    /**
     * Way 3 of the HUD output: the BYDAutoInstrumentDevice call OpenBYD's CAN strategy makes after
     * its raw writes of the same fields, picked by [HUD_SDK_GUIDANCE] / [HUD_SDK_PATH_NAME] /
     * [HUD_SDK_REST_ROUTE] and called reflectively inside the daemon, like [TX_HUD_NAVI_STATUS].
     *
     * Request: [int method, then GUIDANCE: int icon, int distance | PATH_NAME: String name |
     *           REST_ROUTE: int hours, int minutes, long mileage]
     * Reply:   [int outcome (HUD_NAVI_CALLED / HUD_NAVI_ABSENT / HUD_NAVI_THREW), int sdkReturn]
     * An unknown method answers HUD_NAVI_ABSENT. An old daemon without this handler makes transact
     * return false → the client returns null, and way 3 keeps its raw writes alone.
     */
    val TX_HUD_SDK: Int = IBinder.FIRST_CALL_TRANSACTION + 57  // 58

    /**
     * Central screen backlight off / on (#275): the hidden PowerManager.turnBacklightOff(long) /
     * turnBacklightOn(long) the stock screen-off button calls, `TurnBacklight*` on DiLink 3.0 / 4.0,
     * looked up by name inside the daemon (DEVICE_POWER, which the shell uid holds). Only the
     * backlight changes: Android stays awake. The daemon then reads getPowerScreenStatus()
     * (0 = off, 1 = on) until it shows the wanted state.
     *
     * Request: [int on: 1=on, 0=off]
     * Reply:   [int outcome (SCREEN_BACKLIGHT_*), int status (last read, -1 = none),
     *           String detail (the method found and the reads, or the exception)]
     * An old daemon without this handler makes transact return false → the client returns null.
     */
    val TX_SET_SCREEN_BACKLIGHT: Int = IBinder.FIRST_CALL_TRANSACTION + 58  // 59

    /**
     * Diagnostic read of one native split root and one task in it, for the journal line the split
     * engine writes when a pane task is "already in root" (field 2026-10-13: Navi vanished from
     * the wide pane leaving the gray backdrop while its task still read as in the root). Read-only.
     * Root data comes from the getAllRootTaskInfos() entry of [rootTaskId]: topActivity (the
     * root's top running activity), `visible`, and the leaf children (childTaskIds/childTaskNames,
     * in the framework's order — bottom to top on API 31/32). The task data comes from the
     * getTasks() entry of [taskId]: isVisible and topActivity.
     *
     * Request: [int rootTaskId, int taskId]
     * Reply:   [int status (see SPLIT37_*), String rootTop ("" = unknown), int rootVisible (1/0/-1),
     *           int childCount (-1 = root not listed), childCount × (int taskId, String name),
     *           int taskVisible (1/0/-1), String taskTop ("" = unknown)]
     * An old daemon without this handler makes transact return false → the client returns null.
     */
    val TX_SPLIT37_ROOT_STATE: Int = IBinder.FIRST_CALL_TRANSACTION + 59  // 60

    /**
     * Voice session duck the stock assistant's way (#353): the hidden
     * IAudioService.setAutoVoiceActiveState(isActive, isDuckMedia, callingPackageName) that
     * com.byd.autovoice calls. The firmware then ducks media at track level and makes stream 17
     * the active one, so on cars with an external amplifier (which gets the active stream's
     * volume only) our reply plays at the "Голос" volume instead of the ducked media one. The
     * method is looked up by name (its transaction number differs between firmwares) and gets
     * the stock assistant's package, the only check the firmware makes.
     *
     * Request: [int active: 1=on, 0=off]
     * Reply:   [int outcome (AUTO_VOICE_*), String detail (amp type, the call or the exception)]
     * An old daemon without this handler makes transact return false → the client returns null.
     */
    val TX_SET_AUTO_VOICE: Int = IBinder.FIRST_CALL_TRANSACTION + 60  // 61

    /**
     * Manual ECU fault-code scan, start: the daemon runs the whole job on its own thread so the
     * shared client mutex is held for milliseconds only. No address or payload bytes come from
     * the app, only where to read the gear fid.
     *
     * The daemon holds the 38 addresses (DtcWire.ADDRESSES) and builds only `19 01 FF`,
     * `19 02 0D`/`19 02 09` (by the block's availability mask, `19 02 FF` once after a negative
     * answer) and `22 F1 94`. Before every request: the 180 s budget, `sys.diagmgrsrv.task_bk`
     * at its idle value and the gear read live (getInt) == P; a 2 s passive listen comes first.
     *
     * Request: [int gearDev, int gearFid]
     * Reply:   [int status: 0 = started, 1 = busy (poll it), -1 = refused]
     * An old daemon without this handler makes transact return false → the client returns -2.
     */
    val TX_DTC_SCAN_START: Int = IBinder.FIRST_CALL_TRANSACTION + 61  // 62

    /**
     * Fault-code scan, status (see [TX_DTC_SCAN_START]).
     *
     * Reply: [int state, int done, int total, String reason, int count,
     *         count × (int addr, String outcome, byte[] countUds, byte[] listUds, byte[] idUds),
     *         int mode (0 scan, 1 erase, 2/3 a tyre job, 4 a firmware check: empty lists), int eraseCount, eraseCount × (int addr, String confirm,
     *         int nrc (-1 none), String reason, int hasReread, [the five reread fields above])]
     * A daemon from before the erase ends after the results; the client reads that as a scan.
     * state: DtcWire.STATE_* (0 idle, 1 running, 2 done, 3 unavailable, 4 aborted); a failed
     * call answers a lone -1. A uds array is null when that request was not sent or not answered,
     * `7F sid nrc` for a negative answer, the raw frame for outcome multiframe.
     * An old daemon without this handler makes transact return false → the client returns null.
     */
    val TX_DTC_SCAN_STATUS: Int = IBinder.FIRST_CALL_TRANSACTION + 62  // 63

    /**
     * Erase of stored fault codes, start: `14 FF FF FF` to each of the given blocks in order, then
     * the codes of those blocks read again; runs on the scan's thread and state, so a scan and an
     * erase never overlap. The addresses must all be in DtcWire.ADDRESSES (else refused, nothing
     * sent). Before every request: the 120 s budget, the guard property at its idle value, the
     * gear == P and the speed (getFloat) exactly 0, unknown = refuse; any foreign frame stops it.
     * Progress and the per-block result come through [TX_DTC_SCAN_STATUS] (mode 1).
     *
     * Request: [int gearDev, int gearFid, int speedDev, int speedFid, int[] addrs]
     * Reply:   [int status: 0 = started, 1 = busy, -1 = refused]
     * An old daemon without this handler makes transact return false → the client returns -2.
     */
    val TX_DTC_ERASE_START: Int = IBinder.FIRST_CALL_TRANSACTION + 63  // 64

    /**
     * First half of the notification-listener rebind (#325): `cmd notification disallow_listener`
     * for [NOTIFICATION_LISTENER_COMPONENT] only, the component is fixed daemon-side and no
     * argument is read. The app gives it back with [TX_ENABLE_NOTIFICATION_LISTENER] 200 ms later.
     *
     * Request: (no args) -> Reply: [int status (0 = disallowed, -1 = failed)]
     * An old daemon without this handler makes transact return false → the client returns false
     * and the rebind stops there, nothing revoked.
     */
    val TX_DISALLOW_NOTIFICATION_LISTENER: Int = IBinder.FIRST_CALL_TRANSACTION + 64  // 65

    /**
     * The «Назад» action: one system Back key press (`input keyevent 4`). The key code is fixed
     * daemon-side and no argument is read.
     *
     * Request: (no args) -> Reply: [int status (0 = sent, -1 = failed), int 0]
     * An old daemon without this handler makes transact return false → the client returns false.
     */
    val TX_PRESS_BACK: Int = IBinder.FIRST_CALL_TRANSACTION + 65  // 66

    /**
     * The «Домой» action: one system Home key press (`input keyevent 3`). Android 12 silently
     * blocks a HOME intent started from the background; an injected key is not blocked. The key
     * code is fixed daemon-side and no argument is read.
     *
     * Request: (no args) -> Reply: [int status (0 = sent, -1 = failed), int 0]
     * An old daemon without this handler makes transact return false → the app falls back to the
     * HOME intent.
     */
    val TX_PRESS_HOME: Int = IBinder.FIRST_CALL_TRANSACTION + 66  // 67

    /**
     * Tyre-sensor IDs, read: `22 F1 94`, `19 02 FF` and `22 3305..3308` to 0x720 only, on the
     * scan's thread and state (one diagnostic job at a time). Gates as for a scan: the 30 s
     * budget, the guard property at its idle value, the gear read live == P, the 2 s passive
     * listen first. Result through [TX_DIAG_JOB_STATUS] (mode 2).
     *
     * Request: [int gearDev, int gearFid]
     * Reply:   [int status: 0 = started, 1 = busy, -1 = refused]
     * An old daemon without this handler makes transact return false → the client returns -2.
     */
    val TX_TPMS_READ_START: Int = IBinder.FIRST_CALL_TRANSACTION + 67  // 68

    /**
     * Tyre-sensor IDs, write (design B.3): the daemon reads 0x720 again itself, demands the
     * Leopard 3 answer shape, and writes only the DIDs whose current ID equals expectedOld
     * (already newId = skipped; anything else, or two wheels with one ID, = nothing sent). Then
     * `10 03`, one security attempt per daemon lifetime, each `2E` once, `10 01`, the re-read.
     * Gates as for the erase (P, speed exactly 0, guard), strict traffic, an allowlist checked
     * before every frame. No key bytes and no frames come from the app.
     *
     * Request: [int gearDev, int gearFid, int speedDev, int speedFid, int n (1..4),
     *           n × (int did (0x3305..0x3308), int expectedOld, int newId)]
     * Reply:   [int status: 0 = started, 1 = busy, -1 = refused (invalid plan, or the security wait
     *           after a failed key or an NRC 36/37 runs, see [TX_DIAG_JOB_STATUS]; the reason goes to the log)]
     * An old daemon without this handler makes transact return false → the client returns -2.
     */
    val TX_TPMS_WRITE_START: Int = IBinder.FIRST_CALL_TRANSACTION + 68  // 69

    /**
     * Block firmware check: per address of DtcWire.ADDRESSES `22 F1 94`, then `22 F1 95` only
     * when the block answered F194 (positive or negative); nothing else (allowlist before every frame). On the scan's thread and
     * state; gates as for a scan (the 180 s budget, the guard property at its idle value, the gear
     * read live == P, the 2 s passive listen first). Result through [TX_DIAG_JOB_STATUS] (mode 4).
     *
     * Request: [int gearDev, int gearFid]
     * Reply:   [int status: 0 = started, 1 = busy, -1 = refused]
     * An old daemon without this handler makes transact return false → the client returns -2.
     */
    val TX_FW_READ_START: Int = IBinder.FIRST_CALL_TRANSACTION + 69  // 70

    /**
     * Status of the last tyre job (see [TX_TPMS_READ_START], [TX_TPMS_WRITE_START]) and of the
     * last firmware check ([TX_FW_READ_START]).
     *
     * Reply: [int state, int mode (DtcWire.MODE_*), String reason, byte[] idUds (0x720 F194),
     *         byte[] dtcBefore, byte[] dtcAfter, int n (4),
     *         n × (int did, byte[] beforeUds, byte[] afterUds, String verdict ("" = none, else a
     *         TpmsVerdict name)), String stoppedAt,
     *         then the firmware part: int state (IDLE when the last job was not a firmware check),
     *         int done, int total, String reason, int count,
     *         count × (int addr, String outcome, byte[] f194Uds, byte[] f195Uds),
     *         long securityWaitMs (ms until a tyre write may start, 0 = now)]
     * After a scan or an erase the mode is theirs and every tyre array is null. A daemon from
     * before the firmware check ends after stoppedAt, one from before the security wait after the firmware part. A failed call answers a lone -1. An old
     * daemon without this handler makes transact return false → the client returns null.
     */
    val TX_DIAG_JOB_STATUS: Int = IBinder.FIRST_CALL_TRANSACTION + 70  // 71

    /**
     * Docks a running task into Android 10 split-screen-primary (windowing mode 3) through
     * IActivityTaskManager.setTaskWindowingMode(taskId, 3, true) (#385).
     *
     * Request: [int taskId]
     * Reply:   [int status (0 = ok, -1 = failed), int 0]
     * An old daemon without this handler makes transact return false -> the client returns false.
     */
    val TX_SET_TASK_SPLIT_PRIMARY: Int = IBinder.FIRST_CALL_TRANSACTION + 71  // 72

    /**
     * Sets or clears the album cover image in the cluster's music card via auto_container
     * sendInfo(type=2000, arg=0, hostPath) under shell uid (issue #425).
     *
     * Request:
     *   int op  (COVER_OP_CLEAR = 0, COVER_OP_SET = 1, COVER_OP_REASSERT = 2)
     *   byte[] png  (present ONLY when op == COVER_OP_SET; raw PNG bytes, max MAX_COVER_PNG_BYTES)
     *
     * Reply:
     *   int outcome  (COVER_OK = 0, COVER_UNSUPPORTED = 1, COVER_REFUSED = 2, COVER_FAILED = -1)
     *   int detail   (raw auto_container sendInfo int result when called, else 0)
     *
     * An old daemon without this handler makes transact return false -> client returns null.
     */
    val TX_SET_CLUSTER_COVER: Int = IBinder.FIRST_CALL_TRANSACTION + 72  // 73

    /**
     * Tyre-sensor access probe (#461, #465, #474, #481): `22 F1 94`, `10 03`, `27 01`, `27 02`,
     * `10 01` to 0x720, never a `2E`, on any block (no identity gate). Gates, the security count
     * and its wait as for [TX_TPMS_WRITE_START]. Result through [TX_DIAG_JOB_STATUS] (mode 5):
     * DONE with an empty reason = the key was taken.
     *
     * Request: [int gearDev, int gearFid, int speedDev, int speedFid]
     * Reply:   [int status: 0 = started, 1 = busy, -1 = refused (the security wait runs)]
     * An old daemon without this handler makes transact return false → the client returns -2.
     */
    val TX_TPMS_PROBE_START: Int = IBinder.FIRST_CALL_TRANSACTION + 73  // 74

    /**
     * Arms or disarms the power-off wiper raise in the daemon (see helper/offreport/OffWiper):
     * when armed, the daemon raises the front wipers to the service position 300 ms after the
     * power-off, gated on the support flag, gear == P and speed == 0. The daemon writes only that
     * one hardcoded fid/value; the request carries only the resolved gear and speed read addresses.
     *
     * Request: [int armed (1/0), int gearDev, int gearFid, int speedDev, int speedFid]
     * Reply:   [int status (0 = ok, -1 = failed)]
     * An old daemon without this handler makes transact return false → the client returns false.
     */
    val TX_OFF_WIPER_ARM: Int = IBinder.FIRST_CALL_TRANSACTION + 74  // 75

    /**
     * Read-only diagnostic extras for the dump header and sections (Wave 1B):
     * running PIDs of our app (`pidof com.bydmate.app`), filtered `/proc/bus/input/devices`
     * lines, and — ONLY when `includeA11y == 1` (a11y desync detected) — filtered
     * `dumpsys accessibility` and `dumpsys activity services com.bydmate.app` lines.
     * Strictly read-only and bounded; never kills or modifies anything.
     *
     * Request: [int includeA11y (0|1)]
     * Reply:   [int status (0=ok, -1=err), String runningPidsRaw, String inputDevicesRaw,
     *           String a11yLinesRaw]
     * An old daemon without this handler makes transact return false → client returns null.
     */
    val TX_DUMP_DIAG_EXTRAS: Int = IBinder.FIRST_CALL_TRANSACTION + 75  // 76

    /**
     * Strictly read-only head-unit metrics snapshot via direct bounded file reads (zero subprocess
     * forks): first line of `/proc/stat`, memory header lines of `/proc/meminfo`, and `type=temp`
     * pairs from `/sys/class/thermal/thermal_zone*` (capped at 64 zones).
     *
     * Request: (no args)
     * Reply:   [int status (0=ok, -1=err), String procStatLine, String procMeminfoRaw,
     *           String thermalZonesRaw]
     * An old daemon without this handler makes transact return false → client returns null.
     */
    val TX_READ_HU_METRICS: Int = IBinder.FIRST_CALL_TRANSACTION + 76  // 77

    /**
     * Strictly read-only top processes snapshot (`toybox top -b -n 1 -m 10`, fallback
     * `top -b -n 1`, bounded to 1500 ms and 8192 chars). Never kills, stops, or signals any process.
     *
     * Request: (no args)
     * Reply:   [int status (0=ok, -1=err), String topRaw]
     * An old daemon without this handler makes transact return false → client returns null.
     */
    val TX_READ_TOP_PROCS: Int = IBinder.FIRST_CALL_TRANSACTION + 77  // 78

    /**
     * Starts or stops the read-only per-cell battery stream in the daemon (helper/cells): one
     * listener on the GB device (dev 1039) for fid 0x9900001F, never a write. The daemon drops
     * the listener by itself after 30 s without a listen or snapshot call from the app.
     *
     * Request: [int enable (1/0)]
     * Reply:   [int status (0 = ok, 1 = unsupported on this firmware, -1 = failed), String detail]
     * An old daemon without this handler makes transact return false → the client returns null.
     */
    val TX_CELL_STREAM_LISTEN: Int = IBinder.FIRST_CALL_TRANSACTION + 78  // 79

    /**
     * The cells assembled so far by [TX_CELL_STREAM_LISTEN]'s listener; also counts as the app's
     * heartbeat for the daemon's watchdog. Declared counts of 0 or 255 make the daemon infer the
     * sizes from the frames.
     *
     * Request: [int declaredCellCount, int declaredTempCount]
     * Reply:   [int status (0 = ok, -1 = failed), int framesReceived, long updatedAtElapsedMs,
     *           int[] cellsMv, int[] tempsC]
     * An old daemon without this handler makes transact return false → the client returns null.
     */
    val TX_CELL_STREAM_SNAPSHOT: Int = IBinder.FIRST_CALL_TRANSACTION + 79  // 80

    /**
     * DiLink 3.0 "1-for-2" fission firmware (Qt cluster in its own container, AutoContainerNative
     * registered, ro.build.system.fission_single_os != 1): the cluster projection display does not
     * exist until the head unit asks the Qt side for it. The daemon sends the auto_container
     * sequence sendInfo(1000, 16) (projection on), waits [CLUSTER_ACTIVATION_GAP_MS], then
     * sendInfo(1000, 35), after which the container service creates the
     * `fission_bg_xdjaVirtualSurface` VirtualDisplay (~300 ms later). Same sequence byd-dashcast
     * (MIT) documents from on-car logcat.
     *
     * The daemon checks the firmware itself and sends NOTHING outside that population (Android 10
     * only, AutoContainerNative registered, not single-OS): the Song-family black-rectangle bug
     * (#85/#62) came from powering the compositor up on a car without a projection backend.
     * Undo is the existing TX_SET_CLUSTER_MODE(0) power-down (18 -> pause -> 0).
     *
     * Request: (no args)
     * Reply:   [int status (0 = handled), int outcome (CLUSTER_ACTIVATION_*)]
     * An old daemon without this handler makes transact return false → client reports UNSUPPORTED.
     */
    val TX_ACTIVATE_CLUSTER_DISPLAY: Int = IBinder.FIRST_CALL_TRANSACTION + 80  // 81

    /** TX_ACTIVATE_CLUSTER_DISPLAY outcomes. 0 is deliberately unused: it is what a relaxed test
     *  double answers, and it must never read as "commands were sent". */
    const val CLUSTER_ACTIVATION_SENT = 1
    const val CLUSTER_ACTIVATION_UNSUPPORTED = 2
    const val CLUSTER_ACTIVATION_FAILED = 3

    /** Pause between sendInfo(16) and sendInfo(35): byd-dashcast's field-proven default. */
    const val CLUSTER_ACTIVATION_GAP_MS = 3_000L

    const val COVER_OP_CLEAR = 0
    const val COVER_OP_SET = 1
    const val COVER_OP_REASSERT = 2

    const val COVER_OK = 0
    const val COVER_UNSUPPORTED = 1
    const val COVER_REFUSED = 2
    const val COVER_FAILED = -1

    const val MAX_COVER_PNG_BYTES = 256 * 1024

    /** TX_SET_AUTO_VOICE outcomes: called; no such method on this firmware; the audio service or
     *  the call threw. */
    const val AUTO_VOICE_APPLIED = 0
    const val AUTO_VOICE_UNSUPPORTED = 2
    const val AUTO_VOICE_FAILED = -1

    /** TX_SET_SCREEN_BACKLIGHT outcomes: called and the status shows the wanted state; called but
     *  the status did not follow (or could not be read); no such method on this firmware; the
     *  PowerManager or the call threw. */
    const val SCREEN_BACKLIGHT_CONFIRMED = 0
    const val SCREEN_BACKLIGHT_NOT_FOLLOWED = 1
    const val SCREEN_BACKLIGHT_ABSENT = 2
    const val SCREEN_BACKLIGHT_THREW = -1

    /** TX_HUD_SDK methods: sendSimpleGuidanceInfo, sendNextPathName, sendRestRouteInfo. */
    const val HUD_SDK_GUIDANCE = 1
    const val HUD_SDK_PATH_NAME = 2
    const val HUD_SDK_REST_ROUTE = 3

    /** TX_HUD_NAVI_STATUS: the status that asks only whether the SDK method exists. */
    const val HUD_NAVI_PROBE = -1
    /** TX_HUD_NAVI_STATUS outcomes: the method exists (and was called unless probed), is absent
     *  on this firmware, or the device / the call threw (the daemon logs the exception class). */
    const val HUD_NAVI_CALLED = 0
    const val HUD_NAVI_ABSENT = 1
    const val HUD_NAVI_THREW = -1

    /** Status codes of the TX_SPLIT37_* verbs. Distinct from the (status, value) autoservice
     *  convention: 2 says the firmware has no native split surface at all (methods absent on the
     *  IActivityTaskManager proxy), which is a verdict, unlike 1 = the call threw. The split is
     *  visible in the daemon's log only: HelperClient collapses every non-OK status (and every
     *  transport failure) into null/false, so callers cannot tell 1 from 2. */
    const val SPLIT37_OK = 0
    const val SPLIT37_FAILED = 1
    const val SPLIT37_UNSUPPORTED = 2

    /** Area ids of the native split, in the order TX_SPLIT37_AREA_INFO reports them:
     *  narrow pane, wide pane, fullscreen root. */
    const val SPLIT37_AREA_NARROW = 1
    const val SPLIT37_AREA_WIDE = 2
    const val SPLIT37_AREA_FULL = 4

    /** Hard cap on items per TX_READ_BATCH call (FidMap is 58 today; 128 leaves headroom). */
    const val MAX_BATCH_ITEMS: Int = 128

    /**
     * Maximum chunk size for TX_DUMP_FIDS chunked transport (UTF-8 bytes per reply).
     * 64 KiB is well under the ~1 MB binder transaction limit shared across the process,
     * leaving ample headroom for status/totalLength overhead and concurrent transactions.
     */
    const val DUMP_CHUNK_MAX: Int = 64 * 1024

    /** WindowConfiguration activityType values carried as the trailing int of
     *  TX_LAUNCH_FREEFORM / TX_RAISE_FREEFORM_TASK / TX_SET_TASK_WINDOWING_MODE.
     *  STANDARD panes own their root task (split touch fix, 392); RECENTS is kept for
     *  cluster projection (suppresses the freeform caption on the cluster display).
     *  Mixed-version: an old daemon simply never reads the trailing int (legacy RECENTS
     *  behavior); an old app not writing it makes the new daemon read it as absent and
     *  default to RECENTS. HelperBootstrap's version gate makes both windows transient. */
    const val PANE_TYPE_STANDARD = 1
    const val PANE_TYPE_RECENTS = 3

    /** Our own package — target of the narrow grantOverlayPermission appops call. */
    const val APP_PACKAGE = "com.bydmate.app"

    /**
     * Flattened ComponentName of our steering-wheel accessibility service — appended
     * (never clobbering existing entries) to Settings.Secure enabled_accessibility_services
     * by the narrow enableAccessibilityService daemon op, since DiLink has no a11y settings UI.
     */
    const val ACCESSIBILITY_SERVICE_COMPONENT =
        "com.bydmate.app/com.bydmate.app.cluster.SteeringWheelKeyService"

    /**
     * Flattened ComponentName of our notification-listener stub — granted by the narrow
     * enableNotificationListener daemon op. Primary: `cmd notification allow_listener` updates
     * NMS's canonical approved list. Fallback: appended (never clobbering existing entries) to
     * Settings.Secure enabled_notification_listeners on firmwares without cmd notification.
     * Grants MediaSessionManager.getActiveSessions() access to our process for Yandex Music.
     */
    const val NOTIFICATION_LISTENER_COMPONENT =
        "com.bydmate.app/com.bydmate.app.media.MediaSessionListenerService"
}
