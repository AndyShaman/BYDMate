package com.bydmate.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bydmate.app.cluster.LEARN_COMPANION_WINDOW_MS
import com.bydmate.app.cluster.SteeringWheelKeyService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/**
 * Delays committing a continuous inline steering-key capture until [settleMs] elapses without
 * another emission from the same press (e.g. a companion code that turns the press occupied).
 */
internal class InlineCaptureCommitter(
    private val scope: CoroutineScope,
    private val settleMs: Long,
    private val commit: (Int, Set<Int>) -> Unit,
) {
    private var pendingJob: Job? = null

    fun onCapture(keyCode: Int, companions: Set<Int>, occupied: Boolean) {
        pendingJob?.cancel()
        pendingJob = null
        if (occupied) return
        pendingJob = scope.launch {
            delay(settleMs)
            pendingJob = null
            commit(keyCode, companions)
        }
    }

    fun cancel() {
        pendingJob?.cancel()
        pendingJob = null
    }
}

internal sealed interface LearnUiState {
    data object Waiting : LearnUiState
    data class Rejected(val keyCode: Int) : LearnUiState
    /** Assignable key, but already taken by another feature; [reason] explains which one. */
    data class Occupied(val keyCode: Int, val reason: String) : LearnUiState
    data class Captured(val keyCode: Int, val companions: Set<Int> = emptySet()) : LearnUiState
    data object TimedOut : LearnUiState
}

/** A capture is occupied when its primary code or any companion the same press sent is taken. */
internal fun captureOccupiedReason(
    keyCode: Int,
    companions: Set<Int>,
    occupiedReason: (Int) -> String?,
): String? = occupiedReason(keyCode) ?: companions.firstNotNullOfOrNull(occupiedReason)

internal class SteeringKeyLearnController(
    val state: LearnUiState,
    val restart: () -> Unit,
)

private const val INLINE_SETTLE_MS = LEARN_COMPANION_WINDOW_MS + 100L

/**
 * Shared steering-wheel key learning controller backed by [SteeringWheelKeyService.learnMode] and
 * [SteeringWheelKeyService.capturedKey].
 *
 * When [continuous] is false (the modal dialog), capture disarms learn mode and waits for explicit
 * confirmation or [SteeringKeyLearnController.restart], timing out after [timeoutMs].
 * When [continuous] is true (inline panels), learn mode is armed only while the lifecycle is
 * RESUMED, and captures settle through [InlineCaptureCommitter] before notifying [onCaptured] so
 * a companion code arriving within [LEARN_COMPANION_WINDOW_MS] can join or mark the press occupied.
 */
@Composable
internal fun rememberSteeringKeyLearner(
    active: Boolean = true,
    continuous: Boolean = false,
    captureCompanions: Boolean = true,
    timeoutMs: Long? = 10_000L,
    occupiedReason: (Int) -> String? = { null },
    onCaptured: ((Int, Set<Int>) -> Unit)? = null,
): SteeringKeyLearnController {
    var state by remember(active) { mutableStateOf<LearnUiState>(LearnUiState.Waiting) }
    val latestOccupiedReason by rememberUpdatedState(occupiedReason)
    val latestOnCaptured by rememberUpdatedState(onCaptured)
    val scope = rememberCoroutineScope()
    val committer = remember(active, continuous, scope) {
        InlineCaptureCommitter(scope, INLINE_SETTLE_MS) { code, companions ->
            latestOnCaptured?.invoke(code, companions)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var lifecycleResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner, continuous, committer) {
        if (!continuous) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> lifecycleResumed = true
                    Lifecycle.Event.ON_PAUSE -> {
                        lifecycleResumed = false
                        committer.cancel()
                        SteeringWheelKeyService.learnMode = false
                        SteeringWheelKeyService.capturedKey.value = null
                    }
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    val armed = active && (!continuous || lifecycleResumed)

    // Clear learn mode AND the captured value on close, so a later reopen can't latch a stale capture.
    DisposableEffect(armed, committer) {
        onDispose {
            committer.cancel()
            if (armed) {
                SteeringWheelKeyService.learnMode = false
                SteeringWheelKeyService.capturedKey.value = null
            }
        }
    }

    // Arm capture, then react ONLY to fresh emissions. The StateFlow replays its current value to a
    // new collector, so we reset it to null first and filterNotNull() drops both that reset and any
    // stale value left from a previous session — reopening therefore always starts at Waiting.
    LaunchedEffect(armed) {
        if (!armed) return@LaunchedEffect
        SteeringWheelKeyService.capturedKey.value = null
        SteeringWheelKeyService.learnMode = true
        SteeringWheelKeyService.capturedKey
            .filterNotNull()
            .collect { r ->
                val companions = if (captureCompanions) r.companions else emptySet()
                val occupied = if (r.assignable) {
                    captureOccupiedReason(r.keyCode, r.companions, latestOccupiedReason)
                } else {
                    null
                }
                state = when {
                    !r.assignable -> {
                        if (continuous) committer.cancel()
                        LearnUiState.Rejected(r.keyCode)
                    }
                    // The service clears learn mode on capture; re-arm so the next press is caught.
                    occupied != null -> {
                        if (continuous) committer.onCapture(r.keyCode, companions, occupied = true)
                        SteeringWheelKeyService.learnMode = true
                        LearnUiState.Occupied(r.keyCode, occupied)
                    }
                    continuous -> {
                        // Keep capturedKey populated so companions from the same press still attach
                        // and UP edges are swallowed, while a different key press starts a fresh capture.
                        SteeringWheelKeyService.learnMode = true
                        committer.onCapture(r.keyCode, companions, occupied = false)
                        LearnUiState.Captured(r.keyCode, companions)
                    }
                    else -> {
                        SteeringWheelKeyService.learnMode = false
                        LearnUiState.Captured(r.keyCode, companions)
                    }
                }
            }
    }

    // Optional timeout while still waiting/rejected/occupied (no assignable capture yet).
    LaunchedEffect(armed, state, timeoutMs) {
        if (armed && timeoutMs != null && state.isWaitingForKey()) {
            delay(timeoutMs)
            if (state.isWaitingForKey()) {
                SteeringWheelKeyService.learnMode = false
                state = LearnUiState.TimedOut
            }
        }
    }

    val restart: () -> Unit = {
        committer.cancel()
        SteeringWheelKeyService.capturedKey.value = null
        SteeringWheelKeyService.learnMode = true
        state = LearnUiState.Waiting
    }

    return SteeringKeyLearnController(state = state, restart = restart)
}

/** True while the learner is still expecting a key press (nothing accepted yet). */
private fun LearnUiState.isWaitingForKey(): Boolean =
    this is LearnUiState.Waiting || this is LearnUiState.Rejected || this is LearnUiState.Occupied
