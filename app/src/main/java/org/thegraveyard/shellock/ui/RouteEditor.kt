package org.thegraveyard.shellock.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.HopKind
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.Route
import org.thegraveyard.shellock.data.RouteHop
import org.thegraveyard.shellock.data.RouteWithHops
import org.thegraveyard.shellock.data.Routing
import org.thegraveyard.shellock.vault.Secret

private val HopKind.defaultPort
    get() = when (this) {
        HopKind.SSH -> Protocol.SSH.defaultPort
        HopKind.SOCKS5 -> 1080
        HopKind.HTTP -> 8080
    }

private val HopKind.label
    get() = when (this) {
        HopKind.SSH -> "SSH jump host"
        HopKind.SOCKS5 -> "SOCKS5 proxy"
        HopKind.HTTP -> "HTTP proxy"
    }

/** How a route is named in lists: its name, or else its host. */
val Route.title get() = name.ifBlank { host }

/** A short description of when a route is used. */
fun Route.conditions(): String {
    val parts = mutableListOf<String>()
    if (wifi.isNotEmpty()) parts += "On Wi-Fi " + wifi.joinToString(" or ")
    if (mobile) parts += "On mobile data"
    if (vpn) parts += "With a VPN on"
    return parts.joinToString(", ").ifEmpty { "Never: choose a network" }
}

fun hopCount(hops: List<RouteHop>) = when (hops.size) {
    0 -> "Direct, no hops"
    1 -> "1 hop"
    else -> "${hops.size} hops"
}

/** A jump host or proxy being edited, where [index] null means it is new. */
data class HopEdit(val index: Int?, val hop: RouteHop)

/** Which hop of a chain is being edited, and whether a saved connection is being chosen. */
@Stable
class HopEditing {
    var edit by mutableStateOf<HopEdit?>(null)

    /** Choosing a saved connection, to replace the hop at this index or, if null, to add one. */
    var choosing by mutableStateOf<Int?>(null)
    var choosingNew by mutableStateOf(false)
}

/**
 * The jump hosts and proxies of a route, in order from the phone to [target]. A full-screen
 * [HopEditor] is shown by the screen that owns [editing].
 */
@Composable
fun HopChain(
    hops: List<RouteHop>,
    target: String,
    connectionId: Long,
    editing: HopEditing,
    onChange: (List<RouteHop>) -> Unit,
) {
    val container = LocalContainer.current
    val connections by remember { container.database.connections().all() }.collectAsStateWithLifecycle(emptyList())
    val keys by remember { container.database.keys().all() }.collectAsStateWithLifecycle(emptyList())
    var adding by remember { mutableStateOf(false) }

    if (hops.isNotEmpty()) {
        ChainEnd("This phone", null)
        ReorderItems(
            hops,
            label = { hop -> hop.savedConnectionId?.let { id -> connections.find { it.id == id }?.title } ?: hop.host.ifBlank { "this hop" } },
            onMove = { from, to -> onChange(hops.moved(from, to)) },
            shape = MaterialTheme.shapes.medium,
        ) { index, hop, reorder ->
            val saved = hop.savedConnectionId?.let { id -> connections.find { it.id == id } }
            // Its saved connection was deleted: the database then forgets which one it was.
            val lost = hop.kind == HopKind.SSH && hop.savedConnectionId == null && hop.host.isBlank()
            val (title, detail) = when {
                hop.kind != HopKind.SSH -> "${hop.host} : ${hop.port}" to listOfNotNull(hop.kind.label, hop.username).joinToString(" · ")
                lost -> "A deleted connection" to "Choose another, or remove this hop"
                hop.usesSavedConnection -> (saved?.title ?: "A deleted connection") to "Saved connection" +
                    (saved?.let { " · ${it.host} : ${it.port}" } ?: "")
                else -> "${hop.host} : ${hop.port}" to listOfNotNull(
                    "SSH jump",
                    hop.username,
                    hop.keyId?.let { id -> keys.find { it.id == id }?.name },
                ).joinToString(" · ")
            }
            OutlinedCard(
                Modifier.fillMaxWidth().clickable(onClickLabel = "Edit") {
                    if (hop.usesSavedConnection || lost) {
                        editing.choosing = index
                    } else {
                        editing.edit = HopEdit(index, hop)
                    }
                }.then(reorder.semantics),
            ) {
                Row(Modifier.padding(start = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    reorder.handle()
                    Text("${index + 1}", Modifier.padding(end = 16.dp), color = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f)) {
                        Text(title, fontFamily = FontFamily.Monospace)
                        Hint(detail)
                    }
                    IconButton({ onChange(hops.filterIndexed { i, _ -> i != index }) }) {
                        AppIcon(R.drawable.ic_close, "Remove $title")
                    }
                }
            }
        }
        ChainEnd(target, "Host")
    }
    Box {
        OutlinedButton({ adding = true }, Modifier.fillMaxWidth()) {
            Text(if (hops.isEmpty()) "Connect through a jump host" else "Add another hop")
        }
        DropdownMenu(adding, { adding = false }) {
            val candidates = connections.any { it.id != connectionId && it.protocol != Protocol.TELNET }
            DropdownMenuItem(
                { MenuChoice("From saved connections", "Reuse its host, login and key") },
                {
                    adding = false
                    editing.choosing = null
                    editing.choosingNew = true
                },
                enabled = candidates,
            )
            DropdownMenuItem({ MenuChoice("New SSH jump host", "Like ProxyJump in OpenSSH") }, {
                adding = false
                editing.edit = HopEdit(null, RouteHop())
            })
            val proxyFirst = hops.firstOrNull()?.kind?.let { it != HopKind.SSH } == true
            DropdownMenuItem(
                { MenuChoice("SOCKS5 or HTTP proxy", if (proxyFirst) "There is one already" else "Only as the first hop") },
                {
                    adding = false
                    editing.edit = HopEdit(null, RouteHop(kind = HopKind.SOCKS5, port = HopKind.SOCKS5.defaultPort))
                },
                enabled = !proxyFirst,
            )
        }
    }
    if (editing.choosingNew || editing.choosing != null) {
        val replacing = editing.choosing
        SavedConnectionDialog(
            connections.filter { it.id != connectionId && it.protocol != Protocol.TELNET },
            onDismiss = {
                editing.choosing = null
                editing.choosingNew = false
            },
            onRemove = replacing?.let { index -> { onChange(hops.filterIndexed { i, _ -> i != index }) } },
        ) { chosen ->
            val hop = RouteHop(savedConnectionId = chosen.id)
            onChange(if (replacing == null) hops + hop else hops.mapIndexed { i, old -> if (i == replacing) hop else old })
        }
    }
}

@Composable
private fun MenuChoice(title: String, hint: String) = Column {
    Text(title)
    Hint(hint)
}

@Composable
private fun ChainEnd(title: String, label: String?) = Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
    Text(title, Modifier.weight(1f), fontFamily = if (label != null) FontFamily.Monospace else null)
    if (label != null) Hint(label)
}

@Composable
private fun SavedConnectionDialog(
    connections: List<Connection>,
    onDismiss: () -> Unit,
    onRemove: (() -> Unit)?,
    onChoose: (Connection) -> Unit,
) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Jump through a saved connection") },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Hint("Its host, login and key are used. One that has jump hosts of its own can only be the first hop.")
            connections.forEach { connection ->
                Column(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable {
                        onDismiss()
                        onChoose(connection)
                    }.padding(vertical = 8.dp),
                    Arrangement.Center,
                ) {
                    Text(connection.title)
                    Hint("${connection.host} : ${connection.port}")
                }
            }
        }
    },
    confirmButton = { TextButton(onDismiss) { Text("Cancel") } },
    dismissButton = onRemove?.let { remove ->
        {
            TextButton({
                onDismiss()
                remove()
            }) { Text("Remove hop", color = MaterialTheme.colorScheme.error) }
        }
    },
)

/**
 * Shows the [HopEditor] of [editing], if any, in place of the screen. Returns whether it did.
 */
@Composable
fun showHopEditor(editing: HopEditing, hops: List<RouteHop>, onChange: (List<RouteHop>) -> Unit): Boolean {
    val edit = editing.edit ?: return false
    HopEditor(edit.hop, edit.index == null, onBack = { editing.edit = null }) { hop ->
        editing.edit = null
        val index = edit.index
        onChange(
            when {
                index != null -> hops.mapIndexed { i, old -> if (i == index) hop else old }
                // A proxy can only be the first hop.
                hop.kind != HopKind.SSH -> listOf(hop) + hops
                else -> hops + hop
            },
        )
    }
    return true
}

/** A jump host with a login of its own, or a proxy. */
@Composable
private fun HopEditor(initial: RouteHop, isNew: Boolean, onBack: () -> Unit, onDone: (RouteHop) -> Unit) {
    val container = LocalContainer.current
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    var hop by remember { mutableStateOf(initial) }
    var port by remember { mutableStateOf(initial.port.takeIf { it != initial.kind.defaultPort }?.toString().orEmpty()) }
    var password by remember { mutableStateOf<PasswordEdit>(PasswordEdit.Keep) }
    var showErrors by remember { mutableStateOf(false) }
    val identities by remember { container.database.identities().all() }.collectAsStateWithLifecycle(emptyList())
    val keys by remember { container.database.keys().all() }.collectAsStateWithLifecycle(emptyList())
    BackHandler(onBack = onBack)
    if (password is PasswordEdit.Replace) SecureWindow()

    val proxy = hop.kind != HopKind.SSH
    val portNumber = if (port.isBlank()) hop.kind.defaultPort else port.toIntOrNull()?.takeIf { it in 1..65535 }
    fun done() {
        showErrors = true
        if (hop.host.isBlank() || portNumber == null) return
        scope.launchReporting(messages) {
            val sealed = when (val edit = password) {
                PasswordEdit.Keep -> hop.password
                is PasswordEdit.Replace -> edit.text.takeIf { it.isNotEmpty() }?.let { text ->
                    container.vault.access { it.seal(Secret.PASSWORD, text.toByteArray()) }
                }
            }
            onDone(
                hop.copy(
                    host = hop.host.trim(),
                    port = portNumber,
                    username = hop.username?.trim()?.ifEmpty { null },
                    password = sealed,
                    // A proxy has only a username and password.
                    identityId = hop.identityId.takeIf { !proxy },
                    keyId = hop.keyId.takeIf { !proxy },
                ),
            )
        }
    }

    val title = when {
        proxy -> if (isNew) "New proxy" else "Edit proxy"
        else -> if (isNew) "New jump host" else "Edit jump host"
    }
    FormScreen(title, onBack, actions = { TextButton(::done) { Text("Done") } }) {
        if (proxy) {
            val kinds = listOf(HopKind.SOCKS5, HopKind.HTTP)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                kinds.forEachIndexed { index, kind ->
                    SegmentedButton(hop.kind == kind, { hop = hop.copy(kind = kind) }, SegmentedButtonDefaults.itemShape(index, kinds.size)) {
                        Text(kind.label)
                    }
                }
            }
            Hint("Shellock connects to the proxy first, so it is always the first hop. The proxy looks up the next host's name.")
        } else {
            Hint("Shellock logs in here and asks this server to connect onwards, like ProxyJump in OpenSSH.")
        }
        CodeField(
            hop.host, { hop = hop.copy(host = it) }, "Host",
            placeholder = if (proxy) "proxy.example.org" else "jump.example.org",
            error = showErrors && hop.host.isBlank(), keyboard = KeyboardType.Uri,
        )
        CodeField(
            port, { port = it }, "Port",
            placeholder = hop.kind.defaultPort.toString(), error = portNumber == null, keyboard = KeyboardType.Number,
        )
        SectionTitle("Login")
        if (proxy) {
            Hint("Only if the proxy asks for one.")
            if (hop.kind == HopKind.HTTP) {
                Text(
                    "An HTTP proxy gets the login unencrypted.",
                    color = MaterialTheme.colorScheme.tertiary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            CodeField(hop.username.orEmpty(), { hop = hop.copy(username = it) }, "Username")
            SavedPasswordField(hop.password != null, password, { password = it }, "Password", "Saved in the vault")
        } else {
            Choice("Identity", listOf(null) + identities, identities.find { it.id == hop.identityId }, { hop = hop.copy(identityId = it?.id) }) {
                it?.name ?: "None"
            }
            val identity = identities.find { it.id == hop.identityId }
            Hint("Anything you leave empty is asked for when connecting, and can be saved here then.")
            CodeField(hop.username.orEmpty(), { hop = hop.copy(username = it) }, "Username", placeholder = identity?.username)
            SavedPasswordField(hop.password != null, password, { password = it }, "Password", "Saved in the vault")
            Choice("Key", listOf(null) + keys, keys.find { it.id == hop.keyId }, { hop = hop.copy(keyId = it?.id) }) {
                it?.name ?: if (identity?.keyId != null) "From the identity" else "None"
            }
        }
    }
}

/**
 * A route of [connection], or with [isDefault] its own host, which is used anywhere else.
 *
 * @param others the connection's other routes, by name, to copy a chain from.
 * @param onNavigate for links out of a test, such as to the known hosts.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RouteEditor(
    initial: RouteWithHops,
    isDefault: Boolean,
    connection: Connection,
    others: List<Pair<String, RouteWithHops>>,
    onBack: () -> Unit,
    onDelete: (() -> Unit)?,
    onNavigate: (Any) -> Unit,
    onDone: (RouteWithHops) -> Unit,
) {
    val container = LocalContainer.current
    val manager = container.sessions
    val scope = rememberCoroutineScope()
    val defaultPort = connection.protocol.defaultPort
    var route by remember { mutableStateOf(initial.route) }
    var hops by remember { mutableStateOf(initial.hops) }
    var port by remember { mutableStateOf(initial.route.port.takeIf { it != defaultPort }?.toString().orEmpty()) }
    var wifiChosen by remember { mutableStateOf(initial.route.wifi.isNotEmpty()) }
    var typed by remember { mutableStateOf("") }
    var showErrors by remember { mutableStateOf(false) }
    var copying by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val editing = remember { HopEditing() }
    val network by manager.network.state.collectAsStateWithLifecycle()

    val portNumber = if (port.isBlank()) defaultPort else port.toIntOrNull()?.takeIf { it in 1..65535 }
    val hasCondition = isDefault || route.wifi.isNotEmpty() || route.mobile || route.vpn
    val valid = route.host.isNotBlank() && portNumber != null && hasCondition
    fun edited() = RouteWithHops(route.copy(name = route.name.trim(), host = route.host.trim(), port = portNumber ?: defaultPort), hops)
    /** The connection as this route would reach it. */
    fun routed() = connection.copy(host = route.host.trim(), port = portNumber ?: defaultPort)

    LaunchedEffect(hops, route.host, portNumber) {
        problem = manager.routeProblem(routed(), Routing(hops = hops))
    }

    val test = manager.routeTest
    if (testing && test != null) {
        fun close() {
            testing = false
            manager.endRouteTest()
        }
        BackHandler(onBack = ::close)
        ConnectScreen(test, onClose = ::close, onRetry = { manager.retryRouteTest(test) }, onNavigate = {
            // Already editing the connection.
            if (it is EditConnection) close() else onNavigate(it)
        }) {
            StepTitle("The route works")
            val through = if (hops.isEmpty()) "directly" else "through ${hopCount(hops).lowercase()}"
            Text(
                if (connection.protocol == Protocol.TELNET) {
                    "Shellock reached ${test.legs.last().host} $through."
                } else {
                    "Shellock reached ${test.legs.last().host} $through and logged in. Nothing was run there."
                },
            )
            Button(::close, Modifier.fillMaxWidth()) { Text("Done") }
        }
        return
    }
    if (showHopEditor(editing, hops) { hops = it }) return
    BackHandler(onBack = onBack)

    /** Asks for location once a Wi-Fi name is involved: Android shares those names only with it. */
    fun needWifiNames() {
        if (manager.network.hasLocationAccess) return
        scope.launch {
            container.gateway.requestLocation()
            manager.network.refresh()
        }
    }

    FormScreen(
        if (isDefault) "Anywhere else" else if (initial.route.host.isEmpty()) "New route" else "Edit route",
        onBack,
        actions = {
            TextButton({
                showErrors = true
                if (valid) onDone(edited())
            }) { Text("Done") }
        },
    ) {
        if (isDefault) {
            Hint("Used on any network that no other route is for, such as mobile data or Wi-Fi elsewhere.")
        } else {
            NameField(route.name, { route = route.copy(name = it) }, "Route name", placeholder = "Office")
            SectionTitle("Use this route when on")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(wifiChosen, {
                    wifiChosen = !wifiChosen
                    if (wifiChosen) needWifiNames() else route = route.withWifi(emptyList())
                }, { Text("Wi-Fi") })
                FilterChip(route.mobile, { route = route.copy(mobile = !route.mobile) }, { Text("Mobile data") })
                FilterChip(route.vpn, { route = route.copy(vpn = !route.vpn) }, { Text("VPN on (any)") })
            }
            if (wifiChosen) {
                val current = network.wifiName
                val usedElsewhere = others.flatMap { (name, other) -> other.route.wifi.map { it to name } }.toMap()
                val names = (listOfNotNull(current) + route.wifi + usedElsewhere.keys).distinct()
                names.forEach { name ->
                    val checked = name in route.wifi
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox) {
                            route = route.withWifi(if (it) route.wifi + name else route.wifi - name)
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked, null)
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(name)
                            val notes = listOfNotNull(
                                "Connected now".takeIf { name == current },
                                usedElsewhere[name]?.let { "used by route $it" },
                            )
                            if (notes.isNotEmpty()) Hint(notes.joinToString(" · "))
                        }
                    }
                }
                fun addTyped() {
                    val name = typed.trim()
                    if (name.isEmpty()) return
                    route = route.withWifi(route.wifi + name)
                    typed = ""
                    needWifiNames()
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { CodeField(typed, { typed = it }, "Type a Wi-Fi name", onDone = ::addTyped) }
                    TextButton(::addTyped, enabled = typed.isNotBlank()) { Text("Add") }
                }
                val why = manager.network.wifiNameProblem
                if (why != null) {
                    Hint("$why. Until then this route is not used on Wi-Fi.")
                    TextButton(::needWifiNames) { Text("Allow location access") }
                } else {
                    Hint("Android only shows Wi-Fi names to apps with location access. Shellock uses it for nothing else.")
                }
            }
            if (showErrors && !hasCondition) Problem("Choose when to use this route")
            SectionTitle("Host on this network")
        }
        CodeField(
            route.host, { route = route.copy(host = it) }, "Host",
            placeholder = "server.example.org", error = showErrors && route.host.isBlank(), keyboard = KeyboardType.Uri,
        )
        CodeField(
            port, { port = it }, if (connection.protocol == Protocol.MOSH) "SSH port" else "Port",
            placeholder = defaultPort.toString(), error = portNumber == null, keyboard = KeyboardType.Number,
        )

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionTitle("Jump chain", Modifier.weight(1f))
            if (others.any { it.second.hops.isNotEmpty() }) {
                Box {
                    TextButton({ copying = true }) { Text("Copy from route…") }
                    DropdownMenu(copying, { copying = false }) {
                        others.filter { it.second.hops.isNotEmpty() }.forEach { (name, other) ->
                            DropdownMenuItem({ MenuChoice(name, hopCount(other.hops)) }, {
                                copying = false
                                hops = other.hops.map { it.copy(id = 0) }
                            })
                        }
                    }
                }
            }
        }
        Hint("Shellock connects through these in order, from this phone to the host.")
        HopChain(hops, "${route.host.ifBlank { "host" }} : ${portNumber ?: defaultPort}", connection.id, editing) { hops = it }
        if (connection.protocol == Protocol.MOSH && hops.isNotEmpty()) {
            Hint("Mosh reaches the host directly once logged in, so this phone must be able to find it by its name.")
        }
        problem?.let { Problem(it) }

        OutlinedButton({
            showErrors = true
            if (!valid || problem != null) return@OutlinedButton
            manager.testRoute(routed(), Routing(hops = hops))
            testing = true
        }, Modifier.fillMaxWidth()) { Text("Test this route") }
        if (onDelete != null) {
            TextButton(onDelete) { Text("Delete route", color = MaterialTheme.colorScheme.error) }
        }
    }
}
