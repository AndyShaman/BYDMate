package com.bydmate.app.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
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

/**
 * Exa (api.exa.ai) client for the web_search tool, BYOK (bring your own API key).
 */
@Singleton
class ExaSearchClient @Inject constructor(http: OkHttpClient) {

    private val searchHttp: OkHttpClient = http.newBuilder()
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /** Test seam so cancellation tests can point at MockWebServer. */
    internal var searchUrl: String = SEARCH_URL

    /** Up to [MAX_RESULTS] results, text truncated to keep the tool JSON compact for the LLM. */
    @Suppress("TooGenericExceptionCaught")
    suspend fun search(apiKey: String, query: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("query", query)
                put("numResults", MAX_RESULTS)
                put("contents", JSONObject().put("text", true))
            }
            val request = Request.Builder()
                .url(searchUrl)
                .addHeader("x-api-key", apiKey)
                .addHeader("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val json = suspendCancellableCoroutine<String> { cont ->
                val call = searchHttp.newCall(request)
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val parsed = try {
                            response.use { resp ->
                                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                                val body = resp.body?.string().takeUnless { it.isNullOrBlank() }
                                    ?: throw IOException("empty body")
                                val results = JSONObject(body).optJSONArray("results") ?: JSONArray()
                                resultsJson(results, urlKey = "url", textKey = "text")
                            }
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resumeWithException(e)
                            return
                        }
                        if (cont.isActive) cont.resume(parsed)
                    }
                })
            }
            Result.success(json)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        private const val SEARCH_URL = "https://api.exa.ai/search"
        private const val CALL_TIMEOUT_SECONDS = 10L
        internal const val MAX_RESULTS = 5
        private const val TEXT_LIMIT = 1500

        /** The web_search tool's JSON: up to [MAX_RESULTS] {title, url, text} entries, text cut to
         *  [TEXT_LIMIT]; [urlKey] and [textKey] name the engine's own fields. */
        internal fun resultsJson(results: JSONArray, urlKey: String, textKey: String): String {
            val out = JSONArray()
            for (i in 0 until minOf(results.length(), MAX_RESULTS)) {
                val r = results.getJSONObject(i)
                out.put(JSONObject().apply {
                    put("title", r.optString("title"))
                    put("url", r.optString(urlKey))
                    put("text", r.optString(textKey).take(TEXT_LIMIT))
                })
            }
            return JSONObject().put("results", out).toString()
        }
    }
}
