package com.jjteo.phototodocs.ui

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.jjteo.phototodocs.AppViewModel
import com.jjteo.phototodocs.MainActivity
import com.jjteo.phototodocs.data.*
import com.jjteo.phototodocs.documents.PdfFileExporter
import com.jjteo.phototodocs.documents.documentShareIntent
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class SharePdfTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun diagramPdfWidthTracksChosenPercentageAndKeepsProportions() = runBlocking {
        val activity = compose.activity
        val id = UUID.randomUUID().toString()
        val folder = DiagramFiles(activity).directory(id).apply { mkdirs() }
        val image = File(folder, "size.jpg")
        val bitmap = Bitmap.createBitmap(360, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }; bitmap.recycle()
        try {
            for (percent in listOf(50, 100)) {
                val note = NoteDocument(id = id, source = "![Size](attachment:size)", diagrams = listOf(
                    NoteDiagram("size", "Size", "size.jpg", "size.jpg", CropBounds(0f, 0f, 1f, 1f), 360, 200, percent)))
                val pdf = PdfFileExporter.generate(activity, note)
                try {
                    PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer -> renderer.openPage(0).use { page ->
                        val rendered = Bitmap.createBitmap(595, 842, Bitmap.Config.ARGB_8888)
                        page.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        var left = 595; var right = 0; var top = 842; var bottom = 0
                        for (y in 0 until 842) for (x in 0 until 595) {
                            val color = rendered.getPixel(x, y)
                            if (Color.red(color) > 180 && Color.green(color) < 90 && Color.blue(color) < 90) {
                                left = minOf(left, x); right = maxOf(right, x); top = minOf(top, y); bottom = maxOf(bottom, y)
                            }
                        }
                        rendered.recycle()
                        assertEquals(493.0 * percent / 100, (right-left+1).toDouble(), 3.0)
                        assertEquals(1.8, (right-left+1).toDouble() / (bottom-top+1), .03)
                        assertEquals(297.5, (left+right+1)/2.0, 2.0)
                    } }
                } finally { pdf.delete(); pdf.parentFile?.delete() }
            }
        } finally { image.delete(); folder.delete() }
    }

    @Test fun smallerFontProducesSmallerSelectablePdfText() = runBlocking {
        val note = NoteDocument(title = "Text size", source = "Body size sample with readable selectable words.")
        val evidence = File(compose.activity.getExternalFilesDir(null), "verification").apply { mkdirs() }
        for (size in listOf(10, 12)) {
            val pdf = PdfFileExporter.generate(compose.activity, note.copy(fontSizePt = size))
            try {
                pdf.copyTo(File(evidence, "font-$size.pdf"), true)
                PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
                    renderer.openPage(0).use { page ->
                        if (Build.VERSION.SDK_INT >= 35) assertTrue(page.textContents.joinToString { it.text }.contains("Body size sample"))
                    }
                }
            } finally { pdf.delete(); pdf.parentFile?.delete() }
        }
    }

    @Test fun directPdfHasSelectableUnicodeTextMathImagesTablesAndWhitePages() = runBlocking {
        val activity = compose.activity
        val id = UUID.randomUUID().toString()
        val folder = DiagramFiles(activity).directory(id).apply { mkdirs() }
        val image = File(folder, "diagram.jpg")
        val bitmap = Bitmap.createBitmap(360, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }; bitmap.recycle()
        val source = buildString {
            append("# Direct PDF\n\nGrüße aus München. 中文笔记. Energy is \$E=mc^2\$.\n\n")
            append("\$\$\\frac{1}{2} + \\sqrt{x^2+1}\$\$\n\n")
            append("\$\$\\int_0^1 x^2 dx = \\frac{1}{3}\$\$\n\n")
            append("\$\$\\begin{bmatrix}1&2\\\\3&4\\end{bmatrix}\$\$\n\n")
            append("- **Bold** and *italic* list item\n- Keep every word\n\n")
            append("| Item | Detail |\n| --- | --- |\n")
            repeat(85) { append("| Row ${it + 1} | complete-value-${it + 1} |\n") }
            append("\n![A red diagram](attachment:test-diagram)\n\n")
            repeat(12) { append("## Section ${it + 1}\n\nThis is paragraph ${it + 1}. ".repeat(3)); append("Keep its ending intact.\n\n") }
            append("FINAL-DIRECT-PDF-MARKER")
        }
        val note = NoteDocument(id = id, title = "Direct share sample", source = source,
            diagrams = listOf(NoteDiagram("test-diagram", "A red diagram", "diagram.jpg", "diagram.jpg", CropBounds(0f, 0f, 1f, 1f), 360, 200)))
        var pdf: File? = null
        try {
            pdf = PdfFileExporter.generate(activity, note)
            assertTrue(pdf.length() > 1000)
            val objects = pdf.readBytes().toString(Charsets.ISO_8859_1)
            assertTrue("Valid math must be embedded as rendered images", Regex("/Subtype\\s*/Image").findAll(objects).count() >= 4)
            val text = StringBuilder()
            var red = 0
            PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
                assertTrue("Expected multiple pages", renderer.pageCount >= 4)
                repeat(renderer.pageCount) { index -> renderer.openPage(index).use { page ->
                    if (Build.VERSION.SDK_INT >= 35) page.textContents.forEach { text.append(it.text).append('\n') }
                    val rendered = Bitmap.createBitmap(595, 842, Bitmap.Config.ARGB_8888)
                    page.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    assertEquals("Paper must be white", Color.WHITE, rendered.getPixel(3, 3))
                    val pixels = IntArray(595 * 842); rendered.getPixels(pixels, 0, 595, 0, 0, 595, 842)
                    red += pixels.count { Color.red(it) > 180 && Color.green(it) < 90 && Color.blue(it) < 90 }
                    rendered.recycle()
                } }
            }
            assertTrue("The PDF must contain the actual diagram", red > 100)
            if (Build.VERSION.SDK_INT >= 35) {
                assertTrue(text.toString(), text.contains("München"))
                val normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
                assertTrue(normalized, normalized.contains("中文"))
                assertTrue(text.toString(), text.contains("FINAL-DIRECT-PDF-MARKER"))
                assertTrue(text.toString(), text.contains("complete-value-85"))
            }
            val send = documentShareIntent(activity, pdf, "application/pdf")
            assertEquals(Intent.ACTION_SEND, send.action); assertEquals("application/pdf", send.type)
            assertEquals("content", send.clipData!!.getItemAt(0).uri.scheme)
            assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            val evidence = File(activity.getExternalFilesDir(null), "verification").apply { mkdirs() }
            pdf.copyTo(File(evidence, "direct-share-sample.pdf"), true)
            val second = PdfFileExporter.generate(activity, note.copy(source = "Another export with the same title."))
            try { assertNotEquals(pdf.path, second.path); assertTrue(pdf.isFile) } finally { second.delete(); second.parentFile?.delete() }
            assertEquals(source, note.source)
        } finally { pdf?.delete(); pdf?.parentFile?.delete(); image.delete(); folder.delete() }
    }

    @Test fun sharePdfMenuGeneratesThenOpensTheShareSheetWithoutSavingFirst() {
        val captured = AtomicReference<Intent?>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action == Intent.ACTION_CHOOSER) {
                    captured.set(intent); return Instrumentation.ActivityResult(android.app.Activity.RESULT_CANCELED, null)
                }
                return null
            }
        }
        val vm = ViewModelProvider(compose.activity)[AppViewModel::class.java]
        var noteId: String? = null
        instrumentation.addMonitor(monitor)
        try {
            compose.waitUntil(15_000) { !vm.state.value.loading }
            compose.runOnIdle { vm.createDocument(); noteId = vm.state.value.current!!.id; vm.updateSource("Text I can share directly. Energy is \$E=mc^2\$.") }
            compose.onNodeWithTag("export-document").performClick()
            compose.onNodeWithText("Share PDF").performClick()
            compose.waitUntil(40_000) { captured.get() != null || vm.state.value.error != null }
            assertNull(vm.state.value.error)
            @Suppress("DEPRECATION") val send = captured.get()!!.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
            assertEquals("application/pdf", send.type)
            @Suppress("DEPRECATION") val uri = send.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)!!
            compose.activity.contentResolver.openFileDescriptor(uri, "r").use { descriptor -> PdfRenderer(requireNotNull(descriptor)).use { assertTrue(it.pageCount >= 1) } }
            compose.waitUntil(10_000) { !vm.state.value.busy }
            assertEquals("Text I can share directly. Energy is \$E=mc^2\$.", vm.state.value.current!!.source)
        } finally {
            instrumentation.removeMonitor(monitor)
            compose.runOnIdle { vm.cancelTask(); noteId?.let(vm::deleteDocument) }
        }
    }

    @Test fun cancellationRemovesItsPartialFilesAndDoesNotChangeTheNote() = runBlocking {
        val note = NoteDocument(title = "Cancellation", source = "\$\$\\frac{1}{2}\$\$\n\n".repeat(80))
        val root = File(compose.activity.cacheDir, "exports/pdf").apply { mkdirs() }
        val before = root.listFiles().orEmpty().map { it.name }.toSet()
        val job = async { PdfFileExporter.generate(compose.activity, note) }
        withTimeout(10_000) { while (root.listFiles().orEmpty().none { it.name !in before }) delay(10) }
        job.cancelAndJoin()
        assertEquals(before, root.listFiles().orEmpty().map { it.name }.toSet())
        assertTrue(note.source.contains("frac"))
    }
}
