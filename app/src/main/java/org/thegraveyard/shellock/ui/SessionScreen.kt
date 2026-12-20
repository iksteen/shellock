package org.thegraveyard.shellock.ui

import android.content.Intent
import android.content.ClipboardManager
import android.net.Uri
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imeAnimationSource
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.mandatorySystemGestures
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import org.thegraveyard.shellock.data.BackgroundPolicy
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.keybar.KeyAction
import org.thegraveyard.shellock.keybar.KeyBar
import org.thegraveyard.shellock.keybar.StickyModifiers
import org.thegraveyard.shellock.session.Question
import org.thegraveyard.shellock.session.SessionState
import org.thegraveyard.shellock.session.TerminalBackground
import org.thegraveyard.shellock.session.TerminalForeground
import org.thegraveyard.shellock.session.TerminalSession
import org.thegraveyard.shellock.core.CloseReason
import org.connectbot.terminal.MouseMode
import org.connectbot.terminal.Terminal

/** Types what a key on the bar stands for, with the active Ctrl and Alt. */
private fun TerminalSession.press(action: KeyAction, modifiers: StickyModifiers) {
    val active = mask(modifiers.isCtrlActive(), modifiers.isAltActive(), modifiers.isShiftActive())
    when (action) {
        is KeyAction.Sticky -> {
            modifiers.tap(action.key)
            return
        }

        is KeyAction.Special ->
            emulator.dispatchKey(active or mask(action.ctrl, action.alt, action.shift), action.key.code)

        is KeyAction.Combo ->
            emulator.dispatchCharacter(active or mask(action.ctrl, action.alt, false), action.char.codePointAt(0))

        is KeyAction.Text -> if (action.text.codePointCount(0, action.text.length) == 1) {
            emulator.dispatchCharacter(active, action.text.codePointAt(0))
        } else {
            write(action.text.replace('\n', '\r'))
        }
    }
    modifiers.clearTransients()
}

/** Modifiers as [org.connectbot.terminal.TerminalEmulator.dispatchKey] expects them. */
private fun mask(ctrl: Boolean, alt: Boolean, shift: Boolean) =
    (if (shift) 1 else 0) or (if (alt) 2 else 0) or (if (ctrl) 4 else 0)

@Composable
fun SessionScreen(id: String, navigation: NavHostController) {
    val container = LocalContainer.current
    val sessions by container.sessions.sessions.collectAsStateWithLifecycle()
    val restored by container.sessions.restored.collectAsStateWithLifecycle()
    val session = sessions.find { it.id == id }
    if (session != null) {
        LightStatusBarIcons()
        // Everything about the view belongs to one session. Dark, to go with the terminal.
        key(id) { ShellockTheme(dark = true) { SessionView(session, navigation) } }
    } else if (restored) {
        LaunchedEffect(Unit) { navigation.popBackStack() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionView(session: TerminalSession, navigation: NavHostController) {
    val container = LocalContainer.current
    val uris = LocalUriHandler.current
    val context = LocalContext.current
    val settings by container.settings.settings.collectAsStateWithLifecycle()
    val modifiers = remember { StickyModifiers { android.os.SystemClock.uptimeMillis() } }
    val focus = remember { FocusRequester() }
    var keyboardWanted by remember { mutableStateOf(false) }
    var keyboardSeen by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf<String?>(null) }

    KeepScreenOn(settings.keepScreenOn && !session.isClosed)
    LaunchedEffect(session.detached) { if (session.detached) container.sessions.reattach(session) }

    // A sheet or dialog borrows the keyboard, which returns when that closes.
    val covered = sheet || leaving || link != null || session.question != null

    // Not before, because the connection may have questions of its own first.
    val connected = session.state == SessionState.Connected
    LaunchedEffect(connected) { if (connected) keyboardWanted = true }

    fun leave() {
        when {
            session.isClosed -> container.sessions.close(session)
            session.isMosh -> {}
            else -> when (container.sessions.policy(session)) {
                BackgroundPolicy.ASK -> {
                    leaving = true
                    return
                }
                BackgroundPolicy.DISCONNECT -> container.sessions.close(session)
                BackgroundPolicy.KEEP -> {}
            }
        }
        navigation.popBackStack()
    }
    BackHandler { leave() }

    fun paste() {
        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip ?: return
        if (clip.itemCount > 0) session.emulator.pasteText(clip.getItemAt(0).coerceToText(context).toString())
    }

    val density = LocalDensity.current
    val keyboardMoving = WindowInsets.imeAnimationSource.getBottom(density) != WindowInsets.imeAnimationTarget.getBottom(density)
    Box(Modifier.fillMaxSize().background(TerminalBackground)) {
        // The system takes swipes along the bottom edge, also when it draws nothing there.
        val insets = WindowInsets.safeDrawing.union(WindowInsets.mandatorySystemGestures.only(WindowInsetsSides.Bottom))
        Column(Modifier.fillMaxSize().windowInsetsPadding(insets)) {
            StatusStrip(session)
            key(settings.fontSize) {
                Terminal(
                    session.emulator,
                    Modifier.weight(1f).fillMaxWidth(),
                    initialFontSize = settings.fontSize.sp,
                    backgroundColor = TerminalBackground,
                    foregroundColor = TerminalForeground,
                    keyboardEnabled = true,
                    showSoftKeyboard = keyboardWanted && !covered,
                    focusRequester = focus,
                    onTerminalTap = { keyboardWanted = true },
                    onImeVisibilityChanged = { visible ->
                        // Also notices when the user closes the keyboard with a gesture.
                        if (!visible && keyboardSeen && !covered) keyboardWanted = false
                        keyboardSeen = visible
                    },
                    modifierManager = modifiers,
                    onHyperlinkClick = { link = webLink(it) },
                    onPasteRequest = ::paste,
                    // The remote program would redraw itself for every step of the animation.
                    resizeSuspended = keyboardMoving,
                    mouseEnabled = session.mouseEnabled,
                )
            }
            KeyBar(
                settings.keyBar, modifiers, keyboardWanted,
                onToggleKeyboard = { keyboardWanted = !keyboardWanted },
                onSessions = { sheet = true },
                onAction = { session.press(it, modifiers) },
            )
        }
        SnackbarHost(LocalMessages.current, Modifier.align(Alignment.BottomCenter).safeDrawingPadding())
    }

    session.question?.let { QuestionDialog(session, it) }
    if (sheet) SessionSheet(session, navigation, ::paste) { sheet = false }
    link?.let { target ->
        // The text of a link can say something else than where it leads.
        AlertDialog(
            onDismissRequest = { link = null },
            title = { Text("Open this link?") },
            text = { SelectionContainer { Text(target, fontFamily = FontFamily.Monospace) } },
            confirmButton = {
                TextButton({
                    link = null
                    runCatching { uris.openUri(target) }
                }) { Text("Open") }
            },
            dismissButton = { TextButton({ link = null }) { Text("Cancel") } },
        )
    }
    if (leaving) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            title = { Text("Keep ${session.title} running?") },
            text = { Text("It can stay connected in the background. Programs that run in it end when you disconnect.") },
            confirmButton = {
                TextButton({
                    leaving = false
                    navigation.popBackStack()
                }) { Text("Keep running") }
            },
            dismissButton = {
                TextButton({
                    leaving = false
                    container.sessions.close(session)
                    navigation.popBackStack()
                }) { Text("Disconnect") }
            },
        )
    }
}

/** The remote side chooses the target, so nothing that could reach into other apps. */
internal fun webLink(target: String): String? {
    val scheme = target.substringBefore("://", "").lowercase()
    return when {
        target.any { it.isISOControl() || it.isWhitespace() } -> null
        scheme == "http" || scheme == "https" -> target
        scheme.isEmpty() && ':' !in target.substringBefore('/') -> "https://$target"
        else -> null
    }
}

@Composable
private fun LightStatusBarIcons() {
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window) {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val before = bars.isAppearanceLightStatusBars
        bars.isAppearanceLightStatusBars = false
        onDispose { bars.isAppearanceLightStatusBars = before }
    }
}

@Composable
private fun KeepScreenOn(on: Boolean) {
    val window = LocalActivity.current?.window
    DisposableEffect(window, on) {
        if (on) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { if (on) window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

/** Only there when something is worth knowing: progress, trouble, or a lack of encryption. */
@Composable
private fun StatusStrip(session: TerminalSession) {
    val container = LocalContainer.current
    val context = LocalContext.current
    val state = session.state
    val telnet = session.connection.protocol == Protocol.TELNET
    if (state == SessionState.Connected && session.reachable && !telnet) return
    val closed = state as? SessionState.Closed
    val needsPermission = session.localNetworkRefused &&
        (state is SessionState.Connecting || closed?.reason == CloseReason.NETWORK)
    val failed = closed != null && !closed.isNormal
    Surface(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        color = if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                if (state == SessionState.Connected && session.reachable) {
                    Text("Telnet · not encrypted", color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.labelMedium)
                } else {
                    Text(describe(session), style = MaterialTheme.typography.bodyMedium)
                }
                if (needsPermission) {
                    Text(
                        "Shellock may not connect to devices on the local network. Allow “Nearby devices” in the app's settings.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (needsPermission) {
                TextButton({
                    val uri = Uri.fromParts("package", context.packageName, null)
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
                }) { Text("Settings") }
            }
            if (closed != null) TextButton({ container.sessions.reconnect(session) }) { Text("Reconnect") }
            if (session.detached) TextButton({ container.sessions.reattach(session) }) { Text("Resume") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionSheet(session: TerminalSession, navigation: NavHostController, onPaste: () -> Unit, onDismiss: () -> Unit) {
    val container = LocalContainer.current
    val sessions by container.sessions.sessions.collectAsStateWithLifecycle()
    val snippets by remember { container.database.snippets().all() }.collectAsStateWithLifecycle(emptyList())
    val mouse by session.emulator.mouseMode.collectAsStateWithLifecycle()
    var choosingSnippet by remember { mutableStateOf(false) }

    @Composable
    fun action(text: String, hint: String? = null, onClick: () -> Unit) = Box(Modifier.padding(horizontal = 16.dp)) { LinkRow(text, hint, onClick) }

    ModalBottomSheet(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (choosingSnippet) {
                SectionTitle("Run a snippet", Modifier.padding(horizontal = 16.dp))
                snippets.forEach { snippet ->
                    action(snippet.name, snippet.text.lineSequence().first()) {
                        session.write(snippet.typed)
                        onDismiss()
                    }
                }
                return@Column
            }
            SectionTitle("Sessions", Modifier.padding(horizontal = 16.dp))
            sessions.forEach {
                val selected = it === session
                Surface(color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent) {
                    SessionItem(
                        it,
                        onClick = {
                            onDismiss()
                            if (!selected) navigation.showSession(it.id)
                        },
                        onClose = {
                            container.sessions.close(it)
                            if (selected) onDismiss()
                        },
                    )
                }
            }
            action("New connection") {
                onDismiss()
                navigation.popBackStack(Home, false)
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionTitle(session.title, Modifier.padding(horizontal = 16.dp))
            if (!session.isClosed) {
                action("Paste") {
                    onPaste()
                    onDismiss()
                }
                if (snippets.isNotEmpty()) action("Run a snippet…") { choosingSnippet = true }
                if (mouse != MouseMode.Off || !session.mouseEnabled) {
                    Box(Modifier.padding(horizontal = 16.dp)) {
                        SwitchRow("Use touch as a mouse", "Switch off to select text while a program uses the mouse", session.mouseEnabled) {
                            session.mouseEnabled = it
                        }
                    }
                }
            } else {
                action("Reconnect") {
                    container.sessions.reconnect(session)
                    onDismiss()
                }
            }
            action("Edit this connection", "Changes apply the next time it connects") {
                onDismiss()
                navigation.navigate(EditConnection(session.connection.id))
            }
        }
    }
}

@Composable
private fun QuestionDialog(session: TerminalSession, question: Question) {
    val manager = LocalContainer.current.sessions
    when (question) {
        is Question.NewHostKey -> AlertDialog(
            // Deliberately not dismissed by a stray touch.
            onDismissRequest = {},
            title = { Text("Is this the right server?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("This is the first connection to ${question.key.host}. Compare its fingerprint with what the server's administrator gave you.")
                    Fingerprint(question.key.algorithm, question.key.fingerprint)
                }
            },
            confirmButton = { TextButton({ manager.trustHostKey(session, question) }) { Text("Trust and connect") } },
            dismissButton = { TextButton({ session.answerHostKey(false) }) { Text("Cancel") } },
        )

        is Question.ChangedHostKey -> AlertDialog(
            onDismissRequest = {},
            title = { Text("The server's key has changed") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Someone may be intercepting the connection to ${question.key.host}. The server may also have been reinstalled. " +
                            "Nothing was sent, and Shellock will not connect.",
                    )
                    Text("Expected", style = MaterialTheme.typography.labelMedium)
                    Fingerprint(question.known.algorithm, question.known.fingerprint)
                    Text("Presented", style = MaterialTheme.typography.labelMedium)
                    Fingerprint(question.key.algorithm, question.key.fingerprint)
                    Text("If you have checked that the new key is right, forget the old one under Settings, Known hosts.")
                }
            },
            confirmButton = { TextButton({ session.answerHostKey(false) }) { Text("Disconnect") } },
        )

        is Question.Prompt -> PromptDialog(session, question)
    }
}

@Composable
private fun Fingerprint(algorithm: String, fingerprint: String) = SelectionContainer {
    Text(
        keyTypeName(algorithm, null) + "\n" + fingerprint,
        fontFamily = FontFamily.Monospace,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun PromptDialog(session: TerminalSession, prompt: Question.Prompt) {
    SecureWindow()
    val answers = remember(prompt) { mutableStateListOf(*Array(prompt.fields.size) { "" }) }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(prompt.title.ifBlank { "Log in to ${session.title}" }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                if (prompt.instructions.isNotBlank()) Text(prompt.instructions)
                prompt.fields.forEachIndexed { index, field ->
                    if (field.echo) {
                        CodeField(answers[index], { answers[index] = it }, field.label)
                    } else {
                        PasswordField(answers[index], { answers[index] = it }, field.label)
                    }
                }
            }
        },
        confirmButton = { TextButton({ session.answerPrompt(answers.toList()) }) { Text("Continue") } },
        dismissButton = { TextButton({ session.answerPrompt(null) }) { Text("Cancel") } },
    )
}
