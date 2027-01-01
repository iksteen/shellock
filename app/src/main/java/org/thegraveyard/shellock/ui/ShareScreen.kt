package org.thegraveyard.shellock.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.session.FileBrowser

/** Where files that another app shared go: an open session's or a saved connection's files. */
@Composable
fun ShareScreen(navigation: NavHostController) {
    val container = LocalContainer.current
    val shared by container.shared.collectAsStateWithLifecycle()
    val connections by remember { container.database.connections().all() }.collectAsStateWithLifecycle(null)
    val sessions by container.sessions.sessions.collectAsStateWithLifecycle()
    val files = shared
    if (files == null) {
        androidx.compose.runtime.LaunchedEffect(Unit) { navigation.popBackStack() }
        return
    }
    fun cancel() {
        files.forEach { it.file.release() }
        container.shared.value = null
        navigation.popBackStack()
    }
    fun choose(browser: FileBrowser) {
        browser.shared = files
        container.shared.value = null
        navigation.navigate(FilesRoute(browser.id)) { popUpTo<ShareRoute> { inclusive = true } }
    }
    BackHandler { cancel() }
    val open = sessions.filter { !it.isClosed && it.connection.protocol != Protocol.TELNET && !it.detached }
    val servers = connections?.filter { it.protocol != Protocol.TELNET }.orEmpty()
    val single = files.singleOrNull()
    Screen(if (single != null) "Upload ${single.name}" else "Upload ${files.size} files", ::cancel) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            item { Hint("Choose where to upload, then the folder.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
            if (open.isNotEmpty()) {
                item { SectionTitle("Open sessions", Modifier.padding(horizontal = 16.dp)) }
                items(open, { it.id }) { session ->
                    SessionItem(session, onClick = { choose(container.sessions.browse(session)) })
                }
                item { SectionTitle("Saved connections", Modifier.padding(horizontal = 16.dp)) }
            }
            if (connections != null && servers.isEmpty()) {
                item { EmptyState("No servers yet", "Add an SSH or mosh connection first.") }
            }
            items(servers, { "connection-${it.id}" }) { connection ->
                ConnectionItem(connection, Modifier.clickable(onClickLabel = "Upload here") { choose(container.sessions.browse(connection)) })
            }
        }
    }
}
