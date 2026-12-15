package com.jjteo.phototodocs

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.jjteo.phototodocs.ui.PhotoToDocsApp

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { PhotoToDocsApp(vm) }
        if (savedInstanceState == null) openNote(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openNote(intent)
    }

    /** The offline reading notification opens the note whose pages it read. */
    private fun openNote(intent: Intent?) {
        val id = intent?.getStringExtra(EXTRA_NOTE_ID) ?: return
        intent.removeExtra(EXTRA_NOTE_ID)
        vm.openFromNotification(id)
    }

    companion object { const val EXTRA_NOTE_ID = "com.jjteo.phototodocs.extra.NOTE_ID" }
}
