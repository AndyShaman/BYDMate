package com.bydmate.app.data.automation

import androidx.annotation.StringRes
import com.bydmate.app.R
import com.bydmate.app.split.SplitPair
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** What one poll found on the navigator dialog layer — see [NavigateSplitFlow.Env.dialogStep]. */
enum class NavigatorDialogStep { NONE, BLOCKED, ACCEPTED }

/**
 * One `navigate` dispatch, split-aware and able to press «Поехали» for the driver.
 *
 * Two facts from the car (2026-09-16) shape this:
 *  - the firmware answers ANY activity launch into a task that stands in the split root with
 *    startFullWindow, and the Navigator is recreated twice and loses the route. No intent flag
 *    avoids it. A route built BEFORE the split is switched on, on the other hand, survives.
 *    So the split is ended first, the route is built fullscreen, and the pair is put back.
 *  - «Поехали» is a plain text node in the Navigator's a11y tree, so the route-preview screen
 *    is both the readback that the route was built and the button to start guidance.
 *
 * Everything the flow touches is behind [Env]; the flow itself is pure control logic.
 */
internal class NavigateSplitFlow(
    private val env: Env,
    private val cfg: Config = Config(),
) {

    @Suppress("TooManyFunctions") // one seam per touchpoint of a single flow: split, intent, a11y UI, clock, text
    interface Env {
        /** The pair of the split session standing right now, or null when there is none. */
        fun activeSplitPair(): SplitPair?
        suspend fun exitSplit(): Boolean
        /** Restarts the split; null = restored, otherwise the reason it did not come back. */
        suspend fun restoreSplit(pair: SplitPair): String?
        suspend fun sendIntent(): DispatchResult
        /** The accessibility service is bound — without it nothing can be read or pressed. */
        fun a11yConnected(): Boolean
        fun goButtonVisible(): Boolean
        fun clickGo(): Boolean
        /** One poll of a navigator dialog blocking the start (Organic Maps asks to rebuild the
         *  deep-linked route from the current location, then shows the first-run disclaimer):
         *  NONE when no dialog is up, ACCEPTED when its positive button was pressed (tried
         *  only with [canAccept]), BLOCKED when a dialog is on screen but was not accepted. */
        fun dialogStep(canAccept: Boolean): NavigatorDialogStep = NavigatorDialogStep.NONE
        suspend fun wait(ms: Long)
        fun log(line: String)
        /** A reason the driver reads, in the app language. */
        fun text(@StringRes id: Int, vararg args: Any): String
    }

    data class Config(
        val buttonTimeoutMs: Long = 20_000L,
        val pollMs: Long = 500L,
        val clickGoneTimeoutMs: Long = 5_000L,
        /** Taps tried while the button stays on screen: the first ACTION_CLICK can be refused
         *  while the route panel is still settling (Organic Maps, live 2026-12-26). */
        val clickAttempts: Int = 3,
        /** Total wait for the guidance screen after the first start press: accepting a dialog
         *  and pressing the start button again after the replanned route each take a poll. */
        val guidanceTimeoutMs: Long = 15_000L,
        /** Dialogs accepted after the press: OM's «rebuild from current location» confirm plus
         *  the first-run navigation disclaimer. */
        val dialogAcceptLimit: Int = 2,
        /** Start presses: the first one, and one more after a dialog replanned the route. */
        val startClickLimit: Int = 2,
        /** Once a dialog was accepted the planner re-appears after the route is rebuilt —
         *  wait long enough for a multi-second offline recalculation before treating silence
         *  as active guidance. */
        val dialogSettleMs: Long = 7_000L,
        /** How long a preview that was already on screen gets to give way to the new route. */
        val staleGoneTimeoutMs: Long = 5_000L,
        /** Settle time after exiting split so DiLink finishes relaunching the wide app fullscreen. */
        val postExitSettleMs: Long = 750L,
        /** Delay before one retry if the first intent fails right after split exit. */
        val postExitRetryDelayMs: Long = 600L,
        /** Settle time between the route screen and restarting the split. */
        val restoreDelayMs: Long = 1_000L,
    )

    /**
     * @param go             the driver said «поехали», not «построй маршрут»: press the button.
     * @param autoGoSupported this dispatch ends on a route screen with the start button (the
     *                        Yandex Navigator's «Поехали», Organic Maps' «Начать»; the Google
     *                        Maps.me builds open the point only, and 2GIS/search/show have no
     *                        such node to wait for).
     */
    suspend fun run(
        go: Boolean,
        autoGoSupported: Boolean,
        expectDialogs: Boolean = false,
    ): DispatchResult {
        val pair = env.activeSplitPair()
        // The driver's split must not be a casualty of anything below: a failed intent, an
        // unexpected Binder/ActivityStarter exception, or the voice session being cancelled —
        // even if cancellation lands while exitSplit() is already tearing down the split.
        var restored = pair == null
        try {
            val exitOk = if (pair != null) {
                val ok = env.exitSplit()
                env.log(
                    "navigate split: pair=${pair.narrowPkg}/${pair.widePkg} " +
                        "exit=${if (ok) "ok" else "fail"}"
                )
                ok
            } else {
                false
            }
            if (pair != null && exitOk && cfg.postExitSettleMs > 0L) env.wait(cfg.postExitSettleMs)
            return sendAndAwait(GoOptions(go, autoGoSupported, expectDialogs), pair, exitOk) { restored = true }
        } catch (e: CancellationException) {
            if (!restored && pair != null) {
                env.log("navigate split: cancelled, restoring the pair")
                withContext(NonCancellable) { restore(pair) }
            }
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            if (!restored && pair != null) {
                env.log("navigate split: failed (${e.javaClass.simpleName}), restoring the pair")
                withContext(NonCancellable) { restore(pair) }
            }
            throw e
        }
    }

    /** Retries once only on a transient launch failure (`errorCode == "failed"`) after a real split exit. */
    private suspend fun sendIntentWithRetry(pair: SplitPair?, exitOk: Boolean): DispatchResult {
        val first = env.sendIntent()
        val retryable = pair != null && exitOk && first.errorCode == "failed" && cfg.postExitRetryDelayMs > 0L
        if (first.success || !retryable) return first
        env.log("navigate split: intent failed after exit, retrying in ${cfg.postExitRetryDelayMs}ms")
        env.wait(cfg.postExitRetryDelayMs)
        return env.sendIntent()
    }

    private data class GoOptions(val go: Boolean, val autoGoSupported: Boolean, val expectDialogs: Boolean)

    /** The intent, the route screen and the restore; [onRestore] fires before the pair is put back. */
    private suspend fun sendAndAwait(
        options: GoOptions,
        pair: SplitPair?,
        exitOk: Boolean,
        onRestore: () -> Unit,
    ): DispatchResult {
        val stale = options.autoGoSupported && env.a11yConnected() && env.goButtonVisible()
        if (stale) env.log("auto-go: preview already on screen before the intent")
        val sent = sendIntentWithRetry(pair, exitOk)
        if (!sent.success) {
            if (pair != null) {
                onRestore()
                val restoreFailure = restore(pair)
                if (restoreFailure != null) {
                    val combined = listOfNotNull(
                        sent.reason,
                        env.text(R.string.dispatch_navigate_split_not_restored, restoreFailure),
                    ).joinToString("; ")
                    return sent.copy(reason = combined)
                }
            }
            return sent
        }
        if (options.go && !options.autoGoSupported) env.log("auto-go: 2gis не поддерживается")
        val failure = if (options.autoGoSupported && (options.go || pair != null)) {
            awaitRoute(options.go, stale, options.expectDialogs)
        } else null
        if (pair == null) return if (failure == null) sent else DispatchResult(false, failure)
        env.wait(cfg.restoreDelayMs)
        onRestore()
        return restoreVerdict(pair, failure, sent.reason, sent.navigatorNote)
    }

    /** Puts the pair back and folds that outcome together with whatever the route screen said. */
    private suspend fun restoreVerdict(
        pair: SplitPair,
        failure: String?,
        sentReason: String? = null,
        sentNote: String? = null,
    ): DispatchResult {
        val restoreFailure = restore(pair)
        return when {
            restoreFailure != null -> DispatchResult(
                false,
                listOfNotNull(
                    failure ?: sentReason,
                    env.text(R.string.dispatch_navigate_split_not_restored, restoreFailure),
                ).joinToString("; ")
            )
            failure != null -> DispatchResult(false, env.text(R.string.dispatch_navigate_split_restored, failure))
            !sentReason.isNullOrBlank() -> DispatchResult(
                true,
                env.text(R.string.dispatch_navigate_split_restored, sentReason),
                navigatorNote = sentNote,
            )
            else -> DispatchResult(
                true,
                env.text(R.string.dispatch_navigate_route_built),
                navigatorNote = sentNote,
            )
        }
    }

    /** Waits for the route screen and, when [go], presses it. Returns the reason it did not work. */
    private suspend fun awaitRoute(go: Boolean, stale: Boolean, expectDialogs: Boolean): String? {
        if (!env.a11yConnected()) {
            env.log("auto-go: служба специальных возможностей выключена")
            return env.text(R.string.dispatch_navigate_a11y_off)
        }
        if (stale && !awaitStaleGone()) {
            // The old preview never left: its «Поехали» cannot be told from the new route's.
            return if (go) env.text(R.string.dispatch_navigate_stale_route) else null
        }
        var waited = 0L
        while (waited < cfg.buttonTimeoutMs && !env.goButtonVisible()) {
            env.wait(cfg.pollMs)
            waited += cfg.pollMs
        }
        if (waited >= cfg.buttonTimeoutMs && !env.goButtonVisible()) {
            env.log("auto-go: button not found in ${cfg.buttonTimeoutMs}ms")
            return env.text(R.string.dispatch_navigate_go_not_found, cfg.buttonTimeoutMs / 1000)
        }
        env.log("auto-go: go=$go button seen after ${waited}ms")
        return if (go) pressGo(expectDialogs) else null
    }

    /** A preview was on screen before the intent: wait for it to give way. False = it never did. */
    private suspend fun awaitStaleGone(): Boolean {
        var waited = 0L
        while (waited < cfg.staleGoneTimeoutMs && env.goButtonVisible()) {
            env.wait(cfg.pollMs)
            waited += cfg.pollMs
        }
        val gone = !env.goButtonVisible()
        env.log(
            if (gone) "auto-go: stale preview gone after ${waited}ms"
            else "auto-go: stale preview still on screen after ${waited}ms"
        )
        return gone
    }

    /**
     * Presses «Поехали» and reads the press back: the button is gone on the guidance screen.
     * A refused ACTION_CLICK is retried while the button is still on screen: the first tap
     * right after the route screen appears can bounce off a panel that is still settling
     * (Organic Maps' start Button answered false at ~150ms, then clicked fine — live 2026-12-26).
     * After the press a navigator dialog may block the start — Organic Maps always asks to
     * rebuild a deep-linked route from the current location, then shows the first-run
     * disclaimer: the dialog's positive button is accepted and the start button is pressed
     * again once the planner comes back, until the guidance screen replaces both (2026-12-26).
     */
    private suspend fun pressGo(expectDialogs: Boolean): String? {
        if (!clickStartWithRetry()) {
            env.log("auto-go: click=fail gone_after=-")
            return env.text(R.string.dispatch_navigate_go_click_failed)
        }
        val outcome = awaitGuidance(expectDialogs)
        env.log("auto-go: click=ok gone_after=${if (outcome.gone) "${outcome.waited}ms" else "-"}")
        return if (outcome.gone) null else env.text(R.string.dispatch_navigate_go_no_guidance)
    }

    /** Presses the start button while it stays on screen; a refused click is retried. */
    private suspend fun clickStartWithRetry(): Boolean {
        var attempts = 0
        while (attempts < cfg.clickAttempts && env.goButtonVisible()) {
            attempts++
            if (env.clickGo()) return true
            env.log("auto-go: click refused, retrying ($attempts/${cfg.clickAttempts})")
            env.wait(cfg.pollMs)
        }
        return false
    }

    /**
     * Polls after the first start press. Navigators without dialogs (Yandex) keep the short
     * [Config.clickGoneTimeoutMs] window; navigators with blocking dialogs (Organic Maps) use
     * [Config.guidanceTimeoutMs], accept up to [Config.dialogAcceptLimit] dialogs, and wait
     * [Config.dialogSettleMs] after an accepted dialog so multi-second route recalculations are
     * not mistaken for active guidance.
     */
    private suspend fun awaitGuidance(expectDialogs: Boolean): GuidanceOutcome {
        val timeoutMs = if (expectDialogs) cfg.guidanceTimeoutMs else cfg.clickGoneTimeoutMs
        var clicks = 1
        var dialogs = 0
        var waited = 0L
        var sinceDialog = 0L
        while (waited < timeoutMs) {
            env.wait(cfg.pollMs)
            waited += cfg.pollMs
            sinceDialog += cfg.pollMs
            if (env.goButtonVisible()) {
                val canRetryStart = expectDialogs && dialogs > 0 && clicks < cfg.startClickLimit
                if (canRetryStart && env.clickGo()) {
                    clicks++
                    env.log("auto-go: start pressed again after the dialog ($clicks/${cfg.startClickLimit})")
                }
                continue
            }
            if (!expectDialogs) return GuidanceOutcome(gone = true, waited = waited)
            val step = env.dialogStep(canAccept = dialogs < cfg.dialogAcceptLimit)
            if (step == NavigatorDialogStep.ACCEPTED) {
                dialogs++
                sinceDialog = 0L
                env.log("auto-go: dialog accepted ($dialogs/${cfg.dialogAcceptLimit})")
            }
            if (step == NavigatorDialogStep.NONE && (dialogs == 0 || sinceDialog >= cfg.dialogSettleMs)) {
                return GuidanceOutcome(gone = true, waited = waited)
            }
        }
        return GuidanceOutcome(gone = false, waited = waited)
    }

    /** What the guidance poll saw when it called the screen guidance ([gone]) and after how long. */
    private class GuidanceOutcome(val gone: Boolean, val waited: Long)

    private suspend fun restore(pair: SplitPair): String? {
        val failure = env.restoreSplit(pair)
        env.log("navigate split: restore=${failure?.let { "fail $it" } ?: "ok"}")
        return failure
    }
}
