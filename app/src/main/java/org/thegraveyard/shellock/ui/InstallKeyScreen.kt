package org.thegraveyard.shellock.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.SshKey
import org.thegraveyard.shellock.session.KeyInstallation

/** Choose a server, get through the login, and end up with a key that works there. */
@Composable
fun InstallKeyScreen(id: Long, navigation: NavHostController) {
    val container = LocalContainer.current
    val manager = container.sessions
    val key by produceState<SshKey?>(null, id) { value = container.database.keys().get(id) }
    val current = key ?: return
    val installation = manager.installation?.takeIf { it.key.id == id }
    if (installation == null) {
        ChooseServer(current, navigation) { manager.install(current, it) }
        return
    }
    fun close() {
        // From the list, back to it. Once done, there is nothing left to choose.
        if (installation.established) navigation.popBackStack()
        manager.endInstallation()
    }
    BackHandler { close() }
    ConnectScreen(
        installation,
        onClose = ::close,
        onRetry = { manager.retryInstallation(installation) },
        onNavigate = { navigation.navigate(it) },
    ) { Installed(installation, navigation, ::close) }
}

@Composable
private fun ChooseServer(key: SshKey, navigation: NavHostController, onChoose: (Connection) -> Unit) {
    val container = LocalContainer.current
    val connections by remember { container.database.connections().all() }.collectAsStateWithLifecycle(null)
    val servers = connections?.filter { it.protocol != Protocol.TELNET } ?: return
    Screen("Install on a server", navigation::popBackStack) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding)) {
            item {
                Hint(
                    "Logs in once and adds “${key.name}” to ~/.ssh/authorized_keys there. The private key stays on this device.",
                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            if (servers.isEmpty()) {
                item { EmptyState("No servers yet", "Add an SSH or mosh connection first, then come back here.") }
            }
            items(servers, { it.id }) { ConnectionItem(it, Modifier.clickable(onClickLabel = "Install the key") { onChoose(it) }) }
            item {
                OutlinedButton({ navigation.navigate(EditConnection()) }, Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("New connection")
                }
            }
        }
    }
}

@Composable
private fun Installed(installation: KeyInstallation, navigation: NavHostController, onClose: () -> Unit) {
    val manager = LocalContainer.current.sessions
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    val (key, connection) = installation.key to installation.connection
    StepTitle(if (installation.already) "The key was already there" else "The key is installed")
    Text("“${key.name}” is in ~/.ssh/authorized_keys on ${connection.title}.")
    when (installation.accepted) {
        true -> Text("The server accepts it.")
        null -> Hint("Whether the server accepts it could not be checked.")
        false -> Problem(
            "But the server does not accept it. It may not allow this type of key, use another file, " +
                "or distrust ~/.ssh because others can write to it.",
        )
    }
    if (installation.accepted != false) Button({
        scope.launchReporting(messages) {
            val updated = manager.useInstalledKey(installation)
            navigation.showSession(manager.open(updated).id)
            manager.endInstallation()
        }
    }, Modifier.fillMaxWidth()) { Text("Connect with this key") }
    if (installation.accepted != false) Hint("This connection then uses the key from now on.")
    OutlinedButton(onClose, Modifier.fillMaxWidth()) { Text("Done") }
}
