package com.bydmate.app.diagnostics

import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Pure formatting and filtering helpers for the Wave 1B diagnostic dump improvements:
 * process/memory header line, conditional accessibility desync detection + dumpsys filtering,
 * and filtered `/proc/bus/input/devices` summaries.
 *
 * Kept free of Android framework dependencies so the same code runs in the app process,
 * the shell-uid [com.bydmate.app.helper.HelperDaemon], and plain JVM unit tests.
 */
object DumpDiagnostics {

    const val DEFAULT_MAX_INPUT_DEVICES = 12
    const val INPUT_DEVICES_PATH = "/proc/bus/input/devices"
    const val MAX_INPUT_DEVICES_BYTES = 64 * 1024

    private const val MAX_INPUT_LINE_LENGTH = 220
    private const val MAX_A11Y_LINES = 16
    private const val MAX_AM_SERVICE_LINES = 30
    private const val MAX_DUMPSYS_LINE_LENGTH = 260
    private const val KIB_PER_MIB = 1024
    private const val READ_BUFFER_BYTES = 4096

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val BUS_REGEX = Regex("""Bus=(\S+)""", RegexOption.IGNORE_CASE)
    private val NOISE_DEVICE_REGEX = Regex(
        """touch|gsensor|g-sensor|accel|gyro|magnet|compass|proximity|alsps|light[_ -]?sensor|(?:^|[\s_-])ts(?:$|[\s_-])""",
        RegexOption.IGNORE_CASE,
    )
    private val MATCHING_NAME_REGEX = Regex(
        """steering|wheel|key|btn|button|kbd|keyboard|remote|hid|swc|byd|avrcp|media""",
        RegexOption.IGNORE_CASE,
    )

    private data class InputDeviceBlock(
        val name: String,
        val bus: String,
        val handlers: String,
        val key: String,
    )

    /**
     * Returns true when the three accessibility liveness signals disagree:
     * our service's [connected] flag, the framework's [frameworkBound] list, and the
     * `enabled_accessibility_services` [secureSetting] (canonicalizing both `pkg/pkg.Cls`
     * and `pkg/.Cls` entries).
     */
    fun shouldCollectA11yDump(
        connected: Boolean,
        frameworkBound: Boolean,
        secureSetting: String?,
        ourComponent: String,
    ): Boolean {
        val target = canonicalComponent(ourComponent.trim())
        val listedInSecure = target.isNotEmpty() && !secureSetting.isNullOrBlank() && secureSetting
            .split(':')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .any { canonicalComponent(it) == target }
        return !(connected == frameworkBound && frameworkBound == listedInSecure)
    }

    /**
     * Filters `/proc/bus/input/devices` text down to key/steering/button devices, dropping
     * touchscreens, g-sensors, and zero-key blocks without a matching name or `kbd` handler.
     * Caps each formatted line at 220 chars and appends `"... (+N more)"` if more than
     * [maxDevices] entries matched.
     */
    fun filterInputDevices(
        raw: String,
        maxDevices: Int = DEFAULT_MAX_INPUT_DEVICES,
    ): List<String> {
        if (raw.isBlank()) return emptyList()
        val kept = parseInputBlocks(raw)
            .filter(::shouldKeepInputDevice)
            .map(::formatInputDevice)
        val limit = maxDevices.coerceAtLeast(0)
        return if (kept.size <= limit) {
            kept
        } else {
            kept.take(limit) + "... (+${kept.size - limit} more)"
        }
    }

    /** Parses `pidof` stdout into sorted, distinct positive PIDs. */
    fun parsePidofOutput(raw: String): List<Int> = raw
        .trim()
        .split(WHITESPACE_REGEX)
        .mapNotNull { it.toIntOrNull()?.takeIf { pid -> pid > 0 } }
        .distinct()
        .sorted()

    /** Formats the diagnostic header's process and memory summary line. */
    @Suppress("LongParameterList") // pure formatting signature matching DumpDiagnosticsTest
    fun formatProcessMemoryLine(
        myPid: Int,
        runningPids: List<Int>,
        totalPssKb: Int?,
        availMemMb: Long?,
        totalMemMb: Long?,
        lowMemory: Boolean?,
    ): String {
        val pids = buildList {
            runningPids.filterTo(this) { it > 0 }
            if (myPid > 0) add(myPid)
        }.distinct().sorted().ifEmpty { listOf(myPid) }
        val pssMb = totalPssKb?.takeIf { it >= 0 }?.div(KIB_PER_MIB)?.toString() ?: "?"
        val avail = availMemMb?.takeIf { it >= 0L }?.toString() ?: "?"
        val total = totalMemMb?.takeIf { it >= 0L }?.toString() ?: "?"
        val low = lowMemory?.toString() ?: "?"
        return "process: pid=$myPid running_pids=${pids.joinToString(",")} " +
            "multi_pid=${pids.size > 1} pss_mb=$pssMb ram_avail_mb=$avail/$total low_mem=$low"
    }

    /**
     * Extracts up to 16 `a11y: ` bookkeeping lines from `dumpsys accessibility` and up to 30
     * `am: ` lines from the `SteeringWheelKeyService` ServiceRecord in `dumpsys activity services`.
     */
    fun filterA11yDumpsys(a11yDump: String, servicesDump: String): List<String> {
        val result = ArrayList<String>()
        a11yDump.lineSequence()
            .filter { line ->
                line.contains("User state[") ||
                    line.contains("services:{") ||
                    line.contains("bydmate", ignoreCase = true) ||
                    line.contains("[timeout ")
            }
            .map { maskThirdPartyA11yPackages(it.trim()) }
            .filter { it.isNotEmpty() }
            .take(MAX_A11Y_LINES)
            .forEach { line ->
                result += "a11y: ${line.take(MAX_DUMPSYS_LINE_LENGTH)}"
            }

        val serviceLines = servicesDump.lines()
        val start = serviceLines.indexOfFirst { it.contains("SteeringWheelKeyService") }
        if (start < 0) {
            result += "am: (no ServiceRecord for SteeringWheelKeyService)"
            return result
        }

        serviceLines.asSequence()
            .drop(start)
            .mapIndexed { offset, line -> offset to line.trim() }
            .filter { (_, trimmed) -> trimmed.isNotEmpty() }
            .takeWhile { (offset, trimmed) -> offset == 0 || !trimmed.startsWith("* ServiceRecord{") }
            .take(MAX_AM_SERVICE_LINES)
            .forEach { (_, trimmed) ->
                result += "am: ${trimmed.take(MAX_DUMPSYS_LINE_LENGTH)}"
            }
        return result
    }

    /**
     * Reads up to [maxBytes] UTF-8 bytes directly from [path] without spawning a shell process.
     * Safe for procfs files whose `File.length()` reports 0. Returns null when unreadable.
     */
    fun readFileBounded(path: String, maxBytes: Int = MAX_INPUT_DEVICES_BYTES): String? =
        runCatching {
            val file = File(path)
            if (!file.canRead()) return null
            file.inputStream().use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(READ_BUFFER_BYTES)
                var remaining = maxBytes.coerceAtLeast(0)
                while (remaining > 0) {
                    val n = input.read(buf, 0, minOf(buf.size, remaining))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }
        }.getOrNull()

    private fun canonicalComponent(flattened: String): String {
        val sep = flattened.indexOf('/')
        if (sep < 0) return flattened
        val pkg = flattened.substring(0, sep)
        val cls = flattened.substring(sep + 1)
        val fqcn = if (cls.startsWith(".")) pkg + cls else cls
        return "$pkg/$fqcn"
    }

    private fun parseInputBlocks(raw: String): List<InputDeviceBlock> {
        val blocks = ArrayList<InputDeviceBlock>()
        var name = ""
        var bus = ""
        var handlers = ""
        var key = ""
        var hasData = false

        fun flush() {
            if (hasData) {
                blocks += InputDeviceBlock(name = name, bus = bus, handlers = handlers, key = key)
                name = ""
                bus = ""
                handlers = ""
                key = ""
                hasData = false
            }
        }

        raw.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                flush()
                return@forEach
            }
            if (trimmed.startsWith("I:") && hasData) flush()
            when {
                trimmed.startsWith("I:") -> {
                    bus = BUS_REGEX.find(trimmed)?.groupValues?.getOrNull(1).orEmpty()
                    hasData = true
                }
                trimmed.startsWith("N:") -> {
                    val idx = trimmed.indexOf("Name=")
                    if (idx >= 0) {
                        name = trimmed.substring(idx + "Name=".length).trim().removeSurrounding("\"")
                        hasData = true
                    }
                }
                trimmed.startsWith("H:") -> {
                    val idx = trimmed.indexOf("Handlers=")
                    if (idx >= 0) {
                        handlers = trimmed.substring(idx + "Handlers=".length).trim()
                        hasData = true
                    }
                }
                trimmed.startsWith("B:") -> {
                    val body = trimmed.removePrefix("B:").trim()
                    if (body.startsWith("KEY=")) {
                        key = body.removePrefix("KEY=").trim()
                        hasData = true
                    }
                }
            }
        }
        flush()
        return blocks
    }

    private fun shouldKeepInputDevice(block: InputDeviceBlock): Boolean {
        if (block.name.isNotEmpty() && NOISE_DEVICE_REGEX.containsMatchIn(block.name)) return false
        val hasKbdHandler = block.handlers
            .split(WHITESPACE_REGEX)
            .any { it.equals("kbd", ignoreCase = true) }
        val hasMatchingName = block.name.isNotEmpty() && MATCHING_NAME_REGEX.containsMatchIn(block.name)
        val hasNonZeroKey = block.key.any { it in '1'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        return hasKbdHandler || hasMatchingName || hasNonZeroKey
    }

    private fun formatInputDevice(block: InputDeviceBlock): String {
        val parts = buildList {
            add("name=\"${block.name}\"")
            if (block.bus.isNotEmpty()) add("bus=${block.bus}")
            if (block.handlers.isNotEmpty()) add("handlers=${block.handlers}")
            if (block.key.isNotEmpty()) add("key=${block.key}")
        }
        val line = parts.joinToString(" ")
        return if (line.length <= MAX_INPUT_LINE_LENGTH) {
            line
        } else {
            line.take(MAX_INPUT_LINE_LENGTH - 3) + "..."
        }
    }
}

private val A11Y_COMPONENT_REGEX = Regex("""([A-Za-z][A-Za-z0-9_.]*)/([A-Za-z0-9_.$]+)""")

private fun maskThirdPartyA11yPackages(line: String): String {
    if (!line.contains("services:{") && !line.contains("ComponentInfo{")) return line
    return A11Y_COMPONENT_REGEX.replace(line) { match ->
        val pkg = match.groupValues[1]
        if (isAllowedA11yPackage(pkg)) match.value else "<other>"
    }
}

private fun isAllowedA11yPackage(pkg: String): Boolean =
    pkg == "android" ||
        pkg.startsWith("android.") ||
        pkg.startsWith("com.bydmate.") ||
        pkg.startsWith("com.byd.") ||
        pkg.startsWith("com.android.")
