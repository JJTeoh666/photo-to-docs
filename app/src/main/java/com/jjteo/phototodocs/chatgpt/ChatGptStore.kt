package com.jjteo.phototodocs.chatgpt

import android.content.Context
import com.jjteo.phototodocs.data.KeystoreFile
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Secret records never cross into Compose state, saved notes, diagnostics, or browser storage. */
internal data class ChatGptProfile(
    val id: String,
    val clientId: String,
    val subject: String = "",
    val email: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val idToken: String = "",
    val scopes: Set<String> = emptySet(),
    val expiresAt: Long = 0,
    val earliestRefreshAt: Long = 0,
    val model: String? = null,
    val verifiedAt: Long? = null,
) {
    val connected: Boolean get() = accessToken.isNotBlank()
    val planEnabled: Boolean get() = ChatGptProtocol.PLAN_SCOPE in scopes
    val label: String get() = "${email.ifBlank { "ChatGPT account" }} · ${id.takeLast(6)}"
    override fun toString() = "ChatGptProfile([protected])"
    fun toJson() = JSONObject().put("id", id).put("client_id", clientId).put("subject", subject).put("email", email)
        .put("access_token", accessToken).put("refresh_token", refreshToken).put("id_token", idToken)
        .put("scopes", JSONArray(scopes.toList())).put("expires_at", expiresAt).put("earliest_refresh_at", earliestRefreshAt)
        .put("model", model ?: JSONObject.NULL).put("verified_at", verifiedAt ?: JSONObject.NULL)
    companion object {
        fun parse(json: JSONObject) = ChatGptProfile(
            id = json.getString("id"), clientId = json.getString("client_id"), subject = json.optString("subject"), email = json.optString("email"),
            accessToken = json.optString("access_token"), refreshToken = json.optString("refresh_token"), idToken = json.optString("id_token"),
            scopes = json.optJSONArray("scopes")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } ?: emptySet(),
            expiresAt = json.optLong("expires_at"), earliestRefreshAt = json.optLong("earliest_refresh_at"),
            model = if (json.isNull("model")) null else json.optString("model").takeIf { it.isNotBlank() },
            verifiedAt = if (json.isNull("verified_at")) null else json.optLong("verified_at").takeIf { it > 0 },
        )
    }
}

internal data class ChatGptSaved(val host: String, val selected: String?, val profiles: List<ChatGptProfile>) {
    override fun toString() = "ChatGptSaved([protected])"
}

internal interface ChatGptVault {
    fun read(): ChatGptSaved
    fun write(saved: ChatGptSaved)
}

internal class ChatGptStore(context: Context, namespace: String = "") : ChatGptVault {
    init { require(namespace.matches(Regex("[A-Za-z0-9_-]{0,80}"))) }
    private val suffix = if (namespace.isEmpty()) "" else "-$namespace"
    // Same file, alias and byte layout as before the shared helper, so saved sign-ins keep working.
    private val file = KeystoreFile(File(context.noBackupFilesDir, "chatgpt/connection$suffix.enc"), "phototodocs-chatgpt-v1$suffix",
        tooLarge = "Saved ChatGPT connections are too large.", invalid = "Saved ChatGPT connection format is invalid.")
    override fun read(): ChatGptSaved {
        if (!file.exists) return ChatGptSaved("urn:uuid:${UUID.randomUUID()}", null, emptyList()).also(::write)
        val json = file.read()
        val profiles = json.getJSONArray("profiles")
        return ChatGptSaved(json.getString("host"), if (json.isNull("selected")) null else json.optString("selected"),
            (0 until profiles.length()).map { ChatGptProfile.parse(profiles.getJSONObject(it)) })
    }
    override fun write(saved: ChatGptSaved) {
        file.write(JSONObject().put("host", saved.host).put("selected", saved.selected ?: JSONObject.NULL)
            .put("profiles", JSONArray(saved.profiles.map { it.toJson() })))
    }
}
