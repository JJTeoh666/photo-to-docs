package com.jjteo.phototodocs.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/**
 * A JSON record encrypted with an AES-GCM key that never leaves the Android Keystore. The file layout is one
 * version byte (1), the 12-byte IV, then the ciphertext; the key alias is bound as associated data. Callers keep
 * the file under noBackupFilesDir so secrets are never copied into cloud backups.
 */
internal class KeystoreFile(
    file: File, private val alias: String,
    private val tooLarge: String = "Saved credentials are too large.",
    private val invalid: String = "Saved credential format is invalid.",
) {
    private val file = AtomicFile(file.apply { parentFile?.mkdirs() })

    val exists: Boolean get() = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    fun read(): JSONObject {
        val bytes = file.openRead().use { input ->
            require(input.available() <= 1_000_000) { tooLarge }
            input.readBytes()
        }
        require(bytes.size > 29 && bytes[0] == 1.toByte()) { invalid }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        cipher.updateAAD(alias.toByteArray(Charsets.UTF_8))
        return JSONObject(String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8))
    }

    fun write(json: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(alias.toByteArray(Charsets.UTF_8))
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8))
        val output = file.startWrite()
        try { output.write(bytes); file.finishWrite(output) }
        catch (failure: Exception) { file.failWrite(output); throw failure }
    }

    /** Removes the file and its backup; the Keystore key stays so a later write needs no new key. */
    fun delete() = file.delete()
}
