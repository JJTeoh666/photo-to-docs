package com.jjteo.phototodocs.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.jjteo.phototodocs.R
import com.jjteo.phototodocs.ai.ModelStatus
import com.jjteo.phototodocs.ai.ModelCatalog
import com.jjteo.phototodocs.ai.FormulaOcrStatus
import com.jjteo.phototodocs.ai.MixedOcrModelStatus
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import com.jjteo.phototodocs.ai.AiProvider
import com.jjteo.phototodocs.data.ThemeMode
import com.jjteo.phototodocs.updates.UpdateUiState
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
internal fun SettingsScreen(
    themeMode: ThemeMode, onThemeModeChange: (ThemeMode) -> Unit,
    model: ModelStatus, updates: UpdateUiState, onCheckUpdates: () -> Unit, onOpenUpdates: () -> Unit,
    onBack: () -> Unit, onDownload: () -> Unit,
    onCancelDownload: () -> Unit, onDelete: () -> Unit, onImport: () -> Unit,
    onLocalModelChange: (String) -> Unit = {}, localModelBusy: Boolean = false,
    provider: AiProvider = AiProvider.LOCAL, aiSettings: @Composable () -> Unit = {},
    onDownloadUpdate: () -> Unit = {}, onCancelUpdate: () -> Unit = {}, onInstallUpdate: () -> Unit = {},
    formula: FormulaOcrStatus = FormulaOcrStatus(), onFormulaDownload: () -> Unit = {},
    onFormulaCancel: () -> Unit = {}, onFormulaRemove: () -> Unit = {},
    mixedOcr: MixedOcrModelStatus = MixedOcrModelStatus(), onMixedDownload: () -> Unit = {},
    onMixedCancel: () -> Unit = {}, onMixedRemove: () -> Unit = {},
    layout: MixedOcrModelStatus = MixedOcrModelStatus(), onLayoutDownload: () -> Unit = {},
    onLayoutCancel: () -> Unit = {}, onLayoutRemove: () -> Unit = {},
    ocrDiagnostics: String? = null,
) {
    val selected = ModelCatalog.find(model.selectedModelId) ?: ModelCatalog.qwen2b
    val canManage = !localModelBusy && !model.loading && !model.downloading
    var confirmDelete by remember { mutableStateOf(false) }
    var details by rememberSaveable { mutableStateOf(false) }
    ContentFrame(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { AppIcon(R.drawable.ic_arrow_back, description = "Back") }
                Text("Settings", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(start = 8.dp).semantics { heading() })
            }
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                AppearanceCard(themeMode, onThemeModeChange)
                MixedOcrCard(mixedOcr, localModelBusy, onMixedDownload, onMixedCancel, onMixedRemove)
                LayoutModelsCard(layout, localModelBusy, onLayoutDownload, onLayoutCancel, onLayoutRemove)
                FormulaOcrCard(formula, localModelBusy, onFormulaDownload, onFormulaCancel, onFormulaRemove)
                aiSettings()
                UpdatesCard(updates, onCheckUpdates, onOpenUpdates, onDownloadUpdate, onCancelUpdate, onInstallUpdate)
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Local AI", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                    Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.large, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.small) {
                                    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) { AppIcon(R.drawable.ic_ai) }
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(selected.label, style = MaterialTheme.typography.titleMedium)
                                    Text(if (model.installed) "Installed on this device" else "Optional download", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Text("Local model", style = MaterialTheme.typography.labelLarge)
                            ModelCatalog.models.forEach { choice ->
                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("local-model-${choice.id}")
                                    .selectable(selected = choice.id == selected.id, enabled = canManage,
                                        role = Role.RadioButton, onClick = { onLocalModelChange(choice.id) }),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(selected = choice.id == selected.id, onClick = null, enabled = canManage)
                                    Column(Modifier.weight(1f).padding(start = 8.dp, top = 6.dp, bottom = 6.dp)) {
                                        Text(choice.label, style = MaterialTheme.typography.bodyLarge)
                                        Text("${bytesLabel(choice.size)} · ${if (choice.id in model.installedModelIds) "Installed" else if (choice == ModelCatalog.qwen2b) "Recommended for 12 GB+" else if (choice.qwen) "Smaller download" else "Existing model"}", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            Text("Read equations from photos and ask AI to improve your notes.", style = MaterialTheme.typography.bodyMedium)
                            Text("${bytesLabel(selected.size)} download. ARM64 phone. ${selected.recommendedRam}.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (selected.qwen) Text("Reads photos, edits text and finds diagrams offline. Crop dense pages for clearer small text. Long notes may need a smaller selection because Qwen has a shorter context.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Text(when {
                                model.downloading -> "Downloading model"
                                model.loading -> "Loading local AI"
                                model.ready -> "Ready on ${model.backend}"
                                model.installed -> "Ready to use"
                                model.downloadedBytes > 0 -> "Download paused"
                                else -> "Not installed"
                            }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                            if (model.downloading || model.downloadedBytes > 0 && !model.installed) {
                                val progress = if (model.totalBytes > 0) (model.downloadedBytes.toFloat() / model.totalBytes).coerceIn(0f, 1f) else 0f
                                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                                Text("${bytesLabel(model.downloadedBytes)} / ${if (model.totalBytes > 0) bytesLabel(model.totalBytes) else bytesLabel(selected.size)}", style = MaterialTheme.typography.labelSmall)
                            }
                            model.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            when {
                                model.downloading -> OutlinedButton(onClick = onCancelDownload, modifier = Modifier.heightIn(min = 48.dp)) { Text("Pause download") }
                                !model.installed -> Button(onClick = onDownload, enabled = canManage, modifier = Modifier.heightIn(min = 48.dp)) { ActionLabel(R.drawable.ic_download, if (model.downloadedBytes > 0) "Resume download" else "Download model") }
                                else -> OutlinedButton(onClick = { confirmDelete = true }, enabled = canManage, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove model") }
                            }
                            if (!model.installed && model.downloadedBytes > 0 && !model.downloading) TextButton(onClick = { confirmDelete = true }, enabled = canManage, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove download") }
                            if (!model.downloading && !model.installed) TextButton(onClick = onImport, enabled = canManage, modifier = Modifier.heightIn(min = 48.dp)) { Text("Import a .litertlm model file") }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AppIcon(R.drawable.ic_lock, tint = MaterialTheme.colorScheme.secondary)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (provider == AiProvider.LOCAL) "Your work stays here" else "You choose where AI runs", style = MaterialTheme.typography.titleMedium)
                        Text(when (provider) {
                            AiProvider.LOCAL -> "Local AI processes photos and edits on your phone. ChatGPT and Gemini are optional and only receive content when you select them and send an AI request."
                            AiProvider.CHATGPT -> "ChatGPT receives the photos and text you submit for AI processing. Saved notes, basic text recognition, previews, and exports stay on this phone."
                            AiProvider.GEMINI -> "Google's Gemini receives the photos and text you submit for AI processing. Saved notes, basic text recognition, previews, and exports stay on this phone."
                        }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Column {
                    TextButton(onClick = { details = !details }, modifier = Modifier.heightIn(min = 48.dp).semantics { stateDescription = if (details) "Expanded" else "Collapsed" }) {
                        Text(if (details) "Hide app details" else "App details and tips")
                        Spacer(Modifier.width(8.dp))
                        AppIcon(if (details) R.drawable.ic_arrow_up else R.drawable.ic_arrow_down)
                    }
                    if (details) {
                        Text("You can start without AI", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
                        Text("Basic printed-text recognition, editing, previews, and exports work without the large model. Use local AI for mathematical equations. Check every transcription against the photo.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                        Text("About Photo to Docs", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 20.dp))
                        Text("Gemma and Qwen via Google LiteRT-LM. Equation previews by KaTeX; Word math by mathml2omml. Manrope typeface. Open-source licenses and library sources are included with the project.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                        if (ocrDiagnostics != null) OcrDiagnostics(ocrDiagnostics)
                    }
                }
            }
        }
    }
    if (confirmDelete) AlertDialog(onDismissRequest = { confirmDelete = false }, title = { Text("Remove AI model?") }, text = { Text("Remove ${selected.label}? Other models, documents and photos stay saved.") },
        confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } })
}

/** Stage timings of the last offline OCR run. Kept on this phone; Copy lets the user paste it into a bug report. */
@Composable
private fun OcrDiagnostics(report: String) {
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember(report) { mutableStateOf(false) }
    Text("Last offline OCR run", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 20.dp))
    Text("Timings and memory for each step of the most recent Text + formulas · offline run. It stays on this phone unless you copy it.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Text(report, style = MaterialTheme.typography.bodySmall, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(12.dp).testTag("ocr-diagnostics-text"))
    }
    TextButton(onClick = {
        scope.launch { clipboard.setClipEntry(androidx.compose.ui.platform.ClipEntry(android.content.ClipData.newPlainText("Offline OCR diagnostics", report))) }
        copied = true
    },
        modifier = Modifier.heightIn(min = 48.dp).padding(top = 4.dp).testTag("ocr-diagnostics-copy")) {
        Text(if (copied) "Copied" else "Copy as text")
    }
}

private fun bytesLabel(value: Long): String = if (value >= 1_000_000_000) String.format(Locale.US, "%.2f GB", value / 1_000_000_000.0) else String.format(Locale.US, "%.0f MB", value / 1_000_000.0)
