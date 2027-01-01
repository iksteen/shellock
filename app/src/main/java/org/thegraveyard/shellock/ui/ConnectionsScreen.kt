package org.thegraveyard.shellock.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.session.SessionState
import org.thegraveyard.shellock.session.TerminalSession

val Protocol.label
    get() = when (this) {
        Protocol.SSH -> "SSH"
        Protocol.MOSH -> "Mosh"
        Protocol.TELNET -> "Telnet"
    }

@Composable
fun ConnectionsScreen(navigation: NavHostController) {
    val container = LocalContainer.current
    val connections by remember { container.database.connections().all() }.collectAsStateWithLifecycle(null)
    val sessions by container.sessions.sessions.collectAsStateWithLifecycle()
    var closing by remember { mutableStateOf<TerminalSession?>(null) }
    closing?.let { session ->
        ConfirmDialog("Close ${session.title}?", "Its file transfers stop as well.", "Close", onDismiss = { closing = null }) {
            container.sessions.close(session)
        }
    }
    Screen(
        "Shellock",
        floatingAction = {
            ExtendedFloatingActionButton(
                text = { Text("New connection") },
                icon = { AppIcon(R.drawable.ic_add, "New connection") },
                onClick = { navigation.navigate(EditConnection()) },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 96.dp)) {
            if (sessions.isNotEmpty()) {
                item { SectionTitle("Open sessions", Modifier.padding(horizontal = 16.dp)) }
                items(sessions, { it.id }) { session ->
                    SessionItem(session, onClick = { navigation.showSession(session.id) }) {
                        if (container.sessions.transfersOn(session) > 0) closing = session else container.sessions.close(session)
                    }
                }
                item { SectionTitle("Saved connections", Modifier.padding(horizontal = 16.dp)) }
            }
            items(connections.orEmpty(), { "connection-${it.id}" }) { connection ->
                ConnectionItem(
                    connection,
                    Modifier.clickable(onClickLabel = "Connect") { navigation.showSession(container.sessions.open(connection).id) },
                ) {
                    Row {
                        if (connection.protocol != Protocol.TELNET) {
                            IconButton({ navigation.navigate(FilesRoute(container.sessions.browse(connection).id)) }) {
                                AppIcon(R.drawable.ic_folder, "Browse files of ${connection.title}")
                            }
                        }
                        IconButton({ navigation.navigate(EditConnection(connection.id)) }) {
                            AppIcon(R.drawable.ic_edit, "Edit ${connection.title}")
                        }
                    }
                }
            }
            if (connections?.isEmpty() == true) {
                item { EmptyState("No connections yet", "Add a server to connect to with SSH, mosh or telnet.") }
            }
        }
    }
}

@Composable
fun ConnectionItem(connection: Connection, modifier: Modifier = Modifier, trailing: @Composable (() -> Unit)? = null) = ListItem(
    headlineContent = { Text(connection.title) },
    supportingContent = {
        Text(
            listOfNotNull(connection.username, connection.address.takeIf { it != connection.title }).joinToString("@").ifEmpty { connection.protocol.label },
            fontFamily = FontFamily.Monospace,
        )
    },
    overlineContent = {
        if (connection.protocol == Protocol.TELNET) {
            Text("Telnet · not encrypted", color = MaterialTheme.colorScheme.tertiary)
        } else {
            Text(connection.protocol.label)
        }
    },
    trailingContent = trailing,
    modifier = modifier,
)

fun describe(session: TerminalSession): String = when (val state = session.state) {
    is SessionState.Connecting -> if (session.question != null) "Waiting for your answer" else state.message
    SessionState.Connected -> if (session.reachable) "Connected" else "Waiting for the server…"
    SessionState.Paused -> if (session.detached) "Paused · tap to resume" else "Paused"
    is SessionState.Closed -> state.detail.ifEmpty { "Disconnected" }
}

@Composable
fun SessionItem(session: TerminalSession, modifier: Modifier = Modifier, onClick: () -> Unit, onClose: (() -> Unit)? = null) = ListItem(
    headlineContent = { Text(session.title) },
    supportingContent = { Text(describe(session)) },
    leadingContent = { AppIcon(R.drawable.ic_terminal, null) },
    trailingContent = onClose?.let { close ->
        {
            IconButton(close) {
                AppIcon(R.drawable.ic_close, if (session.isClosed) "Remove ${session.title}" else "Disconnect ${session.title}")
            }
        }
    },
    modifier = modifier.clickable(onClick = onClick),
)
