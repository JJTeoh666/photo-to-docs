package com.jjteo.phototodocs.documents

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

internal fun documentShareIntent(context: Context, file: File, mime: String): Intent {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    return Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("Document", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

internal fun shareDocument(context: Context, file: File, mime: String, title: String) {
    context.startActivity(Intent.createChooser(documentShareIntent(context, file, mime), title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
