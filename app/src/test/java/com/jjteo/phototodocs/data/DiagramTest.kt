package com.jjteo.phototodocs.data

import org.junit.Assert.*
import org.junit.Test

class DiagramTest {
    @Test fun mixedPagePreservesReadingOrderAndNormalizesBounds() {
        val parsed = PhotoTranscription.parse("""{"blocks":[{"type":"text","markdown":"Before"},{"type":"diagram","caption":"Circuit [A]","box":[100,200,800,900]},{"type":"text","markdown":"After"}]}""", "/page.jpg")
        val candidate = parsed.diagrams.single()
        assertEquals(CropBounds(.1f, .2f, .8f, .9f), candidate.bounds)
        assertTrue(parsed.source.startsWith("Before\n\n![Circuit  A ](attachment:"))
        assertTrue(parsed.source.endsWith("\n\nAfter"))
        assertEquals(listOf(candidate.id), DiagramReferences.ids(parsed.source))
    }
    @Test fun diagramOnlyPageAndDiagramOnlyActionAreSupported() {
        val parsed = PhotoTranscription.parse("""{"blocks":[{"type":"text","markdown":"Ignore"},{"type":"diagram","box":[0,0,1000,1000]}]}""", "/page.jpg", true)
        assertFalse(parsed.source.contains("Ignore"))
        assertEquals(1, parsed.diagrams.size)
    }
    @Test fun malformedAndOutOfBoundsRegionsCannotBecomeCrops() {
        for (box in listOf("[-1,0,900,900]", "[0,0,1100,900]", "[800,0,100,900]", "[0,0,1,1]", "[0,0,900]")) {
            assertThrows(Exception::class.java) { PhotoTranscription.parse("""{"blocks":[{"type":"diagram","box":$box}]}""", "/page.jpg") }
        }
        assertThrows(Exception::class.java) { PhotoTranscription.parse("{broken", "/page.jpg") }
        assertThrows(Exception::class.java) { PhotoTranscription.parse("""{"blocks":[]} """, "/page.jpg") }
    }
    @Test fun missingDiagramsAndFabricatedReferencesAreRejectedDuringAiEditing() {
        val before = "Text\n\n![Curve](attachment:asset-1)"
        assertThrows(IllegalArgumentException::class.java) { DiagramReferences.checkRevision(before, "Text", setOf("asset-1"), false) }
        assertThrows(IllegalArgumentException::class.java) { DiagramReferences.checkRevision(before, "![Curve](attachment:unknown)", setOf("asset-1"), true) }
        DiagramReferences.checkRevision(before, "Text", setOf("asset-1"), true)
        DiagramReferences.checkRevision(before, before, setOf("asset-1"), false)
    }
    @Test fun metadataSurvivesRoundTripAndLegacyNotesStillLoad() {
        val diagram = NoteDiagram("asset-1", "Graph", "image.jpg", "source.jpg", CropBounds(.1f, .2f, .9f, .8f), 800, 600, 45)
        val note = NoteDocument(diagrams = listOf(diagram), source = DiagramReferences.markdown(diagram.id, diagram.caption))
        assertEquals(note, DocumentStore.decode(DocumentStore.encode(note)))
        val old = org.json.JSONObject(DocumentStore.encode(note))
        old.getJSONArray("diagrams").getJSONObject(0).remove("widthPercent")
        assertEquals(100, DocumentStore.decode(old.toString()).diagrams.single().widthPercent)
        val legacy = org.json.JSONObject(DocumentStore.encode(note)).apply { remove("diagrams"); put("version", 1) }
        assertTrue(DocumentStore.decode(legacy.toString()).diagrams.isEmpty())
    }
    @Test fun textOnlyPageDoesNotRequireDiagramCandidates() {
        val parsed = PhotoTranscription.parse("""{"blocks":[{"type":"text","markdown":"Only text"}]}""", "/page.jpg")
        assertEquals("Only text", parsed.source)
        assertTrue(parsed.diagrams.isEmpty())
    }
}
