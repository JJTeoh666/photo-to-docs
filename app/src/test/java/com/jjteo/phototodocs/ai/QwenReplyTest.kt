package com.jjteo.phototodocs.ai

import com.jjteo.phototodocs.data.*
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QwenReplyTest {
    private val equation = "${'$'}e = \\frac{1}{6}s${'$'}"
    private fun photo(text: String = equation) = JSONObject().put("blocks", JSONArray().put(
        JSONObject().put("type", "text").put("markdown", text))).toString()
    @Test fun shortEquationReplyWithoutAnEndingMarkerBecomesAReviewableProposal() {
        val raw = photo()
        assertTrue(raw.length < 100)
        val decoded = QwenReply.photoJson(raw)
        val transcription = PhotoTranscription.parse(QwenPhotoGeometry(1000, 500).mapJson(decoded), "/original.jpg")
        assertEquals(equation, transcription.source)
        assertEquals(listOf("e = \\frac{1}{6}s"), com.jjteo.phototodocs.documents.NoteParser.equations(transcription.source))
        val note = NoteDocument(source = "Existing note.")
        val proposal = EditProposal(note.id, note.revision, "", "\n\n${transcription.source}", note.source.length, note.source.length, "Review photo")
        assertEquals("Existing note.\n\n$equation", proposal.applyTo(note))
        assertEquals("Existing note.", note.source)
    }
    @Test fun completeJsonFinishesWithoutWaitingForNativeDoneOrCustomMarker() {
        val raw = photo()
        val output = StringBuilder()
        raw.forEachIndexed { index, character ->
            output.append(character)
            assertEquals("Completion at offset $index", index == raw.lastIndex, QwenReply.isComplete(output.toString(), true))
        }
        assertFalse(raw.contains(AiDocumentText.END_MARKER))
    }
    @Test fun codeFencesAndLegacyMarkersRemainCompatibleButUnclosedFencesDoNotComplete() {
        val raw = photo()
        for (body in listOf(raw, "```json\n$raw\n```", "$raw\n${AiDocumentText.END_MARKER}", "```json\n$raw\n```\n${AiDocumentText.END_MARKER}")) {
            assertEquals(equation, PhotoTranscription.parse(QwenReply.photoJson(body), "/page").source)
        }
        assertFalse(QwenReply.isComplete("```json\n$raw", true))
    }
    @Test fun truncatedJsonTrailingGarbageEmptyAndWrongShapedRepliesCannotBecomeProposals() {
        for (body in listOf(photo().dropLast(1), photo().dropLast(6), photo()+" explanation", "", "[]", "{}", "{\"blocks\":\"text\"}", equation)) {
            assertFalse(body, QwenReply.isComplete(body, true))
            assertThrows(IOException::class.java) { QwenReply.photoJson(body) }
        }
    }
    @Test fun anEmptyDetectionIsACompleteReplyButCannotEraseOrReplaceANote() {
        val raw = """{"blocks":[]}"""
        assertTrue(QwenReply.isComplete(raw, true))
        val failure = assertThrows(IllegalArgumentException::class.java) {
            PhotoTranscription.parse(QwenReply.photoJson(raw), "/page", true)
        }
        assertTrue(failure.message.orEmpty().contains("No diagrams detected"))
    }
    @Test fun anEditUsesItsClosedJsonDocumentAndPreservesMathWhitespaceAndDiagramReferences() {
        val source = "  **Note**\n$equation\n![Plot](attachment:plot-1)\n"
        val raw = JSONObject().put("document", source).toString()
        assertTrue(QwenReply.isComplete(raw, false))
        assertEquals(source, QwenReply.editedText(raw))
        DiagramReferences.checkRevision(source, QwenReply.editedText(raw), setOf("plot-1"), false)
        assertFalse(QwenReply.isComplete(raw, true))
    }
    @Test fun wrongOrIncompleteEditsAreRejectedAndOtherProvidersKeepTheirStrictMarkerCheck() {
        for (body in listOf("plain unmarked edit", "{\"document\":\"unfinished", "{\"document\":null}", "{\"document\":42}", "{\"document\":\"\"}")) {
            assertThrows(IOException::class.java) { QwenReply.editedText(body) }
        }
        assertThrows(IncompleteAiOutputException::class.java) { AiDocumentText.completed("Other provider without marker") }
        assertEquals("Legacy edit", QwenReply.editedText("Legacy edit\n${AiDocumentText.END_MARKER}"))
    }
    @Test fun bracesInsideMathAndEscapedQuotesDoNotCompleteAStillOpenJsonObject() {
        val raw = photo("${'$'}\\frac{1}{6}${'$'} and \"quoted\" text")
        for (index in 1 until raw.length) assertFalse(QwenReply.isComplete(raw.take(index), true))
        assertTrue(QwenReply.isComplete(raw, true))
    }
}
