package com.bydmate.app.agent

import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Open-Meteo client for the get_weather tool. No API key required for either endpoint.
 */
@Singleton
class WeatherClient @Inject constructor(http: OkHttpClient) {

    private val weatherHttp: OkHttpClient = http.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /** Test seams so cancellation tests can point at MockWebServer. */
    internal var forecastUrl: String = FORECAST_URL
    internal var geocodeUrl: String = GEOCODE_URL

    /** Failure whose message is user-facing Russian text, safe to surface in tool error JSON.
     *  Any other Throwable (HTTP codes, parse errors, timeouts) carries an English message and
     *  must be collapsed to a generic Russian error by the caller. */
    class UserError(message: String) : IOException(message)

    /** A non-2xx answer; [code] is safe to log, unlike the URL with the coordinates. */
    class HttpError(val code: Int) : IOException("HTTP $code")

    /** A geocoded location: coordinates plus the resolved place name, voiced back by the tool. */
    data class GeoPoint(val lat: Double, val lon: Double, val name: String)

    /** Current conditions + 3-day forecast, compacted into the JSON the LLM tool returns. */
    @Suppress("TooGenericExceptionCaught")
    suspend fun forecast(
        lat: Double,
        lon: Double,
        language: VoiceLanguage = VoiceLanguage.RU,
    ): Result<String> = withContext(Dispatchers.IO) {
        val startMs = System.nanoTime() / NANOS_PER_MS
        val result = try {
            val url = forecastUrl.toHttpUrl().newBuilder()
                .addQueryParameter("latitude", lat.toString())
                .addQueryParameter("longitude", lon.toString())
                .addQueryParameter("current",
                    "temperature_2m,apparent_temperature,weather_code,wind_speed_10m,relative_humidity_2m")
                .addQueryParameter("daily",
                    "temperature_2m_max,temperature_2m_min,weather_code,precipitation_probability_max")
                .addQueryParameter("timezone", "auto")
                .addQueryParameter("forecast_days", "3")
                // Open-Meteo defaults to km/h; the tool JSON field is wind_ms.
                .addQueryParameter("wind_speed_unit", "ms")
                .build()
            val payload = executeCancellable(Request.Builder().url(url).build()) { resp ->
                if (!resp.isSuccessful) throw HttpError(resp.code)
                val body = resp.body?.string().takeUnless { it.isNullOrBlank() }
                    ?: throw IOException("empty body")
                val json = JSONObject(body)
                val current = json.getJSONObject("current")
                val now = JSONObject().apply {
                    put("temp_c", current.getDouble("temperature_2m"))
                    put("feels_c", current.getDouble("apparent_temperature"))
                    put("text", wmoText(current.getInt("weather_code"), language))
                    put("wind_ms", current.getDouble("wind_speed_10m"))
                    put("humidity", current.getInt("relative_humidity_2m"))
                }
                val daily = json.getJSONObject("daily")
                val dates = daily.getJSONArray("time")
                val maxT = daily.getJSONArray("temperature_2m_max")
                val minT = daily.getJSONArray("temperature_2m_min")
                val codes = daily.getJSONArray("weather_code")
                val precip = daily.getJSONArray("precipitation_probability_max")
                val days = JSONArray().apply {
                    for (i in 0 until dates.length()) {
                        put(JSONObject().apply {
                            put("date", dates.getString(i))
                            put("min_c", minT.getDouble(i))
                            put("max_c", maxT.getDouble(i))
                            put("text", wmoText(codes.getInt(i), language))
                            put("precip_prob", precip.getInt(i))
                        })
                    }
                }
                JSONObject().put("now", now).put("days", days).toString()
            }
            Result.success(payload)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        traced(forecastUrl, startMs, result)
        result
    }

    /** Open-Meteo geocoding: first match for a free-text city name. */
    @Suppress("TooGenericExceptionCaught")
    suspend fun geocode(
        city: String,
        language: VoiceLanguage = VoiceLanguage.RU,
    ): Result<GeoPoint> = withContext(Dispatchers.IO) {
        val startMs = System.nanoTime() / NANOS_PER_MS
        val result = try {
            val url = geocodeUrl.toHttpUrl().newBuilder()
                .addQueryParameter("name", city)
                .addQueryParameter("count", "1")
                .addQueryParameter("language", language.code)
                .build()
            val point = executeCancellable(Request.Builder().url(url).build()) { resp ->
                if (!resp.isSuccessful) throw HttpError(resp.code)
                val body = resp.body?.string().takeUnless { it.isNullOrBlank() }
                    ?: throw IOException("empty body")
                val results = JSONObject(body).optJSONArray("results")
                if (results == null || results.length() == 0) throw UserError("город не найден")
                val r = results.getJSONObject(0)
                // admin1 is intentionally dropped: the short name reads best over TTS.
                GeoPoint(r.getDouble("latitude"), r.getDouble("longitude"), r.optString("name"))
            }
            Result.success(point)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        traced(geocodeUrl, startMs, result)
        result
    }

    private suspend fun <T> executeCancellable(request: Request, handle: (Response) -> T): T =
        suspendCancellableCoroutine { cont ->
            val call = weatherHttp.newCall(request)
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

    /** The trace event of one call; "город не найден" is an answer, not a server failure. */
    private suspend fun traced(url: String, startMs: Long, result: Result<*>) {
        val error = result.exceptionOrNull()?.takeUnless { it is UserError }
        Trace.call("weather", url.toHttpUrl().host, System.nanoTime() / NANOS_PER_MS - startMs, error)
    }

    companion object {
        private const val NANOS_PER_MS = 1_000_000L
        private const val CALL_TIMEOUT_SECONDS = 10L
        private const val FORECAST_URL = "https://api.open-meteo.com/v1/forecast"
        private const val GEOCODE_URL = "https://geocoding-api.open-meteo.com/v1/search"

        private val WMO_RU = mapOf(
            0 to "ясно",
            1 to "малооблачно",
            2 to "переменная облачность",
            3 to "пасмурно",
            45 to "туман",
            48 to "изморозь в тумане",
            51 to "лёгкая морось",
            53 to "умеренная морось",
            55 to "сильная морось",
            56 to "лёгкая ледяная морось",
            57 to "сильная ледяная морось",
            61 to "небольшой дождь",
            63 to "умеренный дождь",
            65 to "сильный дождь",
            66 to "лёгкий ледяной дождь",
            67 to "сильный ледяной дождь",
            71 to "небольшой снег",
            73 to "умеренный снег",
            75 to "сильный снег",
            77 to "снежная крупа",
            80 to "небольшие ливни",
            81 to "умеренные ливни",
            82 to "сильные ливни",
            85 to "небольшой снегопад",
            86 to "сильный снегопад",
            95 to "гроза",
            96 to "гроза с небольшим градом",
            99 to "гроза с сильным градом",
        )

        private val WMO_EN = mapOf(
            0 to "clear sky",
            1 to "mainly clear",
            2 to "partly cloudy",
            3 to "overcast",
            45 to "fog",
            48 to "depositing rime fog",
            51 to "light drizzle",
            53 to "moderate drizzle",
            55 to "dense drizzle",
            56 to "light freezing drizzle",
            57 to "dense freezing drizzle",
            61 to "slight rain",
            63 to "moderate rain",
            65 to "heavy rain",
            66 to "light freezing rain",
            67 to "heavy freezing rain",
            71 to "slight snow",
            73 to "moderate snow",
            75 to "heavy snow",
            77 to "snow grains",
            80 to "slight rain showers",
            81 to "moderate rain showers",
            82 to "violent rain showers",
            85 to "slight snow showers",
            86 to "heavy snow showers",
            95 to "thunderstorm",
            96 to "thunderstorm with slight hail",
            99 to "thunderstorm with heavy hail",
        )

        /** [code] is the Open-Meteo WMO weather_code. Unknown codes fall back to a generic label. */
        fun wmoToRussian(code: Int): String = WMO_RU[code] ?: "неизвестная погода"

        /** WMO weather_code label: Russian for RU, English otherwise so the LLM translates cleanly. */
        fun wmoText(code: Int, language: VoiceLanguage): String =
            if (language == VoiceLanguage.RU) wmoToRussian(code)
            else WMO_EN[code] ?: "unknown weather"
    }
}
