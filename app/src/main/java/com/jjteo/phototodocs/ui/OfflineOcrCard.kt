package com.jjteo.phototodocs.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jjteo.phototodocs.R
import com.jjteo.phototodocs.ai.OcrPackStatus
import com.jjteo.phototodocs.ai.OfflineOcrStatus
import com.jjteo.phototodocs.ai.needsBackgroundLaunchHint
import java.util.Locale

internal fun megabytes(bytes: Long): String = String.format(Locale.US, "%.0f MB", bytes / 1e6)
private fun progressText(status: OcrPackStatus) =
    String.format(Locale.US, "%.1f / %.1f MB", status.presentBytes / 1e6, status.totalBytes / 1e6)

/**
 * The one Settings card for offline OCR (plan.md Phase 3a): the main pack with one progress bar and one Remove, the
 * optional page-layout pack behind its own switch (off by default), and the auto-OCR-after-Scan switch.
 */
@Composable
internal fun OfflineOcrCard(
    status: OfflineOcrStatus, busy: Boolean,
    onDownload: (String) -> Unit, onCancel: (String) -> Unit, onRemove: (String) -> Unit,
    onLayoutEnabled: (Boolean) -> Unit, onAutoAfterScan: (Boolean) -> Unit,
    onBackgroundSettingsOpened: () -> Unit = {},
) {
    var confirmRemoval by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    // Download progress also shows in a notification; ask for it here, not in the first-use flow.
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun download(pack: String) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            runCatching { notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
        onDownload(pack)
    }
    val core = status.core
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Offline OCR", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column(Modifier.fillMaxWidth().padding(20.dp).testTag("offline-ocr-card"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Read text and equations on this phone", style = MaterialTheme.typography.titleMedium)
                Text("Printed and handwritten text in English, German, Malay and Chinese, plus equations as LaTeX. No account or internet needed after setup.",
                    style = MaterialTheme.typography.bodyMedium)
                Text("PP-OCRv6 text, pix2text equation detection and recognition, and page orientation, in one download.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(when {
                    !status.ready -> "Checking installed models…"
                    core.downloading -> "Downloading…"
                    core.queued -> "Download waiting"
                    core.installed -> "Installed · ready in Photos"
                    core.updateAvailable -> "Installed · update available"
                    core.presentBytes > 0 -> "Download paused"
                    else -> "Not installed · ${megabytes(core.totalBytes)} download"
                }, style = MaterialTheme.typography.titleSmall, modifier = Modifier.testTag("offline-ocr-status"))
                if (core.updateAvailable && !core.active) Text(
                    "${megabytes(core.missingBytes)} update: " + listOfNotNull(
                        "faster equation reading (about 3 times, same results)".takeIf { core.missing.any { it.startsWith("formula-kv") } },
                        "turning sideways pages upright".takeIf { "page-orientation" in core.missing },
                    ).ifEmpty { listOf("the remaining model files") }.joinToString(" and ") + ".",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("offline-ocr-update"))
                if (core.active || (!core.installed && core.presentBytes > 0)) {
                    LinearProgressIndicator(progress = { (core.presentBytes.toFloat() / core.totalBytes.coerceAtLeast(1)).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().testTag("offline-ocr-progress"))
                    Text(progressText(core), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                core.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (status.ready) PackActions(core, busy, "offline-ocr", installLabel = "Download · ${megabytes(core.missingBytes)}",
                    updateLabel = "Get update · ${megabytes(core.missingBytes)}", removeLabel = "Remove offline OCR",
                    onDownload = { download(core.id) }, onCancel = { onCancel(core.id) }, onRemove = { confirmRemoval = core.id })
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingSwitch("Read new scans automatically", "After Scan, read the new pages offline and open the review. Needs the Offline OCR pack.",
                    status.autoAfterScan, enabled = true, tag = "offline-ocr-auto", onChange = onAutoAfterScan)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                LayoutSection(status, busy, ::download, onCancel, { confirmRemoval = it }, onLayoutEnabled)
                if (needsBackgroundLaunchHint()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text("Reading with the screen locked", style = MaterialTheme.typography.titleSmall)
                    Text("Honor and Huawei phones pause background reading when locked. To keep reading, open App info → Power usage details → Launch settings, turn off \"Manage automatically\" and keep \"Run in background\" on.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedButton(onClick = { openAppSettings(context); onBackgroundSettingsOpened() },
                        modifier = Modifier.heightIn(min = 48.dp).testTag("offline-ocr-background-settings")) {
                        Text("Open app settings")
                    }
                }
            }
        }
    }
    confirmRemoval?.let { pack ->
        val layout = pack == status.layout.id
        AlertDialog(onDismissRequest = { confirmRemoval = null },
            title = { Text(if (layout) "Remove page layout?" else "Remove offline OCR?") },
            text = { Text(if (layout) "Offline OCR keeps working, using line positions for paragraphs and reading order."
                else "Offline reading stops until you download it again. Your notes, photos and other AI options stay available.") },
            confirmButton = { TextButton(onClick = { confirmRemoval = null; onRemove(pack) }, modifier = Modifier.heightIn(min = 48.dp)
                .testTag("offline-ocr-confirm-remove")) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { confirmRemoval = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } })
    }
}

@Composable
private fun LayoutSection(
    status: OfflineOcrStatus, busy: Boolean, onDownload: (String) -> Unit, onCancel: (String) -> Unit,
    onRemove: (String) -> Unit, onLayoutEnabled: (Boolean) -> Unit,
) {
    val layout = status.layout
    Text("Page layout (optional)", style = MaterialTheme.typography.titleSmall)
    Text("Finds headings, columns, figures and tables. Adds about 4 seconds per page and did not improve accuracy on the test pages, so it stays off unless you turn it on.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (status.belowRamFloor) {
        Text("Not available on this phone: page layout needs at least 4 GB of memory.", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("layout-below-floor"))
    } else {
        SettingSwitch("Use page layout", if (layout.installed) "Installed · ${megabytes(layout.totalBytes)}" else "Download ${megabytes(layout.totalBytes)} first",
            status.layoutEnabled && layout.installed, enabled = layout.installed, tag = "layout-enabled", onChange = onLayoutEnabled)
    }
    if (layout.active || (!layout.installed && layout.presentBytes > 0)) {
        LinearProgressIndicator(progress = { (layout.presentBytes.toFloat() / layout.totalBytes.coerceAtLeast(1)).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth())
        Text(progressText(layout), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    layout.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    if (status.ready && (!status.belowRamFloor || layout.installed || layout.presentBytes > 0)) PackActions(layout, busy, "layout",
        installLabel = "Download layout · ${megabytes(layout.missingBytes)}", updateLabel = "Download layout · ${megabytes(layout.missingBytes)}",
        removeLabel = "Remove page layout", onDownload = { onDownload(layout.id) }, onCancel = { onCancel(layout.id) }, onRemove = { onRemove(layout.id) },
        tonal = true, allowDownload = !status.belowRamFloor)
}

@Composable
private fun PackActions(
    status: OcrPackStatus, busy: Boolean, tag: String, installLabel: String, updateLabel: String, removeLabel: String,
    onDownload: () -> Unit, onCancel: () -> Unit, onRemove: () -> Unit, tonal: Boolean = false, allowDownload: Boolean = true,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        when {
            status.active -> OutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp).testTag("$tag-pause")) { Text("Pause download") }
            status.installed -> OutlinedButton(onClick = onRemove, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("$tag-remove")) { Text(removeLabel) }
            allowDownload -> {
                val label = when { status.updateAvailable -> updateLabel; status.presentBytes > 0 -> "Resume · ${megabytes(status.missingBytes)}"; else -> installLabel }
                if (tonal) FilledTonalButton(onClick = onDownload, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("$tag-download")) { ActionLabel(R.drawable.ic_download, label) }
                else Button(onClick = onDownload, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("$tag-download")) { ActionLabel(R.drawable.ic_download, label) }
            }
        }
        if (!status.active && !status.installed && (status.presentBytes > 0 || status.usable)) {
            TextButton(onClick = onRemove, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("$tag-remove-partial")) { Text("Remove") }
        }
    }
}

@Composable
private fun SettingSwitch(title: String, detail: String, checked: Boolean, enabled: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)
        .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/**
 * The inline first-use question (plan.md Phase 3, item 2): size, "Wi-Fi recommended" and OK. After OK the pack
 * downloads in the background and the waiting pages are read by themselves.
 */
@Composable
internal fun OcrSetupDialog(bytes: Long, pages: Int, formulaOnly: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, modifier = Modifier.testTag("ocr-setup"),
        icon = { AppIcon(R.drawable.ic_download) },
        title = { Text("Set up offline reading") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Text and equations are read on this phone. It needs a one-time ${megabytes(bytes)} download.",
                    style = MaterialTheme.typography.bodyMedium)
                Text("Wi-Fi recommended.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("ocr-setup-wifi"))
                Text(when {
                    formulaOnly -> "The equation is read as soon as the download finishes."
                    pages > 1 -> "Your $pages pages are read as soon as the download finishes. You can keep working meanwhile."
                    else -> "Your page is read as soon as the download finishes. You can keep working meanwhile."
                }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { Button(onClick = onConfirm, modifier = Modifier.heightIn(min = 48.dp).testTag("ocr-setup-ok")) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp).testTag("ocr-setup-later")) { Text("Not now") } })
}

/** A slim banner while the pack downloads for pages that wait to be read. */
@Composable
internal fun OcrDownloadBanner(core: OcrPackStatus, waitingPages: Int, onPause: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.testTag("ocr-download-banner")) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Setting up offline reading", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    Text(progressText(core) + " · " + if (core.queued) core.message ?: "Waiting for a network connection…"
                        else "${if (waitingPages > 1) "$waitingPages pages are" else "your page is"} read when it finishes",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = onPause, modifier = Modifier.heightIn(min = 48.dp)) { Text("Pause") }
            }
            LinearProgressIndicator(progress = { (core.presentBytes.toFloat() / core.totalBytes.coerceAtLeast(1)).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth())
        }
    }
}

/**
 * Offline reading in the background (plan.md Phase 3b): which page and step, with Cancel. It does not block the note,
 * which stays editable; each page opens for review when it is read.
 */
@Composable
internal fun OcrReadingBanner(reading: com.jjteo.phototodocs.OcrReadingStatus, onCancel: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.testTag("ocr-reading-banner")) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (reading.total > 1) "Reading page ${reading.index} of ${reading.total} offline" else "Reading your page offline",
                        style = MaterialTheme.typography.labelLarge, maxLines = 1)
                    Text(reading.stage.removeSuffix("…") + " · keep editing, or leave the app",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                }
                TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp).testTag("ocr-reading-cancel")) { Text("Cancel") }
            }
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}

/** Opens this app's Android App info screen (used for Honor/Huawei Launch settings). */
internal fun openAppSettings(context: Context): Boolean {
    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { context.startActivity(intent); true }.getOrDefault(false)
}

/**
 * One-time non-blocking banner on Honor and Huawei phones (plan.md Phase 3b): never interrupts the 4-tap
 * first-use flow and disappears permanently once the user opens App info or dismisses it.
 */
@Composable
internal fun OcrBackgroundHintBanner(onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.testTag("ocr-background-hint")) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Keep reading with the screen locked", style = MaterialTheme.typography.labelLarge)
            Text("Honor and Huawei phones pause offline reading when locked. Open App info → Power usage details → Launch settings, turn off \"Manage automatically\" and keep \"Run in background\" on.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp).testTag("ocr-background-hint-dismiss")) { Text("Dismiss") }
                TextButton(onClick = onOpenSettings, modifier = Modifier.heightIn(min = 48.dp).testTag("ocr-background-hint-settings")) { Text("Open settings") }
            }
        }
    }
}
