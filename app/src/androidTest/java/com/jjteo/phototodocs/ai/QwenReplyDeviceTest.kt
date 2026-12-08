package com.jjteo.phototodocs.ai

import com.jjteo.phototodocs.data.*
import com.jjteo.phototodocs.documents.NoteParser
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Android's platform JSON parser must agree with the JVM regression cases. */
class QwenReplyDeviceTest {
    @Test fun shortEquationWithoutMarkerSurvivesPlatformJsonAndProposalReview() {
        val source = "${'$'}e = \\frac{1}{6}s${'$'}"
        val raw = JSONObject().put("blocks", JSONArray().put(JSONObject().put("type", "text").put("markdown", source))).toString()
        assertTrue(raw.length < 100)
        assertTrue(QwenReply.isComplete(raw, true))
        val result = PhotoTranscription.parse(QwenPhotoGeometry(512, 512).mapJson(QwenReply.photoJson(raw)), "/source.jpg")
        assertEquals(source, result.source)
        assertEquals(listOf("e = \\frac{1}{6}s"), NoteParser.equations(result.source))
        val note = NoteDocument(source = "Original.")
        val proposal = EditProposal(note.id, note.revision, "", "\n\n${result.source}", note.source.length, note.source.length, "Review photo")
        assertEquals("Original.\n\n$source", proposal.applyTo(note))
        assertEquals("Original.", note.source)
        assertThrows(IOException::class.java) { QwenReply.photoJson(raw.dropLast(1)) }
    }
    @Test fun documentEnvelopeAndDiagramCoordinatesRemainValidWithoutSentinels() {
        val edited = "Keep ${'$'}x^2${'$'} and ![Plot](attachment:plot-1)."
        assertEquals(edited, QwenReply.editedText(JSONObject().put("document", edited).toString()))
        val raw = """{"blocks":[{"type":"diagram","caption":"Plot","box":[250,375,750,625]}]}"""
        val result = PhotoTranscription.parse(QwenPhotoGeometry(1000, 500).mapJson(QwenReply.photoJson(raw)), "/source.jpg", true)
        assertEquals(.25f, result.diagrams.single().bounds.top, .0001f)
        assertFalse(QwenReply.isComplete(raw.dropLast(2), true))
    }
}
