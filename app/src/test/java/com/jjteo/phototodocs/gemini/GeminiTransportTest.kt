package com.jjteo.phototodocs.gemini

import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** GeminiTransport against a tiny local HTTP server: real OkHttp, no network. */
class GeminiTransportTest {
    private data class Seen(val line: String, val headers: Map<String, String>, val body: String)
    private val seen = CopyOnWriteArrayList<Seen>()
    private val server = ServerSocket(0)
    private val replies = ArrayDeque<Triple<Int, String, String>>()
    private val key = "AIzaSyTEST-transport-000000000000abcd"

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                socket.use { s ->
                    val input = s.getInputStream().bufferedReader(Charsets.UTF_8)
                    val line = input.readLine() ?: return@use
                    val headers = mutableMapOf<String, String>()
                    while (true) { val h = input.readLine() ?: break; if (h.isEmpty()) break; h.split(":", limit = 2).let { headers[it[0].trim().lowercase()] = it[1].trim() } }
                    val length = headers["content-length"]?.toInt() ?: 0
                    val body = CharArray(length).also { var read = 0; while (read < length) { val n = input.read(it, read, length - read); if (n < 0) break; read += n } }
                    seen += Seen(line, headers, String(body))
                    val (code, type, text) = synchronized(replies) { replies.removeFirst() }
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    s.getOutputStream().apply {
                        write("HTTP/1.1 $code X\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(bytes); flush()
                    }
                }
            }
        }
    }
    @After fun stop() = server.close()

    private val transport = GeminiTransport(base = "http://127.0.0.1:${server.localPort}/v1beta")
    private fun reply(code: Int, type: String, text: String) = synchronized(replies) { replies.addLast(Triple(code, type, text)) }
    private fun model(id: String) = JSONObject().put("name", "models/$id").put("displayName", id).put("supportedGenerationMethods", JSONArray().put("generateContent"))

    @Test fun modelPagesAreFollowedAndTheKeyIsOnlyEverAHeader(): Unit = runBlocking {
        reply(200, "application/json", JSONObject().put("models", JSONArray().put(model("gemini-3.5-flash-lite"))).put("nextPageToken", "page 2").toString())
        reply(200, "application/json", JSONObject().put("models", JSONArray().put(model("gemini-3.8-flash"))).toString())
        val models = transport.models(key)
        assertEquals(listOf("gemini-3.8-flash", "gemini-3.5-flash-lite"), models.map { it.id })
        assertEquals(2, seen.size)
        assertTrue(seen[1].line.contains("pageToken=page+2"))
        for (request in seen) {
            assertEquals(key, request.headers["x-goog-api-key"])
            assertFalse("key must not be in the URL", request.line.contains(key) || request.line.contains("key="))
        }
    }

    @Test fun streamingPostsJsonAndReadsServerSentEvents(): Unit = runBlocking {
        val chunk = { text: String, finish: String? -> JSONObject().put("candidates", JSONArray().put(JSONObject()
            .put("content", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))).also { c -> finish?.let { c.put("finishReason", it) } })) }
        reply(200, "text/event-stream", "data: ${chunk("Hello ", null)}\r\n\r\ndata: ${chunk("world", "STOP")}\r\n\r\n")
        val body = GeminiProtocol.request("Be brief.", JSONArray().put(GeminiProtocol.textPart("Hi")))
        assertEquals("Hello world", transport.stream(key, "gemini-3.8-flash", body) {})
        val request = seen.single()
        assertTrue(request.line.startsWith("POST /v1beta/models/gemini-3.8-flash:streamGenerateContent?alt=sse "))
        assertEquals(key, request.headers["x-goog-api-key"])
        assertEquals("Be brief.", JSONObject(request.body).getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text"))
    }

    @Test fun httpErrorsAreMappedAndBadModelNamesNeverReachTheServer(): Unit = runBlocking {
        reply(429, "application/json", JSONObject().put("error", JSONObject().put("code", 429).put("status", "RESOURCE_EXHAUSTED").put("message", "quota")).toString())
        val failure = assertThrows(GeminiException::class.java) { runBlocking { transport.stream(key, "gemini-3.8-flash", JSONObject()) {} } }
        assertEquals("quota", failure.code)
        reply(400, "application/json", JSONObject().put("error", JSONObject().put("code", 400).put("status", "INVALID_ARGUMENT").put("message", "API key not valid.")
            .put("details", JSONArray().put(JSONObject().put("reason", "API_KEY_INVALID")))).toString())
        assertEquals("invalid_key", assertThrows(GeminiException::class.java) { runBlocking { transport.models(key) } }.code)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { transport.stream(key, "../../evil?x=", JSONObject()) {} } }
        assertEquals(2, seen.size)
    }
}
