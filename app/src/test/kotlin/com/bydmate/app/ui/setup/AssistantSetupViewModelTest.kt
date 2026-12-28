package com.bydmate.app.ui.setup

import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.ui.settings.SettingsUiState
import com.bydmate.app.voice.AsrModelSpec
import com.bydmate.app.voice.ContinuousAsr
import com.bydmate.app.voice.GigaAmModelManager
import com.bydmate.app.voice.RuStressMarker
import com.bydmate.app.voice.TtsModelManager
import com.bydmate.app.voice.TtsVoiceCatalog
import com.bydmate.app.voice.VoiceJournal
import com.bydmate.app.voice.VoiceJournalEntry
import com.bydmate.app.voice.VoiceModelDownloads
import com.bydmate.app.voice.online.TtsRouter
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AssistantSetupViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private var nowMs = 1_000L

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        nowMs = 1_000L
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeSettingsPort(
        initial: SettingsUiState = SettingsUiState(loaded = true),
    ) : AssistantSettingsPort {
        override val settings = MutableStateFlow(initial)
        val agentEnabledCalls = mutableListOf<Boolean>()
        val voiceEnabledCalls = mutableListOf<Boolean>()
        val ttsEnabledCalls = mutableListOf<Boolean>()
        val selectPrimaryConnCalls = mutableListOf<String>()
        val voiceLanguageCalls = mutableListOf<String>()
        var reloadConnectionsCount = 0

        override fun setAgentEnabled(enabled: Boolean) {
            agentEnabledCalls += enabled
        }

        override fun setVoiceEnabled(enabled: Boolean) {
            voiceEnabledCalls += enabled
        }

        override fun setTtsEnabled(enabled: Boolean) {
            ttsEnabledCalls += enabled
        }

        override fun selectPrimaryConn(id: String) {
            selectPrimaryConnCalls += id
        }

        override fun setVoiceLanguage(code: String) {
            voiceLanguageCalls += code
        }

        override fun reloadConnections() {
            reloadConnectionsCount++
        }
    }

    private fun TestScope.buildDownloads(
        tts: TtsModelManager = mockk<TtsModelManager>(relaxed = true).also {
            coEvery { it.download(any(), any()) } returns Result.success(Unit)
        },
        gigaAm: GigaAmModelManager = mockk<GigaAmModelManager>(relaxed = true).also {
            coEvery { it.download(any()) } returns Result.success(Unit)
        },
        asrManager: (AsrModelSpec) -> GigaAmModelManager = { gigaAm },
    ): VoiceModelDownloads = VoiceModelDownloads(
        tts = tts,
        gigaAm = gigaAm,
        ruStressMarker = RuStressMarker { null },
        continuousAsr = mockk<ContinuousAsr>(relaxed = true),
        scope = CoroutineScope(SupervisorJob() + testDispatcher),
        asrManager = asrManager,
    )

    private fun asrRouting(
        v3: GigaAmModelManager,
        v4: GigaAmModelManager,
    ): (AsrModelSpec) -> GigaAmModelManager = { spec ->
        when (spec) {
            AsrModelSpec.GIGAAM_V4_RU_EN -> v4
            AsrModelSpec.GIGAAM_V3_RU -> v3
            else -> mockk(relaxed = true)
        }
    }

    private fun TestScope.buildViewModel(
        downloads: VoiceModelDownloads = buildDownloads(),
        journal: VoiceJournal = VoiceJournal(file = null),
        micGranted: () -> Boolean = { true },
    ): AssistantSetupViewModel = AssistantSetupViewModel(
        downloads = downloads,
        journal = journal,
        mic = MicPermission { micGranted() },
        nowMs = { nowMs },
    )

    private fun TestScope.advanceSteps(vm: AssistantSetupViewModel, count: Int) {
        repeat(count) {
            vm.next()
            advanceUntilIdle()
        }
    }

    @Test
    fun `attach with loaded defaults starts in SMART openrouter at LANGUAGE with all 8 steps`() = runTest(testDispatcher) {
        val vm = buildViewModel()
        val port = FakeSettingsPort(SettingsUiState(loaded = true))

        vm.attach(port)
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals(SetupMode.SMART, s.mode)
        assertEquals(LlmConnectionResolver.ID_OPENROUTER, s.connection)
        assertEquals("ru", s.language)
        assertEquals(SetupStep.LANGUAGE, s.step)
        assertTrue(s.canAdvance)
        assertEquals(
            listOf(
                SetupStep.LANGUAGE,
                SetupStep.MODE,
                SetupStep.CONNECTION,
                SetupStep.KEY,
                SetupStep.VOICE,
                SetupStep.RECOGNITION,
                SetupStep.BUTTON,
                SetupStep.TEST,
            ),
            s.steps,
        )
    }

    @Test
    fun `chooseMode OFFLINE omits connection and key steps and choosing SMART restores them`() = runTest(testDispatcher) {
        val vm = buildViewModel()
        vm.attach(FakeSettingsPort())
        advanceUntilIdle()

        vm.next() // LANGUAGE -> MODE
        advanceUntilIdle()
        assertEquals(SetupStep.MODE, vm.state.value.step)

        vm.chooseMode(SetupMode.OFFLINE)
        assertEquals(
            listOf(
                SetupStep.LANGUAGE,
                SetupStep.MODE,
                SetupStep.VOICE,
                SetupStep.RECOGNITION,
                SetupStep.BUTTON,
                SetupStep.TEST,
            ),
            vm.state.value.steps,
        )

        vm.next()
        advanceUntilIdle()
        assertEquals(SetupStep.VOICE, vm.state.value.step)

        vm.back()
        vm.chooseMode(SetupMode.SMART)
        assertEquals(
            listOf(
                SetupStep.LANGUAGE,
                SetupStep.MODE,
                SetupStep.CONNECTION,
                SetupStep.KEY,
                SetupStep.VOICE,
                SetupStep.RECOGNITION,
                SetupStep.BUTTON,
                SetupStep.TEST,
            ),
            vm.state.value.steps,
        )
    }

    @Test
    fun `attach on rerun restores mode and connection and second attach does not reset step`() = runTest(testDispatcher) {
        val vmSmart = buildViewModel()
        val smartPort = FakeSettingsPort(
            SettingsUiState(
                loaded = true,
                agentEnabled = true,
                primaryConn = LlmConnectionResolver.ID_GOOGLE,
                googleApiKey = "g",
            ),
        )
        vmSmart.attach(smartPort)
        advanceUntilIdle()
        assertEquals(SetupMode.SMART, vmSmart.state.value.mode)
        assertEquals(LlmConnectionResolver.ID_GOOGLE, vmSmart.state.value.connection)

        advanceSteps(vmSmart, 2) // LANGUAGE -> MODE -> CONNECTION
        assertEquals(SetupStep.CONNECTION, vmSmart.state.value.step)

        vmSmart.attach(FakeSettingsPort(SettingsUiState(loaded = true, agentEnabled = false, voiceEnabled = true)))
        advanceUntilIdle()
        assertEquals(SetupStep.CONNECTION, vmSmart.state.value.step)
        assertEquals(SetupMode.SMART, vmSmart.state.value.mode)

        val vmOffline = buildViewModel()
        vmOffline.attach(
            FakeSettingsPort(SettingsUiState(loaded = true, agentEnabled = false, voiceEnabled = true)),
        )
        advanceUntilIdle()
        assertEquals(SetupMode.OFFLINE, vmOffline.state.value.mode)
    }

    @Test
    fun `attach waits for loaded true once and ignores subsequent settings emissions`() = runTest(testDispatcher) {
        val port = FakeSettingsPort(SettingsUiState(loaded = false))
        val vm = buildViewModel()

        vm.attach(port)
        advanceUntilIdle()
        assertEquals(SetupMode.SMART, vm.state.value.mode)

        port.settings.value = SettingsUiState(
            loaded = true,
            agentEnabled = false,
            voiceEnabled = true,
            primaryConn = LlmConnectionResolver.ID_GOOGLE,
        )
        advanceUntilIdle()
        assertEquals(SetupMode.OFFLINE, vm.state.value.mode)
        assertEquals(LlmConnectionResolver.ID_GOOGLE, vm.state.value.connection)

        advanceSteps(vm, 2) // LANGUAGE -> MODE -> VOICE in OFFLINE
        assertEquals(SetupStep.VOICE, vm.state.value.step)

        port.settings.value = port.settings.value.copy(
            loaded = true,
            googleApiKey = "g-new",
            agentEnabled = true,
            primaryConn = LlmConnectionResolver.ID_CUSTOM,
        )
        advanceUntilIdle()
        assertEquals(SetupMode.OFFLINE, vm.state.value.mode)
        assertEquals(LlmConnectionResolver.ID_GOOGLE, vm.state.value.connection)
        assertEquals(SetupStep.VOICE, vm.state.value.step)
    }

    @Test
    fun `KEY step gates canAdvance on required fields for google custom and openrouter`() = runTest(testDispatcher) {
        // Google: requires googleApiKey
        val googlePort = FakeSettingsPort()
        val vmGoogle = buildViewModel()
        vmGoogle.attach(googlePort)
        advanceUntilIdle()
        advanceSteps(vmGoogle, 2) // LANGUAGE -> MODE -> CONNECTION
        vmGoogle.chooseConnection(LlmConnectionResolver.ID_GOOGLE)
        vmGoogle.next() // -> KEY
        advanceUntilIdle()
        assertEquals(SetupStep.KEY, vmGoogle.state.value.step)
        assertFalse(vmGoogle.state.value.canAdvance)

        googlePort.settings.value = googlePort.settings.value.copy(googleApiKey = "g")
        advanceUntilIdle()
        assertTrue(vmGoogle.state.value.canAdvance)

        // Custom: requires url, key, and model
        val customPort = FakeSettingsPort()
        val vmCustom = buildViewModel()
        vmCustom.attach(customPort)
        advanceUntilIdle()
        advanceSteps(vmCustom, 2) // LANGUAGE -> MODE -> CONNECTION
        vmCustom.chooseConnection(LlmConnectionResolver.ID_CUSTOM)
        vmCustom.next() // -> KEY
        advanceUntilIdle()
        assertFalse(vmCustom.state.value.canAdvance)

        customPort.settings.value = customPort.settings.value.copy(
            customBaseUrl = "https://api.example.com/v1",
            customApiKey = "ck",
        )
        advanceUntilIdle()
        assertFalse(vmCustom.state.value.canAdvance)

        customPort.settings.value = customPort.settings.value.copy(customModel = "m")
        advanceUntilIdle()
        assertTrue(vmCustom.state.value.canAdvance)

        // OpenRouter: requires key and model
        val orPort = FakeSettingsPort()
        val vmOr = buildViewModel()
        vmOr.attach(orPort)
        advanceUntilIdle()
        advanceSteps(vmOr, 2) // LANGUAGE -> MODE -> CONNECTION
        vmOr.next() // -> KEY
        advanceUntilIdle()
        assertFalse(vmOr.state.value.canAdvance)

        orPort.settings.value = orPort.settings.value.copy(openRouterApiKey = "sk-or")
        advanceUntilIdle()
        assertFalse(vmOr.state.value.canAdvance)

        orPort.settings.value = orPort.settings.value.copy(openRouterModel = "google/gemini-3.5-flash-lite")
        advanceUntilIdle()
        assertTrue(vmOr.state.value.canAdvance)
    }

    @Test
    fun `next from KEY selects primary connection while skipKey skips without selecting`() = runTest(testDispatcher) {
        val port = FakeSettingsPort(
            SettingsUiState(
                loaded = true,
                primaryConn = LlmConnectionResolver.ID_GOOGLE,
                googleApiKey = "g",
            ),
        )
        val vm = buildViewModel()
        vm.attach(port)
        advanceUntilIdle()
        advanceSteps(vm, 3) // LANGUAGE -> MODE -> CONNECTION -> KEY
        assertEquals(SetupStep.KEY, vm.state.value.step)

        vm.next()
        advanceUntilIdle()
        assertEquals(SetupStep.VOICE, vm.state.value.step)
        assertEquals(listOf(LlmConnectionResolver.ID_GOOGLE), port.selectPrimaryConnCalls)

        val skipPort = FakeSettingsPort()
        val vmSkip = buildViewModel()
        vmSkip.attach(skipPort)
        advanceUntilIdle()
        advanceSteps(vmSkip, 3) // -> KEY
        assertEquals(SetupStep.KEY, vmSkip.state.value.step)

        vmSkip.skipKey()
        advanceUntilIdle()
        assertEquals(SetupStep.VOICE, vmSkip.state.value.step)
        assertTrue(skipPort.selectPrimaryConnCalls.isEmpty())
    }

    @Test
    fun `next from VOICE enables TTS and starts offline voice download without waiting`() = runTest(testDispatcher) {
        val tts = mockk<TtsModelManager>(relaxed = true)
        val gate = CompletableDeferred<Unit>()
        every { tts.isReady(any()) } returns false
        coEvery { tts.download(any(), any()) } coAnswers {
            gate.await()
            Result.success(Unit)
        }
        val downloads = buildDownloads(tts = tts)
        val port = FakeSettingsPort(
            SettingsUiState(
                loaded = true,
                ttsSource = "offline",
                ttsVoice = "irina",
            ),
        )
        val vm = buildViewModel(downloads = downloads)
        vm.attach(port)
        advanceUntilIdle() // let attach read the loaded settings before the driver chooses
        vm.next() // LANGUAGE -> MODE
        advanceUntilIdle()
        vm.chooseMode(SetupMode.OFFLINE)
        advanceUntilIdle()
        vm.next() // MODE -> VOICE
        advanceUntilIdle()
        assertEquals(SetupStep.VOICE, vm.state.value.step)

        vm.next() // VOICE -> RECOGNITION
        runCurrent()

        assertEquals(listOf(true), port.ttsEnabledCalls)
        assertEquals(SetupStep.RECOGNITION, vm.state.value.step)
        coVerify(exactly = 1) { tts.download(TtsVoiceCatalog.byId("irina"), any()) }

        gate.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `next from VOICE with gemini ttsSource enables TTS and starts no download`() = runTest(testDispatcher) {
        val tts = mockk<TtsModelManager>(relaxed = true)
        every { tts.isReady(any()) } returns false
        val downloads = buildDownloads(tts = tts)
        val port = FakeSettingsPort(
            SettingsUiState(
                loaded = true,
                openRouterApiKey = "sk",
                openRouterModel = "m",
                ttsSource = "gemini",
                ttsVoice = "dmitri",
            ),
        )
        val vm = buildViewModel(downloads = downloads)
        vm.attach(port)
        advanceUntilIdle() // let attach read the loaded settings before the driver chooses
        // Online voices exist only in SMART mode: LANGUAGE -> MODE -> CONNECTION -> KEY -> VOICE
        advanceSteps(vm, 4)
        assertEquals(SetupStep.VOICE, vm.state.value.step)

        vm.next() // -> RECOGNITION
        advanceUntilIdle()

        assertEquals(listOf(true), port.ttsEnabledCalls)
        assertEquals(SetupStep.RECOGNITION, vm.state.value.step)
        coVerify(exactly = 0) { tts.download(any(), any()) }
    }

    @Test
    fun `entering RECOGNITION for Russian downloads v4 when missing and allows advancing immediately`() = runTest(testDispatcher) {
        val v3Missing = mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.isReady() } returns false
            coEvery { it.download(any()) } returns Result.success(Unit)
        }
        val gate = CompletableDeferred<Unit>()
        val v4Missing = mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.isReady() } returns false
            coEvery { it.download(any()) } coAnswers {
                gate.await()
                Result.success(Unit)
            }
        }
        val downloads = buildDownloads(
            gigaAm = v3Missing,
            asrManager = asrRouting(v3 = v3Missing, v4 = v4Missing),
        )
        val vm = buildViewModel(downloads = downloads)
        vm.attach(FakeSettingsPort(SettingsUiState(loaded = true, ttsSource = "offline", ttsVoice = "irina")))
        advanceUntilIdle() // let attach read the loaded settings before the driver chooses
        vm.next() // LANGUAGE -> MODE
        advanceUntilIdle()
        vm.chooseMode(SetupMode.OFFLINE)
        advanceUntilIdle()

        advanceSteps(vm, 2) // MODE -> VOICE -> RECOGNITION
        assertEquals(SetupStep.RECOGNITION, vm.state.value.step)
        assertTrue(vm.state.value.canAdvance)
        coVerify(exactly = 1) { v4Missing.download(any()) }
        coVerify(exactly = 0) { v3Missing.download(any()) }
        coVerify(exactly = 0) { v3Missing.downloadVad(any()) }

        gate.complete(Unit)
        advanceUntilIdle()

        // Already ready: no download started
        val v3Ready = mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.isReady() } returns false
        }
        val v4Ready = mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.isReady() } returns true
        }
        val vmReady = buildViewModel(
            downloads = buildDownloads(
                gigaAm = v3Ready,
                asrManager = asrRouting(v3 = v3Ready, v4 = v4Ready),
            ),
        )
        vmReady.attach(FakeSettingsPort(SettingsUiState(loaded = true, ttsSource = "offline", ttsVoice = "irina")))
        advanceUntilIdle() // let attach read the loaded settings before the driver chooses
        vmReady.next() // LANGUAGE -> MODE
        advanceUntilIdle()
        vmReady.chooseMode(SetupMode.OFFLINE)
        advanceUntilIdle()

        advanceSteps(vmReady, 2) // -> RECOGNITION
        assertEquals(SetupStep.RECOGNITION, vmReady.state.value.step)
        assertTrue(vmReady.state.value.canAdvance)
        coVerify(exactly = 0) { v4Ready.download(any()) }
        coVerify(exactly = 0) { v3Ready.download(any()) }
        coVerify(exactly = 0) { v3Ready.downloadVad(any()) }
    }

    @Test
    fun `entering RECOGNITION for Russian with ready v3 and VAD starts no download and counts as ready`() =
        runTest(testDispatcher) {
            val v3Ready = mockk<GigaAmModelManager>(relaxed = true).also {
                every { it.isReady() } returns true
                every { it.isVadReady() } returns true
            }
            val v4Missing = mockk<GigaAmModelManager>(relaxed = true).also {
                every { it.isReady() } returns false
                every { it.isVadReady() } returns true
            }
            val downloads = buildDownloads(
                gigaAm = v3Ready,
                asrManager = asrRouting(v3 = v3Ready, v4 = v4Missing),
            )
            val vm = buildViewModel(downloads = downloads)
            vm.attach(FakeSettingsPort(SettingsUiState(loaded = true, ttsSource = "offline", ttsVoice = "irina")))
            advanceUntilIdle()
            assertEquals(setOf(AsrModelSpec.GIGAAM_V3_RU.id), downloads.state.value.asrReady)
            assertTrue(downloads.state.value.vadReady)

            vm.next() // LANGUAGE -> MODE
            advanceUntilIdle()
            vm.chooseMode(SetupMode.OFFLINE)
            advanceUntilIdle()
            advanceSteps(vm, 2) // MODE -> VOICE -> RECOGNITION

            assertEquals(SetupStep.RECOGNITION, vm.state.value.step)
            assertTrue(vm.state.value.canAdvance)
            assertTrue(downloads.state.value.asrProgress.isEmpty())
            assertEquals(-1, downloads.state.value.vadProgress)
            coVerify(exactly = 0) { v4Missing.download(any()) }
            coVerify(exactly = 0) { v3Ready.download(any()) }
            coVerify(exactly = 0) { v3Ready.downloadVad(any()) }
        }

    @Test
    fun `BUTTON enables voice immediately when mic allowed and waits for permission otherwise`() = runTest(testDispatcher) {
        // Allowed on entry
        val allowedPort = FakeSettingsPort(SettingsUiState(loaded = true, ttsSource = "offline", ttsVoice = "irina"))
        val vmAllowed = buildViewModel(micGranted = { true })
        vmAllowed.attach(allowedPort)
        advanceUntilIdle() // let attach read the loaded settings before the driver chooses
        vmAllowed.next() // LANGUAGE -> MODE
        advanceUntilIdle()
        vmAllowed.chooseMode(SetupMode.OFFLINE)
        advanceUntilIdle()
        advanceSteps(vmAllowed, 3) // MODE -> VOICE -> RECOGNITION -> BUTTON

        assertEquals(SetupStep.BUTTON, vmAllowed.state.value.step)
        assertFalse(vmAllowed.state.value.micNeeded)
        assertTrue(vmAllowed.state.value.canAdvance)
        assertEquals(listOf(true), allowedPort.voiceEnabledCalls)

        // Unrelated emission during the same visit must not re-invoke setVoiceEnabled
        allowedPort.settings.value = allowedPort.settings.value.copy(voiceKeycode = 135)
        advanceUntilIdle()
        assertEquals(listOf(true), allowedPort.voiceEnabledCalls)

        // Denied on entry, then granted via onMicPermission
        var allowed = false
        val deniedPort = FakeSettingsPort(SettingsUiState(loaded = true, ttsSource = "offline", ttsVoice = "irina"))
        val vmDenied = buildViewModel(micGranted = { allowed })
        vmDenied.attach(deniedPort)
        advanceUntilIdle() // let attach read the loaded settings before the driver chooses
        vmDenied.next() // LANGUAGE -> MODE
        advanceUntilIdle()
        vmDenied.chooseMode(SetupMode.OFFLINE)
        advanceUntilIdle()
        advanceSteps(vmDenied, 3) // -> BUTTON

        assertEquals(SetupStep.BUTTON, vmDenied.state.value.step)
        assertTrue(vmDenied.state.value.micNeeded)
        assertTrue(vmDenied.state.value.canAdvance)
        assertTrue(deniedPort.voiceEnabledCalls.isEmpty())

        vmDenied.onMicPermission(false)
        advanceUntilIdle()
        assertTrue(vmDenied.state.value.micNeeded)
        assertTrue(vmDenied.state.value.canAdvance)
        assertTrue(deniedPort.voiceEnabledCalls.isEmpty())

        allowed = true
        vmDenied.onMicPermission(true)
        advanceUntilIdle()
        assertFalse(vmDenied.state.value.micNeeded)
        assertTrue(vmDenied.state.value.canAdvance)
        assertEquals(listOf(true), deniedPort.voiceEnabledCalls)
    }

    @Test
    fun `TEST applies mode on entry updates on mode switch and finish sets finished without reapplying`() = runTest(testDispatcher) {
        val port = FakeSettingsPort(
            SettingsUiState(
                loaded = true,
                openRouterApiKey = "sk",
                openRouterModel = "m",
                ttsSource = "offline",
                ttsVoice = "irina",
            ),
        )
        val vm = buildViewModel()
        vm.attach(port)
        advanceUntilIdle()

        // SMART -> TEST (7 next calls: LANGUAGE->MODE->CONN->KEY->VOICE->RECOGNITION->BUTTON->TEST)
        advanceSteps(vm, 7)
        assertEquals(SetupStep.TEST, vm.state.value.step)
        assertEquals(listOf(true), port.agentEnabledCalls)

        // Walk back to MODE, switch to OFFLINE, walk forward to TEST
        repeat(6) {
            vm.back()
            advanceUntilIdle()
        }
        assertEquals(SetupStep.MODE, vm.state.value.step)
        vm.chooseMode(SetupMode.OFFLINE)
        advanceSteps(vm, 4) // MODE->VOICE->RECOGNITION->BUTTON->TEST
        assertEquals(SetupStep.TEST, vm.state.value.step)
        assertEquals(listOf(true, false), port.agentEnabledCalls)

        vm.finish()
        advanceUntilIdle()
        assertTrue(vm.state.value.finished)
        assertEquals(listOf(true, false), port.agentEnabledCalls)
    }

    @Test
    fun `TEST reflects only journal entries recorded after TEST opened and hides detail`() = runTest(testDispatcher) {
        val journal = VoiceJournal(file = null)
        nowMs = 1_000L
        journal.add(
            VoiceJournalEntry(
                timestampMs = nowMs,
                transcript = "до мастера",
                route = VoiceJournalEntry.Route.NLU,
                detail = "old",
                outcome = VoiceJournalEntry.Outcome.OK,
            ),
        )

        val vm = buildViewModel(journal = journal)
        vm.attach(FakeSettingsPort(SettingsUiState(loaded = true, ttsSource = "offline", ttsVoice = "irina")))
        advanceUntilIdle() // let attach read the loaded settings before the driver chooses
        vm.next() // LANGUAGE -> MODE
        advanceUntilIdle()
        vm.chooseMode(SetupMode.OFFLINE)
        advanceUntilIdle()

        nowMs = 2_000L
        advanceSteps(vm, 4) // -> TEST
        assertEquals(SetupStep.TEST, vm.state.value.step)
        assertNull(vm.state.value.testHeard)
        assertTrue(vm.state.value.canAdvance)

        // ERROR entry while on TEST
        nowMs = 3_000L
        journal.add(
            VoiceJournalEntry(
                timestampMs = nowMs,
                transcript = "",
                route = VoiceJournalEntry.Route.REFUSED,
                detail = "error",
                outcome = VoiceJournalEntry.Outcome.ERROR,
                reason = "модель ещё загружается",
            ),
        )
        advanceUntilIdle()
        assertEquals(false, vm.state.value.testOk)
        assertEquals("модель ещё загружается", vm.state.value.testReason)
        assertNull(vm.state.value.testAnswer)

        // Subsequent OK entry supersedes the ERROR entry
        nowMs = 4_000L
        journal.add(
            VoiceJournalEntry(
                timestampMs = nowMs,
                transcript = "какой заряд батареи",
                route = VoiceJournalEntry.Route.AGENT,
                detail = "agent detail",
                outcome = VoiceJournalEntry.Outcome.OK,
                answer = "Заряд 78 процентов.",
            ),
        )
        advanceUntilIdle()
        assertEquals("какой заряд батареи", vm.state.value.testHeard)
        assertEquals("Заряд 78 процентов.", vm.state.value.testAnswer)
        assertEquals(true, vm.state.value.testOk)
        assertNull(vm.state.value.testReason)
    }

    @Test
    fun `TEST never shows the journal detail of a command without a spoken answer`() = runTest(testDispatcher) {
        val journal = VoiceJournal(file = null)
        val vm = buildViewModel(journal = journal)
        vm.attach(FakeSettingsPort(SettingsUiState(loaded = true, ttsSource = "offline", ttsVoice = "irina")))
        advanceUntilIdle()
        vm.next() // LANGUAGE -> MODE
        advanceUntilIdle()
        vm.chooseMode(SetupMode.OFFLINE)
        nowMs = 2_000L
        advanceSteps(vm, 4) // -> TEST

        nowMs = 5_000L
        journal.add(
            VoiceJournalEntry(
                timestampMs = nowMs,
                transcript = "открой окно",
                route = VoiceJournalEntry.Route.NLU,
                detail = "открой окно decodeMs=342",
                outcome = VoiceJournalEntry.Outcome.OK,
                answer = null,
            ),
        )
        advanceUntilIdle()
        assertEquals("открой окно", vm.state.value.testHeard)
        assertNull(vm.state.value.testAnswer)
        assertEquals(true, vm.state.value.testOk)
    }

    @Test
    fun `back navigates per active mode steps and stays on LANGUAGE`() = runTest(testDispatcher) {
        val port = FakeSettingsPort(
            SettingsUiState(
                loaded = true,
                openRouterApiKey = "sk",
                openRouterModel = "m",
                ttsSource = "gemini",
            ),
        )
        val vmSmart = buildViewModel()
        vmSmart.attach(port)
        advanceUntilIdle()
        advanceSteps(vmSmart, 4) // LANGUAGE -> MODE -> CONNECTION -> KEY -> VOICE
        assertEquals(SetupStep.VOICE, vmSmart.state.value.step)
        vmSmart.back()
        assertEquals(SetupStep.KEY, vmSmart.state.value.step)

        val vmOffline = buildViewModel()
        vmOffline.attach(FakeSettingsPort(SettingsUiState(loaded = true, ttsSource = "gemini")))
        advanceUntilIdle() // let attach read the loaded settings before the driver chooses
        vmOffline.next() // LANGUAGE -> MODE
        advanceUntilIdle()
        vmOffline.chooseMode(SetupMode.OFFLINE)
        advanceUntilIdle()
        vmOffline.next() // MODE -> VOICE
        advanceUntilIdle()
        assertEquals(SetupStep.VOICE, vmOffline.state.value.step)
        vmOffline.back()
        assertEquals(SetupStep.MODE, vmOffline.state.value.step)
        vmOffline.back()
        assertEquals(SetupStep.LANGUAGE, vmOffline.state.value.step)
        vmOffline.back()
        assertEquals(SetupStep.LANGUAGE, vmOffline.state.value.step)
    }

    @Test
    fun `walking up to BUTTON without entering TEST never calls setAgentEnabled`() = runTest(testDispatcher) {
        val port = FakeSettingsPort(
            SettingsUiState(
                loaded = true,
                openRouterApiKey = "sk",
                openRouterModel = "m",
                ttsSource = "gemini",
            ),
        )
        val vm = buildViewModel()
        vm.attach(port)
        advanceUntilIdle()

        advanceSteps(vm, 6) // LANGUAGE -> MODE -> CONNECTION -> KEY -> VOICE -> RECOGNITION -> BUTTON
        assertEquals(SetupStep.BUTTON, vm.state.value.step)
        assertTrue(port.agentEnabledCalls.isEmpty())
    }

    @Test
    fun `F4 VOICE step blocks advancing in OFFLINE when ttsSource is gemini and allows when OFFLINE or SMART`() =
        runTest(testDispatcher) {
            val offlinePort = FakeSettingsPort(
                SettingsUiState(loaded = true, ttsSource = "gemini", ttsVoice = "irina"),
            )
            val vmOffline = buildViewModel()
            vmOffline.attach(offlinePort)
            advanceUntilIdle()
            vmOffline.next() // LANGUAGE -> MODE
            advanceUntilIdle()
            vmOffline.chooseMode(SetupMode.OFFLINE)
            vmOffline.next() // MODE -> VOICE
            advanceUntilIdle()

            assertEquals(SetupStep.VOICE, vmOffline.state.value.step)
            assertFalse(vmOffline.state.value.canAdvance)

            offlinePort.settings.value = offlinePort.settings.value.copy(ttsSource = TtsRouter.OFFLINE)
            advanceUntilIdle()
            assertTrue(vmOffline.state.value.canAdvance)

            val smartPort = FakeSettingsPort(
                SettingsUiState(
                    loaded = true,
                    openRouterApiKey = "sk",
                    openRouterModel = "m",
                    ttsSource = "gemini",
                ),
            )
            val vmSmart = buildViewModel()
            vmSmart.attach(smartPort)
            advanceUntilIdle()
            advanceSteps(vmSmart, 4) // LANGUAGE -> MODE -> CONNECTION -> KEY -> VOICE

            assertEquals(SetupStep.VOICE, vmSmart.state.value.step)
            assertTrue(vmSmart.state.value.canAdvance)
        }

    // --- Round E: language step, online-only locks, and per-language recognition ---

    @Test
    fun `attach initializes language from settings and next from LANGUAGE advances to MODE`() = runTest(testDispatcher) {
        val vm = buildViewModel()
        vm.attach(FakeSettingsPort(SettingsUiState(loaded = true, voiceLanguage = "en")))
        advanceUntilIdle()

        val s = vm.state.value
        assertEquals(SetupStep.LANGUAGE, s.step)
        assertEquals("en", s.language)
        assertTrue(s.canAdvance)
        assertEquals(8, s.steps.size)
        assertEquals(SetupStep.LANGUAGE, s.steps.first())

        vm.next()
        advanceUntilIdle()
        assertEquals(SetupStep.MODE, vm.state.value.step)

        vm.back()
        advanceUntilIdle()
        assertEquals(SetupStep.LANGUAGE, vm.state.value.step)

        vm.back()
        advanceUntilIdle()
        assertEquals(SetupStep.LANGUAGE, vm.state.value.step)
    }

    @Test
    fun `chooseLanguage updates language and port on LANGUAGE and ignores unknown codes or other steps`() =
        runTest(testDispatcher) {
            val port = FakeSettingsPort(SettingsUiState(loaded = true))
            val vm = buildViewModel()
            vm.attach(port)
            advanceUntilIdle()

            vm.chooseLanguage("en")
            advanceUntilIdle()
            assertEquals("en", vm.state.value.language)
            assertEquals(listOf("en"), port.voiceLanguageCalls)

            vm.chooseLanguage("xx")
            advanceUntilIdle()
            assertEquals("en", vm.state.value.language)
            assertEquals(listOf("en"), port.voiceLanguageCalls)

            vm.next() // LANGUAGE -> MODE
            advanceUntilIdle()
            assertEquals(SetupStep.MODE, vm.state.value.step)

            vm.chooseLanguage("ru")
            advanceUntilIdle()
            assertEquals("en", vm.state.value.language)
            assertEquals(listOf("en"), port.voiceLanguageCalls)
        }

    @Test
    fun `chooseLanguage to online-only language resets OFFLINE to SMART while preserving chosen LLM connection`() =
        runTest(testDispatcher) {
            val port = FakeSettingsPort(SettingsUiState(loaded = true))
            val vm = buildViewModel()
            vm.attach(port)
            advanceUntilIdle()

            advanceSteps(vm, 2) // LANGUAGE -> MODE -> CONNECTION
            vm.chooseConnection(LlmConnectionResolver.ID_GOOGLE)
            assertEquals(LlmConnectionResolver.ID_GOOGLE, vm.state.value.connection)

            vm.back() // -> MODE
            vm.chooseMode(SetupMode.OFFLINE)
            assertEquals(SetupMode.OFFLINE, vm.state.value.mode)

            vm.back() // -> LANGUAGE
            vm.chooseLanguage("de")
            advanceUntilIdle()

            val s = vm.state.value
            assertEquals("de", s.language)
            assertEquals(SetupMode.SMART, s.mode)
            assertEquals(LlmConnectionResolver.ID_GOOGLE, s.connection)
            assertEquals(
                listOf(
                    SetupStep.LANGUAGE,
                    SetupStep.MODE,
                    SetupStep.CONNECTION,
                    SetupStep.KEY,
                    SetupStep.VOICE,
                    SetupStep.RECOGNITION,
                    SetupStep.BUTTON,
                    SetupStep.TEST,
                ),
                s.steps,
            )
            assertEquals(listOf("de"), port.voiceLanguageCalls)
        }

    @Test
    fun `online-only language locks mode to SMART and forbids skipKey while allowing any LLM connection`() =
        runTest(testDispatcher) {
            val port = FakeSettingsPort(SettingsUiState(loaded = true))
            val vm = buildViewModel()
            vm.attach(port)
            advanceUntilIdle()

            vm.chooseLanguage("de")
            vm.next() // -> MODE
            advanceUntilIdle()

            vm.chooseMode(SetupMode.OFFLINE)
            assertEquals(SetupMode.SMART, vm.state.value.mode)
            assertEquals(8, vm.state.value.steps.size)

            vm.next() // -> CONNECTION
            advanceUntilIdle()
            assertEquals(SetupStep.CONNECTION, vm.state.value.step)

            vm.chooseConnection(LlmConnectionResolver.ID_GOOGLE)
            assertEquals(LlmConnectionResolver.ID_GOOGLE, vm.state.value.connection)

            vm.chooseConnection(LlmConnectionResolver.ID_CUSTOM)
            assertEquals(LlmConnectionResolver.ID_CUSTOM, vm.state.value.connection)

            vm.chooseConnection(LlmConnectionResolver.ID_OPENROUTER)
            assertEquals(LlmConnectionResolver.ID_OPENROUTER, vm.state.value.connection)

            vm.next() // -> KEY
            advanceUntilIdle()
            assertEquals(SetupStep.KEY, vm.state.value.step)

            vm.skipKey()
            advanceUntilIdle()
            assertEquals(SetupStep.KEY, vm.state.value.step)
            assertTrue(port.selectPrimaryConnCalls.isEmpty())
        }

    @Test
    fun `English allows OFFLINE mode and skipKey as today`() = runTest(testDispatcher) {
        val port = FakeSettingsPort(SettingsUiState(loaded = true))
        val vm = buildViewModel()
        vm.attach(port)
        advanceUntilIdle()

        vm.chooseLanguage("en")
        vm.next() // -> MODE
        advanceUntilIdle()

        vm.chooseMode(SetupMode.OFFLINE)
        assertEquals(SetupMode.OFFLINE, vm.state.value.mode)
        assertEquals(6, vm.state.value.steps.size)

        vm.chooseMode(SetupMode.SMART)
        assertEquals(SetupMode.SMART, vm.state.value.mode)

        advanceSteps(vm, 2) // MODE -> CONNECTION -> KEY
        assertEquals(SetupStep.KEY, vm.state.value.step)

        vm.skipKey()
        advanceUntilIdle()
        assertEquals(SetupStep.VOICE, vm.state.value.step)
        assertTrue(port.selectPrimaryConnCalls.isEmpty())
    }

    @Test
    fun `attach with online-only voiceLanguage overrides OFFLINE settings to SMART while keeping primaryConn`() =
        runTest(testDispatcher) {
            val port = FakeSettingsPort(
                SettingsUiState(
                    loaded = true,
                    voiceLanguage = "de",
                    agentEnabled = false,
                    voiceEnabled = true,
                    primaryConn = LlmConnectionResolver.ID_GOOGLE,
                ),
            )
            val vm = buildViewModel()
            vm.attach(port)
            advanceUntilIdle()

            val s = vm.state.value
            assertEquals("de", s.language)
            assertEquals(SetupMode.SMART, s.mode)
            assertEquals(LlmConnectionResolver.ID_GOOGLE, s.connection)
            assertEquals(SetupStep.LANGUAGE, s.step)
            assertEquals(8, s.steps.size)
        }

    @Test
    fun `entering RECOGNITION for English downloads v4 only when missing and never downloads v3`() =
        runTest(testDispatcher) {
            val v3Missing = mockk<GigaAmModelManager>(relaxed = true).also {
                every { it.isReady() } returns false
                coEvery { it.download(any()) } returns Result.success(Unit)
            }
            val v4Missing = mockk<GigaAmModelManager>(relaxed = true).also {
                every { it.isReady() } returns false
                coEvery { it.download(any()) } returns Result.success(Unit)
            }
            val downloadsMissing = buildDownloads(
                gigaAm = v3Missing,
                asrManager = asrRouting(v3 = v3Missing, v4 = v4Missing),
            )
            val vmMissing = buildViewModel(downloads = downloadsMissing)
            vmMissing.attach(
                FakeSettingsPort(SettingsUiState(loaded = true, ttsSource = "offline", ttsVoice = "mark")),
            )
            advanceUntilIdle()
            vmMissing.chooseLanguage("en")
            vmMissing.next() // -> MODE
            vmMissing.chooseMode(SetupMode.OFFLINE)
            advanceSteps(vmMissing, 2) // MODE -> VOICE -> RECOGNITION

            assertEquals(SetupStep.RECOGNITION, vmMissing.state.value.step)
            coVerify(exactly = 1) { v4Missing.download(any()) }
            coVerify(exactly = 0) { v3Missing.download(any()) }
            coVerify(exactly = 0) { v3Missing.downloadVad(any()) }

            val v3Ready = mockk<GigaAmModelManager>(relaxed = true).also {
                every { it.isReady() } returns false
            }
            val v4Ready = mockk<GigaAmModelManager>(relaxed = true).also {
                every { it.isReady() } returns true
            }
            val downloadsReady = buildDownloads(
                gigaAm = v3Ready,
                asrManager = asrRouting(v3 = v3Ready, v4 = v4Ready),
            )
            val vmReady = buildViewModel(downloads = downloadsReady)
            vmReady.attach(
                FakeSettingsPort(SettingsUiState(loaded = true, ttsSource = "offline", ttsVoice = "mark")),
            )
            advanceUntilIdle()
            vmReady.chooseLanguage("en")
            vmReady.next() // -> MODE
            vmReady.chooseMode(SetupMode.OFFLINE)
            advanceSteps(vmReady, 2) // MODE -> VOICE -> RECOGNITION

            assertEquals(SetupStep.RECOGNITION, vmReady.state.value.step)
            coVerify(exactly = 0) { v4Ready.download(any()) }
            coVerify(exactly = 0) { v3Ready.download(any()) }
            coVerify(exactly = 0) { v3Ready.downloadVad(any()) }
        }

    @Test
    fun `entering RECOGNITION for German downloads TinyASR DE when missing`() = runTest(testDispatcher) {
        val v3Unused = mockk<GigaAmModelManager>(relaxed = true)
        val deMissing = mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.isReady() } returns false
            coEvery { it.download(any()) } returns Result.success(Unit)
        }
        val vm = buildViewModel(
            downloads = buildDownloads(
                gigaAm = v3Unused,
                asrManager = { spec -> if (spec == AsrModelSpec.TINYASR_DE) deMissing else v3Unused },
            ),
        )
        vm.attach(
            FakeSettingsPort(
                SettingsUiState(loaded = true, openRouterApiKey = "sk", openRouterModel = "m", ttsSource = "gemini"),
            ),
        )
        advanceUntilIdle()
        vm.chooseLanguage("de")
        advanceSteps(vm, 5) // LANGUAGE -> MODE -> CONNECTION -> KEY -> VOICE -> RECOGNITION

        assertEquals(SetupStep.RECOGNITION, vm.state.value.step)
        coVerify(exactly = 1) { deMissing.download(any()) }
        coVerify(exactly = 0) { v3Unused.downloadVad(any()) }
        coVerify(exactly = 0) { v3Unused.download(any()) }
    }

    @Test
    fun `entering RECOGNITION for German skips download when TinyASR DE is already ready`() = runTest(testDispatcher) {
        val v3Unused = mockk<GigaAmModelManager>(relaxed = true)
        val deReady = mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.isReady() } returns true
        }
        val vm = buildViewModel(
            downloads = buildDownloads(
                gigaAm = v3Unused,
                asrManager = { spec -> if (spec == AsrModelSpec.TINYASR_DE) deReady else v3Unused },
            ),
        )
        vm.attach(
            FakeSettingsPort(
                SettingsUiState(loaded = true, openRouterApiKey = "sk", openRouterModel = "m", ttsSource = "gemini"),
            ),
        )
        advanceUntilIdle()
        vm.chooseLanguage("de")
        advanceSteps(vm, 5) // -> RECOGNITION

        assertEquals(SetupStep.RECOGNITION, vm.state.value.step)
        coVerify(exactly = 0) { deReady.download(any()) }
        coVerify(exactly = 0) { v3Unused.downloadVad(any()) }
    }

    @Test
    fun `DE with Google Direct blocks VOICE advance on Gemini without OpenRouter key and allows offline voice`() =
        runTest(testDispatcher) {
            val deMissing = mockk<GigaAmModelManager>(relaxed = true).also {
                every { it.isReady() } returns false
                coEvery { it.download(any()) } returns Result.success(Unit)
            }
            val port = FakeSettingsPort(
                SettingsUiState(loaded = true, googleApiKey = "g-key", ttsSource = "gemini", ttsVoice = "mark"),
            )
            val vm = buildViewModel(downloads = buildDownloads(asrManager = { deMissing }))
            vm.attach(port)
            advanceUntilIdle()

            vm.chooseLanguage("de")
            advanceSteps(vm, 2) // LANGUAGE -> MODE -> CONNECTION
            vm.chooseConnection(LlmConnectionResolver.ID_GOOGLE)
            advanceSteps(vm, 2) // CONNECTION -> KEY -> VOICE

            assertEquals(SetupStep.VOICE, vm.state.value.step)
            assertEquals(listOf(LlmConnectionResolver.ID_GOOGLE), port.selectPrimaryConnCalls)
            assertFalse(vm.state.value.canAdvance)

            // Switching to local offline voice unlocks VOICE and enables TTS.
            port.settings.value = port.settings.value.copy(ttsSource = TtsRouter.OFFLINE, ttsVoice = "mark")
            advanceUntilIdle()
            assertTrue(vm.state.value.canAdvance)

            vm.next() // -> RECOGNITION
            advanceUntilIdle()
            assertEquals(SetupStep.RECOGNITION, vm.state.value.step)
            assertEquals(listOf(true), port.ttsEnabledCalls)
            coVerify(exactly = 1) { deMissing.download(any()) }
        }

    @Test
    fun `KK with Custom LLM allows VOICE advance without OpenRouter key and disables TTS`() =
        runTest(testDispatcher) {
            val kkMissing = mockk<GigaAmModelManager>(relaxed = true).also {
                every { it.isReady() } returns false
                coEvery { it.download(any()) } returns Result.success(Unit)
            }
            val port = FakeSettingsPort(
                SettingsUiState(
                    loaded = true,
                    customBaseUrl = "https://llm.example/v1",
                    customApiKey = "sk-custom",
                    customModel = "m-custom",
                    ttsSource = "gemini",
                ),
            )
            val vm = buildViewModel(downloads = buildDownloads(asrManager = { kkMissing }))
            vm.attach(port)
            advanceUntilIdle()

            vm.chooseLanguage("kk")
            advanceSteps(vm, 2) // LANGUAGE -> MODE -> CONNECTION
            vm.chooseConnection(LlmConnectionResolver.ID_CUSTOM)
            advanceSteps(vm, 2) // CONNECTION -> KEY -> VOICE

            assertEquals(SetupStep.VOICE, vm.state.value.step)
            assertEquals(listOf(LlmConnectionResolver.ID_CUSTOM), port.selectPrimaryConnCalls)
            assertTrue(vm.state.value.canAdvance)

            vm.next() // -> RECOGNITION (disables TTS because KK has no local voice and OpenRouter key is absent)
            advanceUntilIdle()
            assertEquals(SetupStep.RECOGNITION, vm.state.value.step)
            assertEquals(listOf(false), port.ttsEnabledCalls)
            coVerify(exactly = 1) { kkMissing.download(any()) }
        }
}
