package com.jjteo.phototodocs.gemini

import android.content.Context
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** Owns the user's Gemini API key and model choice. Only display metadata is exposed by state. */
class GeminiConnection internal constructor(private val store: GeminiVault, private val http: GeminiApi) {
    private constructor(context: Context) : this(GeminiKeyStore(context), GeminiTransport())
    companion object {
        @Volatile private var instance: GeminiConnection? = null
        fun get(context: Context): GeminiConnection = instance ?: synchronized(this) {
            instance ?: GeminiConnection(context.applicationContext).also { instance = it }
        }
    }
    private val mutex = Mutex()
    private var saved: GeminiSaved? = null
    private val _state = MutableStateFlow(GeminiUiState())
    val state = _state.asStateFlow()

    suspend fun initialize() = mutex.withLock {
        if (saved != null) return@withLock
        saved = withContext(Dispatchers.IO) { store.read() }
        publish(if (saved?.hasKey == true) "Key saved on this phone. Load models to choose one." else null)
    }

    private suspend fun persist(value: GeminiSaved) {
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { store.write(value) }
            saved = value
        }
    }

    private fun publish(message: String? = null, models: List<GeminiModel>? = null) {
        val value = saved ?: GeminiSaved()
        val previous = _state.value
        _state.value = previous.copy(
            hasKey = value.hasKey, keyHint = value.apiKey.takeIf { it.length >= 8 }?.takeLast(4),
            model = value.model, verifiedAt = value.verifiedAt,
            models = when {
                !value.hasKey -> emptyList()
                models != null -> models
                else -> previous.models.ifEmpty { listOfNotNull(value.model?.let { GeminiModel(it, it) }) }
            },
            status = message ?: previous.status.takeIf { value.hasKey } ?: GeminiUiState().status,
        )
    }

    /** Checks the key by listing its models, then saves it. A key that fails the check is never stored. */
    suspend fun saveKey(raw: String) {
        val key = GeminiProtocol.checkKey(raw)
        val models = http.models(key)
        if (models.isEmpty()) throw IOException("This key works, but no Gemini text models are available to it. Check the key's project in Google AI Studio.")
        currentCoroutineContext().ensureActive()
        mutex.withLock {
            val previous = saved?.model
            val model = previous?.takeIf { id -> models.any { it.id == id } } ?: GeminiProtocol.defaultModel(models)
            persist(GeminiSaved(key, model, System.currentTimeMillis()))
            publish("Key saved and checked. Using ${name(models, model)}.", models)
        }
    }

    suspend fun loadModels() {
        val key = saved?.apiKey?.takeIf { it.isNotBlank() } ?: throw IOException("Add a Gemini API key first.")
        val models = http.models(key)
        currentCoroutineContext().ensureActive()
        mutex.withLock {
            val current = requireNotNull(saved)
            if (current.apiKey != key) return@withLock
            val model = current.model?.takeIf { id -> models.any { it.id == id } } ?: GeminiProtocol.defaultModel(models)
            if (model != current.model) persist(current.copy(model = model, verifiedAt = null))
            publish(if (models.isEmpty()) "No Gemini text models are available to this key." else "${models.size} models available. Using ${name(models, model)}.", models)
        }
    }

    suspend fun selectModel(id: String) = mutex.withLock {
        require(_state.value.models.any { it.id == id }) { "Choose a model listed for this key." }
        persist(requireNotNull(saved).copy(model = id, verifiedAt = null))
        publish("Model selected. Use Test connection to check it.")
    }

    suspend fun testConnection() {
        complete("Reply briefly to confirm this connection works.", JSONArray().put(GeminiProtocol.textPart("Reply with: Connection works."))) {}
    }

    internal suspend fun complete(instructions: String, parts: JSONArray, onPartial: (String) -> Unit): String {
        val current = saved?.takeIf { it.hasKey } ?: throw IOException("Add a Gemini API key in Settings first.")
        val model = current.model ?: throw IOException("Choose a Gemini model in Settings first.")
        val limit = _state.value.models.find { it.id == model }?.outputTokenLimit ?: 0
        val result = try { http.stream(current.apiKey, model, GeminiProtocol.request(instructions, parts, limit), onPartial) }
            catch (failure: GeminiException) { markUnverified(current, failure); throw failure }
        currentCoroutineContext().ensureActive()
        mutex.withLock {
            val now = saved
            if (now?.apiKey == current.apiKey && now.model == model) {
                persist(now.copy(verifiedAt = System.currentTimeMillis()))
                publish("Connection verified with ${name(_state.value.models, model)}.")
            }
        }
        return result
    }

    /** A rejected key or a missing model stays saved, but is no longer shown as verified. */
    private suspend fun markUnverified(used: GeminiSaved, failure: GeminiException) {
        if (failure.code !in setOf("invalid_key", "leaked_key", "permission", "model_missing")) return
        withContext(NonCancellable) {
            mutex.withLock {
                val now = saved
                if (now?.apiKey == used.apiKey) persist(now.copy(verifiedAt = null))
                publish(failure.message)
            }
        }
    }

    suspend fun removeKey() = mutex.withLock {
        persist(GeminiSaved())
        publish("Key removed from this phone. Delete it in Google AI Studio too if you no longer need it.")
    }

    suspend fun reportFailure(failure: Exception) {
        publish(when (failure) {
            is GeminiException -> failure.message
            is IOException -> failure.message?.take(400) ?: "Gemini could not connect. Check your network and retry."
            is IllegalArgumentException -> failure.message ?: "Check the Gemini settings and try again."
            else -> "The Gemini request could not be completed. Check your key and model, then retry."
        })
    }

    fun setWorking(value: Boolean) { _state.value = _state.value.copy(working = value) }
    fun cancelled() { _state.value = _state.value.copy(working = false, status = "Gemini check cancelled. Your notes are unchanged.") }

    private fun name(models: List<GeminiModel>, id: String?) = models.find { it.id == id }?.name ?: id ?: "no model"
}
