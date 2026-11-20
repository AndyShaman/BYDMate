package com.bydmate.app.diagnostics

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.UUID

/** Accessed only by the app capture writer. Each acknowledged record has reached fd.sync(). */
internal class DiagnosticActiveSpool(
    private val directory: File,
    private val queue: DiagnosticUploadQueue,
    private val metadata: () -> Pair<JSONObject, JSONObject> = ::defaultDiagnosticMetadata,
    private val clock: () -> Long = System::currentTimeMillis,
    private val captureDropped: () -> Long = { 0 },
    private val onCommitted: () -> Unit = {},
) {
    private val active = File(directory, "active")
    private var records: MutableList<SpoolRecord>? = null
    private var createdAt = 0L
    private var sessionClosing = false
    private val recent = SpoolRecentFacts()

    /** On app startup the timer continues from the persisted group creation time. */
    fun recover() = synchronized(queue) {
        directory.listFiles().orEmpty().filter { it.extension == "tmp" }.forEach { Files.delete(it.toPath()) }
        if (finishSeal()) load()
        Unit
    }

    fun append(event: RemoteDiagnosticEvent, journal: Boolean = false): Boolean = synchronized(queue) {
        if (!finishSeal() || !finishSession()) return false
        val now = bounded(clock())
        var group = load()
        if (group.isNotEmpty() && spoolDue(now, createdAt, active.length())) {
            seal()
            if (group.isNotEmpty()) return false
            group = load()
        }
        val record = SpoolRecord(event, journal)
        if (record.occurrenceKey != null && group.any { it.occurrenceKey == record.occurrenceKey }) return true
        if (recent.matches(record, group.lastOrNull(), now)) return true
        val line = ((if (journal) "j" else "e") + event.json().toString() + "\n").toByteArray()
        val header = if (group.isEmpty()) "$now\n".toByteArray() else byteArrayOf()
        val offset = active.length()
        if (!queue.capacity.reserveSpool(offset + header.size + line.size)) return false
        syncRecord(header, line, offset)
        if (group.isEmpty()) createdAt = now
        group.add(record)
        true
    }

    fun tick() = synchronized(queue) {
        if (!finishSeal() || !finishSession()) return
        val now = clock()
        if (load().isNotEmpty() && spoolDue(now, createdAt, active.length())) seal()
    }

    fun flush() = synchronized(queue) {
        if (finishSeal() && finishSession() && load().isNotEmpty()) seal()
    }

    fun closeSession() = synchronized(queue) {
        sessionClosing = true
        if (finishSeal()) finishSession()
        Unit
    }

    private fun finishSession(): Boolean {
        if (!sessionClosing) return true
        if (load().isNotEmpty()) seal()
        if (load().isNotEmpty()) return false
        recent.clear()
        sessionClosing = false
        return true
    }

    private fun syncRecord(header: ByteArray, line: ByteArray, offset: Long) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("diagnostic spool unavailable")
        RandomAccessFile(active, "rw").use { file ->
            try {
                file.seek(offset)
                file.write(header)
                file.write(line)
                file.fd.sync()
            } catch (error: IOException) {
                records = null
                // A complete but unacknowledged record may survive if rollback itself fails.
                runCatching { file.setLength(offset); file.fd.sync() }
                throw error
            }
        }
    }

    private fun seal() {
        val group = requireNotNull(records)
        val id = UUID.randomUUID().toString()
        val environment = metadata()
        val events = DiagnosticBatchEvents(group.filterNot { it.journal }.map { it.event }, group.filter { it.journal }.map { it.event })
        val counters = DiagnosticBatchCounters(captureDropped(), queue.queueDropped, queue.storageFailures)
        val bytes = encodeDiagnosticBatch(id, createdAt, environment, events, counters)
        check(bytes.size <= MAX_BATCH_BYTES)
        // At the peak the active prefix, seal, and queue copy coexist. They are one logical batch.
        if (!queue.capacity.reserveSpool(active.length() + 2L * bytes.size)) return
        atomicWrite(File(directory, "$id.sealed"), bytes)
        finishSeal()
    }

    /** Keep the seal until the active prefix is gone. The queue won't lease the body meanwhile. */
    private fun finishSeal(): Boolean {
        val staged = directory.listFiles().orEmpty().firstOrNull { it.extension == "sealed" } ?: return true
        val bytes = if (staged.length() <= MAX_BATCH_BYTES) staged.readBytes() else byteArrayOf()
        if (!RemoteDiagnosticEventParser.validBatch(bytes)) {
            Files.delete(staged.toPath())
            queue.capacity.recordStorageFailure()
            return true
        }
        val batch = JSONObject(bytes.decodeToString())
        if (staged.nameWithoutExtension != batch.getString("batchId")) {
            Files.delete(staged.toPath())
            queue.capacity.recordStorageFailure()
            return true
        }
        val expired = clock() - batch.getLong("createdAtMs") >= DiagnosticUploadQueue.TTL_MS
        if (!expired && !queue.commit(bytes)) return false
        Files.deleteIfExists(active.toPath())
        if (expired) queue.capacity.discardExpiredStage(staged.nameWithoutExtension)
        if (!expired) recent.remember(records.orEmpty())
        records?.clear()
        Files.delete(staged.toPath())
        if (!expired) onCommitted()
        return true
    }

    private fun load(): MutableList<SpoolRecord> {
        records?.let { return it }
        val group = mutableListOf<SpoolRecord>()
        if (active.isFile) {
            RandomAccessFile(active, "rw").use { file ->
                recoverActiveRecords(file, group, clock, queue) { createdAt = it }
            }
        }
        records = group
        return group
    }

    companion object { const val DIRECTORY = "diagnostic-active" }
}

private data class SpoolRecord(val event: RemoteDiagnosticEvent, val journal: Boolean) {
    val occurrenceKey = event.occurrenceKey()
}

private class SpoolRecentFacts {
    private var recentWindow = -1L
    private val keys = linkedSetOf<String>()

    fun matches(record: SpoolRecord, previous: SpoolRecord?, now: Long): Boolean {
        if (!record.event.coalescible || record.journal) return false
        val window = now / DiagnosticBatcher.INTERVAL_MS
        if (window != recentWindow) {
            keys.clear()
            recentWindow = window
        }
        val key = record.event.factKey()
        return key in keys || previous?.event?.factKey() == key
    }

    fun remember(records: List<SpoolRecord>) {
        records.filter { !it.journal && it.event.coalescible }.forEach {
            keys.add(it.event.factKey())
            if (keys.size > 1024) keys.remove(keys.first())
        }
    }

    fun clear() = keys.clear()
}

private fun spoolDue(now: Long, createdAt: Long, bytes: Long): Boolean =
    bytes >= DiagnosticBatcher.TARGET_BYTES || now < createdAt || now - createdAt >= DiagnosticBatcher.INTERVAL_MS

private fun recoverActiveRecords(
    file: RandomAccessFile,
    group: MutableList<SpoolRecord>,
    clock: () -> Long,
    queue: DiagnosticUploadQueue,
    onHeader: (Long) -> Unit,
) {
    val bytes = ByteArray(minOf(file.length(), MAX_BATCH_BYTES.toLong()).toInt())
    file.readFully(bytes)
    val lines = bytes.decodeToString().splitToSequence('\n').iterator()
    val headerLine = lines.next()
    val header = headerLine.toLongOrNull()?.takeIf { it in 0..MAX_SAFE_INTEGER }
    val expired = header != null && clock() - header >= DiagnosticUploadQueue.TTL_MS
    val validEnd = when {
        expired -> { queue.capacity.recordDrop(); 0 }
        header != null -> {
            onHeader(header)
            loadRecords(lines, group, headerLine.length + 1)
        }
        else -> 0
    }
    if (validEnd.toLong() != file.length()) {
        file.setLength(validEnd.toLong())
        file.fd.sync()
        if (!expired) queue.capacity.recordStorageFailure()
    }
}

private fun loadRecords(lines: Iterator<String>, group: MutableList<SpoolRecord>, headerBytes: Int): Int {
    var validEnd = headerBytes
    while (lines.hasNext()) {
        val line = lines.next()
        // A final record without a newline was never fully appended.
        val record = (if (lines.hasNext()) decodeSpoolRecord(line) else null) ?: break
        group.add(record)
        validEnd += line.toByteArray().size + 1
    }
    return if (group.isEmpty()) 0 else validEnd
}

private fun decodeSpoolRecord(line: String): SpoolRecord? {
    val kind = line.firstOrNull()
    if (kind != 'e' && kind != 'j') return null
    val event = RemoteDiagnosticEventParser.parse(line.substring(1)) ?: return null
    return SpoolRecord(event, journal = kind == 'j')
}

private fun RemoteDiagnosticEvent.occurrenceKey(): String? = occurrenceId?.let { id ->
    val value = json()
    val phase = if (value.optString("outcome") == "started") "started" else "terminal"
    "${value.getString("type")}:$id:$phase"
}
