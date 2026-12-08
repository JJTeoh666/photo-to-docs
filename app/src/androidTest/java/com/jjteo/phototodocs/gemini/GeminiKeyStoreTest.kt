package com.jjteo.phototodocs.gemini

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class GeminiKeyStoreTest {
    @Test fun keyIsEncryptedAtRestSurvivesReopeningAndRemoveDeletesTheFile() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "test-${UUID.randomUUID().toString().take(8)}"
        val file = File(context.noBackupFilesDir, "gemini/key-$namespace.enc")
        val key = "AIzaSyDEVICE-test-key-000000000000wxyz"
        try {
            val store = GeminiKeyStore(context, namespace)
            assertFalse(store.read().hasKey)
            store.write(GeminiSaved(key, "gemini-3.8-flash", 123L))
            assertTrue(file.isFile)
            assertFalse("the key must not be readable in the file", String(file.readBytes(), Charsets.ISO_8859_1).contains(key))
            val reopened = GeminiKeyStore(context, namespace).read()
            assertEquals(key, reopened.apiKey); assertEquals("gemini-3.8-flash", reopened.model); assertEquals(123L, reopened.verifiedAt)
            assertFalse(reopened.toString().contains(key))
            GeminiKeyStore(context, namespace).write(GeminiSaved())
            assertFalse(file.exists())
            assertFalse(GeminiKeyStore(context, namespace).read().hasKey)
        } finally {
            file.delete()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("phototodocs-gemini-v1-$namespace") }
        }
    }
}
