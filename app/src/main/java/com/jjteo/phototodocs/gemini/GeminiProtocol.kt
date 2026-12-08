package com.jjteo.phototodocs.gemini

import com.jjteo.phototodocs.ai.IncompleteAiOutputException
import java.io.BufferedReader
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** A model the key can call, as listed by the Gemini API. [id] is used in URLs, e.g. "gemini-3.8-flash". */
data class GeminiModel(val id: String, val name: String, val outputTokenLimit: Int = 0)

/** Display state only: the API key itself never enters Compose state, saved notes or diagnostics. */
data class GeminiUiState(
    val hasKey: Boolean = false,
    /** The last 4 characters of the saved key, so the user can tell which key is saved. */
    val keyHint: String? = null,
    val models: List<GeminiModel> = emptyList(),
    val model: String? = null,
    val working: Boolean = false,
    val status: String = "No API key. Create a free key in Google AI Studio and paste it here.",
    val verifiedAt: Long? = null,
) {
    val ready: Boolean get() = hasKey && model != null
}

internal class GeminiException(val code: String, message: String, val status: Int = 0) : IOException(message)

internal object GeminiProtocol {
    const val BASE = "https://generativelanguage.googleapis.com/v1beta"
    const val KEY_PAGE = "https://aistudio.google.com/apikey"
    /** Output budget, capped further by the model's own limit. Thinking models count thoughts against it. */
    const val MAX_OUTPUT_TOKENS = 32_768

    /** Lenient: Google issues several key formats. Rejects only what can never be a key. */
    fun checkKey(raw: String): String {
        val key = raw.trim()
        require(key.length in 20..512 && key.all { it in '!'..'~' }) {
            "That does not look like a Gemini API key. Copy the whole key from Google AI Studio and paste it again."
        }
        return key
    }

    fun textPart(text: String): JSONObject = JSONObject().put("text", text)

    fun imagePart(base64: String, mimeType: String): JSONObject =
        JSONObject().put("inlineData", JSONObject().put("mimeType", mimeType).put("data", base64))

    /** JPEG unless the bytes say PNG or WebP; the app's prepared photos are JPEG. */
    fun imageType(head: ByteArray): String = when {
        head.size >= 4 && head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() && head[2] == 'N'.code.toByte() -> "image/png"
        head.size >= 12 && String(head, 0, 4, Charsets.US_ASCII) == "RIFF" && String(head, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
        else -> "image/jpeg"
    }

    fun request(instructions: String, parts: JSONArray, outputTokenLimit: Int = 0): JSONObject {
        val budget = if (outputTokenLimit > 0) minOf(MAX_OUTPUT_TOKENS, outputTokenLimit) else MAX_OUTPUT_TOKENS
        // No temperature/topP/topK: newer Gemini models ignore them and Google plans to reject them.
        return JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(textPart(instructions))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", JSONObject().put("maxOutputTokens", budget))
    }

    /** Text-generation Gemini models, newest version first; audio, image, live and embedding models are left out. */
    fun models(json: JSONObject): List<GeminiModel> {
        val items = json.optJSONArray("models") ?: return emptyList()
        return (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("name").removePrefix("models/")
            val methods = item.optJSONArray("supportedGenerationMethods")
            val generates = methods != null && (0 until methods.length()).any { methods.optString(it) == "generateContent" }
            if (!generates || !id.startsWith("gemini") || EXCLUDED.any { it in id }) return@mapNotNull null
            GeminiModel(id, item.optString("displayName").ifBlank { id }, item.optInt("outputTokenLimit"))
        }.let(::sorted)
    }
    fun sorted(models: List<GeminiModel>): List<GeminiModel> =
        models.distinctBy { it.id }.sortedWith(compareByDescending<GeminiModel> { version(it.id) }.thenBy { it.id })
    private val EXCLUDED = listOf("tts", "image", "live", "embedding", "audio", "aqa", "native", "computer-use", "robotics")
    private fun version(id: String): Double = Regex("""gemini-(\d+(?:\.\d+)?)""").find(id)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0

    /** A fast default: Google's moving flash alias, else the newest stable flash, else the newest model. */
    fun defaultModel(models: List<GeminiModel>): String? {
        val ids = models.map { it.id }
        return ids.firstOrNull { it == "gemini-flash-latest" }
            ?: ids.firstOrNull { "flash" in it && "lite" !in it && "preview" !in it && "exp" !in it }
            ?: ids.firstOrNull { "preview" !in it && "exp" !in it }
            ?: ids.firstOrNull()
    }

    /** Plain messages for API errors. Google's own message text is never shown: it is not needed and may change. */
    fun failure(status: Int, body: String): GeminiException {
        val error = try { JSONObject(body).optJSONObject("error") } catch (_: Exception) { null }
        val code = error?.opt("code")?.toString().orEmpty()
        val state = error?.optString("status").orEmpty()
        val message = error?.optString("message").orEmpty()
        val details = error?.optJSONArray("details")
        val reason = details?.let { d -> (0 until d.length()).mapNotNull { d.optJSONObject(it)?.optString("reason") }.firstOrNull { it.isNotBlank() } }.orEmpty()
        val keyProblem = status == 401 || code == "authentication" || reason == "API_KEY_INVALID" ||
            (status == 400 && message.contains("API key", ignoreCase = true))
        return when {
            keyProblem -> GeminiException("invalid_key", "Google rejected this API key. Check it in Google AI Studio, then save it again.", status)
            status == 403 && message.contains("leaked", ignoreCase = true) ->
                GeminiException("leaked_key", "Google reports this API key as leaked and has blocked it. Create a new key in Google AI Studio.", status)
            status == 403 -> GeminiException("permission", "This key may not use the Gemini API. In Google AI Studio, restrict the key to the Generative Language API and check its project.", status)
            status == 429 || state == "RESOURCE_EXHAUSTED" || code == "quota_exceeded" || code == "rate_limit_exceeded" ->
                GeminiException("quota", "This key has reached its Gemini rate limit or daily quota. Wait a minute, or check your limits in Google AI Studio. Your note is unchanged.", status)
            status == 404 -> GeminiException("model_missing", "This Gemini model is no longer available. Load models in Settings and choose another.", status)
            status == 413 || message.contains("too large", ignoreCase = true) || message.contains("exceeds", ignoreCase = true) ->
                GeminiException("too_large", "This request is too large for Gemini. Use a tighter crop or a shorter document.", status)
            status in 500..599 -> GeminiException("unavailable", "Gemini is busy or unavailable right now. Try again shortly. Your note is unchanged.", status)
            else -> GeminiException("http_$status", "The Gemini request failed (HTTP $status${if (state.isNotBlank()) " $state" else ""}). Your note is unchanged.", status)
        }
    }
}

/**
 * Collects the answer text from streamGenerateContent. Accepts server-sent events (`data: {chunk}` lines, as
 * returned with alt=sse) or a plain JSON array of chunks. Thought parts are skipped. Anything other than a clean
 * STOP is reported as incomplete, so a cut-short draft never replaces the user's note.
 */
internal class GeminiStream(private val onPartial: (String) -> Unit, private val now: () -> Long = System::nanoTime) {
    private val text = StringBuilder()
    private var finish: String? = null
    private var lastPreview = 0L
    private var consumed = 0L

    fun read(reader: BufferedReader): String {
        var first = true
        val array = StringBuilder()
        while (true) {
            val line = reader.readLine() ?: break
            consumed += line.length
            if (consumed > 8_000_000) throw IOException("Gemini returned an oversized reply. Your note is unchanged.")
            if (first && line.isNotBlank()) {
                first = false
                if (line.trimStart().startsWith("[") || line.trimStart().startsWith("{")) { array.append(line).append('\n'); continue }
            }
            if (array.isNotEmpty()) { array.append(line).append('\n'); continue }
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") continue
            chunk(JSONObject(data))
        }
        if (array.isNotEmpty()) {
            val value = array.toString().trim()
            if (value.startsWith("[")) JSONArray(value).let { a -> for (i in 0 until a.length()) chunk(a.getJSONObject(i)) }
            else chunk(JSONObject(value))
        }
        return finished()
    }

    internal fun chunk(json: JSONObject) {
        json.optJSONObject("error")?.let { throw GeminiProtocol.failure(it.optInt("code"), JSONObject().put("error", it).toString()) }
        json.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotBlank() && it != "BLOCK_REASON_UNSPECIFIED" }?.let {
            throw GeminiException("blocked", "Gemini blocked this request ($it). Your note is unchanged.")
        }
        val candidate = json.optJSONArray("candidates")?.optJSONObject(0) ?: return
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
        if (parts != null) for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.optBoolean("thought")) continue
            val piece = part.optString("text")
            if (piece.isEmpty()) continue
            if (text.length + piece.length > 200_000) throw IOException("Gemini returned an oversized reply. Your note is unchanged.")
            text.append(piece)
        }
        candidate.optString("finishReason").takeIf { it.isNotBlank() && it != "FINISH_REASON_UNSPECIFIED" }?.let { finish = it }
        val time = now()
        if (text.isNotEmpty() && time - lastPreview >= 80_000_000) { lastPreview = time; onPartial(text.toString()) }
    }

    internal fun finished(): String {
        when (finish) {
            "STOP" -> Unit
            null -> throw IncompleteAiOutputException("The Gemini reply stopped before it finished. Try again. Your note is unchanged.")
            "MAX_TOKENS" -> throw IncompleteAiOutputException("The Gemini draft hit its length limit. Try a smaller photo crop or text selection. Your note is unchanged.")
            "SAFETY", "IMAGE_SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "SPII", "RECITATION" ->
                throw IncompleteAiOutputException("Gemini stopped this reply ($finish). Your note is unchanged.")
            else -> throw IncompleteAiOutputException("Gemini did not finish this reply ($finish). Try again. Your note is unchanged.")
        }
        if (text.isBlank()) throw IncompleteAiOutputException("Gemini returned an empty reply. Your note is unchanged.")
        onPartial(text.toString())
        return text.toString()
    }
}
