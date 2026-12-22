package org.thegraveyard.shellock.keybar

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.ui.AppIcon
import org.thegraveyard.shellock.ui.Choice
import org.thegraveyard.shellock.ui.CodeField
import org.thegraveyard.shellock.ui.ConfirmDialog
import org.thegraveyard.shellock.ui.Hint
import org.thegraveyard.shellock.ui.LocalContainer
import org.thegraveyard.shellock.ui.LocalDragScroll
import org.thegraveyard.shellock.ui.LocalMessages
import org.thegraveyard.shellock.ui.ReorderItems
import org.thegraveyard.shellock.ui.Screen
import org.thegraveyard.shellock.ui.launchReporting
import org.thegraveyard.shellock.ui.moved
import org.thegraveyard.shellock.ui.rememberDragScroll
import org.thegraveyard.shellock.ui.verticalDragScroll

@Composable
fun KeyBarEditorScreen(onBack: () -> Unit) {
    val store = LocalContainer.current.settings
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    val settings by store.settings.collectAsStateWithLifecycle()
    // Shown in the new order at once, before the settings are saved.
    var keys by remember { mutableStateOf(settings.keyBar) }
    LaunchedEffect(settings.keyBar) { keys = settings.keyBar }
    var editing by remember { mutableStateOf<Int?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    fun save(new: List<BarKey>) {
        keys = new
        scope.launchReporting(messages) { store.update { it.copy(keyBar = new) } }
    }

    Screen(
        "Key bar", onBack,
        actions = { TextButton({ confirmReset = true }, enabled = keys != DefaultKeyBar) { Text("Reset") } },
        floatingAction = {
            ExtendedFloatingActionButton(
                text = { Text("Add key") },
                icon = { AppIcon(R.drawable.ic_add, "Add key") },
                onClick = { editing = keys.size },
            )
        },
    ) { padding ->
        val area = rememberDragScroll()
        CompositionLocalProvider(LocalDragScroll provides area) {
            Column(Modifier.fillMaxSize().padding(padding).verticalDragScroll(area).padding(bottom = 96.dp)) {
                ReorderItems(keys, label = { it.label }, onMove = { from, to -> save(keys.moved(from, to)) }) { index, key, reorder ->
                    ListItem(
                        leadingContent = { reorder.handle() },
                        headlineContent = { Text(key.label, fontFamily = FontFamily.Monospace) },
                        supportingContent = {
                            if (key.alternates.isNotEmpty()) {
                                Text(key.alternates.joinToString("  ") { it.label }, fontFamily = FontFamily.Monospace, maxLines = 1)
                            }
                        },
                        modifier = Modifier.clickable { editing = index }.then(reorder.semantics),
                    )
                }
            }
        }
    }
    editing?.let { index ->
        BarKeyDialog(
            keys.getOrNull(index),
            onDismiss = { editing = null },
            onDelete = { save(keys.filterIndexed { i, _ -> i != index }) },
            onSave = { new -> save(if (index < keys.size) keys.mapIndexed { i, old -> if (i == index) new else old } else keys + new) },
        )
    }
    if (confirmReset) {
        ConfirmDialog("Reset the key bar?", "Your own keys and their order are replaced by the default ones.", "Reset", { confirmReset = false }) {
            save(DefaultKeyBar)
        }
    }
}

@Composable
private fun BarKeyDialog(key: BarKey?, onDismiss: () -> Unit, onDelete: () -> Unit, onSave: (BarKey) -> Unit) {
    var action by remember { mutableStateOf(key?.action ?: KeyAction.Text("")) }
    var name by remember { mutableStateOf(key?.name.orEmpty()) }
    var alternates by remember { mutableStateOf(key?.alternates.orEmpty()) }
    var editingAlternate by remember { mutableStateOf<Int?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (key == null) "Add key" else "Edit key") },
        text = {
            val area = rememberDragScroll()
            CompositionLocalProvider(LocalDragScroll provides area) {
                Column(Modifier.verticalDragScroll(area), Arrangement.spacedBy(8.dp)) {
                    ActionEditor(action) { action = it }
                    CodeField(name, { name = it }, "Label (optional)", placeholder = action.label)
                    Text("Long press", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                    if (alternates.isEmpty()) Hint("Hold the key, slide to a symbol and let go.")
                    ReorderItems(alternates, label = { it.label }, onMove = { from, to -> alternates = alternates.moved(from, to) }) { index, alternate, reorder ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            reorder.handle()
                            Text(
                                alternate.label,
                                Modifier.weight(1f).clickable { editingAlternate = index }.then(reorder.semantics).padding(vertical = 12.dp),
                                fontFamily = FontFamily.Monospace,
                            )
                            IconButton({ alternates = alternates.filterIndexed { i, _ -> i != index } }) {
                                AppIcon(R.drawable.ic_close, "Remove ${alternate.label}")
                            }
                        }
                    }
                    TextButton({ editingAlternate = alternates.size }) { Text("Add to long press") }
                }
            }
        },
        confirmButton = {
            TextButton({
                onSave(BarKey(action, name.trim().ifEmpty { null }, alternates))
                onDismiss()
            }, enabled = action.isComplete) { Text("Save") }
        },
        dismissButton = {
            if (key != null) {
                TextButton({
                    onDelete()
                    onDismiss()
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            }
            TextButton(onDismiss) { Text("Cancel") }
        },
    )
    editingAlternate?.let { index ->
        var alternate by remember(index) { mutableStateOf(alternates.getOrNull(index) ?: KeyAction.Text("")) }
        AlertDialog(
            onDismissRequest = { editingAlternate = null },
            title = { Text("Long press") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { ActionEditor(alternate, inLongPress = true) { alternate = it } } },
            confirmButton = {
                TextButton({
                    alternates = alternates.take(index) + alternate + alternates.drop(index + 1)
                    editingAlternate = null
                }, enabled = alternate.isComplete) { Text("OK") }
            },
            dismissButton = { TextButton({ editingAlternate = null }) { Text("Cancel") } },
        )
    }
}

private val KeyAction.isComplete
    get() = when (this) {
        is KeyAction.Text -> text.isNotEmpty()
        is KeyAction.Combo -> char.codePointCount(0, char.length) == 1 && (ctrl || alt)
        is KeyAction.Special, is KeyAction.Sticky, KeyAction.Keypad -> true
    }

private enum class ActionKind(val label: String, val default: KeyAction) {
    TEXT("Text", KeyAction.Text("")),
    SPECIAL("Key", KeyAction.Special(SpecialKey.ESCAPE)),
    COMBO("Combination", KeyAction.Combo("c")),
    STICKY("Modifier", KeyAction.Sticky(StickyKey.CTRL)),
    KEYPAD("Keypad", KeyAction.Keypad),
}

private val KeyAction.kind
    get() = when (this) {
        is KeyAction.Text -> ActionKind.TEXT
        is KeyAction.Special -> ActionKind.SPECIAL
        is KeyAction.Combo -> ActionKind.COMBO
        is KeyAction.Sticky -> ActionKind.STICKY
        KeyAction.Keypad -> ActionKind.KEYPAD
    }

@Composable
private fun ActionEditor(action: KeyAction, inLongPress: Boolean = false, onChange: (KeyAction) -> Unit) {
    // A keypad opens with a tap, so it cannot be picked from a long press.
    val kinds = if (inLongPress) ActionKind.entries - ActionKind.KEYPAD else ActionKind.entries
    Choice("Type", kinds, action.kind, { if (it != action.kind) onChange(it.default) }) { it.label }
    when (action) {
        is KeyAction.Text -> CodeField(action.text, { onChange(KeyAction.Text(it)) }, "Symbol or text")

        is KeyAction.Special -> {
            Choice("Key", SpecialKey.entries, action.key, { onChange(action.copy(key = it)) }) { it.label }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Toggle("Ctrl", action.ctrl) { onChange(action.copy(ctrl = it)) }
                Toggle("Alt", action.alt) { onChange(action.copy(alt = it)) }
                Toggle("Shift", action.shift) { onChange(action.copy(shift = it)) }
            }
        }

        is KeyAction.Combo -> {
            CodeField(action.char, { onChange(action.copy(char = it.trim())) }, "Character", error = action.char.length > 2)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Toggle("Ctrl", action.ctrl) { onChange(action.copy(ctrl = it)) }
                Toggle("Alt", action.alt) { onChange(action.copy(alt = it)) }
            }
        }

        is KeyAction.Sticky -> Choice("Modifier", StickyKey.entries, action.key, { onChange(KeyAction.Sticky(it)) }) { it.label }

        KeyAction.Keypad -> Hint("Tap it to open or close a pad with the arrows, Home, End, PgUp and PgDn. Drag its centre to move it, and double-tap there to put it back.")
    }
}

@Composable
private fun Toggle(label: String, on: Boolean, onChange: (Boolean) -> Unit) = FilterChip(on, { onChange(!on) }, { Text(label) })
