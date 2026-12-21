package org.thegraveyard.shellock.session

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.thegraveyard.shellock.ActivityGateway
import org.thegraveyard.shellock.core.CloseReason
import org.thegraveyard.shellock.core.Credentials
import org.thegraveyard.shellock.core.Hop
import org.thegraveyard.shellock.core.LocalEcho
import org.thegraveyard.shellock.core.MoshConfig
import org.thegraveyard.shellock.core.Session
import org.thegraveyard.shellock.core.SessionEvent
import org.thegraveyard.shellock.core.SshConfig
import org.thegraveyard.shellock.core.TelnetConfig
import org.thegraveyard.shellock.data.BackgroundPolicy
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Echo
import org.thegraveyard.shellock.data.HopKind
import org.thegraveyard.shellock.data.KnownHost
import org.thegraveyard.shellock.data.MoshListen
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.RouteHop
import org.thegraveyard.shellock.data.Routing
import org.thegraveyard.shellock.data.SettingsStore
import org.thegraveyard.shellock.data.ShellockDatabase
import org.thegraveyard.shellock.data.Snippet
import org.thegraveyard.shellock.data.SshKey
import org.thegraveyard.shellock.vault.Sealer
import org.thegraveyard.shellock.vault.Secret
import org.thegraveyard.shellock.vault.Vault
import org.thegraveyard.shellock.vault.VaultException

/** In milliseconds. */
private const val NETWORK_SETTLES = 500L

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

    /** Removed mosh sessions whose server has yet to confirm the end. */
    private val ending = mutableMapOf<String, CompletableDeferred<CloseReason>>()

    /** Saved sessions that are being opened only to end them. */
    private val opening = mutableSetOf<String>()

    private val _messages = Channel<String>(Channel.BUFFERED)

    /** What to tell the user about sessions that are no longer in the list. */
    val messages: Flow<String> = _messages.receiveAsFlow()

    /** Pausing and resuming must not overlap: a snapshot is used once. */
    private val lifecycle = Mutex()
    private var inForeground = false

    init {
        scope.launch {
            val left = snapshots.list().mapNotNull { restored(it) }
            _sessions.update { left + it }
            _restored.value = true
        }
    }

    /** The network the device is on, which decides the route of a connection. */
    val network = NetworkMonitor(context) {
        scope.launch {
            sessions.value.filter { it.isMosh && it.state == SessionState.Connected }.forEach { it.core?.networkChanged() }
        }
    }

    init {
        scope.launch {
            network.state.collectLatest {
                delay(NETWORK_SETTLES) // The name of a Wi-Fi network comes a little later than the network.
                sessions.value.filter { it.isMosh && it.state == SessionState.Connected }.forEach { follow(it) }
            }
        }
    }

    /** Continues a mosh session at the host that its connection has on the current network. */
    private suspend fun follow(session: TerminalSession) {
        if (session.network == network.state.value) return
        val core = session.core ?: return
        val host = hostNow(session) ?: return
        if (session.core === core) core.follow(host)
    }

    /**
     * The host of the route for the current network. Null if the connection has no other routes, or
     * was changed and no longer leads to where the session is.
     */
    private suspend fun hostNow(session: TerminalSession): String? {
        val state = network.state.value
        session.network = state
        val connection = database.connections().get(session.connection.id) ?: return null
        val routing = database.connections().routing(connection.id)
        if (routing.routes.isEmpty()) return null
        val hosts = routing.routes.map { it.route.host } + connection.host
        val current = hostName(session.plan?.host ?: session.connection.host)
        if (hosts.none { hostName(it) == current }) return null
        return (routing.choose(state)?.route?.host ?: connection.host).trim()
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

    private fun connect(session: TerminalSession) = attempt(session) { connection, ssh, credentials, hops ->
        val snippets = database.connections().startupSnippets(connection.id).map(Snippet::typed)
        when (connection.protocol) {
            Protocol.SSH -> connector.ssh(ssh, credentials, hops, session.size, snippets)
            Protocol.MOSH -> connector.mosh(ssh, moshConfig(connection), credentials, hops, session.size, snippets)
            Protocol.TELNET -> {
                val telnet = TelnetConfig(ssh.host, ssh.port, connection.telnetAutoLogin)
                connector.telnet(telnet, credentials, hops, session.size, snippets)
            }
        }
    }

    /** Connects again, through another route. */
    fun changeRoute(attempt: ConnectionAttempt, choice: RouteChoice) {
        attempt.routeChoice = choice
        attempt.abandon()
        when (attempt) {
            is TerminalSession -> connect(attempt)
            is KeyInstallation -> retryInstallation(attempt)
            is RouteTest -> retryRouteTest(attempt)
        }
    }

    private val routeSource = object : RouteSource {
        override suspend fun connection(id: Long) = database.connections().get(id)

        override suspend fun routing(connectionId: Long) = database.connections().routing(connectionId)
    }

    /**
     * Starts an attempt on the route for the current network. [start] gets the server's address
     * and login, and the jump hosts and proxies on the way.
     */
    private fun attempt(attempt: ConnectionAttempt, start: suspend (Connection, SshConfig, Credentials, List<Hop>) -> Session) {
        attempt.begin()
        attempts[attempt.id]?.cancel()
        attempts[attempt.id] = scope.launch {
            val opened = mutableListOf<Credentials>()
            try {
                // A test tries what is being edited, rather than what is saved.
                val test = attempt as? RouteTest
                val connection = if (test != null) attempt.connection else database.connections().get(attempt.connection.id) ?: attempt.connection
                // Edited since the last attempt.
                if (connection.title != attempt.connection.title) attempt.title = title(connection)
                attempt.connection = connection
                val state = network.state.value
                attempt.network = state
                val source = if (test == null) routeSource else editedRouteSource(connection.id, test.routing)
                attempt.routes = source.routing(connection.id).routes.map { it.route }
                val plan = plan(connection, state, source, if (test == null) attempt.routeChoice else RouteChoice.Default)
                attempt.plan = plan
                plan.route?.let { attempt.note("Using the route ${it.name.ifBlank { it.host }}") }
                val login = database.loginFor(connection)
                val hopLogins = plan.steps.map { loginFor(it) }
                requestPermissions(attempt, plan)
                if (attempt is TerminalSession && connection.protocol == Protocol.MOSH) awaitVaultForMosh(attempt)
                val ssh = SshConfig(plan.host, plan.port.toUShort(), knownAlgorithms(plan.host, plan.port))
                val hopConfigs = plan.steps.map { SshConfig(it.host, it.port.toUShort(), knownAlgorithms(it.host, it.port)) }
                // Last, so that secrets are in memory only briefly.
                val hops = plan.steps.mapIndexed { index, step ->
                    val credentials = hopLogins[index].open(vault).also(opened::add)
                    when (step) {
                        is Step.Jump -> Hop.Ssh(hopConfigs[index], credentials)
                        is Step.Proxy -> {
                            val (host, port) = step.host to step.port.toUShort()
                            val (username, password) = credentials.username to credentials.password
                            if (step.hop.kind == HopKind.HTTP) Hop.Http(host, port, username, password) else Hop.Socks5(host, port, username, password)
                        }
                    }
                }
                val credentials = login.open(vault).also(opened::add)
                val core = start(connection, ssh, credentials, hops)
                attempt.attach(core)
                pauseIfLate()
                SessionService.update(context, this@SessionManager)
            } catch (e: RouteProblem) {
                attempt.fail(e.message.orEmpty())
            } catch (e: VaultException) {
                attempt.fail(e.message.orEmpty())
            } finally {
                opened.forEach { it.wipe() }
            }
        }
    }

    /** Why [routing], being edited for [connection], could not be used; null if it could. */
    suspend fun routeProblem(connection: Connection, routing: Routing): String? = try {
        plan(connection, network.state.value, editedRouteSource(connection.id, routing), RouteChoice.Default)
        null
    } catch (e: RouteProblem) {
        e.message
    }

    /** The saved routes, except those of [edited], which are [routing]. */
    private fun editedRouteSource(edited: Long, routing: Routing) = object : RouteSource {
        override suspend fun connection(id: Long) = routeSource.connection(id)

        override suspend fun routing(connectionId: Long) = if (connectionId == edited) routing else routeSource.routing(connectionId)
    }

    private suspend fun knownAlgorithms(host: String, port: Int) =
        database.knownHosts().forHost(hostName(host), port).map(KnownHost::algorithm)

    /** The login of a jump host or proxy: that of its saved connection, or its own. */
    private suspend fun loginFor(step: Step): Login = when (step) {
        is Step.Jump -> database.loginFor(step.saved ?: step.hop!!.asConnection())
        is Step.Proxy -> Login.of(step.hop.asConnection(), null, null)
    }

    private fun RouteHop.asConnection() =
        Connection(protocol = Protocol.SSH, host = host, port = port, identityId = identityId, username = username, password = password, keyId = keyId)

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

    fun retryInstallation(installation: KeyInstallation) = attempt(installation) { _, ssh, credentials, hops ->
        connector.installKey(ssh, credentials, hops, installation.key.publicLine())
    }

    // Trying a route

    /** At most one at a time. It ends with the screen that shows it. */
    var routeTest by mutableStateOf<RouteTest?>(null)
        private set

    /** Tries [connection] with only [routing], which may not be saved yet. */
    fun testRoute(connection: Connection, routing: Routing) {
        endRouteTest()
        routeTest = RouteTest(connection, routing, scope, ::onEvent).also(::retryRouteTest)
    }

    fun retryRouteTest(test: RouteTest) = attempt(test) { connection, ssh, credentials, hops ->
        connector.testRoute(ssh, credentials, hops, logIn = connection.protocol != Protocol.TELNET)
    }

    fun endRouteTest() {
        val current = routeTest ?: return
        routeTest = null
        attempts.remove(current.id)?.cancel()
        current.dispose()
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

    private suspend fun moshConfig(connection: Connection) = MoshConfig(
        connection.moshServer,
        connection.moshPorts,
        when (connection.moshListen) {
            MoshListen.AUTOMATIC -> database.connections().routing(connection.id).routes.isNotEmpty()
            MoshListen.SSH_ADDRESS -> false
            MoshListen.ALL_ADDRESSES -> true
        },
        connection.moshTimeout?.toUInt(),
        connection.moshCommand,
        when (connection.moshEcho) {
            Echo.ADAPTIVE -> LocalEcho.ADAPTIVE
            Echo.ALWAYS -> LocalEcho.ALWAYS
            Echo.NEVER -> LocalEcho.NEVER
        },
    )

    private suspend fun requestPermissions(attempt: ConnectionAttempt, plan: Plan) {
        // Where this device connects to itself: the first hop, and the server too for mosh.
        val first = plan.steps.firstOrNull()?.host ?: plan.host
        val hosts = listOfNotNull(first, plan.host.takeIf { attempt.connection.protocol == Protocol.MOSH })
        if (LocalNetwork.isRestricted && !gateway.hasPermission(LocalNetwork.PERMISSION) && hosts.any { LocalNetwork.contains(it) }) {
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
                val known = database.knownHosts().forHost(hostName(event.key.host), event.key.port.toInt())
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
                if (session !is RouteTest) keepLearned(session)
                // Paused while it was still starting, when there was nothing to save yet.
                if (session is TerminalSession && session.isMosh) pauseIfLate()
            }

            is SessionEvent.Closed -> {
                ending.remove(session.id)?.complete(event.reason)
                SessionService.update(context, this)
            }

            else -> {}
        }
    }

    fun trustHostKey(session: ConnectionAttempt, question: Question.NewHostKey) {
        session.question = null
        val core = session.core
        scope.launch {
            val key = question.key
            val host = KnownHost(hostName(key.host), key.port.toInt(), key.algorithm, key.publicKey, key.fingerprint)
            // Another session may have asked the same question and been answered first.
            val known = database.knownHosts().insertFirst(host)
            if (session.core !== core) return@launch
            when (val verdict = judgeHostKey(known, key)) {
                HostKeyVerdict.Unknown, HostKeyVerdict.Trusted -> session.answerHostKey(true)
                is HostKeyVerdict.Changed -> session.question = Question.ChangedHostKey(key, verdict.known)
            }
        }
    }

    /** Saves what was entered for each hop where its login lives. */
    private fun keepLearned(session: ConnectionAttempt) {
        val learned = session.takeLearned().filterValues { !it.isEmpty }
        if (learned.isEmpty()) return
        val steps = session.plan?.steps.orEmpty()
        val connectionId = session.connection.id
        // Only these fields: the connection may have been edited in the meantime.
        scope.launch {
            val connections = database.connections()
            for ((hop, entered) in learned) {
                val (username, password, keyId) = Triple(entered.username, entered.password, entered.keyId)
                when (val step = steps.getOrNull(hop)) {
                    null -> connections.keepLogin(connectionId, username, password, keyId)
                    is Step.Jump -> when {
                        step.saved != null -> connections.keepLogin(step.saved.id, username, password, keyId)
                        step.hop != null -> connections.keepHopLogin(step.hop.id, username, password, keyId)
                    }
                    is Step.Proxy -> {}
                }
            }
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

    private fun hostName(connection: Connection) = hostName(connection.host)

    private fun hostName(host: String) = host.trim().lowercase()

    /** Ends a session and removes it. A saved one stays if the user does not unlock the vault. */
    fun close(session: TerminalSession) {
        if (session.detached) {
            closeSaved(session)
            return
        }
        attempts.remove(session.id)?.cancel()
        _sessions.update { it - session }
        // Before it is established, mosh-server ends by itself when nobody connects.
        val ended = if (session.isMosh && session.established && session.core != null) CompletableDeferred<CloseReason>() else null
        // At once, because the session can also end by itself before it is told to.
        if (ended != null) ending[session.id] = ended
        scope.launch {
            lifecycle.withLock { deleteSnapshot(session.id) }
            if (ended != null) endMosh(session, ended)
            session.dispose()
            SessionService.update(context, this@SessionManager)
        }
    }

    /** Waits until the server has confirmed the end, or for a few seconds. */
    private suspend fun endMosh(session: TerminalSession, ended: CompletableDeferred<CloseReason>) {
        session.disconnect()
        val reason = ended.await()
        if (reason != CloseReason.LOCAL_CLOSE && reason != CloseReason.REMOTE_EXIT) mayStillRun(session)
    }

    private fun mayStillRun(session: TerminalSession) {
        _messages.trySend("${session.title} was closed, but mosh-server may still be running on ${session.connection.host}")
    }

    /** Only the snapshot can tell the server to end, so the session is continued for that. */
    private fun closeSaved(session: TerminalSession) {
        if (!opening.add(session.id)) return
        scope.launch {
            try {
                if (!openSaved(session)) return@launch
            } finally {
                opening -= session.id
            }
            close(session)
        }
    }

    /** Returns false if the session must stay, because the vault is still locked. */
    private suspend fun openSaved(session: TerminalSession): Boolean {
        try {
            // Before taking the lock, because pausing other sessions must not wait for the user.
            vault.unlock()
        } catch (_: VaultException.Cancelled) {
            return false
        } catch (e: VaultException.Failed) {
            // Such as too many attempts, so it may work later.
            _messages.trySend(e.message.orEmpty())
            return false
        } catch (_: VaultException) {
            // The snapshot can never be read again, which shows below.
        }
        return lifecycle.withLock {
            if (!session.detached) return@withLock true
            val snapshot = try {
                snapshots.take(session.id)
            } catch (_: VaultException.Cancelled) {
                return@withLock false
            } catch (_: VaultException) {
                null
            } catch (_: IOException) {
                null // It may still be on the disk, and must not be used twice.
            }
            session.detached = false
            if (snapshot == null) {
                mayStillRun(session)
            } else {
                session.attach(connector.restoreMosh(snapshot, moshConfig(session.connection), hostNow(session), session.size))
                snapshot.fill(0)
            }
            true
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
                // Where the session is, which a route may have chosen.
                val connection = session.connection
                val plan = session.plan
                val info = SnapshotInfo(session.id, connection.id, session.title, plan?.host ?: connection.host, plan?.port ?: connection.port)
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
        follow(session)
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
                    session.attach(connector.restoreMosh(snapshot, moshConfig(session.connection), hostNow(session), session.size))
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
}
