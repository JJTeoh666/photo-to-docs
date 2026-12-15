package com.jjteo.phototodocs.ai

import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Process memory at one moment; zero means "not measured". */
data class OcrMemorySample(val nativeBytes: Long = 0, val javaBytes: Long = 0, val pssKb: Long = 0)

/** Reads process memory. [full] also reads PSS, which costs a few milliseconds, so it is used only at stage ends. */
fun interface OcrMemoryProbe {
    fun sample(full: Boolean): OcrMemorySample

    companion object {
        val None = OcrMemoryProbe { OcrMemorySample() }
        val Android = OcrMemoryProbe { full ->
            val runtime = Runtime.getRuntime()
            OcrMemorySample(
                nativeBytes = android.os.Debug.getNativeHeapAllocatedSize(),
                javaBytes = runtime.totalMemory() - runtime.freeMemory(),
                pssKb = if (full) android.os.Debug.getPss() else 0,
            )
        }
    }
}

/**
 * Stage timings, counts and memory peaks for one offline OCR run. A span costs two clock reads and a memory sample,
 * so tracing stays on in release builds: it feeds the Settings diagnostics panel and the on-device benchmark.
 * Hot loops (one span per decoded token) pass `detail = false`: they add to the stage totals only, with no timeline
 * entry and no memory sample, and the loop samples memory once per equation instead.
 *
 * Stage names are `group.step` (for example `rec.load`, `rec.run`); [Kind] separates model loading, model runs and
 * other CPU work. Nothing here is sent over the network.
 */
class OcrTrace(
    val label: String = "page",
    private val clock: () -> Long = System::nanoTime,
    private val memory: OcrMemoryProbe = OcrMemoryProbe.Android,
) {
    enum class Kind { LOAD, RUN, CPU }
    data class Span(val stage: String, val kind: Kind, val startMs: Double, val ms: Double)
    data class Total(val stage: String, val kind: Kind, val ms: Double, val calls: Int)

    private val lock = Any()
    private val began = clock()
    private var ended: Long? = null
    private val spans = ArrayList<Span>()
    private val totals = LinkedHashMap<String, Total>()
    private val counts = LinkedHashMap<String, Long>()
    private val notes = LinkedHashMap<String, String>()
    private var peak = OcrMemorySample()
    private val stagePeaks = LinkedHashMap<String, Long>()
    private val items = LinkedHashMap<String, MutableList<Map<String, Any>>>()

    @PublishedApi internal fun now(): Long = clock()

    /** Times [block] as [stage]. Works with suspending code because it is inlined. */
    inline fun <T> measure(stage: String, kind: Kind = Kind.CPU, detail: Boolean = true, block: () -> T): T {
        val start = now()
        try { return block() } finally { record(stage, kind, start, now(), detail) }
    }

    @PublishedApi internal fun record(stage: String, kind: Kind, start: Long, end: Long, detail: Boolean = true) {
        val ms = (end - start) / 1e6
        synchronized(lock) {
            if (detail && spans.size < MAX_SPANS) spans += Span(stage, kind, (start - began) / 1e6, ms)
            val old = totals[stage]
            totals[stage] = Total(stage, kind, (old?.ms ?: 0.0) + ms, (old?.calls ?: 0) + 1)
        }
        if (detail) sampleMemory(full = false, stage = stage)
    }

    /** Adds one record (for example one equation: tokens, time, confidence) to the list [name]; at most [MAX_ITEMS]. */
    fun item(name: String, values: Map<String, Any>) {
        synchronized(lock) { items.getOrPut(name) { ArrayList() }.let { if (it.size < MAX_ITEMS) it += values } }
    }
    fun items(): Map<String, List<Map<String, Any>>> = synchronized(lock) { items.mapValues { it.value.toList() } }

    fun count(name: String, delta: Long = 1) { synchronized(lock) { counts[name] = (counts[name] ?: 0) + delta } }
    fun set(name: String, value: Long) { synchronized(lock) { counts[name] = value } }
    fun max(name: String, value: Long) { synchronized(lock) { counts[name] = kotlin.math.max(counts[name] ?: Long.MIN_VALUE, value) } }
    fun note(name: String, value: String) { synchronized(lock) { notes[name] = value.take(500) } }

    /** Samples memory; with [stage], also the peak native heap of that stage's group (for example `rec`). */
    fun sampleMemory(full: Boolean = false, stage: String? = null) {
        val sample = runCatching { memory.sample(full) }.getOrNull() ?: return
        synchronized(lock) {
            if (stage != null) {
                val group = stage.substringBefore('.')
                stagePeaks[group] = kotlin.math.max(stagePeaks[group] ?: 0L, sample.nativeBytes)
            }
            peak = OcrMemorySample(
                kotlin.math.max(peak.nativeBytes, sample.nativeBytes),
                kotlin.math.max(peak.javaBytes, sample.javaBytes),
                kotlin.math.max(peak.pssKb, sample.pssKb),
            )
        }
    }

    /** Stops the wall clock; later spans are still recorded but the total stays fixed. */
    fun finish() { synchronized(lock) { if (ended == null) ended = clock() } }

    val totalMs: Double get() = synchronized(lock) { ((ended ?: clock()) - began) / 1e6 }
    fun totals(): List<Total> = synchronized(lock) { totals.values.toList() }
    fun counts(): Map<String, Long> = synchronized(lock) { LinkedHashMap(counts) }
    fun notes(): Map<String, String> = synchronized(lock) { LinkedHashMap(notes) }
    fun peakMemory(): OcrMemorySample = synchronized(lock) { peak }
    /** Peak native heap seen while each stage group ran, in first-seen order. */
    fun stagePeakNative(): Map<String, Long> = synchronized(lock) { LinkedHashMap(stagePeaks) }

    /** Totals per stage group (the part before the first dot), in first-seen order. */
    fun groups(): List<Pair<String, Double>> {
        val grouped = LinkedHashMap<String, Double>()
        for (total in totals()) {
            val group = total.stage.substringBefore('.')
            grouped[group] = (grouped[group] ?: 0.0) + total.ms
        }
        return grouped.toList()
    }

    fun kindMs(kind: Kind): Double = totals().filter { it.kind == kind }.sumOf { it.ms }

    fun toJson(): JSONObject = JSONObject().apply {
        put("label", label)
        put("totalMs", round(totalMs))
        put("loadMs", round(kindMs(Kind.LOAD))); put("runMs", round(kindMs(Kind.RUN))); put("cpuMs", round(kindMs(Kind.CPU)))
        put("stages", JSONArray().apply {
            totals().forEach { put(JSONObject().put("stage", it.stage).put("kind", it.kind.name).put("ms", round(it.ms)).put("calls", it.calls)) }
        })
        put("counts", JSONObject().apply { counts().forEach { (key, value) -> put(key, value) } })
        put("notes", JSONObject().apply { notes().forEach { (key, value) -> put(key, value) } })
        val memory = peakMemory()
        put("peakMemory", JSONObject().put("nativeBytes", memory.nativeBytes).put("javaBytes", memory.javaBytes).put("pssKb", memory.pssKb))
        put("stagePeakNativeBytes", JSONObject().apply { stagePeakNative().forEach { (key, value) -> put(key, value) } })
        put("items", JSONObject().apply {
            items().forEach { (name, list) -> put(name, JSONArray().apply { list.forEach { put(JSONObject(it)) } }) }
        })
        put("spans", JSONArray().apply {
            synchronized(lock) { spans.toList() }.forEach {
                put(JSONObject().put("stage", it.stage).put("kind", it.kind.name).put("startMs", round(it.startMs)).put("ms", round(it.ms)))
            }
        })
    }

    /** Short monospace report for the diagnostics panel and bug reports. */
    fun toText(): String = buildString {
        val total = totalMs
        appendLine("Offline OCR · $label")
        appendLine("Total ${ms(total)}")
        notes().forEach { (key, value) -> appendLine("$key: $value") }
        appendLine()
        appendLine(String.format(Locale.US, "%-12s %9s %5s", "Stage", "ms", "share"))
        for ((group, ms) in groups()) {
            appendLine(String.format(Locale.US, "%-12s %9.0f %4.0f%%", group.take(12), ms, if (total > 0) ms * 100 / total else 0.0))
        }
        appendLine()
        appendLine("Model loading ${ms(kindMs(Kind.LOAD))}")
        appendLine("Model runs    ${ms(kindMs(Kind.RUN))}")
        appendLine("Other work    ${ms(kindMs(Kind.CPU))}")
        val memory = peakMemory()
        if (memory != OcrMemorySample()) {
            appendLine()
            appendLine("Peak native heap ${mb(memory.nativeBytes)}")
            appendLine("Peak Java heap   ${mb(memory.javaBytes)}")
            if (memory.pssKb > 0) appendLine("Peak PSS         ${mb(memory.pssKb * 1024)}")
        }
        val counted = counts()
        if (counted.isNotEmpty()) {
            appendLine()
            counted.forEach { (key, value) -> appendLine("$key: $value") }
        }
    }.trimEnd()

    companion object {
        /** Detailed spans kept for the timeline; totals always cover every span. */
        const val MAX_SPANS = 600
        const val MAX_ITEMS = 200
        private fun round(value: Double) = Math.round(value * 10) / 10.0
        private fun ms(value: Double) = if (value >= 10_000) String.format(Locale.US, "%.1f s", value / 1000) else String.format(Locale.US, "%.0f ms", value)
        private fun mb(bytes: Long) = String.format(Locale.US, "%.0f MB", bytes / 1_000_000.0)
    }
}

/** Times [block] when a trace is present; otherwise just runs it. */
inline fun <T> OcrTrace?.span(stage: String, kind: OcrTrace.Kind = OcrTrace.Kind.CPU, detail: Boolean = true, block: () -> T): T =
    if (this == null) block() else measure(stage, kind, detail, block)

/** Records what a finished draft contains, so timings can be compared per line and per equation. */
fun OcrTrace.countDraft(draft: MixedOcrDraft) {
    note("page", "${draft.sourceWidth}×${draft.sourceHeight}")
    set("text lines", draft.textLines.size.toLong())
    set("uncertain lines", draft.textLines.count { it.uncertain }.toLong())
    val equations = draft.formulas.filter { !it.picture }
    set("equations", equations.size.toLong())
    set("inline equations", equations.count { it.inline }.toLong())
    set("unresolved equations", draft.unresolved.toLong())
    set("pictures", draft.formulas.count { it.picture }.toLong())
    if (draft.layout.isNotEmpty()) {
        set("layout blocks", draft.layout.size.toLong())
        set("layout inline formulas", draft.layout.count { it.label == "inline_formula" }.toLong())
        set("layout display formulas", draft.layout.count { it.label == "display_formula" }.toLong())
    }
}
