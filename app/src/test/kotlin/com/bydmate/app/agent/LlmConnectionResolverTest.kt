package com.bydmate.app.agent

import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LlmConnectionResolverTest {

    private val settings = mockk<SettingsRepository>()
    private val resolver = LlmConnectionResolver(settings)

    private fun stub(vararg pairs: Pair<String, String>) {
        coEvery { settings.getString(any(), any()) } answers {
            pairs.toMap()[firstArg()] ?: secondArg()
        }
    }

    @Test
    fun `openrouter configured when key and model set`() = runTest {
        stub(
            SettingsRepository.KEY_OPENROUTER_API_KEY to "sk-or-1",
            SettingsRepository.KEY_OPENROUTER_MODEL to "z-ai/glm-4.6",
        )
        val c = resolver.get(LlmConnectionResolver.ID_OPENROUTER)!!
        assertEquals("OpenRouter", c.label)
        assertEquals("https://openrouter.ai/api/v1", c.baseUrl)
        assertEquals("z-ai/glm-4.6", c.model)
    }

    @Test
    fun `openrouter without model is not configured`() = runTest {
        stub(SettingsRepository.KEY_OPENROUTER_API_KEY to "sk-or-1")
        assertNull(resolver.get(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test
    fun `google needs only a key and defaults to gemini-3_5-flash-lite`() = runTest {
        stub(SettingsRepository.KEY_GOOGLE_API_KEY to "g")
        val c = resolver.get(LlmConnectionResolver.ID_GOOGLE)
        assertEquals(
            LlmConnection(
                id = "google",
                label = "Google",
                baseUrl = LlmConnectionResolver.GOOGLE_BASE_URL,
                apiKey = "g",
                model = LlmConnectionResolver.DEFAULT_GOOGLE_MODEL,
            ),
            c,
        )
        assertEquals("https://generativelanguage.googleapis.com/v1beta/openai", c!!.baseUrl)
        assertEquals("gemini-3.5-flash-lite", c.model)
    }

    @Test
    fun `google uses custom model when configured`() = runTest {
        stub(
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
            SettingsRepository.KEY_GOOGLE_MODEL to "gemini-4-hydrogen",
        )
        assertEquals("gemini-4-hydrogen", resolver.get(LlmConnectionResolver.ID_GOOGLE)!!.model)
    }

    @Test
    fun `google without key is not configured`() = runTest {
        stub(SettingsRepository.KEY_GOOGLE_MODEL to "gemini-4-hydrogen")
        assertNull(resolver.get(LlmConnectionResolver.ID_GOOGLE))
    }

    @Test
    fun `custom needs url key and model, trailing slash trimmed, blank name defaults`() = runTest {
        stub(
            SettingsRepository.KEY_CUSTOM_BASE_URL to "https://api.deepseek.com/v1/",
            SettingsRepository.KEY_CUSTOM_API_KEY to "dk",
            SettingsRepository.KEY_CUSTOM_MODEL to "deepseek-chat",
        )
        val c = resolver.get(LlmConnectionResolver.ID_CUSTOM)!!
        assertEquals("https://api.deepseek.com/v1", c.baseUrl)
        assertEquals("Своё", c.label)
    }

    @Test
    fun `custom without model is not configured`() = runTest {
        stub(
            SettingsRepository.KEY_CUSTOM_BASE_URL to "https://x/v1",
            SettingsRepository.KEY_CUSTOM_API_KEY to "k",
        )
        assertNull(resolver.get(LlmConnectionResolver.ID_CUSTOM))
    }

    @Test
    fun `primary defaults to openrouter when key unset`() = runTest {
        stub(
            SettingsRepository.KEY_OPENROUTER_API_KEY to "sk",
            SettingsRepository.KEY_OPENROUTER_MODEL to "m",
        )
        assertEquals(LlmConnectionResolver.ID_OPENROUTER, resolver.primary()!!.id)
    }

    @Test
    fun `primary falls back to the only configured slot when the chosen one is unset (#172)`() = runTest {
        stub(
            SettingsRepository.KEY_CUSTOM_BASE_URL to "https://routerai.ru/v1",
            SettingsRepository.KEY_CUSTOM_API_KEY to "k",
            SettingsRepository.KEY_CUSTOM_MODEL to "m",
        )
        assertEquals(LlmConnectionResolver.ID_CUSTOM, resolver.primary()!!.id)
    }

    @Test
    fun `primary falls back when the chosen slot is not configured`() = runTest {
        stub(
            SettingsRepository.KEY_AGENT_PRIMARY_CONN to LlmConnectionResolver.ID_OPENROUTER,
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
        )
        assertEquals(LlmConnectionResolver.ID_GOOGLE, resolver.primary()!!.id)
    }

    @Test
    fun `primary resolves google when selected and configured`() = runTest {
        stub(
            SettingsRepository.KEY_AGENT_PRIMARY_CONN to LlmConnectionResolver.ID_GOOGLE,
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
        )
        assertEquals(LlmConnectionResolver.ID_GOOGLE, resolver.primary()!!.id)
    }

    @Test
    fun `fallback null when same as primary or unconfigured`() = runTest {
        stub(
            SettingsRepository.KEY_AGENT_PRIMARY_CONN to LlmConnectionResolver.ID_GOOGLE,
            SettingsRepository.KEY_AGENT_FALLBACK_CONN to LlmConnectionResolver.ID_GOOGLE,
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
        )
        assertNull(resolver.fallback())
    }

    @Test
    fun `fallback resolves distinct configured connection`() = runTest {
        stub(
            SettingsRepository.KEY_AGENT_PRIMARY_CONN to LlmConnectionResolver.ID_GOOGLE,
            SettingsRepository.KEY_AGENT_FALLBACK_CONN to LlmConnectionResolver.ID_OPENROUTER,
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
            SettingsRepository.KEY_OPENROUTER_API_KEY to "sk",
            SettingsRepository.KEY_OPENROUTER_MODEL to "m",
        )
        assertEquals(LlmConnectionResolver.ID_OPENROUTER, resolver.fallback()!!.id)
    }

    @Test
    fun `configured lists all configured connections in fixed slot order`() = runTest {
        stub(
            SettingsRepository.KEY_OPENROUTER_API_KEY to "sk",
            SettingsRepository.KEY_OPENROUTER_MODEL to "or-m",
            SettingsRepository.KEY_GOOGLE_API_KEY to "g",
            SettingsRepository.KEY_CUSTOM_BASE_URL to "https://x/v1",
            SettingsRepository.KEY_CUSTOM_API_KEY to "ck",
            SettingsRepository.KEY_CUSTOM_MODEL to "cm",
        )
        assertEquals(
            listOf(
                LlmConnectionResolver.ID_OPENROUTER,
                LlmConnectionResolver.ID_GOOGLE,
                LlmConnectionResolver.ID_CUSTOM,
            ),
            resolver.configured().map { it.id },
        )
    }

    @Test
    fun `unmigrated zai key alone leaves configured empty and get zai null`() = runTest {
        stub(SettingsRepository.KEY_ZAI_API_KEY to "zk")
        assertEquals(emptyList<LlmConnection>(), resolver.configured())
        assertNull(resolver.get("zai"))
    }
}
