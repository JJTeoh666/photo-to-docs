package com.jjteo.phototodocs.ai

import com.jjteo.phototodocs.data.DiagramReferences
import com.jjteo.phototodocs.documents.NoteBlock
import com.jjteo.phototodocs.documents.NoteParser
import java.io.IOException
import kotlinx.coroutines.CancellationException

/**
 * Optional local-AI clean-up of an offline OCR transcription. The OCR stays the source of truth: the model only
 * sees text (never the photo), in small parts, and each tidied part is used only if it keeps every equation and
 * diagram reference exactly and nearly all of the original words. Otherwise the original part is kept.
 */
object OcrTidy {
    /** Small enough for Qwen's 4,096-token context with the edit prompt, its JSON reply and a safety margin. */
    const val CHUNK_BYTES = 1_200
    const val INSTRUCTION = "This text came from OCR of a photographed page, so lines of one sentence may be split into separate paragraphs. " +
        "Tidy it: join lines that continue the same sentence, mark clear headings with #, and format clear bullet or numbered items as Markdown lists. " +
        "Fix a word only when its OCR spelling is obviously wrong. Do not add, remove, summarise, translate, solve or reorder anything. " +
        "Copy every equation, backslash escape and ![...](attachment:...) reference exactly."

    /** Share of the original words that must survive, and how much the word count may grow. */
    private const val MIN_KEPT = .85
    private const val MAX_GROWTH = 1.15

    data class Result(val text: String, val tidied: Int, val kept: Int, val skipped: Int)

    /** Splits on blank lines and packs whole paragraphs into parts of at most [limit] UTF-8 bytes. */
    fun chunks(text: String, limit: Int = CHUNK_BYTES): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        for (paragraph in text.replace("\r\n", "\n").split(Regex("\n{2,}")).map { it.trim() }.filter { it.isNotEmpty() }) {
            val joined = if (current.isEmpty()) paragraph else "$current\n\n$paragraph"
            if (current.isNotEmpty() && joined.toByteArray(Charsets.UTF_8).size > limit) {
                out += current.toString(); current.clear(); current.append(paragraph)
            } else { current.clear(); current.append(joined) }
        }
        if (current.isNotEmpty()) out += current.toString()
        return out
    }

    /** Null when [tidied] is safe to use in place of [original]; otherwise the reason it was refused. */
    fun problem(original: String, tidied: String): String? {
        if (tidied.isBlank()) return "empty reply"
        if (math(original) != math(tidied)) return "equations changed"
        if (images(original) != images(tidied)) return "diagram references changed"
        val before = words(original)
        val after = words(tidied)
        val total = before.values.sum()
        val kept = before.entries.sumOf { (word, count) -> minOf(count, after[word] ?: 0) }
        if (kept < total * MIN_KEPT) return "too many words changed"
        if (after.values.sum() > total * MAX_GROWTH + 2) return "words were added"
        return null
    }

    /** Parts without words (only equations or images) are kept without calling the model. */
    fun needsModel(part: String): Boolean = words(part).isNotEmpty()

    suspend fun tidy(text: String, revise: suspend (String) -> String, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Result {
        val parts = chunks(text)
        require(parts.isNotEmpty()) { "There is no transcription to tidy." }
        var tidied = 0; var kept = 0; var skipped = 0
        val out = parts.mapIndexed { index, part ->
            onProgress(index, parts.size)
            if (!needsModel(part)) { skipped++; return@mapIndexed part }
            val reply = try { revise(part).trim() }
            catch (cancelled: CancellationException) { throw cancelled }
            // A stopped/timed-out worker, a missing model or low memory affects every part: stop and report it.
            catch (failure: QwenWorkerFailure) { throw failure }
            catch (failure: IllegalStateException) { throw failure }
            // Too long for the context, or a malformed reply: keep this part as OCR read it.
            catch (_: IllegalArgumentException) { null }
            catch (_: IOException) { null }
            if (reply != null && problem(part, reply) == null) { tidied++; reply } else { kept++; part }
        }
        onProgress(parts.size, parts.size)
        return Result(out.joinToString("\n\n"), tidied, kept, skipped)
    }

    private fun inlineTexts(text: String): List<String> = buildList {
        NoteParser.blocks(text).forEach { block ->
            when (block) {
                is NoteBlock.Heading -> add(block.text)
                is NoteBlock.Paragraph -> add(block.text)
                is NoteBlock.ListItem -> add(block.text)
                is NoteBlock.Table -> addAll(block.rows.flatten())
                is NoteBlock.Equation, is NoteBlock.Image -> Unit
            }
        }
    }

    private fun math(text: String): List<String> = buildList {
        NoteParser.blocks(text).forEach { block -> if (block is NoteBlock.Equation) add(block.latex) }
        inlineTexts(text).forEach { inline -> NoteParser.inlines(inline).filter { it.math }.forEach { add(it.text) } }
    }.map { it.replace(Regex("\\s+"), "") }.sorted()

    private fun images(text: String): List<String> = DiagramReferences.pattern.findAll(text).map { it.groupValues[2] }.toList()

    private val word = Regex("\\p{IsHan}|[\\p{L}\\p{N}&&[^\\p{IsHan}]]+")

    private fun words(text: String): Map<String, Int> = inlineTexts(text)
        .flatMap { inline -> NoteParser.inlines(inline).filterNot { it.math } }
        .flatMap { span -> word.findAll(DiagramReferences.pattern.replace(span.text, " ")).map { it.value.lowercase() }.toList() }
        .groupingBy { it }.eachCount()
}
