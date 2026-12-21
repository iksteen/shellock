package org.thegraveyard.shellock.ui

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.core.CloseReason
import org.thegraveyard.shellock.core.ConnectStep
import org.thegraveyard.shellock.core.PromptKind
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.Route
import org.thegraveyard.shellock.data.SshKey
import org.thegraveyard.shellock.session.ConnectionAttempt
import org.thegraveyard.shellock.session.KeyInstallation
import org.thegraveyard.shellock.session.Leg
import org.thegraveyard.shellock.session.NetworkState
import org.thegraveyard.shellock.session.Question
import org.thegraveyard.shellock.session.RouteChoice
import org.thegraveyard.shellock.session.RouteTest
import org.thegraveyard.shellock.session.SessionState
import org.thegraveyard.shellock.vault.VaultException

private val ConnectStep.label
    get() = when (this) {
        ConnectStep.CONNECT -> "Connect"
        ConnectStep.VERIFY -> "Verify"
        ConnectStep.LOGIN -> "Log in"
        ConnectStep.MOSH -> "Mosh"
        ConnectStep.INSTALL -> "Install"
    }

/**
 * Guides the user from a tap on a connection to its goal, usually a terminal: one step at a
 * time, each with at most one question.
 *
 * @param done shown once the goal is reached, for attempts that do not lead to another screen.
 */
@Composable
fun ConnectScreen(
    session: ConnectionAttempt,
    onClose: () -> Unit,
    onRetry: () -> Unit,
    onNavigate: (Any) -> Unit,
    done: @Composable ColumnScope.() -> Unit = {},
) {
    val closed = session.state as? SessionState.Closed
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Header(session, closed != null, onClose)
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()).widthIn(max = 560.dp).fillMaxWidth().padding(24.dp),
                Arrangement.spacedBy(16.dp),
            ) {
                RouteLine(session)
                val steps = session.steps
                val legs = session.legs
                val failed = closed != null && !session.established
                if (legs.size > 1) {
                    ChainTracker(session, legs, failed)
                } else if (steps.size > 1) {
                    StepTracker(steps, if (session.established) null else session.step, failed)
                }
                val question = session.question
                when {
                    session.established -> done()
                    closed != null -> Failure(session, closed, onRetry, onNavigate)
                    question != null -> key(question) {
                        if (legs.size > 1) {
                            Hint(if (session.hop < session.serverHop) "Jump host ${legs[session.hop].address}" else "Server ${legs.last().address}")
                        }
                        Ask(session, question, onClose, onNavigate)
                    }
                    else -> Progress(session)
                }
                ConnectionLog(session)
            }
        }
    }
}

@Composable
private fun Header(session: ConnectionAttempt, closed: Boolean, onClose: () -> Unit) {
    val connection = session.connection
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClose) { AppIcon(R.drawable.ic_close, if (closed) "Close" else "Cancel") }
        Column(Modifier.weight(1f).padding(start = 8.dp, end = 16.dp)) {
            Text(session.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            if (connection.protocol == Protocol.TELNET) {
                Text("Telnet · not encrypted", color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
            } else {
                // Where the route of this attempt leads.
                val address = session.plan?.let { connection.copy(host = it.host, port = it.port).address } ?: connection.address
                val target = listOfNotNull(connection.username, address).joinToString("@")
                Hint(listOfNotNull(connection.protocol.label, target.takeIf { it != session.title }).joinToString(" · "))
            }
        }
    }
}

/** Without a [current] step, all are done. */
@Composable
private fun StepTracker(steps: List<ConnectStep>, current: ConnectStep?, failed: Boolean) {
    val position = if (current == null) steps.size else steps.indexOf(current)
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clearAndSetSemantics {
            contentDescription = when {
                current == null -> "All ${steps.size} steps done"
                else -> "Step ${position + 1} of ${steps.size}: ${current.label}" + if (failed) ", failed" else ""
            }
        },
    ) {
        steps.forEachIndexed { index, step ->
            val reached = index <= position
            val color = when {
                index == position && failed -> colors.error
                reached -> colors.primary
                else -> colors.outline
            }
            Column(Modifier.weight(1f), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    StepLine(index > 0, reached)
                    val filled = index < position || index == position && failed
                    Box(
                        Modifier.size(28.dp).border(2.dp, color, CircleShape)
                            .background(if (filled) color else colors.background, CircleShape),
                        Alignment.Center,
                    ) {
                        CompositionLocalProvider(LocalContentColor provides if (failed && index == position) colors.onError else colors.onPrimary) {
                            when {
                                index < position -> AppIcon(R.drawable.ic_check, null, Modifier.size(18.dp))
                                filled -> AppIcon(R.drawable.ic_close, null, Modifier.size(18.dp))
                                else -> Text("${index + 1}", color = color, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                    StepLine(index < steps.lastIndex, index < position)
                }
                Text(step.label, color = color, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

/** Which route this attempt takes and why, with a way to take another. */
@Composable
private fun RouteLine(session: ConnectionAttempt) {
    val manager = LocalContainer.current.sessions
    val plan = session.plan ?: return
    val routes = session.routes
    if (plan.route == null && routes.isEmpty()) return
    var choosing by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(plan.route?.let { "Using the route ${it.label}" } ?: "Using the route Anywhere else")
            val why = if (session.routeChoice == RouteChoice.Automatic) describe(session.network) else "Chosen by hand"
            Hint(why)
        }
        Box {
            TextButton({ choosing = true }) { Text("Change") }
            DropdownMenu(choosing, { choosing = false }) {
                fun pick(choice: RouteChoice) {
                    choosing = false
                    manager.changeRoute(session, choice)
                }
                DropdownMenuItem({ Text("The route for this network") }, { pick(RouteChoice.Automatic) })
                routes.forEach { route -> DropdownMenuItem({ Text(route.label) }, { pick(RouteChoice.Chosen(route.id)) }) }
                DropdownMenuItem({ Text("Anywhere else") }, { pick(RouteChoice.Default) })
            }
        }
    }
    // Why a Wi-Fi route may not have matched.
    if (plan.route == null && session.routeChoice == RouteChoice.Automatic && routes.any { it.wifi.isNotEmpty() }) {
        manager.network.wifiNameProblem?.let { Hint(it) }
    }
}

private val Route.label get() = name.ifBlank { host }

/** Where an answer is saved: with a jump host's own login, or the connection's. */
private val ConnectionAttempt.saveLabel get() = if (hop < serverHop) "Save with this jump host" else "Save with this connection"

private fun describe(network: NetworkState): String {
    val base = when {
        network.wifiName != null -> "You're on the Wi-Fi network ${network.wifiName}"
        network.onWifi -> "You're on Wi-Fi"
        network.mobile -> "You're on mobile data"
        else -> "You're on no known network"
    }
    return if (network.vpn) "$base, with a VPN" else base
}

/** The jump hosts, proxies and server of an attempt, each with how far it got. */
@Composable
private fun ChainTracker(session: ConnectionAttempt, legs: List<Leg>, failed: Boolean) {
    val colors = MaterialTheme.colorScheme
    val current = if (session.established) legs.size else session.hop
    Column(Modifier.fillMaxWidth()) {
        ChainRow(null, "This phone", describe(session.network), colors.primary, connected = true, monospace = false)
        legs.forEachIndexed { index, leg ->
            val (color, detail, mark) = when {
                index < current -> Triple(colors.primary, leg.kind, ChainMark.DONE)
                index == current && failed -> Triple(colors.error, "${leg.kind} · ${session.step.label} failed", ChainMark.FAILED)
                index == current -> Triple(colors.primary, "${leg.kind} · ${session.step.label}…", ChainMark.CURRENT)
                else -> Triple(colors.outline, leg.kind, ChainMark.WAITING)
            }
            ChainRow(mark, leg.address, detail, color, connected = index < legs.lastIndex)
        }
    }
}

private enum class ChainMark { DONE, CURRENT, FAILED, WAITING }

@Composable
private fun ChainRow(mark: ChainMark?, title: String, detail: String, color: Color, connected: Boolean, monospace: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val state = when (mark) {
        null, ChainMark.DONE -> "done"
        ChainMark.CURRENT -> "in progress"
        ChainMark.FAILED -> "failed"
        ChainMark.WAITING -> "waiting"
    }
    Row(
        Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = "$title, $detail, $state" },
        Arrangement.spacedBy(16.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier.size(28.dp).border(2.dp, color, CircleShape)
                    .background(if (mark == ChainMark.DONE || mark == ChainMark.FAILED || mark == null) color else colors.background, CircleShape),
                Alignment.Center,
            ) {
                CompositionLocalProvider(LocalContentColor provides if (mark == ChainMark.FAILED) colors.onError else colors.onPrimary) {
                    when (mark) {
                        null, ChainMark.DONE -> AppIcon(R.drawable.ic_check, null, Modifier.size(18.dp))
                        ChainMark.FAILED -> AppIcon(R.drawable.ic_close, null, Modifier.size(18.dp))
                        ChainMark.CURRENT -> CircularProgressIndicator(Modifier.size(16.dp), color, strokeWidth = 2.dp)
                        ChainMark.WAITING -> {}
                    }
                }
            }
            if (connected) {
                Box(Modifier.width(2.dp).height(28.dp).background(if (mark == null || mark == ChainMark.DONE) colors.primary else colors.outlineVariant))
            }
        }
        Column(Modifier.weight(1f).padding(top = 2.dp)) {
            Text(title, fontFamily = if (monospace) FontFamily.Monospace else null)
            Text(detail, color = if (mark == ChainMark.FAILED) colors.error else colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun RowScope.StepLine(visible: Boolean, reached: Boolean) {
    if (visible) {
        HorizontalDivider(
            Modifier.weight(1f), 2.dp,
            if (reached) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        )
    } else {
        Spacer(Modifier.weight(1f))
    }
}

@Composable
fun StepTitle(text: String) =
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)

@Composable
private fun Progress(session: ConnectionAttempt) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics { liveRegion = LiveRegionMode.Polite },
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        Text((session.state as? SessionState.Connecting)?.message.orEmpty())
    }
    // Android reports a blocked connection only as a timeout, so not just afterwards.
    if (session.localNetworkRefused) LocalNetworkHint()
}

@Composable
private fun Failure(session: ConnectionAttempt, closed: SessionState.Closed, onRetry: () -> Unit, onNavigate: (Any) -> Unit) {
    StepTitle(if (session.step == ConnectStep.INSTALL) "Could not install the key" else "Could not connect")
    Problem(closed.detail.ifEmpty { "The connection was closed" })
    if (session.localNetworkRefused && closed.reason == CloseReason.NETWORK) LocalNetworkHint()
    Button(onRetry, Modifier.fillMaxWidth()) { Text("Try again") }
    OutlinedButton({ onNavigate(EditConnection(session.connection.id)) }, Modifier.fillMaxWidth()) { Text("Edit connection") }
}

@Composable
fun Problem(text: String) = Text(
    text,
    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    color = MaterialTheme.colorScheme.error,
)

@Composable
private fun LocalNetworkHint() {
    val context = LocalContext.current
    Hint("Shellock may not connect to devices on the local network. Allow “Nearby devices” in the app's settings.")
    TextButton({
        val uri = Uri.fromParts("package", context.packageName, null)
        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
    }) { Text("Open the app's settings") }
}

@Composable
private fun Ask(session: ConnectionAttempt, question: Question, onClose: () -> Unit, onNavigate: (Any) -> Unit) {
    when (question) {
        is Question.NewHostKey -> NewHostKey(session, question)
        is Question.ChangedHostKey -> ChangedHostKey(session, question, onClose, onNavigate)
        is Question.SetUpVault -> SetUpVault(session, question)
        is Question.Prompt -> {
            SecureWindow()
            when (val kind = question.kind) {
                PromptKind.Username -> AskUsername(session)
                is PromptKind.Login -> AskLogin(session, question, kind, onNavigate)
                PromptKind.Server -> AskForServer(session, question)
            }
        }
    }
}

// Connect

@Composable
private fun SetUpVault(session: ConnectionAttempt, question: Question.SetUpVault) {
    val manager = LocalContainer.current.sessions
    StepTitle("Keep mosh sessions safe")
    Text(
        "Shellock saves mosh sessions in its vault, so that they continue even after Android has closed the app in the " +
            "background. Set up the vault once with your fingerprint, face or screen lock. It covers all your mosh " +
            "connections, and the passwords and keys you save.",
    )
    question.problem?.let { Problem(it) }
    Button({ manager.setUpVault(session) }, Modifier.fillMaxWidth()) { Text("Set up the vault") }
}

// Verify

@Composable
private fun NewHostKey(session: ConnectionAttempt, question: Question.NewHostKey) {
    val manager = LocalContainer.current.sessions
    StepTitle("Is this the right server?")
    Text("This is the first connection to ${question.key.host}. Compare its fingerprint with what the server's administrator gave you.")
    Fingerprint(question.key.algorithm, question.key.fingerprint)
    Button({ manager.trustHostKey(session, question) }, Modifier.fillMaxWidth()) { Text("Trust and continue") }
    OutlinedButton({ session.answerHostKey(true) }, Modifier.fillMaxWidth()) { Text("Continue this time only") }
}

@Composable
private fun ChangedHostKey(session: ConnectionAttempt, question: Question.ChangedHostKey, onClose: () -> Unit, onNavigate: (Any) -> Unit) {
    StepTitle("The server's key has changed")
    Problem("Someone may be intercepting the connection to ${question.key.host}.")
    Text("The server may also have been reinstalled. Nothing was sent, and Shellock will not connect.")
    Text("Expected", style = MaterialTheme.typography.labelMedium)
    Fingerprint(question.known.algorithm, question.known.fingerprint)
    Text("Presented", style = MaterialTheme.typography.labelMedium)
    Fingerprint(question.key.algorithm, question.key.fingerprint)
    Button(onClose, Modifier.fillMaxWidth()) { Text("Disconnect") }
    Hint("If you have checked that the new key is right, forget the old one under Known hosts and try again.")
    TextButton({
        session.answerHostKey(false)
        onNavigate(KnownHosts)
    }) { Text("Known hosts") }
}

@Composable
private fun Fingerprint(algorithm: String, fingerprint: String) = SelectionContainer {
    Text(
        keyTypeName(algorithm, null) + "\n" + fingerprint,
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.bodySmall,
    )
}

// Log in

@Composable
private fun rememberInitialFocus(): FocusRequester {
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    return focus
}

@Composable
private fun Continue(enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth(), enabled) { Text("Continue") }

@Composable
private fun AskUsername(session: ConnectionAttempt) {
    val manager = LocalContainer.current.sessions
    var username by rememberSaveable { mutableStateOf("") }
    var save by rememberSaveable { mutableStateOf(true) }
    fun submit() {
        if (username.isNotBlank()) manager.answerUsername(session, username.trim(), save)
    }
    StepTitle("Who do you want to log in as?")
    CodeField(username, { username = it }, "Username", Modifier.focusRequester(rememberInitialFocus()), onDone = ::submit)
    // Installing a key is a single login. Connecting with the key afterwards keeps the username.
    if (session !is KeyInstallation && session !is RouteTest) SwitchRow(session.saveLabel, "Once the login works", save) { save = it }
    Continue(username.isNotBlank(), ::submit)
}

@Composable
private fun AskLogin(session: ConnectionAttempt, question: Question.Prompt, kind: PromptKind.Login, onNavigate: (Any) -> Unit) {
    val container = LocalContainer.current
    val scope = rememberCoroutineScope()
    val allKeys by remember { container.database.keys().all() }.collectAsStateWithLifecycle(null)
    // The server does not know the key that is about to be installed.
    val installing = session as? KeyInstallation
    val keys = allKeys?.filter { it.id != installing?.key?.id }
    val offerKey = kind.key && (installing == null || !kind.password || !keys.isNullOrEmpty())
    // A test saves nothing.
    val canSave = installing == null && session !is RouteTest
    val byKey = offerKey && (session.byKey || !kind.password)
    // Not saveable: that would hand the password to the system.
    var password by remember { mutableStateOf("") }
    var savePassword by rememberSaveable { mutableStateOf(false) }
    var saveKey by rememberSaveable { mutableStateOf(true) }
    var chosen by remember { mutableStateOf<SshKey?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf(question.problem) }
    val selected = chosen ?: keys?.singleOrNull()

    fun submit(answer: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                answer()
            } catch (e: VaultException) {
                problem = e.message
            } finally {
                busy = false
            }
        }
    }

    StepTitle(question.title.ifBlank { "Log in" })
    if (question.instructions.isNotBlank()) Text(question.instructions)
    problem?.let { Problem(it) }
    if (kind.password && offerKey) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SegmentedButton(!byKey, { session.byKey = false }, SegmentedButtonDefaults.itemShape(0, 2)) { Text("Password") }
            SegmentedButton(byKey, { session.byKey = true }, SegmentedButtonDefaults.itemShape(1, 2)) { Text("Key") }
        }
    }
    if (byKey) {
        if (!kind.password) {
            Text(if (installing == null) "This server asks for a key." else "This server asks for a key. Choose one that it already knows.")
        }
        KeyChoice(keys, selected) { chosen = it }
        TextButton({ onNavigate(AddKey) }) { Text("Add a key") }
        if (selected != null && canSave) {
            SwitchRow("Use this key from now on", "Saved once the login works", saveKey) { saveKey = it }
        }
        Continue(selected != null && !busy) {
            if (selected != null) submit { container.sessions.answerKey(session, question, selected, saveKey && canSave) }
        }
    } else {
        val send = { submit { container.sessions.answerPassword(session, question, password, savePassword && canSave) } }
        PasswordField(password, { password = it }, "Password", Modifier.focusRequester(rememberInitialFocus()), onDone = send)
        if (canSave) {
            SwitchRow(session.saveLabel, "In the vault, once the login works", savePassword) { savePassword = it }
        }
        Continue(!busy, send)
    }
}

@Composable
private fun KeyChoice(keys: List<SshKey>?, selected: SshKey?, onSelect: (SshKey) -> Unit) {
    if (keys?.isEmpty() == true) Hint("There are no keys yet. Generate or import one, then come back here.")
    Column(Modifier.selectableGroup()) {
        keys.orEmpty().forEach { key ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .selectable(key.id == selected?.id, role = Role.RadioButton) { onSelect(key) },
                Arrangement.spacedBy(12.dp),
                Alignment.CenterVertically,
            ) {
                RadioButton(key.id == selected?.id, null)
                Column(Modifier.weight(1f)) {
                    Text(key.name)
                    Hint(keyTypeName(key.algorithm, key.bits))
                }
            }
        }
    }
}

/** Questions that only the server understands, such as for a one-time code. */
@Composable
private fun AskForServer(session: ConnectionAttempt, question: Question.Prompt) {
    val answers = remember { mutableStateListOf(*Array(question.fields.size) { "" }) }
    val focus = rememberInitialFocus()
    fun submit() = session.answerPrompt(answers.toList())
    StepTitle(question.title.ifBlank { "Log in" })
    if (question.instructions.isNotBlank()) Text(question.instructions)
    question.problem?.let { Problem(it) }
    question.fields.forEachIndexed { index, field ->
        val modifier = if (index == 0) Modifier.focusRequester(focus) else Modifier
        val done = if (index == question.fields.lastIndex) ::submit else null
        if (field.echo) {
            CodeField(answers[index], { answers[index] = it }, field.label, modifier, onDone = done)
        } else {
            PasswordField(answers[index], { answers[index] = it }, field.label, modifier, onDone = done)
        }
    }
    Continue(onClick = ::submit)
}

// Log

private val clockTime = DateTimeFormatter.ofPattern("HH:mm:ss")

@Composable
private fun ConnectionLog(session: ConnectionAttempt) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var open by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        TextButton({ open = !open }) { Text(if (open) "Hide log" else "Show log") }
        if (open) {
            TextButton({
                val text = session.log.joinToString("\n") { "${clockTime.format(it.time)} ${it.text}" }
                scope.launch { clipboard.setClipEntry(ClipData.newPlainText("Connection log", text).toClipEntry()) }
            }) { Text("Copy") }
        }
    }
    if (open) {
        Surface(Modifier.fillMaxWidth(), MaterialTheme.shapes.small, MaterialTheme.colorScheme.surfaceContainerLowest) {
            SelectionContainer {
                Column(Modifier.padding(12.dp), Arrangement.spacedBy(4.dp)) {
                    session.log.forEach {
                        Text(
                            "${clockTime.format(it.time)} ${it.text}",
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}
