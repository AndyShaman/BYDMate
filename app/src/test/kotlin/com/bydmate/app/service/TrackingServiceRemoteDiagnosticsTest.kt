package com.bydmate.app.service

import com.bydmate.app.diagnostics.appendOccurrence
import com.bydmate.app.diagnostics.awaitIdle
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.diagnostics.DiagnosticActiveSpool
import com.bydmate.app.diagnostics.DiagnosticEmitters
import com.bydmate.app.diagnostics.DiagnosticLogCapture
import com.bydmate.app.diagnostics.DiagnosticUploadQueue
import com.bydmate.app.diagnostics.DiagnosticUploadScheduler
import com.bydmate.app.diagnostics.RemoteDiagnosticEventParser
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.diagnostics.TraceRecorder
import com.bydmate.app.diagnostics.diagnosticAction
import com.bydmate.app.diagnostics.diagnosticEntries
import io.mockk.mockk
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TrackingServiceRemoteDiagnosticsTest {
    @get:org.junit.Rule val trace = TraceRecorder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences(DiagnosticLogCapture.PREFS, 0)
    private val spool get() = File(context.noBackupFilesDir, DiagnosticActiveSpool.DIRECTORY)
    private val scheduler = mockk<DiagnosticUploadScheduler>(relaxed = true)

    @Before fun setup() { prefs.edit().clear().commit(); spool.deleteRecursively() }

    private fun enabled(value: Boolean) {
        prefs.edit().putBoolean(DiagnosticLogCapture.AUTOMATIC, value).commit()
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun expanded() {
        prefs.edit().putInt(DiagnosticLogCapture.CONSENT_VERSION, DiagnosticLogCapture.EXPANDED_VERSION).commit()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun disabledStartupRecoversUploadWithoutAllocatingCaptureSpace() = captureTest { capture, queue ->
        capture.start()
        assertNull(capture.currentSession())
        DiagnosticEmitters.lifecycle("listening")
        RemoteDiagnosticsServiceControl(capture).boundary()
        capture.awaitIdle()
        verify(exactly = 1) { scheduler.recover() }
        assertFalse(spool.exists())
        assertTrue(queue.bodies().isEmpty())
    }

    @Test fun serviceBoundariesFlushWithoutOwningOrReplacingAppCapture() = captureTest { capture, queue ->
        enabled(true)
        capture.start()
        val original = capture.currentSession()!!
        val control = RemoteDiagnosticsServiceControl(capture)
        control.boundary()
        assertTrue(capture.submit(original, voice()))
        control.boundary()
        capture.awaitIdle()
        assertSame(original, capture.currentSession())
        assertEquals(1, queue.bodies().size)
        verify(exactly = 1) { scheduler.recover() }
    }

    @Test fun serviceCrashDoesNotEscapeBeforeWritingItsFailure() = captureTest { capture, _ ->
        expanded()
        enabled(true)
        val writerBlocked = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        every { scheduler.recover() } answers {
            writerBlocked.countDown()
            releaseWriter.await(5, TimeUnit.SECONDS)
            Unit
        }
        capture.start()
        val original = IllegalStateException("synthetic startup failure")
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val crash = java.util.concurrent.FutureTask {
            try {
                runCatching {
                    RemoteDiagnosticsServiceControl(capture).lifecycle("service_start") {
                        entered.countDown()
                        throw original
                    }
                }.exceptionOrNull() to File(spool, "active").takeIf(File::exists)?.readText()
            } finally {
                finished.countDown()
            }
        }
        try {
            assertTrue(writerBlocked.await(3, TimeUnit.SECONDS))
            Thread(crash).start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertFalse(finished.await(150, TimeUnit.MILLISECONDS))
        } finally {
            releaseWriter.countDown()
        }
        val (error, contents) = crash.get(5, TimeUnit.SECONDS)
        assertSame(original, error)
        assertTrue(contents.orEmpty().contains("\"outcome\":\"failure\""))
        assertFalse(contents.orEmpty().contains(original.message!!))
    }

    @Test fun legacyStartupAndManualSendStripRequestIdsBeforeSpooling() = captureTest { capture, queue ->
        enabled(true)
        capture.start()
        val legacy = capture.currentSession()!!
        assertFalse(capture.appendOccurrence(legacy) { error("legacy must never build this occurrence") })
        val summary = RemoteDiagnosticEventParser.parse(
            """{"type":"hybrid.summary","atMs":1,"stage":"sampling","outcome":"available","category":"fresh_rpm","count":1}""",
        )!!
        assertFalse(capture.submit(legacy, summary))
        capture.awaitIdle()
        assertFalse(spool.exists())
        assertTrue(capture.submit(legacy, voice()))
        capture.awaitIdle()
        assertFalse(File(spool, "active").readText().contains("requestId"))
        capture.sendNow()
        capture.awaitIdle()
        val entries = diagnosticEntries(queue.bodies().single())
        assertEquals(1, entries.length())
        assertFalse(entries.getJSONObject(0).has("requestId"))
    }

    @Test fun manualSendWhileOffSnapshotsOnlyClosedSafeJournalWithoutStartingCapture() = captureTest { capture, queue ->
        Trace.event(TraceArea.VOICE, "session-stop", "reason" to "stop")
        Trace.event(TraceArea.VOICE, "heard", "d" to "PRIVATE_TRANSCRIPT")
        trace.events()
        capture.sendNow()
        capture.awaitIdle()
        val bytes = queue.bodies().single()
        assertTrue(RemoteDiagnosticEventParser.validBatch(bytes))
        assertFalse(bytes.decodeToString().contains("PRIVATE_TRANSCRIPT"))
        assertEquals(0, diagnosticEntries(bytes).length())
        val entries = JSONObject(bytes.decodeToString()).getJSONArray("events")
        assertEquals(1, entries.length())
        assertFalse(entries.getJSONObject(0).has("requestId"))
        assertNull(capture.currentSession())
    }

    @Test fun rapidDisableAndReenableFencesOldQueuedIoAndLateResults() = captureTest { capture, queue ->
        expanded()
        enabled(true)
        capture.start()
        val original = capture.currentSession()!!
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            capture.appendOccurrence(original) {
                entered.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                diagnosticAction(1)
            }
        }
        try {
            withTimeout(5000) { entered.await() }
            val queued = async(start = CoroutineStart.UNDISPATCHED) { capture.appendOccurrence(original) { diagnosticAction(2) } }
            enabled(false)
            assertNull(capture.currentSession())
            enabled(true)
            val renewed = capture.currentSession()!!
            assertNotSame(original, renewed)
            assertFalse(capture.appendOccurrence(original) { error("late result must be rejected before building") })
            val new = async(start = CoroutineStart.UNDISPATCHED) { capture.appendOccurrence(renewed) { diagnosticAction(3) } }
            release.countDown()
            assertTrue(first.await())
            assertTrue(queued.await())
            assertTrue(new.await())
            capture.boundary()
            capture.awaitIdle()
            val counts = queue.bodies().map { diagnosticEntries(it).length() }.sorted()
            assertEquals(listOf(1, 2), counts)
        } finally {
            release.countDown()
        }
    }

    @Test fun expandedConsentPersistsContactFreeCorrelationAndAppendFailureReturnsFalse() = captureTest { capture, queue ->
        expanded()
        enabled(true)
        capture.start()
        val session = capture.currentSession()!!
        capture.awaitIdle()
        spool.writeText("blocks mkdir")
        assertFalse(capture.appendOccurrence(session) { diagnosticAction(1) })
        capture.awaitIdle()
        assertEquals(1L, queue.storageFailures)
        assertTrue(spool.delete())
        assertTrue(capture.submit(session, voice()))
        assertTrue(capture.appendOccurrence(session) { diagnosticAction(2) })
        capture.boundary()
        capture.awaitIdle()
        val entries = diagnosticEntries(queue.bodies().single())
        assertTrue(entries.getJSONObject(0).has("requestId"))
        assertEquals(diagnosticAction(2).occurrenceId, entries.getJSONObject(1).getString("occurrenceId"))
    }

    private fun voice() = RemoteDiagnosticEventParser.parse(
        """{"type":"voice.lifecycle","atMs":1,"state":"listening","durationMs":0,"requestId":"12345678-1234-4234-8234-123456789abc"}""",
    )!!

    private fun captureTest(test: suspend kotlinx.coroutines.CoroutineScope.(DiagnosticLogCapture, DiagnosticUploadQueue) -> Unit) =
        runBlocking {
            val dir = java.nio.file.Files.createTempDirectory("diagnostic-capture").toFile()
            val queue = DiagnosticUploadQueue(dir, spoolDirectory = spool)
            val capture = DiagnosticLogCapture(context, queue, scheduler)
            try { test(capture, queue) } finally {
                capture.stop()
                capture.awaitIdle()
                dir.deleteRecursively()
                spool.deleteRecursively()
            }
        }
}
