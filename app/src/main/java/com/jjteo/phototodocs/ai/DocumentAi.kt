package com.jjteo.phototodocs.ai

import java.io.File

enum class AiProvider(val label: String) { LOCAL("Local AI"), CHATGPT("ChatGPT"), GEMINI("Gemini") }

interface DocumentAi {
    val supportsDiagramDetection: Boolean get() = false
    suspend fun transcribeWithDiagrams(image: File, sourcePath: String, ocrText: String, diagramsOnly: Boolean = false): com.jjteo.phototodocs.data.PhotoTranscription =
        error("This model does not support automatic diagram detection. Select a diagram manually or choose Qwen/ChatGPT.")
    suspend fun transcribe(image: File, ocrText: String, onPartial: (String) -> Unit): String
    suspend fun revise(source: String, instruction: String, onPartial: (String) -> Unit): String
}
