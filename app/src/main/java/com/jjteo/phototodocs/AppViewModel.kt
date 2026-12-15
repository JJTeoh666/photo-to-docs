package com.jjteo.phototodocs

import androidx.core.net.toUri
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.jjteo.phototodocs.ai.LocalAi
import com.jjteo.phototodocs.ai.AiProvider
import com.jjteo.phototodocs.ai.DocumentAi
import com.jjteo.phototodocs.ai.AiDocumentText
import com.jjteo.phototodocs.ai.ModelStatus
import com.jjteo.phototodocs.ai.FormulaOcr
import com.jjteo.phototodocs.ai.MixedOcr
import com.jjteo.phototodocs.ai.OcrPreferences
import com.jjteo.phototodocs.ai.needsBackgroundLaunchHint
import com.jjteo.phototodocs.ai.OfflineOcrManifest
import com.jjteo.phototodocs.ai.OfflineOcrStatus
import com.jjteo.phototodocs.ai.OcrDraftTarget
import com.jjteo.phototodocs.ai.OcrJobState
import com.jjteo.phototodocs.ai.OcrQueueRules
import com.jjteo.phototodocs.ai.OcrReadyDraft
import com.jjteo.phototodocs.ai.MixedOcrDraft
import com.jjteo.phototodocs.ai.FormulaRegion
import com.jjteo.phototodocs.ai.OcrRect
import com.jjteo.phototodocs.ai.OcrTidy
import com.jjteo.phototodocs.ai.OcrTrace
import com.jjteo.phototodocs.ai.span
import com.jjteo.phototodocs.ai.ModelCatalog
import com.jjteo.phototodocs.chatgpt.ChatGptAi
import com.jjteo.phototodocs.chatgpt.ChatGptConnection
import com.jjteo.phototodocs.gemini.GeminiAi
import com.jjteo.phototodocs.gemini.GeminiConnection
import com.jjteo.phototodocs.gemini.GeminiProtocol
import com.jjteo.phototodocs.gemini.GeminiUiState
import com.jjteo.phototodocs.chatgpt.ChatGptUiState
import com.jjteo.phototodocs.data.*
import com.jjteo.phototodocs.documents.ExportImage
import com.jjteo.phototodocs.data.DocumentStore
import com.jjteo.phototodocs.data.AppearancePreferences
import com.jjteo.phototodocs.data.ThemeMode
import com.jjteo.phototodocs.data.NoteDocument
import com.jjteo.phototodocs.data.PhotoFiles
import com.jjteo.phototodocs.data.PhotoPage
import com.jjteo.phototodocs.documents.DocumentExporter
import com.jjteo.phototodocs.documents.convertEquations
import com.jjteo.phototodocs.documents.printPdf
import com.jjteo.phototodocs.documents.PdfFileExporter
import com.jjteo.phototodocs.documents.shareDocument
import com.jjteo.phototodocs.updates.AppUpdates
import com.jjteo.phototodocs.updates.AppVersion
import com.jjteo.phototodocs.updates.GitHubUpdates
import com.jjteo.phototodocs.updates.UpdateStatus
import com.jjteo.phototodocs.updates.UpdateUiState
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

typealias EditProposal = com.jjteo.phototodocs.data.EditProposal

/** The label of an accepted offline page transcription. */
private const val MIXED_LABEL = "Offline mixed-page transcription"

enum class ExportFormat(val extension: String, val mime: String) {
    LATEX("tex", "application/x-tex"),
    LATEX_BUNDLE("zip", "application/zip"),
    WORD("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
}

/**
 * How the primary Transcribe button on a page reads it (plan.md Phase 3, item 5). The last mode chosen is remembered;
 * the others are in the page's More menu.
 */
enum class TranscribeMode(val label: String, val detail: String) {
    OFFLINE("Transcribe", "Text + formulas · offline"),
    AI("Transcribe with AI", "AI text + math"),
    BASIC("Transcribe basic text", "Basic text · printed words only"),
    FORMULA("Read formula", "Formula → LaTeX · one cropped equation");

    companion object { fun parse(name: String?): TranscribeMode = entries.firstOrNull { it.name == name } ?: OFFLINE }
}

/** The inline "Set up offline reading" question shown at first use (plan.md Phase 3, item 2). */
data class OcrSetupPrompt(val noteId: String, val pageIds: List<String>, val bytes: Long, val formulaOnly: Boolean = false, val afterScan: Boolean = false)

/** Pages of an offline run of several pages: [index] (from 1) of [total]. */
data class OcrQueueProgress(val index: Int, val total: Int)

/** Offline reading in the background (plan.md Phase 3b): page [index] of [total] and its current step. */
data class OcrReadingStatus(val index: Int, val total: Int, val stage: String)

data class AppUiState(
    val documents: List<NoteDocument> = emptyList(),
    val current: NoteDocument? = null,
    val loading: Boolean = true,
    val busy: Boolean = false,
    val busyLabel: String = "",
    val partial: String = "",
    val proposal: EditProposal? = null,
    val error: String? = null,
    val model: ModelStatus = ModelStatus(),
    /** The offline OCR packs, their downloads and the offline OCR settings. */
    val offlineOcr: OfflineOcrStatus = OfflineOcrStatus(),
    val transcribeMode: TranscribeMode = TranscribeMode.OFFLINE,
    val ocrSetup: OcrSetupPrompt? = null,
    /** Pages waiting for the offline pack download to finish, then read by themselves (saved across restarts). */
    val ocrWaitingPages: Int = 0,
    /** The open review's place in a run of several pages. */
    val ocrQueue: OcrQueueProgress? = null,
    /** Pages being read offline in the background service; the note stays editable meanwhile. */
    val ocrReading: OcrReadingStatus? = null,
    /** Ask once for notification permission (Android 13+), after the first offline transcription is accepted. */
    val askNotifications: Boolean = false,
    /** One-time non-blocking Honor/Huawei hint linking to App info for screen-locked reading (plan.md Phase 3b). */
    val showBackgroundHint: Boolean = false,
    val mixedDraft: MixedOcrDraft? = null,
    val mixedText: String = "",
    val mixedRegionsDirty: Boolean = false,
    /** The transcription before the last local-AI tidy, for Undo; cleared by any later edit or rebuild. */
    val mixedTextBeforeTidy: String? = null,
    val mixedNotice: String? = null,
    /** Stage timings of the last offline OCR run, shown in Settings for bug reports; null until a run finishes. */
    val ocrDiagnostics: String? = null,
    val updates: UpdateUiState = UpdateUiState(BuildConfig.VERSION_NAME),
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val aiProvider: AiProvider = AiProvider.LOCAL,
    val chatGpt: ChatGptUiState = ChatGptUiState(),
    val gemini: GeminiUiState = GeminiUiState(),
) {
    /** Tidying an offline transcription always uses the local model, whichever provider is selected. */
    val localTidyReady: Boolean get() = model.installed && !model.loading && !model.downloading
    val aiReady: Boolean get() = when (aiProvider) {
        AiProvider.LOCAL -> model.installed && !model.loading && !model.downloading
        AiProvider.CHATGPT -> chatGpt.ready
        AiProvider.GEMINI -> gemini.ready
    }
    val aiDisclosure: String get() = when (aiProvider) {
        AiProvider.LOCAL -> "Local AI · processed on this phone"
        AiProvider.CHATGPT -> "ChatGPT · submitted photos and text are sent to OpenAI"
        AiProvider.GEMINI -> "Gemini · submitted photos and text are sent to Google"
    }
}

class AppViewModel(application: Application, private val saved: SavedStateHandle) : AndroidViewModel(application) {
    private val app = application
    private val diagramFiles = DiagramFiles(app)
    private var insertionPoint: Int? = null
    private val store = DocumentStore(File(app.filesDir, "documents"))
    private val ai = LocalAi(app)
    /** "Read formula" (one cropped equation) runs here, in front; whole pages go through the background queue. */
    private val formulaOcr = FormulaOcr(app)
    /** The app-wide offline OCR queue, its foreground service and its engine (plan.md Phase 3b). */
    private val ocr = (application as PhotoToDocsApplication).ocr
    private val ocrPack = ocr.pack
    private val ocrPreferences = OcrPreferences(app)
    private val mixedOcr: MixedOcr = ocr.mixedOcr
    private var packJob: Job? = null
    /** Formula → LaTeX waiting for the pack download (pages wait in the saved queue instead). */
    private var pendingFormula: OcrSetupPrompt? = null
    /** When the user last started a pack download (or this screen started); early state updates may say "not running". */
    private var packRequestedAt = android.os.SystemClock.elapsedRealtime()
    /** The read page shown in the review, as saved by the queue. */
    private var reviewing: OcrReadyDraft? = null
    private var loadingReview = false
    /** Pages of the current note reviewed since its queue was last empty, for "page i of n". */
    private var reviewedInRun = 0
    /** A note to open once the library is loaded (from the offline reading notification). */
    private var pendingOpenId: String? = null
    private val ocrDiagnosticsFile = File(app.filesDir, "ocr-last-run.txt")
    private val chatGpt = ChatGptConnection.get(app)
    private val cloudAi = ChatGptAi(chatGpt)
    private val gemini = GeminiConnection.get(app)
    private val geminiAi = GeminiAi(gemini)
    private val aiPreferences = app.getSharedPreferences("ai-provider", android.content.Context.MODE_PRIVATE)
    private val appearance = AppearancePreferences(app)
    private val _state = MutableStateFlow(AppUiState(themeMode = appearance.read(), transcribeMode = TranscribeMode.parse(ocrPreferences.lastMode),
        aiProvider = aiPreferences.getString("provider", null).let { saved -> AiProvider.entries.find { it.name == saved } } ?: AiProvider.LOCAL))
    val state = _state.asStateFlow()
    private val saveQueue = Channel<NoteDocument>(Channel.UNLIMITED)
    // Outlives activity/ViewModel teardown long enough to drain accepted edits to disk.
    private val persistence = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diskMutex = Mutex()
    private val photoMutex = Mutex()
    private val deleted = mutableSetOf<String>()
    private val undoHistory = mutableMapOf<String, ArrayDeque<String>>()
    private var task: Job? = null
    private var modelJob: Job? = null
    private var updateJob: Job? = null
    private val appUpdates = AppUpdates(app, viewModelScope)
    private var chatJob: Job? = null
    @Volatile private var taskSerial = 0L
    private var pendingImports = 0

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val saved = runCatching { ocrDiagnosticsFile.takeIf { it.isFile }?.readText(Charsets.UTF_8) }.getOrNull()
            if (!saved.isNullOrBlank()) _state.update { if (it.ocrDiagnostics == null) it.copy(ocrDiagnostics = saved) else it }
        }
        // The queue frees the local model's memory before each page, waiting for a running local-AI request first.
        ocr.beforePage = { ai.unloadEngine() }
        viewModelScope.launch {
            ocrPack.state.collect { value ->
                _state.update { it.copy(offlineOcr = value) }
                checkWaitingPages()
                startPendingFormula()
            }
        }
        viewModelScope.launch {
            ocr.state.collect { queue ->
                val reading = if (queue.reading != null || queue.queued > 0) {
                    val total = queue.runTotal.coerceAtLeast(1)
                    OcrReadingStatus((queue.readInRun + 1).coerceAtMost(total), total, queue.stage.ifBlank { "Waiting to start…" })
                } else null
                _state.update { current ->
                    val showHint = current.showBackgroundHint ||
                        (reading != null && needsBackgroundLaunchHint() && !ocrPreferences.backgroundHintDismissed)
                    current.copy(
                        ocrReading = reading,
                        ocrWaitingPages = queue.waiting + (if (pendingFormula != null) 1 else 0),
                        showBackgroundHint = showHint,
                    )
                }
                checkWaitingPages()
                showNextReview()
            }
        }
        viewModelScope.launch { ocr.diagnostics.collect { text -> if (text != null) _state.update { it.copy(ocrDiagnostics = text) } } }
        viewModelScope.launch { appUpdates.state.collect { value -> _state.update { it.copy(updates = value) } } }
        viewModelScope.launch { chatGpt.state.collect { value -> _state.update { it.copy(chatGpt = value) } } }
        viewModelScope.launch {
            try { chatGpt.initialize() }
            catch (_: CancellationException) { }
            catch (e: Exception) { chatGpt.reportFailure(e) }
        }
        viewModelScope.launch { gemini.state.collect { value -> _state.update { it.copy(gemini = value) } } }
        viewModelScope.launch {
            try { gemini.initialize() }
            catch (_: CancellationException) { }
            catch (e: Exception) { gemini.reportFailure(e) }
        }
        viewModelScope.launch {
            ai.state.collect { model -> _state.update { it.copy(model = model) } }
        }
        viewModelScope.launch {
            try {
                val notes = withContext(Dispatchers.IO) { store.load().also { diagramFiles.cleanUncommitted(it) } }
                val currentId: String? = saved["documentId"]
                _state.update { it.copy(documents = notes, current = notes.find { note -> note.id == currentId }, loading = false,
                    error = if (store.loadErrors.isNotEmpty()) "Some saved notes could not be read. Their files have been kept for recovery." else null) }
                pendingOpenId?.let { id -> pendingOpenId = null; openDocument(id) }
                showNextReview()
            } catch (e: Exception) { notifyError("Could not read the library: ${e.message}"); _state.update { it.copy(loading = false) } }
        }
        persistence.launch {
            try {
            for (first in saveQueue) {
                val latest = linkedMapOf(first.id to first)
                while (true) {
                    val next = saveQueue.tryReceive().getOrNull() ?: break
                    latest[next.id] = next
                }
                for (note in latest.values) {
                    try { diskMutex.withLock { if (note.id !in deleted) store.save(note) } }
                    catch (e: Exception) { notifyError("Autosave failed: ${e.message}. Keep this note open and retry after freeing storage.") }
                }
            }
            } finally { persistence.cancel() }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        if (_state.value.themeMode == mode) return
        appearance.write(mode)
        _state.update { it.copy(themeMode = mode) }
    }

    fun setAiProvider(provider: AiProvider) {
        if (_state.value.aiProvider == provider) return
        cancelTask()
        aiPreferences.edit().putString("provider", provider.name).apply()
        _state.update { it.copy(aiProvider = provider, proposal = null) }
        if (provider != AiProvider.LOCAL) viewModelScope.launch {
            try { ai.unloadEngine() } catch (_: CancellationException) { } catch (_: Exception) { notifyError("Local AI could not release its engine. Restart the app to free its memory.") }
        }
    }
    private fun activeAi(): DocumentAi = when (_state.value.aiProvider) {
        AiProvider.LOCAL -> ai
        AiProvider.CHATGPT -> cloudAi
        AiProvider.GEMINI -> geminiAi
    }
    private fun requireAi(): Boolean {
        if (_state.value.aiReady) return true
        notifyError(when (_state.value.aiProvider) {
            AiProvider.LOCAL -> "Download or import the local model in Local AI setup first. Basic printed-text extraction is available immediately."
            AiProvider.CHATGPT -> "Connect ChatGPT, enable plan use, and choose a model in Settings first."
            AiProvider.GEMINI -> "Add a Gemini API key and choose a model in Settings first."
        })
        return false
    }
    private fun chatAction(block: suspend () -> Unit) {
        if (chatJob?.isCompleted == false) return
        chatGpt.setWorking(true)
        chatJob = viewModelScope.launch {
            try { chatGpt.initialize(); block() }
            catch (_: CancellationException) { chatGpt.cancelled() }
            catch (e: Exception) { if (currentCoroutineContext().isActive) chatGpt.reportFailure(e) else chatGpt.cancelled() }
            finally { chatGpt.setWorking(false) }
        }
    }
    fun signInChatGpt(addAccount: Boolean = false) {
        cancelTask()
        _state.update { it.copy(proposal = null) }
        chatAction {
            val id = if (addAccount) null else _state.value.chatGpt.selectedId
            chatGpt.signIn(id) { url ->
                app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
    fun cancelChatGpt() { chatJob?.cancel(); chatGpt.cancelSignIn() }
    fun loadChatGptModels() = chatAction { chatGpt.loadModels() }
    fun selectChatGptAccount(id: String) { cancelTask(); _state.update { it.copy(proposal = null) }; chatAction { chatGpt.selectAccount(id) } }
    fun selectChatGptModel(slug: String) { cancelTask(); _state.update { it.copy(proposal = null) }; chatAction { chatGpt.selectModel(slug) } }
    fun testChatGpt() = chatAction { chatGpt.testConnection() }
    fun disconnectChatGpt() { cancelTask(); _state.update { it.copy(proposal = null) }; chatAction { chatGpt.disconnect() } }
    private var geminiJob: Job? = null
    private fun geminiAction(block: suspend () -> Unit) {
        if (geminiJob?.isCompleted == false) return
        gemini.setWorking(true)
        geminiJob = viewModelScope.launch {
            try { gemini.initialize(); block() }
            catch (_: CancellationException) { gemini.cancelled() }
            catch (e: Exception) { if (currentCoroutineContext().isActive) gemini.reportFailure(e) else gemini.cancelled() }
            finally { gemini.setWorking(false) }
        }
    }
    /** The key is passed straight to the connection, which checks and encrypts it; it is never kept in UI state. */
    fun saveGeminiKey(key: String) { cancelTask(); _state.update { it.copy(proposal = null) }; geminiAction { gemini.saveKey(key) } }
    fun loadGeminiModels() = geminiAction { gemini.loadModels() }
    fun selectGeminiModel(id: String) { cancelTask(); _state.update { it.copy(proposal = null) }; geminiAction { gemini.selectModel(id) } }
    fun testGemini() = geminiAction { gemini.testConnection() }
    fun removeGeminiKey() { cancelTask(); _state.update { it.copy(proposal = null) }; geminiAction { gemini.removeKey() } }
    fun cancelGemini() { geminiJob?.cancel() }
    fun openGeminiKeyPage() {
        try { app.startActivity(Intent(Intent.ACTION_VIEW, GeminiProtocol.KEY_PAGE.toUri()).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { notifyError("Open aistudio.google.com/apikey in your browser to create a Gemini API key.") }
    }
    fun manageChatGptUsage() {
        try { app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://chatgpt.com/settings/usage")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { notifyError("Open ChatGPT Settings → Usage in your browser to manage app access and usage.") }
    }

    fun createDocument() {
        if (_state.value.busyLabel.startsWith("Saving")) return
        insertionPoint = null
        if (_state.value.loading) return
        if (task?.isActive == true) cancelTask()
        hideMixedDraft()
        val note = NoteDocument()
        saved["documentId"] = note.id
        _state.update { it.copy(documents = listOf(note) + it.documents, current = note, proposal = null) }
        saveQueue.trySend(note)
    }

    fun openDocument(id: String) {
        if (_state.value.busyLabel.startsWith("Saving")) return
        insertionPoint = null
        if (task?.isActive == true) cancelTask()
        val note = _state.value.documents.find { it.id == id } ?: return
        if (_state.value.current?.id != id) hideMixedDraft()
        saved["documentId"] = id
        _state.update { it.copy(current = note, proposal = null) }
        showNextReview()
    }

    /** Opens [id] from the offline reading notification, once the library is loaded. */
    fun openFromNotification(id: String) {
        if (_state.value.loading) pendingOpenId = id else openDocument(id)
    }

    fun closeDocument() {
        if (_state.value.busyLabel.startsWith("Saving")) return
        if (task?.isActive == true) cancelTask()
        hideMixedDraft()
        saved["documentId"] = null
        _state.update { it.copy(current = null, proposal = null) }
    }

    private fun change(id: String, transform: (NoteDocument) -> NoteDocument): NoteDocument? {
        val before = _state.value.documents.find { it.id == id } ?: return null
        val after = transform(before).copy(revision = before.revision + 1, updatedAt = System.currentTimeMillis())
        _state.update { state -> state.copy(documents = state.documents.map { if (it.id == id) after else it }.sortedByDescending { it.updatedAt },
            current = if (state.current?.id == id) after else state.current) }
        saveQueue.trySend(after)
        return after
    }

    fun setDocumentFontSize(points: Int) {
        if (_state.value.busyLabel.startsWith("Saving")) return
        val note = _state.value.current ?: return
        val size = points.coerceIn(10, 18)
        if (size != note.fontSizePt) change(note.id) { it.copy(fontSizePt = size) }
    }

    fun renameDocument(title: String) { if (_state.value.busyLabel.startsWith("Saving")) return; _state.value.current?.let { note -> change(note.id) { it.copy(title = title.take(200)) } } }

    fun updateSource(source: String) {
        if (_state.value.busyLabel.startsWith("Saving")) return
        val before = _state.value.current ?: return
        if (before.source == source) return
        val history = undoHistory.getOrPut(before.id) { ArrayDeque() }
        history.addLast(before.source)
        while (history.size > 80) history.removeFirst()
        change(before.id) { it.copy(source = source) }
    }

    fun undo() {
        if (_state.value.busy) return
        val note = _state.value.current ?: return
        val source = undoHistory[note.id]?.removeLastOrNull() ?: return
        change(note.id) { it.copy(source = source) }
    }

    fun deleteDocument(id: String) {
        if (_state.value.busy) { notifyError("Wait for the current task to finish before deleting a note."); return }
        val note = _state.value.documents.find { it.id == id } ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { diskMutex.withLock { store.delete(id); deleted += id } }
                if (_state.value.current?.id == id) saved["documentId"] = null
                _state.update { it.copy(documents = it.documents.filterNot { note -> note.id == id }, current = it.current?.takeUnless { note -> note.id == id }, proposal = null) }
                undoHistory.remove(id)
                ocr.forgetNote(id)
                withContext(Dispatchers.IO) { diagramFiles.deleteNote(id) }
                withContext(Dispatchers.IO) {
                    // Every imported page has its own UUID. Only remove files in our photo directory.
                    val ids = note.pages.map { it.id }
                    File(app.filesDir, "photos").listFiles().orEmpty().filter { file ->
                        ids.any { pageId -> file.name.startsWith("$pageId-") || file.name == "$pageId.jpg" }
                    }.forEach { it.delete() }
                }
            } catch (e: Exception) { notifyError("Could not delete note: ${e.message}") }
        }
    }

    /**
     * Imports the pages of one Scan, then reads them offline by themselves when auto-OCR is on (plan.md §10 #5).
     * Without the offline pack, the single inline setup question is shown instead; text-only OCR is never run.
     */
    fun importScannedPages(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (_state.value.loading) { notifyError("The library is still loading. Please scan again in a moment."); return }
        if (_state.value.busy && pendingImports == 0) { notifyError("Finish or cancel the current task before adding photos."); return }
        if (_state.value.current == null) createDocument()
        val id = _state.value.current!!.id
        pendingImports++
        _state.update { it.copy(busy = true, busyLabel = "Importing photos…") }
        viewModelScope.launch {
            val added = mutableListOf<String>()
            try {
                for (uri in uris) {
                    try {
                        photoMutex.withLock {
                            val page = withContext(Dispatchers.IO) { PhotoFiles.import(app, uri) }
                            change(id) { it.copy(pages = it.pages + page) }
                            added += page.id
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { notifyError("Could not import photo: ${e.message}") }
                }
            } finally {
                pendingImports--
                if (pendingImports == 0) _state.update { it.copy(busy = false, busyLabel = "") }
            }
            if (added.isNotEmpty() && _state.value.offlineOcr.autoAfterScan && _state.value.current?.id == id && pendingImports == 0) {
                transcribeOffline(added, afterScan = true)
            }
        }
    }

    fun importPhoto(uri: Uri) {
        if (_state.value.loading) { notifyError("The library is still loading. Please choose the photo again in a moment."); return }
        if (_state.value.busy && pendingImports == 0) { notifyError("Finish or cancel the current task before adding photos."); return }
        if (_state.value.current == null) createDocument()
        val id = _state.value.current!!.id
        pendingImports++
        _state.update { it.copy(busy = true, busyLabel = "Importing photos…") }
        viewModelScope.launch {
            try {
                photoMutex.withLock {
                    val page = withContext(Dispatchers.IO) { PhotoFiles.import(app, uri) }
                    change(id) { it.copy(pages = it.pages + page) }
                }
            } catch (e: Exception) { notifyError("Could not import photo: ${e.message}") }
            finally {
                pendingImports--
                if (pendingImports == 0) _state.update { it.copy(busy = false, busyLabel = "") }
            }
        }
    }

    fun rotatePhoto(pageId: String) = modifyPhoto(pageId) { PhotoFiles.rotate(it) }
    fun cropPhoto(pageId: String, left: Float, top: Float, right: Float, bottom: Float) = modifyPhoto(pageId) { PhotoFiles.crop(it, left, top, right, bottom) }

    private fun modifyPhoto(pageId: String, transform: (PhotoPage) -> PhotoPage) {
        val note = _state.value.current ?: return
        val page = note.pages.find { it.id == pageId } ?: return
        runTask("Preparing photo…") {
            val edited = withContext(Dispatchers.IO) { transform(page) }
            val changed = change(note.id) { it.copy(pages = it.pages.map { old -> if (old.id == pageId) edited else old }) }
            if (changed != null) {
                saveAndCleanPhotos(changed, pageId, setOf(edited.path, edited.originalPath), setOf(page.path))
                // A page waiting for or in offline reading is read again from the edited photo; an older draft is dropped.
                ocr.state.value.jobs.find { it.pageId == pageId }?.let { job ->
                    ocr.forgetPage(pageId)
                    if (job.state == OcrJobState.QUEUED || job.state == OcrJobState.WAITING) {
                        ocr.enqueue(note.id, listOf(edited), waitForPack = job.state == OcrJobState.WAITING)
                        ocr.start(fromForeground = true)
                    }
                }
            }
        }
    }

    fun removePhoto(pageId: String) {
        if (_state.value.busy) return
        _state.value.current?.let { note ->
            if (note.pages.none { it.id == pageId }) return
            val changed = change(note.id) { it.copy(pages = it.pages.filterNot { page -> page.id == pageId }) }
            if (changed != null) saveAndCleanPhotos(changed, pageId, emptySet())
            viewModelScope.launch { ocr.forgetPage(pageId) }
        }
    }

    private fun saveAndCleanPhotos(note: NoteDocument, pageId: String, preserve: Set<String>, obsolete: Set<String>? = null) {
        persistence.launch {
            try {
                diskMutex.withLock {
                    if (note.id !in deleted) store.save(note)
                    val folder = File(app.filesDir, "photos").canonicalFile
                    folder.listFiles().orEmpty().filter { file ->
                        file.canonicalFile.parentFile == folder && file.absolutePath !in preserve &&
                            (obsolete == null || file.absolutePath in obsolete) &&
                            (file.name.startsWith("$pageId-") || file.name == "$pageId.jpg")
                    }.forEach { it.delete() }
                }
            } catch (e: Exception) { notifyError("Photo cleanup could not finish: ${e.message}") }
        }
    }

    fun movePhoto(pageId: String, offset: Int) {
        if (_state.value.busy) return
        _state.value.current?.let { note ->
            val pages = note.pages.toMutableList()
            val index = pages.indexOfFirst { it.id == pageId }
            val target = index + offset
            if (index >= 0 && target in pages.indices) {
                val page = pages.removeAt(index); pages.add(target, page)
                change(note.id) { it.copy(pages = pages) }
            }
        }
    }

    fun transcribePage(pageId: String, basicOnly: Boolean = false) {
        val note = _state.value.current ?: return
        val page = note.pages.find { it.id == pageId } ?: return
        transcribe(note, listOf(page), basicOnly)
    }

    // ---- Offline OCR pack (plan.md Phase 3a) ----

    /** Starts or resumes a pack's background download (Settings card). */
    fun downloadOcrPack(packId: String = OfflineOcrManifest.CORE) {
        if (packId == OfflineOcrManifest.CORE) packRequestedAt = android.os.SystemClock.elapsedRealtime()
        ocrPack.download(packId)
    }
    fun cancelOcrDownload(packId: String = OfflineOcrManifest.CORE) {
        ocrPack.cancel(packId)
        if (packId == OfflineOcrManifest.CORE) clearPendingOcr()
    }
    fun removeOcrPack(packId: String = OfflineOcrManifest.CORE) {
        if (_state.value.busy || packJob?.isActive == true) return
        if (_state.value.ocrReading != null) { notifyError("Cancel offline reading before removing its models."); return }
        if (packId == OfflineOcrManifest.CORE) clearPendingOcr()
        packJob = viewModelScope.launch {
            try { ocrPack.remove(packId) }
            catch (_: CancellationException) { }
            catch (e: Exception) { notifyError(e.message ?: "Could not remove the offline OCR models.") }
        }
    }
    fun setLayoutEnabled(enabled: Boolean) = ocrPack.setLayoutEnabled(enabled)
    fun setAutoOcrAfterScan(enabled: Boolean) = ocrPack.setAutoAfterScan(enabled)

    /** The primary Transcribe button: reads [pageId] with the remembered mode. */
    fun transcribeWith(pageId: String, mode: TranscribeMode) {
        if (_state.value.busy) return
        if (mode != _state.value.transcribeMode) {
            ocrPreferences.lastMode = mode.name
            _state.update { it.copy(transcribeMode = mode) }
        }
        when (mode) {
            TranscribeMode.OFFLINE -> transcribeOffline(listOf(pageId))
            TranscribeMode.AI -> transcribePage(pageId, false)
            TranscribeMode.BASIC -> transcribePage(pageId, true)
            TranscribeMode.FORMULA -> transcribeFormula(pageId)
        }
    }

    /** "Transcribe all pages offline". */
    fun transcribeAllOffline() {
        val note = _state.value.current ?: return
        if (note.pages.isEmpty()) { notifyError("Add a photo first."); return }
        transcribeOffline(note.pages.map { it.id })
    }

    /**
     * Reads [pageIds] offline in the background queue (plan.md Phase 3b); each page opens for review when it is read,
     * and the note stays editable meanwhile. When the offline pack is not set up yet, asks once inline (size, Wi-Fi
     * recommended, OK); the pages are saved as waiting and read when the download finishes, also after the app was
     * killed. Never falls back to text-only recognition, which would mangle equations.
     */
    fun transcribeOffline(pageIds: List<String>, afterScan: Boolean = false) {
        val note = _state.value.current ?: return
        val pages = pageIds.distinct().mapNotNull { id -> note.pages.find { it.id == id } }
        if (pages.isEmpty()) return
        val pack = _state.value.offlineOcr
        if (pack.core.usable && pack.ready) {
            viewModelScope.launch { ocr.enqueue(note.id, pages, waitForPack = false); ocr.start(fromForeground = true) }
            return
        }
        val request = OcrSetupPrompt(note.id, pages.map { it.id }, pack.core.missingBytes, afterScan = afterScan)
        // Still moving files from an earlier version, or already downloading: continue when it is done.
        if (!pack.ready || pack.core.active) { waitForPack(request); return }
        _state.update { it.copy(ocrSetup = request) }
    }

    /** OK in the inline setup question: download the pack in the background, then read the pages. */
    fun confirmOcrSetup() {
        val request = _state.value.ocrSetup ?: return
        _state.update { it.copy(ocrSetup = null) }
        packRequestedAt = android.os.SystemClock.elapsedRealtime()
        waitForPack(request)
        ocrPack.download(OfflineOcrManifest.CORE)
    }
    fun dismissOcrSetup() { _state.update { it.copy(ocrSetup = null) }; showNextReview() }

    /** Saves [request]'s pages as waiting for the pack; the queue reads them once it is installed. */
    private fun waitForPack(request: OcrSetupPrompt) {
        if (request.formulaOnly) {
            pendingFormula = request
            _state.update { it.copy(ocrWaitingPages = ocr.state.value.waiting + 1) }
            return
        }
        val note = _state.value.documents.find { it.id == request.noteId } ?: return
        val pages = request.pageIds.mapNotNull { id -> note.pages.find { it.id == id } }
        viewModelScope.launch { ocr.enqueue(note.id, pages, waitForPack = true) }
    }
    private fun clearPendingOcr() {
        pendingFormula = null
        viewModelScope.launch { ocr.dropWaiting() }
    }

    /**
     * The pack download stopped (paused, failed or never started) while pages wait for it: ask again for the open
     * note's pages instead of waiting forever.
     */
    private fun checkWaitingPages() {
        val state = _state.value
        val core = state.offlineOcr.core
        if (!state.offlineOcr.ready || core.usable || core.active || state.ocrSetup != null) return
        val waiting = ocr.state.value.jobs.filter { it.state == OcrJobState.WAITING }
        if (waiting.isEmpty() && pendingFormula == null) return
        if (android.os.SystemClock.elapsedRealtime() - packRequestedAt <= 5_000) return
        val noteId = state.current?.id
        val pages = waiting.filter { it.noteId == noteId }.map { it.pageId }
        val formula = pendingFormula?.takeIf { it.noteId == noteId }
        pendingFormula = null
        viewModelScope.launch { ocr.dropWaiting() }
        val ask = when {
            noteId != null && pages.isNotEmpty() -> OcrSetupPrompt(noteId, pages, core.missingBytes)
            formula != null -> formula.copy(bytes = core.missingBytes)
            else -> null
        }
        if (ask != null) _state.update { it.copy(ocrSetup = ask) }
    }

    /** Starts the Formula → LaTeX that waited for the pack, once it is usable and nothing else is running. */
    private fun startPendingFormula() {
        val request = pendingFormula ?: return
        val state = _state.value
        if (!state.offlineOcr.ready || !state.offlineOcr.core.usable || state.busy || state.mixedDraft != null) return
        pendingFormula = null
        _state.update { it.copy(ocrWaitingPages = ocr.state.value.waiting) }
        if (state.current?.id == request.noteId) transcribeFormula(request.pageIds.first())
    }

    /** Cancel in the reading banner: queued pages are dropped and the page being read stops at once. */
    fun cancelOfflineReading() = ocr.cancelAll()

    /**
     * Opens the next read page of the open note for review, when no other review, suggestion or task is showing.
     * Failed pages are reported once; pages whose photo is gone are dropped.
     */
    private fun showNextReview() {
        val state = _state.value
        val note = state.current ?: return
        if (loadingReview || state.loading || state.mixedDraft != null || state.proposal != null || state.busy || state.ocrSetup != null) return
        val jobs = ocr.state.value.jobs
        val job = OcrQueueRules.reviewable(jobs, note.id)
        if (job == null) {
            if (jobs.none { it.noteId == note.id && it.state != OcrJobState.WAITING }) reviewedInRun = 0
            return
        }
        loadingReview = true
        viewModelScope.launch {
            try {
                if (job.state == OcrJobState.FAILED) {
                    ocr.finishReview(job.pageId, discardPhoto = true)
                    reviewedInRun++
                    notifyError("A page could not be read offline. ${job.error.orEmpty()}".trim())
                    return@launch
                }
                val ready = ocr.readDraft(job.pageId)
                val current = _state.value.current
                if (ready == null || OcrQueueRules.target(current, ready) == OcrDraftTarget.GONE) {
                    ocr.finishReview(job.pageId, discardPhoto = true); return@launch
                }
                val now = _state.value
                if (now.current?.id != job.noteId || now.mixedDraft != null || now.proposal != null || now.busy) return@launch
                reviewing = ready
                val total = reviewedInRun + ocr.state.value.jobs.count { it.noteId == job.noteId && it.state != OcrJobState.WAITING }
                _state.update { it.copy(mixedDraft = ready.draft, mixedText = ready.draft.markdown(), mixedRegionsDirty = false,
                    mixedTextBeforeTidy = null, mixedNotice = null,
                    ocrQueue = if (total > 1) OcrQueueProgress(reviewedInRun + 1, total) else null) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notifyError("Could not open the read page: ${e.message}") }
            finally {
                loadingReview = false
                if (_state.value.mixedDraft == null) showNextReview()
            }
        }
    }

    /** Formula recognition is independent of the local/chat editing provider. */
    fun transcribeFormula(pageId: String) {
        val note = _state.value.current ?: return
        val page = note.pages.find { it.id == pageId } ?: return
        if (!_state.value.offlineOcr.core.usable || !formulaOcr.installed) {
            val pack = _state.value.offlineOcr.core
            val request = OcrSetupPrompt(note.id, listOf(pageId), pack.missingBytes, formulaOnly = true)
            if (pack.active) waitForPack(request) else _state.update { it.copy(ocrSetup = request) }
            return
        }
        // Formula proposals insert only, so edits made while it is read are kept ([EditProposal.rebasedOnto]).
        runTask("Reading formula on this phone…") {
            val generation = taskSerial
            val result = formulaOcr.transcribe(File(page.path)) { partial ->
                _state.update { if (generation == taskSerial) it.copy(partial = partial) else it }
            }
            currentCoroutineContext().ensureActive()
            if (generation != taskSerial) return@runTask
            val position = note.source.length
            val appended = (if (position == 0) "" else "\n\n") + result
            _state.update { it.copy(proposal = EditProposal(note.id, note.revision, "", appended,
                position, position, "Formula OCR • check the equation against the photo", baseSource = note.source)) }
        }
    }

    fun transcribeAll(basicOnly: Boolean = false) {
        val note = _state.value.current ?: return
        if (note.pages.isEmpty()) { notifyError("Add a photo first."); return }
        transcribe(note, note.pages, basicOnly)
    }

    /** Runs [block] with [trace], then keeps its report (also on failure) for Settings and logcat. */
    private suspend fun traced(trace: OcrTrace, block: suspend (OcrTrace) -> Unit) {
        try { block(trace) }
        catch (cancel: CancellationException) { trace.note("result", "cancelled"); throw cancel }
        catch (failure: Throwable) { trace.note("result", "failed: ${failure.message ?: failure.javaClass.simpleName}"); throw failure }
        finally {
            trace.finish()
            val text = trace.toText()
            android.util.Log.i("PhotoToDocsOcr", trace.toJson().toString())
            _state.update { it.copy(ocrDiagnostics = text) }
            persistence.launch { runCatching { ocrDiagnosticsFile.writeText(text, Charsets.UTF_8) } }
        }
    }

    fun updateMixedFormula(region: FormulaRegion) {
        if (_state.value.busy) return
        val draft = _state.value.mixedDraft ?: return
        val before = draft.formulas.find { it.id == region.id } ?: return
        val geometryChanged = before.bounds != region.bounds
        // A moved figure/table box stays an image crop; only the surrounding text needs reading again.
        val next = if (geometryChanged && region.picture) region.copy(latex = null, error = null, keepAsImage = true)
            else if (geometryChanged) region.copy(latex = null, error = "Update recognition for this crop.", keepAsImage = false)
            else region.copy(error = if (region.resolved) null else region.error)
        val updated = draft.copy(formulas = draft.formulas.map { if (it.id == region.id) next else it })
        _state.update { it.copy(mixedDraft = updated, mixedText = updated.markdown(), mixedRegionsDirty = it.mixedRegionsDirty || geometryChanged) }
    }
    fun addMixedFormula() {
        if (_state.value.busy) return
        val draft = _state.value.mixedDraft ?: return
        if (draft.formulas.size >= 100) { notifyError("Use a smaller page crop for more than 100 equations."); return }
        val updated = draft.copy(formulas = draft.formulas + FormulaRegion(bounds = OcrRect(.15f, .4f, .85f, .55f), error = "Adjust this box, then update recognition."))
        _state.update { it.copy(mixedDraft = updated, mixedText = updated.markdown(), mixedRegionsDirty = true) }
    }
    fun removeMixedFormula(id: String) {
        if (_state.value.busy) return
        val draft = _state.value.mixedDraft ?: return
        val updated = draft.copy(formulas = draft.formulas.filterNot { it.id == id })
        _state.update { it.copy(mixedDraft = updated, mixedText = updated.markdown(), mixedRegionsDirty = true) }
    }
    fun retryMixedRecognition() {
        if (_state.value.busy) return
        val draft = _state.value.mixedDraft ?: return
        _state.update { it.copy(mixedRegionsDirty = true, mixedTextBeforeTidy = null, mixedNotice = null) }
        runTask("Updating transcription…") { traced(OcrTrace("Update recognition")) { trace ->
            val generation = taskSerial
            ai.unloadEngine()
            val result = mixedOcr.revise(draft, draft.formulas,
                onProgress = { stage -> _state.update { if (generation == taskSerial) it.copy(busyLabel = stage) else it } },
                onDraft = { partial -> _state.update { if (generation == taskSerial) it.copy(mixedDraft = partial, mixedText = partial.markdown()) else it } },
                trace = trace)
            currentCoroutineContext().ensureActive()
            if (generation == taskSerial) _state.update { it.copy(mixedDraft = result, mixedText = result.markdown(), mixedRegionsDirty = false) }
        } }
    }
    fun updateMixedText(text: String) {
        if (!_state.value.busy) _state.update { it.copy(mixedText = text.take(100_000), mixedTextBeforeTidy = null, mixedNotice = null) }
    }

    /**
     * Joins broken lines and adds headings/lists with the installed local model, text only and in small parts.
     * A part is replaced only when equations, diagram references and nearly all words survive (see [OcrTidy]).
     * The result stays in the editable review; the note changes only after Accept.
     */
    fun tidyMixedText() {
        val state = _state.value
        if (state.busy || state.mixedRegionsDirty || state.mixedDraft == null) return
        val original = state.mixedText
        if (original.isBlank()) return
        if (!state.localTidyReady) { notifyError("Download or import a local model in Settings → Local AI first. Tidying uses it on this phone."); return }
        val label = ModelCatalog.find(state.model.selectedModelId)?.label ?: "local AI"
        runTask("Tidying text with $label…") {
            val generation = taskSerial
            val result = OcrTidy.tidy(original, revise = { part -> ai.revise(part, OcrTidy.INSTRUCTION) { } },
                onProgress = { done, total -> if (generation == taskSerial && done < total)
                    _state.update { it.copy(busyLabel = "Tidying text with $label · part ${done + 1} of $total") } })
            currentCoroutineContext().ensureActive()
            if (generation != taskSerial || _state.value.mixedText != original) return@runTask
            val notice = when {
                result.tidied == 0 -> "Nothing was changed: the local model's suggestions did not keep the text and equations exactly, so the OCR text is kept."
                result.kept == 0 -> "Tidied ${result.tidied} part${if (result.tidied == 1) "" else "s"}. Equations and diagram references are unchanged; check the wording."
                else -> "Tidied ${result.tidied} of ${result.tidied + result.kept} parts. ${result.kept} kept as read because the suggestion changed too much. Check the wording."
            }
            _state.update { it.copy(mixedText = result.text, mixedTextBeforeTidy = if (result.tidied > 0) original else null, mixedNotice = notice) }
        }
    }

    fun undoMixedTidy() {
        val state = _state.value
        val before = state.mixedTextBeforeTidy ?: return
        if (!state.busy) _state.update { it.copy(mixedText = before, mixedTextBeforeTidy = null, mixedNotice = null) }
    }
    fun rejectMixedDraft() {
        if (_state.value.busy) return
        clearMixedDraft(accepted = false)
    }
    /** Closes the review for good: its page leaves the queue, and the next read page (if any) opens. */
    private fun clearMixedDraft(accepted: Boolean) {
        val done = reviewing
        reviewing = null
        _state.update { it.copy(mixedDraft = null, mixedText = "", mixedRegionsDirty = false, mixedTextBeforeTidy = null, mixedNotice = null, ocrQueue = null) }
        if (done != null) {
            reviewedInRun++
            loadingReview = true
            viewModelScope.launch {
                try { ocr.finishReview(done.draft.pageId, discardPhoto = !accepted) }
                finally { loadingReview = false; continueOfflineWork() }
            }
        } else continueOfflineWork()
    }
    /** Hides the review when another note opens; the read page stays saved and opens again with its note. */
    private fun hideMixedDraft() {
        reviewing = null
        _state.update { it.copy(mixedDraft = null, mixedText = "", mixedRegionsDirty = false, mixedTextBeforeTidy = null, mixedNotice = null, ocrQueue = null) }
    }

    /**
     * Adds the reviewed page to the note as it is now (plan.md Phase 3b). Edits made while the page was read are
     * kept: the text goes at the end of the current note. Only the page itself must still be there with its photo.
     */
    fun acceptMixedDraft() {
        val state = _state.value
        if (state.busy || state.mixedRegionsDirty) return
        val draft = state.mixedDraft ?: return
        val ready = reviewing ?: return
        val note = state.current ?: return
        when (OcrQueueRules.target(note, ready.copy(draft = draft))) {
            OcrDraftTarget.GONE -> { notifyError("This page was removed from the note, so its transcription was not added."); clearMixedDraft(false); return }
            OcrDraftTarget.PHOTO_CHANGED -> { notifyError("This page's photo was cropped or rotated after it was read. Transcribe the page again."); clearMixedDraft(false); return }
            OcrDraftTarget.SAME, OcrDraftTarget.UPRIGHT -> Unit
        }
        if (draft.unresolved > 0) { notifyError("Review each unfinished equation: retry it, enter LaTeX or keep its image."); return }
        if (state.mixedText.isBlank()) { notifyError("The transcription is empty. Add text or retry recognition."); return }
        val references = DiagramReferences.ids(state.mixedText).toSet()
        val known = note.diagrams.map { it.id }.toSet() + draft.formulas.filter { it.keepAsImage }.map { it.id }
        if (!known.containsAll(references)) { notifyError("The transcription contains an unknown image reference."); return }
        val candidates = draft.formulas.filter { it.keepAsImage && it.id in references }.map { region ->
            DiagramCandidate(region.id, draft.sourcePath, region.kind, region.bounds.let { CropBounds(it.left, it.top, it.right, it.bottom) })
        }
        var current = note
        val page = note.pages.first { it.id == draft.pageId }
        if (page.path != draft.sourcePath) {
            // The page was read from an upright copy: it becomes the page's working photo, like the Rotate button.
            current = change(note.id) { it.copy(pages = it.pages.map { old -> if (old.id == page.id) old.copy(path = draft.sourcePath) else old }) } ?: return
            saveAndCleanPhotos(current, page.id, setOf(draft.sourcePath, page.originalPath), setOf(page.path))
        }
        val position = current.source.length
        val appended = (if (position == 0) "" else "\n\n") + state.mixedText.trim()
        _state.update { it.copy(proposal = EditProposal(current.id, current.revision, "", appended, position, position,
            MIXED_LABEL, candidates, baseSource = current.source)) }
        acceptProposal()
    }

    /** Once, after the first accepted offline transcription: asks for notifications, which show background reading. */
    private fun maybeAskNotifications() {
        if (android.os.Build.VERSION.SDK_INT < 33 || ocrPreferences.notificationsAsked) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(app, android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED) return
        _state.update { it.copy(askNotifications = true) }
    }
    fun notificationsAsked() {
        ocrPreferences.notificationsAsked = true
        _state.update { it.copy(askNotifications = false) }
    }

    /** Marks the one-time Honor/Huawei background-reading hint as handled so it is not shown again. */
    fun dismissBackgroundHint() {
        ocrPreferences.backgroundHintDismissed = true
        _state.update { it.copy(showBackgroundHint = false) }
    }

    private fun transcribe(note: NoteDocument, pages: List<PhotoPage>, basicOnly: Boolean, diagramsOnly: Boolean = false) {
        if (!basicOnly && !requireAi()) return
        val provider = _state.value.aiProvider
        val engine = activeAi()
        val requestedInsertion = (insertionPoint ?: note.source.length).coerceIn(0, note.source.length)
        runTask(if (basicOnly) "Extracting printed text…" else "${provider.label}: reading text and equations…", if (basicOnly) null else provider) {
            val generation = taskSerial
            val texts = mutableListOf<String>()
            val candidates = mutableListOf<DiagramCandidate>()
            pages.forEachIndexed { index, page ->
                _state.update { it.copy(busyLabel = "Reading page ${index + 1} of ${pages.size}…") }
                val printed = if (basicOnly) (kotlinx.coroutines.withTimeoutOrNull(45_000) { recognize(page) } ?: error("Printed-text recognition took too long. Try a smaller photo.")) else try { kotlinx.coroutines.withTimeoutOrNull(20_000) { recognize(page) }.orEmpty() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { "" }
                val text = if (basicOnly) printed else {
                    // The original stays untouched; vision input is capped to keep memory bounded.
                    val visionFile = withContext(Dispatchers.IO) {
                        val temp = File.createTempFile("vision-", ".jpg", app.cacheDir)
                        val bitmap = PhotoFiles.readBitmap(File(page.path), 1600)
                        try { temp.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 94, it) } }
                        finally { bitmap.recycle() }
                        temp
                    }
                    try {
                        if (engine.supportsDiagramDetection) {
                            val result = engine.transcribeWithDiagrams(visionFile, page.path, printed, diagramsOnly)
                            candidates += result.diagrams
                            result.source
                        } else engine.transcribe(visionFile, printed) { partial -> _state.update { if (generation == taskSerial) it.copy(partial = partial) else it } }
                    } finally { visionFile.delete() }
                }
                require(text.isNotBlank()) { "No readable text found on page ${index + 1}. Try a clearer photo or a tighter crop." }
                texts += text.trim()
            }
            val position = if (diagramsOnly) requestedInsertion else note.source.length
            val separator = if (position == 0) "" else "\n\n"
            val appended = separator + texts.joinToString("\n\n") + if (position < note.source.length) "\n\n" else ""
            val label = if (basicOnly) "Basic text extraction • equations need manual review" else "Photo transcription • check against the original"
            _state.update { it.copy(proposal = EditProposal(note.id, note.revision, "", appended, position, position, label, candidates, baseSource = note.source)) }
        }
    }

    private suspend fun recognize(page: PhotoPage): String = withContext(Dispatchers.IO) {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try { recognizer.process(InputImage.fromFilePath(app, Uri.fromFile(File(page.path)))).await().text }
        finally { recognizer.close() }
    }

    fun requestEdit(instruction: String, start: Int = 0, end: Int = -1, allowDiagramRemoval: Boolean = false) {
        val note = _state.value.current ?: return
        if (instruction.isBlank()) { notifyError("Describe the change you want."); return }
        if (!requireAi()) return
        val actualStart = start.coerceIn(0, note.source.length)
        val actualEnd = (if (end < 0) note.source.length else end).coerceIn(actualStart, note.source.length)
        val oldText = note.source.substring(actualStart, actualEnd)
        if (oldText.isBlank()) { notifyError("Write or transcribe some text first."); return }
        try { AiDocumentText.checkRevisionInput(oldText, instruction.trim()) }
        catch (invalid: IllegalArgumentException) { notifyError(invalid.message ?: "Use a smaller selection or shorter instruction."); return }
        val provider = _state.value.aiProvider
        val engine = activeAi()
        runTask("${provider.label}: preparing your suggestion…", provider) {
            val generation = taskSerial
            val result = engine.revise(oldText, instruction.trim()) { partial -> _state.update { if (generation == taskSerial) it.copy(partial = partial) else it } }
            require(result.isNotBlank()) { "The model returned an empty suggestion. Your note has been preserved." }
            DiagramReferences.checkRevision(oldText, result, note.diagrams.map { it.id }.toSet(), allowDiagramRemoval)
            _state.update { it.copy(proposal = EditProposal(note.id, note.revision, oldText, result, actualStart, actualEnd, instruction.trim())) }
        }
    }

    fun setInsertionPoint(position: Int) { insertionPoint = position }

    fun findDiagrams(pageId: String) {
        if (!activeAi().supportsDiagramDetection) { notifyError("Choose Qwen or ChatGPT in Settings for diagram detection, or select a diagram manually."); return }
        val note = _state.value.current ?: return
        val page = note.pages.find { it.id == pageId } ?: return
        transcribe(note, listOf(page), false, true)
    }

    fun selectDiagram(pageId: String) {
        if (_state.value.busy) return
        val note = _state.value.current ?: return
        val page = note.pages.find { it.id == pageId } ?: return
        val candidate = DiagramCandidate(sourcePath = page.path)
        val point = (insertionPoint ?: note.source.length).coerceIn(0, note.source.length)
        val text = "\n\n" + DiagramReferences.markdown(candidate.id, candidate.caption) + "\n\n"
        _state.update { it.copy(proposal = EditProposal(note.id, note.revision, "", text, point, point,
            "Select the diagram boundary before inserting", listOf(candidate), baseSource = note.source)) }
    }

    fun updateCandidate(candidate: DiagramCandidate) {
        _state.update { state ->
            val proposal = state.proposal ?: return@update state
            val old = proposal.diagrams.find { it.id == candidate.id } ?: return@update state
            state.copy(proposal = proposal.copy(diagrams = proposal.diagrams.map { if (it.id == candidate.id) candidate else it },
                newText = proposal.newText.replace(DiagramReferences.markdown(old.id, old.caption), DiagramReferences.markdown(candidate.id, candidate.caption))))
        }
    }
    fun removeCandidate(id: String) {
        _state.update { state ->
            val p = state.proposal ?: return@update state
            state.copy(proposal = p.copy(diagrams = p.diagrams.filterNot { it.id == id },
                newText = DiagramReferences.pattern.replace(p.newText) { if (it.groupValues[2] == id) "" else it.value }))
        }
    }
    fun addCandidate(pageId: String) {
        val page = _state.value.current?.pages?.find { it.id == pageId } ?: return
        _state.update { state ->
            val p = state.proposal ?: return@update state
            val candidate = DiagramCandidate(sourcePath = page.path)
            state.copy(proposal = p.copy(diagrams = p.diagrams + candidate, newText = p.newText + "\n\n" + DiagramReferences.markdown(candidate.id, candidate.caption)))
        }
    }

    fun acceptProposal() {
        if (_state.value.busy) return
        val note = _state.value.current ?: return
        // Insert-only proposals follow edits made meanwhile; replacing edits keep the strict revision check.
        val proposal = (_state.value.proposal ?: return).let { it.rebasedOnto(note) ?: it }
        val result = proposal.applyTo(note)
        if (result == null) {
            notifyError("The note changed while the suggestion was being prepared. Your edits are safe. Reject this suggestion and run it again.")
            return
        }
        if (proposal.diagrams.isEmpty()) {
            updateSource(result); _state.update { it.copy(proposal = null) }
            if (proposal.label == MIXED_LABEL) { clearMixedDraft(accepted = true); maybeAskNotifications() } else showNextReview()
            return
        }
        runTask("Saving diagrams…") {
            val created = mutableListOf<NoteDiagram>()
            var committed = false
            try {
                withContext(Dispatchers.IO) { proposal.diagrams.forEach { created += diagramFiles.create(note.id, it) } }
                check(proposal.applyTo(_state.value.current ?: error("Reopen this note.")) != null) { "The note changed. Review a new suggestion." }
                val after = note.copy(source = result, diagrams = note.diagrams + created, revision = note.revision + 1, updatedAt = System.currentTimeMillis())
                // Make asset references durable before exposing the accepted result. Do not cancel halfway through commit.
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    diskMutex.withLock { check(note.id !in deleted); store.save(after); committed = true }
                }
                undoHistory.getOrPut(note.id) { ArrayDeque() }.addLast(note.source)
                _state.update { state -> state.copy(documents = state.documents.map { if (it.id == note.id) after else it }.sortedByDescending { it.updatedAt },
                    current = if (state.current?.id == note.id) after else state.current, proposal = null) }
                if (proposal.label == MIXED_LABEL) { clearMixedDraft(accepted = true); maybeAskNotifications() }
            } finally {
                if (!committed) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { created.forEach { diagramFiles.discard(note.id, it) } }
            }
        }
    }
    fun rejectProposal() { if (!_state.value.busy) { _state.update { it.copy(proposal = null) }; showNextReview() } }

    fun removeDiagram(id: String) {
        if (_state.value.busy) return
        val note = _state.value.current ?: return
        updateSource(DiagramReferences.pattern.replace(note.source) { if (it.groupValues[2] == id) "" else it.value })
    }
    fun insertDiagram(id: String) {
        if (_state.value.busy) return
        val note = _state.value.current ?: return
        val diagram = note.diagrams.find { it.id == id } ?: return
        val point = (insertionPoint ?: note.source.length).coerceIn(0, note.source.length)
        updateSource(note.source.replaceRange(point, point, "\n\n" + DiagramReferences.markdown(id, diagram.caption) + "\n\n"))
    }
    fun resizeDiagram(id: String, widthPercent: Int) {
        if (_state.value.busy) return
        val note = _state.value.current ?: return
        val width = widthPercent.coerceIn(20, 100)
        if (note.diagrams.none { it.id == id && it.widthPercent != width }) return
        change(note.id) { it.copy(diagrams = it.diagrams.map { d -> if (d.id == id) d.copy(widthPercent = width) else d }) }
    }

    fun reviseDiagram(id: String, caption: String, bounds: CropBounds) {
        val note = _state.value.current ?: return
        val diagram = note.diagrams.find { it.id == id } ?: return
        runTask("Saving diagram…") {
            var replacement: NoteDiagram? = null
            var committed = false
            try {
                withContext(Dispatchers.IO) { replacement = diagramFiles.create(note.id,
                    DiagramCandidate(id, diagramFiles.file(note.id, diagram.sourceName).path, caption, bounds), diagram.sourceName).copy(widthPercent = diagram.widthPercent) }
                val fresh = _state.value.current ?: error("Reopen the note.")
                check(fresh.id == note.id && fresh.revision == note.revision) { "The note changed. Retry adjusting this diagram." }
                val source = DiagramReferences.pattern.replace(note.source) {
                    if (it.groupValues[2] == id) DiagramReferences.markdown(id, caption) else it.value
                }
                val after = note.copy(source = source, diagrams = note.diagrams.map { if (it.id == id) requireNotNull(replacement) else it },
                    revision = note.revision + 1, updatedAt = System.currentTimeMillis())
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { diskMutex.withLock { store.save(after); committed = true } }
                undoHistory.getOrPut(note.id) { ArrayDeque() }.addLast(note.source)
                _state.update { state -> state.copy(documents = state.documents.map { if (it.id == note.id) after else it }.sortedByDescending { it.updatedAt },
                    current = if (state.current?.id == note.id) after else state.current) }
            } finally {
                if (!committed) replacement?.let { item -> withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { diagramFiles.discard(note.id, item, false) } }
            }
        }
    }

    fun selectLocalModel(id: String) {
        if (_state.value.busy || modelJob?.isActive == true) return
        modelJob = viewModelScope.launch {
            try { ai.selectModel(id) }
            catch (_: CancellationException) { }
            catch (e: Exception) { notifyError(e.message ?: "Could not switch models.") }
        }
    }

    fun downloadModel() {
        if (modelJob?.isActive == true || _state.value.busy) return
        modelJob = viewModelScope.launch {
            try { ai.downloadModel() }
            catch (_: CancellationException) { }
            catch (e: Exception) { notifyError("Model download failed: ${e.message}. You can resume it from Local AI setup.") }
        }
    }

    fun checkForUpdates() {
        appUpdates.check()
    }
    fun downloadUpdate() = appUpdates.download()
    fun cancelUpdateDownload() = appUpdates.cancel()
    fun installUpdate(activity: Activity) = appUpdates.install(activity)
    fun updatesForeground(activity: Activity) = appUpdates.foreground(activity)
    fun updatesBackground() = appUpdates.background()

    fun openUpdatePage() {
        try {
            app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(_state.value.updates.releaseUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) { notifyError("A browser could not be opened. Visit github.com/JJTeoh666/photo-to-docs/releases to download updates.") }
    }
    fun cancelModelDownload() { ai.cancelDownload(); modelJob?.cancel() }
    fun deleteModel() {
        if (_state.value.busy || modelJob?.isActive == true) return
        modelJob = viewModelScope.launch { try { ai.deleteModel() } catch (e: Exception) { notifyError(e.message ?: "Could not remove model.") } }
    }
    fun importModel(uri: Uri) {
        if (_state.value.busy || modelJob?.isActive == true) return
        modelJob = viewModelScope.launch {
            try { ai.importModel(uri) }
            catch (_: CancellationException) { }
            catch (e: Exception) { notifyError("Model import failed: ${e.message}") }
        }
    }

    fun exportPdf(activity: Activity) {
        val note = _state.value.current ?: return
        runTask("Preparing PDF…") { printPdf(activity, note.title, note.source, note.id, note.diagrams, note.fontSizePt) }
    }

    fun sharePdf(activity: Activity) {
        val note = _state.value.current ?: return
        runTask("Preparing PDF to share…") {
            val file = PdfFileExporter.generate(activity, note)
            shareDocument(app, file, "application/pdf", "Share PDF")
        }
    }

    fun export(format: ExportFormat, uri: Uri) {
        val note = _state.value.current ?: return
        runTask("Creating ${format.extension.uppercase()} file…") {
            val bytes = exportBytes(format, note)
            withContext(Dispatchers.IO) {
                app.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes); it.flush() } ?: kotlin.error("The chosen location could not be opened.")
            }
        }
    }

    fun shareExport(format: ExportFormat) {
        val note = _state.value.current ?: return
        val actualFormat = if (format == ExportFormat.LATEX && DiagramReferences.ids(note.source).isNotEmpty()) ExportFormat.LATEX_BUNDLE else format
        runTask("Preparing file to share…") {
            val bytes = exportBytes(actualFormat, note)
            val folder = File(app.cacheDir, "exports").apply { mkdirs() }
            val filename = note.title.replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").trim().take(80).ifBlank { "note" }
            val file = File(folder, "$filename.${actualFormat.extension}")
            withContext(Dispatchers.IO) { file.writeBytes(bytes) }
            shareDocument(app, file, actualFormat.mime, "Share ${actualFormat.extension.uppercase()}")
        }
    }

    private suspend fun exportBytes(format: ExportFormat, note: NoteDocument): ByteArray {
        val equations = if (format == ExportFormat.WORD) convertEquations(app, note.source) else emptyMap()
        val images = withContext(Dispatchers.IO) {
            val used = DiagramReferences.ids(note.source).toSet()
            note.diagrams.filter { it.id in used }.associate { d ->
                val file = diagramFiles.file(note.id, d.imageName)
                check(file.isFile) { "A diagram image is missing. Restore it before exporting." }
                d.id to ExportImage(file.readBytes(), d.width, d.height, d.widthPercent)
            }.also { check(it.keys.containsAll(used)) { "An inserted diagram is missing. Remove or restore its reference before exporting." } }
        }
        return withContext(Dispatchers.Default) {
            when (format) {
                ExportFormat.LATEX -> DocumentExporter.latex(note.title, note.source, fontSizePt = note.fontSizePt).toByteArray(Charsets.UTF_8)
                ExportFormat.LATEX_BUNDLE -> DocumentExporter.latexBundle(note.title, note.source, images, note.fontSizePt)
                ExportFormat.WORD -> DocumentExporter.docx(note.title, note.source, equations, images, note.fontSizePt)
            }
        }
    }

    private fun runTask(label: String, provider: AiProvider? = null, block: suspend () -> Unit) {
        if (_state.value.busy) return
        val generation = ++taskSerial
        _state.update { it.copy(busy = true, busyLabel = label, partial = "", error = null) }
        task = viewModelScope.launch {
            try { block() }
            catch (_: CancellationException) { }
            catch (e: OutOfMemoryError) { if (generation == taskSerial) notifyError("The phone ran out of memory. Close other apps, use a tighter crop, and try again. Manual editing is available.") }
            catch (e: Exception) {
                if (generation == taskSerial) {
                    if (provider == AiProvider.CHATGPT) { chatGpt.reportFailure(e); notifyError(chatGpt.state.value.status) }
                    else if (provider == AiProvider.GEMINI) { gemini.reportFailure(e); notifyError(gemini.state.value.status) }
                    else notifyError(e.message ?: "This task could not be completed.")
                }
            }
            finally {
                if (generation == taskSerial) {
                    _state.update { it.copy(busy = false, busyLabel = "", partial = "") }
                    continueOfflineWork()
                }
            }
        }
    }

    /** After a task or review: the next read page, or a formula that waited for the pack download. */
    private fun continueOfflineWork() {
        val state = _state.value
        if (state.busy || state.mixedDraft != null) return
        showNextReview()
        startPendingFormula()
    }

    /**
     * Cancels the task in front (AI, formula, "Update recognition"). Offline reading in the background queue is not
     * touched: it has its own Cancel. A cancelled "Update recognition" stops its model run through its coroutine.
     */
    fun cancelTask() {
        ++taskSerial
        formulaOcr.cancel()
        ai.cancelGeneration(); task?.cancel(); task = null
        _state.update { it.copy(busy = false, busyLabel = "", partial = "") }
    }
    fun dismissError() { _state.update { it.copy(error = null) } }
    private fun notifyError(message: String) { _state.update { it.copy(error = message) } }

    override fun onCleared() {
        // Pack downloads run in WorkManager and offline reading in OcrService; both continue without this screen.
        ocr.beforePage = null
        packJob?.cancel()
        formulaOcr.cancel(); formulaOcr.close()
        appUpdates.background()
        chatJob?.cancel(); chatGpt.cancelSignIn(); geminiJob?.cancel()
        ai.cancelDownload(); ai.cancelGeneration(); ai.close()
        saveQueue.close()
        super.onCleared()
    }
}

/**
 * The partial review kept when offline OCR stops early: only if some text or an equation was already read, with
 * the reason added as a warning. Null means nothing usable was read, so the failure is shown instead.
 */
internal fun mixedPartialDraft(draft: MixedOcrDraft?, reason: String?): MixedOcrDraft? {
    if (draft == null || (draft.textLines.isEmpty() && draft.formulas.none { it.resolved && !it.picture })) return null
    val warning = "Recognition stopped early${reason?.let { ": $it" } ?: "."} Check the page against the photo; unread parts are missing."
    return draft.copy(warnings = (draft.warnings + warning).distinct())
}
