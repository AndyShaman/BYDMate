package com.bydmate.app.data.automation

import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSide
import com.bydmate.app.util.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric: the reasons come from the app strings, the Russian texts below are the real ones.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class NavigateSplitFlowTest {

    private val pair = SplitPair("ru.yandex.yandexnavi", "com.byd.music", SplitSide.LEFT)

    private fun lang(tag: String) = LocalePreferences(ApplicationProvider.getApplicationContext()).setLanguage(tag)

    init {
        lang("ru")
    }

    @After fun restoreLanguage() = lang("ru")

    /**
     * Fake car: the «Поехали» button appears [buttonAfterMs] of waiting after the intent and
     * disappears [goneAfterMs] after the click, both measured on the fake clock the flow drives
     * through [NavigateSplitFlow.Env.wait].
     */
    private class FakeEnv(
        val pair: SplitPair? = null,
        val buttonAfterMs: Long? = 0L,
        val goneAfterMs: Long? = 500L,
        val sendResult: DispatchResult = DispatchResult(true),
        /** A preview from an earlier command is on screen before the intent goes out. */
        val visibleBeforeSend: Boolean = false,
        /** How long that old preview stays after the intent; null = it never leaves. */
        val staleHoldMs: Long? = 0L,
    ) : NavigateSplitFlow.Env {
        /** The fake clock throws cancellation on this wait (1-based); null = never. */
        var cancelOnWait: Int? = null
        var waits = 0
        var a11y = true
        var clickWorks = true
        /** Number of initial clicks that bounce (a panel still settling answers false). */
        var failClicks = 0
        /**
         * Screens seen on successive polls after the first start press: "dialog" = a navigator
         * dialog is up (accepted once by [acceptDialog]), "button" = the planner is back,
         * anything else (and the last entry repeated) = the guidance screen. Empty = legacy
         * time-based model [goButtonVisible].
         */
        var postClickScreens: List<String> = emptyList()
        /** Set false to model a dialog whose positive button press does not land. */
        var dialogAcceptWorks = true
        var dialogsAccepted = 0
        private var postClickPolls = 0
        private var dialogAcceptedAtPoll = -1
        var restoreFailure: String? = null

        var elapsed = 0L
        var sentAt = 0L
        var sent = 0
        var exits = 0
        var restores = 0
        var clicks = 0
        var clickedAt: Long? = null
        val log = mutableListOf<String>()

        override fun activeSplitPair(): SplitPair? = pair
        override suspend fun exitSplit(): Boolean {
            exits++
            return true
        }

        override suspend fun restoreSplit(pair: SplitPair): String? {
            restores++
            return restoreFailure
        }

        override suspend fun sendIntent(): DispatchResult {
            if (sent == 0) sentAt = elapsed
            sent++
            return sendResult
        }

        override fun a11yConnected(): Boolean = a11y

        private fun postClickScreen(): String {
            val i = postClickPolls - 1
            return postClickScreens.getOrNull(i) ?: postClickScreens.lastOrNull() ?: "guidance"
        }

        override fun goButtonVisible(): Boolean {
            if (postClickScreens.isNotEmpty()) {
                if (clickedAt == null) return sent > 0
                return postClickScreen() == "button"
            }
            if (sent == 0) return visibleBeforeSend
            val sinceSend = elapsed - sentAt
            if (visibleBeforeSend) {
                val hold = staleHoldMs ?: return true
                if (sinceSend < hold) return true
            }
            val appearsAt = buttonAfterMs ?: return false
            if (sinceSend < appearsAt) return false
            val clicked = clickedAt ?: return true
            val gone = goneAfterMs ?: return true
            return elapsed < clicked + gone
        }

        override fun clickGo(): Boolean {
            clicks++
            if (clicks <= failClicks) return false
            if (clickWorks) clickedAt = elapsed
            return clickWorks
        }

        override fun dialogStep(canAccept: Boolean): NavigatorDialogStep {
            if (postClickScreens.isEmpty()) return NavigatorDialogStep.NONE
            if (clickedAt == null || postClickScreen() != "dialog") return NavigatorDialogStep.NONE
            if (!canAccept || !dialogAcceptWorks) return NavigatorDialogStep.BLOCKED
            if (dialogAcceptedAtPoll == postClickPolls) return NavigatorDialogStep.BLOCKED
            dialogAcceptedAtPoll = postClickPolls
            dialogsAccepted++
            return NavigatorDialogStep.ACCEPTED
        }

        override suspend fun wait(ms: Long) {
            waits++
            if (waits == cancelOnWait) throw CancellationException("voice session stopped")
            elapsed += ms
            if (postClickScreens.isNotEmpty() && clickedAt != null) postClickPolls++
        }

        override fun log(line: String) {
            log += line
        }

        private val strings = AppStrings(ApplicationProvider.getApplicationContext())

        override fun text(id: Int, vararg args: Any): String = strings.get(id, *args)
    }

    @Test
    fun `split active and go true - exit, send, wait, click, restore`() = runTest {
        val env = FakeEnv(pair = pair, buttonAfterMs = 1_000L)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals("маршрут построен, сплит восстановлен", result.reason)
        assertEquals(1, env.exits)
        assertEquals(1, env.sent)
        assertEquals(1, env.clicks)
        assertEquals(1, env.restores)
        assertTrue(env.log.any { it.startsWith("navigate split: pair=") && it.endsWith("exit=ok") })
        assertTrue(env.log.any { it == "auto-go: go=true button seen after 1000ms" })
        assertTrue(env.log.any { it.startsWith("auto-go: click=ok gone_after=") })
        assertTrue(env.log.contains("navigate split: restore=ok"))
    }

    @Test
    fun `split active and the button never shows - the pair still comes back`() = runTest {
        val env = FakeEnv(pair = pair, buttonAfterMs = null)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("кнопка Поехали не найдена за 20 с, сплит восстановлен", result.reason)
        assertEquals(1, env.restores)
        assertEquals(0, env.clicks)
        assertTrue(env.log.contains("auto-go: button not found in 20000ms"))
    }

    @Test
    fun `no split and go false - nothing but the intent`() = runTest {
        val env = FakeEnv(pair = null)

        val result = NavigateSplitFlow(env).run(go = false, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals(1, env.sent)
        assertEquals(0, env.exits)
        assertEquals(0, env.restores)
        assertEquals(0, env.clicks)
    }

    @Test
    fun `2gis with go true - the intent goes out, nothing is pressed`() = runTest {
        val env = FakeEnv(pair = null)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = false)

        assertTrue(result.success)
        assertEquals(1, env.sent)
        assertEquals(0, env.clicks)
        assertTrue(env.log.contains("auto-go: 2gis не поддерживается"))
    }

    @Test
    fun `no split and go true - waits for the route screen and presses it`() = runTest {
        val env = FakeEnv(pair = null, buttonAfterMs = 1_500L)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals(1, env.clicks)
        assertEquals(0, env.restores)
    }

    @Test
    fun `accessibility service off - honest verdict, no silent 20 second wait`() = runTest {
        val env = FakeEnv(pair = null).apply { a11y = false }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals(
            "не удалось проверить маршрут: служба специальных возможностей выключена",
            result.reason,
        )
        assertEquals(0, env.clicks)
    }

    @Test
    fun `a click that leaves the button on screen is not guidance`() = runTest {
        val env = FakeEnv(pair = null, goneAfterMs = null)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("нажал Поехали, но ведение не началось", result.reason)
        assertTrue(env.log.any { it == "auto-go: click=ok gone_after=-" })
    }

    @Test
    fun `a click that does not land - honest verdict`() = runTest {
        val env = FakeEnv(pair = null).apply { clickWorks = false }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("не получилось нажать Поехали", result.reason)
        // Every click attempt bounced; the flow stops at the click budget instead of hanging.
        assertEquals(3, env.clicks)
    }

    /** A refused ACTION_CLICK right after the route screen appears is retried while the button
     *  stays on screen (Organic Maps answered false at ~150ms, then clicked fine — live 26.12). */
    @Test
    fun `a refused click is retried while the button stays on screen`() = runTest {
        val env = FakeEnv(pair = null).apply { failClicks = 1 }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals(2, env.clicks)
        assertTrue(env.log.any { it.startsWith("auto-go: click refused, retrying") })
    }

    /** Organic Maps puts a confirm between the press and guidance: старт из deep-link — «просто
     *  точка», поэтому OM спрашивает «перестроить от вашего местоположения?» → [ОК] → планировщик
     *  снова с «Начать» → второй клик → ведение (live 2026-12-26). */
    @Test
    fun `a dialog after the press is accepted and the start pressed again`() = runTest {
        val env = FakeEnv(pair = null).apply {
            postClickScreens = listOf("dialog", "button", "guidance")
        }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true, expectDialogs = true)

        assertTrue(result.success)
        assertEquals(2, env.clicks)
        assertEquals(1, env.dialogsAccepted)
        assertTrue(env.log.any { it == "auto-go: dialog accepted (1/2)" })
        assertTrue(env.log.any { it == "auto-go: start pressed again after the dialog (2/2)" })
    }

    /** Multi-second offline route recalculation after the rebuild dialog (e.g. 4.5 s silence)
     *  must NOT be mistaken for active guidance before the start button reappears. */
    @Test
    fun `recalculation silence over 3s after dialog still catches the returning start button`() = runTest {
        val env = FakeEnv(pair = null).apply {
            // 1 dialog + 9 polls (4.5 s) of recalculation silence + returning button + guidance
            postClickScreens = listOf("dialog") + List(9) { "guidance" } + listOf("button", "guidance")
        }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true, expectDialogs = true)

        assertTrue(result.success)
        assertEquals(2, env.clicks)
        assertEquals(1, env.dialogsAccepted)
    }

    /** Yandex routes (expectDialogs = false) keep the original 5 s clickGoneTimeoutMs. */
    @Test
    fun `yandex failed click still times out after 5s rather than 15s`() = runTest {
        val env = FakeEnv(pair = null, goneAfterMs = null)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true, expectDialogs = false)

        assertFalse(result.success)
        assertEquals(5_000L, env.elapsed)
    }

    /** Two dialogs in a row: the rebuild confirm and the one-time navigation disclaimer. */
    @Test
    fun `two dialogs in a row are both accepted before guidance`() = runTest {
        val env = FakeEnv(pair = null).apply {
            postClickScreens = listOf("dialog", "button", "dialog", "guidance")
        }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true, expectDialogs = true)

        assertTrue(result.success)
        assertEquals(2, env.clicks)
        assertEquals(2, env.dialogsAccepted)
        assertTrue(env.log.any { it == "auto-go: dialog accepted (1/2)" })
        assertTrue(env.log.any { it == "auto-go: dialog accepted (2/2)" })
        assertTrue(env.log.any { it == "auto-go: start pressed again after the dialog (2/2)" })
    }

    /** A dialog whose positive button never accepts is not mistaken for guidance. */
    @Test
    fun `a dialog that never accepts is not guidance`() = runTest {
        val env = FakeEnv(pair = null).apply {
            postClickScreens = listOf("dialog")
            dialogAcceptWorks = false
        }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true, expectDialogs = true)

        assertFalse(result.success)
        assertEquals("нажал Поехали, но ведение не началось", result.reason)
        assertEquals(0, env.dialogsAccepted)
    }

    @Test
    fun `a failed intent restores the split and reports the intent failure`() = runTest {
        val env = FakeEnv(pair = pair, sendResult = DispatchResult(false, "Навигатор не установлен"))

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("Навигатор не установлен", result.reason)
        assertEquals(1, env.restores)
        assertEquals(0, env.clicks)
    }

    @Test
    fun `a split that does not come back is named in the verdict`() = runTest {
        val env = FakeEnv(pair = pair).apply { restoreFailure = "не удалось запустить окна" }

        val result = NavigateSplitFlow(env).run(go = false, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals("сплит не восстановлен: не удалось запустить окна", result.reason)
    }

    @Test
    fun `cancelled while waiting for the route - the pair still comes back`() = runTest {
        val env = FakeEnv(pair = pair, buttonAfterMs = 5_000L).apply { cancelOnWait = 4 }

        val thrown = runCatching { NavigateSplitFlow(env).run(go = true, autoGoSupported = true) }
            .exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertEquals(1, env.restores)
        assertEquals(0, env.clicks)
        assertTrue(env.log.contains("navigate split: cancelled, restoring the pair"))
    }

    @Test
    fun `an old preview on screen - the click waits for it to give way to the new route`() = runTest {
        val env = FakeEnv(pair = null, visibleBeforeSend = true, staleHoldMs = 1_000L, buttonAfterMs = 2_000L)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertTrue(result.success)
        assertEquals(1, env.clicks)
        assertTrue(env.clickedAt!! >= 2_000L)
        assertTrue(env.log.contains("auto-go: preview already on screen before the intent"))
        assertTrue(env.log.contains("auto-go: stale preview gone after 1000ms"))
    }

    @Test
    fun `an old preview that never leaves is not pressed`() = runTest {
        val env = FakeEnv(pair = pair, visibleBeforeSend = true, staleHoldMs = null)

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertFalse(result.success)
        assertEquals(
            "на экране уже был маршрут, новый не отличить: нажмите Поехали сами, сплит восстановлен",
            result.reason,
        )
        assertEquals(0, env.clicks)
        assertEquals(1, env.restores)
        assertTrue(env.log.contains("auto-go: stale preview still on screen after 5000ms"))
    }

    @Test
    fun `split restore preserves the navigator reason instead of claiming route built`() = runTest {
        val manualNote = "Maps.me открыл точку: маршрут постройте кнопкой"
        val env = FakeEnv(pair = pair, sendResult = DispatchResult(true, manualNote, navigatorNote = manualNote))

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = false)

        assertTrue(result.success)
        assertEquals("$manualNote, сплит восстановлен", result.reason)
        assertEquals(manualNote, result.navigatorNote)
        assertEquals(1, env.restores)

        // Plain split restore without caveat keeps navigatorNote null.
        val plain = NavigateSplitFlow(FakeEnv(pair = pair, sendResult = DispatchResult(true)))
            .run(go = false, autoGoSupported = false)
        assertTrue(plain.success)
        assertEquals(null, plain.navigatorNote)
    }

    @Test
    fun `split restore failure keeps sent reason alongside the restore error`() = runTest {
        val manualNote = "Maps.me открыл точку: маршрут постройте кнопкой"
        val env = FakeEnv(pair = pair, sendResult = DispatchResult(true, manualNote)).apply {
            restoreFailure = "не удалось запустить окна"
        }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = false)

        assertFalse(result.success)
        assertEquals("$manualNote; сплит не восстановлен: не удалось запустить окна", result.reason)
    }

    @Test
    fun `a route failure and a split that does not come back are both named`() = runTest {
        val env = FakeEnv(pair = pair, buttonAfterMs = null).apply { restoreFailure = "не удалось запустить окна" }

        val result = NavigateSplitFlow(env).run(go = true, autoGoSupported = true)

        assertEquals("кнопка Поехали не найдена за 20 с; сплит не восстановлен: не удалось запустить окна", result.reason)
    }

    @Test
    fun `every reason follows the app language`() = runTest {
        lang("en")
        suspend fun reason(env: FakeEnv) = NavigateSplitFlow(env).run(go = true, autoGoSupported = true).reason!!

        val reasons = listOf(
            reason(FakeEnv(pair = pair, buttonAfterMs = 1_000L)),
            reason(FakeEnv(pair = pair, buttonAfterMs = null)),
            reason(FakeEnv(pair = pair, buttonAfterMs = null).apply { restoreFailure = "Failed to launch split screen" }),
            reason(FakeEnv(pair = null).apply { a11y = false }),
            reason(FakeEnv(pair = null).apply { clickWorks = false }),
            reason(FakeEnv(pair = null, goneAfterMs = null)),
            reason(FakeEnv(pair = pair, visibleBeforeSend = true, staleHoldMs = null)),
        )

        assertEquals("route built, split screen restored", reasons[0])
        assertEquals("Go button not found in 20 s, split screen restored", reasons[1])
        reasons.forEach { assertFalse(it, it.any { c -> c in 'Ѐ'..'ӿ' }) }
    }
}
