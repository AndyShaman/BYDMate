package com.bydmate.app.agent

import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.FakeSettingsDao
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmConnectionCheckTest {

    private val dao = FakeSettingsDao()
    private val settings = SettingsRepository(dao, mockk<LocalePreferences>(relaxed = true))
    private val resolver = LlmConnectionResolver(settings)
    private val client = mockk<OpenRouterClient>()
    private var now = 0L
    private val checker = LlmConnectionCheck(resolver, client, settings) { now }

    @Test
    fun `configured openrouter succeeds and stores Ok timestamp`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 1000L

        val result = checker.check(LlmConnectionResolver.ID_OPENROUTER)

        assertTrue(result.isSuccess)
        assertEquals(CheckStatus.Ok(1000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test
    fun `changing openrouter key invalidates status back to Unchecked`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 1000L
        checker.check(LlmConnectionResolver.ID_OPENROUTER)

        settings.setString(SettingsRepository.KEY_OPENROUTER_API_KEY, "sk-or-changed-key")

        assertEquals(CheckStatus.Unchecked, checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test
    fun `changing openrouter model invalidates status back to Unchecked`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 1000L
        checker.check(LlmConnectionResolver.ID_OPENROUTER)

        settings.setString(SettingsRepository.KEY_OPENROUTER_MODEL, "anthropic/claude-sonnet")

        assertEquals(CheckStatus.Unchecked, checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test
    fun `failure stores Failed timestamp and later success updates to Ok`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.failure(RuntimeException("HTTP 401"))
        now = 2000L

        val failed = checker.check(LlmConnectionResolver.ID_OPENROUTER)

        assertTrue(failed.isFailure)
        assertEquals(CheckStatus.Failed(2000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))

        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 3000L

        val recovered = checker.check(LlmConnectionResolver.ID_OPENROUTER)

        assertTrue(recovered.isSuccess)
        assertEquals(CheckStatus.Ok(3000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }

    @Test
    fun `checking google keeps openrouter status separate`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        dao.map[SettingsRepository.KEY_GOOGLE_API_KEY] = "g-test-key"
        coEvery {
            client.chatRaw(LlmConnectionResolver.OPENROUTER_BASE_URL, any(), any(), any(), any(), any())
        } returns Result.success(JSONObject("""{"content":"ok"}"""))
        coEvery {
            client.chatRaw(LlmConnectionResolver.GOOGLE_BASE_URL, any(), any(), any(), any(), any())
        } returns Result.failure(RuntimeException("HTTP 403"))

        now = 1000L
        checker.check(LlmConnectionResolver.ID_OPENROUTER)
        now = 2000L
        checker.check(LlmConnectionResolver.ID_GOOGLE)

        assertEquals(CheckStatus.Ok(1000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))
        assertEquals(CheckStatus.Failed(2000L), checker.status(LlmConnectionResolver.ID_GOOGLE))
    }

    @Test
    fun `unconfigured connection fails check without calling chatRaw and stays Unchecked`() = runTest {
        val result = checker.check(LlmConnectionResolver.ID_GOOGLE)

        assertTrue(result.isFailure)
        assertEquals(CheckStatus.Unchecked, checker.status(LlmConnectionResolver.ID_GOOGLE))
        coVerify(exactly = 0) { client.chatRaw(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `stored status setting never contains raw api key`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))
        now = 1000L

        checker.check(LlmConnectionResolver.ID_OPENROUTER)

        val otherValues = dao.map.filterKeys { it != SettingsRepository.KEY_OPENROUTER_API_KEY }.values
        assertTrue(otherValues.none { it.contains("sk-or-test-key") })
    }

    @Test
    fun `probe succeeds without writing any settings key`() = runTest {
        val conn = LlmConnection(
            id = LlmConnectionResolver.ID_OPENROUTER,
            label = "OpenRouter",
            baseUrl = LlmConnectionResolver.OPENROUTER_BASE_URL,
            apiKey = "sk-or-candidate",
            model = "openai/gpt-4o-mini",
        )
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } returns
            Result.success(JSONObject("""{"content":"ok"}"""))

        val result = checker.probe(conn)

        assertTrue(result.isSuccess)
        assertTrue(dao.map.isEmpty())
    }

    @Test
    fun `markChecked records Ok and Failed against stored values using clock`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-test-key"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"

        now = 5000L
        checker.markChecked(LlmConnectionResolver.ID_OPENROUTER, true)
        assertEquals(CheckStatus.Ok(5000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))

        now = 6000L
        checker.markChecked(LlmConnectionResolver.ID_OPENROUTER, false)
        assertEquals(CheckStatus.Failed(6000L), checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `check does not mark new key Ok when key changed while probe was in flight`() = runTest {
        dao.map[SettingsRepository.KEY_OPENROUTER_API_KEY] = "sk-or-old"
        dao.map[SettingsRepository.KEY_OPENROUTER_MODEL] = "openai/gpt-4o-mini"
        val gate = CompletableDeferred<Unit>()
        coEvery { client.chatRaw(any(), any(), any(), any(), any(), any()) } coAnswers {
            gate.await()
            Result.success(JSONObject("""{"content":"ok"}"""))
        }

        val pending = async { checker.check(LlmConnectionResolver.ID_OPENROUTER) }
        runCurrent()

        settings.setString(SettingsRepository.KEY_OPENROUTER_API_KEY, "sk-or-new")
        now = 7000L
        gate.complete(Unit)
        pending.await()

        assertEquals(CheckStatus.Unchecked, checker.status(LlmConnectionResolver.ID_OPENROUTER))
    }
}
