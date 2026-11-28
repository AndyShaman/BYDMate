package com.bydmate.app.ui.setup

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.remote.LlmHttpException
import com.bydmate.app.keypage.CarLanAddressSource
import com.bydmate.app.keypage.EndReason
import com.bydmate.app.keypage.KeyDecision
import com.bydmate.app.keypage.KeyEntryResult
import com.bydmate.app.keypage.KeyIntake
import com.bydmate.app.keypage.KeyOutcome
import com.bydmate.app.keypage.KeyPageSessions
import com.bydmate.app.keypage.KeyPageTexts
import com.bydmate.app.keypage.KeySlot
import com.bydmate.app.keypage.KeySubmission
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class KeyEntryViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val client = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .build()
    private val httpExecutor = Executors.newCachedThreadPool()

    private lateinit var appStrings: AppStrings
    private val openVms = mutableListOf<KeyEntryViewModel>()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        val ctx: Context = ApplicationProvider.getApplicationContext()
        appStrings = AppStrings(ctx)
    }

    @After
    fun tearDown() {
        openVms.forEach { it.close() }
        openVms.clear()
        httpExecutor.shutdownNow()
        Dispatchers.resetMain()
    }

    private fun buildVm(
        intake: KeyIntake = mockk(relaxed = true),
        sessions: KeyPageSessions = KeyPageSessions(),
        address: CarLanAddressSource = CarLanAddressSource { "127.0.0.1" },
    ): KeyEntryViewModel =
        KeyEntryViewModel(intake, sessions, address, appStrings).also { openVms += it }

    /**
     * Runs a blocking OkHttp call off the test thread while pumping the Main test dispatcher so
     * server-side callbacks that hop to viewModelScope cannot deadlock.
     */
    private fun TestScope.runHttp(block: () -> Pair<Int, String>): Pair<Int, String> {
        val future = httpExecutor.submit<Pair<Int, String>>(block)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!future.isDone && System.nanoTime() < deadline) {
            testScheduler.runCurrent()
            Thread.sleep(10)
        }
        testScheduler.advanceUntilIdle()
        return future.get(200, TimeUnit.MILLISECONDS)
    }

    private fun TestScope.get(url: String): Pair<Int, String> = runHttp {
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            resp.code to (resp.body?.string() ?: "")
        }
    }

    private fun TestScope.postForm(url: String, vararg fields: Pair<String, String>): Pair<Int, String> = runHttp {
        val form = FormBody.Builder().apply {
            fields.forEach { (k, v) -> add(k, v) }
        }.build()
        val req = Request.Builder().url(url).post(form).build()
        client.newCall(req).execute().use { resp ->
            resp.code to (resp.body?.string() ?: "")
        }
    }

    private fun TestScope.pollUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            testScheduler.runCurrent()
            if (condition()) return
            Thread.sleep(15)
        }
        testScheduler.advanceUntilIdle()
        assertTrue("Condition was not met within ${timeoutMs}ms", condition())
    }

    private fun assertConnectionRefused(url: String) {
        val httpUrl = url.toHttpUrl()
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(httpUrl.host, httpUrl.port), 500)
            }
            fail("Expected connection to ${httpUrl.host}:${httpUrl.port} to be refused")
        } catch (_: IOException) {
            // Expected once the session's ServerSocket is closed.
        }
    }

    private fun TestScope.assertUrlRefusedOr404(url: String) {
        val future = httpExecutor.submit<Int?> {
            val req = Request.Builder().url(url).get().build()
            try {
                client.newCall(req).execute().use { it.code }
            } catch (_: IOException) {
                null
            }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!future.isDone && System.nanoTime() < deadline) {
            testScheduler.runCurrent()
            Thread.sleep(10)
        }
        val code = future.get(200, TimeUnit.MILLISECONDS)
        if (code != null) {
            assertEquals("Expected 404 or connection refused for $url", 404, code)
        }
    }

    @Test
    fun `open with wifi address exposes valid qrUrl and serves 200`() = runTest(testDispatcher) {
        val vm = buildVm(address = { "127.0.0.1" })

        vm.open(KeySlot.OPENROUTER)
        advanceUntilIdle()

        val s = vm.state.value
        assertFalse(s.noWifi)
        assertNotNull(s.qrUrl)
        assertTrue(
            "Unexpected qrUrl format: ${s.qrUrl}",
            Regex("^http://127\\.0\\.0\\.1:\\d+/k/[A-Za-z0-9_-]{22,}$").matches(s.qrUrl!!),
        )
        val (code, _) = get(s.qrUrl!!)
        assertEquals(200, code)
    }

    @Test
    fun `open without address sets noWifi and refreshAddress starts session once address appears`() =
        runTest(testDispatcher) {
            var currentAddr: String? = null
            val vm = buildVm(address = { currentAddr })

            vm.open(KeySlot.OPENROUTER)
            advanceUntilIdle()
            assertNull(vm.state.value.qrUrl)
            assertTrue(vm.state.value.noWifi)

            currentAddr = "127.0.0.1"
            vm.refreshAddress()
            advanceUntilIdle()

            assertFalse(vm.state.value.noWifi)
            assertNotNull(vm.state.value.qrUrl)
            assertEquals(200, get(vm.state.value.qrUrl!!).first)
        }

    @Test
    fun `phone POST Working renders accepted page, ends session, and invokes onStored`() = runTest(testDispatcher) {
        val intake = mockk<KeyIntake>()
        coEvery { intake.submit(KeySlot.OPENROUTER, KeySubmission("sk-1")) } returns KeyOutcome.Working
        val vm = buildVm(intake = intake)
        var storedCount = 0
        vm.onStored = { storedCount++ }

        vm.open(KeySlot.OPENROUTER)
        advanceUntilIdle()
        val url = vm.state.value.qrUrl!!

        val (code, body) = postForm(url, "key" to "sk-1")
        assertEquals(200, code)
        assertFalse("Accepted page must not re-show form", body.contains("<form", ignoreCase = true))

        pollUntil { vm.state.value.ended == EndReason.ACCEPTED && vm.state.value.qrUrl == null }
        assertEquals(KeyEntryResult.Working, vm.state.value.result)
        assertEquals(EndReason.ACCEPTED, vm.state.value.ended)
        assertNull(vm.state.value.qrUrl)
        assertEquals(1, storedCount)
        coVerify(exactly = 1) { intake.submit(KeySlot.OPENROUTER, KeySubmission("sk-1")) }
    }

    @Test
    fun `phone POST Rejected keeps session running, re-shows form, and does not invoke onStored`() =
        runTest(testDispatcher) {
            val intake = mockk<KeyIntake>()
            coEvery { intake.submit(any(), any()) } returns KeyOutcome.Rejected(LlmHttpException(401))
            val vm = buildVm(intake = intake)
            var storedCount = 0
            vm.onStored = { storedCount++ }

            vm.open(KeySlot.OPENROUTER)
            advanceUntilIdle()
            val url = vm.state.value.qrUrl!!

            val (postCode, postBody) = postForm(url, "key" to "bad-key")
            assertEquals(200, postCode)
            assertTrue("Rejected POST must re-render the form", postBody.contains("<form", ignoreCase = true))

            pollUntil { vm.state.value.result is KeyEntryResult.Rejected }
            val result = vm.state.value.result as KeyEntryResult.Rejected
            assertTrue(result.reason.isNotBlank())
            assertNull(vm.state.value.ended)
            assertEquals(0, storedCount)
            assertEquals(200, get(url).first)
        }

    @Test
    fun `phone POST SavedUnchecked renders accepted page, ends session, and invokes onStored`() =
        runTest(testDispatcher) {
            val intake = mockk<KeyIntake>()
            coEvery { intake.submit(any(), any()) } returns KeyOutcome.SavedUnchecked(UnknownHostException("offline"))
            val vm = buildVm(intake = intake)
            var storedCount = 0
            vm.onStored = { storedCount++ }

            vm.open(KeySlot.OPENROUTER)
            advanceUntilIdle()
            val url = vm.state.value.qrUrl!!

            val (code, body) = postForm(url, "key" to "sk-offline")
            assertEquals(200, code)
            assertFalse("SavedUnchecked page must not re-show form", body.contains("<form", ignoreCase = true))

            pollUntil { vm.state.value.ended == EndReason.ACCEPTED && vm.state.value.qrUrl == null }
            val result = vm.state.value.result as KeyEntryResult.SavedUnchecked
            assertTrue(result.reason.isNotBlank())
            assertEquals(1, storedCount)
        }

    @Test
    fun `submitManual trims valid input, toggles busy, and rejects invalid input without calling intake`() =
        runTest(testDispatcher) {
            val intake = mockk<KeyIntake>()
            val gate = CompletableDeferred<KeyOutcome>()
            coEvery { intake.submit(KeySlot.OPENROUTER, KeySubmission("sk-2")) } coAnswers { gate.await() }
            val vm = buildVm(intake = intake, address = { null })
            var storedCount = 0
            vm.onStored = { storedCount++ }
            vm.open(KeySlot.OPENROUTER)
            advanceUntilIdle()

            vm.submitManual(mapOf("key" to "  sk-2  "))
            runCurrent()
            assertTrue(vm.state.value.busy)

            gate.complete(KeyOutcome.Working)
            advanceUntilIdle()
            assertFalse(vm.state.value.busy)
            assertEquals(KeyEntryResult.Working, vm.state.value.result)
            assertEquals(1, storedCount)
            coVerify(exactly = 1) { intake.submit(KeySlot.OPENROUTER, KeySubmission("sk-2")) }

            // Space inside the key fails form validation and never hits KeyIntake
            vm.submitManual(mapOf("key" to "sk 2"))
            advanceUntilIdle()
            assertFalse(vm.state.value.busy)
            val rejected = vm.state.value.result as KeyEntryResult.Rejected
            assertTrue(rejected.reason.isNotBlank())
            coVerify(exactly = 1) { intake.submit(any(), any()) }
        }

    @Test
    fun `opening a new slot on the same ViewModel stops the previous session`() = runTest(testDispatcher) {
        val vm = buildVm()

        vm.open(KeySlot.OPENROUTER)
        advanceUntilIdle()
        val oldUrl = vm.state.value.qrUrl!!
        assertEquals(200, get(oldUrl).first)

        vm.open(KeySlot.GOOGLE)
        advanceUntilIdle()
        val newUrl = vm.state.value.qrUrl!!
        assertNotEquals(oldUrl, newUrl)

        assertUrlRefusedOr404(oldUrl)
        assertEquals(200, get(newUrl).first)
    }

    @Test
    fun `close and ViewModelStore clear stop the running session`() = runTest(testDispatcher) {
        val vm = buildVm()
        vm.open(KeySlot.OPENROUTER)
        advanceUntilIdle()
        val url1 = vm.state.value.qrUrl!!

        vm.close()
        advanceUntilIdle()
        assertConnectionRefused(url1)

        val intake = mockk<KeyIntake>(relaxed = true)
        val sessions = KeyPageSessions()
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                KeyEntryViewModel(intake, sessions, { "127.0.0.1" }, appStrings) as T
        }
        val storedVm = ViewModelProvider(store, factory)[KeyEntryViewModel::class.java]
        storedVm.open(KeySlot.OPENROUTER)
        advanceUntilIdle()
        val url2 = storedVm.state.value.qrUrl!!
        assertEquals(200, get(url2).first)

        store.clear()
        advanceUntilIdle()
        assertConnectionRefused(url2)
    }

    @Test
    fun `closing one ViewModel never stops another ViewModel session`() = runTest(testDispatcher) {
        val sessions = KeyPageSessions()
        val intake = mockk<KeyIntake>(relaxed = true)
        val vmA = buildVm(intake = intake, sessions = sessions)
        val vmB = buildVm(intake = intake, sessions = sessions)

        vmA.open(KeySlot.OPENROUTER)
        advanceUntilIdle()
        vmB.open(KeySlot.GOOGLE)
        advanceUntilIdle()
        val urlB = vmB.state.value.qrUrl!!

        vmA.close()
        advanceUntilIdle()
        assertEquals(200, get(urlB).first)
    }

    @Test
    fun `KeyPageSessions stops superseded session, ignores stale stop, and serves active session`() =
        runTest(testDispatcher) {
            val sessions = KeyPageSessions()
            val endedA = CopyOnWriteArrayList<EndReason>()
            val endedB = CopyOnWriteArrayList<EndReason>()

            val sessionA = sessions.start(
                slot = KeySlot.OPENROUTER,
                texts = KeyPageTexts(),
                onSubmit = { KeyDecision.Accepted("ok") },
                onEnded = { endedA += it },
            )
            assertTrue(sessionA.isRunning)
            assertEquals(200, get("http://127.0.0.1:${sessionA.port}/k/${sessionA.token}").first)

            val sessionB = sessions.start(
                slot = KeySlot.GOOGLE,
                texts = KeyPageTexts(),
                onSubmit = { KeyDecision.Accepted("ok") },
                onEnded = { endedB += it },
            )
            try {
                assertFalse(sessionA.isRunning)
                assertEquals(listOf(EndReason.CLOSED), endedA)
                assertTrue(sessionB.isRunning)

                sessions.stop(sessionA) // stale handle must be a no-op
                assertTrue(sessionB.isRunning)
                assertEquals(200, get("http://127.0.0.1:${sessionB.port}/k/${sessionB.token}").first)
            } finally {
                sessions.stop(sessionB)
            }
            assertFalse(sessionB.isRunning)
            assertEquals(listOf(EndReason.CLOSED), endedB)
        }
}
