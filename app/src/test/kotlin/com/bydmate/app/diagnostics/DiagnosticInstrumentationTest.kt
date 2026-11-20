package com.bydmate.app.diagnostics

import androidx.room.Room
import com.bydmate.app.data.local.EnergyDataDeadDetector
import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.UsageLiveBridge
import com.bydmate.app.data.repository.UsageProfileRepository
import com.bydmate.app.data.trips.TripRecorder
import com.bydmate.app.service.UsageTrackingServiceBindingFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.atomic.AtomicLong
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.backup.BackupManager
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.util.appStringsOver
import com.bydmate.app.voice.AgentIdentity
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.AssistantReply
import com.bydmate.app.voice.AudioCapture
import com.bydmate.app.voice.ContinuousAsrEvent
import com.bydmate.app.voice.MicFrame
import com.bydmate.app.voice.PolishVoiceControllerTest.FakeContinuousAsr
import com.bydmate.app.voice.TtsEngine
import com.bydmate.app.voice.VoiceAssistant
import com.bydmate.app.voice.VoiceAutomationResolver
import com.bydmate.app.voice.VoiceController
import com.bydmate.app.voice.VoiceEarcon
import com.bydmate.app.voice.VoiceGate
import com.bydmate.app.voice.VoiceJournal
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DiagnosticInstrumentationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val active = File(context.noBackupFilesDir, "diagnostic-active/active")
    private val prefs = context.getSharedPreferences(DiagnosticLogCapture.PREFS, Context.MODE_PRIVATE)
    private val queueDirectory = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "voice-diagnostics").toFile()
    private val queue = DiagnosticUploadQueue(queueDirectory)
    private val capture = DiagnosticLogCapture(context, queue, mockk(relaxed = true))
    private val asr = FakeContinuousAsr()
    private val journal = VoiceJournal()
    private val assistant = mockk<VoiceAssistant>()
    private val dispatch = mockk<ActionDispatcher>()
    private val earcon = mockk<VoiceEarcon>(relaxed = true)
    private lateinit var controller: VoiceController

    @Before fun start() {
        prefs.edit().putBoolean(DiagnosticLogCapture.AUTOMATIC, true)
            .putInt(DiagnosticLogCapture.CONSENT_VERSION, DiagnosticLogCapture.EXPANDED_VERSION).commit()
        capture.start()
        val audio = mockk<AudioCapture>(relaxed = true)
        every { audio.captureSession(any(), any<(ShortArray) -> Any?>()) } answers {
            val mark = secondArg<(ShortArray) -> Any?>()
            flow {
                val samples = shortArrayOf(0)
                emit(MicFrame(samples, mark(samples)))
                awaitCancellation()
            }
        }
        val gate = mockk<VoiceGate>(relaxed = true)
        every { gate.isEnabled() } returns true
        every { gate.vehicleSnapshot() } returns null
        every { gate.snapshotAgeMs() } returns null
        val tts = mockk<TtsEngine>(relaxed = true)
        every { tts.speaking } returns MutableStateFlow(false)
        every { assistant.isEnabled() } returns true
        coEvery { dispatch.dispatch(any<ActionDef>(), any()) } returns DispatchResult(true)
        controller = VoiceController(
            audio, dispatch, earcon, gate, mockk(relaxed = true),
            VoiceAutomationResolver(mockk<RuleDao> { coEvery { getEnabled() } returns emptyList() }),
            mockk(relaxed = true), context, tts, journal, asr,
            agentIdentity = { AgentIdentity("", AgentPersona.NAVIGATOR) },
            appStrings = appStringsOver(context), aliasCoordinator = mockk(),
            assistant = assistant, diagnosticCapture = capture,
        )
        controller.onPttPressed()
    }

    @After fun stop() {
        controller.onPttPressed()
        capture.stop()
        prefs.edit().clear().commit()
    }

    @Test fun repeatedHeatOutcomesAreRecoverableAtAcknowledgement() = runBlocking {
        val observed = LinkedBlockingQueue<String>()
        every { earcon.ok() } answers {
            if (!controller.listening.value) observed.add(activeText())
        }
        val speech = "Podgrzej fotel kierowcy"
        say(speech)
        val first = events(observed.poll(5, TimeUnit.SECONDS).orEmpty()).commands()
        assertEquals("First acknowledgement must follow private spool append", 1, first.size)
        assertEquals("local", first.single().getString("route"))
        assertEquals("heating", first.single().getString("action"))
        assertEquals("success", first.single().getString("outcome"))
        say(speech)
        val snapshot = observed.poll(5, TimeUnit.SECONDS).orEmpty()
        val second = events(snapshot).commands()
        assertEquals(2, second.size)
        assertNotEquals(second[0].getString("occurrenceId"), second[1].getString("occurrenceId"))
        assertNotEquals(second[0].getString("requestId"), second[1].getString("requestId"))
        assertFalse(snapshot.contains(speech))
        assertFalse(snapshot.contains("主驾座椅加热1档"))
        assertTrue(second.all { it.getLong("durationMs") in 0L..300_000L })
        assertEquals(second.map { it.getString("requestId") }, events(snapshot)
            .filter { it.optString("state") == "processing" }.map { it.getString("requestId") })
        assertTrue(queue.bodies().isEmpty())

        // Reopen exactly the private bytes observed at publication with a fresh spool.
        // Let its normal expiry timer seal the group after the simulated restart.
        val recoveredDirectory = File(queueDirectory, "recovered-active").apply { mkdir() }
        File(recoveredDirectory, "active").writeText(snapshot)
        var now = snapshot.lineSequence().first().toLong()
        val recoveredQueue = DiagnosticUploadQueue(File(queueDirectory, "recovered-queue"), clock = { now })
        val recovered = DiagnosticActiveSpool(recoveredDirectory, recoveredQueue, clock = { now })
        recovered.recover()
        assertTrue(recoveredQueue.bodies().isEmpty())
        now += DiagnosticBatcher.INTERVAL_MS
        recovered.tick()
        val recoveredEvents = diagnosticEntries(recoveredQueue.bodies().single())
        val recoveredCommands = (0 until recoveredEvents.length()).map(recoveredEvents::getJSONObject).commands()
        assertEquals(second.map { it.getString("occurrenceId") }, recoveredCommands.map { it.getString("occurrenceId") })
    }

    @Test fun refusalAndDispatchFailureKeepFixedOutcomes() = runBlocking {
        say("nie otwieraj okna")
        await { journal.entries.value.size == 1 }
        coEvery { dispatch.dispatch(any<ActionDef>(), any()) } returns DispatchResult(false, "PRIVATE failure text")
        say("Podgrzej fotel kierowcy")
        await { journal.entries.value.size == 2 }
        val outcomes = commands()
        assertEquals(listOf("refused", "failure"), outcomes.map { it.getString("outcome") })
        assertEquals("command_negated", outcomes.first().getString("refusalReason"))
        assertFalse(active.readText().contains("PRIVATE"))
    }

    @Test fun cancelledAssistantAndLaterAnswerKeepTheirOwnRequests() = runBlocking {
        coEvery { assistant.ask(any(), any()) } returnsMany listOf(
            AssistantReply.Aborted, AssistantReply.Answer("PRIVATE answer"),
        )
        say("jaką książkę polecasz")
        await { journal.entries.value.size == 1 }
        say("jak się masz")
        await { journal.entries.value.size == 2 }
        val outcomes = commands()
        assertEquals(listOf("cancelled", "success"), outcomes.map { it.getString("outcome") })
        assertTrue(outcomes.all { it.getString("route") == "assistant" })
        assertNotEquals(outcomes[0].getString("requestId"), outcomes[1].getString("requestId"))
        assertFalse(active.readText().contains("PRIVATE"))
    }

    @Test fun aLateReplyFromCancelledRoutingCannotSettleTheNextRequest() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val late = CompletableDeferred<AssistantReply>()
        coEvery { assistant.ask(any(), any()) } coAnswers {
            asked.complete(Unit)
            withContext(NonCancellable) { late.await() }
        }
        say("jaką książkę polecasz")
        withTimeout(5000) { asked.await() }
        checkNotNull(controller.routingJobForTest()).cancel()
        late.complete(AssistantReply.Answer("PRIVATE late answer"))
        await { commands().size == 1 }
        say("Podgrzej fotel kierowcy")
        await { journal.entries.value.size == 1 }
        val outcomes = commands()
        assertEquals(listOf("assistant", "local"), outcomes.map { it.getString("route") })
        assertEquals(listOf("cancelled", "success"), outcomes.map { it.getString("outcome") })
        assertNotEquals(outcomes[0].getString("requestId"), outcomes[1].getString("requestId"))
    }

    @Test fun utteranceWithoutWordsEndsWithOneNoMatch() = runBlocking {
        say("...")
        await { journal.entries.value.size == 1 }
        assertEquals("unrecognized", commands().single().getString("route"))
        assertEquals("no_match", commands().single().getString("outcome"))
    }

    @Test fun legacyConsentOmitsExpandedEventsAndRequestIds() = runBlocking {
        prefs.edit().remove(DiagnosticLogCapture.CONSENT_VERSION).commit()
        say("Podgrzej fotel kierowcy")
        await { journal.entries.value.size == 1 }
        await { events(activeText()).any { it.optString("state") == "stopped" } }
        assertTrue(commands().isEmpty())
        assertTrue(events(activeText()).none { it.has("requestId") })
    }

    @Test fun anAssistantResultFromAnOldConsentSessionCannotEnterTheNewSpool() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val result = CompletableDeferred<AssistantReply>()
        coEvery { assistant.ask(any(), any()) } coAnswers { asked.complete(Unit); result.await() }
        say("jaką książkę polecasz")
        withTimeout(5000) { asked.await() }
        val original = capture.currentSession()
        prefs.edit().putBoolean(DiagnosticLogCapture.AUTOMATIC, false).commit()
        prefs.edit().putBoolean(DiagnosticLogCapture.AUTOMATIC, true).commit()
        assertNotEquals(original, capture.currentSession())
        result.complete(AssistantReply.Answer("PRIVATE answer"))
        await { journal.entries.value.size == 1 }
        say("Podgrzej fotel kierowcy")
        await { journal.entries.value.size == 2 }
        assertEquals(listOf("local"), commands().map { it.getString("route") })
    }

    @Test fun repeatedDispatchResultsAreDurableBeforeReturn() = runBlocking {
        val dispatcher = ActionDispatcher(
            mockk(relaxed = true), mockk(relaxed = true), context, dagger.Lazy { mockk() },
            mockk(), mockk(), mockk(), appStringsOver(context), dagger.Lazy { mockk() },
            diagnosticCapture = capture,
        )
        val action = ActionDef(command = "synthetic-command", displayName = "synthetic-name",
            kind = "synthetic-unknown-kind", payload = "synthetic-payload")
        repeat(2) { assertFalse(dispatcher.dispatch(action, null).success) }
        val outcomes = appActions("dispatch")
        assertEquals(listOf("failure", "failure"), outcomes.map { it.getString("outcome") })
        assertTrue(outcomes.all { it.getString("target") == "other" })
        assertNotEquals(outcomes[0].getString("occurrenceId"), outcomes[1].getString("occurrenceId"))
        assertFalse("synthetic-" in activeText())
    }

    @Test fun manualResetIsDurableBeforePublishingCounterState() = runBlocking {
        val settings = mockk<SettingsRepository>()
        coEvery { settings.getTripResetState(1) } returns TripResetState(0, 0.0, 0.0, 0)
        coEvery { settings.setTripResetState(1, any()) } returns Unit
        val resets = TripCounterResets(settings, diagnosticCapture = capture)
        resets.reset(1, now = 42L)
        assertEquals(42L, resets.state(1).value?.resetTs)
        assertEquals(listOf("success"), appActions("trip_reset_manual").map { it.getString("outcome") })
        assertEquals("trip_1", appActions("trip_reset_manual").single().getString("target"))
    }

    @Test fun missingRestorePublishesFailureBeforeThrowing() {
        val backup = BackupManager(context, mockk(), appStringsOver(context), BackupManager.PreferenceSelection(emptyList()),
            diagnosticCapture = capture)
        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            backup.restore(File(context.cacheDir, "synthetic-missing-file"))
        }
        val outcomes = appActions("restore")
        assertEquals(listOf("failure"), outcomes.map { it.getString("outcome") })
        assertEquals("configuration", outcomes.single().getString("target"))
        assertFalse("synthetic-missing-file" in activeText())
    }

    @Test fun hybridBindingReportsGapDeltasAndExcludesPreConsentSamples() = runBlocking {
        capture.stop()
        val clock = AtomicLong(999)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val state = mockk<LastStateDao>(relaxed = true)
        coEvery { state.getCurrent() } returns null
        val recorder = TripRecorder(mockk<TripDao>(relaxed = true), state,
            mockk<EnergyDataReader> { every { isAvailable() } returns true },
            mockk<EnergyDataDeadDetector>(relaxed = true), { 72.9 }, { clock.get() + 100_000 }, { VehicleKind.HYBRID })
        val binding = UsageTrackingServiceBindingFactory(context, db, UsageProfileRepository(db), recorder,
            UsageLiveBridge(), clock::get, { clock.get() + 100_000 }, diagnosticCapture = capture).create(scope) { throw it }
        val data = diParsData(powerState = 2, mileage = 1000.0, soc = 60)
            .copy(engineRpm = 750, fuelTotalL = 838.125, mileageHevKm = 2000)
        suspend fun sample(at: Long) {
            clock.set(at)
            binding.consume(VehicleKind.HYBRID, TimedSnapshot(data, at, at + 100_000), 500, null)
        }
        try {
            binding.coldStart(VehicleKind.HYBRID)
            sample(1000)
            capture.start()
            sample(2000)
            sample(62_001)
            sample(122_002)
            binding.stop()
            capture.awaitIdle()
            val summaries = events(activeText()).filter { it.getString("type") == "hybrid.summary" }
            fun counts(category: String) =
                summaries.filter { it.getString("category") == category }.map { it.getInt("count") }
            assertEquals(listOf(1, 1), counts("sampling_gap"))
            assertEquals(listOf(1, 1), counts("gap"))
            listOf("fresh_rpm", "fresh_fuel", "fresh_soc", "fresh_hev").forEach { category ->
                assertEquals(category, 3, counts(category).sum())
            }
            assertTrue(summaries.any { it.getString("category") == "run_stop" && it.getString("outcome") == "success" })
            assertFalse("838.125" in activeText())
        } finally {
            scope.cancel()
            db.close()
        }
    }

    private fun appActions(action: String) =
        events(activeText()).filter { it.getString("type") == "app.action" && it.getString("action") == action }

    private suspend fun say(text: String) {
        await { controller.listening.value && asr.events.subscriptionCount.value > 0 }
        assertTrue(asr.events.tryEmit(ContinuousAsrEvent.Utterance(text)))
    }

    private suspend fun await(condition: () -> Boolean) = withTimeout(5000) {
        while (!condition()) delay(5)
    }

    private fun activeText(): String =
        try { active.readText() } catch (_: java.io.FileNotFoundException) { "" }

    private fun events(snapshot: String): List<JSONObject> = snapshot.substringBeforeLast('\n', "")
        .lineSequence().filter { it.startsWith("e{") }.map { JSONObject(it.drop(1)) }.toList()

    private fun List<JSONObject>.commands(): List<JSONObject> = filter { it.getString("type") == "voice.command" }

    private fun commands(): List<JSONObject> = events(activeText()).commands()
}
