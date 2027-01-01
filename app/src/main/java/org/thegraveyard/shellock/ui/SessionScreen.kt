package org.thegraveyard.shellock.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily as SystemFontFamily
import android.os.Build
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.layout.isImeVisible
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.connectbot.terminal.MouseMode
import org.connectbot.terminal.Terminal
import org.thegraveyard.shellock.MainActivity
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.data.BackgroundPolicy
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.keybar.KeyAction
import org.thegraveyard.shellock.keybar.KeyBar
import org.thegraveyard.shellock.keybar.StickyModifiers
import org.thegraveyard.shellock.keybar.keepsModifiers
import org.thegraveyard.shellock.session.SessionState
import org.thegraveyard.shellock.session.TerminalBackground
import org.thegraveyard.shellock.session.TerminalForeground
import org.thegraveyard.shellock.session.TerminalSession

/** Types what a key on the bar stands for, with the active Ctrl and Alt. */
private fun TerminalSession.press(action: KeyAction, modifiers: StickyModifiers) {
    val active = mask(modifiers.isCtrlActive(), modifiers.isAltActive(), modifiers.isShiftActive())
    when (action) {
        is KeyAction.Sticky -> {
            modifiers.tap(action.key)
            return
        }

        // The bar opens it itself.
        KeyAction.Keypad -> return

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
    if (!action.keepsModifiers) modifiers.clearTransients()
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
        // Unless this screen is on its way out already.
        LaunchedEffect(Unit) { if (navigation.shownSession == id) navigation.popBackStack() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionView(session: TerminalSession, navigation: NavHostController) {
    val container = LocalContainer.current
    val uris = LocalUriHandler.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by container.settings.settings.collectAsStateWithLifecycle()
    val modifiers = remember { StickyModifiers { android.os.SystemClock.uptimeMillis() } }
    val focus = remember { FocusRequester() }
    var keyboardWanted by remember { mutableStateOf(false) }
    var keyboardSeen by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf<LinkCheck?>(null) }

    KeepScreenOn(settings.keepScreenOn && !session.isClosed)
    RemoteCopy(session, mayCopy(session, settings.remoteCopy))
    LaunchedEffect(session.detached) { if (session.detached) container.sessions.reattach(session) }

    // A sheet or dialog borrows the keyboard, which returns when that closes.
    val covered = sheet || leaving || link != null || !session.established

    // Not before, because connecting may take a keyboard of its own.
    val connected = session.state == SessionState.Connected
    LaunchedEffect(connected) { if (connected) keyboardWanted = true }

    // Only once it has settled: the keyboard of the last question is still closing at first.
    val keyboardOpen = WindowInsets.isImeVisible && !covered
    LaunchedEffect(keyboardOpen) {
        if (keyboardOpen) {
            delay(500)
            keyboardSeen = true
        }
    }

    fun leave() {
        when {
            // Connecting is something to finish or to abandon.
            session.isClosed || !session.established -> container.sessions.close(session)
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
        // Not a reason for the keyboard to return, where it would cover the next screen.
        keyboardWanted = false
        navigation.popBackStack()
    }
    BackHandler { leave() }

    /** Does not ask: going back and forth between sessions is a reason to keep them. */
    fun switchTo(other: TerminalSession) {
        val disconnect = !session.isMosh && !session.isClosed && container.sessions.policy(session) == BackgroundPolicy.DISCONNECT
        navigation.showSession(other.id)
        if (disconnect) container.sessions.close(session)
    }

    val messages = LocalMessages.current
    fun switchToNext() {
        val next = nextOpen(container.sessions.sessions.value, session) { !it.isClosed }
        if (next != null) switchTo(next) else scope.launch { messages.showSnackbar("No other open session") }
    }

    // While connecting, the volume keys keep their usual meaning.
    if (session.established) VolumeKeys { up -> scope.launch { container.settings.update { it.withFontStep(up) } } }

    fun paste() {
        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip ?: return
        if (clip.itemCount > 0) session.emulator.pasteText(clip.getItemAt(0).coerceToText(context).toString())
    }

    val density = LocalDensity.current
    val keyboardTarget = WindowInsets.imeAnimationTarget.getBottom(density)
    val keyboardMoving = WindowInsets.imeAnimationSource.getBottom(density) != keyboardTarget
    val connecting = !session.established
    Box(Modifier.fillMaxSize().background(TerminalBackground)) {
        // The system takes swipes along the bottom edge, also when it draws nothing there.
        val insets = WindowInsets.safeDrawing.union(WindowInsets.mandatorySystemGestures.only(WindowInsetsSides.Bottom))
        // Also there while connecting, so that the server gets the right size from the start.
        val hidden = if (connecting) Modifier.clearAndSetSemantics { } else Modifier
        Column(Modifier.fillMaxSize().windowInsetsPadding(insets).then(hidden)) {
            StatusStrip(session, onClose = ::leave)
            Terminal(
                session.emulator,
                Modifier.weight(1f).fillMaxWidth(),
                initialFontSize = settings.fontSize.sp,
                symbolTypeface = symbolTypeface(context),
                backgroundColor = TerminalBackground,
                foregroundColor = TerminalForeground,
                keyboardEnabled = !connecting,
                showSoftKeyboard = keyboardWanted && !covered,
                focusRequester = focus,
                onTerminalTap = { keyboardWanted = true },
                onImeVisibilityChanged = { visible ->
                    // Also notices when the user closes the keyboard with a gesture.
                    if (!visible) {
                        if (keyboardSeen && !covered) keyboardWanted = false
                        keyboardSeen = false
                    }
                },
                modifierManager = modifiers,
                onLinkClick = { link = checkLink(it.url, it.text) },
                onPasteRequest = ::paste,
                // The remote program would redraw itself for every step of the animation.
                resizeSuspended = keyboardMoving || connecting && keyboardTarget > 0,
                mouseEnabled = session.mouseEnabled,
            )
            KeyBar(
                settings.keyBar, modifiers, keyboardWanted,
                onToggleKeyboard = { keyboardWanted = !keyboardWanted },
                onSessions = { sheet = true },
                onNextSession = ::switchToNext,
                onAction = { session.press(it, modifiers) },
            )
        }
        if (connecting) {
            ConnectScreen(session, onClose = ::leave, onRetry = { container.sessions.reconnect(session) }, { navigation.navigate(it) })
        }
        SnackbarHost(LocalMessages.current, Modifier.align(Alignment.BottomCenter).safeDrawingPadding())
    }

    if (sheet) {
        SessionSheet(
            session, ::paste,
            onSwitch = ::switchTo,
            onLeave = ::leave,
            onEdit = {
                keyboardWanted = false
                navigation.navigate(EditConnection(session.connection.id))
            },
            onFiles = {
                keyboardWanted = false
                navigation.navigate(FilesRoute(container.sessions.browse(session).id))
            },
        ) { sheet = false }
    }
    link?.let { check ->
        LinkDialog(
            check,
            onOpen = { address ->
                link = null
                runCatching { uris.openUri(address) }
            },
            onCopy = {
                link = null
                context.copy("Link", check.target)
            },
            onDismiss = { link = null },
        )
    }
    if (leaving) {
        fun keepRunning() {
            keyboardWanted = false
            leaving = false
            navigation.popBackStack()
        }
        AlertDialog(
            onDismissRequest = { leaving = false },
            title = {
                // Back goes on leaving, with the choice that loses nothing. A tap outside returns to the terminal.
                BackHandler { keepRunning() }
                Text("Keep ${session.title} running?")
            },
            text = { Text("It can stay connected in the background. Programs that run in it end when you disconnect.") },
            confirmButton = {
                TextButton(::keepRunning) { Text("Keep running") }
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

/** The first open session after [current], starting again at the top of the list after the last. */
internal fun <T> nextOpen(sessions: List<T>, current: T, isOpen: (T) -> Boolean): T? {
    val start = sessions.indexOf(current)
    return (1 until sessions.size).map { sessions[(start + it).mod(sessions.size)] }.firstOrNull { it != current && isOpen(it) }
}

private var symbols: Typeface? = null

/** Has what Android's fonts lack, and leaves every other character to them. */
private fun symbolTypeface(context: Context) = symbols ?: run {
    val family = SystemFontFamily.Builder(Font.Builder(context.resources, R.font.terminal_symbols).build()).build()
    Typeface.CustomFallbackBuilder(family).setSystemFallback("monospace").build().also { symbols = it }
}

private fun Context.copy(label: String, text: String) {
    val copied = runCatching {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, text))
    }
    // Newer versions of Android show what was copied.
    when {
        copied.isFailure -> Toast.makeText(this, "Too much text to copy", Toast.LENGTH_SHORT).show()
        Build.VERSION.SDK_INT < 33 -> Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }
}

/** As the connection is saved now, not as it was when the session began: taking this back works at once. */
@Composable
private fun mayCopy(session: TerminalSession, default: Boolean): Boolean {
    val database = LocalContainer.current.database
    val connections by remember { database.connections().all() }.collectAsStateWithLifecycle(null)
    val connection = connections?.let { all -> all.find { it.id == session.connection.id } ?: session.connection }
    return connection != null && (connection.remoteCopy ?: default)
}

/** Only for the session on screen: others must not change the clipboard behind the user's back. */
@Composable
private fun RemoteCopy(session: TerminalSession, allowed: Boolean) {
    val context = LocalContext.current
    LifecycleResumeEffect(session, allowed) {
        if (allowed) {
            session.onCopy = { context.copy("Terminal", it) }
        }
        onPauseOrDispose { session.onCopy = null }
    }
}

@Composable
private fun LightStatusBarIcons() {
    val window = LocalActivity.current?.window ?: return
    // Once more when the system switches, as that also sets the icons.
    val dark = isSystemInDarkTheme()
    DisposableEffect(window, dark) {
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.isAppearanceLightStatusBars = false
        onDispose { bars.isAppearanceLightStatusBars = !dark }
    }
}

@Composable
private fun VolumeKeys(onPress: (up: Boolean) -> Unit) {
    val activity = LocalActivity.current as? MainActivity ?: return
    val current by rememberUpdatedState(onPress)
    DisposableEffect(activity) {
        val handler = { up: Boolean -> current(up) }
        activity.onVolumeKey = handler
        // The next session may have taken over already.
        onDispose { if (activity.onVolumeKey === handler) activity.onVolumeKey = null }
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
private fun StatusStrip(session: TerminalSession, onClose: () -> Unit) {
    val container = LocalContainer.current
    val state = session.state
    if (!session.established) return
    val telnet = session.connection.protocol == Protocol.TELNET
    if (state == SessionState.Connected && session.reachable && !telnet) return
    val closed = state as? SessionState.Closed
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
            }
            if (closed != null) {
                // Takes it off the list of sessions, as its × there does.
                TextButton(onClose) { Text("Close") }
                TextButton({ container.sessions.reconnect(session) }) { Text("Reconnect") }
            }
            if (session.detached) TextButton({ container.sessions.reattach(session) }) { Text("Resume") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionSheet(
    session: TerminalSession,
    onPaste: () -> Unit,
    onSwitch: (TerminalSession) -> Unit,
    onLeave: () -> Unit,
    onEdit: () -> Unit,
    onFiles: () -> Unit,
    onDismiss: () -> Unit,
) {
    val container = LocalContainer.current
    var closing by remember { mutableStateOf<TerminalSession?>(null) }
    val sessions by container.sessions.sessions.collectAsStateWithLifecycle()
    val snippets by remember { container.database.snippets().all() }.collectAsStateWithLifecycle(emptyList())
    val mouse by session.emulator.mouseMode.collectAsStateWithLifecycle()
    var choosingSnippet by remember { mutableStateOf(false) }

    @Composable
    fun action(text: String, hint: String? = null, onClick: () -> Unit) = Box(Modifier.padding(horizontal = 16.dp)) { LinkRow(text, hint, onClick) }

    closing?.let { other ->
        ConfirmDialog(
            "Close ${other.title}?",
            "Its file transfers stop as well.",
            "Close",
            onDismiss = { closing = null },
        ) {
            container.sessions.close(other)
            if (other === session) onDismiss()
        }
    }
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
                            if (!selected) onSwitch(it)
                        },
                        onClose = {
                            if (container.sessions.transfersOn(it) > 0) {
                                closing = it
                            } else {
                                container.sessions.close(it)
                                if (selected) onDismiss()
                            }
                        },
                    )
                }
            }
            action("New connection") {
                onDismiss()
                onLeave()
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
            if (session.connection.protocol != Protocol.TELNET) {
                action("Files", "Browse, download and upload") {
                    onDismiss()
                    onFiles()
                }
            }
            action("Edit this connection", "Changes apply the next time it connects") {
                onDismiss()
                onEdit()
            }
        }
    }
}
