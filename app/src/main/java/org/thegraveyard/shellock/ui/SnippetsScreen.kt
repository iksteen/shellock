package org.thegraveyard.shellock.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.data.Snippet

@Composable
fun SnippetsScreen() {
    val dao = LocalContainer.current.database.snippets()
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    val snippets by remember { dao.all() }.collectAsStateWithLifecycle(null)
    var editing by remember { mutableStateOf<Snippet?>(null) }
    Screen(
        "Snippets",
        floatingAction = {
            ExtendedFloatingActionButton(
                text = { Text("New snippet") },
                icon = { AppIcon(R.drawable.ic_add, "New snippet") },
                onClick = { editing = Snippet(name = "", text = "") },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 96.dp)) {
            items(snippets.orEmpty(), Snippet::id) { snippet ->
                ListItem(
                    headlineContent = { Text(snippet.name) },
                    supportingContent = {
                        Text(snippet.text, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    modifier = Modifier.clickable { editing = snippet },
                )
            }
            if (snippets?.isEmpty() == true) {
                item {
                    EmptyState(
                        "No snippets yet",
                        "Commands you use often. Run them from the session menu, or let a connection run them when it opens.",
                    )
                }
            }
        }
    }
    editing?.let { snippet ->
        SnippetDialog(
            snippet,
            onDismiss = { editing = null },
            onDelete = { scope.launchReporting(messages) { dao.delete(snippet.id) } },
            onSave = { scope.launchReporting(messages) { dao.save(it) } },
        )
    }
}

@Composable
private fun SnippetDialog(snippet: Snippet, onDismiss: () -> Unit, onDelete: () -> Unit, onSave: (Snippet) -> Unit) {
    var name by remember { mutableStateOf(snippet.name) }
    var text by remember { mutableStateOf(snippet.text) }
    var enter by remember { mutableStateOf(snippet.enter) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (snippet.id == 0L) "New snippet" else "Edit snippet") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NameField(name, { name = it }, "Name (optional)", text.lineSequence().first().take(30))
                CodeField(text, { text = it }, "Command", Modifier.heightIn(min = 100.dp, max = 220.dp), singleLine = false)
                SwitchRow("Press Enter at the end", null, enter) { enter = it }
                Hint("Do not put passwords here: snippets are not stored in the vault.")
            }
        },
        confirmButton = {
            TextButton({
                val title = name.trim().ifEmpty { text.trim().lineSequence().first().take(30) }
                onSave(snippet.copy(name = title, text = text.trimEnd('\n'), enter = enter))
                onDismiss()
            }, enabled = text.isNotBlank()) { Text("Save") }
        },
        dismissButton = {
            if (snippet.id != 0L) {
                TextButton({
                    onDelete()
                    onDismiss()
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            }
            TextButton(onDismiss) { Text("Cancel") }
        },
    )
}
