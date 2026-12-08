package com.jjteo.phototodocs.gemini

import android.content.Context
import com.jjteo.phototodocs.data.KeystoreFile
import java.io.File
import org.json.JSONObject

/** The saved key and model choice. Never printed: toString hides the key. */
internal data class GeminiSaved(val apiKey: String = "", val model: String? = null, val verifiedAt: Long? = null) {
    val hasKey: Boolean get() = apiKey.isNotBlank()
    override fun toString() = "GeminiSaved([protected])"
}

internal interface GeminiVault {
    fun read(): GeminiSaved
    fun write(saved: GeminiSaved)
}

/** Encrypted with an Android Keystore key, in no-backup storage, like the ChatGPT sign-in. */
internal class GeminiKeyStore(context: Context, namespace: String = "") : GeminiVault {
    init { require(namespace.matches(Regex("[A-Za-z0-9_-]{0,80}"))) }
    private val suffix = if (namespace.isEmpty()) "" else "-$namespace"
    private val file = KeystoreFile(File(context.noBackupFilesDir, "gemini/key$suffix.enc"), "phototodocs-gemini-v1$suffix",
        tooLarge = "The saved Gemini key is too large.", invalid = "The saved Gemini key could not be read. Remove it and paste it again.")

    override fun read(): GeminiSaved {
        if (!file.exists) return GeminiSaved()
        val json = file.read()
        return GeminiSaved(json.optString("api_key"), if (json.isNull("model")) null else json.optString("model").takeIf { it.isNotBlank() },
            if (json.isNull("verified_at")) null else json.optLong("verified_at").takeIf { it > 0 })
    }

    override fun write(saved: GeminiSaved) {
        if (!saved.hasKey && saved.model == null) { file.delete(); return }
        file.write(JSONObject().put("api_key", saved.apiKey).put("model", saved.model ?: JSONObject.NULL)
            .put("verified_at", saved.verifiedAt ?: JSONObject.NULL))
    }
}
