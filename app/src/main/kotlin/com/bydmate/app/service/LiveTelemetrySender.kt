package com.bydmate.app.service

import android.location.Location
import android.util.Log
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.remote.IternioIntervalPolicy
import com.bydmate.app.data.remote.IternioRateLimitException
import com.bydmate.app.data.remote.IternioServerErrorException
import com.bydmate.app.data.remote.IternioTelemetryClient
import com.bydmate.app.data.remote.WebhookAcceptOptions
import com.bydmate.app.data.remote.WebhookDelivery
import com.bydmate.app.data.remote.WebhookOutbox
import com.bydmate.app.data.remote.WebhookScope
import com.bydmate.app.data.remote.WebhookTelemetryClient
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.service.TrackingService.Companion.locationForTelemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

class LiveTelemetrySender(
    private val settingsRepository: SettingsRepository,
    private val serviceScope: CoroutineScope,
    private val autoserviceClient: com.bydmate.app.data.autoservice.AutoserviceClient,
    private val iternioTelemetryClient: IternioTelemetryClient,
    private val webhookTelemetryClient: WebhookTelemetryClient,
) {
    /** Test seam for deterministic clock in unit tests. */
    internal var nowMs: () -> Long = System::currentTimeMillis

    /** Test seam for the service's GPS location flow. */
    internal var locationFlow: StateFlow<Location?> = TrackingService.lastLocation

    // Separate cadence clocks and single-flight guards so a slow/flushing webhook never stalls ABRP
    // and a slow ABRP request never drops due webhook samples.
    private val abrpLock = Any()
    @Volatile private var lastAbrpMs: Long = 0L
    private val iternioInFlight = AtomicBoolean(false)
    @Volatile private var iternioCooldownUntilMs: Long = 0L
    @Volatile private var iternioConsecutive5xx: Int = 0
    private val iternioTally = com.bydmate.app.data.remote.SendTally()
    private val iternioLogThrottle = com.bydmate.app.data.autoservice.LogThrottle(com.bydmate.app.data.remote.SendTally.WINDOW_MS)
    @Volatile private var lastTelemetryState: IternioIntervalPolicy.TelemetryState? = null

    private val webhookLock = Any()
    @Volatile private var lastWebhookSampleMs: Long = 0L
    private val webhookInFlight = AtomicBoolean(false)
    private val webhookOutbox = WebhookOutbox(now = { nowMs() })
    private val observedWebhookResetEpoch = java.util.concurrent.atomic.AtomicLong(
        settingsRepository.currentWebhookResetEpoch,
    )

    internal val webhookPendingCount: Int
        get() {
            syncWebhookResetEpoch(settingsRepository, webhookOutbox, observedWebhookResetEpoch)
            return webhookOutbox.pendingCount
        }

    /**
     * Отправка живой телеметрии с адаптивной частотой (см.
     * [IternioIntervalPolicy]): 1 с в движении, 8 с при зарядке, 30 с на
     * парковке.
     *
     * Получателей два и они полностью независимы: [IternioTelemetryClient] (ABRP)
     * и [WebhookTelemetryClient] (свой URL пользователя). Каждый имеет свой
     * single-flight и таймер: зависший или досылающий архив вебхук никогда не
     * блокирует ABRP, а точки вебхука, подошедшие во время активного запроса,
     * буферизуются во временном staging-списке и переносятся в очередь при сбое.
     */
    fun maybeSendIternioTelemetry(data: DiParsData, nowMs: Long) {
        val state = IternioIntervalPolicy.classifyFromDiPars(data)
        val intervalSec = IternioIntervalPolicy.intervalSec(state)
        val intervalMs = intervalSec * 1000L
        if (state != lastTelemetryState) {
            Log.i(
                TAG,
                "Iternio state: ${lastTelemetryState ?: "-"} -> $state " +
                    "(gear=${data.gear} speed=${data.speed} gun=${data.chargeGunState})",
            )
            lastTelemetryState = state
        }

        launchAbrpIfDue(data, state, intervalSec, intervalMs, nowMs)
        launchWebhookIfDue(data, state, intervalMs, nowMs)
    }

    private fun launchAbrpIfDue(
        data: DiParsData,
        state: IternioIntervalPolicy.TelemetryState,
        intervalSec: Int,
        intervalMs: Long,
        snapshotMs: Long,
    ) {
        if (settingsRepository.isKeyCached(SettingsRepository.KEY_ABRP_ENABLED) &&
            settingsRepository.peekCachedString(SettingsRepository.KEY_ABRP_ENABLED) != "true"
        ) return
        synchronized(abrpLock) {
            if (snapshotMs - lastAbrpMs < intervalMs) return
        }
        if (snapshotMs < iternioCooldownUntilMs) return
        if (!iternioInFlight.compareAndSet(false, true)) return
        serviceScope.launch {
            try {
                sendAbrpTick(data, state, intervalSec, snapshotMs)
            } catch (e: Exception) {
                Log.w(TAG, "Телеметрия Iternio: ${e.message}")
            } finally {
                iternioInFlight.set(false)
            }
        }
    }

    private suspend fun sendAbrpTick(
        data: DiParsData,
        state: IternioIntervalPolicy.TelemetryState,
        intervalSec: Int,
        snapshotMs: Long,
    ) {
        if (settingsRepository.getString(SettingsRepository.KEY_ABRP_ENABLED, "false") != "true") return
        val token = settingsRepository.getString(SettingsRepository.KEY_ABRP_USER_TOKEN, "").trim()
        if (token.isEmpty() || snapshotMs < iternioCooldownUntilMs) return

        val apiKey = settingsRepository.getString(SettingsRepository.KEY_ABRP_API_KEY, "")
        val abrpSendLocation =
            settingsRepository.getString(SettingsRepository.KEY_ABRP_SEND_LOCATION, "false") == "true"
        val telemetry = buildTelemetrySnapshot(data, state, snapshotMs) ?: return
        val abrpLocation = locationForTelemetry(abrpSendLocation, locationFlow.value, nowMs())
        if (iternioLogThrottle.shouldLog("send")) {
            logAbrpSample(TAG, data, state, intervalSec, abrpLocation != null)
        }

        val sentAtMs = nowMs()
        iternioTelemetryClient.sendTelemetry(
            apiKey = apiKey,
            userToken = token,
            telemetry = withLocation(telemetry, abrpLocation),
        ).onSuccess {
            synchronized(abrpLock) { lastAbrpMs = snapshotMs }
            iternioConsecutive5xx = 0
            val doneMs = nowMs()
            iternioTally.record(true, doneMs - sentAtMs, doneMs)?.let { Log.i(TAG, "Iternio $it") }
        }.onFailure { e ->
            val doneMs = nowMs()
            iternioTally.record(false, doneMs - sentAtMs, doneMs)?.let { Log.i(TAG, "Iternio $it") }
            handleAbrpFailure(e, snapshotMs)
        }
    }

    private fun launchWebhookIfDue(
        data: DiParsData,
        state: IternioIntervalPolicy.TelemetryState,
        intervalMs: Long,
        snapshotMs: Long,
    ) {
        syncWebhookResetEpoch(settingsRepository, webhookOutbox, observedWebhookResetEpoch)
        if (webhookOutbox.pendingCount == 0 &&
            settingsRepository.isKeyCached(SettingsRepository.KEY_WEBHOOK_ENABLED) &&
            settingsRepository.peekCachedString(SettingsRepository.KEY_WEBHOOK_ENABLED) != "true"
        ) return
        val sampleDue = synchronized(webhookLock) {
            if (snapshotMs - lastWebhookSampleMs < intervalMs) {
                false
            } else {
                lastWebhookSampleMs = snapshotMs
                true
            }
        }
        if (!sampleDue) return
        // Capture reset epoch synchronously at sample acceptance so an OFF -> ON toggle occurring
        // before the launched coroutine starts executing still invalidates this sample.
        val sampleEpoch = settingsRepository.currentWebhookResetEpoch

        if (!webhookInFlight.compareAndSet(false, true)) {
            serviceScope.launch { enqueueWebhookInFlight(data, state, snapshotMs, sampleEpoch) }
            return
        }
        serviceScope.launch {
            try {
                sendWebhookTick(data, state, intervalMs, snapshotMs, sampleEpoch)
            } catch (e: Exception) {
                Log.w(TAG, "Вебхук: ${e.message}")
            } finally {
                webhookInFlight.set(false)
            }
        }
    }

    private suspend fun enqueueWebhookInFlight(
        data: DiParsData,
        state: IternioIntervalPolicy.TelemetryState,
        snapshotMs: Long,
        sampleEpoch: Long,
    ) {
        try {
            syncWebhookResetEpoch(settingsRepository, webhookOutbox, observedWebhookResetEpoch)
            if (settingsRepository.currentWebhookResetEpoch != sampleEpoch) return
            val cfg = readWebhookSettings(settingsRepository)
            if (!cfg.enabled || !cfg.sendArchive) return
            val body = buildWebhookBody(data, state, snapshotMs, cfg.sendLocation) ?: return
            if (settingsRepository.currentWebhookResetEpoch != sampleEpoch) {
                syncWebhookResetEpoch(settingsRepository, webhookOutbox, observedWebhookResetEpoch)
                return
            }
            val sampleScope = WebhookScope(cfg.url, cfg.sendLocation, sampleEpoch)
            val dropped = webhookOutbox.enqueueInFlight(
                payload = body,
                sampleScope = sampleScope,
                sendArchive = true,
                sampleTimeMs = snapshotMs,
            )
            if (dropped > 0) {
                Log.w(TAG, "Вебхук: переполнение буфера ожидания, вытеснено $dropped")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Вебхук буфер: ${e.message}")
        }
    }

    private suspend fun sendWebhookTick(
        data: DiParsData,
        state: IternioIntervalPolicy.TelemetryState,
        intervalMs: Long,
        snapshotMs: Long,
        sampleEpoch: Long,
    ) {
        syncWebhookResetEpoch(settingsRepository, webhookOutbox, observedWebhookResetEpoch)
        if (settingsRepository.currentWebhookResetEpoch != sampleEpoch) return
        val cfg = readWebhookSettings(settingsRepository)
        webhookOutbox.syncConfig(cfg.enabled, cfg.url, cfg.sendLocation, cfg.sendArchive, sampleEpoch)
        if (!cfg.enabled) return

        val body = buildWebhookBody(data, state, snapshotMs, cfg.sendLocation) ?: return
        if (settingsRepository.currentWebhookResetEpoch != sampleEpoch) {
            syncWebhookResetEpoch(settingsRepository, webhookOutbox, observedWebhookResetEpoch)
            return
        }
        val sampleScope = WebhookScope(cfg.url, cfg.sendLocation, sampleEpoch)
        val outcome = webhookOutbox.accept(
            payload = body,
            options = WebhookAcceptOptions(
                sendArchive = cfg.sendArchive,
                maxFlushPerTick = flushBudgetFor(state),
                sampleScope = sampleScope,
                sampleTimeMs = snapshotMs,
                flushDeadlineMs = snapshotMs + intervalMs,
            ),
            canContinue = { webhookStillMatches(cfg, sampleEpoch) },
        ) { raw ->
            if (settingsRepository.currentWebhookResetEpoch != sampleEpoch) {
                syncWebhookResetEpoch(settingsRepository, webhookOutbox, observedWebhookResetEpoch)
                Result.failure(java.io.IOException("webhook settings reset"))
            } else {
                webhookTelemetryClient.sendBody(cfg.url, cfg.secret, raw)
            }
        }
        logWebhookDelivery(TAG, outcome)
    }

    private suspend fun webhookStillMatches(cfg: WebhookSettings, epochAtStart: Long): Boolean {
        val live = readWebhookSettings(settingsRepository)
        val liveEpoch = settingsRepository.currentWebhookResetEpoch
        observedWebhookResetEpoch.set(liveEpoch)
        val cleared = webhookOutbox.syncConfig(
            live.enabled, live.url, live.sendLocation, live.sendArchive, liveEpoch,
        )
        val locationSafe = !cfg.sendLocation || live.sendLocation
        val epochUnchanged = cleared == 0 && liveEpoch == epochAtStart
        val activeAndSameUrl = live.enabled && live.sendArchive && live.url == cfg.url
        return epochUnchanged && activeAndSameUrl && locationSafe
    }

    private suspend fun buildWebhookBody(
        data: DiParsData,
        state: IternioIntervalPolicy.TelemetryState,
        snapshotMs: Long,
        sendLocation: Boolean,
    ): String? {
        val telemetry = buildTelemetrySnapshot(data, state, snapshotMs) ?: return null
        val location = locationForTelemetry(sendLocation, locationFlow.value, nowMs())
        return WebhookHybridFields.addTo(withLocation(telemetry, location), data).toString()
    }

    private suspend fun buildTelemetrySnapshot(
        data: DiParsData,
        state: IternioIntervalPolicy.TelemetryState,
        snapshotMs: Long,
    ): JSONObject? {
        val carModel = settingsRepository.getString(SettingsRepository.KEY_ABRP_CAR_MODEL, "")
            .trim().takeIf { it.isNotEmpty() }
        val readSnapshots = state == IternioIntervalPolicy.TelemetryState.CHARGING
        val battery = if (readSnapshots) {
            runCatching { autoserviceClient.readBatterySnapshot() }.getOrNull()
        } else null
        val charging = if (readSnapshots) {
            runCatching { autoserviceClient.readChargingSnapshot() }.getOrNull()
        } else null
        return iternioTelemetryClient.buildTelemetry(
            data = data,
            nominalCapacityKwh = settingsRepository.getBatteryCapacity(),
            battery = battery,
            charging = charging,
            carModel = carModel,
            enginePowerKw = data.power?.toInt(),
            sampleTimeMs = snapshotMs,
        )
    }

    private fun handleAbrpFailure(e: Throwable, snapshotMs: Long) {
        when (e) {
            is IternioRateLimitException -> {
                val backoffSec = e.retryAfterSec ?: 300
                iternioCooldownUntilMs = snapshotMs + backoffSec * 1000L
                Log.w(TAG, "Iternio 429, cooldown ${backoffSec}s")
            }
            is IternioServerErrorException -> {
                iternioConsecutive5xx = (iternioConsecutive5xx + 1).coerceAtMost(6)
                val backoffSec = (8 shl (iternioConsecutive5xx - 1)).coerceAtMost(300)
                iternioCooldownUntilMs = snapshotMs + backoffSec * 1000L
                Log.w(TAG, "Iternio ${e.httpStatus}, cooldown ${backoffSec}s (n=$iternioConsecutive5xx)")
            }
            else -> Log.w(TAG, "Телеметрия Iternio: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "TrackingService"
    }
}

private fun syncWebhookResetEpoch(
    settingsRepository: SettingsRepository,
    outbox: WebhookOutbox,
    observedEpoch: java.util.concurrent.atomic.AtomicLong,
): Boolean {
    val live = settingsRepository.currentWebhookResetEpoch
    val prev = observedEpoch.getAndSet(live)
    if (live == prev) return false
    outbox.syncConfig(enabled = false, url = "", sendLocation = false, sendArchive = false)
    return true
}

private const val FLUSH_BATCH_CHARGING = 25
private const val FLUSH_BATCH_PARKED = 50

private fun flushBudgetFor(state: IternioIntervalPolicy.TelemetryState): Int = when (state) {
    IternioIntervalPolicy.TelemetryState.DRIVING -> WebhookOutbox.DEFAULT_FLUSH_BATCH
    IternioIntervalPolicy.TelemetryState.CHARGING -> FLUSH_BATCH_CHARGING
    IternioIntervalPolicy.TelemetryState.PARKED -> FLUSH_BATCH_PARKED
}

private data class WebhookSettings(
    val enabled: Boolean,
    val url: String,
    val secret: String,
    val sendLocation: Boolean,
    val sendArchive: Boolean,
)

private suspend fun readWebhookSettings(settingsRepository: SettingsRepository): WebhookSettings {
    if (settingsRepository.getString(SettingsRepository.KEY_WEBHOOK_ENABLED, "false") != "true") {
        return WebhookSettings(
            enabled = false,
            url = "",
            secret = "",
            sendLocation = false,
            sendArchive = false,
        )
    }
    val url = settingsRepository.getString(SettingsRepository.KEY_WEBHOOK_URL, "").trim()
    val secret = settingsRepository.getString(SettingsRepository.KEY_WEBHOOK_SECRET, "")
    val enabled = url.isNotEmpty()
    val sendLocation = settingsRepository.getString(SettingsRepository.KEY_WEBHOOK_SEND_LOCATION, "false") == "true"
    val sendArchive = settingsRepository.getString(SettingsRepository.KEY_WEBHOOK_SEND_ARCHIVE, "true") == "true"
    return WebhookSettings(
        enabled = enabled,
        url = url,
        secret = secret,
        sendLocation = sendLocation,
        sendArchive = sendArchive,
    )
}

private fun logAbrpSample(
    tag: String,
    data: DiParsData,
    state: IternioIntervalPolicy.TelemetryState,
    intervalSec: Int,
    hasGps: Boolean,
) {
    Log.i(
        tag,
        "Iternio send: state=$state interval=${intervalSec}s " +
            "gear=${data.gear} speed=${data.speed} soc=${data.soc} " +
            "hv=${data.hvVoltage ?: "-"}/${data.hvCurrent ?: "-"} " +
            "setpoint=${data.acTemp ?: "-"} gps=$hasGps",
    )
}

private fun logWebhookDelivery(tag: String, outcome: WebhookDelivery) {
    when {
        outcome.held && outcome.dropped > 0 ->
            Log.w(tag, "Вебхук: переполнение очереди, вытеснено ${outcome.dropped} (в очереди ${outcome.pending})")
        outcome.held -> Unit
        !outcome.freshAccepted ->
            Log.w(
                tag,
                "Вебхук: ${outcome.failureMessage}, в очереди ${outcome.pending}" +
                    (if (outcome.dropped > 0) ", вытеснено ${outcome.dropped}" else "") +
                    (if (outcome.cooldownUntilMs > 0L) ", пауза 60 с" else ""),
            )
        outcome.catchUp && (outcome.flushed > 0 || outcome.pending > 0 || outcome.dropped > 0) ->
            Log.i(
                tag,
                "Вебхук: дослано ${outcome.flushed}, в очереди ${outcome.pending}" +
                    (if (outcome.dropped > 0) ", отброшено ${outcome.dropped}" else "") +
                    (outcome.failureMessage?.let { ", стоп: $it" } ?: ""),
            )
    }
}
