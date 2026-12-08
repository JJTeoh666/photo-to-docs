package com.jjteo.phototodocs.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.jjteo.phototodocs.AppViewModel
import com.jjteo.phototodocs.gemini.GeminiUiState
import java.text.DateFormat
import java.util.Date

/** Key entry and model choice for Gemini. Shown inside the AI provider card when Gemini is selected. */
@Composable
internal fun GeminiSettings(vm: AppViewModel, state: GeminiUiState) {
    // Plain remember, not rememberSaveable: a typed key must never be written into saved instance state.
    var draft by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    var modelMenu by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    fun save() { if (draft.isNotBlank()) { vm.saveGeminiKey(draft); draft = ""; visible = false } }

    Text("Gemini API key", style = MaterialTheme.typography.titleMedium)
    Text("Create a free key in Google AI Studio, restrict it to the Generative Language API, and paste it here. " +
        "The key is encrypted on this phone and is only sent to Google with your requests.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    TextButton(onClick = vm::openGeminiKeyPage, modifier = Modifier.heightIn(min = 48.dp).testTag("gemini-get-key")) { Text("Get a key in Google AI Studio") }
    state.keyHint?.let { hint ->
        Text("Saved key ending $hint", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("gemini-saved-key"))
    }
    OutlinedTextField(
        value = draft, onValueChange = { draft = it.trim() }, singleLine = true, enabled = !state.working,
        label = { Text(if (state.hasKey) "Replace API key" else "API key") },
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { save() }),
        trailingIcon = { if (draft.isNotEmpty()) TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") } },
        modifier = Modifier.fillMaxWidth().testTag("gemini-key"),
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(onClick = ::save, enabled = !state.working && draft.isNotBlank(),
            modifier = Modifier.heightIn(min = 48.dp).testTag("gemini-save")) { Text("Save & check key") }
        TextButton(onClick = { clipboard.getText()?.text?.trim()?.let { draft = it } }, enabled = !state.working,
            modifier = Modifier.heightIn(min = 48.dp).testTag("gemini-paste")) { Text("Paste") }
    }
    Text(state.status, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("gemini-status"))
    if (state.working) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        OutlinedButton(onClick = vm::cancelGemini, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
    }
    if (state.hasKey) {
        Box {
            OutlinedButton(onClick = { modelMenu = true }, enabled = !state.working && state.models.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("gemini-model")) {
                Text(state.models.find { it.id == state.model }?.name ?: state.model ?: "Choose a model")
            }
            DropdownMenu(expanded = modelMenu, onDismissRequest = { modelMenu = false }) {
                state.models.forEach { model ->
                    DropdownMenuItem(text = { Column { Text(model.name); Text(model.id, style = MaterialTheme.typography.bodySmall) } },
                        onClick = { modelMenu = false; vm.selectGeminiModel(model.id) })
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Button(onClick = vm::testGemini, enabled = !state.working && state.ready,
                modifier = Modifier.heightIn(min = 48.dp).testTag("gemini-test")) { Text("Test connection") }
            TextButton(onClick = vm::loadGeminiModels, enabled = !state.working,
                modifier = Modifier.heightIn(min = 48.dp).testTag("gemini-load")) { Text("Load models") }
        }
        Text("The test sends one short request and counts against your key's quota.", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        state.verifiedAt?.let { time ->
            Text("Verified with ${state.models.find { it.id == state.model }?.name ?: state.model} · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time))}",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("gemini-verified"))
        }
        TextButton(onClick = { remove = true }, enabled = !state.working, modifier = Modifier.heightIn(min = 48.dp).testTag("gemini-remove")) { Text("Remove key") }
    }
    if (remove) AlertDialog(onDismissRequest = { remove = false }, title = { Text("Remove Gemini key?") },
        text = { Text("Delete the saved key from this phone. The key still works in Google AI Studio until you delete it there. Your notes stay saved.") },
        confirmButton = { TextButton(onClick = { remove = false; vm.removeGeminiKey() }, modifier = Modifier.testTag("gemini-remove-confirm")) { Text("Remove") } },
        dismissButton = { TextButton(onClick = { remove = false }) { Text("Cancel") } })
}
