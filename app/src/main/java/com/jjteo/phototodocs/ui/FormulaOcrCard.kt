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
import com.jjteo.phototodocs.ai.FormulaOcrStatus
import java.util.Locale

@Composable
internal fun FormulaOcrCard(status: FormulaOcrStatus, busy: Boolean, onDownload: () -> Unit,
    onCancel: () -> Unit, onRemove: () -> Unit) {
    var confirmRemoval by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Formula OCR", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column(Modifier.fillMaxWidth().padding(20.dp).testTag("formula-ocr-card"),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Pix2Text · photo to LaTeX", style = MaterialTheme.typography.titleMedium)
                Text("A dedicated formula recogniser. Runs on this phone without a chat model or account.",
                    style = MaterialTheme.typography.bodyMedium)
                Text("Crop a photo to one equation, then choose Formula → LaTeX in Photos. Review the result before adding it. This reads formulas; use Basic text for prose and your chosen AI for editing or diagrams.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(String.format(Locale.US, "%.0f MB optional download · works offline after setup", status.totalBytes / 1e6),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(if (status.downloading) "Downloading formula model…" else if (status.installed) "Installed · ready in Photos" else "Not installed",
                    style = MaterialTheme.typography.titleSmall)
                val update = status.installed && status.updateBytes > 0
                if (update && !status.downloading) {
                    Text(String.format(Locale.US, "Faster equation reading is available: a %.0f MB update that reads equations about 3 times faster with the same results.", status.updateBytes / 1e6),
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("formula-ocr-update"))
                }
                if (status.downloading || !status.installed && status.downloadedBytes > 0) {
                    LinearProgressIndicator(progress = { (status.downloadedBytes.toFloat() / status.totalBytes.coerceAtLeast(1)).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    Text(String.format(Locale.US, "%.1f / %.1f MB", status.downloadedBytes / 1e6, status.totalBytes / 1e6),
                        style = MaterialTheme.typography.labelSmall)
                }
                status.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                when {
                    status.downloading -> OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel download") }
                    update -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onDownload, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("formula-ocr-download-update")) {
                            ActionLabel(R.drawable.ic_download, "Get update")
                        }
                        OutlinedButton(onClick = { confirmRemoval = true }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove") }
                    }
                    status.installed -> OutlinedButton(onClick = { confirmRemoval = true }, enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove formula model") }
                    else -> Button(onClick = onDownload, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("formula-ocr-download")) {
                        ActionLabel(R.drawable.ic_download, "Download formula model")
                    }
                }
                if (!status.installed && !status.downloading && status.downloadedBytes > 0) {
                    TextButton(onClick = { confirmRemoval = true }, enabled = !busy) { Text("Remove formula download") }
                }
            }
        }
    }
    if (confirmRemoval) AlertDialog(onDismissRequest = { confirmRemoval = false },
        title = { Text("Remove formula model?") },
        text = { Text("Notes, photos and your other AI models stay saved.") },
        confirmButton = { TextButton(onClick = { confirmRemoval = false; onRemove() }) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { confirmRemoval = false }) { Text("Cancel") } })
}
