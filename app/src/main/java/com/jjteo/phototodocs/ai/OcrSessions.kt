package com.jjteo.phototodocs.ai

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.jjteo.phototodocs.BuildConfig
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps recently used sessions open so the next page does not load and optimise the same models again (plan.md 1.1),
 * within a byte budget so warm sessions never crowd out the page being read.
 *
 * - [cost] is the model file size, a stand-in for the session's resident weights.
 * - Before a session is opened, idle sessions are closed (least recently used first) until the resident sessions plus
 *   the new one fit the budget. A session that does not fit, or is opened with `keep = false`, is closed after use.
 * - A `keep = false` session (the 130 MB layout model) is never kept. With [clearForTransient] it first closes every
 *   idle session, so it never runs on top of warm ones (small phones); otherwise it closes only enough idle sessions,
 *   least recently used first, for it to fit the budget next to the rest.
 * - A session in use is never closed; [evictAll] closes it when its user releases it.
 */
internal class SessionPool<S : AutoCloseable>(private val clock: () -> Long) {
    private class Entry<S>(val key: String, val session: S, val cost: Long) { var users = 0; var lastUsed = 0L }

    /** A borrowed session; give it back with [release]. */
    class Lease<S> internal constructor(internal val entry: Any, val session: S, val reused: Boolean)

    @Volatile var budgetBytes: Long = 0
    @Volatile var idleMs: Long = 180_000
    @Volatile var clearForTransient: Boolean = true
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry<S>>()

    /** Borrows the cached session for [key], or opens one with [open] (outside the lock). */
    fun acquire(key: String, cost: Long, keep: Boolean, open: () -> S): Lease<S> {
        val closing = mutableListOf<S>()
        synchronized(lock) {
            closing += expired(clock())
            entries[key]?.let { entry ->
                entry.users++; entry.lastUsed = clock()
                closeAll(closing)
                return Lease(entry, entry.session, true)
            }
            closing += trim(if (keep || !clearForTransient) cost else Long.MAX_VALUE / 2)
        }
        closeAll(closing)
        val entry = Entry(key, open(), cost)
        synchronized(lock) {
            entry.users = 1; entry.lastUsed = clock()
            // A second user opening the same key at the same time keeps its copy private; it closes after use.
            if (keep && key !in entries && entries.values.sumOf { it.cost } + cost <= budgetBytes) entries[key] = entry
        }
        return Lease(entry, entry.session, false)
    }

    fun release(lease: Lease<S>) {
        @Suppress("UNCHECKED_CAST") val entry = lease.entry as Entry<S>
        val closing = mutableListOf<S>()
        synchronized(lock) {
            entry.users--; entry.lastUsed = clock()
            if (entries[entry.key] !== entry) { if (entry.users == 0) closing += entry.session }
            else closing += trim(0)
        }
        closeAll(closing)
    }

    /** Closes idle sessions unused for [idleMs]; returns how many were closed. */
    fun evictIdle(): Int {
        val closing = synchronized(lock) { expired(clock()) }
        closeAll(closing)
        return closing.size
    }

    /** Closes every idle session now; sessions in use close when released. */
    fun evictAll() {
        val closing = mutableListOf<S>()
        synchronized(lock) {
            for (entry in entries.values) if (entry.users == 0) closing += entry.session
            entries.clear()
        }
        closeAll(closing)
    }

    fun residentBytes(): Long = synchronized(lock) { entries.values.sumOf { it.cost } }
    fun keys(): Set<String> = synchronized(lock) { entries.keys.toSet() }

    private fun expired(now: Long): List<S> {
        val old = entries.values.filter { it.users == 0 && now - it.lastUsed >= idleMs }
        old.forEach { entries.remove(it.key) }
        return old.map { it.session }
    }

    /** Removes idle entries, oldest first, until the cached sessions plus [extra] fit the budget. */
    private fun trim(extra: Long): List<S> {
        val removed = mutableListOf<S>()
        while (entries.values.sumOf { it.cost } + extra > budgetBytes) {
            val oldest = entries.values.filter { it.users == 0 }.minByOrNull { it.lastUsed } ?: break
            entries.remove(oldest.key)
            removed += oldest.session
        }
        return removed
    }

    private fun closeAll(sessions: List<S>) { sessions.forEach { runCatching { it.close() } } }
}

/**
 * The offline OCR device floor (plan.md §10 #4, decided 15 Dec 2026): 4 GB of RAM. A phone sold with 4 GB reports
 * about 3.5–3.8 GB of total memory (the rest is reserved by the system), so the line is drawn below that. Under it,
 * OCR still runs, but without the warm-session pool and without the layout model.
 */
internal const val OCR_RAM_FLOOR_BYTES = 3_300_000_000L

internal fun ocrBelowRamFloor(totalRamBytes: Long, lowRamDevice: Boolean): Boolean =
    lowRamDevice || totalRamBytes < OCR_RAM_FLOOR_BYTES

/** Device budget for warm OCR sessions: none below the device floor, up to 256 MB of model files from 8 GB of RAM. */
internal fun ocrSessionBudget(totalRamBytes: Long): Long =
    if (totalRamBytes < OCR_RAM_FLOOR_BYTES) 0L
    else ((totalRamBytes - 3_000_000_000L) / 24).coerceIn(0L, 256_000_000L).let { if (it < 32_000_000L) 0L else it }

/**
 * Whether the layout model closes every warm session before it runs. It does on every phone: on the Honor X9d
 * (12 GB, 256 MB budget) keeping the formula sessions warm next to it saved about 0.4 s of loading per page but raised
 * peak native memory from 600 MB to 807 MB (docs/ocr-baseline.md, Step A). Benchmarks can still turn it off.
 */
internal const val OCR_CLEAR_FOR_LAYOUT = true

/**
 * The app's warm ONNX Runtime sessions for offline OCR. Everything is closed after [SessionPool.idleMs] of no use,
 * when the app is hidden or the system is short of memory, and before the local language model loads.
 */
internal object OcrSessions {
    private val pool = SessionPool<OrtSession> { System.nanoTime() / 1_000_000 }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var activity: ActivityManager? = null
    @Volatile private var cacheDirectory: File? = null
    @Volatile private var idleJob: Job? = null
    @Volatile private var configured = false
    /** Benchmarks set a fixed budget (0 turns reuse off); null uses the device budget. */
    @Volatile var budgetOverride: Long? = null
    /** Benchmarks force the layout model's eviction policy; null follows [OCR_CLEAR_FOR_LAYOUT]. */
    @Volatile var clearForLayoutOverride: Boolean? = null
    @Volatile private var deviceBudget = 0L

    fun configure(context: Context) {
        if (configured) return
        synchronized(this) {
            if (configured) return
            val app = context.applicationContext
            val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            activity = manager
            deviceBudget = if (manager.isLowRamDevice) 0 else ocrSessionBudget(ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }.totalMem)
            val cache = File(app.noBackupFilesDir, "ort-optimized")
            cacheDirectory = cache
            // The optimised-model copies are an opt-in experiment (about 190 MB); remove them when it is off.
            if (!OrtTuning.optimizedCache && cache.exists()) scope.launch { cache.deleteRecursively() }
            app.registerComponentCallbacks(object : ComponentCallbacks2 {
                override fun onTrimMemory(level: Int) {
                    // UI hidden (20), background (40) and the older "running low" levels (10, 15) all free the models.
                    @Suppress("DEPRECATION")
                    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) evictAll()
                }
                override fun onConfigurationChanged(newConfig: Configuration) {}
                @Deprecated("Deprecated in Java") override fun onLowMemory() { evictAll() }
            })
            configured = true
        }
    }

    val budgetBytes: Long get() = budgetOverride ?: deviceBudget

    /**
     * Runs [block] with a session for [model] at [file]. A failed load forgets the file's hash check, so the next run
     * verifies it again. Loading time is traced as `<stage>.load`; a reused session is counted instead.
     */
    suspend fun <T> use(
        model: LocalModelSpec, file: File, stage: String, trace: OcrTrace?, keep: Boolean = true,
        memoryArena: Boolean = false, block: suspend (OrtSession) -> T,
    ): T {
        pool.budgetBytes = budgetBytes
        pool.clearForTransient = clearForLayoutOverride ?: OCR_CLEAR_FOR_LAYOUT
        val low = activity?.let { manager -> ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }.lowMemory } == true
        if (low) { evictAll(); trace?.count("sessions dropped for low memory") }
        val settings = OrtTuning.signature(memoryArena)
        val key = "${model.id}|${file.canonicalPath}|${file.length()}|${file.lastModified()}|$settings"
        val lease = pool.acquire(key, model.size, keep && !low) {
            trace.span("$stage.load", OcrTrace.Kind.LOAD) {
                try { open(model, file, trace, memoryArena, settings) }
                catch (failure: Exception) { VerifiedModelFiles.forget(file); throw failure }
            }
        }
        if (lease.reused) trace?.count("sessions reused")
        try { return block(lease.session) } finally {
            pool.release(lease)
            trace?.set("warm sessions MB", pool.residentBytes() / 1_000_000)
            scheduleIdleCheck()
        }
    }

    fun evictAll() { pool.evictAll() }

    private fun scheduleIdleCheck() {
        idleJob?.cancel()
        idleJob = scope.launch { delay(pool.idleMs + 1_000); pool.evictIdle() }
    }

    /**
     * Opens [file], optionally through ONNX Runtime's offline-optimised copy (plan.md 1.5): the first load saves the
     * optimised graph, later loads read it back with optimisation off. The copy is keyed by app, runtime, settings and
     * model hash, and is deleted and rebuilt if it fails to load.
     */
    private fun open(model: LocalModelSpec, file: File, trace: OcrTrace?, memoryArena: Boolean, settings: String): OrtSession {
        val env = OrtEnvironment.getEnvironment()
        val folder = cacheDirectory
        if (!OrtTuning.optimizedCache || folder == null) return OrtTuning.options(memoryArena = memoryArena).use { env.createSession(file.path, it) }
        val name = "${model.id}-${model.sha256.take(16)}-ort${BuildConfig.ORT_VERSION}-$settings-app${BuildConfig.VERSION_CODE}.onnx"
        val cached = File(folder, name)
        if (cached.isFile) {
            try {
                return OrtTuning.options(optimise = false, memoryArena = memoryArena).use { env.createSession(cached.path, it) }.also { trace?.count("optimised models reused") }
            } catch (_: Exception) { cached.delete() }
        }
        check(folder.mkdirs() || folder.isDirectory) { "Could not open the model cache." }
        // Older copies of this model (another runtime, setting or app version) are no longer valid.
        folder.listFiles { old -> old.name.startsWith("${model.id}-") && old.name != name }?.forEach { it.delete() }
        val partial = File(folder, "$name.part")
        val session = OrtTuning.options(memoryArena = memoryArena).use { options ->
            options.setOptimizedModelFilePath(partial.path)
            env.createSession(file.path, options)
        }
        if (!partial.isFile || !partial.renameTo(cached)) partial.delete()
        return session
    }
}
