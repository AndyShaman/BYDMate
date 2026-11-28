package com.bydmate.app.agent

import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class LlmConnectionMigrationTest {

    private val dao = FakeSettingsDao()
    private val settings = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
    private val resolver = LlmConnectionResolver(settings)
    private val migration = LlmConnectionMigration(settings)

    private fun assertParsedZaiExtra(raw: String) {
        val actual = JSONObject(raw)
        val expected = JSONObject(LlmConnectionMigration.ZAI_EXTRA_JSON)
        assertEquals(expected.length(), actual.length())
        assertEquals(
            expected.getJSONObject("thinking").getString("type"),
            actual.getJSONObject("thinking").getString("type"),
        )
        assertEquals(
            expected.getJSONObject("thinking").length(),
            actual.getJSONObject("thinking").length(),
        )
    }

    @Test
    fun `zai key migrates into empty custom slot and redirects primary`() = runTest {
        dao.map[SettingsRepository.KEY_ZAI_API_KEY] = "k1"
        dao.map[SettingsRepository.KEY_AGENT_PRIMARY_CONN] = "zai"
        dao.map[SettingsRepository.KEY_AGENT_FALLBACK_CONN] = ""

        migration.run()

        assertEquals(LlmConnectionMigration.ZAI_LABEL, settings.getString(SettingsRepository.KEY_CUSTOM_NAME, ""))
        assertEquals("z.ai", settings.getString(SettingsRepository.KEY_CUSTOM_NAME, ""))
        assertEquals(LlmConnectionMigration.ZAI_BASE_URL, settings.getString(SettingsRepository.KEY_CUSTOM_BASE_URL, ""))
        assertEquals("https://api.z.ai/api/paas/v4", settings.getString(SettingsRepository.KEY_CUSTOM_BASE_URL, ""))
        assertEquals("k1", settings.getString(SettingsRepository.KEY_CUSTOM_API_KEY, ""))
        assertEquals(LlmConnectionMigration.ZAI_MODEL, settings.getString(SettingsRepository.KEY_CUSTOM_MODEL, ""))
        assertEquals("glm-4.7-flash", settings.getString(SettingsRepository.KEY_CUSTOM_MODEL, ""))
        assertParsedZaiExtra(settings.getString(SettingsRepository.KEY_CUSTOM_EXTRA_JSON, ""))
        assertEquals("custom", settings.getString(SettingsRepository.KEY_AGENT_PRIMARY_CONN, ""))
        assertEquals("", settings.getString(SettingsRepository.KEY_AGENT_FALLBACK_CONN, ""))
        assertEquals("", settings.getString(SettingsRepository.KEY_ZAI_API_KEY, ""))

        val primary = resolver.primary()
        assertNotNull(primary)
        assertEquals(LlmConnectionResolver.ID_CUSTOM, primary!!.id)
        assertEquals("z.ai", primary.label)
        assertEquals("https://api.z.ai/api/paas/v4", primary.baseUrl)
        assertEquals("k1", primary.apiKey)
        assertEquals("glm-4.7-flash", primary.model)
    }

    @Test
    fun `zai key migrates into empty custom slot and redirects fallback while keeping primary`() = runTest {
        dao.map[SettingsRepository.KEY_ZAI_API_KEY] = "k1"
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "or-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "or-model"
        dao.map[SettingsRepository.KEY_AGENT_PRIMARY_CONN] = "openrouter"
        dao.map[SettingsRepository.KEY_AGENT_FALLBACK_CONN] = "zai"

        migration.run()

        assertEquals("z.ai", settings.getString(SettingsRepository.KEY_CUSTOM_NAME, ""))
        assertEquals("https://api.z.ai/api/paas/v4", settings.getString(SettingsRepository.KEY_CUSTOM_BASE_URL, ""))
        assertEquals("k1", settings.getString(SettingsRepository.KEY_CUSTOM_API_KEY, ""))
        assertEquals("glm-4.7-flash", settings.getString(SettingsRepository.KEY_CUSTOM_MODEL, ""))
        assertParsedZaiExtra(settings.getString(SettingsRepository.KEY_CUSTOM_EXTRA_JSON, ""))
        assertEquals("custom", settings.getString(SettingsRepository.KEY_AGENT_FALLBACK_CONN, ""))
        assertEquals("openrouter", settings.getString(SettingsRepository.KEY_AGENT_PRIMARY_CONN, ""))
        assertEquals("", settings.getString(SettingsRepository.KEY_ZAI_API_KEY, ""))
    }

    @Test
    fun `zai key leaves fully configured custom slot intact and clears zai selectors`() = runTest {
        dao.map[SettingsRepository.KEY_ZAI_API_KEY] = "k1"
        dao.map[SettingsRepository.KEY_CUSTOM_NAME] = "Mine"
        dao.map[SettingsRepository.KEY_CUSTOM_BASE_URL] = "https://x/v1"
        dao.map[SettingsRepository.KEY_CUSTOM_API_KEY] = "ck"
        dao.map[SettingsRepository.KEY_CUSTOM_MODEL] = "m"
        dao.map[SettingsRepository.KEY_AGENT_PRIMARY_CONN] = "zai"
        dao.map[SettingsRepository.KEY_AGENT_FALLBACK_CONN] = "zai"

        migration.run()

        assertEquals("Mine", settings.getString(SettingsRepository.KEY_CUSTOM_NAME, ""))
        assertEquals("https://x/v1", settings.getString(SettingsRepository.KEY_CUSTOM_BASE_URL, ""))
        assertEquals("ck", settings.getString(SettingsRepository.KEY_CUSTOM_API_KEY, ""))
        assertEquals("m", settings.getString(SettingsRepository.KEY_CUSTOM_MODEL, ""))
        assertEquals("", settings.getString(SettingsRepository.KEY_ZAI_API_KEY, ""))
        assertEquals("", settings.getString(SettingsRepository.KEY_AGENT_PRIMARY_CONN, ""))
        assertEquals("", settings.getString(SettingsRepository.KEY_AGENT_FALLBACK_CONN, ""))
    }

    @Test
    fun `partly filled custom slot with blank key is overwritten by zai migration`() = runTest {
        dao.map[SettingsRepository.KEY_ZAI_API_KEY] = "k1"
        dao.map[SettingsRepository.KEY_CUSTOM_NAME] = "DeepSeek"
        dao.map[SettingsRepository.KEY_CUSTOM_BASE_URL] = "https://api.deepseek.com/v1"
        dao.map[SettingsRepository.KEY_CUSTOM_MODEL] = "deepseek-chat"
        dao.map[SettingsRepository.KEY_CUSTOM_API_KEY] = ""

        migration.run()

        assertEquals("z.ai", settings.getString(SettingsRepository.KEY_CUSTOM_NAME, ""))
        assertEquals("https://api.z.ai/api/paas/v4", settings.getString(SettingsRepository.KEY_CUSTOM_BASE_URL, ""))
        assertEquals("k1", settings.getString(SettingsRepository.KEY_CUSTOM_API_KEY, ""))
        assertEquals("glm-4.7-flash", settings.getString(SettingsRepository.KEY_CUSTOM_MODEL, ""))
        assertParsedZaiExtra(settings.getString(SettingsRepository.KEY_CUSTOM_EXTRA_JSON, ""))
        assertEquals("", settings.getString(SettingsRepository.KEY_ZAI_API_KEY, ""))
    }

    @Test
    fun `no zai key clears stale zai primary and fallback and leaves custom untouched`() = runTest {
        dao.map[SettingsRepository.KEY_CUSTOM_NAME] = "Mine"
        dao.map[SettingsRepository.KEY_CUSTOM_BASE_URL] = "https://x/v1"
        dao.map[SettingsRepository.KEY_AGENT_PRIMARY_CONN] = "zai"
        dao.map[SettingsRepository.KEY_AGENT_FALLBACK_CONN] = "zai"

        migration.run()

        assertEquals("", settings.getString(SettingsRepository.KEY_AGENT_PRIMARY_CONN, ""))
        assertEquals("", settings.getString(SettingsRepository.KEY_AGENT_FALLBACK_CONN, ""))
        assertEquals("Mine", settings.getString(SettingsRepository.KEY_CUSTOM_NAME, ""))
        assertEquals("https://x/v1", settings.getString(SettingsRepository.KEY_CUSTOM_BASE_URL, ""))
        assertEquals("", settings.getString(SettingsRepository.KEY_CUSTOM_API_KEY, ""))
        assertEquals("", settings.getString(SettingsRepository.KEY_CUSTOM_MODEL, ""))
        assertEquals("", settings.getString(SettingsRepository.KEY_CUSTOM_EXTRA_JSON, ""))
    }

    @Test
    fun `no zai key and non-zai selectors change no connection keys`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "or-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "or-model"
        dao.map[SettingsRepository.KEY_CUSTOM_NAME] = "Mine"
        dao.map[SettingsRepository.KEY_CUSTOM_BASE_URL] = "https://x/v1"
        dao.map[SettingsRepository.KEY_CUSTOM_API_KEY] = "ck"
        dao.map[SettingsRepository.KEY_CUSTOM_MODEL] = "m"
        dao.map[SettingsRepository.KEY_CUSTOM_EXTRA_JSON] = """{"top_p":0.5}"""
        dao.map[SettingsRepository.KEY_AGENT_PRIMARY_CONN] = "openrouter"
        dao.map[SettingsRepository.KEY_AGENT_FALLBACK_CONN] = "custom"
        val before = dao.map.toMap()

        migration.run()

        assertEquals(before, dao.map.toMap())
    }

    @Test
    fun `running migration twice is idempotent`() = runTest {
        dao.map[SettingsRepository.KEY_ZAI_API_KEY] = "k1"
        dao.map[SettingsRepository.KEY_AGENT_PRIMARY_CONN] = "zai"
        dao.map[SettingsRepository.KEY_AGENT_FALLBACK_CONN] = ""

        migration.run()
        val afterFirst = dao.map.toMap()

        migration.run()

        assertEquals(afterFirst, dao.map.toMap())
    }
}
