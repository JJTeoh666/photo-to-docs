package com.jjteo.phototodocs.gemini

import com.jjteo.phototodocs.ai.AiDocumentText
import com.jjteo.phototodocs.ai.AiPrompts
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GeminiConnectionTest {
    private val key = "AIzaSyTEST-key-0000000000000000wxyz"

    private class Vault(var saved: GeminiSaved = GeminiSaved()) : GeminiVault {
        var writes = 0
        override fun read() = saved
        override fun write(saved: GeminiSaved) { writes++; this.saved = saved }
    }

    private class Api(
        var models: List<GeminiModel> = listOf(GeminiModel("gemini-3.8-flash", "Gemini 3.8 Flash", 8192), GeminiModel("gemini-3.5-flash-lite", "Gemini 3.5 Flash-Lite")),
        var reply: String = "Connection works.\n${AiDocumentText.END_MARKER}",
        var failure: Exception? = null,
    ) : GeminiApi {
        val keys = mutableListOf<String>(); var body: JSONObject? = null; var model: String? = null
        override suspend fun models(key: String): List<GeminiModel> { keys += key; failure?.let { throw it }; return models }
        override suspend fun stream(key: String, model: String, body: JSONObject, onPartial: (String) -> Unit): String {
            keys += key; this.model = model; this.body = body
            failure?.let { throw it }
            onPartial(reply.take(5)); return reply
        }
    }

    @Test fun aKeyIsSavedOnlyAfterGoogleAcceptsItAndNeverReachesUiState(): Unit = runBlocking {
        val vault = Vault(); val api = Api(failure = GeminiException("invalid_key", "Google rejected this API key.", 400))
        val connection = GeminiConnection(vault, api).apply { initialize() }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { connection.saveKey("not a key") } }
        assertTrue("a malformed paste is never sent", api.keys.isEmpty())
        assertThrows(GeminiException::class.java) { runBlocking { connection.saveKey(key) } }
        assertFalse(vault.saved.hasKey); assertFalse(connection.state.value.hasKey)

        api.failure = null
        connection.saveKey("  $key ")
        assertEquals(key, vault.saved.apiKey)
        assertEquals("gemini-3.8-flash", vault.saved.model)
        val state = connection.state.value
        assertTrue(state.ready); assertEquals("wxyz", state.keyHint); assertNotNull(state.verifiedAt)
        assertFalse("UI state must not hold the key", state.toString().contains(key))
        assertFalse(vault.saved.toString().contains(key))
    }

    @Test fun requestsUseTheSavedKeyAndModelAndAModelLimitCapsTheBudget(): Unit = runBlocking {
        val vault = Vault(GeminiSaved(key, "gemini-3.8-flash")); val api = Api()
        val connection = GeminiConnection(vault, api).apply { initialize(); loadModels() }
        val partial = mutableListOf<String>()
        val reply = connection.complete("Instructions", org.json.JSONArray().put(GeminiProtocol.textPart("hello"))) { partial += it }
        assertEquals(api.reply, reply)
        assertEquals(key, api.keys.last()); assertEquals("gemini-3.8-flash", api.model)
        assertEquals(8192, api.body!!.getJSONObject("generationConfig").getInt("maxOutputTokens"))
        assertEquals(listOf("Conne"), partial)
        assertNotNull(vault.saved.verifiedAt)
        assertTrue(connection.state.value.status.contains("Gemini 3.8 Flash"))
    }

    @Test fun aRejectedKeyStaysSavedButIsNoLongerVerifiedAndRemoveClearsEverything(): Unit = runBlocking {
        val vault = Vault(GeminiSaved(key, "gemini-3.8-flash", verifiedAt = 1L)); val api = Api()
        val connection = GeminiConnection(vault, api).apply { initialize() }
        api.failure = GeminiException("invalid_key", "Google rejected this API key. Check it in Google AI Studio, then save it again.", 400)
        assertThrows(GeminiException::class.java) { runBlocking { connection.testConnection() } }
        assertEquals(key, vault.saved.apiKey); assertNull(vault.saved.verifiedAt)
        assertTrue(connection.state.value.status.startsWith("Google rejected this API key"))
        // A quota error is temporary: it does not unverify the key.
        vault.saved = vault.saved.copy(verifiedAt = 2L)
        api.failure = GeminiException("quota", "Rate limit.", 429)
        assertThrows(GeminiException::class.java) { runBlocking { connection.testConnection() } }
        assertEquals(2L, vault.saved.verifiedAt)

        connection.removeKey()
        assertFalse(vault.saved.hasKey); assertNull(vault.saved.model)
        assertFalse(connection.state.value.hasKey); assertTrue(connection.state.value.models.isEmpty())
        assertThrows(IOException::class.java) { runBlocking { connection.testConnection() } }
    }

    @Test fun modelChoiceIsLimitedToListedModelsAndAMissingModelFallsBack(): Unit = runBlocking {
        val vault = Vault(GeminiSaved(key, "gemini-2.0-gone")); val api = Api()
        val connection = GeminiConnection(vault, api).apply { initialize(); loadModels() }
        assertEquals("gemini-3.8-flash", vault.saved.model)
        connection.selectModel("gemini-3.5-flash-lite")
        assertEquals("gemini-3.5-flash-lite", vault.saved.model); assertNull(vault.saved.verifiedAt)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { connection.selectModel("gemini-unlisted") } }
    }

    @Test fun geminiAiSendsThePhotoWithTheSharedPromptAndRejectsOversizedPhotos(): Unit = runBlocking {
        val vault = Vault(GeminiSaved(key, "gemini-3.8-flash")); val api = Api(reply = "# Title\n\$x^2\$\n${AiDocumentText.END_MARKER}")
        val ai = GeminiAi(GeminiConnection(vault, api).apply { initialize() })
        val photo = File.createTempFile("gemini-photo", ".jpg").apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)); deleteOnExit() }
        assertEquals("# Title\n\$x^2\$", ai.transcribe(photo, "ocr hint") {})
        val body = api.body!!
        assertEquals(AiPrompts.transcribeInstructions, body.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"))
        val parts = body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertEquals(AiPrompts.transcribeRequest("ocr hint"), parts.getJSONObject(0).getString("text"))
        assertEquals("image/jpeg", parts.getJSONObject(1).getJSONObject("inlineData").getString("mimeType"))

        api.body = null
        val empty = File.createTempFile("gemini-empty", ".jpg").apply { deleteOnExit() }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { ai.transcribe(empty, "") {} } }
        assertNull("nothing is uploaded for a rejected photo", api.body)

        assertEquals("# Title\n\$x^2\$", ai.revise("Old text", "Make it a title") {})
        assertEquals(AiPrompts.reviseInstructions, api.body!!.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"))
        assertFalse(ai.supportsDiagramDetection)
    }
}
