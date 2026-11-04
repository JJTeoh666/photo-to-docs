package com.jjteo.phototodocs.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jjteo.phototodocs.updates.UpdateStatus
import com.jjteo.phototodocs.updates.UpdateUiState
import com.jjteo.phototodocs.updates.DownloadPhase

@Composable
internal fun UpdatesCard(state: UpdateUiState, onCheck: () -> Unit, onOpen: () -> Unit,
    onDownload: () -> Unit = onOpen, onCancel: () -> Unit = {}, onInstall: () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    val downloading = state.downloadPhase in setOf(DownloadPhase.PREPARING, DownloadPhase.DOWNLOADING, DownloadPhase.VERIFYING)
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = colors.surface),
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Refresh, contentDescription = null, tint = colors.primary, modifier = Modifier.size(24.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("App updates", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text("Installed version ${state.installedVersion}", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
            Text("Check GitHub for a newer version. Internet required.",
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            if (state.status == UpdateStatus.CHECKING || state.latestVersion != null || state.message != null) {
                val isError = state.status == UpdateStatus.ERROR || state.downloadPhase == DownloadPhase.ERROR
                Surface(
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    shape = MaterialTheme.shapes.medium,
                    color = if (isError) colors.errorContainer else colors.surfaceContainerLow,
                    contentColor = if (isError) colors.onErrorContainer else colors.onSurface,
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (state.status == UpdateStatus.CHECKING) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text("Checking GitHub…", style = MaterialTheme.typography.bodyMedium)
                        }
                        if (downloading) {
                            if (state.downloadPhase == DownloadPhase.DOWNLOADING && state.totalBytes > 0) {
                                LinearProgressIndicator(progress = { (state.downloadedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                                Text("${state.downloadedBytes / 1024 / 1024} / ${state.totalBytes / 1024 / 1024} MB", style = MaterialTheme.typography.bodySmall)
                            } else LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        state.latestVersion?.let { Text("Latest release: $it", style = MaterialTheme.typography.bodySmall) }
                        if (state.totalBytes > 0 && !downloading) Text("Download size: ${"%.1f".format(state.totalBytes / 1048576.0)} MB", style = MaterialTheme.typography.bodySmall)
                        state.message?.let {
                            Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("update-check-result"))
                        }
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onCheck, enabled = state.status != UpdateStatus.CHECKING && !downloading,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("check-updates-button")) {
                    Text("Check for updates")
                }
                if (state.status == UpdateStatus.AVAILABLE || state.downloadPhase == DownloadPhase.READY) {
                    when {
                        downloading -> OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel download") }
                        state.downloadPhase == DownloadPhase.READY -> Button(onClick = onInstall, enabled = state.status != UpdateStatus.CHECKING, modifier = Modifier.heightIn(min = 48.dp)) { Text("Install update") }
                        else -> Button(onClick = onDownload, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(if (state.downloadPhase == DownloadPhase.ERROR) "Retry download" else "Download update")
                        }
                    }
                }
                OutlinedButton(onClick = onOpen, modifier = Modifier.heightIn(min = 48.dp).testTag("open-update-release")) {
                    Text("View GitHub releases")
                }
            }
            Text("Downloads continue in the background. Android asks you to allow installation and confirm the update.",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}
