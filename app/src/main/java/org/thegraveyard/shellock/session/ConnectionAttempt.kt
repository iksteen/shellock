package org.thegraveyard.shellock.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import org.thegraveyard.shellock.data.HopKind
import org.thegraveyard.shellock.data.KnownHost
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.Route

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

/**
 * One stage on the way to the server, as the connect screen shows it: a jump host, a proxy or the
 * server itself, with the steps it goes through.
 */
data class Leg(val host: String, val port: Int, val kind: String, val steps: List<ConnectStep>) {
    val address get() = "$host : $port"
}

private val jumpSteps = listOf(ConnectStep.CONNECT, ConnectStep.VERIFY, ConnectStep.LOGIN)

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

    /** The steps on the server itself. */
    abstract val steps: List<ConnectStep>

    /** How far the latest attempt got: on which [legs] entry, and at which of its steps. */
    var step by mutableStateOf(ConnectStep.CONNECT)
        private set
    var hop by mutableIntStateOf(0)
        private set

    /** The route of the latest attempt. Null before it is known. */
    var plan by mutableStateOf<Plan?>(null)

    /** The network that [plan] was chosen for, or that a mosh session last followed. */
    var network by mutableStateOf(NetworkState())

    /** The connection's routes besides its own host, to choose from. */
    var routes by mutableStateOf<List<Route>>(emptyList())

    /** Which route to take next time. */
    var routeChoice by mutableStateOf<RouteChoice>(RouteChoice.Automatic)

    /** The jump hosts and proxies of [plan], followed by the server; just the server without a plan. */
    val legs: List<Leg>
        get() {
            val plan = plan
            val kind = when (connection.protocol) {
                Protocol.SSH -> "SSH"
                Protocol.MOSH -> "Mosh"
                Protocol.TELNET -> "Telnet"
            }
            val server = Leg(plan?.host ?: connection.host, plan?.port ?: connection.port, kind, steps)
            return plan?.steps.orEmpty().map { step ->
                when (step) {
                    is Step.Jump -> Leg(step.host, step.port, "SSH jump host", jumpSteps)
                    is Step.Proxy -> Leg(step.host, step.port, if (step.hop.kind == HopKind.HTTP) "HTTP proxy" else "SOCKS5 proxy", listOf(ConnectStep.CONNECT))
                }
            } + server
        }

    /** The index of the server itself in [legs]. */
    val serverHop get() = plan?.steps?.size ?: 0

    /** Whether that attempt reached its goal, even if it has closed since. */
    var established by mutableStateOf(false)

    /** What happened during that attempt. Never contains secrets. */
    val log = mutableStateListOf<LogLine>()

    /** The way to log in that the user chose last, also when asked again. */
    var byKey by mutableStateOf(false)

    private val learnedByHop = mutableMapOf<Int, Learned>()

    /**
     * To be saved with the jump host or server of the current [hop]. The password is already
     * sealed by the vault.
     */
    var learned: Learned
        get() = learnedByHop[hop] ?: Learned()
        set(value) {
            learnedByHop[hop] = value
        }

    /** What was learned on each hop, which is then forgotten here. */
    fun takeLearned(): Map<Int, Learned> = learnedByHop.toMap().also { learnedByHop.clear() }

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
        hop = 0
        established = false
        question = null
        learnedByHop.clear()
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
                hop = event.hop.toInt()
                step = event.step
                progress(event.message)
            }
            is SessionEvent.Connected -> {
                established = true
                state = SessionState.Connected
            }
            is SessionEvent.Prompt -> {
                hop = event.hop.toInt()
                question = Question.Prompt(event.kind, event.title, event.instructions, event.problem, event.fields)
            }
            is SessionEvent.Closed -> {
                core = null
                fail(event.detail.replace(osError, "").replaceFirstChar(Char::uppercase), event.reason)
            }
            is SessionEvent.LoginStepAccepted -> {
                hop = event.hop.toInt()
                learned = learned.withStepAccepted()
            }
            is SessionEvent.VerifyHostKey -> hop = event.hop.toInt()
            is SessionEvent.KeyInstalled, is SessionEvent.Reachable, is SessionEvent.Output -> {}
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

    /** Ends the connection of the latest attempt without waiting, before another. */
    fun abandon() {
        core?.disconnect()
        core = null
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
