package com.jjteo.phototodocs.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jjteo.phototodocs.AppViewModel
import com.jjteo.phototodocs.data.*
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
internal fun ProposalReview(proposal: EditProposal, note: NoteDocument?, vm: AppViewModel, busy: Boolean) {
    var adjusting by remember { mutableStateOf<DiagramCandidate?>(null) }
    var adding by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = vm::rejectProposal, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = !busy, dismissOnClickOutside = !busy)) {
        Surface(Modifier.widthIn(max = 760.dp).fillMaxWidth(.94f).heightIn(max = 720.dp).testTag("proposal-review"), shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(20.dp)) {
                Text(if (proposal.label.startsWith("Select")) "Review diagram" else "Review AI changes", style = MaterialTheme.typography.headlineSmall)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 12.dp)) {
                    Text(proposal.label, style = MaterialTheme.typography.labelLarge)
                    if (proposal.oldText.isNotBlank()) {
                        Text("Original", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
                        Text(proposal.oldText)
                    }
                    Text("Suggested changes", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp))
                    Text(DiagramReferences.pattern.replace(proposal.newText) { "[Diagram: ${it.groupValues[1]}]" }.trim())
                    proposal.diagrams.forEachIndexed { index, candidate ->
                        HorizontalDivider(Modifier.padding(vertical = 12.dp))
                        Text("Diagram ${index + 1}: ${candidate.caption}", style = MaterialTheme.typography.titleSmall)
                        CandidateImage(candidate, Modifier.fillMaxWidth().height(150.dp).padding(top = 8.dp))
                        Row {
                            TextButton(onClick = { adjusting = candidate }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("adjust-${candidate.id}")) { Text("Adjust crop") }
                            TextButton(onClick = { vm.removeCandidate(candidate.id) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove") }
                        }
                    }
                    if (!note?.pages.isNullOrEmpty()) TextButton(onClick = { adding = !adding }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Add missed diagram") }
                    if (adding) note?.pages?.forEachIndexed { index, page ->
                        TextButton(onClick = { vm.addCandidate(page.id); adding = false }, enabled = !busy) { Text("Select from page ${index + 1}") }
                    }
                    Text("Check crop boundaries and labels against the photo. Your note changes only when you accept.", style = MaterialTheme.typography.bodySmall)
                }
                FlowRow(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = vm::rejectProposal, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Keep original") }
                    Button(onClick = vm::acceptProposal, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("accept-proposal")) { Text("Accept changes") }
                }
            }
        }
    }
    adjusting?.let { candidate ->
        DiagramCropDialog(candidate, { adjusting = null }) { updated -> vm.updateCandidate(updated); adjusting = null }
    }
}

@Composable
private fun CandidateImage(candidate: DiagramCandidate, modifier: Modifier) {
    val original by produceState<Bitmap?>(null, candidate.sourcePath) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { PhotoFiles.readBitmap(java.io.File(candidate.sourcePath), 600) }.getOrNull()
        }
    }
    val bitmap = remember(original, candidate.bounds) {
        original?.let { image ->
            val b = candidate.bounds
            val x = (b.left * image.width).roundToInt().coerceIn(0, image.width - 1)
            val y = (b.top * image.height).roundToInt().coerceIn(0, image.height - 1)
            Bitmap.createBitmap(image, x, y, ((b.right - b.left) * image.width).roundToInt().coerceIn(1, image.width - x),
                ((b.bottom - b.top) * image.height).roundToInt().coerceIn(1, image.height - y))
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        bitmap?.let { Image(it.asImageBitmap(), candidate.caption, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
            ?: Text("Photo unavailable", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun DiagramCropDialog(candidate: DiagramCandidate, onDismiss: () -> Unit, onSave: (DiagramCandidate) -> Unit) {
    var horizontal by remember(candidate) { mutableStateOf(candidate.bounds.left..candidate.bounds.right) }
    var vertical by remember(candidate) { mutableStateOf(candidate.bounds.top..candidate.bounds.bottom) }
    var caption by remember(candidate) { mutableStateOf(candidate.caption) }
    val imageResult by produceState<Result<Bitmap>?>(null, candidate.sourcePath) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { PhotoFiles.readBitmap(java.io.File(candidate.sourcePath), 1400) }
        }
    }
    val bitmap = imageResult?.getOrNull()
    val color = MaterialTheme.colorScheme.primary
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Adjust diagram") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Box(Modifier.fillMaxWidth().height(220.dp).background(MaterialTheme.colorScheme.surfaceContainer)) {
                bitmap?.let { image ->
                    Image(image.asImageBitmap(), "Full page with diagram boundary", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    Canvas(Modifier.matchParentSize()) {
                        val scale = min(size.width / image.width, size.height / image.height)
                        val width = image.width * scale; val height = image.height * scale
                        val x = (size.width - width) / 2; val y = (size.height - height) / 2
                        drawRect(color, Offset(x + horizontal.start * width, y + vertical.start * height),
                            Size((horizontal.endInclusive - horizontal.start) * width, (vertical.endInclusive - vertical.start) * height), style = Stroke(3.dp.toPx()))
                    }
                }
            }
            if (imageResult == null) Text("Loading photo…", style = MaterialTheme.typography.bodySmall)
            if (imageResult?.isFailure == true) Text("This photo could not be opened. Close this dialog and choose another saved photo.", color = MaterialTheme.colorScheme.error)
            Text("Left / right edges", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp))
            RangeSlider(horizontal, { if (it.endInclusive - it.start >= .01f) horizontal = it }, modifier = Modifier.testTag("diagram-horizontal").semantics { contentDescription = "Diagram left and right boundaries" })
            Text("Top / bottom edges", style = MaterialTheme.typography.labelLarge)
            RangeSlider(vertical, { if (it.endInclusive - it.start >= .01f) vertical = it }, modifier = Modifier.testTag("diagram-vertical").semantics { contentDescription = "Diagram top and bottom boundaries" })
            OutlinedTextField(caption, { caption = it.take(200) }, label = { Text("Caption") }, modifier = Modifier.fillMaxWidth().testTag("diagram-caption"))
            Text("Include axes, labels and arrow tips. The original photo stays unchanged.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        }
    }, confirmButton = {
        Button(onClick = { onSave(candidate.copy(caption = caption, bounds = CropBounds(horizontal.start, vertical.start, horizontal.endInclusive, vertical.endInclusive))) }, enabled = bitmap != null, modifier = Modifier.testTag("save-diagram-crop")) { Text("Save crop") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
internal fun DiagramsPanel(note: NoteDocument, vm: AppViewModel, busy: Boolean, modifier: Modifier = Modifier,
                          listState: LazyListState = rememberLazyListState()) {
    val context = LocalContext.current
    val files = remember(context) { DiagramFiles(context) }
    var editing by remember { mutableStateOf<NoteDiagram?>(null) }
    val used = remember(note.source) { DiagramReferences.ids(note.source).toSet() }
    Box(modifier.fillMaxWidth()) {
    LazyColumn(Modifier.fillMaxSize().testTag("diagrams-panel"), state = listState, contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 88.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Text("Diagrams", style = MaterialTheme.typography.headlineSmall)
            Text("Find diagrams with Qwen or ChatGPT, or select a region manually in Photos. Crops stay editable on this phone.", style = MaterialTheme.typography.bodyMedium)
        }
        if (note.diagrams.isEmpty()) item { Text("No diagrams yet. Open Photos to add one.") }
        items(note.diagrams, key = { it.id }) { diagram ->
            Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.medium) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    FileImage(files.file(note.id, diagram.imageName).path, Modifier.fillMaxWidth().height(180.dp))
                    Text(diagram.caption.ifBlank { "Diagram" }, style = MaterialTheme.typography.titleMedium)
                    Text(if (diagram.id in used) "In this note" else "Saved for reinsertion", style = MaterialTheme.typography.bodySmall)
                    var displayedWidth by remember(diagram.id, diagram.widthPercent) { mutableFloatStateOf(diagram.widthPercent.toFloat()) }
                    Text("Width: ${displayedWidth.roundToInt()}% of page", style = MaterialTheme.typography.labelLarge)
                    Slider(value = displayedWidth, onValueChange = { displayedWidth = it },
                        onValueChangeFinished = { vm.resizeDiagram(diagram.id, displayedWidth.roundToInt()) },
                        valueRange = 20f..100f, steps = 15, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("diagram-width-${diagram.id}")
                            .semantics { contentDescription = "Diagram width: ${diagram.caption.ifBlank { "Diagram" }}" })
                    Text("Keeps proportions. Applies to preview and exports.", style = MaterialTheme.typography.bodySmall)
                    FlowRow {
                        TextButton(onClick = { editing = diagram }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Crop / caption") }
                        if (diagram.id in used) TextButton(onClick = { vm.removeDiagram(diagram.id) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Remove from note") }
                        else TextButton(onClick = { vm.insertDiagram(diagram.id) }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Insert") }
                    }
                }
            }
        }
    }
    LastPageButton(listState, note.diagrams.isNotEmpty(), "Go to last diagram", "diagrams-last-page", Modifier.align(Alignment.BottomEnd).padding(20.dp))
    }
    editing?.let { diagram ->
        DiagramCropDialog(DiagramCandidate(diagram.id, files.file(note.id, diagram.sourceName).path, diagram.caption, diagram.bounds), { editing = null }) {
            vm.reviseDiagram(diagram.id, it.caption, it.bounds); editing = null
        }
    }
}
