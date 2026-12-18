package com.bydmate.app.helper

import android.os.Parcel
import com.bydmate.app.diagnostics.DumpDiagnostics
import java.io.File

/**
 * Read-only diagnostics and head-unit metrics Binder verbs for [HelperDaemon]:
 * fid catalogue reflection dump, dump extras (PIDs/input/a11y), HU proc/thermal metrics, and `top`.
 */
internal fun handleDiagnosticsTransact(code: Int, data: Parcel, reply: Parcel?): Boolean = when (code) {
    HelperBinderProtocol.TX_DUMP_FIDS -> handleDumpFidsTransact(data, reply)
    HelperBinderProtocol.TX_DUMP_DIAG_EXTRAS -> handleDumpDiagExtrasTransact(data, reply)
    HelperBinderProtocol.TX_READ_HU_METRICS -> handleReadHuMetricsTransact(reply)
    HelperBinderProtocol.TX_READ_TOP_PROCS -> handleReadTopProcsTransact(reply)
    else -> false
}

/**
 * Reflects all static int/long constants out of [android.hardware.bydauto.BYDAutoFeatureIds]
 * and [android.hardware.bydauto.BYDAutoConstants] (and all their `declaredClasses`) and
 * returns them as sorted "ClassName.FIELD_NAME=value" lines joined with `\n`.
 *
 * A class absent from the firmware is silently skipped — empty section, no error. The
 * [classResolver] is wrapped in [runCatching] so it may either return null or throw
 * (e.g. [ClassNotFoundException] from the production `Class.forName` path) — both are treated
 * as "class not present, skip". This makes the function safe on non-BYD ROMs and on firmwares
 * where only one of the two SDK classes exists.
 *
 * Each class in [toScan] is guarded by its own [runCatching] with a local line buffer: a class
 * whose `<clinit>` triggers [ExceptionInInitializerError] or whose field type is unresolvable
 * ([NoClassDefFoundError] from [Class.declaredFields]) only loses its own section; the rest of
 * the dump is unaffected. `getDeclaredClasses()` itself is also guarded for the same reason.
 *
 * The field filter excludes `$`-prefixed names (Kotlin compiler synthetics such as `$stable`).
 * Real SDK constants never start with `$`; the filter is a no-op for Java-compiled BYD SDK classes
 * but prevents noise when the resolver is fed Kotlin test fixtures.
 *
 * Plain reflection only — no HiddenApiBypass, in line with the daemon comment. Under
 * app_process, hidden-API enforcement is inactive, so Class.forName works for BYD SDK classes.
 *
 * [classResolver] is injectable for tests: feed synthetic classes without the real BYD SDK.
 */
internal fun dumpFidsCore(classResolver: (String) -> Class<*>?): String {
    val targets = listOf(
        "android.hardware.bydauto.BYDAutoFeatureIds",
        "android.hardware.bydauto.BYDAutoConstants",
    )
    val lines = mutableListOf<String>()
    for (className in targets) {
        val rootClass = runCatching { classResolver(className) }.getOrNull() ?: continue
        val toScan = mutableListOf(rootClass)
        toScan.addAll(
            runCatching { rootClass.declaredClasses }.getOrElse {
                android.util.Log.w("bydmate_helper", "dumpFids: declaredClasses failed for ${rootClass.name}", it)
                emptyArray()
            },
        )
        for (cls in toScan) {
            val classLines = runCatching {
                val prefix = cls.simpleName.ifEmpty { cls.name }
                cls.declaredFields
                    .filter {
                        java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                            !it.name.startsWith("$") &&
                            (it.type == Int::class.javaPrimitiveType ||
                                it.type == Long::class.javaPrimitiveType)
                    }
                    .map { field ->
                        field.isAccessible = true
                        "$prefix.${field.name}=${field.get(null)}"
                    }
            }.getOrElse {
                android.util.Log.w("bydmate_helper", "dumpFids: skipping ${cls.name}", it)
                emptyList()
            }
            lines += classLines
        }
    }
    return lines.sorted().joinToString("\n")
}

/**
 * Cache for the last TX_DUMP_FIDS result. Built on offset==0 and reused for subsequent
 * offsets within the same chunked sequence. Volatile: the binder thread pool may dispatch
 * concurrent calls (rare in practice, safe because the dump is deterministic reflection).
 */
@Volatile private var dumpFidsCache: String? = null

/**
 * Extracts a single chunk of [chunkMax] bytes from [dumpUtf8Bytes] starting at [offset].
 * Returns an empty ByteArray when [offset] >= [dumpUtf8Bytes].size (past the end).
 * Exposed as `internal` so the test suite can exercise chunking independently of reflection.
 */
internal fun dumpFidsChunkBytes(
    dumpUtf8Bytes: ByteArray,
    offset: Int,
    chunkMax: Int = HelperBinderProtocol.DUMP_CHUNK_MAX,
): ByteArray {
    if (offset >= dumpUtf8Bytes.size) return ByteArray(0)
    val end = minOf(offset + chunkMax, dumpUtf8Bytes.size)
    return dumpUtf8Bytes.copyOfRange(offset, end)
}

private fun handleDumpFidsTransact(data: Parcel, reply: Parcel?): Boolean = runCatching {
    val offset = data.readInt()
    val dump: String = if (offset == 0) {
        dumpFidsCore(classResolver = { runCatching { Class.forName(it) }.getOrNull() })
            .also { dumpFidsCache = it }
    } else {
        dumpFidsCache
            ?: dumpFidsCore(classResolver = { runCatching { Class.forName(it) }.getOrNull() })
                .also { dumpFidsCache = it }
    }
    val dumpBytes = dump.toByteArray(Charsets.UTF_8)
    val chunk = dumpFidsChunkBytes(dumpBytes, offset)
    reply?.writeInt(0)
    reply?.writeInt(dumpBytes.size)
    reply?.writeByteArray(chunk)
    true
}.getOrElse { e ->
    android.util.Log.e("bydmate_helper", "TX_DUMP_FIDS chunked: error", e)
    // Write full protocol reply so the client reads status=-1 and returns ReadError,
    // not BinderAbsent. Without totalLength+byteArray the client sees dataAvail()<8
    // and maps the call to BinderAbsent ("демон недоступен"), which is a lie (Q4-1).
    reply?.writeInt(-1)
    reply?.writeInt(0)
    reply?.writeByteArray(ByteArray(0))
    true
}

private const val DUMP_DUMPSYS_TIMEOUT_MS = 3_000L

/**
 * Handles [HelperBinderProtocol.TX_DUMP_DIAG_EXTRAS]: strictly read-only, bounded diagnostic
 * extras for the dump header and sections (running app PIDs, filtered `/proc/bus/input/devices`,
 * and — ONLY when `includeA11y == 1` — filtered `dumpsys accessibility` and
 * `dumpsys activity services` lines). Never kills or modifies anything.
 */
private fun handleDumpDiagExtrasTransact(data: Parcel, reply: Parcel?): Boolean = runCatching {
    val includeA11y = data.dataAvail() >= 4 && data.readInt() == 1
    val pidsRaw = runCatching {
        shExecBounded(
            "pidof ${HelperBinderProtocol.APP_PACKAGE}",
            timeoutMs = 1_500L,
            maxBytes = 4 * 1024,
        )
    }.getOrDefault("")
    val inputDevicesRaw = DumpDiagnostics.readFileBounded(DumpDiagnostics.INPUT_DEVICES_PATH)
        ?.let { DumpDiagnostics.filterInputDevices(it).joinToString("\n") }
        .orEmpty()
    val a11yLinesRaw = if (includeA11y) {
        val a11yDump = runCatching {
            shExecBounded(
                "dumpsys accessibility",
                timeoutMs = DUMP_DUMPSYS_TIMEOUT_MS,
                maxBytes = 128 * 1024,
            )
        }.getOrDefault("")
        val servicesDump = runCatching {
            shExecBounded(
                "dumpsys activity services ${HelperBinderProtocol.APP_PACKAGE}",
                timeoutMs = DUMP_DUMPSYS_TIMEOUT_MS,
                maxBytes = 128 * 1024,
            )
        }.getOrDefault("")
        DumpDiagnostics.filterA11yDumpsys(a11yDump, servicesDump).joinToString("\n")
    } else {
        ""
    }
    android.util.Log.i(
        "bydmate_helper",
        "TX_DUMP_DIAG_EXTRAS includeA11y=$includeA11y " +
            "pids=${DumpDiagnostics.parsePidofOutput(pidsRaw).size} " +
            "input=${if (inputDevicesRaw.isEmpty()) 0 else inputDevicesRaw.lines().size} " +
            "a11y=${if (a11yLinesRaw.isEmpty()) 0 else a11yLinesRaw.lines().size}",
    )
    reply?.writeInt(0)
    reply?.writeString(pidsRaw)
    reply?.writeString(inputDevicesRaw)
    reply?.writeString(a11yLinesRaw)
    true
}.getOrElse {
    reply?.writeInt(-1)
    reply?.writeString("")
    reply?.writeString("")
    reply?.writeString("")
    true
}

private const val HU_PROC_STAT_MAX_BYTES = 512
private const val HU_PROC_STAT_MAX_LINE_CHARS = 256
private const val HU_PROC_MEMINFO_MAX_BYTES = 2 * 1024
private const val HU_PROC_MEMINFO_MAX_LINES = 16
private const val HU_THERMAL_MAX_ZONES = 64
private const val HU_THERMAL_FIELD_MAX_BYTES = 128
private const val HU_TOP_PROCS_TIMEOUT_MS = 2_500L
private const val HU_TOP_PROCS_MAX_CHARS = 16 * 1024
private const val HU_TOP_PROCS_CMD =
    "toybox top -b -n 1 -d 0.5 -m 40 2>/dev/null || top -b -n 1 -d 1 2>/dev/null || top -b -n 1 2>/dev/null"
private val HU_MEMINFO_PREFIXES = listOf("MemTotal:", "MemFree:", "MemAvailable:", "Buffers:", "Cached:")

/**
 * Handles [HelperBinderProtocol.TX_READ_HU_METRICS]: strictly read-only, zero-fork bounded reads
 * of `/proc/stat`, `/proc/meminfo`, and `/sys/class/thermal/thermal_zone*`.
 */
private fun handleReadHuMetricsTransact(reply: Parcel?): Boolean = runCatching {
    val procStatLine = DumpDiagnostics.readFileBounded("/proc/stat", HU_PROC_STAT_MAX_BYTES)
        ?.lineSequence()
        ?.firstOrNull()
        ?.take(HU_PROC_STAT_MAX_LINE_CHARS)
        .orEmpty()
    val procMeminfoRaw = DumpDiagnostics.readFileBounded("/proc/meminfo", HU_PROC_MEMINFO_MAX_BYTES)
        ?.lineSequence()
        ?.take(HU_PROC_MEMINFO_MAX_LINES)
        ?.filter { line -> HU_MEMINFO_PREFIXES.any { prefix -> line.startsWith(prefix) } }
        ?.joinToString("\n")
        .orEmpty()
    val thermalZonesRaw = readThermalZonesBounded()
    reply?.writeInt(0)
    reply?.writeString(procStatLine)
    reply?.writeString(procMeminfoRaw)
    reply?.writeString(thermalZonesRaw)
    true
}.getOrElse {
    reply?.writeInt(-1)
    reply?.writeString("")
    reply?.writeString("")
    reply?.writeString("")
    true
}

private fun readThermalZonesBounded(): String = runCatching {
    val thermalDir = File("/sys/class/thermal")
    val zones = thermalDir.listFiles { entry ->
        entry.isDirectory && entry.name.startsWith("thermal_zone")
    }?.sortedWith(
        compareBy(
            { it.name.removePrefix("thermal_zone").toIntOrNull() ?: Int.MAX_VALUE },
            { it.name },
        ),
    )?.take(HU_THERMAL_MAX_ZONES).orEmpty()

    buildString {
        for (zone in zones) {
            val type = DumpDiagnostics.readFileBounded(File(zone, "type").path, HU_THERMAL_FIELD_MAX_BYTES)
                ?.lineSequence()?.firstOrNull()?.trim()
                ?.takeIf { it.isNotEmpty() }
            val temp = if (type != null) {
                DumpDiagnostics.readFileBounded(File(zone, "temp").path, HU_THERMAL_FIELD_MAX_BYTES)
                    ?.lineSequence()?.firstOrNull()?.trim()
                    ?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            if (type != null && temp != null) {
                append(type).append('=').append(temp).append('\n')
            }
        }
    }
}.getOrDefault("")

/**
 * Handles [HelperBinderProtocol.TX_READ_TOP_PROCS]: strictly read-only bounded `top` snapshot.
 * Never kills, stops, or signals any process.
 */
private fun handleReadTopProcsTransact(reply: Parcel?): Boolean = runCatching {
    val topRaw = runCatching {
        shExecBounded(
            script = HU_TOP_PROCS_CMD,
            timeoutMs = HU_TOP_PROCS_TIMEOUT_MS,
            maxBytes = HU_TOP_PROCS_MAX_CHARS,
        )
    }.getOrDefault("")
    reply?.writeInt(0)
    reply?.writeString(topRaw)
    true
}.getOrElse {
    reply?.writeInt(-1)
    reply?.writeString("")
    true
}
