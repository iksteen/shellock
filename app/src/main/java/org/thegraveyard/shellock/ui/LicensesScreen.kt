package org.thegraveyard.shellock.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.thegraveyard.shellock.data.Licenses
import org.thegraveyard.shellock.data.paragraphs

@Composable
private fun rememberLicenses(): Licenses? {
    val context = LocalContext.current
    return produceState<Licenses?>(null) { value = Licenses.load(context) }.value
}

@Composable
fun LicensesScreen(onBack: () -> Unit, onOpen: (index: Int) -> Unit) {
    val licenses = rememberLicenses()
    Screen("Licences", onBack) { padding ->
        // Not before it is loaded, so that the list returns to where it was.
        if (licenses == null) return@Screen
        val sections = remember(licenses) { licenses.components.withIndex().groupBy { it.value.section } }
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            for ((section, components) in sections) {
                item { SectionTitle(section.label, Modifier.padding(horizontal = 16.dp)) }
                items(components, { it.index }) { (index, component) ->
                    ListItem(
                        headlineContent = { Text(component.name) },
                        supportingContent = { Text(component.license) },
                        modifier = Modifier.clickable { onOpen(index) },
                    )
                }
            }
        }
    }
}

@Composable
fun LicenseScreen(index: Int, onBack: () -> Unit) {
    val licenses = rememberLicenses()
    val component = licenses?.components?.get(index)
    val uris = LocalUriHandler.current
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    Screen(component?.name.orEmpty(), onBack) { padding ->
        if (component == null) return@Screen
        val text = remember(component) { component.texts.map { paragraphs(licenses.texts[it]) } }
        SelectionContainer(Modifier.padding(padding)) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Text(component.license, style = MaterialTheme.typography.titleMedium) }
                if (component.version.isNotEmpty()) item { Hint(component.version) }
                if (component.url.isNotEmpty()) {
                    item {
                        Text(
                            component.url,
                            Modifier.clickable {
                                runCatching { uris.openUri(component.url) }.onFailure { scope.launch { messages.showSnackbar("No app can open this link") } }
                            }.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                text.forEachIndexed { number, paragraphs ->
                    if (number > 0) item { HorizontalDivider() }
                    items(paragraphs) { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}
