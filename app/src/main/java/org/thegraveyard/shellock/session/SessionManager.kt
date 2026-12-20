package org.thegraveyard.shellock.session

import android.Manifest
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.thegraveyard.shellock.ActivityGateway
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
            val left = snapshots.list().mapNotNull { info ->
                // Not without its connection: that holds the mosh options.
                val connection = database.connections().get(info.connectionId)
                if (connection == null) {
                    snapshots.delete(info.id)
                    return@mapNotNull null
                }
                TerminalSession(info.id, info.title, connection, scope, ::onEvent).apply {
                    detached = true
                    state = SessionState.Paused
                }
            }
            _sessions.update { left + it }
            _restored.value = true
        }
        watchNetwork()
    }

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

    private fun connect(session: TerminalSession) {
        session.state = SessionState.Connecting("Connecting…")
        attempts[session.id]?.cancel()
        attempts[session.id] = scope.launch {
            try {
                val connection = database.connections().get(session.connection.id) ?: session.connection
                session.connection = connection
                val login = database.loginFor(connection)
                requestPermissions(session)
                val known = database.knownHosts().forHost(hostName(connection), connection.port)
                val snippets = database.connections().startupSnippets(connection.id).map(Snippet::typed)
                // Last, so that secrets are in memory only briefly.
                val credentials = login.open(vault)
                val ssh = SshConfig(connection.host, connection.port.toUShort(), known.map(KnownHost::algorithm))
                val core = try {
                    when (connection.protocol) {
                        Protocol.SSH -> Session.connectSsh(ssh, credentials, session.size, snippets)
                        Protocol.MOSH ->
                            Session.connectMosh(ssh, moshConfig(connection), credentials, session.size, snippets)
                        Protocol.TELNET -> {
                            val telnet = TelnetConfig(connection.host, connection.port.toUShort(), connection.telnetAutoLogin)
                            Session.connectTelnet(telnet, credentials, session.size, snippets)
                        }
                    }
                } finally {
                    credentials.wipe()
                }
                session.attach(core)
                pauseIfLate()
                SessionService.update(context, this@SessionManager)
            } catch (e: VaultException) {
                session.state = SessionState.Closed(null, e.message.orEmpty())
            }
        }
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

    private suspend fun requestPermissions(session: TerminalSession) {
        val host = session.connection.host
        if (LocalNetwork.isRestricted && !gateway.hasPermission(LocalNetwork.PERMISSION) && LocalNetwork.contains(host)) {
            // Connects even if refused: some local-looking addresses are reached through a VPN.
            session.localNetworkRefused = !gateway.requestPermission(LocalNetwork.PERMISSION)
        } else {
            session.localNetworkRefused = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && usesService(session)) {
            // Without it the session also stays alive, but has no notification to end it from.
            gateway.requestPermission(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun onEvent(session: TerminalSession, event: SessionEvent) {
        when (event) {
            is SessionEvent.VerifyHostKey -> scope.launch {
                val known = database.knownHosts().forHost(hostName(session.connection), session.connection.port)
                when (val verdict = judgeHostKey(known, event.key)) {
                    HostKeyVerdict.Trusted -> session.answerHostKey(true)
                    HostKeyVerdict.Unknown -> session.question = Question.NewHostKey(event.key)
                    is HostKeyVerdict.Changed -> session.question = Question.ChangedHostKey(event.key, verdict.known)
                }
            }

            is SessionEvent.Closed -> SessionService.update(context, this)

            else -> {}
        }
    }

    fun trustHostKey(session: TerminalSession, question: Question.NewHostKey) {
        session.question = null
        scope.launch {
            val key = question.key
            val host = KnownHost(hostName(session.connection), session.connection.port, key.algorithm, key.publicKey, key.fingerprint)
            // Another session may have asked the same question and been answered first.
            when (val verdict = judgeHostKey(database.knownHosts().forHost(host.host, host.port), key)) {
                HostKeyVerdict.Unknown -> {
                    database.knownHosts().insert(host)
                    session.answerHostKey(true)
                }
                HostKeyVerdict.Trusted -> session.answerHostKey(true)
                is HostKeyVerdict.Changed -> session.question = Question.ChangedHostKey(key, verdict.known)
            }
        }
    }

    private fun hostName(connection: Connection) = connection.host.trim().lowercase()

    /** Ends a session and removes it. */
    fun close(session: TerminalSession) {
        attempts.remove(session.id)?.cancel()
        _sessions.update { it - session }
        scope.launch {
            lifecycle.withLock { deleteSnapshot(session) }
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
        if (session.state == SessionState.Connected) session.state = SessionState.Paused
        if (snapshot != null) {
            snapshots.write(SnapshotInfo(session.id, session.connection.id, session.title), snapshot)
            snapshot.fill(0)
        }
    }

    private suspend fun resume(session: TerminalSession) {
        val core = session.core ?: return
        // First delete, then send: see SnapshotStore.
        if (!deleteSnapshot(session)) {
            session.disconnect()
            return
        }
        core.resume()
        if (session.state == SessionState.Paused) session.state = SessionState.Connected
    }

    private suspend fun deleteSnapshot(session: TerminalSession) = try {
        snapshots.delete(session.id)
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
                    session.attach(Session.restoreMosh(snapshot, moshConfig(session.connection), session.size))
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
