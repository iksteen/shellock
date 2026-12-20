package org.thegraveyard.shellock.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import org.thegraveyard.shellock.core.CloseReason
import org.thegraveyard.shellock.core.HostKey
import org.thegraveyard.shellock.core.PromptField
import org.thegraveyard.shellock.core.Session
import org.thegraveyard.shellock.core.SessionEvent
import org.thegraveyard.shellock.core.TerminalSize
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.KnownHost
import org.thegraveyard.shellock.data.Protocol

val TerminalBackground = Color(0xFF0B100E)
val TerminalForeground = Color(0xFFDEE5E0)

sealed interface SessionState {
    data class Connecting(val message: String) : SessionState

    data object Connected : SessionState

    /** Mosh without network activity. */
    data object Paused : SessionState

    /** [localNetworkBlocked]: the missing permission is the likely cause. */
    data class Closed(
        val reason: CloseReason?,
        val detail: String,
    ) : SessionState {
        val isNormal get() = reason == CloseReason.REMOTE_EXIT || reason == CloseReason.LOCAL_CLOSE
    }
}

/** Means nothing to a user, and the message itself already says what happened. */
private val osError = Regex(""" \(os error \d+\)""")

/** Something only the user can decide before the connection continues. */
sealed interface Question {
    data class NewHostKey(val key: HostKey) : Question

    data class ChangedHostKey(val key: HostKey, val known: KnownHost) : Question

    data class Prompt(val title: String, val instructions: String, val fields: List<PromptField>) : Question
}

/**
 * A terminal and the connection behind it, which may be replaced by reconnecting.
 * Everything except the terminal's output is confined to the main thread.
 */
class TerminalSession(
    val id: String,
    val title: String,
    connection: Connection,
    private val scope: CoroutineScope,
    private val onEvent: (TerminalSession, SessionEvent) -> Unit,
) {
    var connection by mutableStateOf(connection)
    var state by mutableStateOf<SessionState>(SessionState.Connecting("Connecting…"))
    var question by mutableStateOf<Question?>(null)

    /** Mosh only: whether the server is responding. */
    var reachable by mutableStateOf(true)

    /** The user refused access to the local network, which this host seems to need. */
    var localNetworkRefused by mutableStateOf(false)

    /** Whether touches may act as a mouse, when the remote application wants one. */
    var mouseEnabled by mutableStateOf(true)

    /** A mosh session left by an earlier process, of which only the snapshot exists. */
    var detached by mutableStateOf(false)

    var core: Session? = null
        private set

    val emulator: TerminalEmulator = TerminalEmulatorFactory.create(
        defaultForeground = TerminalForeground,
        defaultBackground = TerminalBackground,
        onKeyboardInput = { core?.write(it) },
        onResize = { core?.resize(TerminalSize(it.columns.toUInt(), it.rows.toUInt())) },
        autoDetectUrls = true,
    ).apply { setDefaultColors(TerminalForeground.toArgb(), TerminalBackground.toArgb()) }

    val size: TerminalSize
        get() = emulator.dimensions.let { TerminalSize(it.columns.toUInt(), it.rows.toUInt()) }

    val isMosh get() = connection.protocol == Protocol.MOSH
    val isClosed get() = state is SessionState.Closed

    fun attach(core: Session) {
        this.core = core
        detached = false
        reachable = true
        thread(name = "session-$id") {
            while (true) {
                val event = core.nextEvent() ?: break
                if (event is SessionEvent.Output) {
                    show(event.data)
                } else {
                    scope.launch { if (this@TerminalSession.core === core) handle(event) }
                }
            }
            core.close()
        }
    }

    private fun show(data: ByteArray) = try {
        emulator.writeInput(data)
    } catch (_: IllegalStateException) {
        // The terminal was closed while the last output arrived.
    }

    private fun handle(event: SessionEvent) {
        when (event) {
            is SessionEvent.Status -> state = SessionState.Connecting(event.message)
            is SessionEvent.Connected -> state = SessionState.Connected
            is SessionEvent.Reachable -> reachable = event.reachable
            is SessionEvent.Prompt -> question = Question.Prompt(event.title, event.instructions, event.fields)
            is SessionEvent.Closed -> {
                core = null
                question = null
                state = SessionState.Closed(event.reason, event.detail.replace(osError, "").replaceFirstChar(Char::uppercase))
            }
            is SessionEvent.VerifyHostKey, is SessionEvent.Output -> {}
        }
        onEvent(this, event)
    }

    fun answerHostKey(accept: Boolean) {
        question = null
        core?.answerHostKey(accept)
    }

    /** Null cancels the connection attempt. */
    fun answerPrompt(answers: List<String>?) {
        question = null
        core?.answerPrompt(answers)
    }

    fun write(text: String) {
        core?.write(text.toByteArray())
    }

    /** Ends the connection; the state changes to closed when that is done. */
    fun disconnect() {
        core?.disconnect()
    }

    /** Frees the terminal. Its view must be gone. */
    fun dispose() {
        core?.disconnect()
        core = null
        emulator.close()
    }
}
