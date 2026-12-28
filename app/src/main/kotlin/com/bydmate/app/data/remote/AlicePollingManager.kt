package com.bydmate.app.data.remote

import android.util.Log
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.VehicleApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Singleton
class AlicePollingManager @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val sharedAdaptiveLoop: com.bydmate.app.data.loop.SharedAdaptiveLoop,
    private val vehicleApi: VehicleApi,
    private val actionDispatcher: ActionDispatcher,
    httpClient: OkHttpClient,
) {
    constructor(
        settingsRepository: SettingsRepository,
        sharedAdaptiveLoop: com.bydmate.app.data.loop.SharedAdaptiveLoop,
        vehicleApi: VehicleApi,
        actionDispatcher: ActionDispatcher,
    ) : this(settingsRepository, sharedAdaptiveLoop, vehicleApi, actionDispatcher, OkHttpClient())

    // Derived from the shared OkHttpClient (reusing its connection pool) with bounded polling timeouts.
    private val pollClient = httpClient.newBuilder()
        .connectTimeout(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    companion object {
        private const val TAG = "AlicePolling"
        private const val IO_TIMEOUT_SECONDS = 3L
        private const val CALL_TIMEOUT_SECONDS = 5L
        private const val STATE_REPORT_EVERY = 10 // every 10th poll (~25s)
        internal val BACKOFF_DELAYS_MS = longArrayOf(2_500L, 5_000L, 10_000L, 20_000L, 45_000L, 60_000L)
    }

    private var scope: CoroutineScope? = null
    private var pollingJob: Job? = null
    private var pollCount = 0

    @Volatile internal var consecutiveFailures: Int = 0
        private set

    /** Test seam for deterministic backoff delay timing. */
    internal var delayProvider: (Int) -> Long = ::backoffDelayMs

    // Set by TrackingService from DiPlus data — no extra DiPlus calls
    @Volatile var latestData: DiParsData? = null

    internal fun backoffDelayMs(failures: Int): Long =
        BACKOFF_DELAYS_MS[failures.coerceIn(0, BACKOFF_DELAYS_MS.lastIndex)]

    fun start() {
        if (pollingJob?.isActive == true) return
        consecutiveFailures = 0
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        // Flow collector: Alice's own subscription to the shared loop so it
        // doesn't depend on TrackingService writing latestData on every tick.
        s.launch {
            sharedAdaptiveLoop.flow.collect { data -> latestData = data }
        }
        pollingJob = s.launch {
            Log.i(TAG, "Polling started")
            while (true) {
                val ok = try {
                    poll()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Poll error: ${e.message}")
                    false
                }
                consecutiveFailures = if (ok) 0 else consecutiveFailures + 1
                delay(delayProvider(consecutiveFailures))
            }
        }
    }

    fun stop() {
        pollingJob?.cancel()
        pollingJob = null
        scope?.cancel()
        scope = null
        Log.i(TAG, "Polling stopped")
    }

    val isRunning: Boolean get() = pollingJob?.isActive == true

    internal suspend fun poll(): Boolean {
        val endpoint = settingsRepository.getString(SettingsRepository.KEY_ALICE_ENDPOINT, "")
        val apiKey = settingsRepository.getString(SettingsRepository.KEY_ALICE_API_KEY, "")
        if (endpoint.isBlank() || apiKey.isBlank()) return true

        val request = Request.Builder()
            .url("$endpoint/api/poll")
            .header("X-Api-Key", apiKey)
            .build()

        val t0 = System.currentTimeMillis()
        val pollResult = executeCancellable(request) { response ->
            val ms = System.currentTimeMillis() - t0
            if (!response.isSuccessful) {
                Log.w(TAG, "Poll HTTP ${response.code} (${ms}ms)")
                return@executeCancellable null
            }
            val body = response.body?.string() ?: return@executeCancellable null
            val json = JSONObject(body)
            ms to (json.optJSONArray("commands") ?: return@executeCancellable null)
        } ?: return false
        val (elapsed, commands) = pollResult

        if (commands.length() == 0) {
            Log.d(TAG, "Poll OK (${elapsed}ms) - empty")
            // Report real device state every Nth poll
            pollCount++
            if (pollCount >= STATE_REPORT_EVERY) {
                pollCount = 0
                reportState(endpoint, apiKey)
            }
            return true
        }
        Log.i(TAG, "Received ${commands.length()} command(s) (${elapsed}ms)")

        val ackIds = mutableListOf<String>()
        for (i in 0 until commands.length()) {
            val cmd = commands.getJSONObject(i)
            val id = cmd.getString("id")
            val command = cmd.getString("command")
            Log.i(TAG, "Executing: '$command' (id=$id)")
            // Alice bypasses ActionDispatcher.dispatch (raw vehicleApi), so run the exact same
            // fresh-speed safety gate (windows, sunroof, frunk, unlock, terrain modes, forbidden
            // patterns; never trusts a stale poll snapshot). Ack anyway so VPS won't retry.
            // Log-only path — the BlockReason is never shown to a user, so it is not localized.
            val block = actionDispatcher.gateCommand(command)
            if (block != null) {
                Log.w(TAG, "Blocked: '$command' → $block")
                ackIds.add(id)
                continue
            }
            val result = vehicleApi.dispatch(command)
            val success = result.isSuccess
            Log.i(TAG, "Result: $command → ${if (success) "OK" else "FAIL: ${result.exceptionOrNull()?.message}"}")
            // Crowd-validation: ack regardless of success. Unmapped/Unsupported commands
            // get a "done" signal to VPS so Alice does not retry forever. The vehicle_write_log
            // DAO row carries the actual outcome for diagnostics.
            ackIds.add(id)
        }

        if (ackIds.isNotEmpty()) {
            ack(endpoint, apiKey, ackIds)
        }
        return true
    }

    private suspend fun <T> executeCancellable(request: Request, handle: (Response) -> T): T =
        suspendCancellableCoroutine { cont ->
            val call = pollClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                @Suppress("TooGenericExceptionCaught")
                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use(handle)
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resumeWithException(e)
                        return
                    }
                    if (cont.isActive) cont.resume(result)
                }
            })
        }

    private suspend fun reportState(endpoint: String, apiKey: String) {
        val data = latestData ?: return
        try {
            val json = data.toAliceStateJson()
            val request = Request.Builder()
                .url("$endpoint/api/state")
                .header("X-Api-Key", apiKey)
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()
            executeCancellable(request) { Unit }
            Log.d(TAG, "State reported")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "State report failed: ${e.message}")
        }
    }

    private suspend fun ack(endpoint: String, apiKey: String, ids: List<String>) {
        try {
            val json = JSONObject().apply {
                put("ids", JSONArray(ids))
            }
            val request = Request.Builder()
                .url("$endpoint/api/ack")
                .header("X-Api-Key", apiKey)
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()
            executeCancellable(request) { Unit }
            Log.i(TAG, "Acked ${ids.size} command(s)")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Ack failed: ${e.message}")
        }
    }
}

private fun DiParsData.toAliceStateJson(): JSONObject = JSONObject().apply {
    windowFL?.let { put("windowFL", it) }
    windowFR?.let { put("windowFR", it) }
    windowRL?.let { put("windowRL", it) }
    windowRR?.let { put("windowRR", it) }
    sunroof?.let { put("sunroof", it) }
    trunk?.let { put("trunk", it) }
    lockFL?.let { put("lockFL", it) }
    acStatus?.let { put("acStatus", it) }
    acTemp?.let { put("acTemp", it) }
    acCirc?.let { put("acCirc", it) }
    insideTemp?.let { put("insideTemp", it) }
}
