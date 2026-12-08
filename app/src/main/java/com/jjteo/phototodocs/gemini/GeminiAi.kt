package com.jjteo.phototodocs.gemini

import com.jjteo.phototodocs.ai.AiDocumentText
import com.jjteo.phototodocs.ai.AiPrompts
import com.jjteo.phototodocs.ai.DocumentAi
import java.io.File
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * Photo to document and Edit with AI through the user's own Gemini API key. Diagram detection is not offered:
 * supportsDiagramDetection stays false, so the app falls back to plain transcription.
 */
class GeminiAi(private val connection: GeminiConnection) : DocumentAi {
    override suspend fun transcribe(image: File, ocrText: String, onPartial: (String) -> Unit): String {
        AiPrompts.checkPhoto(image)
        val (data, type) = withContext(Dispatchers.IO) {
            val bytes = image.readBytes()
            Base64.getEncoder().encodeToString(bytes) to GeminiProtocol.imageType(bytes.copyOf(minOf(bytes.size, 12)))
        }
        val parts = JSONArray().put(GeminiProtocol.textPart(AiPrompts.transcribeRequest(ocrText))).put(GeminiProtocol.imagePart(data, type))
        val raw = connection.complete(AiPrompts.transcribeInstructions, parts) { onPartial(AiDocumentText.preview(it)) }
        return AiDocumentText.completed(raw)
    }

    override suspend fun revise(source: String, instruction: String, onPartial: (String) -> Unit): String {
        AiDocumentText.checkRevisionInput(source, instruction)
        val parts = JSONArray().put(GeminiProtocol.textPart(AiPrompts.reviseRequest(source, instruction)))
        val raw = connection.complete(AiPrompts.reviseInstructions, parts) { onPartial(AiDocumentText.preview(it)) }
        return AiDocumentText.completed(raw)
    }
}
