package com.bydmate.app.agent

import android.content.SharedPreferences
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.voice.AgentIdentity
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.VoiceLanguage
import com.bydmate.app.voice.VoiceOverlayText
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class Wave5CMemoryAndDialogTest {

    private class FakeBackend(
        val replies: ArrayDeque<Result<AgentReply>> = ArrayDeque(),
    ) : AgentBackend {
        val requests = mutableListOf<List<AgentMessage>>()
        override suspend fun isConfigured() = true
        override suspend fun chat(
            messages: List<AgentMessage>,
            tools: JSONArray?,
            onDelta: ((String) -> Unit)?,
        ): Result<AgentReply> {
            requests += messages
            return replies.removeFirstOrNull()
                ?: Result.failure(IllegalStateException("no scripted reply"))
        }
    }

    private fun fakePrefs(backing: MutableMap<String, Any?> = mutableMapOf()): SharedPreferences =
        object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = backing.toMutableMap()
            override fun getString(key: String, defValue: String?): String? = backing[key] as? String ?: defValue
            override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
                @Suppress("UNCHECKED_CAST") (backing[key] as? MutableSet<String>) ?: defValues
            override fun getInt(key: String, defValue: Int): Int = backing[key] as? Int ?: defValue
            override fun getLong(key: String, defValue: Long): Long = backing[key] as? Long ?: defValue
            override fun getFloat(key: String, defValue: Float): Float = backing[key] as? Float ?: defValue
            override fun getBoolean(key: String, defValue: Boolean): Boolean = backing[key] as? Boolean ?: defValue
            override fun contains(key: String): Boolean = backing.containsKey(key)
            override fun edit(): SharedPreferences.Editor = FakeEditor(backing)
            override fun registerOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?,
            ) { /* no-op */ }
            override fun unregisterOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?,
            ) { /* no-op */ }
        }

    private class FakeEditor(private val backing: MutableMap<String, Any?>) : SharedPreferences.Editor {
        private val pending = mutableMapOf<String, Any?>()
        private val removals = mutableSetOf<String>()
        private var clear = false
        override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
            apply { pending[key] = values }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
        override fun remove(key: String): SharedPreferences.Editor = apply { removals.add(key) }
        override fun clear(): SharedPreferences.Editor = apply { clear = true }
        override fun commit(): Boolean {
            apply()
            return true
        }
        override fun apply() {
            if (clear) backing.clear()
            removals.forEach { backing.remove(it) }
            backing.putAll(pending)
            pending.clear()
            removals.clear()
            clear = false
        }
    }

    private val tools = mockk<AgentTools>()
    private val repo = mockk<SettingsRepository>()
    private var clock = 1_000_000L

    private fun orchestrator(
        backend: AgentBackend,
        language: VoiceLanguage = VoiceLanguage.RU,
    ): AgentOrchestrator {
        coEvery { repo.isAgentEnabled() } returns true
        coEvery { tools.schemas() } returns JSONArray()
        return AgentOrchestrator(
            backend,
            tools,
            repo,
            identity = { AgentIdentity("", AgentPersona.NAVIGATOR, language = language) },
        ).also { it.nowMs = { clock } }
    }

    private fun answer(text: String) = Result.success(AgentReply(text, emptyList()))
    private fun toolCall(name: String) = Result.success(AgentReply(null, listOf(AgentToolCall("c1", name, "{}"))))

    private fun localAt(hour: Int, minute: Int, dayOffset: Int = 0): Long = Calendar.getInstance().apply {
        set(2026, Calendar.SEPTEMBER, 14, hour, minute, 0)
        set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_YEAR, dayOffset)
    }.timeInMillis

    @Test fun `driver memory slot keys and fromKey lookup`() {
        val expected = mapOf(
            "name" to DriverMemory.Slot.NAME,
            "climate_pref" to DriverMemory.Slot.CLIMATE_PREF,
            "seat_pref" to DriverMemory.Slot.SEAT_PREF,
            "charge_pref" to DriverMemory.Slot.CHARGE_PREF,
            "nav_pref" to DriverMemory.Slot.NAV_PREF,
        )
        assertEquals(expected.size, DriverMemory.Slot.entries.size)
        expected.forEach { (key, slot) ->
            assertEquals(key, slot.key)
            assertEquals(slot, DriverMemory.Slot.fromKey(key))
        }
        assertNull(DriverMemory.Slot.fromKey("unknown"))
        assertNull(DriverMemory.Slot.fromKey(null))
    }

    @Test fun `driver memory v1 to v2 migration assigns stable IDs and saves v2 on mutation`() {
        val backing = mutableMapOf<String, Any?>(
            DriverMemory.KEY_FACTS to JSONArray(listOf("Водителя зовут Андрей", "Любит 22 градуса")).toString(),
        )
        val mem = DriverMemory(fakePrefs(backing))
        assertEquals(listOf("Водителя зовут Андрей", "Любит 22 градуса"), mem.facts())
        assertEquals(listOf("f1", "f2"), mem.entries().map { it.id })

        mem.remember("Ездит на работу в центр")
        val rawSaved = backing[DriverMemory.KEY_FACTS] as String
        assertTrue(rawSaved, rawSaved.trim().startsWith("{"))
        JSONObject(rawSaved)

        val reloaded = DriverMemory(fakePrefs(backing))
        assertEquals(listOf("f1", "f2", "f3"), reloaded.entries().map { it.id })
        assertEquals("Ездит на работу в центр", reloaded.entries().last().text)
    }

    @Test fun `driver memory pinned slots survive 13th plus free fact`() {
        val mem = DriverMemory(prefs = null)
        mem.remember("Андрей", slot = DriverMemory.Slot.NAME, nowMs = 500L)
        repeat(15) { i -> mem.remember("факт $i", nowMs = 1_000L + i) }

        assertEquals(DriverMemory.MAX_FACTS, mem.entries().size)
        assertFalse(mem.entries().any { it.text == "факт 0" })
        assertTrue(mem.entries().any { it.text == "факт 14" })
        assertEquals("Андрей", mem.slot(DriverMemory.Slot.NAME))
        assertEquals(mapOf(DriverMemory.Slot.NAME to "Андрей"), mem.slots())
        assertTrue(mem.promptBlock().contains("Андрей"))
    }

    @Test fun `driver memory updates slot and replaceId in place`() {
        val mem = DriverMemory(prefs = null)
        mem.remember("20 градусов", slot = DriverMemory.Slot.CLIMATE_PREF)
        mem.remember("22 градуса", slot = DriverMemory.Slot.CLIMATE_PREF)
        assertEquals(1, mem.slots().size)
        assertEquals("22 градуса", mem.slot(DriverMemory.Slot.CLIMATE_PREF))

        mem.remember("старый текст", nowMs = 100L)
        val entry = mem.entries().single()
        mem.remember("новый текст", replaceId = entry.id, nowMs = 200L)
        assertEquals(1, mem.entries().size)
        assertEquals(entry.id, mem.entries().single().id)
        assertEquals("новый текст", mem.entries().single().text)
    }

    @Test fun `driver memory forgetById and clearSlot remove only targeted entries`() {
        val mem = DriverMemory(prefs = null)
        mem.remember("первый")
        mem.remember("второй")
        mem.remember("подогрев 2", slot = DriverMemory.Slot.SEAT_PREF)

        assertTrue(mem.forgetById("f1"))
        assertEquals(listOf("второй"), mem.entries().map { it.text })
        assertFalse(mem.forgetById("f1"))

        assertTrue(mem.clearSlot(DriverMemory.Slot.SEAT_PREF))
        assertNull(mem.slot(DriverMemory.Slot.SEAT_PREF))
        assertFalse(mem.clearSlot(DriverMemory.Slot.SEAT_PREF))
    }

    @Test fun `agent tools remember_fact and forget_fact support slot replace_id and id`() = runTest {
        val memory = DriverMemory(prefs = null)
        val t = agentTools().also { it.injectDriverMemory(memory) }

        t.execute(AgentToolCall("1", "remember_fact", """{"fact":"Андрей","slot":"name"}"""))
        assertEquals("Андрей", memory.slot(DriverMemory.Slot.NAME))

        t.execute(AgentToolCall("2", "remember_fact", """{"fact":"исходный"}"""))
        val id = memory.entries().single().id
        t.execute(AgentToolCall("3", "remember_fact", """{"fact":"обновлено","replace_id":"$id"}"""))
        assertEquals(1, memory.entries().size)
        assertEquals("обновлено", memory.entries().single().text)

        t.execute(AgentToolCall("4", "forget_fact", """{"id":"$id"}"""))
        assertTrue(memory.entries().isEmpty())
        assertEquals("Андрей", memory.slot(DriverMemory.Slot.NAME))
    }

    @Test fun `day memory 12h sliding window crosses midnight and includes HH mm`() {
        assertEquals(12L * 3600_000L, DayMemory.WINDOW_MS)
        val m = DayMemory(prefs = null)
        m.record("сколько до дома", "Сто километров", localAt(23, 30, dayOffset = 0))

        val block = m.promptBlock(localAt(0, 30, dayOffset = 1))
        assertTrue(block, block.contains("сколько до дома"))
        assertTrue(block, block.contains("23:30"))

        val expired = m.promptBlock(localAt(12, 30, dayOffset = 1))
        assertEquals("", expired)
    }

    @Test fun `day memory skips trivial short-circuit replies`() {
        val m = DayMemory(prefs = null)
        listOf("Готово", "Готово.", "Done", "Done.", "OK").forEach { reply ->
            m.record("закрой окна", reply, localAt(10, 0))
        }
        assertTrue(m.facts().isEmpty())
        assertEquals("", m.promptBlock(localAt(10, 5)))
    }

    @Test fun `orchestrator compacts old tool results over 400 bytes while keeping recent follow-up turns verbatim`() = runTest {
        val largeJson = """{"stations":[{"name":"${"A".repeat(1500)}"}]}"""
        coEvery { tools.execute(any(), any()) } returns largeJson
        val backend = FakeBackend(
            replies = ArrayDeque(listOf(
                toolCall("find_chargers"),
                answer("Нашёл станцию."),
                answer("Вот вторая."),
                answer("Вот третья."),
                answer("Вот четвёртая."),
            )),
        )
        val orch = orchestrator(backend)

        orch.ask("найди зарядки")
        val freshTool = backend.requests[1].filterIsInstance<AgentMessage.Tool>().single()
        assertEquals(largeJson, freshTool.content)

        // Immediate follow-ups (turns 2 and 3) keep tool results verbatim so coordinates survive.
        orch.ask("покажи ещё")
        assertEquals(largeJson, backend.requests.last().filterIsInstance<AgentMessage.Tool>().single().content)
        orch.ask("а про первую?")
        assertEquals(largeJson, backend.requests.last().filterIsInstance<AgentMessage.Tool>().single().content)

        // Turn 4+: older tool output is compacted to <= 320 UTF-8 bytes.
        orch.ask("а какая погода?")
        val replayedTool = backend.requests.last().filterIsInstance<AgentMessage.Tool>().single()
        assertTrue("${replayedTool.content.length} chars", replayedTool.content.length <= 320)
        assertTrue(replayedTool.content, replayedTool.content.contains("\"compacted\":true"))
    }

    @Test fun `orchestrator noteAction after ask preserves role alternation`() = runTest {
        val backend = FakeBackend(replies = ArrayDeque(listOf(answer("80%"), answer("Закрыл"))))
        val orch = orchestrator(backend)

        orch.ask("какой заряд?")
        orch.noteAction("открыл окно")
        orch.ask("а теперь закрой")

        val nonSystem = backend.requests.last().filter { it !is AgentMessage.System }
        assertTrue(nonSystem.first() is AgentMessage.User)
        assertTrue(nonSystem.zipWithNext().none { (a, b) -> a is AgentMessage.Assistant && b is AgentMessage.Assistant })
        assertTrue(nonSystem.any { it is AgentMessage.User && it.content.contains("открыл окно") })
    }

    @Test fun `orchestrator expectsFollowUp returns true after read-only tools and false after controls`() = runTest {
        val readOnly = listOf(
            "find_chargers" to """{"ok":true}""",
            "list_places" to """{"ok":true}""",
            "list_automations" to """{"ok":true}""",
            "show_on_map" to """{"ok":true}""",
            "navigate_to" to """{"ok":true,"charge_note":"по пути зарядка"}""",
            "get_car_health" to """{"ok":true}""",
            "get_app_status" to """{"ok":true}""",
            "search_app_help" to """{"ok":true}""",
        )
        for ((tool, payload) in readOnly) {
            coEvery { tools.execute(any(), any()) } returns payload
            val orch = orchestrator(FakeBackend(ArrayDeque(listOf(toolCall(tool), answer("Уточнить?")))))
            orch.ask("запрос")
            assertTrue("expectsFollowUp must be true after $tool", orch.expectsFollowUp())
        }
        for (tool in listOf("vehicle_control", "headunit_control", "media_volume", "get_vehicle_state")) {
            coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
            val orch = orchestrator(FakeBackend(ArrayDeque(listOf(toolCall(tool), answer("Готово?")))))
            orch.ask("команда")
            assertFalse("expectsFollowUp must be false after $tool", orch.expectsFollowUp())
        }
    }

    @Test fun `voice overlay fillers cover all 11 languages and slow tools trigger onFiller in non-RU`() = runTest {
        val nonCyrillic = setOf(
            VoiceLanguage.EN, VoiceLanguage.ES, VoiceLanguage.PL, VoiceLanguage.RO,
            VoiceLanguage.DE, VoiceLanguage.TR, VoiceLanguage.UZ, VoiceLanguage.AR,
        )
        for (lang in VoiceLanguage.entries) {
            val filler = VoiceOverlayText.filler(lang, "web_search")
            assertTrue("$lang filler blank", filler.isNotBlank())
            if (lang in nonCyrillic) {
                assertFalse("$lang filler has Cyrillic: $filler", filler.any { it in '\u0400'..'\u04FF' })
            }
        }
        coEvery { tools.execute(any(), any()) } returns """{"ok":true}"""
        for (tool in listOf("web_search", "find_chargers", "get_weather", "where_am_i")) {
            val fillers = mutableListOf<String>()
            val orch = orchestrator(
                FakeBackend(ArrayDeque(listOf(toolCall(tool), answer("Done.")))),
                language = VoiceLanguage.EN,
            )
            orch.ask("check", onFiller = { fillers += it }, onSentence = {})
            assertEquals("Expected filler for $tool in EN", 1, fillers.size)
            assertFalse(fillers[0].any { it in '\u0400'..'\u04FF' })
        }
    }

    @Test fun `orchestrator System0 aligns target language for DE and EN and keeps RU byte-identical`() = runTest {
        val ruBackend = FakeBackend(ArrayDeque(listOf(answer("Готово"))))
        orchestrator(ruBackend, VoiceLanguage.RU).ask("какой заряд")
        val ruSys0 = (ruBackend.requests.single().first() as AgentMessage.System).content
        assertEquals(AgentOrchestrator.SYSTEM_PROMPT, ruSys0)

        val deBackend = FakeBackend(ArrayDeque(listOf(answer("Fertig."))))
        orchestrator(deBackend, VoiceLanguage.DE).ask("wie ist der akku")
        val deSys0 = (deBackend.requests.single().first() as AgentMessage.System).content
        assertFalse(deSys0.contains("отвечай по-русски"))
        assertTrue(deSys0, deSys0.contains("German"))

        val enBackend = FakeBackend(ArrayDeque(listOf(answer("Done."))))
        orchestrator(enBackend, VoiceLanguage.EN).ask("battery level")
        val enSys0 = (enBackend.requests.single().first() as AgentMessage.System).content
        assertFalse(enSys0.contains("отвечай по-русски"))
        assertTrue(enSys0, enSys0.contains("English"))
    }
}
