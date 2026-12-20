package org.thegraveyard.shellock.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.data.BackgroundPolicy
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Echo
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.Snippet
import org.thegraveyard.shellock.vault.Secret

val BackgroundPolicy.label
    get() = when (this) {
        BackgroundPolicy.ASK -> "Ask, otherwise keep running"
        BackgroundPolicy.KEEP -> "Keep running"
        BackgroundPolicy.DISCONNECT -> "Disconnect"
    }

private val portRange = Regex("""\d{1,5}(:\d{1,5})?""")

private fun validPorts(text: String) = text.isBlank() ||
    portRange.matches(text.trim()) && text.trim().split(':').all { it.toInt() in 1..65535 }

@Composable
fun ConnectionEditScreen(id: Long, navigation: NavHostController) {
    val container = LocalContainer.current
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf<Connection?>(null) }
    var form by remember { mutableStateOf(Connection()) }
    var port by remember { mutableStateOf("") }
    var password by remember { mutableStateOf<PasswordEdit>(PasswordEdit.Keep) }
    var startup by remember { mutableStateOf<List<Snippet>>(emptyList()) }
    var showErrors by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var addingSnippet by remember { mutableStateOf(false) }
    val default by container.settings.settings.collectAsStateWithLifecycle()
    val canAddToLauncher = remember { container.shortcuts.isSupported }
    val identities by remember { container.database.identities().all() }.collectAsStateWithLifecycle(emptyList())
    val keys by remember { container.database.keys().all() }.collectAsStateWithLifecycle(emptyList())
    val snippets by remember { container.database.snippets().all() }.collectAsStateWithLifecycle(emptyList())
    val canSaveSessions by container.vault.canSealForLater.collectAsStateWithLifecycle(null)

    LaunchedEffect(id) {
        if (loaded != null) return@LaunchedEffect
        val stored = container.database.connections().get(id) ?: Connection()
        startup = container.database.connections().startupSnippets(id)
        form = stored
        port = stored.port.takeIf { it != stored.protocol.defaultPort }?.toString().orEmpty()
        // Last, because it shows the form: what is saved must be complete.
        loaded = stored
    }
    if (loaded == null) return
    if (password is PasswordEdit.Replace) SecureWindow()

    val portNumber = if (port.isBlank()) form.protocol.defaultPort else port.toIntOrNull()?.takeIf { it in 1..65535 }
    val moshPortsValid = validPorts(form.moshPorts.orEmpty())
    val valid = form.host.isNotBlank() && portNumber != null && (moshPortsValid || form.protocol != Protocol.MOSH)

    fun save(connect: Boolean = false) {
        showErrors = true
        if (!valid) return
        scope.launchReporting(messages) {
            val sealed = when (val edit = password) {
                PasswordEdit.Keep -> form.password
                is PasswordEdit.Replace -> edit.text.takeIf { it.isNotEmpty() }?.let { text ->
                    container.vault.access { it.seal(Secret.PASSWORD, text.toByteArray()) }
                }
            }
            val connection = form.copy(
                name = form.name.trim(),
                host = form.host.trim(),
                port = checkNotNull(portNumber),
                username = form.username?.trim()?.ifEmpty { null },
                password = sealed,
                moshServer = form.moshServer?.trim()?.ifEmpty { null },
                // Only wrong when it cannot be seen either.
                moshPorts = form.moshPorts?.trim()?.ifEmpty { null }?.takeIf { moshPortsValid },
            )
            val saved = container.database.connections().save(connection, startup.map(Snippet::id))
            if (connect) {
                navigation.showSession(container.sessions.open(connection.copy(id = saved)).id)
            } else {
                navigation.popBackStack()
            }
        }
    }

    FormScreen(
        if (id == 0L) "New connection" else "Edit connection",
        onBack = navigation::popBackStack,
        actions = { TextButton({ save() }) { Text("Save") } },
    ) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            Protocol.entries.forEachIndexed { index, protocol ->
                SegmentedButton(
                    selected = form.protocol == protocol,
                    onClick = { form = form.copy(protocol = protocol) },
                    shape = SegmentedButtonDefaults.itemShape(index, Protocol.entries.size),
                ) { Text(protocol.label) }
            }
        }
        if (form.protocol == Protocol.TELNET) {
            Text(
                "Telnet is not encrypted: anyone on the network can read what you type, including passwords.",
                color = MaterialTheme.colorScheme.tertiary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        CodeField(
            form.host, { form = form.copy(host = it) }, "Host",
            placeholder = "server.example.org", error = showErrors && form.host.isBlank(), keyboard = KeyboardType.Uri,
        )
        CodeField(
            port, { port = it }, if (form.protocol == Protocol.MOSH) "SSH port" else "Port",
            placeholder = form.protocol.defaultPort.toString(), error = portNumber == null, keyboard = KeyboardType.Number,
        )
        NameField(form.name, { form = form.copy(name = it) }, "Name (optional)", form.host)

        if (id == 0L) {
            Button({ save(connect = true) }, Modifier.fillMaxWidth()) { Text("Save and connect") }
            Hint(
                if (form.protocol == Protocol.TELNET) {
                    "Only the host is required."
                } else {
                    "Only the host is required. Shellock takes you through the rest, and can save your answers here."
                },
            )
        }

        if (id != 0L && canAddToLauncher) {
            OutlinedButton({
                scope.launchReporting(messages) {
                    val added = loaded?.let { container.shortcuts.add(it) } ?: return@launchReporting
                    if (!added) messages.showSnackbar("Your home screen does not accept shortcuts")
                }
            }, Modifier.fillMaxWidth()) { Text("Add to home screen") }
            Hint("An icon that connects, or returns to the session if it is still open.")
        }

        SectionTitle("Login")
        Choice(
            "Identity", listOf(null) + identities, identities.find { it.id == form.identityId },
            { form = form.copy(identityId = it?.id) },
        ) { it?.name ?: "None" }
        val identity = identities.find { it.id == form.identityId }
        Hint(
            if (identity == null) {
                "Anything you leave empty is asked for when connecting."
            } else {
                "Fill in a field below only to use something else than the identity."
            },
        )
        CodeField(form.username.orEmpty(), { form = form.copy(username = it) }, "Username", placeholder = identity?.username)
        SavedPasswordField(form.password != null, password, { password = it }, "Password", "Saved in the vault")
        if (form.protocol == Protocol.TELNET) {
            SwitchRow(
                "Log in automatically",
                "Types the username and password at the login prompts. They are sent unencrypted.",
                form.telnetAutoLogin,
            ) { form = form.copy(telnetAutoLogin = it) }
        } else {
            Choice("Key", listOf(null) + keys, keys.find { it.id == form.keyId }, { form = form.copy(keyId = it?.id) }) {
                it?.name ?: if (identity?.keyId != null) "From the identity" else "None"
            }
        }

        SectionTitle("Run after connecting")
        startup.forEachIndexed { index, snippet ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${index + 1}. ${snippet.name}", Modifier.weight(1f))
                IconButton({ startup = startup.toMutableList().apply { add(index - 1, removeAt(index)) } }, enabled = index > 0) {
                    AppIcon(R.drawable.ic_up, "Move ${snippet.name} up")
                }
                IconButton({ startup = startup.filterIndexed { i, _ -> i != index } }) {
                    AppIcon(R.drawable.ic_close, "Remove ${snippet.name}")
                }
            }
        }
        if (startup.isEmpty()) Hint("Snippets that are typed for you once the connection is open.")
        if (form.protocol == Protocol.TELNET) {
            Hint("With telnet only the prompt shows that the login is over: they wait for a line that ends with $, #, % or >. After any other prompt, run them from the session menu.")
        }
        if (snippets.isNotEmpty()) {
            Choice("Add a snippet", listOf(null) + snippets, null, { if (it != null) startup = startup + it }) { it?.name ?: "Choose…" }
        }
        OutlinedButton({ addingSnippet = true }, Modifier.fillMaxWidth()) { Text("New snippet") }

        if (form.protocol == Protocol.MOSH) {
            SectionTitle("Mosh")
            Hint("Mosh pauses when Shellock goes to the background and continues when you return.")
            if (canSaveSessions == false) {
                Hint("To also continue after Android has closed Shellock, the session has to be saved in the vault, which is not set up for that yet.")
                TextButton({ scope.launchReporting(messages) { container.vault.unlock() } }) { Text("Set up the vault") }
            }
            CodeField(
                form.moshServer.orEmpty(), { form = form.copy(moshServer = it) }, "Server command",
                placeholder = "mosh-server",
            )
            CodeField(
                form.moshPorts.orEmpty(), { form = form.copy(moshPorts = it) }, "UDP ports",
                placeholder = "60000:61000", supporting = "One port, or a range such as 60000:60010",
                error = !moshPortsValid,
            )
            Choice(
                "Show typed text immediately", Echo.entries, form.moshEcho, { form = form.copy(moshEcho = it) },
            ) {
                when (it) {
                    Echo.ADAPTIVE -> "When the connection is slow"
                    Echo.ALWAYS -> "Always"
                    Echo.NEVER -> "Never"
                }
            }
        } else {
            SectionTitle("When leaving the session")
            Choice(
                "In the background", listOf(null) + BackgroundPolicy.entries, form.backgroundPolicy,
                { form = form.copy(backgroundPolicy = it) },
            ) { it?.label ?: "Default: ${default.backgroundPolicy.label.lowercase()}" }
        }

        SectionTitle("Clipboard")
        Choice(
            "Let programs copy", listOf(null, true, false), form.remoteCopy, { form = form.copy(remoteCopy = it) },
            supporting = "Whether programs on this server can put text on your clipboard. They can never read it.",
        ) {
            when (it) {
                null -> "Default: ${if (default.remoteCopy) "yes" else "no"}"
                true -> "Yes"
                false -> "No"
            }
        }

        if (id != 0L) {
            TextButton({ confirmDelete = true }) { Text("Delete connection", color = MaterialTheme.colorScheme.error) }
        }
    }
    if (addingSnippet) {
        SnippetDialog(Snippet(name = "", text = ""), onDismiss = { addingSnippet = false }) {
            scope.launchReporting(messages) { startup = startup + it.copy(id = container.database.snippets().save(it)) }
        }
    }
    if (confirmDelete) {
        ConfirmDialog("Delete connection?", "“${form.title}” will be removed.", "Delete", { confirmDelete = false }) {
            scope.launchReporting(messages) {
                container.database.connections().delete(id)
                navigation.popBackStack()
            }
        }
    }
}
