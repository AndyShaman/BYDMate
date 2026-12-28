@file:Suppress("MatchingDeclarationName") // the HTTP helpers shared by the map clients, not a file for one class

package com.bydmate.app.data.charging

import com.bydmate.app.BuildConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Delay before launching the secondary Overpass mirror concurrently while primary is still in flight. */
internal const val OVERPASS_HEDGE_DELAY_MS = 1_500L

/** overpass-api.de answers 406 to OkHttp's default User-Agent (`okhttp/x.y.z`) and serves a
 *  client that names itself; Nominatim's usage policy asks for the same. Shared by every map
 *  and charging-station client. */
internal const val MAP_USER_AGENT = "BYDMate/${BuildConfig.VERSION_NAME} (+https://github.com/AndyShaman/BYDMate)"

/** A server answered, but with nothing usable. The message is a fixed reason code ("HTTP 503",
 *  "bad JSON"), safe for a user-shared log: never a URL, coordinates or a place name. */
internal class MapBadAnswer(reason: String) : IOException(reason)

/** For a per-server log line: the reason code of a [MapBadAnswer], else the exception class. */
internal fun mapOutcome(e: IOException): String = if (e is MapBadAnswer) e.message.orEmpty() else e.javaClass.simpleName

internal fun monotonicMs(): Long = System.nanoTime() / 1_000_000

/** A station's name when the map gives neither a name nor an address. */
internal const val DEFAULT_STATION_NAME = "Зарядная станция"

/** Android's org.json turns a JSON null into the string "null" in optString: keep it null. */
internal fun JSONObject.text(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

/**
 * Runs the call on OkHttp's thread pool and cancels it with the coroutine (a blocking execute()
 * would keep a cancelled voice turn waiting for the whole call timeout). [read] consumes a 2xx
 * answer on the OkHttp thread, so parsing a large body never touches the caller's thread; any
 * failure inside it, a malformed body included, ends as an IOException, never as a crash of
 * that thread.
 */
internal suspend fun <T> Call.awaitRead(read: (Response) -> T): T = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            cont.resumeWithException(e)
        }

        // Android's org.json JSONException is a checked Exception, the JVM library's a
        // RuntimeException: both are caught by name, and any other runtime surprise of a
        // malformed body lands here too instead of killing OkHttp's thread.
        @Suppress("TooGenericExceptionCaught")
        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use { resp ->
                    if (!resp.isSuccessful) throw MapBadAnswer("HTTP ${resp.code}")
                    read(resp)
                }
            } catch (e: IOException) {
                cont.resumeWithException(e)
                return
            } catch (_: JSONException) {
                cont.resumeWithException(MapBadAnswer("bad JSON"))
                return
            } catch (_: RuntimeException) {
                cont.resumeWithException(MapBadAnswer("bad answer"))
                return
            }
            cont.resume(result)
        }
    })
}

private sealed interface HedgeOutcome<out T> {
    data class Success<T>(val value: T) : HedgeOutcome<T>
    data class Failure(val index: Int, val error: IOException) : HedgeOutcome<Nothing>
}

internal class HedgedTask<T>(val hedgeDelayMs: Long, val run: suspend () -> T)

internal class HedgedFailureException(val errors: List<IOException?>) : IOException("all hedged attempts failed")

/**
 * Runs staggered [tasks] concurrently and returns the first success, cancelling all losing calls.
 * Task 0 starts immediately; each subsequent task starts after its [HedgedTask.hedgeDelayMs]
 * offset from the race start, or immediately once all previously launched tasks have failed.
 */
internal suspend fun <T> raceHedged(tasks: List<HedgedTask<T>>): T = coroutineScope {
    require(tasks.isNotEmpty())
    val results = Channel<HedgeOutcome<T>>(Channel.UNLIMITED)
    val jobs = mutableListOf<Job>()
    val errors = arrayOfNulls<IOException>(tasks.size)
    var nextIdx = 0
    var failures = 0
    val startMs = monotonicMs()

    fun launchNext() {
        val idx = nextIdx++
        val task = tasks[idx]
        jobs += launch {
            try {
                results.trySend(HedgeOutcome.Success(task.run()))
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                results.trySend(HedgeOutcome.Failure(idx, e))
            }
        }
    }

    try {
        launchNext()
        while (failures < tasks.size) {
            if (nextIdx == failures && nextIdx < tasks.size) {
                launchNext()
                continue
            }
            val outcome = receiveOrHedgeTimeout(results, tasks, nextIdx, startMs)
            when (outcome) {
                null -> launchNext()
                is HedgeOutcome.Success -> return@coroutineScope outcome.value
                is HedgeOutcome.Failure -> {
                    errors[outcome.index] = outcome.error
                    failures++
                }
            }
        }
        throw HedgedFailureException(errors.toList())
    } finally {
        jobs.forEach { it.cancel() }
        results.close()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun <T> receiveOrHedgeTimeout(
    results: Channel<HedgeOutcome<T>>,
    tasks: List<HedgedTask<T>>,
    nextIdx: Int,
    startMs: Long,
): HedgeOutcome<T>? {
    results.tryReceive().getOrNull()?.let { return it }
    if (nextIdx >= tasks.size) return results.receive()
    val waitMs = (startMs + tasks[nextIdx].hedgeDelayMs - monotonicMs()).coerceAtLeast(0L)
    if (waitMs == 0L) return null
    // select is atomic: onTimeout never consumes/drops a channel element handed off on the boundary.
    return select {
        results.onReceive { it }
        onTimeout(waitMs) { null }
    }
}
