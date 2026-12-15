package com.jjteo.phototodocs.ai

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.jjteo.phototodocs.BuildConfig
import com.jjteo.phototodocs.data.PhotoFiles
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in on-device benchmark (plan.md, Phase 0). It reads the photos in the app's external files folder
 * `Android/data/com.jjteo.phototodocs/files/ocr-benchmark/pages`, runs offline OCR the way the app does (import with
 * EXIF orientation, page-orientation check, Text + formulas · offline), and writes one JSON file per page and variant to
 * `ocr-benchmark/results/<run>/`. It uses the models already installed in the app and never changes notes.
 *
 * Variants (`-e ocrBenchmarkVariants app,v3,nolayout`, default `app,v3`):
 * - `app`: today's pipeline (layout model if installed + pix2text-mfd equation boxes).
 * - `v3`: the same page re-read with PP-DocLayoutV3's own inline/display formula boxes instead of pix2text-mfd's,
 *   for the Phase 0 detector decision. Its trace has no detector stage; compare with the `layout.*` and `mfd.*` times of `app`.
 * - `nolayout`: today's pipeline without the layout model (pix2text-mfd only, geometry reading order).
 *
 * Runtime switches for plan.md Phase 1 experiments (defaults are the app's own settings):
 * `-e ocrSessionBudgetMb <n>` warm-session budget (0 = open and close every model, as before Phase 1),
 * `-e ocrXnnpack true`, `-e ocrArena false`, `-e ocrOptimizedCache true` (see [OrtTuning]),
 * `-e ocrThreads <n>` ONNX Runtime intra-op threads, `-e ocrSpinning true|false` intra-op spinning,
 * `-e ocrLayoutClear true|false` whether the layout model closes every warm session first ([OcrSessions]),
 * `-e ocrFormulaBackend pix2text-mfr|pix2text-mfr-kv|pp-formulanet-plus-s`, `-e ocrDumpCrops true` (saves each equation crop as PNG),
 * `-e ocrDetMaxSide <px>` longest side of the text detector's input (1536 by default),
 * `-e ocrStepA false` the Phase 1 behaviour for a control run, `-e ocrStepC false` the Phase 1 text-recognition
 * scan and equation-detector input (serial CTC, bitmap letterbox).
 * They are written to device.json. Each page records the battery temperature and thermal status before and after.
 *
 * Run with tools/ocr_bench/run-phone-benchmark.ps1, or:
 * `adb shell am instrument -w -e ocrBenchmark true -e class com.jjteo.phototodocs.ai.OcrBenchmarkTest com.jjteo.phototodocs.test/androidx.test.runner.AndroidJUnitRunner`
 */
class OcrBenchmarkTest {
    @Test fun benchmarkInstalledOfflineOcr(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("ocrBenchmark") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = File(requireNotNull(context.getExternalFilesDir(null)) { "External app storage is not available." }, "ocr-benchmark")
        val pagesDir = File(args.getString("ocrBenchmarkPages") ?: File(base, "pages").path)
        val limit = args.getString("ocrBenchmarkLimit")?.toIntOrNull() ?: Int.MAX_VALUE
        val pages = pagesDir.listFiles { file -> file.isFile && file.extension.lowercase(Locale.US) in IMAGE_TYPES }
            .orEmpty().sortedBy { it.name }.take(limit)
        assertTrue("Copy benchmark photos to ${pagesDir.path} first.", pages.isNotEmpty())
        val variants = (args.getString("ocrBenchmarkVariants") ?: "app,v3").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        args.getString("ocrSessionBudgetMb")?.toLongOrNull()?.let { OcrSessions.budgetOverride = it * 1_000_000 }
        args.getString("ocrXnnpack")?.let { OrtTuning.xnnpack = it == "true" }
        args.getString("ocrArena")?.let { OrtTuning.arena = it != "false" }
        args.getString("ocrOptimizedCache")?.let { OrtTuning.optimizedCache = it == "true" }
        // ocrStepA=false: the Phase 1 behaviour for a control run (no repetition guard, every unbalanced equation
        // retried wider, the layout model closes every warm session).
        if (args.getString("ocrStepC") == "false") MixedOcr.stepC = false
        if (args.getString("ocrStepA") == "false") {
            FormulaOcr.repetitionGuard = false; MixedOcr.limitRetries = false; OcrSessions.clearForLayoutOverride = true
        }
        args.getString("ocrThreads")?.toIntOrNull()?.let { OrtTuning.maxThreads = it }
        args.getString("ocrDetMaxSide")?.toIntOrNull()?.let { MixedOcr.detMaxSide = it }
        args.getString("ocrSpinning")?.let { OrtTuning.spinning = it == "true" }
        args.getString("ocrLayoutClear")?.let { OcrSessions.clearForLayoutOverride = it == "true" }
        // Sideloaded PP-FormulaNet files are checked against their own manifest (the pinned hashes are not final yet).
        File(context.filesDir, FormulaNetArtifacts.folder).takeIf { File(it, "ppfn-manifest.json").isFile }?.let {
            FormulaNetArtifacts.sideloaded = FormulaNetArtifacts.readManifest(it)
        }
        File(context.filesDir, Pix2TextKvArtifacts.folder).takeIf { File(it, "p2t-manifest.json").isFile }?.let {
            Pix2TextKvArtifacts.sideloaded = Pix2TextKvArtifacts.readManifest(it)
        }
        args.getString("ocrFormulaBackend")?.let { FormulaOcr.backendOverride = requireNotNull(FormulaBackend.byId(it)) { "Unknown formula backend $it" } }
        val run = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val out = File(base, "results/$run").apply { check(mkdirs() || isDirectory) }
        var cropVariant = ""
        if (args.getString("ocrDumpCrops") == "true") {
            val crops = File(out, "crops").apply { check(mkdirs() || isDirectory) }
            MixedOcr.cropSink = { page, index, scale, bitmap ->
                File(crops, "$page.$cropVariant.eq$index${if (scale != 1f) "-wide" else ""}.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            }
        }

        // A phone on battery with its screen off suspends the CPU (a run on 14 Dec 2026 stalled for 30 minutes on its
        // first page, and MagicOS force-releases wake locks), so debug builds show a blank keep-screen-on page.
        val awake = runCatching {
            InstrumentationRegistry.getInstrumentation().startActivitySync(android.content.Intent()
                .setClassName(context, "com.jjteo.phototodocs.BenchmarkAwakeActivity").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }.getOrNull()
        val formula = FormulaOcr(context)
        val models = MixedOcrModels(context)
        val layout = MixedOcrModels(context, LayoutArtifacts.files, name = "Page layout")
        val ocr = MixedOcr(context, formula, models, layout)
        val plain = MixedOcr(context, formula, models, null)
        try {
            assertTrue("Install Mixed-page OCR in the app's Settings first.", models.state.value.installed)
            assertTrue("Install Formula OCR in the app's Settings first.", formula.state.value.installed)
            val layoutInstalled = layout.state.value.installed
            write(File(out, "device.json"), deviceInfo(context, layoutInstalled, variants, pages.size, formula).put("keepAwakeScreen", awake != null))
            for (photo in pages) {
                val id = photo.nameWithoutExtension
                // Import exactly like the app (EXIF upright, at most 2800 px, JPEG 94) into its photo folder; removed below.
                val page = PhotoFiles.import(context, Uri.fromFile(photo))
                val created = mutableSetOf(page.path, page.originalPath)
                try {
                    var target = page
                    var appDraft: MixedOcrDraft? = null
                    if ("app" in variants) {
                        cropVariant = "app"
                        val trace = OcrTrace("app")
                        measured(id, "app", trace, out) {
                            if (layoutInstalled) {
                                val turn = ocr.uprightTurn(File(page.path), trace)
                                if (turn != 0) {
                                    trace.note("turned", "$turn° clockwise")
                                    target = trace.span("orient.rotate") { PhotoFiles.rotate(page, turn) }
                                    created += target.path
                                }
                            }
                            ocr.transcribe(id, File(target.path), trace = trace).also { appDraft = it }
                        }
                    }
                    if ("v3" in variants) {
                        val source = appDraft
                        if (!layoutInstalled || source == null || source.layout.isEmpty()) {
                            write(File(out, "$id.v3.json"), JSONObject().put("page", id).put("variant", "v3")
                                .put("skipped", if (!layoutInstalled) "Page layout models are not installed." else "The app variant did not produce a layout."))
                        } else {
                            cropVariant = "v3"
                            val trace = OcrTrace("v3")
                            measured(id, "v3", trace, out) { ocr.revise(source, layoutFormulaRegions(source), trace = trace) }
                        }
                    }
                    if ("nolayout" in variants) {
                        cropVariant = "nolayout"
                        val trace = OcrTrace("nolayout")
                        measured(id, "nolayout", trace, out) { plain.transcribe(id, File(target.path), trace = trace) }
                    }
                } finally { created.forEach { File(it).delete() } }
            }
        } finally {
            ocr.close(); plain.close(); layout.close(); models.close(); formula.close()
            awake?.finish()
            OcrSessions.evictAll(); OcrSessions.budgetOverride = null
            OrtTuning.xnnpack = false; OrtTuning.arena = true; OrtTuning.optimizedCache = false
            OrtTuning.maxThreads = 4; OrtTuning.spinning = null; OcrSessions.clearForLayoutOverride = null
            FormulaOcr.backendOverride = null; MixedOcr.cropSink = null
            FormulaOcr.repetitionGuard = true; MixedOcr.limitRetries = true; FormulaNetArtifacts.sideloaded = null; Pix2TextKvArtifacts.sideloaded = null
            MixedOcr.detMaxSide = 1536; MixedOcr.stepC = true
        }
        Log.i(TAG, "Benchmark written to ${out.path}")
    }

    /** Runs one variant, recording its draft or error, wall time and trace, then writes `<page>.<variant>.json`. */
    private suspend fun measured(page: String, variant: String, trace: OcrTrace, out: File, block: suspend () -> MixedOcrDraft) {
        val result = JSONObject().put("page", page).put("variant", variant)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        result.put("before", heat(context))
        val began = SystemClock.elapsedRealtime()
        try { result.put("draft", draftJson(block())) }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Throwable) {
            result.put("error", "${failure.javaClass.simpleName}: ${failure.message.orEmpty()}".take(500))
            trace.note("result", "failed")
        }
        trace.finish()
        result.put("wallMs", SystemClock.elapsedRealtime() - began).put("after", heat(context)).put("trace", trace.toJson())
        write(File(out, "$page.$variant.json"), result)
        Log.i(TAG, "$page $variant ms=${result.getLong("wallMs")} error=${result.optString("error", "none")}")
    }

    companion object {
        private const val TAG = "PhotoToDocsBench"
        private val IMAGE_TYPES = setOf("jpg", "jpeg", "png", "webp")

        /** PP-DocLayoutV3's own equation boxes, cleaned like the detector's (overlaps resolved, clipped at figures). */
        internal fun layoutFormulaRegions(draft: MixedOcrDraft): List<FormulaRegion> {
            val pictures = draft.formulas.filter { it.picture }
            val found = draft.layout.filter { it.label == "inline_formula" || it.label == "display_formula" }
                .map { FormulaRegion(bounds = it.bounds, inline = it.label == "inline_formula", score = it.score) }
            val equations = resolveFormulaOverlaps(found).mapNotNull { region ->
                formulaOutsidePictures(region.bounds, pictures.map { it.bounds })?.let { region.copy(bounds = it) }
            }
            return (equations + pictures).sortedWith(compareBy<FormulaRegion> { it.bounds.top }.thenBy { it.bounds.left })
        }

        /** Battery temperature (°C) and the system thermal status, to tell throttled runs apart. */
        private fun heat(context: Context): JSONObject {
            val battery = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val power = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            return JSONObject()
                .put("batteryC", (battery?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0)
                .put("thermalStatus", if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1)
                .put("headroom", if (Build.VERSION.SDK_INT >= 30) power.getThermalHeadroom(0).toDouble().takeIf { it.isFinite() } ?: -1.0 else -1.0)
        }

        private fun rect(r: OcrRect) = JSONArray().put(r.left.toDouble()).put(r.top.toDouble()).put(r.right.toDouble()).put(r.bottom.toDouble())

        private fun draftJson(draft: MixedOcrDraft) = JSONObject()
            .put("markdown", draft.markdown())
            .put("width", draft.sourceWidth).put("height", draft.sourceHeight)
            .put("warnings", JSONArray(draft.warnings))
            .put("textLines", JSONArray().apply {
                draft.textLines.forEach { put(JSONObject().put("text", it.text).put("confidence", it.confidence.toDouble()).put("bounds", rect(it.bounds))) }
            })
            .put("formulas", JSONArray().apply {
                draft.formulas.forEach {
                    put(JSONObject().put("kind", it.kind).put("inline", it.inline).put("score", it.score.toDouble())
                        .put("latex", it.latex ?: JSONObject.NULL).put("error", it.error ?: JSONObject.NULL)
                        .put("keepAsImage", it.keepAsImage).put("bounds", rect(it.bounds)))
                }
            })
            .put("layout", JSONArray().apply {
                draft.layout.forEach { put(JSONObject().put("label", it.label).put("order", it.order).put("score", it.score.toDouble()).put("bounds", rect(it.bounds))) }
            })

        private fun deviceInfo(context: Context, layoutInstalled: Boolean, variants: Set<String>, pages: Int, formula: FormulaOcr): JSONObject {
            val memory = ActivityManager.MemoryInfo().also { (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }
            return JSONObject()
                .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
                .put("soc", if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE)
                .put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
                // The device's CPU and the ABI of the app's native libraries; they differ under ARM translation.
                .put("deviceAbi", Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
                .put("nativeLibraryAbi", File(context.applicationInfo.nativeLibraryDir).name)
                .put("totalRamBytes", memory.totalMem).put("cpuCores", Runtime.getRuntime().availableProcessors())
                .put("ortThreads", OrtTuning.threads).put("app", BuildConfig.VERSION_NAME)
                .put("ortVersion", BuildConfig.ORT_VERSION).put("ortSettings", OrtTuning.signature)
                .put("xnnpack", OrtTuning.xnnpack).put("arena", OrtTuning.arena).put("optimizedCache", OrtTuning.optimizedCache)
                .put("sessionBudgetMb", OcrSessions.budgetBytes / 1_000_000)
                .put("layoutClear", OcrSessions.clearForLayoutOverride ?: OCR_CLEAR_FOR_LAYOUT)
                .put("spinning", OrtTuning.spinning?.toString() ?: "default")
                .put("formulaBackend", formula.backend.id)
                .put("detMaxSide", MixedOcr.detMaxSide).put("stepC", MixedOcr.stepC)
                .put("repetitionGuard", FormulaOcr.repetitionGuard).put("limitRetries", MixedOcr.limitRetries)
                .put("layoutInstalled", layoutInstalled).put("variants", JSONArray(variants.toList())).put("pages", pages)
        }

        private fun write(file: File, json: JSONObject) = file.writeText(json.toString(2), Charsets.UTF_8)
    }
}
