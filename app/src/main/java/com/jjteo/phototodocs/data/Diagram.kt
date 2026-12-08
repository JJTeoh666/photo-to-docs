package com.jjteo.phototodocs.data

import java.util.UUID
import org.json.JSONObject

data class CropBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(listOf(left, top, right, bottom).all { it.isFinite() && it in 0f..1f } &&
            right > left && bottom > top) { "Invalid image boundary. Adjust the region and try again." }
    }
}

data class DiagramCandidate(
    val id: String = UUID.randomUUID().toString(), val sourcePath: String,
    val caption: String = "Diagram", val bounds: CropBounds = CropBounds(.1f, .1f, .9f, .9f),
)

data class NoteDiagram(
    val id: String, val caption: String, val imageName: String, val sourceName: String,
    val bounds: CropBounds, val width: Int, val height: Int, val widthPercent: Int = 100,
)

/** App-owned references only. Paths and URLs supplied by a model are never opened. */
object DiagramReferences {
    val pattern = Regex("!\\[([^\\]\\r\\n]*)]\\(attachment:([a-zA-Z0-9-]{1,80})\\)")
    fun markdown(id: String, caption: String) = "![${caption.replace(Regex("[\\[\\]\\r\\n]"), " ").take(200)}](attachment:$id)"
    fun ids(source: String): List<String> = pattern.findAll(source).map { it.groupValues[2] }.toList()
    fun checkRevision(before: String, after: String, registered: Set<String>, allowRemoval: Boolean) {
        val old = ids(before)
        val next = ids(after)
        require(next.all { it in registered }) { "AI returned an unknown diagram reference. Your note is unchanged." }
        require(allowRemoval || old.groupingBy { it }.eachCount().all { (id, count) -> next.count { it == id } >= count }) {
            "AI removed a diagram reference. Retry with an explicit request to remove diagrams, or edit manually."
        }
    }
}

data class PhotoTranscription(val source: String, val diagrams: List<DiagramCandidate>) {
    companion object {
        fun parse(raw: String, sourcePath: String, diagramsOnly: Boolean = false): PhotoTranscription = try {
            parseBlocks(raw, sourcePath, diagramsOnly)
        } catch (e: org.json.JSONException) {
            throw IllegalArgumentException("AI returned unreadable diagram data. Try again, or use Select diagram to crop manually.", e)
        }
        private fun parseBlocks(raw: String, sourcePath: String, diagramsOnly: Boolean): PhotoTranscription {
            val json = JSONObject(raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
            val blocks = json.getJSONArray("blocks")
            require(blocks.length() <= 200) { "Too many detected regions. Try one page at a time." }
            val diagrams = mutableListOf<DiagramCandidate>()
            val parts = mutableListOf<String>()
            for (i in 0 until blocks.length()) {
                val block = blocks.getJSONObject(i)
                when (block.getString("type")) {
                    "text" -> if (!diagramsOnly) {
                        val text = block.getString("markdown")
                        require(!text.contains("attachment:", true)) { "Unexpected diagram reference in transcription." }
                        parts += text
                    }
                    "diagram" -> {
                        require(diagrams.size < 20) { "Too many diagrams on one page. Use a tighter page crop." }
                        val box = block.getJSONArray("box")
                        require(box.length() == 4) { "Invalid diagram boundary." }
                        val b = (0..3).map { box.getDouble(it).toFloat() / 1000f }
                        // AI diagram suggestions retain their minimum size; explicitly reviewed OCR
                        // equation images can be smaller than one percent of a full page.
                        require(b[2] - b[0] >= .01f && b[3] - b[1] >= .01f) { "The detected diagram is too small. Select its boundary manually." }
                        val item = DiagramCandidate(sourcePath = sourcePath, caption = block.optString("caption", "Diagram").take(200),
                            bounds = CropBounds(b[0], b[1], b[2], b[3]))
                        diagrams += item
                        parts += DiagramReferences.markdown(item.id, item.caption)
                    }
                    else -> error("Unrecognized transcription block. Your note is unchanged.")
                }
            }
            val source = parts.filter { it.isNotBlank() }.joinToString("\n\n")
            require(source.length <= 100_000) { "The transcription is too large. Try a smaller page." }
            require(source.isNotBlank()) { if (diagramsOnly) "No diagrams detected. You can select a diagram manually." else "No readable content found. Try a clearer photo." }
            return PhotoTranscription(source, diagrams)
        }
    }
}
