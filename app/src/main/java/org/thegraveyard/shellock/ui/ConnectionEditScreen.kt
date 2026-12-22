package org.thegraveyard.shellock.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.data.BackgroundPolicy
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Echo
import org.thegraveyard.shellock.data.MoshListen
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.Route
import org.thegraveyard.shellock.data.RouteHop
import org.thegraveyard.shellock.data.RouteWithHops
import org.thegraveyard.shellock.data.Routing
import org.thegraveyard.shellock.data.Snippet
import org.thegraveyard.shellock.session.matches
import org.thegraveyard.shellock.vault.Secret

val BackgroundPolicy.label
    get() = when (this) {
        BackgroundPolicy.ASK -> "Ask, otherwise keep running"
        BackgroundPolicy.KEEP -> "Keep running"
        BackgroundPolicy.DISCONNECT -> "Disconnect"
    }

private val portRange = Regex("""\d{1,5}(:\d{1,5})?""")

/** A year, in hours. */
private const val MAX_MOSH_TIMEOUT = 8784

private fun validPorts(text: String) = text.isBlank() ||
    portRange.matches(text.trim()) && text.trim().split(':').all { it.toInt() in 1..65535 }

/** Which route is being edited: the connection's own host, or another route; -1 is a new one. */
private sealed interface RouteEdit {
    data object Own : RouteEdit

    data class Other(val index: Int) : RouteEdit
}

@Composable
fun ConnectionEditScreen(id: Long, navigation: NavHostController) {
    val container = LocalContainer.current
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf<Connection?>(null) }
    var form by remember { mutableStateOf(Connection()) }
    var port by remember { mutableStateOf("") }
    var moshTimeout by remember { mutableStateOf("") }
    var password by remember { mutableStateOf<PasswordEdit>(PasswordEdit.Keep) }
    var startup by remember { mutableStateOf<List<Snippet>>(emptyList()) }
    var showErrors by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var addingSnippet by remember { mutableStateOf(false) }
    var routing by remember { mutableStateOf(Routing()) }
    var routeEdit by remember { mutableStateOf<RouteEdit?>(null) }
    val hopEditing = remember { HopEditing() }
    /** Connections that jump through this one, which deleting it would break. */
    var dependents by remember { mutableStateOf<List<Connection>>(emptyList()) }
    val default by container.settings.settings.collectAsStateWithLifecycle()
    val canAddToLauncher = remember { container.shortcuts.isSupported }
    val identities by remember { container.database.identities().all() }.collectAsStateWithLifecycle(emptyList())
    val keys by remember { container.database.keys().all() }.collectAsStateWithLifecycle(emptyList())
    val snippets by remember { container.database.snippets().all() }.collectAsStateWithLifecycle(emptyList())

    LaunchedEffect(id) {
        if (loaded != null) return@LaunchedEffect
        val stored = container.database.connections().get(id) ?: Connection()
        startup = container.database.connections().startupSnippets(id)
        routing = container.database.connections().routing(id)
        form = stored
        port = stored.port.takeIf { it != stored.protocol.defaultPort }?.toString().orEmpty()
        moshTimeout = stored.moshTimeout?.toString().orEmpty()
        // Last, because it shows the form: what is saved must be complete.
        loaded = stored
    }
    if (loaded == null) return
    if (password is PasswordEdit.Replace) SecureWindow()

    val portNumber = if (port.isBlank()) form.protocol.defaultPort else port.toIntOrNull()?.takeIf { it in 1..65535 }
    val moshPortsValid = validPorts(form.moshPorts.orEmpty())
    val moshTimeoutValid = moshTimeout.isBlank() || moshTimeout.trim().toIntOrNull() in 1..MAX_MOSH_TIMEOUT
    val valid = form.host.isNotBlank() && portNumber != null && (moshPortsValid && moshTimeoutValid || form.protocol != Protocol.MOSH)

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
                moshTimeout = moshTimeout.trim().toIntOrNull()?.takeIf { moshTimeoutValid },
                moshCommand = form.moshCommand?.trim()?.ifEmpty { null },
            )
            val saved = container.database.connections().save(connection, startup.map(Snippet::id), routing)
            if (connect) {
                navigation.showSession(container.sessions.open(connection.copy(id = saved)).id)
            } else {
                navigation.popBackStack()
            }
        }
    }

    val ownRoute = RouteWithHops(Route(name = "Anywhere else", host = form.host, port = portNumber ?: form.protocol.defaultPort), routing.hops)
    val named = { other: RouteWithHops -> other.route.title }
    when (val edit = routeEdit) {
        null -> {}
        RouteEdit.Own -> {
            RouteEditor(
                ownRoute, isDefault = true, form,
                others = routing.routes.map { named(it) to it },
                onBack = { routeEdit = null }, onDelete = null, onNavigate = { navigation.navigate(it) },
            ) { done ->
                routeEdit = null
                form = form.copy(host = done.route.host)
                port = done.route.port.takeIf { it != form.protocol.defaultPort }?.toString().orEmpty()
                routing = routing.copy(hops = done.hops)
            }
            return
        }
        is RouteEdit.Other -> {
            val index = edit.index
            val initial = routing.routes.getOrNull(index)
                ?: RouteWithHops(Route(port = form.protocol.defaultPort), emptyList())
            val others = routing.routes.filterIndexed { i, _ -> i != index }.map { named(it) to it } + ("Anywhere else" to ownRoute)
            RouteEditor(
                initial, isDefault = false, form, others,
                onBack = { routeEdit = null },
                onDelete = if (index >= 0) {
                    {
                        routeEdit = null
                        routing = routing.copy(routes = routing.routes.filterIndexed { i, _ -> i != index })
                    }
                } else {
                    null
                },
                onNavigate = { navigation.navigate(it) },
            ) { done ->
                routeEdit = null
                routing = routing.copy(
                    routes = if (index >= 0) routing.routes.mapIndexed { i, old -> if (i == index) done else old } else routing.routes + done,
                )
            }
            return
        }
    }
    if (showHopEditor(hopEditing, routing.hops) { routing = routing.copy(hops = it) }) return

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
        NameField(form.name, { form = form.copy(name = it) }, "Name (optional)", form.host)
        if (routing.routes.isEmpty()) {
            CodeField(
                form.host, { form = form.copy(host = it) }, "Host",
                placeholder = "server.example.org", error = showErrors && form.host.isBlank(), keyboard = KeyboardType.Uri,
            )
            CodeField(
                port, { port = it }, if (form.protocol == Protocol.MOSH) "SSH port" else "Port",
                placeholder = form.protocol.defaultPort.toString(), error = portNumber == null, keyboard = KeyboardType.Number,
            )
            if (routing.hops.isNotEmpty()) SectionTitle("Through")
            HopChain(routing.hops, "${form.host.ifBlank { "host" }} : ${portNumber ?: form.protocol.defaultPort}", id, hopEditing) {
                routing = routing.copy(hops = it)
            }
            OutlinedButton({ routeEdit = RouteEdit.Other(-1) }, Modifier.fillMaxWidth()) { Text("Use another host on certain networks") }
        } else {
            SectionTitle("Where to connect")
            Hint("Shellock uses the first route that matches the network you're on. Each route has its own host and jump chain.")
            val network by container.sessions.network.state.collectAsStateWithLifecycle()
            val current = routing.routes.indexOfFirst { it.route.matches(network) }
            ReorderItems(
                routing.routes,
                label = { it.route.title },
                onMove = { from, to -> routing = routing.copy(routes = routing.routes.moved(from, to)) },
                shape = MaterialTheme.shapes.medium,
            ) { index, route, reorder ->
                RouteCard(
                    route.route.title, route.route.conditions(), "${route.route.host} : ${route.route.port}", route.hops,
                    current = index == current,
                    reorder = reorder,
                ) { routeEdit = RouteEdit.Other(index) }
            }
            RouteCard(
                "Anywhere else", "Any other network, always checked last", "${form.host.ifBlank { "No host yet" }} : ${portNumber ?: form.protocol.defaultPort}",
                routing.hops, current = current < 0, reorder = null, error = showErrors && form.host.isBlank(),
            ) { routeEdit = RouteEdit.Own }
            OutlinedButton({ routeEdit = RouteEdit.Other(-1) }, Modifier.fillMaxWidth()) { Text("Add a route for another network") }
        }

        if (id == 0L) {
            Button({ save(connect = true) }, Modifier.fillMaxWidth()) { Text("Save and connect") }
            Hint(
                if (form.protocol == Protocol.TELNET) {
                    "Only the host is required."
                } else {
                    "Only the host is required. Shellock takes you through the rest, and can save your answers here." +
                        if (routing.isDirect) "" else " Each jump host has its own login, set in its route."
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
        ReorderItems(startup, label = { it.name }, onMove = { from, to -> startup = startup.moved(from, to) }) { index, snippet, reorder ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                reorder.handle()
                Text("${index + 1}. ${snippet.name}", Modifier.weight(1f).then(reorder.semantics))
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
            Hint("Mosh pauses when Shellock goes to the background and continues when you return, even after Android has closed Shellock in between: the session is then saved in the vault.")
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
                "Server listens on", MoshListen.entries, form.moshListen, { form = form.copy(moshListen = it) },
                supporting = when (form.moshListen) {
                    MoshListen.AUTOMATIC -> "All addresses if this connection has routes for other networks, so that a session can follow them. Otherwise only the one that SSH uses."
                    MoshListen.SSH_ADDRESS -> "The session stops when that address cannot be reached from another network"
                    MoshListen.ALL_ADDRESSES -> "So that the session can also be reached at the server's other addresses, such as its VPN address"
                },
            ) {
                when (it) {
                    MoshListen.AUTOMATIC -> "Automatic"
                    MoshListen.SSH_ADDRESS -> "The address that SSH uses"
                    MoshListen.ALL_ADDRESSES -> "All addresses"
                }
            }
            CodeField(
                moshTimeout, { moshTimeout = it }, "End after hours without contact",
                placeholder = "Never", error = !moshTimeoutValid, keyboard = KeyboardType.Number,
                supporting = if (moshTimeoutValid) "Time that Shellock is in the background counts too" else "From 1 to $MAX_MOSH_TIMEOUT hours",
            )
            CodeField(
                form.moshCommand.orEmpty(), { form = form.copy(moshCommand = it) }, "Command instead of your shell",
                placeholder = "tmux new -A -s main", supporting = "The session ends when it does",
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
            TextButton({
                scope.launchReporting(messages) {
                    dependents = container.database.connections().goingThrough(id).filter { it.id != id }
                    confirmDelete = true
                }
            }) { Text("Delete connection", color = MaterialTheme.colorScheme.error) }
        }
    }
    if (addingSnippet) {
        SnippetDialog(Snippet(name = "", text = ""), onDismiss = { addingSnippet = false }) {
            scope.launchReporting(messages) { startup = startup + it.copy(id = container.database.snippets().save(it)) }
        }
    }
    if (confirmDelete) {
        val broken = if (dependents.isEmpty()) {
            ""
        } else {
            " " + dependents.joinToString(", ") { "“${it.title}”" } + (if (dependents.size == 1) " jumps" else " jump") +
                " through it, and will not connect until you change that."
        }
        ConfirmDialog("Delete connection?", "“${form.title}” will be removed.$broken", "Delete", { confirmDelete = false }) {
            scope.launchReporting(messages) {
                container.database.connections().delete(id)
                navigation.popBackStack()
            }
        }
    }
}

/** A route in the list of a connection's routes. */
@Composable
private fun RouteCard(
    title: String,
    conditions: String,
    target: String,
    hops: List<RouteHop>,
    current: Boolean,
    reorder: ReorderItem?,
    error: Boolean = false,
    onClick: () -> Unit,
) {
    OutlinedCard(Modifier.fillMaxWidth().clickable(onClickLabel = "Edit route", onClick = onClick).then(reorder?.semantics ?: Modifier)) {
        Row(Modifier.padding(start = 4.dp, top = 12.dp, bottom = 12.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            // Keeps the text of "Anywhere else" in line with that of the others.
            reorder?.handle?.invoke() ?: Spacer(Modifier.size(48.dp))
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleSmall)
                    if (current) Text("  You're on this", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                }
                Hint(conditions)
                Text(
                    target, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium,
                    color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
                Hint(hopCount(hops))
            }
        }
    }
}
