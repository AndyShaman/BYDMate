@file:JvmName("HelperDaemon")
package com.bydmate.app.helper

import android.content.Context
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import com.bydmate.app.helper.offreport.OffReport
import com.bydmate.app.helper.offreport.OffWiper
import com.bydmate.app.helper.push.FidPushRegistry
import com.bydmate.app.helper.push.FidRecorder
import com.bydmate.app.helper.push.PermissiveContext
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.UndeclaredThrowableException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.ConcurrentHashMap
import kotlin.system.exitProcess

// Lock path on the device filesystem (writable by shell uid).
private const val LOCK_PATH = "/data/local/tmp/bydmate_helper.lock"

// SELinux domain of the running process; the daemon must land in the shell domain to be
// allowed to addService. Unreadable on some firmwares — never fatal.
private const val SELINUX_ATTR_PATH = "/proc/self/attr/current"

// Stack frames printed alongside a bootstrap failure — enough to name the rejecting
// framework call without burying the log.
private const val FAILURE_STACK_FRAMES = 4

// Guard against a pathological cause cycle while unwrapping reflection wrappers.
private const val MAX_CAUSE_HOPS = 4

/** Single named gateway: pins all am/monkey prod callers to the merged-stream runner.
 *  Extracting a val (not an inline lambda at each site) means the wiring is detectable
 *  by tests — reverting any site back to shExec would break [ShExecMergedTest.amShell]. */
internal val amShell: (String, List<String>) -> String =
    { script, args -> shExecMergedResult(script, args).stdout.ifEmpty { "OK" } }

/**
 * SELinux context of this process, or a marker when the attr file cannot be read.
 * [path] is a parameter so the JVM unit test can point it at a temp file.
 */
internal fun readSelinuxContext(path: String = SELINUX_ATTR_PATH): String =
    // The kernel NUL-terminates the attr value; drop it or the log line carries a stray byte.
    runCatching { File(path).readText().filter { it.code != 0 }.trim() }
        .getOrNull()?.takeIf { it.isNotEmpty() } ?: "(unavailable)"

/**
 * Renders a bootstrap failure together with its REAL cause.
 *
 * ServiceManager.addService is invoked reflectively, so the caught exception is an
 * InvocationTargetException whose own message is always null — printing just that message
 * is what left issue #64 ("ERR: addService null") undiagnosable. Unwraps the reflection
 * wrappers, then prints the unwrapped class + message plus the top stack frames.
 */
internal fun describeBootstrapFailure(t: Throwable, frames: Int = FAILURE_STACK_FRAMES): String {
    val root = unwrapReflectionCause(t)
    return buildString {
        append(root.javaClass.name)
        append(": ")
        append(root.message ?: "(no message)")
        if (root !== t) append(" [wrapped in ${t.javaClass.simpleName}]")
        root.stackTrace.take(frames).forEach { append("\n  at $it") }
    }
}

/** Peels InvocationTargetException / UndeclaredThrowableException down to the real throwable. */
internal fun unwrapReflectionCause(t: Throwable): Throwable {
    var current = t
    var hops = 0
    while (hops < MAX_CAUSE_HOPS &&
        (current is InvocationTargetException || current is UndeclaredThrowableException)
    ) {
        current = current.cause ?: break
        hops++
    }
    return current
}

/**
 * Acquires an exclusive file lock on [path]. Returns a (FileChannel, FileLock) pair on
 * success, or null if the lock is already held (either by another process or by the same JVM).
 *
 * Callers must keep the returned pair live until the lock should be released — do NOT close
 * the channel while the lock must be held.
 *
 * Internal so the JVM unit test can reach it from the same package.
 */
internal fun acquireSingleOwnerLock(path: String): Pair<FileChannel, FileLock>? {
    return try {
        val channel = RandomAccessFile(path, "rw").channel
        val lock = channel.tryLock()   // null when another PROCESS holds the region lock
        if (lock == null) {
            runCatching { channel.close() }
            null
        } else {
            channel to lock
        }
    } catch (e: OverlappingFileLockException) {
        // Same JVM already holds the lock on this file.
        null
    } catch (e: Exception) {
        null
    }
}

/**
 * Shell-uid binder daemon entry point. Spawned by the app via:
 *   CLASSPATH=<apk> app_process /system/bin \
 *     --nice-name=bydmate_helper com.bydmate.app.helper.HelperDaemon <appUid> [<spawnToken>]
 *
 * Lifecycle:
 *   1. Parse expectedUid from args[0] and the optional spawn token from args[1].
 *   2. Acquire single-owner file lock — exits with ALREADY_RUNNING if held.
 *   3. Resolve autoservice IBinder reflectively.
 *   4. Register a Binder stub under SERVICE_NAME via ServiceManager.addService; on firmwares
 *      that refuse the registration to the shell domain (#64), fall back to handing the same
 *      Binder to the app in a broadcast.
 *   5. Print READY via=<transport> and keepalive with Looper.loop().
 *
 * Hidden-API note: this daemon runs under app_process (tool context), NOT a normal
 * app process. The hidden-API enforcement layer is only active for app processes, so
 * plain reflection is fine here — do NOT use HiddenApiBypass in this file.
 */
fun main(args: Array<String>) {
    val expectedUid = args.getOrNull(0)?.toIntOrNull() ?: run {
        System.err.println("ERR: usage: HelperDaemon <appUid>")
        // exitProcess (not return): app_process keeps the binder threadpool's
        // non-daemon threads alive, so a bare `return` from main() would hang the JVM.
        exitProcess(2)
    }
    val daemonUserId = ShellUser.userIdOf(expectedUid)
    // Spawn token of THIS spawn — echoed back to the app in the broadcast fallback so it can
    // tell our Binder from anything else that reaches the exported receiver. Absent when an
    // older app version did the spawn (then only the addService path is available).
    val spawnToken = spawnTokenFrom(args)

    // Step 1: single-owner lock — prevents duplicate daemons.
    val lockPair = acquireSingleOwnerLock(LOCK_PATH)
    if (lockPair == null) {
        println("ALREADY_RUNNING")
        // Clean exit: another owner already holds the service. Must exitProcess
        // rather than return so this spawn does not linger as a zombie process.
        exitProcess(0)
    }
    // lockChannel and lockHandle stay referenced past Looper.loop() because the
    // stack frame is never unwound (loop() blocks forever). The lock stays live.
    @Suppress("UNUSED_VARIABLE") val lockChannel = lockPair.first
    @Suppress("UNUSED_VARIABLE") val lockHandle = lockPair.second

    // Identity of the spawned process. addService is only permitted from the shell domain,
    // so a wrong uid or SELinux context explains a registration refusal on its own (#64).
    // The token itself never reaches the log — it authenticates the broadcast fallback, and the
    // daemon log is world-readable on the device. Only its presence is diagnostic.
    println(
        "BOOT uid=${android.os.Process.myUid()} pid=${android.os.Process.myPid()} " +
            "selinux=${readSelinuxContext()} token=${if (spawnToken != null) "set" else "absent"}",
    )
    System.out.flush()

    // Prepare the main looper BEFORE ActivityThread.systemMain (OpenBYD EntryPoint order),
    // then acquire a system Context for the projection DisplayManager calls.
    @Suppress("DEPRECATION")
    Looper.prepareMainLooper()
    val systemContext: Context? = acquireSystemContext()
    FidPushRegistry.context = systemContext?.let { PermissiveContext(it) }
    // The diagnostic recorder builds its own device instances and needs the same Context.
    FidRecorder.context = FidPushRegistry.context
    android.util.Log.i("FidPush", "system context for device classes: ${if (systemContext != null) "ok" else "MISSING"}")

    // Step 2: resolve autoservice Binder.
    val smCls = Class.forName("android.os.ServiceManager")
    val svc: IBinder = smCls.getMethod("getService", String::class.java)
        .invoke(null, "autoservice") as? IBinder
        ?: run {
            System.err.println("ERR: autoservice not found")
            // exitProcess so the OS releases the file lock we already hold above;
            // a bare return would leave a hung daemon holding the lock forever.
            exitProcess(3)
        }
    val autoIface: String = svc.interfaceDescriptor ?: ""
    wireOffCallbacks(svc, autoIface)

    // Keeps created VirtualDisplays alive (their backing Surface comes from the app overlay).
    // Keyed by displayId so TX_RELEASE_VIRTUAL_DISPLAY can release the right one.
    val virtualDisplays = ConcurrentHashMap<Int, VirtualDisplay>()

    // Step 3: build our stub Binder and register it.
    val env = DaemonEnv(expectedUid, daemonUserId, systemContext, svc, autoIface, virtualDisplays)
    val helperBinder = buildHelperBinder(env)
    helperBinder.attachInterface(null, HelperBinderProtocol.DESCRIPTOR)
    val transport = registerDaemonBinder(smCls, helperBinder, systemContext, spawnToken, daemonUserId)

    System.out.println("READY via=$transport pid=${android.os.Process.myPid()}")
    System.out.flush()

    // Keepalive: Looper.loop() blocks this thread indefinitely so main() never returns
    // and the process stays alive. Incoming binder transactions are dispatched by the
    // binder threadpool that app_process starts via ProcessState::startThreadPool() in
    // AppRuntime::onStarted — Looper.loop() plays NO role in transaction dispatch here;
    // it is purely a blocking keepalive for the main thread.
    Looper.loop()
}

private fun wireOffCallbacks(svc: IBinder, autoIface: String) {
    // The power-off report seeds its listener with a direct getInt of the power fids.
    OffReport.reader = { dev, fid ->
        autoserviceTransact(svc, autoIface, 5, dev, fid, 0, writeValue = false)
            .takeIf { (status, _) -> status == 0 }?.second
    }
    OffWiper.reader = { tx, dev, fid ->
        autoserviceTransactOrNull(svc, autoIface, tx, dev, fid, 0, writeValue = false)
            .takeIf { it.first == 0 }?.second
    }
    OffWiper.writer = { dev, fid, v ->
        autoserviceTransact(svc, autoIface, 6, dev, fid, v, writeValue = true).first
    }
}

private class DaemonEnv(
    val expectedUid: Int,
    val daemonUserId: Int,
    val systemContext: Context?,
    val svc: IBinder,
    val autoIface: String,
    val virtualDisplays: ConcurrentHashMap<Int, VirtualDisplay>,
)

private fun buildHelperBinder(env: DaemonEnv): Binder = object : Binder() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // Uid gate first — only our app may call.
        if (Binder.getCallingUid() != env.expectedUid) return false

        // IBinder.getInterfaceDescriptor() on the app side is a plain INTERFACE_TRANSACTION
        // with NO interface token in the parcel, so it must be answered by the base class
        // BEFORE enforceInterface — otherwise the broadcast-delivered binder (#64/#148) is
        // rejected as descriptor_mismatch (field log 2026-08-25, storm-1986). Name lookups via
        // ServiceManager never asked for the descriptor, which is why DiLink 5 never noticed.
        if (code == IBinder.INTERFACE_TRANSACTION) return super.onTransact(code, data, reply, flags)

        data.enforceInterface(HelperBinderProtocol.DESCRIPTOR)

        return dispatchDaemonTransact(code, data, reply, env)
            || super.onTransact(code, data, reply, flags)
    }
}

/**
 * Routes a single verified Binder transaction to its domain handler.
 * Each domain owns its own [HelperBinderProtocol] verb table and returns false for unknown codes.
 */
private fun dispatchDaemonTransact(code: Int, data: Parcel, reply: Parcel?, env: DaemonEnv): Boolean =
    BroadcastRegistration.handleLifecycleTransact(code, data, reply) ||
        handleVehicleTransact(code, data, reply, env.svc, env.autoIface) ||
        handleTaskWindowTransact(code, data, reply, env.daemonUserId) ||
        handleClusterDisplayTransact(code, data, reply, env.systemContext, env.virtualDisplays) ||
        handleSystemControlTransact(code, data, reply, env.systemContext, env.daemonUserId) ||
        handleSplit37Transact(code, data, reply) ||
        handleDiagnosticsTransact(code, data, reply) ||
        dispatchLegacyDomainTransact(code, data, reply, env)

private fun dispatchLegacyDomainTransact(code: Int, data: Parcel, reply: Parcel?, env: DaemonEnv): Boolean =
    when (code) {
        HelperBinderProtocol.TX_REC_START,
        HelperBinderProtocol.TX_REC_STOP,
        HelperBinderProtocol.TX_REC_STATUS -> handleRecorderTransact(code, data, reply)

        HelperBinderProtocol.TX_OFFREPORT_ARM,
        HelperBinderProtocol.TX_OFFREPORT_DISARM,
        HelperBinderProtocol.TX_OFFREPORT_STATUS -> handleOffReportTransact(code, data, reply)

        HelperBinderProtocol.TX_OFF_WIPER_ARM -> handleOffWiperTransact(data, reply)

        HelperBinderProtocol.TX_HUD_NAVI_STATUS,
        HelperBinderProtocol.TX_HUD_SDK,
        HelperBinderProtocol.TX_WRITE_BUFFER -> handleHudTransact(code, data, reply, env.svc, env.autoIface)

        HelperBinderProtocol.TX_DTC_SCAN_START,
        HelperBinderProtocol.TX_DTC_SCAN_STATUS,
        HelperBinderProtocol.TX_DTC_ERASE_START,
        HelperBinderProtocol.TX_TPMS_READ_START,
        HelperBinderProtocol.TX_TPMS_WRITE_START,
        HelperBinderProtocol.TX_TPMS_PROBE_START,
        HelperBinderProtocol.TX_FW_READ_START,
        HelperBinderProtocol.TX_DIAG_JOB_STATUS -> handleDtcScanTransact(code, data, reply, env.svc, env.autoIface)

        else -> false
    }

/**
 * Acquires a system Context via ActivityThread, exactly as OpenBYD's EntryPoint does.
 * Returns null on failure — read paths that need it degrade to an error status rather
 * than crashing the daemon (autoservice read/write do NOT need a Context and keep working).
 *
 * Reflection (no HiddenApiBypass): the daemon runs under app_process, where hidden-API
 * enforcement is inactive.
 */
private fun acquireSystemContext(): Context? = try {
    val atCls = Class.forName("android.app.ActivityThread")
    val activityThread = atCls.getMethod("systemMain").invoke(null)
    atCls.getMethod("getSystemContext").invoke(activityThread) as? Context
} catch (e: Throwable) {
    System.err.println("WARN: systemContext unavailable: ${e.message}")
    null
}
