package com.jjteo.phototodocs.gemini

import com.jjteo.phototodocs.ai.IncompleteAiOutputException
import java.io.BufferedReader
import java.io.StringReader
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GeminiProtocolTest {
    private fun model(id: String, vararg methods: String, limit: Int = 65_536) = JSONObject().put("name", "models/$id")
        .put("displayName", id.replace('-', ' ')).put("outputTokenLimit", limit).put("supportedGenerationMethods", JSONArray(methods.toList()))

    @Test fun requestPutsInstructionsInTheSystemFieldAndCapsTheOutputBudget() {
        val parts = JSONArray().put(GeminiProtocol.textPart("hint")).put(GeminiProtocol.imagePart("QUJD", "image/jpeg"))
        val body = GeminiProtocol.request("Transcribe faithfully.", parts, outputTokenLimit = 8192)
        assertEquals("Transcribe faithfully.", body.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"))
        val content = body.getJSONArray("contents").getJSONObject(0)
        assertEquals("user", content.getString("role"))
        assertEquals("image/jpeg", content.getJSONArray("parts").getJSONObject(1).getJSONObject("inlineData").getString("mimeType"))
        val config = body.getJSONObject("generationConfig")
        assertEquals(8192, config.getInt("maxOutputTokens"))
        // Sampling settings are deliberately absent: newer models ignore them and Google plans to reject them.
        assertFalse(config.has("temperature") || config.has("topP") || config.has("topK"))
        assertEquals(GeminiProtocol.MAX_OUTPUT_TOKENS, GeminiProtocol.request("x", JSONArray()).getJSONObject("generationConfig").getInt("maxOutputTokens"))
    }

    @Test fun keysAreTrimmedAndObviouslyWrongPastesAreRefused() {
        assertEquals("AIzaSyA-1234567890abcdefghijklmnop_q", GeminiProtocol.checkKey("  AIzaSyA-1234567890abcdefghijklmnop_q \n"))
        for (bad in listOf("", "short", "AIza with spaces inside the key value", "AIzaSyA-1234567890abcdéfghijklmnop")) {
            assertThrows(IllegalArgumentException::class.java) { GeminiProtocol.checkKey(bad) }
        }
    }

    @Test fun imageTypeComesFromTheFileBytes() {
        assertEquals("image/png", GeminiProtocol.imageType(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())))
        assertEquals("image/webp", GeminiProtocol.imageType("RIFF0000WEBP".toByteArray()))
        assertEquals("image/jpeg", GeminiProtocol.imageType(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
    }

    @Test fun modelListKeepsTextGeminiModelsNewestFirstAndPicksAStableFlashDefault() {
        val json = JSONObject().put("models", JSONArray()
            .put(model("gemini-3.5-flash-lite", "generateContent", "countTokens"))
            .put(model("gemini-3.8-flash-tts", "generateContent"))
            .put(model("gemini-3.1-pro-preview", "generateContent"))
            .put(model("embedding-001", "embedContent"))
            .put(model("gemini-3.8-flash", "generateContent", limit = 8192))
            .put(model("gemini-3.1-flash-image", "generateContent"))
            .put(model("gemini-4-hydrogen", "generateContent"))
            .put(model("gemini-legacy-tuning", "createTunedModel")))
        val models = GeminiProtocol.models(json)
        assertEquals(listOf("gemini-4-hydrogen", "gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-3.1-pro-preview"), models.map { it.id })
        assertEquals(8192, models.first { it.id == "gemini-3.8-flash" }.outputTokenLimit)
        assertEquals("gemini-3.8-flash", GeminiProtocol.defaultModel(models))
        // Google's moving alias wins when it is offered.
        assertEquals("gemini-flash-latest", GeminiProtocol.defaultModel(models + GeminiModel("gemini-flash-latest", "Flash latest")))
        assertNull(GeminiProtocol.defaultModel(emptyList()))
        assertTrue(GeminiProtocol.models(JSONObject()).isEmpty())
    }

    @Test fun errorsBecomePlainMessagesWithoutEchoingTheServerText() {
        fun body(code: Any, status: String, message: String, reason: String? = null) = JSONObject().put("error", JSONObject()
            .put("code", code).put("status", status).put("message", message)
            .apply { reason?.let { put("details", JSONArray().put(JSONObject().put("reason", it))) } }).toString()
        assertEquals("invalid_key", GeminiProtocol.failure(400, body(400, "INVALID_ARGUMENT", "API key not valid. secret-echo", "API_KEY_INVALID")).code)
        assertEquals("invalid_key", GeminiProtocol.failure(401, body("authentication", "", "Missing key")).code)
        assertEquals("leaked_key", GeminiProtocol.failure(403, body(403, "PERMISSION_DENIED", "Your API key was reported as leaked.")).code)
        assertEquals("permission", GeminiProtocol.failure(403, body(403, "PERMISSION_DENIED", "Unrestricted keys are rejected")).code)
        assertEquals("quota", GeminiProtocol.failure(429, body(429, "RESOURCE_EXHAUSTED", "Quota exceeded")).code)
        assertEquals("model_missing", GeminiProtocol.failure(404, body(404, "NOT_FOUND", "models/x is not found")).code)
        assertEquals("unavailable", GeminiProtocol.failure(503, body(503, "UNAVAILABLE", "The model is overloaded")).code)
        assertEquals("too_large", GeminiProtocol.failure(400, body(400, "INVALID_ARGUMENT", "Request payload size exceeds the limit")).code)
        val html = GeminiProtocol.failure(502, "<html>secret-echo</html>")
        assertEquals("unavailable", html.code)
        val other = GeminiProtocol.failure(418, body(418, "TEAPOT", "secret-echo"))
        assertTrue(other.message!!.contains("HTTP 418"))
        for (failure in listOf(html, other, GeminiProtocol.failure(400, body(400, "INVALID_ARGUMENT", "API key not valid. secret-echo")))) {
            assertFalse(failure.message!!.contains("secret-echo"))
        }
    }

    private fun stream(text: String, partial: MutableList<String> = mutableListOf()): String {
        var clock = 0L
        return GeminiStream({ partial += it }, now = { clock += 100_000_000; clock }).read(BufferedReader(StringReader(text)))
    }
    private fun sse(vararg chunks: JSONObject) = chunks.joinToString("\n\n") { "data: $it" } + "\n\n"
    private fun chunk(text: String?, finish: String? = null, thought: Boolean = false): JSONObject {
        val parts = JSONArray()
        if (text != null) parts.put(JSONObject().put("text", text).put("thought", thought))
        val candidate = JSONObject().put("content", JSONObject().put("role", "model").put("parts", parts))
        if (finish != null) candidate.put("finishReason", finish)
        return JSONObject().put("candidates", JSONArray().put(candidate))
    }

    @Test fun streamedChunksAreJoinedThoughtsSkippedAndPreviewsReported() {
        val partial = mutableListOf<String>()
        val text = stream(sse(chunk("planning…", thought = true), chunk("# Notes\n"), chunk("E = mc^2", "STOP")), partial)
        assertEquals("# Notes\nE = mc^2", text)
        assertEquals("# Notes\nE = mc^2", partial.last())
        assertTrue(partial.none { "planning" in it })
        // The same chunks as a plain JSON array (streamGenerateContent without alt=sse) read the same way.
        assertEquals("ab", stream(JSONArray().put(chunk("a")).put(chunk("b", "STOP")).toString(2)))
    }

    @Test fun anythingButACleanStopIsIncompleteSoTheNoteIsKept() {
        for (reason in listOf("MAX_TOKENS", "SAFETY", "RECITATION", "CONTINUATION", "OTHER")) {
            assertThrows(reason, IncompleteAiOutputException::class.java) { stream(sse(chunk("partial", reason))) }
        }
        assertThrows(IncompleteAiOutputException::class.java) { stream(sse(chunk("cut off mid-stream"))) }
        assertThrows(IncompleteAiOutputException::class.java) { stream(sse(chunk("   ", "STOP"))) }
        val blocked = assertThrows(GeminiException::class.java) {
            stream(sse(JSONObject().put("promptFeedback", JSONObject().put("blockReason", "SAFETY"))))
        }
        assertEquals("blocked", blocked.code)
        val failed = assertThrows(GeminiException::class.java) {
            stream(sse(chunk("half"), JSONObject().put("error", JSONObject().put("code", 503).put("status", "UNAVAILABLE").put("message", "overloaded"))))
        }
        assertEquals("unavailable", failed.code)
    }
}
