package org.thegraveyard.shellock.session

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.thegraveyard.shellock.ActivityGateway
import org.thegraveyard.shellock.core.Credentials
import org.thegraveyard.shellock.core.LocalEcho
import org.thegraveyard.shellock.core.MoshConfig
import org.thegraveyard.shellock.core.Session
import org.thegraveyard.shellock.core.SessionEvent
import org.thegraveyard.shellock.core.SshConfig
import org.thegraveyard.shellock.core.TelnetConfig
import org.thegraveyard.shellock.data.BackgroundPolicy
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Echo
import org.thegraveyard.shellock.data.KnownHost
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.SettingsStore
import org.thegraveyard.shellock.data.ShellockDatabase
import org.thegraveyard.shellock.data.Snippet
import org.thegraveyard.shellock.data.SshKey
import org.thegraveyard.shellock.vault.Sealer
import org.thegraveyard.shellock.vault.Secret
import org.thegraveyard.shellock.vault.Vault
import org.thegraveyard.shellock.vault.VaultException

/** All open sessions. Main thread only. */
class SessionManager(
    private val context: Context,
    private val database: ShellockDatabase,
    private val vault: Vault,
    private val settings: SettingsStore,
    private val gateway: ActivityGateway,
    private val snapshots: SnapshotStore,
    private val scope: CoroutineScope,
    private val connector: Connector = Connector(),
) {
    private val _sessions = MutableStateFlow<List<TerminalSession>>(emptyList())
    val sessions: StateFlow<List<TerminalSession>> = _sessions.asStateFlow()

    /** Whether the sessions of an earlier process are in the list. */
    private val _restored = MutableStateFlow(false)
    val restored: StateFlow<Boolean> = _restored.asStateFlow()

    private val attempts = mutableMapOf<String, Job>()

    /** Pausing and resuming must not overlap: a snapshot is used once. */
    private val lifecycle = Mutex()
    private var inForeground = false

    init {
        scope.launch {
            val left = snapshots.list().mapNotNull { restored(it) }
            _sessions.update { left + it }
            _restored.value = true
        }
        watchNetwork()
    }

    /** Null if its connection is gone: that holds the mosh options. */
    private suspend fun restored(info: SnapshotInfo): TerminalSession? {
        val stored = database.connections().get(info.connectionId)
        if (stored == null) {
            // If that fails, it stays behind until the next start. Nothing can use it.
            deleteSnapshot(info.id)
            return null
        }
        // The session is still where it was, also when the connection now leads elsewhere.
        val connection = stored.copy(protocol = Protocol.MOSH, host = info.host ?: stored.host, port = info.port ?: stored.port)
        return TerminalSession(info.id, info.title, connection, scope, ::onEvent).apply {
            detached = true
            established = true
            state = SessionState.Paused
        }
    }

    /** The latest open session of a connection, unless that has been changed to lead elsewhere. */
    fun openSession(connection: Connection) = sessions.value.findLast {
        !it.isClosed && it.connection.id == connection.id && it.connection.leadsToSameAs(connection)
    }

    private fun Connection.leadsToSameAs(other: Connection) =
        protocol == other.protocol && port == other.port && hostName(this) == hostName(other)

    fun find(id: String) = sessions.value.find { it.id == id }

    fun policy(session: TerminalSession) = session.connection.backgroundPolicy ?: settings.settings.value.backgroundPolicy

    fun open(connection: Connection): TerminalSession {
        val session = TerminalSession(UUID.randomUUID().toString(), title(connection), connection, scope, ::onEvent)
        _sessions.update { it + session }
        connect(session)
        return session
    }

    private fun title(connection: Connection): String {
        val taken = sessions.value.map { it.title }.toSet()
        return generateSequence(1) { it + 1 }
            .map { if (it == 1) connection.title else "${connection.title} ($it)" }
            .first { it !in taken }
    }

    fun reconnect(session: TerminalSession) {
        if (!session.isClosed) return
        // A full reset, so that modes left by the old shell do not linger.
        session.emulator.writeInput("\u001bc".toByteArray())
        connect(session)
    }

    private fun connect(session: TerminalSession) = attempt(session) { connection, ssh, credentials ->
        val snippets = database.connections().startupSnippets(connection.id).map(Snippet::typed)
        when (connection.protocol) {
            Protocol.SSH -> connector.ssh(ssh, credentials, session.size, snippets)
            Protocol.MOSH -> connector.mosh(ssh, moshConfig(connection), credentials, session.size, snippets)
            Protocol.TELNET -> {
                val telnet = TelnetConfig(connection.host, connection.port.toUShort(), connection.telnetAutoLogin)
                connector.telnet(telnet, credentials, session.size, snippets)
            }
        }
    }

    private fun attempt(attempt: ConnectionAttempt, start: suspend (Connection, SshConfig, Credentials) -> Session) {
        attempt.begin()
        attempts[attempt.id]?.cancel()
        attempts[attempt.id] = scope.launch {
            try {
                val connection = database.connections().get(attempt.connection.id) ?: attempt.connection
                // Edited since the last attempt.
                if (connection.title != attempt.connection.title) attempt.title = title(connection)
                attempt.connection = connection
                val login = database.loginFor(connection)
                requestPermissions(attempt)
                if (attempt is TerminalSession && connection.protocol == Protocol.MOSH) awaitVaultForMosh(attempt)
                val known = database.knownHosts().forHost(hostName(connection), connection.port)
                val ssh = SshConfig(connection.host, connection.port.toUShort(), known.map(KnownHost::algorithm))
                // Last, so that secrets are in memory only briefly.
                val credentials = login.open(vault)
                val core = try {
                    start(connection, ssh, credentials)
                } finally {
                    credentials.wipe()
                }
                attempt.attach(core)
                pauseIfLate()
                SessionService.update(context, this@SessionManager)
            } catch (e: VaultException) {
                attempt.fail(e.message.orEmpty())
            }
        }
    }

    /** Before anything is sent, so that giving up here leaves no mosh-server behind. */
    private suspend fun awaitVaultForMosh(attempt: ConnectionAttempt) {
        if (vault.canSealForLater.first()) return
        // Without a screen lock there can be no vault; the session then only pauses.
        if (context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure != true) return
        val ready = CompletableDeferred<Unit>()
        attempt.vaultReady = ready
        attempt.question = Question.SetUpVault(null)
        try {
            ready.await()
        } finally {
            attempt.vaultReady = null
        }
        attempt.question = null
    }

    /** The answer to [Question.SetUpVault]: shows the system prompt. */
    fun setUpVault(attempt: ConnectionAttempt) {
        val ready = attempt.vaultReady ?: return
        scope.launch {
            try {
                vault.unlock()
                ready.complete(Unit)
            } catch (_: VaultException.NoScreenLock) {
                attempt.note("Without a screen lock this session cannot be saved")
                ready.complete(Unit)
            } catch (e: VaultException) {
                val problem = if (e is VaultException.Cancelled) "Cancelled. Mosh connections continue once the vault is set up." else e.message
                if (attempt.vaultReady === ready) attempt.question = Question.SetUpVault(problem)
            }
        }
    }

    // Installing a public key

    /** At most one at a time. It ends with the screen that shows it. */
    var installation by mutableStateOf<KeyInstallation?>(null)
        private set

    fun install(key: SshKey, connection: Connection) {
        endInstallation()
        installation = KeyInstallation(key, connection, scope, ::onEvent).also(::retryInstallation)
    }

    fun retryInstallation(installation: KeyInstallation) = attempt(installation) { _, ssh, credentials ->
        connector.installKey(ssh, credentials, installation.key.publicLine())
    }

    fun endInstallation() {
        val current = installation ?: return
        installation = null
        attempts.remove(current.id)?.cancel()
        current.dispose()
    }

    /** Lets the connection log in with the installed key from now on, as the user who now has it. */
    suspend fun useInstalledKey(installation: KeyInstallation): Connection {
        val connection = installation.connection
        database.connections().keepLogin(connection.id, installation.learned.username, null, installation.key.id)
        return database.connections().get(connection.id) ?: connection
    }

    private fun moshConfig(connection: Connection) = MoshConfig(
        connection.moshServer,
        connection.moshPorts,
        when (connection.moshEcho) {
            Echo.ADAPTIVE -> LocalEcho.ADAPTIVE
            Echo.ALWAYS -> LocalEcho.ALWAYS
            Echo.NEVER -> LocalEcho.NEVER
        },
    )

    private suspend fun requestPermissions(attempt: ConnectionAttempt) {
        val host = attempt.connection.host
        if (LocalNetwork.isRestricted && !gateway.hasPermission(LocalNetwork.PERMISSION) && LocalNetwork.contains(host)) {
            // Connects even if refused: some local-looking addresses are reached through a VPN.
            attempt.localNetworkRefused = !gateway.requestPermission(LocalNetwork.PERMISSION)
        } else {
            attempt.localNetworkRefused = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && attempt is TerminalSession && usesService(attempt)) {
            // Without it the session also stays alive, but has no notification to end it from.
            gateway.requestPermission(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun onEvent(session: ConnectionAttempt, event: SessionEvent) {
        when (event) {
            is SessionEvent.VerifyHostKey -> scope.launch {
                val core = session.core
                val known = database.knownHosts().forHost(hostName(session.connection), session.connection.port)
                if (session.core !== core) return@launch
                when (val verdict = judgeHostKey(known, event.key)) {
                    HostKeyVerdict.Trusted -> {
                        session.note("The server's key is the known one (${event.key.fingerprint})")
                        session.answerHostKey(true)
                    }
                    HostKeyVerdict.Unknown -> {
                        session.note("The server's key is new (${event.key.fingerprint})")
                        session.question = Question.NewHostKey(event.key)
                    }
                    is HostKeyVerdict.Changed -> {
                        session.note("The server's key has changed (${event.key.fingerprint})")
                        session.question = Question.ChangedHostKey(event.key, verdict.known)
                    }
                }
            }

            is SessionEvent.Connected -> {
                keepLearned(session)
                // Paused while it was still starting, when there was nothing to save yet.
                if (session is TerminalSession && session.isMosh) pauseIfLate()
            }

            is SessionEvent.Closed -> SessionService.update(context, this)

            else -> {}
        }
    }

    fun trustHostKey(session: ConnectionAttempt, question: Question.NewHostKey) {
        session.question = null
        val core = session.core
        scope.launch {
            val key = question.key
            val host = KnownHost(hostName(session.connection), session.connection.port, key.algorithm, key.publicKey, key.fingerprint)
            // Another session may have asked the same question and been answered first.
            val known = database.knownHosts().insertFirst(host)
            if (session.core !== core) return@launch
            when (val verdict = judgeHostKey(known, key)) {
                HostKeyVerdict.Unknown, HostKeyVerdict.Trusted -> session.answerHostKey(true)
                is HostKeyVerdict.Changed -> session.question = Question.ChangedHostKey(key, verdict.known)
            }
        }
    }

    private fun keepLearned(session: ConnectionAttempt) {
        val learned = session.learned
        session.learned = Learned()
        if (learned.isEmpty) return
        // Only these fields: the connection may have been edited in the meantime.
        scope.launch {
            database.connections().keepLogin(session.connection.id, learned.username, learned.password, learned.keyId)
        }
    }

    /** The answer to a question for a username. */
    fun answerUsername(session: ConnectionAttempt, username: String, save: Boolean) {
        session.learned = Learned(username.takeIf { save })
        session.answerPrompt(listOf(username))
    }

    /**
     * Logs in with a password. It is saved only once the server has accepted it.
     *
     * @throws VaultException if it cannot be saved; the question then remains.
     */
    suspend fun answerPassword(session: ConnectionAttempt, question: Question, password: String, save: Boolean) {
        val sealed = if (save) vault.access { it.seal(Secret.PASSWORD, password.toByteArray()) } else null
        if (session.question !== question) return // The server gave up waiting.
        session.learned = session.learned.withLogin(sealed, null)
        session.answerPrompt(listOf(password))
    }

    /** Logs in with a key. @throws VaultException if it cannot be read; the question then remains. */
    suspend fun answerKey(session: ConnectionAttempt, question: Question, key: SshKey, save: Boolean) {
        val open = { sealer: Sealer -> sealer.open(Secret.PRIVATE_KEY, key.privateKey) }
        val privateKey = if (key.alwaysAsk) vault.accessAskingAlways(open) else vault.access(open)
        try {
            if (session.question !== question) return
            session.learned = session.learned.withLogin(null, key.id.takeIf { save })
            session.answerKey(privateKey)
        } finally {
            privateKey.fill(0)
        }
    }

    private fun hostName(connection: Connection) = connection.host.trim().lowercase()

    /** Ends a session and removes it. */
    fun close(session: TerminalSession) {
        attempts.remove(session.id)?.cancel()
        _sessions.update { it - session }
        scope.launch {
            lifecycle.withLock { deleteSnapshot(session.id) }
            session.dispose()
            SessionService.update(context, this@SessionManager)
        }
    }

    // Background and foreground

    fun usesService(session: TerminalSession) =
        !session.isMosh && !session.isClosed && policy(session) != BackgroundPolicy.DISCONNECT

    fun onBackground() {
        inForeground = false
        scope.launch {
            lifecycle.withLock {
                if (inForeground) return@withLock
                for (session in sessions.value) {
                    if (session.isMosh) {
                        pause(session)
                    } else if (policy(session) == BackgroundPolicy.DISCONNECT) {
                        session.disconnect()
                    }
                }
            }
        }
    }

    /** For a session that came to life after the app went to the background. */
    private fun pauseIfLate() {
        if (!inForeground) onBackground()
    }

    fun onForeground() {
        inForeground = true
        scope.launch {
            lifecycle.withLock {
                if (inForeground) sessions.value.filter { it.isMosh && !it.detached }.forEach { resume(it) }
            }
        }
    }

    private suspend fun pause(session: TerminalSession) {
        val core = session.core ?: return
        val snapshot = withContext(Dispatchers.IO) {
            try {
                core.suspend()
            } catch (_: IllegalStateException) {
                null // Ended in the meantime.
            }
        }
        // Not if it ended in the meantime: then nothing would ever remove the snapshot.
        if (session.core === core) {
            if (session.state == SessionState.Connected) session.state = SessionState.Paused
            if (snapshot != null) {
                val connection = session.connection
                val info = SnapshotInfo(session.id, connection.id, session.title, connection.host, connection.port)
                snapshots.write(info, snapshot)
            }
        }
        snapshot?.fill(0)
    }

    private suspend fun resume(session: TerminalSession) {
        val core = session.core ?: return
        // First delete, then send: see SnapshotStore.
        val deleted = deleteSnapshot(session.id)
        if (session.core !== core) return
        if (!deleted) {
            session.disconnect()
            return
        }
        core.resume()
        if (session.state == SessionState.Paused) session.state = SessionState.Connected
    }

    private suspend fun deleteSnapshot(id: String) = try {
        snapshots.delete(id)
        true
    } catch (_: IOException) {
        false
    }

    /** Continues a mosh session that outlived the app's process. */
    fun reattach(session: TerminalSession) {
        if (!session.detached) return
        scope.launch {
            try {
                // Before taking the lock, because pausing other sessions must not wait for the user.
                vault.unlock()
            } catch (_: VaultException.Cancelled) {
                return@launch // Stays paused; the user can try again.
            } catch (_: VaultException) {
                // Reported below.
            }
            lifecycle.withLock {
                if (!session.detached) return@withLock
                try {
                    val snapshot = snapshots.take(session.id)
                    if (snapshot == null) {
                        session.detached = false
                        session.state = SessionState.Closed(null, "The saved session is gone")
                        return@withLock
                    }
                    session.state = SessionState.Connecting("Resuming…")
                    session.attach(connector.restoreMosh(snapshot, moshConfig(session.connection), session.size))
                    snapshot.fill(0)
                    pauseIfLate()
                } catch (_: VaultException.Cancelled) {
                    // Stays paused; the user can try again.
                } catch (e: VaultException) {
                    session.detached = false
                    session.state = SessionState.Closed(null, e.message.orEmpty())
                } catch (e: IOException) {
                    session.detached = false
                    session.state = SessionState.Closed(null, e.message.orEmpty())
                }
            }
        }
    }

    private fun watchNetwork() {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null

            override fun onAvailable(network: Network) {
                val changed = current != null && current != network
                current = network
                if (!changed) return
                scope.launch {
                    sessions.value.filter { it.isMosh && it.state == SessionState.Connected }.forEach { it.core?.networkChanged() }
                }
            }
        })
    }
}
