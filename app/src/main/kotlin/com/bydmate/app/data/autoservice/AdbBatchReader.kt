package com.bydmate.app.data.autoservice

import com.bydmate.app.data.vehicle.BatchReadItem

/**
 * Optional batched-ADB capability implemented by [AutoserviceClientImpl] so [NativeParsReader]
 * can fetch 95+ fids in 4-5 shell calls instead of 95+ separate ADB execs when the helper daemon
 * is unavailable, without breaking existing strict mock tests of [AutoserviceClient].
 */
interface BatchCapableAutoservice {
    suspend fun readBatch(items: List<BatchReadItem>): List<Pair<Int, Int>>?
}

/**
 * Packs multiple `service call autoservice` reads into chunked single-shell ADB commands separated
 * by `@index` markers, cutting per-tick ADB process/stream forks by ~20x on daemon-less head units.
 */
internal object AdbBatchReader {

    /** Commands per single shell invocation (keeps command line well under ARG_MAX and output small). */
    const val CHUNK_SIZE = 24
    private const val MARKER_PREFIX = "@BM:"
    private val PARCEL_REGEX = Regex("""Parcel\(\s*00000000\s+([0-9a-fA-F]{8})""")

    suspend fun readBatch(
        adb: AdbOnDeviceClient,
        items: List<BatchReadItem>,
    ): List<Pair<Int, Int>>? {
        if (items.isEmpty()) return emptyList()
        val out = ArrayList<Pair<Int, Int>>(items.size)
        var offset = 0
        while (offset < items.size) {
            val end = minOf(offset + CHUNK_SIZE, items.size)
            val chunk = items.subList(offset, end)
            val raw = adb.execAutoserviceReadBatch(chunk) ?: return null
            // A broken/truncated shell reply with zero Parcel lines must not pose as valid reads;
            // returning null lets NativeParsReader fall back cleanly to per-fid reads.
            if (!raw.contains("Parcel(")) return null
            out.addAll(parseChunk(raw, chunk.size))
            offset = end
        }
        if (out.none { it.first == 0 }) return null
        return out
    }

    internal fun buildCommand(chunk: List<BatchReadItem>): String = buildString(chunk.size * 64) {
        chunk.forEachIndexed { idx, item ->
            if (idx > 0) append("; ")
            append("echo ").append(MARKER_PREFIX).append(idx)
            append("; service call autoservice ").append(item.tx)
            append(" i32 ").append(item.dev)
            append(" i32 ").append(item.fid)
        }
    }

    internal fun parseChunk(raw: String, expectedCount: Int): List<Pair<Int, Int>> {
        val results = MutableList(expectedCount) { -1 to 0 }
        var currentIndex = -1
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith(MARKER_PREFIX)) {
                val parsed = trimmed.removePrefix(MARKER_PREFIX).toIntOrNull()
                currentIndex = if (parsed != null && parsed in 0 until expectedCount) parsed else -1
            } else if (currentIndex >= 0 && results[currentIndex].first != 0) {
                parseParcelWord(trimmed)?.let { results[currentIndex] = 0 to it }
            }
        }
        return results
    }

    private fun parseParcelWord(line: String): Int? {
        val match = PARCEL_REGEX.find(line) ?: return null
        return runCatching { match.groupValues[1].toLong(16).toInt() }.getOrNull()
    }
}
