package com.jjteo.phototodocs.updates

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class UpdateValidationTest {
    private val installed = ApkIdentity("test.app", "1.4.0", 7, 26, setOf("signer"))
    private val update = installed.copy(versionName = "1.4.1", versionCode = 8)
    private val release = AppVersion(1, 4, 1)

    @Test fun onlyNewerSameSignedCompatibleArchivesAreAccepted() {
        UpdateValidation.identity(update, installed, release, 36)
        for (bad in listOf(update.copy(packageName = "other.app"), update.copy(signers = setOf("foreign")),
            update.copy(signers = emptySet()), update.copy(versionCode = 7), update.copy(versionName = "1.4.2"), update.copy(minSdk = 37))) {
            assertThrows(IllegalArgumentException::class.java) { UpdateValidation.identity(bad, installed, release, 36) }
        }
        assertThrows(IllegalArgumentException::class.java) { UpdateValidation.identity(installed, update, AppVersion(1, 4, 0), 36) }
    }

    @Test fun checksumNamesAreExactAndDuplicatesFail() {
        val hash = "ab".repeat(32)
        assertEquals(hash, UpdateValidation.checksum("${"00".repeat(32)}  PhotoToDocs-source.zip\r\n${hash.uppercase()}  PhotoToDocs-debug.apk\r\n"))
        assertEquals(hash, UpdateValidation.checksum("$hash *PhotoToDocs-debug.apk"))
        listOf("$hash  other.apk", "$hash  ../PhotoToDocs-debug.apk", "bad  PhotoToDocs-debug.apk",
            "$hash  PhotoToDocs-debug.apk\n$hash  PhotoToDocs-debug.apk").forEach {
            assertThrows(IllegalArgumentException::class.java) { UpdateValidation.checksum(it) }
        }
    }

    @Test fun downloadedBytesAreHashedWithoutDependingOnFileName() {
        val file = File.createTempFile("update-hash", ".apk")
        try {
            file.writeText("abc")
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", UpdateValidation.hash(file))
            file.appendText("modified")
            assertNotEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", UpdateValidation.hash(file))
        } finally { file.delete() }
    }
}
