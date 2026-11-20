package com.bydmate.app.diagnostics

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiagnosticActiveSpoolTest {
    @Test fun distinctFactsReachPrivateDiskBeforeAnyBoundaryOrTimerFlush() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(context.noBackupFilesDir, "diagnostic-active")
        val queueDirectory = java.nio.file.Files.createTempDirectory("spool-red").toFile()
        val queue = DiagnosticUploadQueue(queueDirectory)
        val capture = DiagnosticLogCapture(context, queue, mockk(relaxed = true))
        val prefs = context.getSharedPreferences(DiagnosticLogCapture.PREFS, 0)
        prefs.edit().putBoolean(DiagnosticLogCapture.AUTOMATIC, true).commit()
        try {
            capture.start()
            capture.awaitIdle()
            DiagnosticEmitters.lifecycle("listening")
            DiagnosticEmitters.lifecycle("done")
            val active = File(directory, "active")
            val persisted = withTimeoutOrNull(5000) {
                var content = ""
                while (!content.contains("done")) {
                    delay(10)
                    if (active.isFile) content = active.readText()
                }
                content
            }
            assertTrue("Both facts need private disk before the first flush; active file: $persisted",
                persisted?.contains("listening") == true)
            assertTrue(queue.bodies().isEmpty())
        } finally {
            capture.stop()
            capture.awaitIdle()
            prefs.edit().clear().commit()
            directory.deleteRecursively()
            queueDirectory.deleteRecursively()
        }
    }

    @Test fun equalActionsSurviveRestartBeforeAnyFlushAndKeepTheirIdentities() = files { fixture ->
        val writer = fixture.spool()
        assertTrue(writer.append(diagnosticAction(1)))
        assertTrue(writer.append(diagnosticAction(2)))
        assertTrue(fixture.queue().bodies().isEmpty())
        val reader = fixture.spool()
        reader.recover()
        assertTrue(reader.append(diagnosticAction(2))) // retry in the same persisted group
        assertTrue(fixture.queue().bodies().isEmpty())
        fixture.now += DiagnosticBatcher.INTERVAL_MS
        reader.tick()
        val entries = diagnosticEntries(fixture.queue().bodies().single())
        assertEquals(2, entries.length())
        assertEquals(diagnosticAction(1).occurrenceId, entries.getJSONObject(0).getString("occurrenceId"))
        assertEquals(diagnosticAction(2).occurrenceId, entries.getJSONObject(1).getString("occurrenceId"))
    }

    @Test fun intentAndOutcomeShareAnIdAndAnInterruptedIntentStaysStarted() = files { fixture ->
        val writer = fixture.spool()
        assertTrue(writer.append(diagnosticAction(1, "started")))
        assertTrue(writer.append(diagnosticAction(2, "started")))
        assertTrue(writer.append(diagnosticAction(2)))
        fixture.spool().flush()
        val entries = diagnosticEntries(fixture.queue().bodies().single())
        assertEquals(listOf("started", "started", "success"),
            (0 until entries.length()).map { entries.getJSONObject(it).getString("outcome") })
    }

    @Test fun killedWhileWritingSealOrAppendingTailRecoversTheValidPrefix() = files { fixture ->
        assertTrue(fixture.spool().append(diagnosticAction(1)))
        val active = File(fixture.activeDirectory, "active")
        val original = active.readBytes()
        active.appendText("e" + diagnosticAction(2).json().toString()) // no final newline
        val interruptedSeal = File(fixture.activeDirectory, "interrupted.sealed.tmp").apply { writeText("{") }
        val reader = fixture.spool()
        reader.recover()
        assertArrayEquals(original, active.readBytes())
        assertFalse(interruptedSeal.exists())
        fixture.now += DiagnosticBatcher.INTERVAL_MS
        reader.tick()
        assertEquals(1, diagnosticEntries(fixture.queue().bodies().single()).length())
    }

    @Test fun failedCommitAndExitAfterCommitRetryTheExactSealedBytes() = files { fixture ->
        assertTrue(fixture.spool().append(diagnosticAction(1)))
        fixture.queueDirectory.delete()
        fixture.queueDirectory.writeText("blocks mkdir")
        val failingQueue = fixture.queue()
        fixture.spool(failingQueue).flush()
        val stage = fixture.staged()
        val bytes = stage.readBytes()
        assertEquals(1L, failingQueue.storageFailures)
        assertTrue(File(fixture.activeDirectory, "active").isFile)

        fixture.queueDirectory.delete()
        val nextQueue = fixture.queue()
        assertTrue(nextQueue.commit(bytes)) // process stops before removing the active prefix
        assertNull(nextQueue.lease()) // a worker waking first cannot acknowledge this body yet
        fixture.spool(nextQueue).recover()
        assertFalse(stage.exists())
        assertFalse(File(fixture.activeDirectory, "active").exists())
        assertArrayEquals(bytes, nextQueue.lease()!!.bytes)
        assertEquals(1, nextQueue.bodies().size)
    }

    @Test fun expiredStageCountsAsADropAndDoesNotBlockLaterBatches() = files { fixture ->
        val writer = fixture.spool()
        assertTrue(writer.append(diagnosticAction(1)))
        fixture.queueDirectory.delete()
        fixture.queueDirectory.writeText("blocks mkdir")
        writer.flush()
        val stage = fixture.staged()
        fixture.queueDirectory.delete()
        fixture.now += DiagnosticUploadQueue.TTL_MS
        val queue = fixture.queue()
        val reader = fixture.spool(queue)
        reader.recover()
        assertEquals(1L, queue.queueDropped)
        assertFalse(stage.exists())
        assertTrue(reader.append(diagnosticAction(2)))
        reader.flush()
        assertEquals(diagnosticAction(2).occurrenceId,
            diagnosticEntries(queue.bodies().single()).getJSONObject(0).getString("occurrenceId"))
    }

    @Test fun equalHybridDeltasRemainSeparateAfterRecovery() = files { fixture ->
        val delta = RemoteDiagnosticEventParser.parse(
            """{"type":"hybrid.summary","atMs":1,"stage":"sampling","outcome":"available","category":"fresh_rpm","count":65535}""",
        )!!
        val writer = fixture.spool()
        assertTrue(writer.append(delta))
        assertTrue(writer.append(delta))
        fixture.now += DiagnosticBatcher.INTERVAL_MS
        fixture.spool().tick()
        assertEquals(2, diagnosticEntries(fixture.queue().bodies().single()).length())
    }

    @Test fun repeatedActionsRetainAllRecordsInSizeBoundedGroups() = files { fixture ->
        val queue = fixture.queue()
        val writer = fixture.spool(queue)
        repeat(1000) { assertTrue(writer.append(diagnosticAction(it))) }
        assertEquals(4, queue.bodies().size)
        fixture.now += DiagnosticBatcher.INTERVAL_MS
        fixture.spool(queue).tick()
        val batches = queue.bodies()
        assertEquals(5, batches.size)
        assertEquals(1000, batches.sumOf { diagnosticEntries(it).length() })
        assertTrue(batches.all { it.size <= MAX_BATCH_BYTES })
    }

    private fun files(test: (SpoolFiles) -> Unit) {
        val root = java.nio.file.Files.createTempDirectory("diagnostic-spool").toFile()
        try { test(SpoolFiles(root)) } finally { root.deleteRecursively() }
    }

    private class SpoolFiles(root: File) {
        val activeDirectory = File(root, "spool")
        val queueDirectory = File(root, "queue")
        var now = 1L

        fun queue() = DiagnosticUploadQueue(queueDirectory, { now }, activeDirectory)
        fun spool(queue: DiagnosticUploadQueue = queue()) = DiagnosticActiveSpool(activeDirectory, queue, clock = { now })
        fun staged() = activeDirectory.listFiles()!!.single { it.extension == "sealed" }
    }

}

internal fun diagnosticAction(id: Int, outcome: String = "success"): RemoteDiagnosticEvent =
    RemoteDiagnosticEventParser.parse(
        """{"type":"app.action","atMs":1,"occurrenceId":"12345678-1234-4234-8234-${id.toString().padStart(12, '0')}","action":"backup","target":"configuration","outcome":"$outcome"}""",
    )!!

internal fun diagnosticEntries(bytes: ByteArray) =
    org.json.JSONObject(bytes.decodeToString()).getJSONObject("logcat").getJSONArray("entries")
