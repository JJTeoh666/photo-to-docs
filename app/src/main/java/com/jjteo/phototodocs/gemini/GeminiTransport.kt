package com.jjteo.phototodocs.gemini

import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/** The two calls the app makes. A fake replaces it in tests. */
internal interface GeminiApi {
    suspend fun models(key: String): List<GeminiModel>
    suspend fun stream(key: String, model: String, body: JSONObject, onPartial: (String) -> Unit): String
}

/**
 * Gemini REST over OkHttp. The key travels only in the x-goog-api-key header, never in a URL, log or message.
 * Like the ChatGPT transport: no redirects and no automatic retries, so a request is never sent (or billed) twice.
 */
internal class GeminiTransport(
    private val base: String = GeminiProtocol.BASE,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).callTimeout(180, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build(),
) : GeminiApi {
    private fun request(key: String, url: String) = Request.Builder().url(url).header("x-goog-api-key", key)

    override suspend fun models(key: String): List<GeminiModel> {
        val found = mutableListOf<GeminiModel>()
        var token: String? = null
        // Follow nextPageToken, but never more than a few pages.
        repeat(5) {
            val url = "$base/models?pageSize=1000" + (token?.let { "&pageToken=" + URLEncoder.encode(it, "UTF-8") } ?: "")
            val json = execute(request(key, url).header("Accept", "application/json").get().build()) { response ->
                val text = response.body?.let { body ->
                    if (body.contentLength() > 2_000_000) throw IOException("Gemini returned an oversized model list.")
                    body.string()
                }.orEmpty()
                if (!response.isSuccessful) throw GeminiProtocol.failure(response.code, text)
                try { JSONObject(text) } catch (_: Exception) { throw IOException("Gemini returned an unreadable model list. Try again.") }
            }
            found += GeminiProtocol.models(json)
            token = json.optString("nextPageToken").takeIf { it.isNotBlank() }
            if (token == null) return GeminiProtocol.sorted(found)
        }
        return GeminiProtocol.sorted(found)
    }

    override suspend fun stream(key: String, model: String, body: JSONObject, onPartial: (String) -> Unit): String {
        require(model.matches(Regex("[A-Za-z0-9._-]{1,120}"))) { "Choose a Gemini model in Settings first." }
        val payload = body.toString()
        if (payload.length > 19_000_000) throw GeminiException("too_large", "This request is too large for Gemini. Use a tighter crop or a shorter document.")
        val call = request(key, "$base/models/$model:streamGenerateContent?alt=sse")
            .header("Accept", "text/event-stream")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return execute(call) { response ->
            if (!response.isSuccessful) {
                val text = response.body?.let { b -> b.source().let { s -> s.request(2_000_000); s.buffer.readUtf8(minOf(s.buffer.size, 2_000_000)) } }.orEmpty()
                throw GeminiProtocol.failure(response.code, text)
            }
            val reader = response.body?.charStream()?.buffered() ?: throw IOException("Gemini returned an empty response. Your note is unchanged.")
            GeminiStream(onPartial).read(reader)
        }
    }

    private suspend fun <T> execute(request: Request, read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(IOException("Could not reach Gemini. Check your internet connection and try again."))
            }
            override fun onResponse(call: Call, response: Response) {
                response.use {
                    try {
                        if (!continuation.isActive) return
                        val value = read(response)
                        if (continuation.isActive) continuation.resume(value)
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            }
        })
    }
}
