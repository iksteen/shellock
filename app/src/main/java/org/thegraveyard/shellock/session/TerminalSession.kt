package org.thegraveyard.shellock.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CoroutineScope
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import org.thegraveyard.shellock.core.Session
import org.thegraveyard.shellock.core.SessionEvent
import org.thegraveyard.shellock.core.TerminalSize
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Protocol

val TerminalBackground = Color(0xFF0A0F1C)
val TerminalForeground = Color(0xFFE6EDF7)

/** A terminal and the connection behind it, which may be replaced by reconnecting. */
class TerminalSession(
    id: String,
    title: String,
    connection: Connection,
    scope: CoroutineScope,
    onEvent: (ConnectionAttempt, SessionEvent) -> Unit,
) : ConnectionAttempt(id, title, connection, scope, onEvent) {
    override val steps get() = connection.protocol.steps

    /** Mosh only: whether the server is responding. */
    var reachable by mutableStateOf(true)
        private set

    /** Whether touches may act as a mouse, when the remote application wants one. */
    var mouseEnabled by mutableStateOf(true)

    /** A mosh session left by an earlier process, of which only the snapshot exists. */
    var detached by mutableStateOf(false)

    /** What to do with text that the remote application wants to copy. Set while the terminal may copy. */
    var onCopy: ((String) -> Unit)? = null

    val emulator: TerminalEmulator = TerminalEmulatorFactory.create(
        defaultForeground = TerminalForeground,
        defaultBackground = TerminalBackground,
        onKeyboardInput = { core?.write(it) },
        onResize = { core?.resize(TerminalSize(it.columns.toUInt(), it.rows.toUInt())) },
        onClipboardCopy = { onCopy?.invoke(it) },
        autoDetectUrls = true,
    ).apply { setDefaultColors(TerminalForeground.toArgb(), TerminalBackground.toArgb()) }

    val size: TerminalSize
        get() = emulator.dimensions.let { TerminalSize(it.columns.toUInt(), it.rows.toUInt()) }

    val isMosh get() = connection.protocol == Protocol.MOSH

    override fun attach(core: Session) {
        detached = false
        reachable = true
        super.attach(core)
    }

    override fun show(data: ByteArray) = try {
        emulator.writeInput(data)
    } catch (_: IllegalStateException) {
        // The terminal was closed while the last output arrived.
    }

    override fun handle(event: SessionEvent) {
        if (event is SessionEvent.Reachable) reachable = event.reachable
        super.handle(event)
    }

    fun write(text: String) {
        core?.write(text.toByteArray())
    }

    /** Also frees the terminal. Its view must be gone. */
    override fun dispose() {
        super.dispose()
        emulator.close()
    }
}
