package com.jjteo.phototodocs.updates

import java.io.File
import java.security.MessageDigest

internal data class ApkIdentity(val packageName: String, val versionName: String, val versionCode: Long,
    val minSdk: Int, val signers: Set<String>)

internal object UpdateValidation {
    fun checksum(text: String): String {
        require(text.length <= 65_536) { "The update checksum file is too large." }
        val pattern = Regex("(?i)^([a-f0-9]{64})[ \\t]+\\*?PhotoToDocs-debug\\.apk[ \\t]*$")
        val matches = text.lineSequence().mapNotNull { pattern.matchEntire(it)?.groupValues?.get(1) }.toList()
        require(matches.size == 1) { "The release has no unique APK checksum. View GitHub releases instead." }
        return matches.single().lowercase()
    }

    fun hash(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32_768)
        while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun identity(apk: ApkIdentity, installed: ApkIdentity, release: AppVersion, sdk: Int) {
        require(apk.packageName == installed.packageName) { "This update belongs to another app." }
        require(apk.signers.isNotEmpty() && apk.signers == installed.signers) { "This update's signature does not match the installed app." }
        require(apk.versionCode > installed.versionCode && AppVersion.parse(apk.versionName) == release &&
            release > (AppVersion.parse(installed.versionName) ?: error("Cannot compare the installed version."))) {
            "This APK is not a newer matching release. Check for updates again."
        }
        require(apk.minSdk <= sdk) { "This update requires a newer Android version." }
    }
}
