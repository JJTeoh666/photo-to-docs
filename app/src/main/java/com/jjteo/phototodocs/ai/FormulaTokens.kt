package com.jjteo.phototodocs.ai

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** Decoder for the pinned Pix2Text MFR ByteLevel-BPE output vocabulary. */
class FormulaTokens(tokenizerJson: String) {
    private val vocabulary: Map<Int, String>
    private val byteForCharacter = IntArray(512) { -1 }

    init {
        // Inverse of the byte-to-Unicode alphabet used by GPT-2 ByteLevel BPE.
        val visibleBytes = ((33..126) + (161..172) + (174..255)).toSet()
        var extra = 0
        for (byte in 0..255) {
            val character = if (byte in visibleBytes) byte else 256 + extra++
            byteForCharacter[character] = byte
        }
        try {
            val json = JSONObject(tokenizerJson)
            val model = json.getJSONObject("model")
            if (model.getString("type") != "BPE" || json.getJSONObject("decoder").getString("type") != "ByteLevel") {
                throw IOException("The formula model has an unsupported tokenizer.")
            }
            val vocab = model.getJSONObject("vocab")
            val entries = mutableMapOf<Int, String>()
            for (piece in vocab.keys()) {
                val id = vocab.getInt(piece)
                if (id !in 0 until VOCABULARY_SIZE || entries.put(id, piece) != null) {
                    throw IOException("The formula tokenizer has invalid token identifiers.")
                }
            }
            for ((id, expected) in listOf("<pad>", "<s>", "</s>", "<unk>", "<mask>").withIndex()) {
                if (entries[id] != expected) throw IOException("The formula tokenizer does not match this model.")
            }
            vocabulary = entries
        } catch (failure: IOException) {
            throw failure
        } catch (failure: Exception) {
            throw IOException("The formula tokenizer could not be read. Download the formula model again.", failure)
        }
    }

    /** Decodes generated IDs; the caller handles EOS and whether output is complete. */
    fun decode(ids: List<Int>): String {
        val bytes = ByteArrayOutputStream()
        for (id in ids) {
            val piece = vocabulary[id] ?: throw IOException("The formula model returned an invalid token.")
            if (id == 3) throw IOException("The formula model could not recognise part of this equation. Try a clearer crop.")
            if (id in 0..4) continue
            for (character in piece) {
                val byte = byteForCharacter.getOrElse(character.code) { -1 }
                if (byte < 0) throw IOException("The formula model returned an invalid text token.")
                bytes.write(byte)
            }
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (failure: Exception) {
            throw IOException("The formula model returned incomplete text. Try a clearer crop.", failure)
        }
    }

    /** generatedIds excludes the decoder-start ID and includes the final EOS. */
    fun completedMarkdown(generatedIds: List<Int>): String {
        val latex = completedLatex(generatedIds)
        return "${'$'}${'$'}\n$latex\n${'$'}${'$'}"
    }

    /** Raw LaTeX permits a page recognizer to choose inline or display delimiters. */
    internal fun completedLatex(generatedIds: List<Int>): String {
        if (generatedIds.isEmpty() || generatedIds.size > MAX_NEW_TOKENS || generatedIds.last() != EOS || EOS in generatedIds.dropLast(1)) {
            throw IOException("Formula recognition did not finish. Try a crop containing one equation.")
        }
        val latex = decode(generatedIds).trim()
        if (latex.isBlank()) throw IOException("No equation was recognised. Crop one clear formula and try again.")
        return latex
    }

    companion object {
        const val START = 2
        const val EOS = 2
        const val MAX_NEW_TOKENS = 512
        const val VOCABULARY_SIZE = 1200
    }
}
