package com.jjteo.phototodocs.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.jjteo.phototodocs.R
import com.jjteo.phototodocs.ai.MixedOcrModelStatus
import java.util.Locale

@Composable
internal fun MixedOcrCard(status: MixedOcrModelStatus, busy: Boolean, onDownload: () -> Unit,
    onCancel: () -> Unit, onRemove: () -> Unit) {
    var confirmRemoval by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Mixed-page OCR", style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { heading() })
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column(Modifier.fillMaxWidth().padding(20.dp).testTag("mixed-ocr-card"),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Read a mixed page offline", style = MaterialTheme.typography.titleMedium)
                Text("Recognises printed and handwritten text in English, German, Malay and Chinese, and finds equations for Formula OCR. No chat model or account needed.",
                    style = MaterialTheme.typography.bodyMedium)
                Text("In Photos, choose Text + formulas · offline. Check the equation boxes and editable transcription. Clear, upright pages work best; handwriting can need more correction.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Optional download · works offline after setup", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary)
                Text("Also install Formula OCR. Its existing download is reused.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(when {
                    status.downloading -> "Downloading recognition models…"
                    status.installed -> "Installed · ready in Photos"
                    else -> "Not installed"
                }, style = MaterialTheme.typography.titleSmall)
                if (status.downloading || !status.installed && status.downloadedBytes > 0) {
                    LinearProgressIndicator(progress = { (status.downloadedBytes.toFloat() / status.totalBytes.coerceAtLeast(1)).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth())
                }
                Text(String.format(Locale.US, "%.1f / %.1f MB", status.downloadedBytes / 1e6, status.totalBytes / 1e6),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                status.message?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant) }
                when {
                    status.downloading -> OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)
                        .testTag("mixed-ocr-cancel-download")) { Text("Cancel download") }
                    status.installed -> OutlinedButton(onClick = { confirmRemoval = true }, enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove mixed-page models") }
                    else -> Button(onClick = onDownload, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)
                        .testTag("mixed-ocr-download")) { ActionLabel(R.drawable.ic_download, "Download page models") }
                }
                if (!status.installed && !status.downloading && status.downloadedBytes > 0) {
                    TextButton(onClick = { confirmRemoval = true }, enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove mixed-page download") }
                }
            }
        }
    }
    if (confirmRemoval) AlertDialog(onDismissRequest = { confirmRemoval = false },
        title = { Text("Remove mixed-page models?") },
        text = { Text("Your notes, photos and other recognition options stay available.") },
        confirmButton = { TextButton(onClick = { confirmRemoval = false; onRemove() }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { confirmRemoval = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } })
}

/** Optional page-layout and orientation models used by Text + formulas · offline. */
@Composable
internal fun LayoutModelsCard(status: MixedOcrModelStatus, busy: Boolean, onDownload: () -> Unit,
    onCancel: () -> Unit, onRemove: () -> Unit) {
    var confirmRemoval by remember { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(20.dp).testTag("layout-card"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Page layout (optional)", style = MaterialTheme.typography.titleMedium)
            Text("Adds headings, multi-column reading order, figure and table crops, and turns sideways photos upright before reading. Used by Text + formulas · offline.",
                style = MaterialTheme.typography.bodyMedium)
            Text("PP-DocLayoutV3 and PP-LCNet orientation (Apache-2.0). Adds a few seconds per page on a phone.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(when {
                status.downloading -> "Downloading layout models…"
                status.installed -> "Installed · used automatically"
                else -> "Not installed"
            }, style = MaterialTheme.typography.titleSmall)
            if (status.downloading || !status.installed && status.downloadedBytes > 0) {
                LinearProgressIndicator(progress = { (status.downloadedBytes.toFloat() / status.totalBytes.coerceAtLeast(1)).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth())
            }
            Text(String.format(Locale.US, "%.1f / %.1f MB", status.downloadedBytes / 1e6, status.totalBytes / 1e6),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            status.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            when {
                status.downloading -> OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)
                    .testTag("layout-cancel-download")) { Text("Cancel download") }
                status.installed -> OutlinedButton(onClick = { confirmRemoval = true }, enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("layout-remove")) { Text("Remove layout models") }
                else -> Button(onClick = onDownload, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)
                    .testTag("layout-download")) { ActionLabel(R.drawable.ic_download, "Download layout models") }
            }
            if (!status.installed && !status.downloading && status.downloadedBytes > 0) {
                TextButton(onClick = { confirmRemoval = true }, enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove layout download") }
            }
        }
    }
    if (confirmRemoval) AlertDialog(onDismissRequest = { confirmRemoval = false },
        title = { Text("Remove page layout models?") },
        text = { Text("Text + formulas · offline keeps working without them, using line positions for paragraphs and order.") },
        confirmButton = { TextButton(onClick = { confirmRemoval = false; onRemove() }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { confirmRemoval = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } })
}
