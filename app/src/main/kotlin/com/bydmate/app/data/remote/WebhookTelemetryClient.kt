package com.bydmate.app.data.remote

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Non-2xx webhook response with its HTTP status so [WebhookOutbox] can distinguish permanent 4xx rejections. */
internal class WebhookHttpException(val code: Int) : IllegalStateException("HTTP $code") {
    /** True for 4xx responses that will never succeed on retry (keeps 401/403/408/429 retryable). */
    fun isPermanentClientError(): Boolean = code in 400..499 && code !in RETRYABLE_4XX

    /** True when the server asked us to slow down (HTTP 429). */
    val isRateLimit: Boolean get() = code == HTTP_TOO_MANY_REQUESTS

    private companion object {
        const val HTTP_TOO_MANY_REQUESTS = 429
        val RETRYABLE_4XX = setOf(401, 403, 408, HTTP_TOO_MANY_REQUESTS)
    }
}

/**
 * Отправляет ту же телеметрию, что уходит в ABRP (см.
 * [IternioTelemetryClient.buildTelemetry]), POST-запросом на произвольный URL
 * пользователя.
 *
 * Один POST, без своей очереди. Недошедшие точки копит вызывающий
 * ([WebhookOutbox]): свежая уходит первой, принятая сервером тянет за собой буфер.
 */
@Singleton
class WebhookTelemetryClient @Inject constructor(
    httpClient: OkHttpClient,
) {
    /** Bounded telemetry client sharing [httpClient]'s connection pool to prevent 45s blackhole stalls. */
    internal val telemetryClient: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(IO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    companion object {
        private const val TAG = "WebhookTelemetry"
        private const val IO_TIMEOUT_SECONDS = 5L
        private const val CALL_TIMEOUT_SECONDS = 8L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** https anywhere; plain http only on loopback (the only cleartext hosts the app allows). */
        fun isAllowedWebhookUrl(url: HttpUrl): Boolean =
            url.scheme == "https" ||
                (url.scheme == "http" && (url.host == "localhost" || url.host == "127.0.0.1"))
    }

    /**
     * @param url Адрес вебхука. Принимаем https, а http — только на localhost/127.0.0.1:
     *            network_security_config.xml разрешает cleartext лишь для loopback,
     *            любой другой http-хост платформа молча заблокирует.
     * @param secret Необязательный секрет; уходит как `Authorization: Bearer`.
     *               Никогда не попадает в лог.
     * @param telemetry Готовый JSON — тот же объект, что уходит в Iternio.
     */
    suspend fun send(url: String, secret: String?, telemetry: JSONObject): Result<Unit> =
        sendBody(url, secret, telemetry.toString())

    /** Posts [body] as already serialized JSON, so a retried sample leaves as the same bytes. */
    internal suspend fun sendBody(url: String, secret: String?, body: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val httpUrl = url.trim().toHttpUrlOrNull()
            if (httpUrl == null || !isAllowedWebhookUrl(httpUrl)) {
                return@withContext Result.failure(IllegalArgumentException("неверный URL вебхука"))
            }
            try {
                val request = Request.Builder()
                    .url(httpUrl)
                    .post(body.toRequestBody(JSON_MEDIA_TYPE))
                    .apply {
                        secret?.trim()?.takeIf { it.isNotEmpty() }?.let {
                            header("Authorization", "Bearer $it")
                        }
                    }
                    .build()

                executePost(request)
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "отправка не удалась: ${e.message}")
                Result.failure(e)
            }
        }

    private suspend fun executePost(request: Request) = suspendCancellableCoroutine<Unit> { cont ->
        val call = telemetryClient.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            @Suppress("TooGenericExceptionCaught")
            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { resp ->
                        if (!resp.isSuccessful) {
                            // Never log the body: a user endpoint may echo the secret back.
                            Log.w(TAG, "HTTP ${resp.code}")
                            throw WebhookHttpException(resp.code)
                        }
                    }
                    if (cont.isActive) cont.resume(Unit)
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        })
    }
}
