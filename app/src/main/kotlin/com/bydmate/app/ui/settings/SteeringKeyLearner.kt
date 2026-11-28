package com.bydmate.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.bydmate.app.cluster.SteeringWheelKeyService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull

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

/**
 * Shared steering-wheel key learning controller backed by [SteeringWheelKeyService.learnMode] and
 * [SteeringWheelKeyService.capturedKey].
 *
 * When [continuous] is false (the modal dialog), capture disarms learn mode and waits for explicit
 * confirmation or [SteeringKeyLearnController.restart], timing out after [timeoutMs].
 * When [continuous] is true (inline panels), each valid capture immediately notifies [onCaptured]
 * and re-arms learn mode while keeping [SteeringWheelKeyService.capturedKey] intact so companion
 * codes arriving within the companion window still join the same press.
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

    // Clear learn mode AND the captured value on close, so a later reopen can't latch a stale capture.
    DisposableEffect(active) {
        onDispose {
            if (active) {
                SteeringWheelKeyService.learnMode = false
                SteeringWheelKeyService.capturedKey.value = null
            }
        }
    }

    // Arm capture, then react ONLY to fresh emissions. The StateFlow replays its current value to a
    // new collector, so we reset it to null first and filterNotNull() drops both that reset and any
    // stale value left from a previous session — reopening therefore always starts at Waiting.
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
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
                    !r.assignable -> LearnUiState.Rejected(r.keyCode)
                    // The service clears learn mode on capture; re-arm so the next press is caught.
                    occupied != null -> {
                        SteeringWheelKeyService.learnMode = true
                        LearnUiState.Occupied(r.keyCode, occupied)
                    }
                    continuous -> {
                        // Keep capturedKey populated so companions from the same press still attach
                        // and UP edges are swallowed, while a different key press starts a fresh capture.
                        SteeringWheelKeyService.learnMode = true
                        latestOnCaptured?.invoke(r.keyCode, companions)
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
    LaunchedEffect(active, state, timeoutMs) {
        if (active && timeoutMs != null && state.isWaitingForKey()) {
            delay(timeoutMs)
            if (state.isWaitingForKey()) {
                SteeringWheelKeyService.learnMode = false
                state = LearnUiState.TimedOut
            }
        }
    }

    val restart: () -> Unit = {
        SteeringWheelKeyService.capturedKey.value = null
        SteeringWheelKeyService.learnMode = true
        state = LearnUiState.Waiting
    }

    return SteeringKeyLearnController(state = state, restart = restart)
}

/** True while the learner is still expecting a key press (nothing accepted yet). */
private fun LearnUiState.isWaitingForKey(): Boolean =
    this is LearnUiState.Waiting || this is LearnUiState.Rejected || this is LearnUiState.Occupied
