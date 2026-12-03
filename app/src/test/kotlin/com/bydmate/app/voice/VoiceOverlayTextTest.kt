package com.bydmate.app.voice

import com.bydmate.app.agent.AgentOrchestrator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceOverlayTextTest {

    private fun overlayBanners(lang: VoiceLanguage): List<String> = listOf(
        VoiceOverlayText.done(lang, "test"),
        VoiceOverlayText.running(lang, "test"),
        VoiceOverlayText.refused(lang, "test", "err"),
        VoiceOverlayText.error(lang, "err"),
        VoiceOverlayText.notUnderstood(lang, "test"),
        VoiceOverlayText.notUnderstoodBlank(lang),
    )

    private fun builtInReasons(lang: VoiceLanguage, placeName: String = "Home"): List<String> = listOf(
        VoiceOverlayText.internalError(lang),
        VoiceOverlayText.tempUnknown(lang),
        VoiceOverlayText.noNavigator(lang),
        VoiceOverlayText.routeFailed(lang),
        VoiceOverlayText.addressNotFound(lang, placeName),
        VoiceOverlayText.agentNotConfigured(lang),
    )

    @Test
    fun `russian outputs stay byte-identical to existing Russian overlay strings`() {
        assertEquals("Услышал: «закрой люк». Выполнено", VoiceOverlayText.done(VoiceLanguage.RU, "закрой люк"))
        assertEquals("Услышал: «домой». Выполняю", VoiceOverlayText.running(VoiceLanguage.RU, "домой"))
        assertEquals(
            "Услышал: «открой окно». Отказ: скорость",
            VoiceOverlayText.refused(VoiceLanguage.RU, "открой окно", "скорость"),
        )
        assertEquals("Отказ: сбой", VoiceOverlayText.error(VoiceLanguage.RU, "сбой"))
        assertEquals("Не понял: «бла»", VoiceOverlayText.notUnderstood(VoiceLanguage.RU, "бла"))
        assertEquals("Не понял", VoiceOverlayText.notUnderstoodBlank(VoiceLanguage.RU))
        assertEquals("внутренняя ошибка", VoiceOverlayText.internalError(VoiceLanguage.RU))
        assertEquals("Не знаю текущую температуру", VoiceOverlayText.tempUnknown(VoiceLanguage.RU))
        assertEquals("Навигатор не установлен", VoiceOverlayText.noNavigator(VoiceLanguage.RU))
        assertEquals("Не получилось построить маршрут", VoiceOverlayText.routeFailed(VoiceLanguage.RU))
        assertEquals(
            "Адрес «Дом» не найден. Добавь Место «Дом» в BYDMate или сохрани точку «Дом» в навигаторе",
            VoiceOverlayText.addressNotFound(VoiceLanguage.RU, "Дом"),
        )
        assertEquals(AgentOrchestrator.NOT_CONFIGURED_TEXT, VoiceOverlayText.agentNotConfigured(VoiceLanguage.RU))
    }

    @Test
    fun `every non-Russian language formats all six overlay banners without Russian boilerplate`() {
        val nonRussian = VoiceLanguage.entries.filter { it != VoiceLanguage.RU }
        assertEquals(10, nonRussian.size)
        for (lang in nonRussian) {
            val done = VoiceOverlayText.done(lang, "test")
            assertTrue("$lang done missing transcript: $done", "test" in done)
            assertTrue("$lang done missing label: $done", lang.done in done)
            assertFalse("$lang done has RU boilerplate: $done", "Услышал" in done || "Выполнено" in done)

            val running = VoiceOverlayText.running(lang, "test")
            assertTrue("$lang running blank", running.isNotBlank())
            assertTrue("$lang running missing transcript: $running", "test" in running)
            assertFalse("$lang running has RU boilerplate: $running", "Услышал" in running || "Выполняю" in running)

            val refused = VoiceOverlayText.refused(lang, "test", "err")
            assertTrue("$lang refused missing transcript: $refused", "test" in refused)
            assertTrue("$lang refused missing reason: $refused", "err" in refused)
            assertTrue("$lang refused missing failed label: $refused", lang.failed in refused)
            assertFalse("$lang refused has RU boilerplate: $refused", "Услышал" in refused || "Отказ" in refused)

            val error = VoiceOverlayText.error(lang, "err")
            assertTrue("$lang error missing reason: $error", "err" in error)
            assertTrue("$lang error missing failed label: $error", lang.failed in error)
            assertFalse("$lang error has RU boilerplate: $error", "Отказ" in error)

            val notUnderstood = VoiceOverlayText.notUnderstood(lang, "test")
            assertTrue("$lang notUnderstood missing transcript: $notUnderstood", "test" in notUnderstood)
            assertTrue("$lang notUnderstood missing label: $notUnderstood", lang.notUnderstood in notUnderstood)
            assertFalse("$lang notUnderstood has RU boilerplate: $notUnderstood", "Не понял" in notUnderstood)

            assertEquals("$lang notUnderstoodBlank", lang.notUnderstood, VoiceOverlayText.notUnderstoodBlank(lang))
        }
    }

    @Test
    fun `every non-Russian language has non-blank localized built-in error reasons with no Cyrillic on Latin or Arabic scripts`() {
        val ruReasons = builtInReasons(VoiceLanguage.RU, "Home")
        val cyrillic = Regex("[\\u0400-\\u04FF]")
        val latinAndArabic = setOf(
            VoiceLanguage.EN, VoiceLanguage.ES, VoiceLanguage.PL, VoiceLanguage.RO,
            VoiceLanguage.UZ, VoiceLanguage.AR, VoiceLanguage.DE, VoiceLanguage.TR,
        )

        for (lang in VoiceLanguage.entries.filter { it != VoiceLanguage.RU }) {
            val reasons = builtInReasons(lang, "Home")
            reasons.zip(ruReasons).forEach { (localized, russian) ->
                assertTrue("$lang reason is blank", localized.isNotBlank())
                assertNotEquals("$lang reason matches RU: $localized", russian, localized)
            }
            val addressMsg = VoiceOverlayText.addressNotFound(lang, "Home")
            assertTrue("$lang addressNotFound missing Home: $addressMsg", "Home" in addressMsg)
            assertNotEquals(VoiceOverlayText.addressNotFound(VoiceLanguage.RU, "Дом"), addressMsg)

            if (lang in latinAndArabic) {
                (overlayBanners(lang) + reasons).forEach { text ->
                    assertFalse("$lang contains Cyrillic: $text", cyrillic.containsMatchIn(text))
                }
            }
        }
    }

    @Test
    fun `localizeKnownError translates AgentOrchestrator NOT_CONFIGURED_TEXT and preserves arbitrary messages`() {
        assertEquals(
            AgentOrchestrator.NOT_CONFIGURED_TEXT,
            VoiceOverlayText.localizeKnownError(VoiceLanguage.RU, AgentOrchestrator.NOT_CONFIGURED_TEXT),
        )
        for (lang in VoiceLanguage.entries.filter { it != VoiceLanguage.RU }) {
            val localized = VoiceOverlayText.localizeKnownError(lang, AgentOrchestrator.NOT_CONFIGURED_TEXT)
            assertEquals("$lang localizeKnownError", VoiceOverlayText.agentNotConfigured(lang), localized)
            assertNotEquals("$lang localizeKnownError still RU", AgentOrchestrator.NOT_CONFIGURED_TEXT, localized)
        }
        for (lang in VoiceLanguage.entries) {
            assertEquals(
                "$lang preserves HTTP 503",
                "HTTP 503",
                VoiceOverlayText.localizeKnownError(lang, "HTTP 503"),
            )
        }
    }

    private val latinAndArabicLanguages = setOf(
        VoiceLanguage.EN, VoiceLanguage.ES, VoiceLanguage.PL, VoiceLanguage.RO,
        VoiceLanguage.UZ, VoiceLanguage.AR, VoiceLanguage.DE, VoiceLanguage.TR,
    )
    private val cyrillicPattern = Regex("[\\u0400-\\u04FF]")

    @Test
    fun `localizeKnownError translates all built-in AgentOrchestrator errors for every non-Russian language`() {
        val rawErrors = listOf(
            AgentOrchestrator.NO_CONNECTION_TEXT,
            AgentOrchestrator.EMPTY_REPLY_TEXT,
            AgentOrchestrator.LOOP_TEXT,
            AgentOrchestrator.TOO_MANY_TOOL_ROUNDS_TEXT,
        )
        for (raw in rawErrors) {
            assertEquals(raw, VoiceOverlayText.localizeKnownError(VoiceLanguage.RU, raw))
            for (lang in VoiceLanguage.entries.filter { it != VoiceLanguage.RU }) {
                val localized = VoiceOverlayText.localizeKnownError(lang, raw)
                assertTrue("$lang localized error is blank for $raw", localized.isNotBlank())
                assertNotEquals("$lang localized error still RU: $raw", raw, localized)
                if (lang in latinAndArabicLanguages) {
                    assertFalse(
                        "$lang localized error contains Cyrillic: $localized",
                        cyrillicPattern.containsMatchIn(localized),
                    )
                }
            }
        }
    }

    @Test
    fun `homeWorkPlaceName returns localized names for home and work across all languages`() {
        assertEquals("Дом", VoiceOverlayText.homeWorkPlaceName(VoiceLanguage.RU, "home"))
        assertEquals("Работа", VoiceOverlayText.homeWorkPlaceName(VoiceLanguage.RU, "work"))
        assertEquals("Home", VoiceOverlayText.homeWorkPlaceName(VoiceLanguage.EN, "home"))
        assertEquals("Work", VoiceOverlayText.homeWorkPlaceName(VoiceLanguage.EN, "work"))
        assertEquals("Casa", VoiceOverlayText.homeWorkPlaceName(VoiceLanguage.ES, "home"))
        assertEquals("Trabajo", VoiceOverlayText.homeWorkPlaceName(VoiceLanguage.ES, "work"))
        assertNull(VoiceOverlayText.homeWorkPlaceName(VoiceLanguage.EN, "other"))

        for (lang in VoiceLanguage.entries) {
            for (shortcut in listOf("home", "work")) {
                val name = VoiceOverlayText.homeWorkPlaceName(lang, shortcut)
                assertTrue("$lang $shortcut is null or blank", !name.isNullOrBlank())
                if (lang in latinAndArabicLanguages) {
                    assertFalse(
                        "$lang $shortcut contains Cyrillic: $name",
                        cyrillicPattern.containsMatchIn(name!!),
                    )
                }
            }
        }
    }
}
