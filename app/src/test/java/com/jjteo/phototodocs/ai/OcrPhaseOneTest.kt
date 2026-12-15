package com.jjteo.phototodocs.ai

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import org.junit.Assert.*
import org.junit.Test

/** plan.md Phase 1: session reuse, batching, persisted hashes, watchdog, pixel and CTC parity. */
class OcrPhaseOneTest {
    private class FakeSession(val name: String) : AutoCloseable {
        var closed = false
        override fun close() { check(!closed) { "$name closed twice" }; closed = true }
    }

    private class Pool {
        var now = 0L
        val opened = mutableListOf<FakeSession>()
        val pool = SessionPool<FakeSession> { now }.apply { budgetBytes = 100 }
        fun use(key: String, cost: Long, keep: Boolean = true): Pair<SessionPool.Lease<FakeSession>, FakeSession> {
            val lease = pool.acquire(key, cost, keep) { FakeSession(key).also { opened += it } }
            return lease to lease.session
        }
    }

    @Test fun warmSessionsAreReusedWithinTheBudget() {
        val p = Pool()
        val (first, a) = p.use("det", 10)
        p.pool.release(first)
        val (second, again) = p.use("det", 10)
        assertTrue(second.reused); assertSame(a, again); assertFalse(a.closed)
        p.pool.release(second)
        assertEquals(1, p.opened.size)
        assertEquals(10, p.pool.residentBytes())
    }

    @Test fun openingAModelClosesTheLeastRecentlyUsedIdleSessionsUntilItFits() {
        val p = Pool()
        val (l1, det) = p.use("det", 40); p.now = 1; p.pool.release(l1)
        val (l2, rec) = p.use("rec", 40); p.now = 2; p.pool.release(l2)
        p.now = 3
        val (l3, enc) = p.use("enc", 50)
        // 40 + 40 + 50 > 100: the older det goes, rec stays.
        assertTrue(det.closed); assertFalse(rec.closed)
        p.pool.release(l3)
        assertEquals(setOf("rec", "enc"), p.pool.keys())
        assertFalse(enc.closed)
    }

    @Test fun aModelThatIsNotKeptOrDoesNotFitClosesAfterUse() {
        val p = Pool()
        val (small, warm) = p.use("orient", 7); p.pool.release(small)
        val (big, layout) = p.use("layout", 130)
        // Opening a model larger than the budget first frees every idle session.
        assertTrue(warm.closed)
        p.pool.release(big)
        assertTrue(layout.closed)
        val (kept, det) = p.use("det", 10); p.pool.release(kept)
        val (unkept, once) = p.use("mfd", 45, keep = false)
        // A model that is not kept never runs on top of warm sessions, even when both would fit the budget.
        assertTrue(det.closed)
        p.pool.release(unkept)
        assertTrue(once.closed)
        assertTrue(p.pool.keys().isEmpty())
    }

    @Test fun aSessionInUseIsNeverClosedUntilItIsReleased() {
        val p = Pool()
        val (lease, session) = p.use("enc", 60)
        val (other, second) = p.use("dec", 60)
        assertFalse(session.closed)
        p.pool.evictAll()
        assertFalse(session.closed); assertFalse(second.closed)
        p.pool.release(lease); p.pool.release(other)
        assertTrue(session.closed); assertTrue(second.closed)
        assertEquals(0, p.pool.residentBytes())
    }

    @Test fun idleSessionsCloseAfterTheIdleTime() {
        val p = Pool()
        p.pool.idleMs = 1_000
        val (lease, session) = p.use("rec", 20); p.pool.release(lease)
        p.now = 999
        assertEquals(0, p.pool.evictIdle()); assertFalse(session.closed)
        p.now = 1_000
        assertEquals(1, p.pool.evictIdle()); assertTrue(session.closed)
    }

    @Test fun aZeroBudgetKeepsNothingLikeBeforePhaseOne() {
        val p = Pool()
        p.pool.budgetBytes = 0
        repeat(2) { val (lease, _) = p.use("det", 10); p.pool.release(lease) }
        assertEquals(2, p.opened.size)
        assertTrue(p.opened.all { it.closed })
    }

    @Test fun sessionBudgetGrowsWithDeviceMemory() {
        assertEquals(0L, ocrSessionBudget(2_000_000_000L))
        assertEquals(0L, ocrSessionBudget(3_200_000_000L))
        assertEquals(0L, ocrSessionBudget(3_500_000_000L))
        assertEquals(125_000_000L, ocrSessionBudget(6_000_000_000L))
        assertEquals(256_000_000L, ocrSessionBudget(12_000_000_000L))
    }

    @Test fun watchdogStopsOnlyWithoutProgressOrAfterTheBackstop() {
        var now = 0L
        val watch = OcrWatchdog(stallMs = 100, limitMs = 1_000, stallMessage = "stalled", limitMessage = "limit", clock = { now })
        now = 99; assertNull(watch.problem())
        now = 100; assertEquals("stalled", watch.problem())
        watch.beat()
        // Steady progress keeps a long page going, until the backstop.
        for (t in 150L..950L step 50) { now = t; watch.beat(); assertNull(watch.problem()) }
        assertEquals(50L, watch.remainingMs())
        now = 1_000; assertEquals("limit", watch.problem())
    }

    @Test fun recognitionBatchesStayWithinThePaddedWidthCap() {
        val widths = listOf(500, 520, 540, 560, 580, 600, 2000, 2100, 3200, 3100)
        val batches = mixedRecognitionBatches(widths)
        assertEquals(widths.indices.toSet(), batches.flatten().toSet())
        for (batch in batches) {
            val padded = batch.size * maxOf(160, batch.maxOf { widths[it] })
            assertTrue("batch $batch pads to $padded", padded <= MAX_REC_PADDED_WIDTH || batch.size == 1)
        }
        // Six ~550 px lines (3,600 px padded) no longer share one run.
        assertTrue(batches.none { batch -> batch.size == 6 })
        assertEquals(listOf(listOf(8)), batches.filter { 8 in it })
        // Narrow lines are unaffected: six 200 px lines still run together.
        assertEquals(listOf((0 until 6).toList()), mixedRecognitionBatches(List(6) { 200 }))
    }

    @Test fun recognizerStepsMatchTheWidthsMeasuredOnThePhone() {
        assertEquals(20, mixedRecognizerSteps(160))
        assertEquals(21, mixedRecognizerSteps(169))
        assertEquals(22, mixedRecognizerSteps(175))
        assertEquals(29, mixedRecognizerSteps(231))
        assertEquals(26, mixedRecognizerSteps(209))
        assertEquals(26, mixedRecognizerSteps(212))
        assertEquals(86, mixedRecognizerSteps(690))
        assertEquals(400, mixedRecognizerSteps(3200))
    }

    @Test fun ctcReadsAPinnedDirectBufferSliceLikeAHeapCopy() {
        val characters = listOf("", "a", "b", "c")
        val ids = listOf(1, 0, 2, 2, 3, 0)
        val steps = ids.size
        val heap = FloatArray(2 * steps * characters.size) { .02f }
        ids.forEachIndexed { step, id -> heap[steps * characters.size + step * characters.size + id] = .9f }
        val direct = ByteBuffer.allocateDirect(heap.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(heap); rewind() }
        val slot = direct.duplicate().apply { position(steps * characters.size); limit(2 * steps * characters.size) }.slice()
        val copy = FloatBuffer.wrap(heap, steps * characters.size, steps * characters.size).slice()
        val row = FloatArray(characters.size)
        assertEquals(mixedCtc(copy, steps, characters), mixedCtc(slot, steps, characters, row))
        assertEquals("abc", mixedCtc(slot, steps, characters, row).first)
        assertEquals(0, slot.position())
    }

    @Test fun planarPixelsMatchTheFormerPerElementConversion() {
        val pixels = intArrayOf(0xFF102030.toInt(), 0x80FF7F00.toInt(), 0xFFFFFFFF.toInt(), 0x00000000)
        for (rgb in listOf(true, false)) for (normalise in listOf(true, false)) {
            val expected = FloatArray(pixels.size * 3) { index ->
                val channel = index / pixels.size
                val shift = if (rgb) 16 - channel * 8 else channel * 8
                val value = (pixels[index % pixels.size] ushr shift and 255) / 255f
                if (normalise) (value - .5f) / .5f else value
            }
            assertArrayEquals(expected, mixedPlanes(pixels, rgb, normalise), 0f)
        }
    }

    @Test fun pageCropsAreNeverInvertedButADarkStandalonePhotoIs() {
        val white = 0xFFFFFFFF.toInt(); val black = 0xFF000000.toInt()
        // Black ink filling most of a page crop's border used to flip it to white-on-black.
        val inkyCrop = IntArray(100) { if (it % 10 < 7) black else white }
        assertTrue(formulaDarkBackground(inkyCrop))
        val kept = formulaPlanes(inkyCrop, invertDark = false)
        assertEquals(-1f, kept[0], 0f)
        assertEquals(-1f, formulaPlanes(inkyCrop, invertDark = true)[0] * -1, 0f)
        // A light crop with a dark frame is judged by its median, not its border.
        val framed = IntArray(400) { i -> val x = i % 20; val y = i / 20; if (x == 0 || y == 0 || x == 19 || y == 19) black else white }
        assertFalse(formulaDarkBackground(framed))
        assertFalse(formulaDarkBackground(IntArray(10) { 0 }))
    }

    @Test fun verifiedModelChecksSurviveARestartWithoutRehashing() {
        val dir = java.nio.file.Files.createTempDirectory("verified").toFile()
        try {
            val file = File(dir, "model.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val spec = LocalModelSpec("t", "Test", file.name, "r", 3, "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81", "x/y")
            val store = File(dir, VERIFIED_MODELS_FILE)
            VerifiedModelFiles.forgetAll()
            VerifiedModelFiles.persistIn(store)
            VerifiedModelFiles.verify(spec, file)
            assertTrue(store.readText().contains(file.canonicalPath))

            // "Restart": memory cleared, then reloaded from the store.
            VerifiedModelFiles.forgetAll()
            assertFalse(VerifiedModelFiles.isRemembered(spec, file))
            VerifiedModelFiles.persistIn(store)
            assertTrue(VerifiedModelFiles.isRemembered(spec, file))
            // Same size and time but other bytes: the remembered check is trusted, so nothing is re-read.
            val modified = file.lastModified()
            file.writeBytes(byteArrayOf(7, 7, 7)); file.setLastModified(modified)
            VerifiedModelFiles.verify(spec, file)

            // A new download (new modification time) is hashed again; a load failure forgets the file.
            file.setLastModified(modified + 5_000)
            assertThrows(java.io.IOException::class.java) { VerifiedModelFiles.verify(spec, file) }
            file.writeBytes(byteArrayOf(1, 2, 3)); file.setLastModified(modified + 10_000)
            VerifiedModelFiles.verify(spec, file)
            VerifiedModelFiles.forget(file)
            assertFalse(VerifiedModelFiles.isRemembered(spec, file))
            VerifiedModelFiles.forgetAll(); VerifiedModelFiles.persistIn(store)
            assertFalse(VerifiedModelFiles.isRemembered(spec, file))
        } finally { VerifiedModelFiles.forgetAll(); dir.deleteRecursively() }
    }

    @Test fun damagedStoreLinesAreIgnored() {
        assertNull(VerifiedModelFiles.Key.parse("only\ttwo"))
        assertNull(VerifiedModelFiles.Key.parse("/a\tx\t1\t" + "0".repeat(64)))
        assertNull(VerifiedModelFiles.Key.parse("/a\t1\t1\tnot-a-hash"))
        val key = VerifiedModelFiles.Key("/a b/c", 3, 9, "f".repeat(64))
        assertEquals(key, VerifiedModelFiles.Key.parse(key.line()))
    }
}
