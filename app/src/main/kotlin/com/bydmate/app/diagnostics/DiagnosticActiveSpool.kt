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
    private data class Record(val event: RemoteDiagnosticEvent, val journal: Boolean) {
        val occurrenceKey = event.occurrenceKey()
    }
    private val active = File(directory, "active")
    private var records: MutableList<Record>? = null
    private var createdAt = 0L
    private var sessionClosing = false
    private var recentWindow = -1L
    private val recent = linkedSetOf<String>()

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
        if (group.isNotEmpty() && due(now)) {
            seal()
            if (group.isNotEmpty()) return false
            group = load()
        }
        val record = Record(event, journal)
        if (record.occurrenceKey != null && group.any { it.occurrenceKey == record.occurrenceKey }) return true
        if (event.coalescible && !journal) {
            val window = now / DiagnosticBatcher.INTERVAL_MS
            if (window != recentWindow) { recent.clear(); recentWindow = window }
            if (event.factKey() in recent || group.lastOrNull()?.event?.factKey() == event.factKey()) return true
        }
        val line = ((if (journal) "j" else "e") + event.json().toString() + "\n").toByteArray()
        val header = if (group.isEmpty()) "$now\n".toByteArray() else byteArrayOf()
        val offset = active.length()
        if (!queue.reserveSpool(offset + header.size + line.size)) return false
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
        if (group.isEmpty()) createdAt = now
        group.add(record)
        true
    }

    fun tick() = synchronized(queue) {
        if (!finishSeal() || !finishSession()) return
        val now = clock()
        if (load().isNotEmpty() && due(now)) seal()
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

    private fun due(now: Long): Boolean = active.length() >= DiagnosticBatcher.TARGET_BYTES ||
        now < createdAt || now - createdAt >= DiagnosticBatcher.INTERVAL_MS

    private fun seal() {
        val group = requireNotNull(records)
        val id = UUID.randomUUID().toString()
        val bytes = encodeDiagnosticBatch(id, createdAt, metadata(),
            group.filterNot { it.journal }.map { it.event }, group.filter { it.journal }.map { it.event },
            captureDropped(), queue.queueDropped, queue.storageFailures)
        check(bytes.size <= MAX_BATCH_BYTES)
        // At the peak the active prefix, seal, and queue copy coexist. They are one logical batch.
        if (!queue.reserveSpool(active.length() + 2L * bytes.size)) return
        atomicWrite(File(directory, "$id.sealed"), bytes)
        finishSeal()
    }

    /** Keep the seal until the active prefix is gone. The queue won't lease the body meanwhile. */
    private fun finishSeal(): Boolean {
        val staged = directory.listFiles().orEmpty().firstOrNull { it.extension == "sealed" } ?: return true
        val bytes = if (staged.length() <= MAX_BATCH_BYTES) staged.readBytes() else byteArrayOf()
        if (!RemoteDiagnosticEventParser.validBatch(bytes)) {
            Files.delete(staged.toPath())
            queue.recordStorageFailure()
            return true
        }
        val batch = JSONObject(bytes.decodeToString())
        if (staged.nameWithoutExtension != batch.getString("batchId")) {
            Files.delete(staged.toPath())
            queue.recordStorageFailure()
            return true
        }
        val expired = clock() - batch.getLong("createdAtMs") >= DiagnosticUploadQueue.TTL_MS
        if (!expired && !queue.commit(bytes)) return false
        Files.deleteIfExists(active.toPath())
        if (expired) queue.discardExpiredStage(staged.nameWithoutExtension)
        if (!expired) {
            records.orEmpty().filter { !it.journal && it.event.coalescible }.forEach {
                recent.add(it.event.factKey())
                if (recent.size > 1024) recent.remove(recent.first())
            }
        }
        records?.clear()
        Files.delete(staged.toPath())
        if (!expired) onCommitted()
        return true
    }

    private fun load(): MutableList<Record> {
        records?.let { return it }
        val group = mutableListOf<Record>()
        if (active.isFile) {
            RandomAccessFile(active, "rw").use { file ->
                val bytes = ByteArray(minOf(file.length(), MAX_BATCH_BYTES.toLong()).toInt())
                file.readFully(bytes)
                val lines = bytes.decodeToString().splitToSequence('\n').iterator()
                val headerLine = lines.next()
                val header = headerLine.toLongOrNull()?.takeIf { it in 0..MAX_SAFE_INTEGER }
                val expired = header != null && clock() - header >= DiagnosticUploadQueue.TTL_MS
                val validEnd = when {
                    expired -> { queue.recordDrop(); 0 }
                    header != null -> {
                        createdAt = header
                        loadRecords(lines, group, headerLine.length + 1)
                    }
                    else -> 0
                }
                if (validEnd.toLong() != file.length()) {
                    file.setLength(validEnd.toLong())
                    file.fd.sync()
                    if (!expired) queue.recordStorageFailure()
                }
            }
        }
        records = group
        return group
    }

    private fun loadRecords(lines: Iterator<String>, group: MutableList<Record>, headerBytes: Int): Int {
        var validEnd = headerBytes
        while (lines.hasNext()) {
            val line = lines.next()
            // A final record without a newline was never fully appended.
            if (!lines.hasNext() || (line.firstOrNull() != 'e' && line.firstOrNull() != 'j')) break
            val event = RemoteDiagnosticEventParser.parse(line.substring(1)) ?: break
            group.add(Record(event, line[0] == 'j'))
            validEnd += line.toByteArray().size + 1
        }
        return if (group.isEmpty()) 0 else validEnd
    }

    companion object { const val DIRECTORY = "diagnostic-active" }
}

private fun RemoteDiagnosticEvent.occurrenceKey(): String? = occurrenceId?.let { id ->
    val value = json()
    val phase = if (value.optString("outcome") == "started") "started" else "terminal"
    "${value.getString("type")}:$id:$phase"
}
