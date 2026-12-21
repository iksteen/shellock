package org.thegraveyard.shellock.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.LocalTime
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.thegraveyard.shellock.core.CloseReason
import org.thegraveyard.shellock.core.ConnectStep
import org.thegraveyard.shellock.core.HostKey
import org.thegraveyard.shellock.core.PromptField
import org.thegraveyard.shellock.core.PromptKind
import org.thegraveyard.shellock.core.Session
import org.thegraveyard.shellock.core.SessionEvent
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.KnownHost
import org.thegraveyard.shellock.data.Protocol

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

    /**
     * Mosh sessions are saved in the vault, to continue after Android has closed the app, so a mosh
     * connection sets it up first where the device allows one. [problem]: why the last try failed.
     */
    data class SetUpVault(val problem: String?) : Question

    /** [problem]: why the previous answer did not do. */
    data class Prompt(
        val kind: PromptKind,
        val title: String,
        val instructions: String,
        val problem: String?,
        val fields: List<PromptField>,
    ) : Question
}

/** The stages that connecting with this protocol goes through. */
val Protocol.steps
    get() = when (this) {
        Protocol.SSH -> listOf(ConnectStep.CONNECT, ConnectStep.VERIFY, ConnectStep.LOGIN)
        Protocol.MOSH -> listOf(ConnectStep.CONNECT, ConnectStep.VERIFY, ConnectStep.LOGIN, ConnectStep.MOSH)
        Protocol.TELNET -> listOf(ConnectStep.CONNECT)
    }

/** What the user entered while connecting and wants to keep, once it turns out to work. */
class Learned private constructor(
    val username: String?,
    private val accepted: Choice,
    private val latest: Choice,
) {
    private class Choice(val password: ByteArray? = null, val keyId: Long? = null)

    constructor(username: String? = null) : this(username, Choice(), Choice())

    val password get() = latest.password ?: accepted.password
    val keyId get() = latest.keyId ?: accepted.keyId

    /** Another way to log in replaces the previous one, which evidently did not work. */
    fun withLogin(password: ByteArray?, keyId: Long?) = Learned(username, accepted, Choice(password, keyId))

    /** The previous way did work, and the server wants another one in addition. */
    fun withStepAccepted() = Learned(username, Choice(password, keyId), Choice())

    val isEmpty get() = username == null && password == null && keyId == null
}

data class LogLine(val time: LocalTime, val text: String)

/**
 * A connection on its way to something useful, which may be retried. The user is guided
 * through it by the connect screen. Everything except output is confined to the main thread.
 */
abstract class ConnectionAttempt(
    val id: String,
    title: String,
    connection: Connection,
    private val scope: CoroutineScope,
    private val onEvent: (ConnectionAttempt, SessionEvent) -> Unit,
) {
    var title by mutableStateOf(title)
    var connection by mutableStateOf(connection)
    var state by mutableStateOf<SessionState>(SessionState.Connecting("Connecting…"))
    var question by mutableStateOf<Question?>(null)

    abstract val steps: List<ConnectStep>

    /** How far the latest attempt got. */
    var step by mutableStateOf(ConnectStep.CONNECT)
        private set

    /** Whether that attempt reached its goal, even if it has closed since. */
    var established by mutableStateOf(false)

    /** What happened during that attempt. Never contains secrets. */
    val log = mutableStateListOf<LogLine>()

    /** The way to log in that the user chose last, also when asked again. */
    var byKey by mutableStateOf(false)

    /** To be saved with the connection. The password is already sealed by the vault. */
    var learned = Learned()

    /** The user refused access to the local network, which this host seems to need. */
    var localNetworkRefused by mutableStateOf(false)

    var core: Session? = null
        private set

    /** Completed once the vault is ready, while [Question.SetUpVault] waits for it. */
    var vaultReady: CompletableDeferred<Unit>? = null

    val isClosed get() = state is SessionState.Closed

    /** Before a new attempt. */
    fun begin() {
        step = ConnectStep.CONNECT
        established = false
        question = null
        learned = Learned()
        log.clear()
        progress("Connecting…")
    }

    fun progress(message: String) {
        state = SessionState.Connecting(message)
        note(message)
    }

    fun note(message: String) {
        if (log.lastOrNull()?.text != message) log += LogLine(LocalTime.now(), message)
    }

    fun fail(message: String, reason: CloseReason? = null) {
        question = null
        state = SessionState.Closed(reason, message)
        if (!established && message.isNotEmpty()) note(message)
    }

    open fun attach(core: Session) {
        this.core = core
        thread(name = "session-$id") {
            while (true) {
                val event = core.nextEvent() ?: break
                if (event is SessionEvent.Output) {
                    show(event.data)
                } else {
                    scope.launch { if (this@ConnectionAttempt.core === core) handle(event) }
                }
            }
            // On the main thread, where everything else uses it, and after the last event.
            scope.launch {
                if (this@ConnectionAttempt.core === core) this@ConnectionAttempt.core = null
                core.close()
            }
        }
    }

    /** Called on a thread of its own. */
    protected open fun show(data: ByteArray) {}

    protected open fun handle(event: SessionEvent) {
        when (event) {
            is SessionEvent.Status -> {
                step = event.step
                progress(event.message)
            }
            is SessionEvent.Connected -> {
                established = true
                state = SessionState.Connected
            }
            is SessionEvent.Prompt -> question =
                Question.Prompt(event.kind, event.title, event.instructions, event.problem, event.fields)
            is SessionEvent.Closed -> {
                core = null
                fail(event.detail.replace(osError, "").replaceFirstChar(Char::uppercase), event.reason)
            }
            is SessionEvent.LoginStepAccepted -> learned = learned.withStepAccepted()
            is SessionEvent.KeyInstalled, is SessionEvent.Reachable,
            is SessionEvent.VerifyHostKey, is SessionEvent.Output,
            -> {}
        }
        onEvent(this, event)
    }

    fun answerHostKey(accept: Boolean) {
        question = null
        core?.answerHostKey(accept)
    }

    /** Null cancels the attempt. */
    fun answerPrompt(answers: List<String>?) {
        question = null
        core?.answerPrompt(answers)
    }

    /** Answers a login question with an unencrypted private key. */
    fun answerKey(privateKey: ByteArray) {
        question = null
        core?.answerKey(privateKey)
    }

    /** Ends the connection; the state changes to closed when that is done. */
    fun disconnect() {
        core?.disconnect()
    }

    /** Ends the connection without waiting for anything. */
    open fun dispose() {
        core?.disconnect()
        core = null
    }
}
