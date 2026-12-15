package com.jjteo.phototodocs.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrTraceTest {
    /** A clock that advances only when told to, in milliseconds. */
    private class FakeClock { var ms = 0L; fun nanos() = ms * 1_000_000 }

    private fun trace(clock: FakeClock, memory: OcrMemoryProbe = OcrMemoryProbe.None) = OcrTrace("test", clock::nanos, memory)

    @Test fun spansAreTotalledPerStageAndGroupedByPrefix() {
        val clock = FakeClock()
        val trace = trace(clock)
        trace.measure("rec.load", OcrTrace.Kind.LOAD) { clock.ms += 200 }
        repeat(3) { trace.measure("rec.run", OcrTrace.Kind.RUN) { clock.ms += 50 } }
        trace.measure("det.run", OcrTrace.Kind.RUN) { clock.ms += 100 }
        clock.ms += 10
        trace.finish()
        clock.ms += 1000 // after finish: the total must not move

        assertEquals(460.0, trace.totalMs, 0.001)
        val rec = trace.totals().single { it.stage == "rec.run" }
        assertEquals(150.0, rec.ms, 0.001)
        assertEquals(3, rec.calls)
        assertEquals(listOf("rec" to 350.0, "det" to 100.0), trace.groups())
        assertEquals(200.0, trace.kindMs(OcrTrace.Kind.LOAD), 0.001)
        assertEquals(250.0, trace.kindMs(OcrTrace.Kind.RUN), 0.001)
    }

    @Test fun nullTraceStillRunsTheBlockAndFailuresAreStillTimed() {
        val nothing: OcrTrace? = null
        assertEquals(42, nothing.span("any") { 42 })

        val clock = FakeClock()
        val trace = trace(clock)
        val failure = runCatching { trace.measure("formula.decode", OcrTrace.Kind.RUN) { clock.ms += 30; error("boom") } }
        assertTrue(failure.isFailure)
        assertEquals(30.0, trace.totals().single().ms, 0.001)
    }

    @Test fun countsSetsMaximaAndMemoryPeaks() {
        var native = 100L
        val trace = trace(FakeClock(), OcrMemoryProbe { full -> OcrMemorySample(native, 10, if (full) 7 else 0) })
        trace.count("rec batches"); trace.count("rec batches", 2)
        trace.set("text lines", 5); trace.set("text lines", 6)
        trace.max("rec largest output MB", 12); trace.max("rec largest output MB", 4)
        trace.sampleMemory(); native = 300; trace.sampleMemory(full = true); native = 50; trace.sampleMemory()
        assertEquals(mapOf("rec batches" to 3L, "text lines" to 6L, "rec largest output MB" to 12L), trace.counts())
        assertEquals(OcrMemorySample(300, 10, 7), trace.peakMemory())
    }

    @Test fun reportsAreReadableAndJsonKeepsEveryStage() {
        val clock = FakeClock()
        val trace = trace(clock)
        trace.note("page", "2000×2800")
        trace.measure("layout.run", OcrTrace.Kind.RUN) { clock.ms += 1500 }
        trace.measure("decode") { clock.ms += 500 }
        trace.finish()

        val text = trace.toText()
        assertTrue(text, text.startsWith("Offline OCR · test"))
        assertTrue(text, text.contains("page: 2000×2800"))
        assertTrue(text, Regex("layout\\s+1500\\s+75%").containsMatchIn(text))
        assertFalse("No memory section without samples: $text", text.contains("Peak"))

        val json = trace.toJson()
        assertEquals(2000.0, json.getDouble("totalMs"), 0.001)
        assertEquals(2, json.getJSONArray("stages").length())
        assertEquals("RUN", json.getJSONArray("stages").getJSONObject(0).getString("kind"))
        assertEquals("2000×2800", json.getJSONObject("notes").getString("page"))
    }

    @Test fun spanListIsCappedButTotalsAreNot() {
        val clock = FakeClock()
        val trace = trace(clock)
        repeat(OcrTrace.MAX_SPANS + 50) { trace.measure("formula.decode", OcrTrace.Kind.RUN) { clock.ms += 1 } }
        assertEquals(OcrTrace.MAX_SPANS, trace.toJson().getJSONArray("spans").length())
        assertEquals(OcrTrace.MAX_SPANS + 50, trace.totals().single().calls)
    }
}
