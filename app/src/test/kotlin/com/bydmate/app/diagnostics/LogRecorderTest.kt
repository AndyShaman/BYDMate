package com.bydmate.app.diagnostics

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class LogRecorderTest {

    /** Stdout of a logcat that keeps running: EOF only once the process is destroyed. */
    private class OpenStream : InputStream() {
        private val closed = CountDownLatch(1)

        override fun read(): Int {
            closed.await()
            return -1
        }

        override fun close() {
            closed.countDown()
        }
    }

    private class FakeProcess(
        val args: Array<String>,
        private val stdout: InputStream,
    ) : Process() {
        @Volatile
        var destroyed = false
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() {
            destroyed = true
            runCatching { stdout.close() }
        }
    }

    private val spawned = CopyOnWriteArrayList<Array<String>>()
    private val processes = CopyOnWriteArrayList<FakeProcess>()

    /** The recording processes (every spawn is one since the start stopped clearing the buffer). */
    private val recordings: List<FakeProcess>
        get() = processes.filter { it.args.size > 2 }

    private fun recorder(
        autoStopMs: Long = 2 * 60 * 60 * 1000L,
        maxSizeBytes: Long = 50 * 1024 * 1024L,
        endSnapshot: EndSnapshotSource? = null,
        stdout: () -> InputStream = { OpenStream() },
    ): LogRecorder = LogRecorder(
        ApplicationProvider.getApplicationContext<Context>(),
        autoStopMs,
        maxSizeBytes,
        endSnapshot,
    ) { args ->
        spawned += args
        val stream = if (args.size > 2) stdout() else ByteArrayInputStream(ByteArray(0))
        FakeProcess(args, stream).also { processes += it }
    }

    private suspend fun LogRecorder.startWithHeader(header: String = "header\n") =
        start { file: File -> file.writeText(header) }

    /**
     * Waits on real time: the recorder pipes and tears down on its own IO scope,
     * which the test scheduler's virtual time does not drive.
     */
    private suspend fun LogRecorder.awaitStopped(): LogRecorder.State =
        withContext(Dispatchers.Default) {
            withTimeout(10_000) { state.first { !it.isRecording && it.lastStopped != null } }
        }

    @Test
    fun `start writes the header and spawns one logcat`() = runTest {
        val recorder = recorder()

        val result = recorder.startWithHeader()

        assertTrue(result is LogRecorder.StartResult.Started)
        val file = (result as LogRecorder.StartResult.Started).file
        assertTrue(file.readText().startsWith("header"))
        // The recording process alone: the buffer is no longer cleared first.
        assertEquals(1, spawned.size)
        assertTrue(spawned[0].contains("BootReceiver:*"))
        // #180: the "decode rejected" line lives on this tag.
        assertTrue(spawned[0].contains("NativeParsReader:*"))
        // Voice speed wave: TTS source + synth time, LLM retries, token usage lines.
        assertTrue(spawned[0].contains("TtsRouter:*"))
        assertTrue(spawned[0].contains("LlmAgentBackend:*"))
        assertTrue(spawned[0].contains("OpenRouterClient:*"))
        assertTrue(spawned[0].contains("HttpPrewarm:*"))
        // Log audit 2026-10-06: a sample of the tags that wrote only to logcat.
        assertTrue(spawned[0].contains("NavA11yExtractor:*"))
        assertTrue(spawned[0].contains("MediaSessionGrant:*"))
        // #327/#341: stock climate seat writes seen through the framework tags; the flooding
        // AbsBYDAutoDevice tag stays out.
        assertTrue(spawned[0].contains("BYDAutoSettingDevice:*"))
        assertTrue(spawned[0].contains("AbsBYDAutoSettingListener:*"))
        assertTrue(spawned[0].contains("BYDAutoAcDevice:*"))
        assertFalse(spawned[0].contains("AbsBYDAutoDevice:*"))
        // Battery cell stream and auto-capture diagnostics.
        assertTrue(spawned[0].contains("CellStream:*"))
        assertTrue(spawned[0].contains("CellSnapshots:*"))

        val state = recorder.state.value
        assertTrue(state.isRecording)
        assertEquals(file.absolutePath, state.filePath)
        assertTrue(state.startedAtMs > 0L)

        recorder.stop()
    }

    @Test
    fun `second start while recording is a no-op`() = runTest {
        val recorder = recorder()
        val first = recorder.startWithHeader()
        val firstPath = recorder.state.value.filePath

        val second = recorder.startWithHeader("overwritten\n")

        assertEquals(LogRecorder.StartResult.AlreadyRecording, second)
        // No second logcat.
        assertEquals(1, spawned.size)
        assertEquals(1, recordings.size)
        assertEquals(firstPath, recorder.state.value.filePath)
        assertTrue((first as LogRecorder.StartResult.Started).file.readText().startsWith("header"))

        recorder.stop()
    }

    @Test
    fun `stop kills the process and resets the state`() = runTest {
        val recorder = recorder()
        val started = recorder.startWithHeader() as LogRecorder.StartResult.Started

        val stopped = recorder.stop()

        assertNotNull(stopped)
        assertEquals(started.file.absolutePath, stopped!!.path)
        assertTrue(recordings.single().destroyed)
        val state = recorder.state.value
        assertFalse(state.isRecording)
        assertNull(state.filePath)
        assertEquals(stopped, state.lastStopped)
    }

    @Test
    fun `stop without a recording reports nothing`() = runTest {
        assertNull(recorder().stop())
    }

    @Test
    fun `a later observer sees the running recording`() = runTest {
        val recorder = recorder()
        recorder.startWithHeader()

        // What a freshly created ViewModel gets when it subscribes: the running
        // recording, not a default "not recording" state.
        val observed = recorder.state.value
        assertTrue(observed.isRecording)
        assertNotNull(observed.filePath)

        recorder.stop()
        assertFalse(recorder.state.value.isRecording)
    }

    @Test
    fun `start after stop records into a new file`() = runTest {
        val recorder = recorder()
        recorder.startWithHeader()
        recorder.stop()

        val restarted = recorder.startWithHeader()

        assertTrue(restarted is LogRecorder.StartResult.Started)
        assertEquals(2, spawned.size)
        assertTrue(recorder.state.value.isRecording)

        recorder.stop()
    }

    @Test
    fun `logcat dying on its own stops the recording and reports the file`() = runTest {
        // Stdout at EOF right away: the process is gone, the recorder must not stay
        // "recording" forever.
        val recorder = recorder(stdout = { ByteArrayInputStream(ByteArray(0)) })
        val started = recorder.startWithHeader() as LogRecorder.StartResult.Started

        val state = recorder.awaitStopped()

        assertFalse(state.isRecording)
        assertNull(state.filePath)
        assertEquals(started.file.absolutePath, state.lastStopped!!.path)
        assertTrue(recordings.single().destroyed)
        // The recorder is free again.
        assertTrue(recorder.startWithHeader() is LogRecorder.StartResult.Started)
        recorder.stop()
    }

    @Test
    fun `size limit stops the recording and kills logcat`() = runTest {
        val line = "x".repeat(200)
        val recorder = recorder(
            maxSizeBytes = 2048L,
            stdout = { ByteArrayInputStream((line + "\n").repeat(500).toByteArray()) },
        )
        val started = recorder.startWithHeader() as LogRecorder.StartResult.Started

        val state = recorder.awaitStopped()

        val text = started.file.readText()
        assertTrue(text.contains("LOG STOPPED: file size limit reached"))
        // Stopped at the limit, not after draining all 100 KB of input.
        assertTrue(started.file.length() < 10 * 1024)
        assertTrue(recordings.single().destroyed)
        assertFalse(state.isRecording)
        assertEquals(started.file.absolutePath, state.lastStopped!!.path)
    }

    @Test
    fun `size limit counts the bytes of Cyrillic lines, not their chars`() = runTest {
        val line = "ж".repeat(100) // 200 bytes in UTF-8
        val limit = 128 * 1024L
        val recorder = recorder(
            maxSizeBytes = limit,
            stdout = { ByteArrayInputStream((line + "\n").repeat(3000).toByteArray()) },
        )
        val started = recorder.startWithHeader() as LogRecorder.StartResult.Started

        recorder.awaitStopped()

        assertTrue(started.file.readText().contains("LOG STOPPED: file size limit reached"))
        // At most one batch past the limit; counting chars would let it reach twice the limit.
        val batch = PipeFlushPolicy.MAX_LINES * (line.toByteArray().size + 1)
        assertTrue("length=${started.file.length()}", started.file.length() < limit + batch + 1024)
    }

    /** Stdout that hands out [chunks] one read at a time, calling [beforeNext] before each but the
     *  first: a quiet logcat whose lines only the idle flusher pushes to the file. */
    private class SparseStream(private val chunks: List<ByteArray>, private val beforeNext: () -> Unit) : InputStream() {
        private var index = 0
        private var pos = 0

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (index >= chunks.size) return -1
            if (pos == 0 && index > 0) beforeNext()
            val chunk = chunks[index]
            val n = minOf(len, chunk.size - pos)
            System.arraycopy(chunk, pos, b, off, n)
            pos += n
            if (pos == chunk.size) { index++; pos = 0 }
            return n
        }
    }

    @Test
    fun `size limit counts the bytes of Cyrillic lines flushed by the idle flusher`() = runTest {
        val line = "ж".repeat(1000) // 2000 bytes in UTF-8
        val burst = ((line + "\n").repeat(2)).toByteArray() // well below a batch: only the idle flush writes it
        val limit = 8 * 1024L
        // The next burst comes only once the idle flusher has written the previous one (the file
        // grew), so two bursts never reach the file in one flush. Three bursts cross the limit.
        val file = AtomicReference<File>()
        val flushedLength = AtomicLong()
        val flushMissed = AtomicBoolean()
        val awaitIdleFlush = {
            val f = file.get()
            val deadline = System.currentTimeMillis() + 10_000
            while (f.length() <= flushedLength.get() && System.currentTimeMillis() < deadline) Thread.sleep(10)
            if (f.length() <= flushedLength.get()) flushMissed.set(true)
            flushedLength.set(f.length())
        }
        val recorder = recorder(
            maxSizeBytes = limit,
            stdout = { SparseStream(List(3) { burst }, awaitIdleFlush) },
        )
        val started = recorder.start { f: File ->
            f.writeText("header\n")
            flushedLength.set(f.length())
            file.set(f)
        } as LogRecorder.StartResult.Started

        withContext(Dispatchers.Default) {
            withTimeout(30_000) { recorder.state.first { !it.isRecording && it.lastStopped != null } }
        }

        assertFalse("the idle flusher wrote nothing within 10 s", flushMissed.get())
        assertTrue(started.file.readText().contains("LOG STOPPED: file size limit reached"))
        // At most one burst past the limit; counting chars would let it reach twice the limit.
        assertTrue("length=${started.file.length()}", started.file.length() < limit + burst.size + 1024)
    }

    @Test
    fun `auto stop fires at the deadline`() = runTest {
        val recorder = recorder(autoStopMs = 50L)
        val started = recorder.startWithHeader() as LogRecorder.StartResult.Started

        val state = recorder.awaitStopped()

        assertTrue(recordings.single().destroyed)
        assertFalse(state.isRecording)
        assertEquals(started.file.absolutePath, state.lastStopped!!.path)
    }

    @Test
    fun `a failed start leaves the recorder free`() = runTest {
        val recorder = recorder()

        val failed = recorder.start { throw IllegalStateException("no disk") }

        assertTrue(failed is LogRecorder.StartResult.Failed)
        assertFalse(recorder.state.value.isRecording)
        assertTrue(recordings.all { it.destroyed })

        assertTrue(recorder.startWithHeader() is LogRecorder.StartResult.Started)
        recorder.stop()
    }

    @Test
    fun `stop racing a start leaves no orphan logcat`() = runTest {
        val recorder = recorder()

        val starter = launch(Dispatchers.IO) { recorder.startWithHeader() }
        recorder.stop()
        starter.join()

        // Whoever won the lock, there is at most one recording and stopping it once
        // more leaves nothing alive.
        recorder.stop()
        assertTrue(recordings.size <= 1)
        assertTrue(recordings.all { it.destroyed })
        assertFalse(recorder.state.value.isRecording)

        // And the recorder still starts afterwards.
        assertTrue(recorder.startWithHeader() is LogRecorder.StartResult.Started)
        assertTrue(recorder.state.value.isRecording)
        recorder.stop()
    }

    private fun pendingPrefs() = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("log_recorder", Context.MODE_PRIVATE)

    @Test
    fun `start remembers the pending recording and stop forgets it`() = runTest {
        val recorder = recorder()
        val started = recorder.startWithHeader() as LogRecorder.StartResult.Started

        val prefs = pendingPrefs()
        assertEquals(started.file.absolutePath, prefs.getString("file_path", null))
        assertEquals(recorder.state.value.startedAtMs, prefs.getLong("started_at_ms", 0L))

        recorder.stop()

        assertNull(prefs.getString("file_path", null))
        assertEquals(0L, prefs.getLong("started_at_ms", 0L))
    }

    @Test
    fun `resume appends to the same file without clearing the buffer`() = runTest {
        val file = File.createTempFile("bydmate_logs_", ".txt")
        file.writeText("header\nold line\n")
        val startedAtMs = System.currentTimeMillis() - 60_000L
        pendingPrefs().edit()
            .putString("file_path", file.absolutePath)
            .putLong("started_at_ms", startedAtMs)
            .apply()
        // A recorder of a fresh process: nothing running, only the prefs left behind.
        val recorder = recorder()

        assertTrue(recorder.resumeIfPending())

        // Exactly one spawn, and it is the recording itself: no `logcat -c`.
        assertEquals(1, spawned.size)
        assertTrue(spawned[0].contains("BootReceiver:*"))
        val text = file.readText()
        assertTrue(text.startsWith("header"))
        assertTrue(text.contains("=== LOG RESUMED after app restart at "))
        assertTrue(text.contains("uptime "))
        val state = recorder.state.value
        assertTrue(state.isRecording)
        assertEquals(file.absolutePath, state.filePath)
        assertEquals(startedAtMs, state.startedAtMs)

        recorder.stop()
        file.delete()
    }

    @Test
    fun `resume past the auto stop window does nothing`() = runTest {
        val file = File.createTempFile("bydmate_logs_", ".txt")
        file.writeText("header\n")
        pendingPrefs().edit()
            .putString("file_path", file.absolutePath)
            .putLong("started_at_ms", System.currentTimeMillis() - 3 * 60 * 60 * 1000L)
            .apply()
        val recorder = recorder()

        assertFalse(recorder.resumeIfPending())

        assertTrue(spawned.isEmpty())
        assertFalse(recorder.state.value.isRecording)
        assertEquals("header\n", file.readText())
        assertNull(pendingPrefs().getString("file_path", null))
        file.delete()
    }

    @Test
    fun `a not yet mounted file keeps the pending recording for the next attempt`() = runTest {
        val file = File.createTempFile("bydmate_logs_", ".txt")
        val startedAtMs = System.currentTimeMillis() - 60_000L
        pendingPrefs().edit()
            .putString("file_path", file.absolutePath)
            .putLong("started_at_ms", startedAtMs)
            .apply()
        // Storage still unmounted: the file the prefs point at is not there yet.
        assertTrue(file.delete())
        val recorder = recorder()

        assertFalse(recorder.resumeIfPending())

        assertTrue(spawned.isEmpty())
        assertEquals(file.absolutePath, pendingPrefs().getString("file_path", null))
        assertEquals(startedAtMs, pendingPrefs().getLong("started_at_ms", 0L))

        // Storage came up; the retry picks the same recording back up.
        file.writeText("header\nold line\n")

        assertTrue(recorder.resumeIfPending())

        assertEquals(1, spawned.size)
        assertTrue(file.readText().contains("=== LOG RESUMED after app restart at "))
        val state = recorder.state.value
        assertTrue(state.isRecording)
        assertEquals(startedAtMs, state.startedAtMs)

        recorder.stop()
        file.delete()
    }

    @Test
    fun `a resumed logcat dying at once keeps the pending recording`() = runTest {
        val file = File.createTempFile("bydmate_logs_", ".txt")
        file.writeText("header\n")
        val startedAtMs = System.currentTimeMillis() - 60_000L
        pendingPrefs().edit()
            .putString("file_path", file.absolutePath)
            .putLong("started_at_ms", startedAtMs)
            .apply()
        // What READ_LOGS missing looks like: logcat starts and is at EOF right away.
        var stdoutAtEof = true
        val recorder = recorder(
            stdout = {
                if (stdoutAtEof) ByteArrayInputStream(ByteArray(0)) else OpenStream()
            },
        )

        assertTrue(recorder.resumeIfPending())
        recorder.awaitStopped()

        assertFalse(recorder.state.value.isRecording)
        assertEquals(file.absolutePath, pendingPrefs().getString("file_path", null))
        assertEquals(startedAtMs, pendingPrefs().getLong("started_at_ms", 0L))

        // The grant landed: the next attempt resumes the very same recording.
        stdoutAtEof = false

        assertTrue(recorder.resumeIfPending())

        assertEquals(file.absolutePath, recorder.state.value.filePath)
        assertEquals(startedAtMs, recorder.state.value.startedAtMs)
        assertEquals(2, file.readText().split("=== LOG RESUMED").size - 1)

        recorder.stop()
        file.delete()
    }

    @Test
    fun `only a recording that ends for good is reported finished`() = runTest {
        // A logcat dying on its own keeps the pending record: the recording may still resume.
        val died = recorder(stdout = { ByteArrayInputStream(ByteArray(0)) })
        died.startWithHeader()
        assertFalse(died.awaitStopped().lastStopped!!.finished)
        died.stop()

        val stopped = recorder()
        stopped.startWithHeader()
        assertTrue(stopped.stop()!!.finished)
        assertTrue(stopped.state.value.lastStopped!!.finished)
    }

    @Test
    fun `the size limit forgets the pending recording`() = runTest {
        val line = "x".repeat(200)
        val recorder = recorder(
            maxSizeBytes = 2048L,
            stdout = { ByteArrayInputStream((line + "\n").repeat(500).toByteArray()) },
        )
        recorder.startWithHeader()

        recorder.awaitStopped()

        assertNull(pendingPrefs().getString("file_path", null))
        assertEquals(0L, pendingPrefs().getLong("started_at_ms", 0L))
    }

    @Test
    fun `stop after a dead pipe cancels the pending resume`() = runTest {
        val file = File.createTempFile("bydmate_logs_", ".txt")
        file.writeText("header\n")
        pendingPrefs().edit()
            .putString("file_path", file.absolutePath)
            .putLong("started_at_ms", System.currentTimeMillis() - 60_000L)
            .apply()
        val recorder = recorder(stdout = { ByteArrayInputStream(ByteArray(0)) })

        assertTrue(recorder.resumeIfPending())
        recorder.awaitStopped()

        // The pipe died on its own, so the recording is still pending a retry.
        assertFalse(recorder.state.value.isRecording)
        assertEquals(file.absolutePath, pendingPrefs().getString("file_path", null))

        // The user pressed stop in between: nothing left to stop, nothing left to resume.
        assertNull(recorder.stop())
        assertNull(pendingPrefs().getString("file_path", null))

        val spawnsBeforeResume = spawned.size
        assertFalse(recorder.resumeIfPending())
        assertEquals(spawnsBeforeResume, spawned.size)

        file.delete()
    }

    @Test
    fun `resume while recording is a no-op`() = runTest {
        val recorder = recorder()
        val started = recorder.startWithHeader() as LogRecorder.StartResult.Started
        val running = recorder.state.value

        assertFalse(recorder.resumeIfPending())

        // Still the same session: no extra logcat, no resume marker in the file.
        assertEquals(1, spawned.size)
        assertEquals(1, recordings.size)
        assertEquals(running, recorder.state.value)
        assertFalse(started.file.readText().contains("LOG RESUMED"))

        recorder.stop()
    }

    @Test
    fun `a fresh start replays the buffer from 15 minutes back instead of clearing it`() {
        val now = java.util.Calendar.getInstance().apply { set(2026, 9, 6, 12, 30, 15); set(java.util.Calendar.MILLISECOND, 250) }
        val args = LogRecorder.startArgs(now.timeInMillis)

        assertEquals(listOf("logcat", "-v", "time", "-T", "10-06 12:15:15.250", "-s", "BootReceiver:*"), args.take(7))
        assertFalse(args.contains("-c"))
    }

    @Test
    fun `foreign ActivityManager lines never reach the file`() = runTest {
        val lines = listOf(
            "10-05 15:56:25.574 W/ActivityManager( 1116): Unable to start service Intent { act=com.byd.autovoice.ttsshow }",
            "10-05 15:56:25.600 I/ActivityManager( 1116): Force stopping com.bydmate.app appid=10099 user=0",
            "10-05 15:56:25.700 I/HudPushLoop( 4321): frame sent",
        )
        val recorder = recorder(stdout = { ByteArrayInputStream(lines.joinToString("\n", postfix = "\n").toByteArray()) })
        val started = recorder.startWithHeader() as LogRecorder.StartResult.Started

        recorder.awaitStopped()

        val text = started.file.readText()
        assertFalse(text.contains("autovoice"))
        assertTrue(text.contains("Force stopping com.bydmate.app"))
        assertTrue(text.contains("frame sent"))
    }

    @Test
    fun `stop closes the file with the end snapshot after the recorded lines`() = runTest {
        var since = 0L
        val recorder = recorder(
            endSnapshot = { sinceMs -> since = sinceMs; listOf("hud: frames_sent=42") },
            stdout = { ByteArrayInputStream("10-05 15:56:25.700 I/HudPushLoop( 4321): frame sent\n".toByteArray()) },
        )
        // A pipe at EOF stops on its own and keeps the recording pending: no end section yet.
        val started = recorder.startWithHeader() as LogRecorder.StartResult.Started
        recorder.awaitStopped()
        assertFalse(started.file.readText().contains("--- end snapshot ---"))

        val open = recorder(endSnapshot = { sinceMs -> since = sinceMs; listOf("hud: frames_sent=42") })
        val second = open.startWithHeader() as LogRecorder.StartResult.Started
        open.stop()

        val text = second.file.readText()
        assertTrue(text.endsWith("--- end snapshot ---\nhud: frames_sent=42\n"))
        assertEquals(open.state.value.lastStopped!!.path, second.file.absolutePath)
        assertTrue(since > 0L)
    }

    @Test
    fun `the size limit also closes the file with the end snapshot`() = runTest {
        val line = "x".repeat(200)
        val recorder = recorder(
            maxSizeBytes = 2048L,
            endSnapshot = { listOf("end") },
            stdout = { ByteArrayInputStream((line + "\n").repeat(500).toByteArray()) },
        )
        val started = recorder.startWithHeader() as LogRecorder.StartResult.Started

        recorder.awaitStopped()

        val text = started.file.readText()
        assertTrue(text.indexOf("LOG STOPPED") < text.indexOf("--- end snapshot ---"))
        assertTrue(text.endsWith("--- end snapshot ---\nend\n"))
    }

    @Test
    fun `a failing end snapshot still leaves a closed file`() = runTest {
        val recorder = recorder(endSnapshot = { throw IllegalStateException("boom") })
        val started = recorder.startWithHeader() as LogRecorder.StartResult.Started

        recorder.stop()

        assertTrue(started.file.readText().endsWith("--- end snapshot ---\n(failed: IllegalStateException)\n"))
    }

    @Test
    fun `issue 527 - logcat args include WiperServiceChannel`() = runTest {
        val recorder = recorder()
        val result = recorder.startWithHeader()

        assertTrue(result is LogRecorder.StartResult.Started)
        assertTrue(
            "expected WiperServiceChannel:* in ${spawned[0].toList()}",
            spawned[0].contains("WiperServiceChannel:*"),
        )

        recorder.stop()
    }
}
