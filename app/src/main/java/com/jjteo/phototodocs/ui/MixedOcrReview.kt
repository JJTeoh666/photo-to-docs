package com.jjteo.phototodocs.ui

import android.graphics.Bitmap
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jjteo.phototodocs.ai.FormulaRegion
import com.jjteo.phototodocs.ai.MixedOcrDraft
import com.jjteo.phototodocs.ai.OcrRect
import com.jjteo.phototodocs.data.PhotoFiles
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

/** Review state belongs to the view model; this component owns only the selected equation and dialogs. */
@Composable
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
internal fun MixedOcrReview(
    draft: MixedOcrDraft, text: String, regionsDirty: Boolean, busy: Boolean,
    onFormulaChange: (FormulaRegion) -> Unit, onAddFormula: () -> Unit,
    onRemoveFormula: (String) -> Unit, onRetry: () -> Unit, onTextChange: (String) -> Unit,
    onAccept: () -> Unit, onReject: () -> Unit, onCancel: () -> Unit,
    busyLabel: String = "", tidyReady: Boolean = false, canUndoTidy: Boolean = false, notice: String? = null,
    onTidy: () -> Unit = {}, onUndoTidy: () -> Unit = {},
    /** Set while several pages are read offline one after another. */
    queue: com.jjteo.phototodocs.OcrQueueProgress? = null,
) {
    var selectedId by rememberSaveable(draft.pageId) { mutableStateOf(draft.formulas.firstOrNull()?.id) }
    var selectAdded by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val selected = draft.formulas.find { it.id == selectedId } ?: draft.formulas.firstOrNull()
    // "Equation 2", "Figure 1": numbered within each kind, in page order.
    val names = remember(draft.formulas) {
        val counts = mutableMapOf<String, Int>()
        draft.formulas.associate { it.id to "${it.kind} ${counts.merge(it.kind, 1, Int::plus)}" }
    }
    val uncertain = draft.textLines.filter { it.uncertain }
    var selectedLineId by rememberSaveable(draft.pageId) { mutableStateOf<String?>(null) }
    val selectedLine = uncertain.find { it.id == selectedLineId }
    val edited = text.isNotBlank() && text != draft.markdown()
    fun revise(action: () -> Unit) {
        if (edited) { if (pendingAction == null) pendingAction = action } else action()
    }
    LaunchedEffect(draft.formulas.map { it.id }) {
        if (selectAdded) { selectedId = draft.formulas.lastOrNull()?.id; selectAdded = false }
        else if (draft.formulas.none { it.id == selectedId }) selectedId = draft.formulas.firstOrNull()?.id
    }
    Dialog(onDismissRequest = { if (!busy) onReject() }, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnBackPress = !busy, dismissOnClickOutside = !busy)) {
        Surface(Modifier.widthIn(max = 760.dp).fillMaxWidth(.96f).fillMaxHeight(.94f).imePadding()
            .testTag("mixed-ocr-review"), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                Text("Review transcription", style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.semantics { heading() })
                Text("Text + formulas · on this phone" + (queue?.let { " · page ${it.index} of ${it.total}" } ?: ""), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp).testTag("mixed-ocr-subtitle"))
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(busyLabel.ifBlank { "Reading the page…" }, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)
                            .testTag("mixed-ocr-cancel")) { Text("Cancel") }
                    }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Check the equation boxes first, then edit the transcription.",
                        style = MaterialTheme.typography.bodyMedium)
                    FormulaPagePreview(draft, selected?.id, selectedLine?.id, Modifier.fillMaxWidth().height(260.dp))
                    if (draft.formulas.isEmpty()) Text("No equations found. Add a box around a missed equation, or review the text below.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        draft.formulas.forEachIndexed { index, formula ->
                            FilterChip(selected = formula.id == selected?.id, onClick = { selectedId = formula.id }, enabled = !busy,
                                label = { Text("${names[formula.id]}${if (!formula.resolved) " · review" else ""}") },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("mixed-equation-${formula.id}"))
                        }
                        OutlinedButton(onClick = { revise { selectAdded = true; onAddFormula() } }, enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("mixed-add-formula")) { Text("Add equation box") }
                    }
                    selected?.let { formula ->
                        Text(names[formula.id].orEmpty(), style = MaterialTheme.typography.titleMedium)
                        Text(if (formula.picture) "Found by page layout. It is kept as a photo crop in the note and its words are not read as text. Adjust the box or remove it."
                            else "Adjust the box to include the complete equation and exclude surrounding words.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val bounds = formula.bounds
                        Text("Left / right edges", style = MaterialTheme.typography.labelLarge)
                        RangeSlider(value = bounds.left..bounds.right, onValueChange = { range ->
                            if (range.endInclusive - range.start >= 1f / draft.sourceWidth.coerceAtLeast(1)) {
                                revise { onFormulaChange(formula.copy(bounds = OcrRect(range.start, bounds.top, range.endInclusive, bounds.bottom))) }
                            }
                        }, enabled = !busy, modifier = Modifier.testTag("mixed-horizontal")
                            .semantics { contentDescription = "Equation left and right boundaries" })
                        Text("Top / bottom edges", style = MaterialTheme.typography.labelLarge)
                        RangeSlider(value = bounds.top..bounds.bottom, onValueChange = { range ->
                            if (range.endInclusive - range.start >= 1f / draft.sourceHeight.coerceAtLeast(1)) {
                                revise { onFormulaChange(formula.copy(bounds = OcrRect(bounds.left, range.start, bounds.right, range.endInclusive))) }
                            }
                        }, enabled = !busy, modifier = Modifier.testTag("mixed-vertical")
                            .semantics { contentDescription = "Equation top and bottom boundaries" })
                        Text("${(bounds.width * draft.sourceWidth).roundToInt()} × ${(bounds.height * draft.sourceHeight).roundToInt()} px crop",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (!formula.picture) {
                        ReviewCheckbox("Keep equation in the text line", formula.inline, !busy && !formula.keepAsImage,
                            "mixed-inline") { checked -> revise { onFormulaChange(formula.copy(inline = checked)) } }
                        OutlinedTextField(value = formula.latex.orEmpty(), onValueChange = { value ->
                            revise { onFormulaChange(formula.copy(latex = value.take(8_000), error = null, keepAsImage = false)) }
                        }, enabled = !busy && !formula.keepAsImage, label = { Text("Equation LaTeX") }, minLines = 2, maxLines = 6,
                            modifier = Modifier.fillMaxWidth().testTag("mixed-latex"))
                        if (formula.error != null && !formula.keepAsImage) Text(formula.error,
                            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("mixed-formula-error"))
                        ReviewCheckbox("Keep this equation as a photo crop", formula.keepAsImage, !busy,
                            "mixed-keep-image") { checked -> revise { onFormulaChange(formula.copy(keepAsImage = checked)) } }
                        }
                        TextButton(onClick = { revise { onRemoveFormula(formula.id) } }, enabled = !busy,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier.heightIn(min = 48.dp).testTag("mixed-remove-formula")) { Text(if (formula.picture) "Remove ${formula.kind.lowercase()} box" else "Remove equation box") }
                    }
                    if (uncertain.isNotEmpty()) {
                        HorizontalDivider()
                        Text("Uncertain text (${uncertain.size})", style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.testTag("mixed-uncertain-title"))
                        Text("These lines are outlined in amber on the photo. Select one to highlight it, then correct it in the transcription below.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            uncertain.forEachIndexed { index, line ->
                                FilterChip(selected = line.id == selectedLineId, enabled = !busy,
                                    onClick = { selectedLineId = if (selectedLineId == line.id) null else line.id },
                                    label = { Text("${index + 1} · ${line.text.take(24)}${if (line.text.length > 24) "…" else ""}") },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("mixed-uncertain-${line.id}"))
                            }
                        }
                        selectedLine?.let { line ->
                            Text("Read as: ${line.text}", style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.testTag("mixed-uncertain-selected"))
                        }
                    }
                    if (regionsDirty) Text("Equation boxes changed. Update recognition to read the corrected crops and recover surrounding text.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("mixed-regions-dirty"))
                    OutlinedButton(onClick = { revise(onRetry) }, enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("mixed-retry")) {
                        Text(if (regionsDirty) "Update recognition" else "Retry recognition")
                    }
                    draft.warnings.forEach { warning -> Text(warning, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    HorizontalDivider()
                    Text("Editable transcription", style = MaterialTheme.typography.titleMedium)
                    Text("Updating equations or recognition rebuilds this text. Your note stays unchanged until you accept.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(value = text, onValueChange = onTextChange, enabled = !busy && !regionsDirty,
                        label = { Text("Text and LaTeX") }, minLines = 6, maxLines = 14,
                        modifier = Modifier.fillMaxWidth().testTag("mixed-transcription"))
                    notice?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("mixed-tidy-notice")) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onTidy, enabled = !busy && !regionsDirty && tidyReady && text.isNotBlank(),
                            modifier = Modifier.heightIn(min = 48.dp).testTag("mixed-tidy")) { Text("Tidy with local AI") }
                        if (canUndoTidy) TextButton(onClick = onUndoTidy, enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("mixed-undo-tidy")) { Text("Undo tidy") }
                    }
                    Text(if (tidyReady) "Joins broken lines and adds headings and lists with the local model on this phone. A part is kept as read unless its equations and diagram references stay identical."
                        else "To tidy this text with AI on this phone, download a local model in Settings → Local AI.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (draft.unresolved > 0) Text("${draft.unresolved} equation${if (draft.unresolved == 1) " needs" else "s need"} review. Retry, enter LaTeX, or keep the crop as an image.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("mixed-unresolved"))
                }
                HorizontalDivider(Modifier.padding(top = 12.dp))
                FlowRow(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onReject, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)
                        .testTag("mixed-reject")) { Text(if (queue != null && queue.index < queue.total) "Skip page" else "Keep original") }
                    Button(onClick = onAccept, enabled = !busy && !regionsDirty && draft.unresolved == 0 && text.isNotBlank(),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("mixed-accept")) {
                        Text(if (queue != null && queue.index < queue.total) "Accept · next page" else "Accept transcription")
                    }
                }
            }
        }
    }
    pendingAction?.let { action ->
        AlertDialog(onDismissRequest = { pendingAction = null }, title = { Text("Replace your transcription edits?") },
            text = { Text("Updating equations or recognition replaces your edited transcription. Your saved note is unchanged.") },
            confirmButton = { TextButton(onClick = { pendingAction = null; action() }, modifier = Modifier.heightIn(min = 48.dp)
                .testTag("mixed-confirm-rebuild")) { Text("Continue") } },
            dismissButton = { TextButton(onClick = { pendingAction = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Keep edits") } })
    }
}

@Composable
private fun ReviewCheckbox(label: String, checked: Boolean, enabled: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)
        .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 8.dp))
    }
}

/** Amber reads on both the light and dark themes and stays distinct from the blue equation boxes. */
private val UncertainAmber = androidx.compose.ui.graphics.Color(0xFFE59400)

@Composable
private fun FormulaPagePreview(draft: MixedOcrDraft, selectedId: String?, selectedLineId: String?, modifier: Modifier) {
    val image by produceState<Result<Bitmap>?>(null, draft.sourcePath) {
        val result = withContext(Dispatchers.IO) { runCatching { PhotoFiles.readBitmap(File(draft.sourcePath), 1400) } }
        value = result
        awaitDispose { result.getOrNull()?.recycle() }
    }
    val selectedColor = MaterialTheme.colorScheme.primary
    val otherColor = MaterialTheme.colorScheme.onSurfaceVariant
    val labelBackground = MaterialTheme.colorScheme.surface
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainer), contentAlignment = Alignment.Center) {
        val bitmap = image?.getOrNull()
        if (bitmap == null) Text(if (image == null) "Loading photo…" else "Photo preview unavailable", style = MaterialTheme.typography.bodySmall)
        else {
            Image(bitmap.asImageBitmap(), "Original page with numbered equation boxes", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            Canvas(Modifier.matchParentSize()) {
                val scale = min(size.width / bitmap.width, size.height / bitmap.height)
                val width = bitmap.width * scale; val height = bitmap.height * scale
                val offsetX = (size.width - width) / 2; val offsetY = (size.height - height) / 2
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14.dp.toPx(); isFakeBoldText = true }
                val background = Paint().apply { color = labelBackground.toArgb() }
                draft.textLines.filter { it.uncertain }.forEach { line ->
                    val b = line.bounds
                    val x = offsetX + b.left * width; val y = offsetY + b.top * height
                    val chosen = line.id == selectedLineId
                    if (chosen) drawRect(UncertainAmber.copy(alpha = .22f), Offset(x, y), Size(b.width * width, b.height * height))
                    drawRect(UncertainAmber, Offset(x, y), Size(b.width * width, b.height * height), style = Stroke((if (chosen) 3f else 1.5f).dp.toPx()))
                }
                draft.formulas.forEachIndexed { index, formula ->
                    val b = formula.bounds
                    val color = if (formula.id == selectedId) selectedColor else otherColor
                    val x = offsetX + b.left * width; val y = offsetY + b.top * height
                    if (formula.id == selectedId) drawRect(color.copy(alpha = .14f), Offset(x, y), Size(b.width * width, b.height * height))
                    drawRect(color, Offset(x, y), Size(b.width * width, b.height * height), style = Stroke(2.dp.toPx()))
                    // Equations keep plain numbers; pictures are marked F1, T1, C1 to match their chips.
                    val number = draft.formulas.take(index + 1).count { it.kind == formula.kind }
                    val label = if (formula.picture) "${formula.kind.first()}$number" else "$number"; val labelWidth = paint.measureText(label) + 8.dp.toPx()
                    val labelTop = (y - 20.dp.toPx()).coerceAtLeast(offsetY)
                    drawContext.canvas.nativeCanvas.drawRect(x, labelTop, x + labelWidth, labelTop + 20.dp.toPx(), background)
                    paint.color = color.toArgb()
                    drawContext.canvas.nativeCanvas.drawText(label, x + 4.dp.toPx(), labelTop + 15.dp.toPx(), paint)
                }
            }
        }
    }
}
