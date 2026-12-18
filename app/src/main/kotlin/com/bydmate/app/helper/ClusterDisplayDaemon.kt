package com.bydmate.app.helper

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Parcel
import android.view.Surface
import com.bydmate.app.util.readSystemProperty
import java.util.concurrent.ConcurrentHashMap

/**
 * Cluster, display, virtual-display, and density Binder verbs for [HelperDaemon].
 */
internal fun handleClusterDisplayTransact(
    code: Int,
    data: Parcel,
    reply: Parcel?,
    systemContext: Context?,
    virtualDisplays: ConcurrentHashMap<Int, VirtualDisplay>,
): Boolean = when (code) {
    HelperBinderProtocol.TX_SET_CLUSTER_COVER -> handleClusterCoverTransact(data, reply)
    HelperBinderProtocol.TX_CREATE_VIRTUAL_DISPLAY ->
        ClusterDisplayHandlers.createVirtualDisplayTransact(data, reply, systemContext, virtualDisplays)
    HelperBinderProtocol.TX_RELEASE_VIRTUAL_DISPLAY ->
        ClusterDisplayHandlers.releaseVirtualDisplayTransact(data, reply, virtualDisplays)
    HelperBinderProtocol.TX_CLUSTER_DISPLAY_DIAG -> ClusterDisplayHandlers.clusterDisplayDiagTransact(reply)
    HelperBinderProtocol.TX_LIST_DISPLAYS -> ClusterDisplayHandlers.listDisplaysTransact(reply)
    HelperBinderProtocol.TX_CLUSTER_WM_DIAG -> ClusterDisplayHandlers.clusterWmDiagTransact(data, reply)
    HelperBinderProtocol.TX_SET_CLUSTER_MODE -> ClusterDisplayHandlers.setClusterModeTransact(data, reply)
    HelperBinderProtocol.TX_ACTIVATE_CLUSTER_DISPLAY -> ClusterDisplayHandlers.activateClusterDisplayTransact(reply)
    HelperBinderProtocol.TX_SET_DISPLAY_DENSITY -> ClusterDisplayHandlers.setDisplayDensityTransact(data, reply)
    else -> false
}

/**
 * Parses `dumpsys display` output from [shExecBoundedResult]. Returns null when the command failed
 * or timed out, or when the parsed inventory does not even contain the built-in display (id 0),
 * indicating a truncated or unparseable dump that must not be treated as "no cluster display".
 */
internal fun parseDisplayListResult(result: CmdResult): List<DisplayDevice>? {
    if (result.code != 0) return null
    val devices = ClusterDisplayDiag.parseDisplayDevices(result.stdout)
    return devices.takeIf { list -> list.any { it.id == 0 } }
}

/** One `service call` to auto_container: a hung one is killed and counts as a failed call, so the
 *  binder thread (and the client's activation budget) has a known worst case. */
private const val AUTO_CONTAINER_CALL_TIMEOUT_MS = 2_000L

/** The single gateway for auto_container: hard whitelist {16, 18, 0, 35}, device id fixed
 *  at 1000. 35 is sent only by the gated DiLink 3.0 activation.
 *  Anything else is a programming error, not a runtime input. */
private fun autoContainerCall(cmd: Int): Boolean =
    autoContainerCall(cmd) { script, arg ->
        shExecBoundedResult(script, timeoutMs = AUTO_CONTAINER_CALL_TIMEOUT_MS, args = arrayOf(arg)).code
    }

/** Testable core: [exec] runs a shell script with one positional arg and returns its exit code. */
internal fun autoContainerCall(cmd: Int, exec: (String, String) -> Int): Boolean {
    require(cmd == 16 || cmd == 18 || cmd == 0 || cmd == ClusterActivation.CMD_CREATE_DISPLAY) {
        "auto_container cmd $cmd not whitelisted"
    }
    // Leopard 3 / DiLink 5 answers on snake_case; DiLink 3 registers CamelCase (PR #77).
    return AUTO_CONTAINER_SERVICES.any { svc ->
        exec("service call $svc 2 i32 1000 i32 \"$1\" s16 \"\"", cmd.toString()) == 0
    }
}

/**
 * Outcome of the `wm density` op: [ok] is the exit status of the set/reset command, [readback] is
 * what `wm density -d <id>` printed right after it (Android 10: `Physical density: N` plus
 * `Override density: M` when an override is in force), flattened onto one line. Empty when the
 * command was rejected before running or the readback printed nothing.
 */
internal data class DensityCommandResult(val ok: Boolean, val readback: String)

/**
 * Testable core of the `wm density` op. [displayId] must be a NON-default display — the main
 * screen must never be rescaled by this daemon. [density] 0 = reset, otherwise sane wm bounds.
 * [exec] runs a shell script with positional args and returns its exit code plus merged output.
 *
 * The set is always followed by a readback: on DiLink 4.0 the set returns rc=0 while the cluster
 * picture does not change, and only `wm density -d <id>` says whether WindowManager took the
 * override at all.
 */
internal fun setDisplayDensityCore(
    displayId: Int,
    density: Int,
    exec: (String, List<String>) -> CmdResult,
): DensityCommandResult {
    if (displayId !in 1..63) return DensityCommandResult(false, "")
    if (density != 0 && density !in 80..640) return DensityCommandResult(false, "")
    val set = if (density == 0) {
        exec("wm density reset -d \"\$1\"", listOf(displayId.toString()))
    } else {
        exec("wm density \"\$1\" -d \"\$2\"", listOf(density.toString(), displayId.toString()))
    }
    val label = if (density == 0) "reset" else density.toString()
    android.util.Log.i(
        "bydmate_helper",
        "wm density set display=$displayId density=$label " +
            "rc=${set.code} out=\"${flattenOutput(set.stdout, 120, " / ")}\"",
    )
    val readback = flattenOutput(
        exec("wm density -d \"\$1\"", listOf(displayId.toString())).stdout,
        160,
        "; ",
    )
    android.util.Log.i("bydmate_helper", "wm density readback display=$displayId: $readback")
    return DensityCommandResult(set.code == 0, readback)
}

/** Command output onto one log line: newlines become [separator], the result is capped at [max]. */
private fun flattenOutput(raw: String, max: Int, separator: String): String =
    raw.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(separator).take(max)

private data class VirtualDisplaySpec(
    val name: String,
    val width: Int,
    val height: Int,
    val density: Int,
    val surface: Surface,
    val flags: Int,
)

/**
 * Creates a VirtualDisplay backed by [spec]. Uses a com.android.shell package Context so the
 * shell uid's privilege applies to the requested flags (incl. TRUSTED / SYSTEM_DECORATIONS).
 * Returns the new displayId (>0) on success, or -1 (releasing any invalid display). Mirrors
 * CarControlImpl.createVirtualDisplay.
 */
private fun createVirtualDisplay(
    ctx: Context,
    store: ConcurrentHashMap<Int, VirtualDisplay>,
    spec: VirtualDisplaySpec,
): Int {
    val shellCtx = ctx.createPackageContext("com.android.shell", 0)
    val dm = shellCtx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    val vd = dm.createVirtualDisplay(
        spec.name, spec.width, spec.height, spec.density, spec.surface, spec.flags,
    ) ?: return -1
    val id = vd.display?.displayId ?: -1
    if (id <= 0) {
        vd.release()
        return -1
    }
    store[id] = vd
    return id
}

/**
 * TX_ACTIVATE_CLUSTER_DISPLAY: creates the DiLink 3.0 cluster display (see [ClusterActivation]).
 * Sends nothing and answers UNSUPPORTED unless the firmware has the Qt projection backend.
 */
private fun activateClusterDisplay(): Int {
    val tag = "bydmate_helper"
    val singleOs = readSystemProperty("ro.build.system.fission_single_os")
    val nativeCheck = runCatching { shExecBounded("service check AutoContainerNative", 2_000L) }
        .getOrDefault("")
    val sdk = android.os.Build.VERSION.SDK_INT
    if (!ClusterActivation.supported(sdk, singleOs, nativeCheck)) {
        android.util.Log.i(
            tag,
            "cluster activation unsupported: sdk=$sdk single_os=$singleOs " +
                "native=\"${nativeCheck.lines().firstOrNull().orEmpty().take(80)}\"",
        )
        return HelperBinderProtocol.CLUSTER_ACTIVATION_UNSUPPORTED
    }
    val outcome = ClusterActivation.activate(
        send = { cmd ->
            val ok = autoContainerCall(cmd)
            android.util.Log.i(tag, "cluster activation sendInfo(1000, $cmd) ok=$ok")
            ok
        },
        sleep = { ms -> Thread.sleep(ms) },
    )
    android.util.Log.i(tag, "cluster activation outcome=$outcome")
    return outcome
}

private object ClusterDisplayHandlers {
    /** Snapshot rate limit (see TX_CLUSTER_DISPLAY_DIAG): one at a time, at most one per minute. */
    private val clusterDiagLock = Any()
    private var clusterDiagThread: Thread? = null
    private var clusterDiagLastMs = Long.MIN_VALUE / 2
    private var clusterDiagCache: List<String>? = null
    private var clusterDiagReplayWhenDone = false
    private const val CLUSTER_DIAG_MIN_INTERVAL_MS = 60_000L

    fun createVirtualDisplayTransact(
        data: Parcel,
        reply: Parcel?,
        systemContext: Context?,
        virtualDisplays: ConcurrentHashMap<Int, VirtualDisplay>,
    ): Boolean {
        var logFlags = 0
        var logWidth = 0
        var logHeight = 0
        return runCatching {
            val spec = VirtualDisplaySpec(
                name = data.readString() ?: "BYDMate_VD",
                width = data.readInt().also { logWidth = it },
                height = data.readInt().also { logHeight = it },
                density = data.readInt(),
                flags = data.readInt().also { logFlags = it },
                surface = Surface.CREATOR.createFromParcel(data),
            )
            val id = if (systemContext == null || !spec.surface.isValid) {
                -1
            } else {
                createVirtualDisplay(systemContext, virtualDisplays, spec)
            }
            if (id > 0) {
                reply?.writeInt(0)
                reply?.writeInt(id)
            } else {
                spec.surface.release()
                reply?.writeInt(-1)
                reply?.writeInt(0)
            }
            true
        }.getOrElse { t ->
            // The app asks for a PUBLIC display first and falls back to private flags on
            // refusal: that SecurityException is expected, one line instead of a stack.
            if (t is SecurityException) {
                android.util.Log.w(
                    "bydmate_helper",
                    "TX_CREATE_VIRTUAL_DISPLAY: SecurityException " +
                        "flags=$logFlags ${logWidth}x$logHeight (expected for PUBLIC; app falls back to private flags)",
                )
            } else {
                android.util.Log.w(
                    "bydmate_helper",
                    "TX_CREATE_VIRTUAL_DISPLAY failed flags=$logFlags ${logWidth}x$logHeight",
                    t,
                )
            }
            reply?.writeInt(-1)
            reply?.writeInt(0)
            true
        }
    }

    fun releaseVirtualDisplayTransact(
        data: Parcel,
        reply: Parcel?,
        virtualDisplays: ConcurrentHashMap<Int, VirtualDisplay>,
    ): Boolean = runCatching {
        val displayId = data.readInt()
        val vd = virtualDisplays.remove(displayId)
        vd?.release()
        reply?.writeInt(if (vd != null) 0 else -1)
        reply?.writeInt(0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun clusterDisplayDiagTransact(reply: Parcel?): Boolean = runCatching {
        // Reply immediately: the snapshot runs 8-9 shell commands (up to 4 s each) on
        // its own thread, so the binder thread and the app's HelperClient mutex are
        // never held behind a slow dumpsys. Rate-limited, not once-only: the user
        // usually retries after turning log recording on, and `logcat -c` at recording
        // start wipes an earlier snapshot.
        // Inside the rate window the cached snapshot is re-emitted instead, so a
        // fresh recording session still gets the full cdiag block.
        val now = android.os.SystemClock.elapsedRealtime()
        val started = synchronized(clusterDiagLock) {
            val running = clusterDiagThread?.isAlive == true
            if (running) {
                clusterDiagReplayWhenDone = true
                true
            } else if (now - clusterDiagLastMs < CLUSTER_DIAG_MIN_INTERVAL_MS) {
                val cached = clusterDiagCache
                if (cached != null) {
                    android.util.Log.i("bydmate_helper", "cdiag: replaying cached snapshot (${cached.size} lines)")
                    cached.forEach { android.util.Log.i("bydmate_helper", it) }
                }
                cached != null
            } else {
                clusterDiagLastMs = now
                clusterDiagThread = Thread({
                    val lines = runCatching { logClusterDisplayDiag() }.getOrNull()
                    val replay = synchronized(clusterDiagLock) {
                        if (lines != null) clusterDiagCache = lines
                        clusterDiagReplayWhenDone.also { clusterDiagReplayWhenDone = false }
                    }
                    // A request arrived mid-collection (typically: recording just
                    // started and wiped logcat) - emit the whole block once more.
                    if (replay && lines != null) {
                        android.util.Log.i(
                            "bydmate_helper",
                            "cdiag: replaying snapshot after collection (${lines.size} lines)",
                        )
                        lines.forEach { android.util.Log.i("bydmate_helper", it) }
                    }
                }, "bydmate-cdiag").apply { isDaemon = true; start() }
                true
            }
        }
        reply?.writeInt(if (started) 0 else 1)
        reply?.writeInt(0)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun listDisplaysTransact(reply: Parcel?): Boolean = runCatching {
        // Synchronous, unlike TX_CLUSTER_DISPLAY_DIAG: the caller is a projection
        // attempt that cannot continue without the answer. One bounded dumpsys
        // (~100-300 ms), read-only.
        // 256 KiB, not the snapshot default: the "Logical Displays" section this
        // parses comes AFTER the device list, so a dump cut at 64 KiB on a rich
        // firmware would report no display at all.
        val res = shExecBoundedResult("dumpsys display", maxBytes = 256 * 1024)
        val devices = parseDisplayListResult(res) ?: run {
            android.util.Log.w("bydmate_helper", "TX_LIST_DISPLAYS: failed or incomplete dumpsys (code=${res.code})")
            reply?.writeInt(-1)
            reply?.writeInt(0)
            return@runCatching true
        }
        android.util.Log.i(
            "bydmate_helper",
            "TX_LIST_DISPLAYS: ${devices.size} displays " +
                devices.joinToString { "${it.id}:\"${it.name}\" ${it.width}x${it.height}" }.take(300),
        )
        reply?.writeInt(0)
        reply?.writeInt(devices.size)
        devices.forEach { d ->
            reply?.writeInt(d.id)
            reply?.writeString(d.name)
            reply?.writeInt(d.width)
            reply?.writeInt(d.height)
            reply?.writeInt(d.densityDpi)
            reply?.writeString(d.ownerPkg ?: "")
            reply?.writeInt(d.ownerUid)
            reply?.writeString(d.flags.joinToString(","))
        }
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); true }

    fun clusterWmDiagTransact(data: Parcel, reply: Parcel?): Boolean = runCatching {
        // Read-only readback for the direct-mode scale question: what WindowManager
        // itself holds per display, and what configuration the projected activity last
        // reported. Bounded like every other diagnostic dumpsys; `activity activities`
        // gets 512 KiB because the ActivityRecord entries come late in that dump.
        val pkg = data.readString() ?: ""
        val displays = ClusterDisplayDiag.wmDisplayLines(
            shExecBounded("dumpsys window displays", maxBytes = 256 * 1024),
        )
        val taskConfig = ClusterDisplayDiag.taskConfigLines(
            shExecBounded("dumpsys activity activities", maxBytes = 512 * 1024),
            pkg,
        )
        android.util.Log.i(
            "bydmate_helper",
            "TX_CLUSTER_WM_DIAG pkg=$pkg " +
                "displays=${displays.size} task=${taskConfig.joinToString("; ").take(200)}",
        )
        reply?.writeInt(0)
        reply?.writeString(displays.joinToString("\n"))
        reply?.writeString(taskConfig.joinToString("\n"))
        true
    }.getOrElse {
        reply?.writeInt(-1)
        reply?.writeString("")
        reply?.writeString("")
        true
    }

    fun setClusterModeTransact(data: Parcel, reply: Parcel?): Boolean {
        val on = data.readInt() != 0
        // Cluster compositor power (validated on Leopard 3, 2026-07-06): cmd 16 turns the
        // compositor on; 18 then, after a beat, 0 turns it off. The whole off-sequence runs
        // inside this one transaction so the client never has to sequence or sleep. The
        // whitelist below is the ONLY set of auto_container commands this daemon will issue.
        val ok = if (on) {
            autoContainerCall(16)
        } else {
            val detached = autoContainerCall(18)
            Thread.sleep(1000L)
            autoContainerCall(0) && detached
        }
        reply?.writeInt(if (ok) 0 else -1)
        reply?.writeInt(0)
        return true
    }

    /**
     * TX_ACTIVATE_CLUSTER_DISPLAY reply: [0, outcome]. Blocks the binder thread for ~3 s
     * (16 -> pause -> 35); the client waits with a matching budget. A throw is FAILED: something
     * may already have been sent.
     */
    fun activateClusterDisplayTransact(reply: Parcel?): Boolean {
        val outcome = runCatching { activateClusterDisplay() }
            .getOrDefault(HelperBinderProtocol.CLUSTER_ACTIVATION_FAILED)
        reply?.writeInt(0)
        reply?.writeInt(outcome)
        return true
    }

    fun setDisplayDensityTransact(data: Parcel, reply: Parcel?): Boolean = runCatching {
        val displayId = data.readInt()
        val density = data.readInt()
        val result = setDisplayDensityCore(displayId, density, ::shExecMergedResult)
        reply?.writeInt(if (result.ok) 0 else -1)
        reply?.writeInt(0)
        // 3rd field (additive): the `wm density -d <id>` readback. Old clients read the
        // two ints and stop; parcel reads are sequential, so nothing shifts for them.
        reply?.writeString(result.readback)
        true
    }.getOrElse { reply?.writeInt(-1); reply?.writeInt(0); reply?.writeString(""); true }

    /**
     * Read-only cluster-display snapshot for cars where the projection display never resolves
     * (DiLink 3/4, issue #182). Collection only: props, the DisplayManager and SurfaceFlinger display
     * lists, the projection services and which SurfaceControl methods are visible under shell uid.
     * Nothing is invoked or written — no auto_container command, no SurfaceControl call, no settings.
     * Every command is individually guarded so one failure still leaves the rest of the snapshot in
     * the log, under the daemon tag the app's log recorder already captures.
     */
    private fun logClusterDisplayDiag(): List<String> {
        val tag = "bydmate_helper"
        val emitted = ArrayList<String>()
        var cmds = 0
        var errors = 0
        var timeouts = 0
        fun run(script: String, timeoutMs: Long = 4000L, maxBytes: Int = 64 * 1024): String {
            cmds++
            val out = runCatching { shExecBounded(script, timeoutMs, maxBytes) }
                .getOrElse { errors++; "" }
            if (out.contains("[timeout ")) timeouts++
            return out
        }
        fun emit(line: String) {
            val full = "cdiag: " + line.take(300)
            emitted += full
            android.util.Log.i(tag, full)
        }

        val propScript = ClusterDisplayDiag.PROP_KEYS.joinToString("; ") { "echo $it=$(getprop $it)" }
        emit(ClusterDisplayDiag.propsLine(run(propScript)) + " uid=${android.os.Process.myUid()}")
        emit(ClusterDisplayDiag.bydPropsLine(run("getprop | grep '^\\[ro\\.byd\\.'")))
        emit(
            ClusterDisplayDiag.servicesLine(
                run("service list | grep -i container"),
                run("service check auto_container"),
                run("service check AutoContainer"),
                run("ls /dev/graphics 2>/dev/null | tr '\\n' ' '"),
            ),
        )

        val rawDisplay = run("dumpsys display")
        ClusterDisplayDiag.displaySummaries(rawDisplay).forEach { emit("display: $it") }
        val displays = ClusterDisplayDiag.displayLines(rawDisplay)
        displays.kept.forEach { emit("display: $it") }
        if (displays.dropped > 0) emit("display: +${displays.dropped} more matched lines dropped")

        var sf = run("dumpsys SurfaceFlinger --displays")
        if (ClusterDisplayDiag.surfaceFlingerFallbackNeeded(sf)) sf = run("dumpsys SurfaceFlinger")
        val sfLines = ClusterDisplayDiag.surfaceFlingerLines(sf)
        sfLines.kept.forEach { emit("sf: $it") }
        if (sfLines.dropped > 0) emit("sf: +${sfLines.dropped} more matched lines dropped")

        // Reflective visibility only: we report which SurfaceControl entry points this firmware has,
        // and never call any of them. Hidden-API filtering can throw on some builds, hence the guard.
        val probed = listOf(
            "createDisplay", "destroyDisplay", "setDisplaySurface", "setDisplayProjection",
            "setDisplayLayerStack", "getPhysicalDisplayIds", "getPhysicalDisplayToken", "getBuiltInDisplay",
        )
        runCatching {
            val names = Class.forName("android.view.SurfaceControl").declaredMethods.map { it.name }.toSet()
            val (present, missing) = probed.partition { it in names }
            emit("surfacecontrol present=$present missing=$missing")
        }.onFailure { emit("surfacecontrol unavailable: ${it.javaClass.simpleName}") }

        emit("done cmds=$cmds errors=$errors timeouts=$timeouts")
        return emitted
    }
}
