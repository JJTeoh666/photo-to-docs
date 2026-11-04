package com.jjteo.phototodocs.documents

import android.app.Activity
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.ReplacementSpan
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.jjteo.phototodocs.data.DiagramFiles
import com.jjteo.phototodocs.data.NoteDocument
import com.jjteo.phototodocs.data.PhotoFiles
import java.io.File
import java.util.UUID
import kotlin.math.*
import kotlinx.coroutines.*
import org.json.JSONObject
import kotlin.coroutines.resume

/** Public Android PDF APIs: normal text stays text; only math and photographs are images. */
internal object PdfFileExporter {
    suspend fun generate(activity: Activity, note: NoteDocument): File {
        val root = File(activity.cacheDir, "exports/pdf").apply { check(mkdirs() || isDirectory) }
        withContext(Dispatchers.IO) {
            root.listFiles().orEmpty().filter { it.isDirectory && it.name.matches(Regex("[a-f0-9-]{36}")) &&
                System.currentTimeMillis() - it.lastModified() > 86_400_000L }.forEach { directory ->
                directory.listFiles().orEmpty().filter { it.isFile }.forEach { it.delete() }
                directory.delete()
            }
        }
        val folder = File(root, UUID.randomUUID().toString()).apply { check(mkdirs()) }
        val name = note.title.replace(Regex("[\\p{Cc}\\\\/:*?\"<>|]"), "_").trim().take(80).ifBlank { "note" }
        val target = File(folder, "$name.pdf")
        val part = File(folder, "document.partial")
        val math = EquationPictures(activity)
        try {
            withContext(Dispatchers.Default) {
                val writer = Writer(math, note.fontSizePt.coerceIn(10, 18) / 12f)
                try {
                    writer.paragraph(note.title.ifBlank { "Untitled note" }, 22f, Typeface.BOLD, gap = 18f)
                    val diagrams = DiagramFiles(activity.applicationContext)
                    for (block in NoteParser.blocks(note.source)) {
                        currentCoroutineContext().ensureActive()
                        when (block) {
                            is NoteBlock.Heading -> {
                                writer.ensure(65f)
                                writer.paragraph(block.text, when (block.level) { 1 -> 18f; 2 -> 16f; else -> 14f }, Typeface.BOLD)
                            }
                            is NoteBlock.Paragraph -> writer.paragraph(block.text)
                            is NoteBlock.ListItem -> writer.paragraph((if (block.ordered) "${block.number}. " else "• ") + block.text, list = true, gap = 4f)
                            is NoteBlock.Equation -> writer.equation(block.latex)
                            is NoteBlock.Image -> {
                                val diagram = note.diagrams.find { it.id == block.id } ?: error("An inserted diagram is missing. Restore it before sharing PDF.")
                                val file = diagrams.file(note.id, diagram.imageName)
                                check(file.isFile) { "A diagram image is missing. Restore it before sharing PDF." }
                                val bitmap = withContext(Dispatchers.IO) { PhotoFiles.readBitmap(file, 1600) }
                                try { writer.image(bitmap, block.caption, diagram.widthPercent) } finally { bitmap.recycle() }
                            }
                            is NoteBlock.Table -> writer.table(block.rows)
                        }
                    }
                    writer.finish()
                    withContext(Dispatchers.IO) { part.outputStream().use(writer.pdf::writeTo) }
                    currentCoroutineContext().ensureActive()
                    java.nio.file.Files.move(part.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                } finally { writer.close() }
            }
            return target
        } catch (failure: Throwable) {
            target.delete(); part.delete(); folder.delete()
            if (failure is TimeoutCancellationException) throw IllegalStateException("An equation could not finish rendering for PDF. Reopen the note and try sharing again.", failure)
            throw failure
        } finally { withContext(NonCancellable + Dispatchers.Main.immediate) { math.close() } }
    }

    private class Writer(private val math: EquationPictures, private val fontScale: Float) {
        val pdf = PdfDocument()
        private val margin = 51.03f // 18 mm in PDF points.
        private val bottom = 842f - margin
        private val width = 595f - 2 * margin
        private val height = bottom - margin
        private var page: PdfDocument.Page? = null
        private var pageNumber = 0
        private var y = margin
        private val canvas get() = requireNotNull(page).canvas
        private val ink = Color.rgb(24, 34, 56)

        init { newPage() }
        private fun newPage() {
            page?.let(pdf::finishPage); page = null
            page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, ++pageNumber).create())
            canvas.drawColor(Color.WHITE); y = margin
        }
        fun ensure(space: Float) { if (y + space > bottom && y > margin) newPage() }
        private data class Text(val layout: StaticLayout, val pictures: List<EquationPicture>) {
            fun close() { pictures.forEach { it.bitmap.recycle() } }
        }
        private suspend fun text(source: String, size: Float, style: Int, available: Float, list: Boolean = false): Text {
            val content = SpannableStringBuilder()
            val pictures = mutableListOf<EquationPicture>()
            try {
                for (token in NoteParser.inlines(source)) {
                    currentCoroutineContext().ensureActive()
                    val start = content.length
                    val image = if (token.math) math.render(token.text, false, size * fontScale) else null
                    if (image != null) {
                        pictures += image
                        check(pictures.sumOf { it.bitmap.allocationByteCount.toLong() } <= 20 * 1024 * 1024) {
                            "This paragraph has too many large equations. Split it into smaller paragraphs and retry."
                        }
                        content.append('\uFFFC')
                        content.setSpan(MathSpan(image, available, height * .85f), start, content.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else content.append(if (token.math) "\\(${token.text}\\)" else token.text)
                    val weight = (if (token.bold) Typeface.BOLD else 0) or (if (token.italic) Typeface.ITALIC else 0)
                    if (weight != 0) content.setSpan(StyleSpan(weight), start, content.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (list) content.setSpan(LeadingMarginSpan.Standard(0, 18), 0, content.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = size * fontScale; typeface = Typeface.create(Typeface.SERIF, style) }
                val layout = StaticLayout.Builder.obtain(content, 0, content.length, paint, available.toInt().coerceAtLeast(1))
                    .setIncludePad(false).setLineSpacing(size * fontScale * .35f, 1f).build()
                return Text(layout, pictures)
            } catch (failure: Throwable) { pictures.forEach { it.bitmap.recycle() }; throw failure }
        }
        suspend fun paragraph(source: String, size: Float = 12f, style: Int = Typeface.NORMAL, list: Boolean = false, gap: Float = 8f) {
            val prepared = text(source, size, style, width, list)
            try { drawText(prepared.layout, margin, width); y += gap } finally { prepared.close() }
        }
        private suspend fun drawText(layout: StaticLayout, x: Float, available: Float) {
            var line = 0
            while (line < layout.lineCount) {
                currentCoroutineContext().ensureActive()
                val top = layout.getLineTop(line)
                ensure((layout.getLineBottom(line) - top).toFloat())
                var end = line
                while (end < layout.lineCount && layout.getLineBottom(end) - top <= bottom - y) end++
                check(end > line) { "A PDF text line is too tall. Use a smaller equation and retry." }
                val used = layout.getLineBottom(end - 1) - top
                canvas.save()
                canvas.clipRect(x, y, x + available, y + used)
                canvas.translate(x, y - top)
                layout.draw(canvas)
                canvas.restore()
                y += used
                line = end
                if (line < layout.lineCount) newPage()
            }
        }
        suspend fun equation(latex: String) {
            val image = math.render(latex, true, 12f * fontScale)
            if (image == null) { paragraph("\\[$latex\\]"); return }
            try { drawImage(image.bitmap, width, height - 16f); y += 8f } finally { image.bitmap.recycle() }
        }
        private fun drawImage(bitmap: Bitmap, maxWidth: Float, maxHeight: Float) {
            val factor = min(maxWidth / bitmap.width, maxHeight / bitmap.height).coerceAtMost(1f / 3f)
            val w = bitmap.width * factor; val h = bitmap.height * factor
            ensure(h)
            canvas.drawBitmap(bitmap, null, RectF(margin + (width - w) / 2, y, margin + (width + w) / 2, y + h), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            y += h
        }
        suspend fun image(bitmap: Bitmap, caption: String, widthPercent: Int) {
            val prepared = text(caption, 11f, Typeface.ITALIC, width)
            try {
                val captionSpace = if (caption.isBlank()) 0f else min(prepared.layout.height.toFloat() + 6, height * .4f)
                val factor = min(width * widthPercent.coerceIn(20, 100) / 100f / bitmap.width, (height - captionSpace - 12) / bitmap.height)
                val w = bitmap.width * factor; val h = bitmap.height * factor
                ensure(h + captionSpace)
                canvas.drawBitmap(bitmap, null, RectF(margin + (width - w) / 2, y, margin + (width + w) / 2, y + h), Paint(Paint.FILTER_BITMAP_FLAG))
                y += h + 6
                if (caption.isNotBlank()) drawText(prepared.layout, margin, width)
                y += 10
            } finally { prepared.close() }
        }
        suspend fun table(rows: List<List<String>>) {
            if (rows.isEmpty()) return
            val columns = rows.maxOf { it.size }.coerceAtLeast(1)
            val cellWidth = width / columns
            check(cellWidth >= 18) { "This table has too many columns for A4. Split it before sharing PDF." }
            val border = Paint().apply { color = Color.rgb(180, 190, 205); style = Paint.Style.STROKE; strokeWidth = .5f }
            suspend fun drawRow(row: List<String>, header: Boolean) {
                val cells = mutableListOf<Text>()
                try {
                    repeat(columns) { cells += text(row.getOrElse(it) { "" }, 11f, if (header) Typeface.BOLD else Typeface.NORMAL, cellWidth - 8) }
                    val rowHeight = cells.maxOf { it.layout.height }.toFloat() + 8
                    check(!header || rowHeight <= height) { "This table header is too tall. Split the table and retry." }
                    if (rowHeight > bottom - y && y > margin) {
                        newPage()
                        if (!header) drawRow(rows.first(), true)
                    }
                    val starts = IntArray(columns)
                    while (cells.indices.any { starts[it] < cells[it].layout.lineCount }) {
                        currentCoroutineContext().ensureActive()
                        val ends = starts.copyOf()
                        var used = 0f
                        cells.forEachIndexed { index, cell ->
                            val layout = cell.layout
                            if (starts[index] < layout.lineCount) {
                                val top = layout.getLineTop(starts[index])
                                while (ends[index] < layout.lineCount && layout.getLineBottom(ends[index]) - top + 8 <= bottom - y) ends[index]++
                                if (ends[index] > starts[index]) used = max(used, layout.getLineBottom(ends[index] - 1) - top + 8f)
                            }
                        }
                        if (used <= 0) {
                            if (y == margin) error("A table line cannot fit on this page. Use a smaller equation and retry.")
                            newPage(); if (!header) drawRow(rows.first(), true); continue
                        }
                        cells.forEachIndexed { index, cell ->
                            val x = margin + index * cellWidth
                            if (header) canvas.drawRect(x, y, x + cellWidth, y + used, Paint().apply { color = Color.rgb(240, 243, 248) })
                            if (ends[index] > starts[index]) {
                                val top = cell.layout.getLineTop(starts[index])
                                val visible = cell.layout.getLineBottom(ends[index] - 1) - top
                                canvas.save(); canvas.clipRect(x + 4, y + 4, x + cellWidth - 4, y + 4 + visible)
                                canvas.translate(x + 4, y + 4 - top); cell.layout.draw(canvas); canvas.restore()
                            }
                            canvas.drawRect(x, y, x + cellWidth, y + used, border)
                        }
                        y += used
                        ends.copyInto(starts)
                        if (cells.indices.any { starts[it] < cells[it].layout.lineCount }) { newPage(); if (!header) drawRow(rows.first(), true) }
                    }
                } finally { cells.forEach { it.close() } }
            }
            drawRow(rows.first(), true)
            for (row in rows.drop(1)) {
                // Reserve room for a normal row; repeat the table heading when paginating.
                if (bottom - y < 54) { newPage(); drawRow(rows.first(), true) }
                drawRow(row, false)
            }
            y += 10
        }
        fun finish() { page?.let(pdf::finishPage); page = null }
        fun close() { finish(); pdf.close() }
    }
}

private data class EquationPicture(val bitmap: Bitmap, val baseline: Float)
private class MathSpan(private val picture: EquationPicture, maxWidth: Float, maxHeight: Float) : ReplacementSpan() {
    private val scale = minOf(1f / 3, maxWidth / picture.bitmap.width, maxHeight / picture.bitmap.height)
    private val width = picture.bitmap.width * scale
    private val height = picture.bitmap.height * scale
    private val baseline = picture.baseline.coerceIn(0f, picture.bitmap.height.toFloat()) * scale
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        fm?.let { it.ascent = min(it.ascent, -ceil(baseline).toInt()); it.descent = max(it.descent, ceil(height - baseline).toInt()); it.top = it.ascent; it.bottom = it.descent }
        return ceil(width).toInt()
    }
    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        canvas.drawBitmap(picture.bitmap, null, RectF(x, y - baseline, x + width, y - baseline + height), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
    }
}

/** One bounded, software-rendered equation viewport, never a whole-document bitmap. */
private class EquationPictures(private val activity: Activity) {
    private var view: WebView? = null
    private val parent get() = activity.window.decorView as ViewGroup
    private suspend fun webView(): WebView {
        check(!activity.isFinishing && !activity.isDestroyed) { "Reopen the note and share PDF again." }
        view?.let { return it }
        return withTimeout(30_000) {
            suspendCancellableCoroutine { continuation ->
                val web = WebView(activity)
                view = web
                configureOffline(web)
                web.setInitialScale(100); web.settings.textZoom = 100
                web.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                web.isFocusable = false; web.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                web.translationX = -2000f
                parent.addView(web, ViewGroup.LayoutParams(1600, 2400))
                web.measure(View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
                web.layout(0, 0, 1600, 2400)
                val loader = assetLoader(activity)
                web.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = loader.shouldInterceptRequest(request.url) ?: blockedResponse()
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                    override fun onPageFinished(view: WebView, url: String) {
                        if (url == ASSET_URL && continuation.isActive) continuation.resume(web)
                    }
                }
                web.loadUrl(ASSET_URL)
            }
        }
    }
    suspend fun render(latex: String, display: Boolean, size: Float): EquationPicture? = withContext(Dispatchers.Main.immediate) {
        val web = webView()
        withTimeout(20_000) {
            val block = if (display) JSONObject().put("type", "equation").put("latex", latex) else
                JSONObject().put("type", "paragraph").put("tokens", org.json.JSONArray().put(JSONObject().put("math", true).put("text", latex)))
            evaluate(web, """
                (() => {
                window.mathCapture = null;
                document.body.style.cssText = 'margin:0;padding:4px;background:white;';
                const root = document.getElementById('document');
                root.style.cssText = 'max-width:none;width:1500px;font-size:${size * 3}px;line-height:1.2;color:#182238;';
                window.renderNote([$block]);
                root.querySelectorAll('p,.equation,.katex-display').forEach(el => {el.style.margin='0';el.style.padding='0';el.style.overflow='visible';});
                document.fonts.ready.then(() => {
                    const math = root.querySelector('.katex');
                    if (!math || root.querySelector('.math-error')) { window.mathCapture = {invalid:true}; return; }
                    let box = math.getBoundingClientRect();
                    const factor = Math.min(1, 1480 / box.width, 2200 / box.height);
                    if (factor < 1) root.style.fontSize = '${size * 3}px'.replace(/[0-9.]+/, String(${size * 3} * factor));
                    const marker = document.createElement('span');marker.style.cssText='display:inline-block;width:0;height:0;vertical-align:baseline;';math.after(marker);
                    box = math.getBoundingClientRect();
                    window.mathCapture = {x:box.left,y:box.top,w:box.width,h:box.height,baseline:marker.getBoundingClientRect().top-box.top};
                }); return true;
                })()
            """.trimIndent())
            var info: JSONObject?
            do {
                delay(25)
                val raw = evaluate(web, "JSON.stringify(window.mathCapture)")
                val decoded = org.json.JSONTokener(raw).nextValue()
                info = (decoded as? String)?.takeIf { it != "null" }?.let(::JSONObject)
            } while (info == null)
            if (info.optBoolean("invalid")) return@withTimeout null
            suspendCancellableCoroutine<Unit> { continuation ->
                web.postVisualStateCallback(System.nanoTime(), object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) { if (continuation.isActive) continuation.resume(Unit) }
                })
            }
            val w = ceil(info.getDouble("w")).toInt().coerceIn(1, 1500)
            val h = ceil(info.getDouble("h")).toInt().coerceIn(1, 2250)
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap); canvas.drawColor(Color.WHITE)
            canvas.translate(-info.getDouble("x").toFloat(), -info.getDouble("y").toFloat())
            web.draw(canvas)
            EquationPicture(bitmap, info.getDouble("baseline").toFloat())
        }
    }
    private suspend fun evaluate(web: WebView, script: String): String = suspendCancellableCoroutine { continuation ->
        web.evaluateJavascript(script) { if (continuation.isActive) continuation.resume(it) }
    }
    fun close() { view?.let { (it.parent as? ViewGroup)?.removeView(it); it.stopLoading(); it.destroy() }; view = null }
}
