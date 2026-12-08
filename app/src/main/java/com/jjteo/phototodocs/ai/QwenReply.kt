package com.jjteo.phototodocs.ai

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Qwen finishes with EOS or a closed JSON envelope; it need not emit our old custom sentinel. */
internal object QwenReply {
    private fun objectBody(raw: String): JSONObject {
        var body = raw.trim().removeSuffix(AiDocumentText.END_MARKER).trim()
        if (body.startsWith("```")) {
            val line = body.indexOf('\n')
            require(line >= 0 && body.endsWith("```"))
            require(body.substring(0, line).trim() in setOf("```", "```json"))
            body = body.substring(line + 1, body.length - 3).trim()
        }
        val reader = JSONTokener(body)
        val value = reader.nextValue()
        require(value is JSONObject && reader.nextClean() == '\u0000')
        return value
    }
    fun photoJson(raw: String): String = try {
        val value = objectBody(raw)
        val blocks = value.opt("blocks")
        require(blocks is JSONArray)
        value.toString()
    } catch (failure: Exception) {
        throw IOException("Qwen finished, but its photo reply was incomplete or incorrectly formatted (${raw.length} characters). Try again. Your note is unchanged.", failure)
    }
    fun editedText(raw: String): String {
        // Preserve compatibility with a properly marked legacy text response.
        if (!raw.trimStart().startsWith("{") && !raw.trimStart().startsWith("```") && raw.trimEnd().endsWith(AiDocumentText.END_MARKER)) return AiDocumentText.completed(raw)
        return try {
            val value = objectBody(raw)
            val document = value.opt("document")
            require(document is String && document.isNotBlank())
            document
        } catch (failure: Exception) {
            throw IOException("Qwen finished, but its edit reply was incomplete or incorrectly formatted. Try again. Your note is unchanged.", failure)
        }
    }
    fun isComplete(raw: String, photo: Boolean): Boolean {
        val end = raw.trimEnd()
        if (!end.endsWith("}") && !end.endsWith("```") && !end.endsWith(AiDocumentText.END_MARKER)) return false
        return try {
            if (photo) photoJson(raw) else editedText(raw)
            true
        } catch (_: Exception) { false }
    }
}
