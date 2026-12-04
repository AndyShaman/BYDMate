package com.bydmate.app.data.vehicle

import android.util.Log
import com.bydmate.app.data.autoservice.SentinelDecoder
import com.bydmate.app.data.nativestack.FidAddresses
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Raw value of a wiper service fid, sentinels kept. Null means the read did not complete. */
fun interface WiperReader {
    suspend fun read(dev: Int, fid: Int): Int?
}

/**
 * Front wiper service position (chat case 266, Seagull catalog): raise (1) into service position
 * and park (2) back to rest. Not validated on Leopard 3, so nothing is written unless the support
 * flag says the function is fitted (2):
 *  - support read failed, threw, or returned a sentinel other than 65535 → UNREACHABLE, nothing written
 *  - support value other than 2 (0, 1, 3, 65535 …)                      → NOT_EQUIPPED, nothing written
 *  - state already equals the target (1 for raise, 2 for park)          → OK "already", nothing written
 *  - raise only: gear must be P (1) and speed 0 km/h, checked before the write and again in the
 *    writer's beforeSend guard through [LockedReader]; unknown gear or speed holds it → BLOCKED
 *  - park has no gear or speed gate and reads neither
 *  - TRANSIENT write → UNREACHABLE, nothing written
 *  - state read back up to 6 times, 500 ms apart: target → OK; stayed equal to before → NO_EFFECT;
 *    failed read or any other value → UNCONFIRMED.
 * Commands run one at a time under [mutex].
 */
class WiperServiceChannel(
    private val writer: GuardedWriter,
    private val reader: WiperReader,
    /** Speed now, km/h rounded up; null = unknown. */
    private val speed: suspend () -> Int?,
    /** Current gear (1 = P); null = unknown. */
    private val gear: suspend () -> Int?,
) {
    enum class Result { OK, NOT_EQUIPPED, BLOCKED, NO_EFFECT, UNREACHABLE, UNCONFIRMED }

    /**
     * [verdict] ends the channel's log line (OK, already, no wiper service, support unreadable,
     * blocked gear=<g> speed=<s>, unreachable, no effect, unconfirmed read=<v>); [written] says
     * whether the command was written; [state] is the last service state read (null when the read
     * failed or never happened).
     */
    data class Outcome(val result: Result, val verdict: String, val written: Boolean, val state: Int?)

    private val mutex = Mutex()

    suspend fun raise(): Outcome = mutex.withLock { actuate(Move.RAISE) }

    suspend fun park(): Outcome = mutex.withLock { actuate(Move.PARK) }

    private suspend fun actuate(move: Move): Outcome {
        val has = read(WriteAllowlist.WIPER_SERVICE_HAS_FID)
        if (has != HAS_FITTED) return refused(move.want, has)

        val before = read(WriteAllowlist.WIPER_SERVICE_STATE_FID)
        val head = "Wiper: want=${move.want} has=$has before=${render(before)}"
        if (before == move.target) {
            Log.i(TAG, "$head -> already, nothing written")
            return Outcome(Result.OK, "already", false, before)
        }

        if (move.gated) {
            preSendBlock()?.let { return blocked(head, it) }
        }

        var held: String? = null
        val status = writer.write(move.action, move.target) { locked ->
            if (!move.gated) true else lastCheck(locked).also { held = it } == null
        }
        held?.let { return blocked("$head at-send", it) }

        val after = mutableListOf<Int?>()
        fun log(verdict: String) = Log.i(
            TAG,
            "$head status=$status after=[${after.joinToString(",") { render(it) }}] -> $verdict",
        )
        if (status == WriteOutcome.TRANSIENT) {
            log("unreachable")
            return Outcome(Result.UNREACHABLE, "unreachable", false, null)
        }

        val outcome = readBack(after, move.target) ?: unsettled(before, after.last())
        log(outcome.verdict)
        return outcome
    }

    private suspend fun preSendBlock(): String? {
        val g = runCatching { gear() }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        val kmh = runCatching { speed() }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        return gateVerdict(g, kmh)
    }

    private suspend fun lastCheck(locked: LockedReader): String? {
        val gearAddr = FidAddresses.of("gear")
        val g = readGuarded({ Log.w(TAG, "Wiper: locked gear read failed: ${it.message}") }) {
            locked.readInt(gearAddr.device, gearAddr.fid)
        }
        val kmh = lockedGuardSpeedKmh(locked)
        return gateVerdict(g, kmh)
    }

    private fun gateVerdict(g: Int?, kmh: Int?): String? =
        if (g == GEAR_PARK && kmh == 0) null else "blocked gear=${g ?: "?"} speed=${kmh ?: "?"}"

    private fun blocked(head: String, verdict: String): Outcome {
        Log.i(TAG, "$head -> $verdict, nothing written")
        return Outcome(Result.BLOCKED, verdict, false, null)
    }

    /** Up to [READBACK_ATTEMPTS] reads of the service state into [after]; stops as soon as it matches [target]. */
    private suspend fun readBack(after: MutableList<Int?>, target: Int): Outcome? {
        repeat(READBACK_ATTEMPTS) {
            delay(READBACK_DELAY_MS)
            val value = read(WriteAllowlist.WIPER_SERVICE_STATE_FID)
            after += value
            if (value == target) return Outcome(Result.OK, "OK", true, value)
        }
        return null
    }

    /** The exit without a write: the support flag read failed, or the function is not fitted. */
    private fun refused(want: String, has: Int?): Outcome {
        // 65535 (no CAN link) is how a car without the function answers; other sentinels are read errors.
        val unreadable = has == null ||
            (has != SentinelDecoder.FEATURE_LINK_ERROR && SentinelDecoder.decodeInt(has) == null)
        val outcome = if (unreadable) Outcome(Result.UNREACHABLE, "support unreadable", false, null)
            else Outcome(Result.NOT_EQUIPPED, "no wiper service", false, null)
        Log.i(TAG, "Wiper: want=$want has=${render(has)} -> ${outcome.verdict}, nothing written")
        return outcome
    }

    /** A throwing read is a failed read, not a verdict. */
    private suspend fun read(fid: Int): Int? =
        readGuarded({ Log.w(TAG, "Wiper: read fid=$fid failed: ${it.message}") }) {
            reader.read(WriteAllowlist.WIPER_DEV, fid)
        }

    private enum class Move(val want: String, val action: String, val target: Int, val gated: Boolean) {
        RAISE("raise", "wiper_service_up", 1, gated = true),
        PARK("park", "wiper_service_park", 2, gated = false),
    }

    private companion object {
        const val TAG = "WiperServiceChannel"
        const val HAS_FITTED = 2
        const val GEAR_PARK = 1
        const val READBACK_ATTEMPTS = 6
        const val READBACK_DELAY_MS = 500L
    }
}

/** The readback gave no verdict. A failed read or a sentinel proves nothing. */
private fun unsettled(before: Int?, state: Int?): WiperServiceChannel.Outcome =
    if (state != null && SentinelDecoder.decodeInt(state) != null && state == before) {
        WiperServiceChannel.Outcome(WiperServiceChannel.Result.NO_EFFECT, "no effect", true, state)
    } else {
        WiperServiceChannel.Outcome(WiperServiceChannel.Result.UNCONFIRMED, "unconfirmed read=${render(state)}", true, state)
    }
