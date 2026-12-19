package com.bydmate.app.camera

import android.os.DeadObjectException
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import dalvik.system.PathClassLoader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.lang.reflect.Proxy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Separators a firmware packs several camera tags into one string with. */
private val TAG_SEPARATORS = Regex("[,;|\\s]+")

/** Decoration around a tag in such a string: "[pano_h, front]" is a list, not a tag named "[pano_h". */
private const val TAG_TRIM_CHARS = "[]{}()\"'"

/**
 * Camera tags as the firmware reports them, in whatever shape getValidCameraTag answers with:
 * a separated string, an array, a collection or a single value. Distinct, order preserved.
 */
internal fun parseCameraTags(raw: Any?): List<String> {
    val parts = when (raw) {
        null -> emptyList()
        is String -> raw.split(TAG_SEPARATORS)
        is Array<*> -> raw.mapNotNull { it?.toString() }
        is Collection<*> -> raw.mapNotNull { it?.toString() }
        else -> listOf(raw.toString())
    }
    return parts.map { part -> part.trim { it.isWhitespace() || it in TAG_TRIM_CHARS } }
        .filter { it.isNotBlank() }
        .distinct()
}

/**
 * Reflection access to the hidden android.hardware.AVMCamera stack.
 * Sequence ported from the donor repo; every call is logged verbatim under the CameraProbe tag.
 * The trace gets the camera's lifetime (open, close and why) and the vendor events in between,
 * so the time our process held the camera can be laid against what the car reported.
 */
class AvmCameraProbe(
    private val clock: () -> Long = System::currentTimeMillis,
    /** Class lookup; a null loader means the app's own class path. */
    private val classLookup: (String, ClassLoader?) -> Class<*> = { name, loader ->
        if (loader == null) Class.forName(name) else Class.forName(name, true, loader)
    },
    private val jarExists: (String) -> Boolean = { File(it).exists() },
    /** Public API, no optimized dir to provide; the app loader as parent keeps our own classes. */
    private val jarLoader: (String) -> ClassLoader = { PathClassLoader(it, AvmCameraProbe::class.java.classLoader) },
    /** android.os.SystemProperties.get; throws rather than hiding a failed lookup. */
    private val systemProperty: (String) -> String? = { name ->
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as? String
    },
) {
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var camera: Any? = null
    /** Preview index → surface currently bound to the open camera; close() unbinds every entry. */
    private val bound = linkedMapOf<Int, Surface>()
    var cameraId: Int = -1; private set

    /** Tag [cameraId] was found under; null until one answered. Read from Main by the windows. */
    @Volatile var cameraTag: String? = null; private set

    /** The car's surround view is the ADS/MDC one (camInfo.avm says supplier:mdc): its BMM ids
     *  are not ours to open (Leopard 8, #552), so discovery claims none. */
    @Volatile var mdcAvm: Boolean = false; private set

    /** The camera daemon died under an open or a close (DeadObjectException, server-died,
     *  hal-died): opening again only restarts its crash loop (#552). Latched for the probe's
     *  lifetime, so a teardown in between does not make the next open look safe. */
    @Volatile var daemonDied: Boolean = false; private set

    /** A camera handle is held: true from the moment open() hands one over until close() drops it.
     *  Read off the camera thread, so a teardown sees an open that finished before its caller knew. */
    @Volatile var isOpen: Boolean = false; private set

    /** Loader of the vendor jar the camera classes came from; null when they are on the class path. */
    private var cameraLoader: ClassLoader? = null

    /** The jar loader once created: a second one for the same jar would fail to load its native
     *  libraries (ART binds a library to one loader) and initialise the vendor classes anew. */
    private var jarClassLoader: ClassLoader? = null

    /** Trace of the vendor events of the open session. */
    private val events = AvmEventTrace()

    /** Lines the LAST [discover] run wrote, for the dump; empty until one has run. */
    var discoverJournal: List<String> = emptyList(); private set

    /** elapsedRealtime of the last [discover] run — the same clock the fast loop measures its
     *  re-discover cool-down on; 0 until one has run. */
    var lastDiscoverAt: Long = 0L; private set

    /**
     * Looks the camera up, first under the tags this fleet is known to use, then under the tags
     * the firmware itself reports: the known ones come from Leopard 3 / Sea Lion, and the other
     * DiLink generations name their cameras differently (Song DiLink 4.0, 2026-09-18: none of the
     * four answered). The known tags stay first so the cars that already work keep their path.
     */
    fun discover(): Boolean {
        val journal = mutableListOf<String>()
        val note: (String) -> Unit = { line -> journal += line; append(line) }
        lastDiscoverAt = SystemClock.elapsedRealtime()
        try {
            val mdc = AVM_INFO_PROPS.any { prop ->
                runCatching { systemProperty(prop) }.getOrNull()?.contains(MDC_SUPPLIER, ignoreCase = true) == true
            }
            if (mdc) {
                mdcAvm = true
                note("avm supplier=mdc, skipping BMM camera lookup")
                return false
            }
            val info = try {
                classLookup(BMM_CAMERA_INFO, null).also { cameraLoader = null }
            } catch (e: ClassNotFoundException) {
                val reused = jarClassLoader
                val loaderOnce: (String) -> ClassLoader = { reused ?: jarLoader(it).also { l -> jarClassLoader = l } }
                val (jarInfo, loader) =
                    cameraInfoFromJar(classLookup, jarExists, loaderOnce, reused != null, note) ?: throw e
                cameraLoader = loader
                jarInfo
            }
            val count = info.getMethod("getCameraNumbers").invoke(null)
            note("getCameraNumbers=$count")
            // Tags this firmware names its own cameras with; none when it will not say.
            var firmwareTags = emptyList<String>()
            runCatching {
                val raw = info.getMethod("getValidCameraTag").invoke(null)
                note("getValidCameraTag=$raw")
                firmwareTags = parseCameraTags(raw)
            }.onFailure { note("getValidCameraTag failed: $it") }
            for (tag in CAMERA_TAGS) claimTag(info, tag, "", note)
            if (cameraId < 0) sweepFirmwareTags(info, firmwareTags, note)
        } catch (e: Throwable) {
            note("discover failed: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            // How the firmware itself describes its cameras, for the cars whose side views stay
            // black (#409, #397); last, so the lookup lines above keep their order.
            for (prop in CAMERA_PROPS) {
                runCatching { systemProperty(prop) }
                    .onSuccess { note("$prop=${it?.ifEmpty { "(empty)" } ?: "(none)"}") }
                    .onFailure { note("$prop failed: $it") }
            }
            discoverJournal = journal.toList()
        }
        return cameraId >= 0
    }

    /**
     * Second pass, for the cars the known tags do not cover; the first tag that answers wins.
     * The cabin cameras (driver monitoring, interior) are never a blind-spot view: opening the
     * DMS one takes the driver monitor down (#552).
     */
    private fun sweepFirmwareTags(info: Class<*>, tags: List<String>, note: (String) -> Unit) {
        for (tag in tags.filterNot { it in CAMERA_TAGS || it.lowercase(Locale.US) in CABIN_TAGS }) {
            // One unknown tag the vendor stack refuses must not hide the ones after it.
            val claimed = runCatching { claimTag(info, tag, " via firmware tag", note) }
                .onFailure { note("getCameraId($tag) failed: $it") }
                .getOrDefault(false)
            if (claimed) break
        }
    }

    /** Reads the id behind one tag; adopts it, with its default preview size, if it is the first. */
    private fun claimTag(info: Class<*>, tag: String, suffix: String, note: (String) -> Unit): Boolean {
        val id = (info.getMethod("getCameraId", String::class.java)
            .invoke(null, tag) as Number).toInt()
        // NormalHal3CamDevice::open formats the id into a 4-byte buffer: 1000 and up aborts
        // bmmcameraserver (pano_h = 10000 on Leopard 8, #552).
        if (id > MAX_BMM_CAMERA_ID) {
            note("getCameraId($tag)=$id$suffix (rejected: out of safe BMM range)")
            return false
        }
        note("getCameraId($tag)=$id$suffix")
        if (id < 0 || cameraId >= 0) return false
        cameraId = id
        cameraTag = tag
        runCatching {
            val w = info.getMethod("getDefaultPreviewWidth", Int::class.java).invoke(null, id)
            val h = info.getMethod("getDefaultPreviewHeight", Int::class.java).invoke(null, id)
            note("defaultPreview=${w}x$h")
        }
        return true
    }

    /**
     * Opens the camera with SEVERAL previews bound at once (the donor drives its multi-window
     * views that way), so one warm camera can feed both blind-spot windows and a side swap is
     * just an alpha flip. Any failure closes the camera.
     */
    fun openWarm(surfaces: Map<Int, Surface>): Boolean = openBound(surfaces)

    @Synchronized
    private fun openBound(surfaces: Map<Int, Surface>): Boolean {
        // First: the daemon can die under this close, and then nothing may be opened (#552).
        if (camera != null) close("reopen")
        if (daemonDied) {
            append("open: camera daemon already died")
            traceOpen(cameraId, surfaces.keys, "daemon died")
            return false
        }
        if (cameraId < 0) {
            append("open: no camera id (run discover)")
            traceOpen(cameraId, surfaces.keys, "no camera id")
            return false
        }
        if (surfaces.isEmpty()) {
            append("open: no surfaces to bind")
            traceOpen(cameraId, surfaces.keys, "no surfaces")
            return false
        }
        // A late event after the last close must not count as a repeat in this session.
        events.end()
        return try {
            val avm = classLookup("android.hardware.AVMCamera", cameraLoader)
            var opened = avm.getMethod("open", Int::class.java).invoke(null, cameraId)
            if (opened == null) {
                append("static open returned null, trying constructor fallback")
                opened = openWithConstructor(avm)
            }
            checkNotNull(opened) { "AVMCamera.open returned null" }
            append("open($cameraId) ok: $opened")
            // Take ownership right after open: anything below can throw, and close()
            // on the catch path only works while the handle is stored here.
            camera = opened
            isOpen = true
            bound.clear()
            bound.putAll(surfaces)

            val cbType = classLookup("android.hardware.AVMCamera\$IEventCallback", cameraLoader)
            val proxy = Proxy.newProxyInstance(cbType.classLoader, arrayOf(cbType)) { p, m, args ->
                // Vendor thread: nothing may escape into the framework.
                try {
                    when {
                        m.declaringClass == Any::class.java -> when (m.name) {
                            "toString" -> "AvmProbeCallback"
                            "hashCode" -> System.identityHashCode(p)
                            "equals" -> p === args?.getOrNull(0)
                            else -> null
                        }
                        m.name == "onEvent" && args != null && args.size >= 4 -> {
                            // Dropped before any work: it comes once per frame on the vendor thread.
                            val code = (args[1] as? Number)?.toInt()
                            if (code != AVM_EVENT_FRAME) {
                                if (code in AVM_DAEMON_DEATH_EVENTS) daemonDied = true
                                append("avm event type=${args[1]} arg1=${args[2]} arg2=${args[3]}")
                                events.onEvent(args[1], args[2], args[3])
                            }
                            null
                        }
                        else -> {
                            append("avm callback ${m.name}(${args?.joinToString()})")
                            null
                        }
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "avm callback ${m.name} failed: $e")
                    null
                }
            }
            avm.getMethod("setEventCallback", cbType).invoke(opened, proxy)

            val addPreview = avm.getMethod("addPreviewSurface", Surface::class.java, Int::class.java)
            val setPreview = avm.getMethod("setPreviewSurface", Surface::class.java, Int::class.java)
            var allBound = true
            for ((index, previewSurface) in surfaces) {
                val added = addPreview.invoke(opened, previewSurface, index)
                val set = setPreview.invoke(opened, previewSurface, index)
                append("addPreviewSurface=$added setPreviewSurface=$set index=$index")
                if (added == false || set == false) allBound = false
            }
            // One startPreview for the whole binding set, as in the donor.
            val started = avm.getMethod("startPreview").invoke(opened)
            append("startPreview=$started indexes=${surfaces.keys.joinToString()}")
            // A refused bind or start leaves a half-open camera: the handle is live but nothing
            // will ever arrive on the surfaces, so close it instead of reporting a warm camera.
            if (!allBound || started == false) {
                append("open rejected by the vendor stack; closing")
                traceOpen(cameraId, surfaces.keys, "rejected by the vendor stack")
                close("open rejected")
                false
            } else {
                traceOpen(cameraId, surfaces.keys, null)
                true
            }
        } catch (e: Throwable) {
            if (hasCause<DeadObjectException>(e)) daemonDied = true
            append("open failed: ${e.javaClass.simpleName}: ${rootMessage(e)}")
            traceOpen(cameraId, surfaces.keys, rootMessage(e))
            close("open failed")
            false
        }
    }

    /**
     * Unbinds every preview, stops and closes the camera. Every step is attempted on its own —
     * a throwing stopPreview must not leave the surfaces bound or the handle open — and the
     * whole sequence is retried once if anything threw. Callers may release the surfaces only
     * after this returns, successfully or not: until then the vendor may still be writing.
     * [reason] (the caller's teardown reason) goes to the trace with the result.
     */
    @Synchronized
    fun close(reason: String) {
        val cam = camera ?: return
        val avm = cam.javaClass
        var firstError: Throwable? = null
        var failed = false
        for (attempt in 1..2) {
            failed = false
            fun fail(e: Throwable) {
                failed = true
                if (firstError == null) firstError = e
                // The daemon can die under the close too (#552).
                if (hasCause<DeadObjectException>(e)) daemonDied = true
            }
            fun step(name: String, body: () -> Unit) {
                runCatching(body).onFailure {
                    fail(it)
                    Log.w(TAG, "close step $name failed (attempt $attempt): $it")
                }
            }
            val rmPreview = runCatching {
                avm.getMethod("rmPreviewSurface", Surface::class.java, Int::class.java)
            }.onFailure(::fail).getOrNull()
            for ((index, surface) in bound) {
                step("rmPreviewSurface[$index]") { rmPreview?.invoke(cam, surface, index) }
            }
            step("stopPreview") { avm.getMethod("stopPreview").invoke(cam) }
            step("close") { avm.getMethod("close").invoke(cam) }
            if (!failed) break
        }
        camera = null
        isOpen = false
        bound.clear()
        val err = firstError
        val (line, result) = when {
            err == null -> "closed cleanly" to "clean"
            failed -> "close error after retry: ${rootMessage(err)}" to "error"
            else -> "closed after retry (first error: ${rootMessage(err)})" to "retry"
        }
        append(line)
        events.end()
        Trace.event(TraceArea.CAMERA, "close", "reason" to reason, "result" to result, "error" to err?.let { rootMessage(it) })
    }

    @Synchronized
    fun append(line: String) {
        Log.i(TAG, line)
        _log.value = (_log.value + "${stamp.format(Date(clock()))} $line").takeLast(300)
    }

    /**
     * Reads the open camera's reported preview/picture size and format (#409). Best-effort: every
     * reflective step is isolated so a missing vendor method only omits that field.
     */
    internal val cameraMeta: String
        @Synchronized get() {
            val info = runCatching { classLookup(BMM_CAMERA_INFO, cameraLoader) }.getOrNull()
            return readAvmCameraMeta(camera, cameraId, info)
        }

    /**
     * Attaches or detaches a temporary diagnostic surface on [index] while the camera is open
     * (#409). Tracked in [bound] so [close] unbinds it too if teardown runs mid-probe.
     */
    @Synchronized
    internal fun setProbeSurface(index: Int, surface: Surface, attach: Boolean): Boolean {
        val cam = camera
        if (!attach) {
            if (bound[index] !== surface) return true
            bound.remove(index)
            if (cam != null) {
                runCatching {
                    cam.javaClass.getMethod("rmPreviewSurface", Surface::class.java, Int::class.java)
                        .invoke(cam, surface, index)
                }.onFailure { if (hasCause<DeadObjectException>(it)) daemonDied = true }
            }
            return true
        }
        if (cam == null) return false
        return runCatching {
            val avm = cam.javaClass
            val added = avm.getMethod("addPreviewSurface", Surface::class.java, Int::class.java)
                .invoke(cam, surface, index)
            val set = avm.getMethod("setPreviewSurface", Surface::class.java, Int::class.java)
                .invoke(cam, surface, index)
            if (added == false || set == false) {
                runCatching {
                    avm.getMethod("rmPreviewSurface", Surface::class.java, Int::class.java)
                        .invoke(cam, surface, index)
                }.onFailure { if (hasCause<DeadObjectException>(it)) daemonDied = true }
                false
            } else {
                bound[index] = surface
                true
            }
        }.onFailure { if (hasCause<DeadObjectException>(it)) daemonDied = true }.getOrDefault(false)
    }

    private fun openWithConstructor(avm: Class<*>): Any? {
        val ctor = avm.getDeclaredConstructor(Int::class.java).apply { isAccessible = true }
        val cam = ctor.newInstance(cameraId)
        val open = avm.getDeclaredMethod("open").apply { isAccessible = true }
        return if (open.invoke(cam) == true) cam else null
    }

    private fun rootMessage(e: Throwable): String {
        var cur = e
        while (cur.cause != null && cur.cause !== cur) cur = cur.cause!!
        return "${cur.javaClass.simpleName}: ${cur.message}"
    }

    companion object {
        private val CAMERA_TAGS = listOf("pano_h", "pano_l", "apa", "byd_apa")
        /** Cabin cameras the firmware tag sweep must never claim. */
        private val CABIN_TAGS = setOf("dms", "ims")
        /** Highest id bmmcameraserver can open: it prints the id into a char[4]. */
        private const val MAX_BMM_CAMERA_ID = 999
        /** camInfo.avm under both names: the unprefixed one (DiLink 4/5.0) and the vendor. one (DiLink 5.1). */
        private val AVM_INFO_PROPS = listOf("vendor.vehicle.config.camInfo.avm", "vehicle.config.camInfo.avm")
        private const val MDC_SUPPLIER = "supplier:mdc"
        /** Camera layout properties the donor prints next to its own lookup, under both names. */
        private val CAMERA_PROPS = listOf(
            "vehicle.config.cam_sort", "vehicle.config.camInfo.avm",
            "vendor.vehicle.config.cam_sort", "vendor.vehicle.config.camInfo.avm",
        )
        private const val TAG = "CameraProbe"
    }
}

private const val BMM_CAMERA_INFO = "android.hardware.BmmCameraInfo"

/** Where firmwares without the camera classes on the class path keep them. */
private val CAMERA_JARS = listOf("/system/framework/bmmcamera.jar")

/**
 * BmmCameraInfo from a vendor jar, for the firmwares that keep the camera classes off the class
 * path (Yuan Up, DiLink 3.0, #299), with the loader it came from; null when no jar gives it.
 */
private fun cameraInfoFromJar(
    lookup: (String, ClassLoader?) -> Class<*>,
    jarExists: (String) -> Boolean,
    jarLoader: (String) -> ClassLoader,
    reused: Boolean,
    note: (String) -> Unit,
): Pair<Class<*>, ClassLoader>? {
    val jar = CAMERA_JARS.firstOrNull(jarExists)
    if (jar == null) {
        note("bmmcamera.jar: not found")
        return null
    }
    return runCatching { jarLoader(jar).let { lookup(BMM_CAMERA_INFO, it) to it } }
        .onSuccess { note(if (reused) "bmmcamera.jar: reused" else "bmmcamera.jar: loaded") }
        .onFailure { note("bmmcamera.jar: load failed: $it") }
        .getOrNull()
}

/** Whether [e] or any throwable in its cause chain is a [T]. */
private inline fun <reified T : Throwable> hasCause(e: Throwable): Boolean =
    generateSequence(e) { it.cause?.takeIf { c -> c !== it } }.any { it is T }

/** One trace line per open attempt; [error] is null when the camera is warm. */
private fun traceOpen(cameraId: Int, indexes: Collection<Int>, error: String?) {
    Trace.event(
        TraceArea.CAMERA, "open", "ok" to (error == null), "id" to cameraId,
        "indexes" to indexes.joinToString(","), "error" to error,
    )
}

/**
 * The vendor events of one open session, for the trace: the per-frame one is left out, and a run
 * of the same type is one line plus a count — a stack in trouble can repeat one event many times
 * a second, and the trace holds 2000 lines. Events come on a vendor thread, [end] from close().
 */
private class AvmEventTrace {
    private var type: Int? = null
    private var repeats = 0

    @Synchronized
    fun onEvent(type: Any?, arg1: Any?, arg2: Any?) {
        val code = (type as? Number)?.toInt() ?: return
        if (code == AVM_EVENT_FRAME) return
        if (code == this.type) {
            repeats++
            return
        }
        end()
        this.type = code
        Trace.event(TraceArea.CAMERA, "avm-event", "type" to code, "name" to AVM_EVENT_NAMES[code], "arg1" to arg1, "arg2" to arg2)
    }

    /** Closes the running type with the number of times it came again, if it did. */
    @Synchronized
    fun end() {
        val code = type ?: return
        if (repeats > 0) {
            Trace.event(TraceArea.CAMERA, "avm-repeat", "type" to code, "name" to AVM_EVENT_NAMES[code], "n" to repeats)
        }
        type = null
        repeats = 0
    }
}

/** The vendor event for every delivered frame: far too many for the camera log and the trace. */
private const val AVM_EVENT_FRAME = 1001

/** server-died and hal-died: the camera daemon is gone. */
private val AVM_DAEMON_DEATH_EVENTS = setOf(1002, 1010)

/** Trace names of the vendor event types we know; any other is traced by its number. */
private val AVM_EVENT_NAMES = mapOf(
    1000 to "error",
    1002 to "server-died",
    1003 to "first-frame",
    1005 to "gralloc-bad-buffer",
    1006 to "no-camera-permission",
    1007 to "dequeue-input-fail",
    1008 to "preempted",
    1009 to "device-free",
    1010 to "hal-died",
)

private fun readAvmCameraMeta(cam: Any?, cameraId: Int, info: Class<*>?): String {
    val parts = mutableListOf<String>()
    if (cam != null) {
        val avm = cam.javaClass
        val pw = runCatching { avm.getMethod("getPreviewWidth").invoke(cam) }.getOrNull()
        val ph = runCatching { avm.getMethod("getPreviewHeight").invoke(cam) }.getOrNull()
        if (pw != null || ph != null) parts += "preview=${pw}x$ph"
        val params = runCatching { avm.getMethod("getParameters").invoke(cam) }.getOrNull()
        if (params != null) {
            parts += readAvmParametersMeta(params)
        }
    }
    if (info != null && cameraId >= 0) {
        val dw = runCatching { info.getMethod("getDefaultPreviewWidth", Int::class.java).invoke(null, cameraId) }.getOrNull()
        val dh = runCatching { info.getMethod("getDefaultPreviewHeight", Int::class.java).invoke(null, cameraId) }.getOrNull()
        if (dw != null || dh != null) parts += "default=${dw}x$dh"
        val dataType = runCatching { info.getMethod("getDefaultDataType", Int::class.java).invoke(null, cameraId) }.getOrNull()
        if (dataType != null) parts += "dataType=${dataType.toString().trim().ifEmpty { "(empty)" }}"
    }
    return parts.joinToString(" ").ifEmpty { "meta=none" }
}

private fun readAvmParametersMeta(params: Any): List<String> {
    val cls = params.javaClass
    val out = mutableListOf<String>()
    fun sizeText(method: String): String? = runCatching {
        val sz = cls.getMethod(method).invoke(params) ?: return@runCatching null
        val w = sz.javaClass.getField("width").getInt(sz)
        val h = sz.javaClass.getField("height").getInt(sz)
        "${w}x$h"
    }.getOrNull()
    sizeText("getPreviewSize")?.let { out += "paramPreview=$it" }
    runCatching { cls.getMethod("getPreviewFormat").invoke(params) }.getOrNull()?.let { out += "previewFmt=$it" }
    sizeText("getPictureSize")?.let { out += "picture=$it" }
    runCatching { cls.getMethod("getPictureFormat").invoke(params) }.getOrNull()?.let { out += "pictureFmt=$it" }
    return out
}
