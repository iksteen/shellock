package org.thegraveyard.shellock.session

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.thegraveyard.shellock.ActivityGateway
import org.thegraveyard.shellock.core.CloseReason
import org.thegraveyard.shellock.core.Credentials
import org.thegraveyard.shellock.core.Hop
import org.thegraveyard.shellock.core.HostKey
import org.thegraveyard.shellock.core.MoshConfig
import org.thegraveyard.shellock.core.NoHandle
import org.thegraveyard.shellock.core.PromptField
import org.thegraveyard.shellock.core.PromptKind
import org.thegraveyard.shellock.core.RemoteFiles
import org.thegraveyard.shellock.core.Session
import org.thegraveyard.shellock.core.SessionEvent
import org.thegraveyard.shellock.core.SshConfig
import org.thegraveyard.shellock.core.TerminalSize
import org.thegraveyard.shellock.data.BackgroundPolicy
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.MoshListen
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.Route
import org.thegraveyard.shellock.data.RouteHop
import org.thegraveyard.shellock.data.RouteWithHops
import org.thegraveyard.shellock.data.Routing
import org.thegraveyard.shellock.data.SettingsStore
import org.thegraveyard.shellock.data.ShellockDatabase
import org.thegraveyard.shellock.data.SshKey
import org.thegraveyard.shellock.vault.FakeDeviceKeys
import org.thegraveyard.shellock.vault.Secret
import org.thegraveyard.shellock.vault.Vault
import org.thegraveyard.shellock.vault.VaultException

/** Like the real one it may not be used after it was closed. */
private class FakeSession(private val directory: File) : Session(NoHandle) {
    private val events = LinkedBlockingQueue<SessionEvent>()
    val finished = CountDownLatch(1)
    val closes = AtomicInteger()
    val disconnects = AtomicInteger()
    val hostKeyAnswers = mutableListOf<Boolean>()
    val typed = mutableListOf<String>()
    val followed = mutableListOf<String>()
    var active = false
    var suspended = false
    var config: SshConfig? = null
    var mosh: MoshConfig? = null
    var hops: List<Hop> = emptyList()

    fun emit(event: SessionEvent) {
        if (event is SessionEvent.Connected) active = true
        events.put(event)
    }

    fun end() = emit(SessionEvent.Closed(CloseReason.REMOTE_EXIT, ""))

    /** What SFTP on this session finds. */
    val remote = FakeFiles(
        mapOf(
            "/home/me" to listOf(file("/home/me/notes.txt"), folder("/home/me/photos")),
            "/home/me/photos" to listOf(file("/home/me/photos/a.jpg"), folder("/home/me/photos/2024"), folder("/home/me/photos/loop", link = true)),
            "/home/me/photos/2024" to listOf(file("/home/me/photos/2024/b.jpg")),
            "/home/me/old" to listOf(file("/home/me/old/caf\uFFFD.txt").copy(exactName = false), file("/home/me/old/plain.txt")),
        ),
    )

    override fun files(): RemoteFiles {
        use()
        return remote
    }

    private fun use() = check(closes.get() == 0) { "Session object has already been destroyed" }

    override fun nextEvent(): SessionEvent? {
        use()
        if (finished.count == 0L) return null
        return events.take().also { if (it is SessionEvent.Closed) finished.countDown() }
    }

    override fun suspend(): ByteArray? {
        use()
        suspended = true
        return "snapshot".toByteArray().takeIf { active }
    }

    override fun resume() {
        use()
        assertTrue("resumed before the snapshot was gone", directory.listFiles().orEmpty().isEmpty())
        suspended = false
    }

    override fun follow(host: String) {
        use()
        followed += host
    }

    override fun networkChanged() = use()

    override fun write(data: ByteArray) {
        use()
        typed += data.decodeToString()
    }

    override fun resize(size: TerminalSize) = use()

    override fun disconnect() {
        use()
        disconnects.incrementAndGet()
    }

    override fun answerHostKey(accept: Boolean) {
        use()
        hostKeyAnswers += accept
    }

    override fun answerPrompt(answers: List<String>?) = use()

    override fun answerKey(privateKey: ByteArray) = use()

    override fun close() {
        assertSame("closed on another thread", Looper.getMainLooper(), Looper.myLooper())
        closes.incrementAndGet()
    }
}

/** The test is the main thread: what is posted to it runs only inside [settle]. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SessionManagerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val database = Room.inMemoryDatabaseBuilder(context, ShellockDatabase::class.java).build()
    /** Whether the user cancels the system prompt. */
    private var refuse = false

    /** Whether saved sessions turn out to be unusable. */
    private var invalid = false
    private val vault = Vault(database.vault(), FakeDeviceKeys(), { _, cipher -> if (refuse) throw VaultException.Cancelled() else cipher })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val directory by lazy { folder.root.resolve("mosh").apply { mkdirs() } }
    private val cores = mutableListOf<FakeSession>()
    private val latest get() = cores.last()

    private val connector = object : Connector() {
        private fun start() = FakeSession(directory).also { cores += it }

        override fun ssh(config: SshConfig, credentials: Credentials, hops: List<Hop>, size: TerminalSize, snippets: List<String>): Session =
            start().also { it.config = config; it.hops = hops }

        override fun mosh(
            ssh: SshConfig,
            config: MoshConfig,
            credentials: Credentials,
            hops: List<Hop>,
            size: TerminalSize,
            snippets: List<String>,
        ): Session = start().also { it.config = ssh; it.mosh = config; it.hops = hops }

        override fun restoreMosh(snapshot: ByteArray, config: MoshConfig, host: String?, size: TerminalSize): Session =
            start().also { if (host != null) it.followed += host; if (invalid) it.emit(SessionEvent.Closed(CloseReason.PROTOCOL, "invalid snapshot")) }

        override fun testRoute(config: SshConfig, credentials: Credentials, hops: List<Hop>, logIn: Boolean): Session =
            start().also { it.config = config; it.hops = hops }

        override fun files(config: SshConfig, credentials: Credentials, hops: List<Hop>): Session =
            start().also { it.config = config; it.hops = hops }
    }

    private fun manager() = SessionManager(
        context, database, vault, SettingsStore(context, scope), ActivityGateway(),
        SnapshotStore(directory, vault), scope, connector, ::FakeTransfer,
        // Robolectric cannot hand over file descriptors.
        object : LocalFiles(context) {
            override fun forOpening(id: Long, name: String): LocalFile = FakeLocalFile()
        },
    ).also { manager -> settle { manager.restored.value } }

    private fun settle(what: String = "", condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            check(System.nanoTime() < deadline) { "timed out $what" }
            Thread.sleep(2)
        }
    }

    /** For what should not happen. */
    private fun settleFully() {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)
        settle { System.nanoTime() > end }
    }

    private fun <T> run(block: suspend () -> T): T {
        val result: Deferred<T> = scope.async { block() }
        settle { result.isCompleted }
        return result.getCompleted()
    }

    private fun connection(protocol: Protocol, host: String = "example.org"): Connection {
        val connection = Connection(protocol = protocol, host = host, port = 22)
        return connection.copy(id = run { database.connections().save(connection, emptyList()) })
    }

    private fun SessionManager.start(connection: Connection): TerminalSession {
        val session = open(connection)
        settle("connecting") { session.core != null }
        return session
    }

    private fun TerminalSession.connected(): TerminalSession {
        latest.emit(SessionEvent.Connected)
        settle("connected") { established }
        return this
    }

    private fun files() = directory.listFiles().orEmpty().filter { it.name.endsWith(".mosh") }

    @After
    fun close() {
        directory.setWritable(true)
        cores.filter { it.finished.count > 0 }.forEach(FakeSession::end)
        settleFully()
        scope.cancel()
        database.close()
    }

    @Test
    fun aSessionThatHasEndedCanStillBeUsedUntilThatIsKnown() {
        val manager = manager()
        manager.onForeground()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val first = latest
        first.end()
        assertTrue(first.finished.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)
        // The main thread has not heard about it yet.
        session.write("x")
        session.disconnect()
        settle { session.isClosed && first.closes.get() == 1 }
        assertNull(session.core)
        session.write("y")
        session.disconnect()
    }

    @Test
    fun theEndOfAnOldAttemptDoesNotAffectTheNext() {
        val manager = manager()
        manager.onForeground()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val first = latest
        // As after closing the terminal: nobody waits for the old one.
        session.dispose()
        session.attach(FakeSession(directory).also { cores += it })
        val second = latest
        first.end()
        settle { first.closes.get() == 1 }
        assertSame(second, session.core)
        assertFalse(session.isClosed)
        assertEquals(0, second.closes.get())
    }

    private fun secureDevice() = shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)

    @Test
    fun aMoshConnectionSetsUpTheVaultBeforeItSendsAnything() {
        secureDevice()
        val manager = manager()
        manager.onForeground()
        val session = manager.open(connection(Protocol.MOSH))
        settle("asking") { session.question is Question.SetUpVault }
        settleFully()
        assertTrue(cores.isEmpty())

        refuse = true
        manager.setUpVault(session)
        settle("asking again") { (session.question as? Question.SetUpVault)?.problem != null }
        assertTrue(cores.isEmpty())

        refuse = false
        manager.setUpVault(session)
        settle("connecting") { session.core != null }
        assertNull(session.question)
        assertTrue(run { vault.canSealForLater.first() })

        // Once is enough, for every mosh connection.
        val other = manager.start(connection(Protocol.MOSH, "example.net"))
        assertNull(other.question)
    }

    @Test
    fun withoutAScreenLockMoshConnectsWithoutTheVault() {
        val manager = manager()
        manager.onForeground()
        val session = manager.start(connection(Protocol.MOSH))
        assertNull(session.question)
        assertFalse(run { vault.canSealForLater.first() })
    }

    @Test
    fun otherProtocolsDoNotAskForTheVault() {
        secureDevice()
        val manager = manager()
        manager.onForeground()
        val session = manager.start(connection(Protocol.SSH))
        assertNull(session.question)
    }

    @Test
    fun aPauseWhileMoshStartsIsMadeUpForOnceItIsConnected() {
        run { vault.unlock() }
        val manager = manager()
        manager.onForeground()
        val session = manager.start(connection(Protocol.MOSH))
        manager.onBackground()
        settle { latest.suspended }
        assertTrue(files().isEmpty())

        latest.emit(SessionEvent.Connected)
        settle("saving") { files().size == 1 && session.state == SessionState.Paused }

        manager.onForeground()
        settle("resuming") { !latest.suspended && session.state == SessionState.Connected }
        assertTrue(files().isEmpty())
    }

    @Test
    fun comingBackBeforeMoshIsConnectedLeavesNothingBehind() {
        run { vault.unlock() }
        val manager = manager()
        manager.onForeground()
        val session = manager.start(connection(Protocol.MOSH))
        manager.onBackground()
        manager.onForeground()
        session.connected()
        settleFully()
        assertEquals(SessionState.Connected, session.state)
        assertFalse(latest.suspended)
        assertTrue(files().isEmpty())
    }

    /** The ID of a session that was paused and saved. */
    private fun saved(connection: Connection): String {
        val manager = manager()
        manager.onForeground()
        val session = manager.start(connection).connected()
        manager.onBackground()
        settle { files().size == 1 }
        return session.id
    }

    @Test
    fun aRestoredSessionStaysWhatItWasWhenItsConnectionIsEdited() {
        run { vault.unlock() }
        val connection = connection(Protocol.MOSH, "old.example.org")
        val id = saved(connection)

        // Another name changes nothing.
        val renamed = connection.copy(name = "Renamed")
        run { database.connections().save(renamed, emptyList()) }
        assertEquals(id, manager().openSession(renamed)?.id)

        for (edited in listOf(connection.copy(protocol = Protocol.SSH), connection.copy(host = "new.example.org"))) {
            run { database.connections().save(edited, emptyList()) }
            val manager = manager()
            val session = manager.sessions.value.single()
            assertTrue(session.isMosh)
            assertEquals("old.example.org", session.connection.host)
            // A shortcut to the connection must not lead to the old server.
            assertNull(manager.openSession(edited))
        }

        // It can be continued, and is saved again when paused.
        val manager = manager()
        manager.onForeground()
        val session = manager.sessions.value.single()
        manager.reattach(session)
        settle("reattaching") { session.core != null }
        session.connected()
        assertTrue(files().isEmpty())
        manager.onBackground()
        settle("saving again") { files().size == 1 }
    }

    /** Everything the manager tells the user from now on. */
    private fun SessionManager.told() = mutableListOf<String>().also { told -> scope.launch { messages.collect(told::add) } }

    @Test
    fun closingAMoshSessionTellsWhenItsServerMayStillRun() {
        val manager = manager()
        manager.onForeground()
        val told = manager.told()
        for ((reason, messages) in listOf(CloseReason.LOCAL_CLOSE to 0, CloseReason.LOCAL_CLOSE_UNCONFIRMED to 1)) {
            val session = manager.start(connection(Protocol.MOSH)).connected()
            val core = latest
            manager.close(session)
            assertTrue(manager.sessions.value.isEmpty())
            settle("disconnecting") { core.disconnects.get() > 0 }
            core.emit(SessionEvent.Closed(reason, ""))
            settle("closing") { core.closes.get() == 1 }
            settleFully()
            assertEquals(messages, told.size)
        }
    }

    @Test
    fun closingASavedSessionEndsItOnTheServer() {
        run { vault.unlock() }
        saved(connection(Protocol.MOSH))
        val before = cores.size
        val manager = manager()
        manager.onForeground()
        val told = manager.told()
        val session = manager.sessions.value.single()

        // Without the vault nothing can reach the server, so the session stays.
        run { vault.lock() }
        refuse = true
        manager.close(session)
        settleFully()
        assertEquals(listOf(session), manager.sessions.value)
        assertTrue(session.detached)
        assertEquals(1, files().size)

        refuse = false
        manager.close(session)
        manager.close(session)
        settle("disconnecting") { cores.size > before && latest.disconnects.get() > 0 }
        assertTrue(manager.sessions.value.isEmpty())
        assertTrue(files().isEmpty())
        latest.emit(SessionEvent.Closed(CloseReason.LOCAL_CLOSE, ""))
        settle("closing") { latest.closes.get() == 1 }
        assertEquals(before + 1, cores.size)
        settleFully()
        assertTrue(told.isEmpty())
    }

    @Test
    fun closingASavedSessionThatIsInvalidTellsThatItsServerMayStillRun() {
        run { vault.unlock() }
        saved(connection(Protocol.MOSH))
        val manager = manager()
        manager.onForeground()
        val told = manager.told()
        invalid = true
        manager.close(manager.sessions.value.single())
        settle("closing") { latest.closes.get() == 1 && manager.sessions.value.isEmpty() }
        settleFully()
        assertEquals(1, told.size)
        assertTrue(files().isEmpty())
    }

    @Test
    fun aSnapshotThatCannotBeDeletedDoesNotKeepOthersFromBeingRestored() {
        run { vault.unlock() }
        val store = SnapshotStore(directory, vault)
        val connection = connection(Protocol.MOSH)
        run { store.write(SnapshotInfo("orphan", 999, "Gone", "example.org", 22), byteArrayOf(1)) }
        run { store.write(SnapshotInfo("valid", connection.id, "Here", "example.org", 22), byteArrayOf(1)) }
        directory.setWritable(false)
        assertEquals(listOf("valid"), manager().sessions.value.map { it.id })
        assertEquals(2, files().size)
    }

    @Test
    fun twoSessionsCanTrustTheSameNewHostAtOnce() {
        val manager = manager()
        manager.onForeground()
        val connection = connection(Protocol.SSH)
        val key = HostKey("example.org", 22u, "ssh-ed25519", "SHA256:x", "ssh-ed25519 AAAA")
        val sessions = List(2) { manager.start(connection) }
        cores.forEach { it.emit(SessionEvent.VerifyHostKey(0u, key)) }
        settle { sessions.all { it.question is Question.NewHostKey } }
        sessions.forEach { manager.trustHostKey(it, it.question as Question.NewHostKey) }
        settle("answering") { cores.all { it.hostKeyAnswers == listOf(true) } }
        assertEquals(1, run { database.knownHosts().forHost("example.org", 22) }.size)
    }

    private val loginQuestion = SessionEvent.Prompt(
        0u,
        PromptKind.Login(password = true, key = true), "Log in", "", null, listOf(PromptField("Password", false)),
    )

    private fun TerminalSession.nextQuestion(): Question {
        question = null
        latest.emit(loginQuestion)
        settle("asking") { question != null }
        return question!!
    }

    /** Logs in with a key and then a password. */
    private fun login(keyAccepted: Boolean, savePassword: Boolean): Connection {
        val sealed = run { vault.access { it.seal(Secret.PRIVATE_KEY, byteArrayOf(1)) } }
        val id = run { database.keys().insert(SshKey(0, "Key", "ssh-ed25519", 256, "AAAA", "SHA256:$keyAccepted$savePassword", false, sealed)) }
        val key = run { database.keys().get(id) }!!
        val manager = manager()
        manager.onForeground()
        val connection = connection(Protocol.SSH)
        val session = manager.start(connection)
        val first = session.nextQuestion()
        run { manager.answerKey(session, first, key, save = true) }
        if (keyAccepted) latest.emit(SessionEvent.LoginStepAccepted(0u))
        val second = session.nextQuestion()
        run { manager.answerPassword(session, second, "secret", savePassword) }
        session.connected()
        settleFully()
        return run { database.connections().get(connection.id) }!!
    }

    @Test
    fun whatTheServerAcceptedIsKeptWhenItWantsMore() {
        val both = login(keyAccepted = true, savePassword = true)
        assertNotNull(both.keyId)
        assertNotNull(both.password)
        val keyOnly = login(keyAccepted = true, savePassword = false)
        assertNotNull(keyOnly.keyId)
        assertNull(keyOnly.password)
        val rejected = login(keyAccepted = false, savePassword = true)
        assertNull(rejected.keyId)
        assertNotNull(rejected.password)
    }

    // Routes and hops

    private fun routed(routing: Routing): Connection {
        val connection = Connection(protocol = Protocol.SSH, host = "server.example.org", port = 22)
        return connection.copy(id = run { database.connections().save(connection, emptyList(), routing) })
    }

    @Test
    fun moshListensEverywhereIfThereAreOtherRoutes() {
        val manager = manager()
        manager.onForeground()
        run { vault.unlock() }
        val plain = Connection(protocol = Protocol.MOSH, host = "example.org", port = 22, moshTimeout = 48, moshCommand = "tmux new -A -s main")
        val routes = Routing(emptyList(), listOf(RouteWithHops(Route(connectionId = 0, position = 0, host = "server.tail", port = 22, vpn = true), emptyList())))

        fun listens(connection: Connection, routing: Routing): Boolean {
            val id = run { database.connections().save(connection, emptyList(), routing) }
            manager.start(run { database.connections().get(id) }!!)
            assertEquals(48u, latest.mosh!!.timeoutHours)
            assertEquals("tmux new -A -s main", latest.mosh!!.command)
            return latest.mosh!!.allAddresses
        }
        assertEquals(false, listens(plain, Routing()))
        assertEquals(true, listens(plain, routes))
        assertEquals(true, listens(plain.copy(moshListen = MoshListen.ALL_ADDRESSES), Routing()))
        assertEquals(false, listens(plain.copy(moshListen = MoshListen.SSH_ADDRESS), routes))
    }

    private fun moveTo(transport: Int) {
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addTransportType(transport)
        val callbacks = shadowOf(context.getSystemService(ConnectivityManager::class.java)).networkCallbacks
        callbacks.forEach { it.onCapabilitiesChanged(ShadowNetwork.newInstance(transport), capabilities) }
        // Not for what waits a moment, unless the clock moves.
        repeat(3) {
            settleFully()
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        }
    }

    @Test
    fun moshFollowsTheRouteOfTheNetwork() {
        run { vault.unlock() }
        val vpn = RouteWithHops(Route(host = "server.tail", vpn = true), emptyList())
        val connection = Connection(protocol = Protocol.MOSH, host = "192.168.1.10", port = 22).let {
            it.copy(id = run { database.connections().save(it, emptyList(), Routing(emptyList(), listOf(vpn))) })
        }
        val first = manager()
        first.onForeground()
        val session = first.start(connection).connected()
        val core = latest
        moveTo(NetworkCapabilities.TRANSPORT_VPN)
        assertEquals(listOf("server.tail"), core.followed)
        moveTo(NetworkCapabilities.TRANSPORT_CELLULAR)
        assertEquals(listOf("server.tail", "192.168.1.10"), core.followed)

        // While paused it waits for the return, and a return to the same network is no reason.
        first.onBackground()
        settle("pausing") { session.state == SessionState.Paused && files().size == 1 }
        moveTo(NetworkCapabilities.TRANSPORT_VPN)
        assertEquals(2, core.followed.size)
        first.onForeground()
        settle("following") { core.followed.size == 3 }
        first.onBackground()
        settle("pausing") { session.state == SessionState.Paused && files().size == 1 }
        first.onForeground()
        settle("resuming") { session.state == SessionState.Connected }
        settleFully()
        assertEquals(3, core.followed.size)

        // A saved session too, but not when its connection was changed to lead elsewhere.
        first.onBackground()
        settle { files().size == 1 }
        for ((host, expected) in listOf("192.168.1.99" to emptyList(), "192.168.1.10" to listOf("192.168.1.10"))) {
            run { database.connections().save(connection.copy(host = host), emptyList(), Routing(emptyList(), listOf(vpn))) }
            val manager = manager()
            manager.onForeground()
            val saved = manager.sessions.value.single()
            manager.reattach(saved)
            settle("reattaching") { saved.core != null }
            assertEquals(expected, latest.followed)
            saved.connected()
            manager.onBackground()
            settle("saving") { files().size == 1 }
        }
    }

    @Test
    fun connectsThroughTheHopsOfItsRoute() {
        val jumpHost = connection(Protocol.MOSH, "saved.example.org")
        run { database.connections().keepLogin(jumpHost.id, "alex", null, null) }
        val connection = routed(
            Routing(
                hops = listOf(RouteHop(savedConnectionId = jumpHost.id), RouteHop(host = "jump.example.org", port = 2222, username = "deploy")),
                routes = listOf(RouteWithHops(Route(name = "Office", host = "10.0.0.5", vpn = true), emptyList())),
            ),
        )
        val manager = manager()
        manager.onForeground()
        val session = manager.start(connection)
        assertEquals("server.example.org", latest.config?.host)
        val hops = latest.hops.map { it as Hop.Ssh }
        assertEquals(listOf("saved.example.org" to 22, "jump.example.org" to 2222), hops.map { it.config.host to it.config.port.toInt() })
        assertEquals(listOf("alex", "deploy"), hops.map { it.credentials.username })
        assertEquals(listOf("saved.example.org", "jump.example.org", "server.example.org"), session.legs.map { it.host })
        assertEquals(2, session.serverHop)
        assertEquals(listOf("Office"), session.routes.map { it.name })

        manager.changeRoute(session, RouteChoice.Chosen(session.routes.single().id))
        settle("reconnecting") { latest.config?.host == "10.0.0.5" }
        assertTrue(latest.hops.isEmpty())
        assertEquals(listOf("10.0.0.5"), session.legs.map { it.host })
    }

    @Test
    fun aJumpHostHasItsOwnHostKeyAndLogin() {
        val connection = routed(Routing(hops = listOf(RouteHop(host = "jump.example.org"))))
        val manager = manager()
        manager.onForeground()
        val session = manager.start(connection)
        val key = HostKey("Jump.Example.org", 22u, "ssh-ed25519", "SHA256:j", "ssh-ed25519 JJJJ")
        latest.emit(SessionEvent.VerifyHostKey(0u, key))
        settle("asking") { session.question is Question.NewHostKey }
        assertEquals(0, session.hop)
        manager.trustHostKey(session, session.question as Question.NewHostKey)
        settle("trusting") { latest.hostKeyAnswers == listOf(true) }
        assertEquals(1, run { database.knownHosts().forHost("jump.example.org", 22) }.size)
        assertTrue(run { database.knownHosts().forHost("server.example.org", 22) }.isEmpty())

        // A username for the jump host, then one for the server.
        for ((hop, name) in listOf(0u to "deploy", 1u to "me")) {
            session.question = null
            latest.emit(SessionEvent.Prompt(hop, PromptKind.Username, "Log in", "", null, listOf(PromptField("Username", true))))
            settle("asking") { session.question != null }
            manager.answerUsername(session, name, save = true)
        }
        session.connected()
        settleFully()
        assertEquals("deploy", run { database.connections().routing(connection.id) }.hops.single().username)
        assertEquals("me", run { database.connections().get(connection.id) }!!.username)
    }

    @Test
    fun aChainThatCannotWorkIsExplained() {
        val connection = routed(Routing())
        run { database.connections().save(connection, emptyList(), Routing(hops = listOf(RouteHop(savedConnectionId = connection.id)))) }
        val manager = manager()
        manager.onForeground()
        val session = manager.open(connection)
        settle("failing") { session.isClosed }
        assertEquals("The jump hosts of server.example.org lead back to it", (session.state as SessionState.Closed).detail)
        assertTrue(cores.isEmpty())
    }

    @Test
    fun aRouteTestTriesWhatIsEditedAndSavesNothing() {
        val saved = connection(Protocol.SSH, "saved.example.org")
        val manager = manager()
        manager.onForeground()
        val edited = saved.copy(host = "edited.example.org")
        manager.testRoute(edited, Routing(hops = listOf(RouteHop(host = "jump.example.org"))))
        val test = manager.routeTest!!
        settle("connecting") { test.core != null }
        assertEquals("edited.example.org", latest.config?.host)
        assertEquals(listOf("jump.example.org"), latest.hops.map { (it as Hop.Ssh).config.host })
        latest.emit(SessionEvent.Prompt(1u, PromptKind.Username, "Log in", "", null, listOf(PromptField("Username", true))))
        settle("asking") { test.question != null }
        manager.answerUsername(test, "me", save = true)
        latest.emit(SessionEvent.Connected)
        settleFully()
        assertNull(run { database.connections().get(saved.id) }!!.username)
        manager.endRouteTest()
        assertNull(manager.routeTest)
    }

    // Files

    @Test
    fun `files of a mosh connection log in over SSH and end with their screen`() {
        val manager = manager()
        val browser = manager.browse(connection(Protocol.MOSH))
        settle("logging in") { browser.core != null }
        val core = latest
        assertNull("no mosh-server for files", core.mosh)
        core.emit(SessionEvent.Connected)
        settle("listed") { browser.folder == "/home/me" }
        assertEquals(listOf("photos", "notes.txt"), browser.shown.map { it.name })
        // Kept alive while it is open, such as while the user picks files elsewhere.
        assertEquals(listOf(browser), manager.browsersOnline)
        val service = Intent(context, SessionService::class.java).component
        assertEquals(service, shadowOf(context as android.app.Application).peekNextStartedService()?.component)
        manager.leaveBrowser(browser)
        settle("ended") { manager.browsers.value.isEmpty() }
        assertTrue(manager.browsersOnline.isEmpty())
        assertEquals(1, core.disconnects.get())
        settle("SFTP ended") { core.remote.ended.get() }

        // Starts where it was last time.
        val again = manager.browse(connection(Protocol.MOSH))
        settle("logging in") { again.core != null }
    }

    @Test
    fun `files of an SSH session use its connection and outlive their screen while transferring`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val core = latest
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        assertEquals("no second login", 1, cores.size)

        val hold = core.remote.hold("/home/me/notes.txt")
        run { manager.download(browser, listOf(file("/home/me/notes.txt")), SessionManager.Destination.Open) }
        settle("running") { manager.transfers.items.singleOrNull()?.state == TransferState.Running }
        assertEquals(1, manager.transfersOn(session))
        manager.leaveBrowser(browser)
        settleFully()
        assertEquals(listOf(browser), manager.browsers.value)

        hold.countDown()
        settle("ended") { manager.browsers.value.isEmpty() }
        assertEquals("the session goes on", 0, core.disconnects.get())
        assertEquals(setOf("/home/me/notes.txt"), core.remote.transferred.toSet())
        // Its finished transfers went with it.
        assertTrue(manager.transfers.items.isEmpty())
    }

    @Test
    fun `downloading a folder takes what is in it, but not through links`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val core = latest
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        run { manager.download(browser, listOf(folder("/home/me/photos")), SessionManager.Destination.Open) }
        settle("downloaded") { manager.transfers.items.size == 2 && manager.transfers.active.isEmpty() }
        assertEquals(setOf("/home/me/photos/a.jpg", "/home/me/photos/2024/b.jpg"), core.remote.transferred.toSet())
    }

    @Test
    fun `a folder shows while it is listed, and listing it can be cancelled`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val core = latest
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        val slow = core.remote.hold("/home/me/photos/2024")
        val downloading = scope.async { manager.download(browser, listOf(folder("/home/me/photos")), SessionManager.Destination.Open) }
        settle("listing") { browser.listing?.files == 1 }
        val listing = browser.listing!!
        assertEquals("photos", listing.name)
        listing.cancelled.set(true)
        slow.countDown()
        settle("stopped") { downloading.isCompleted }
        assertEquals(false, downloading.getCompleted())
        assertNull(browser.listing)
        assertTrue("nothing queued", manager.transfers.items.isEmpty())

        // Not cancelled: queued, and no longer shown.
        assertEquals(true, run { manager.download(browser, listOf(folder("/home/me/photos")), SessionManager.Destination.Open) })
        assertNull(browser.listing)
        assertEquals(2, manager.transfers.items.size)
    }

    @Test
    fun `uploads keep both, replace or skip what is already there`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val core = latest
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        val sources = listOf(
            UploadSource("notes.txt", 10, null, FakeLocalFile()),
            UploadSource("a.jpg", 10, null, FakeLocalFile(), listOf("photos")),
            UploadSource("b.jpg", 10, null, FakeLocalFile(), listOf("photos", "2024")),
            UploadSource("new.txt", 10, null, FakeLocalFile()),
        )
        assertEquals(setOf("notes.txt", "photos"), manager.conflicts(browser, listOf("notes.txt", "photos", "new.txt")))

        val listings = core.remote.listings.get()
        run { manager.upload(browser, sources, SessionManager.Conflict.KEEP_BOTH) }
        settle("uploaded") { manager.transfers.active.isEmpty() }
        // Listed again once, when queued, and again when an upload to the folder on screen is done.
        settle("listed again") { core.remote.listings.get() >= listings + 2 }
        assertEquals(
            setOf("/home/me/notes (1).txt", "/home/me/photos (1)/a.jpg", "/home/me/photos (1)/2024/b.jpg", "/home/me/new.txt"),
            core.remote.transferred.toSet(),
        )
        assertEquals(setOf("/home/me/photos (1)", "/home/me/photos (1)/2024"), core.remote.created.toSet())

        core.remote.transferred.clear()
        run { manager.upload(browser, sources.map { it.copy(file = FakeLocalFile()) }, SessionManager.Conflict.SKIP) }
        settle("uploaded") { manager.transfers.active.isEmpty() }
        assertEquals(setOf("/home/me/new.txt"), core.remote.transferred.toSet())

        core.remote.transferred.clear()
        run { manager.upload(browser, sources.map { it.copy(file = FakeLocalFile()) }, SessionManager.Conflict.REPLACE) }
        settle("uploaded") { manager.transfers.active.isEmpty() }
        assertEquals(
            setOf("/home/me/notes.txt", "/home/me/photos/a.jpg", "/home/me/photos/2024/b.jpg", "/home/me/new.txt"),
            core.remote.transferred.toSet(),
        )
    }

    @Test
    fun `shared files are uploaded where chosen, and closed again if not`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val core = latest
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        val kept = FakeLocalFile()
        val skipped = FakeLocalFile()
        val sources = listOf(UploadSource("new.txt", 10, null, kept), UploadSource("notes.txt", 10, null, skipped))
        run { manager.upload(browser, sources, SessionManager.Conflict.SKIP) }
        settle("uploaded") { manager.transfers.active.isEmpty() }
        assertEquals(listOf("/home/me/new.txt"), core.remote.transferred.toList())
        assertTrue("a skipped file is closed", skipped.released.get())

        // Given up by leaving: closed with the browser.
        val left = FakeLocalFile()
        browser.shared = listOf(UploadSource("later.txt", 10, null, left))
        manager.leaveBrowser(browser)
        settle("ended") { manager.browsers.value.isEmpty() }
        assertTrue("an unused shared file is closed", left.released.get())
    }

    @Test
    fun `many transfers update the notification at most once a second, and the last time when done`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        val app = shadowOf(context as android.app.Application)
        fun started() = generateSequence { app.nextStartedService }.count()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        started()

        val many = (1..40).map { file("/home/me/file$it") }
        run { manager.download(browser, many, SessionManager.Destination.Open) }
        settle("downloaded") { manager.transfers.items.size == 40 && manager.transfers.active.isEmpty() }
        assertTrue("throttled", started() <= 2)
        // The last state still reaches the notification.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1500))
        assertEquals(1, started())
    }

    @Test
    fun `files with the same name upload under names of their own`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val core = latest
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        val sources = listOf(
            UploadSource("new.txt", 10, null, FakeLocalFile()),
            UploadSource("new.txt", 10, null, FakeLocalFile()),
            UploadSource("notes.txt", 10, null, FakeLocalFile()),
            UploadSource("notes.txt", 10, null, FakeLocalFile()),
        )
        run { manager.upload(browser, sources, SessionManager.Conflict.REPLACE) }
        settle("uploaded") { manager.transfers.items.size == 4 && manager.transfers.active.isEmpty() }
        assertEquals(
            setOf("/home/me/new.txt", "/home/me/new (1).txt", "/home/me/notes.txt", "/home/me/notes (1).txt"),
            core.remote.transferred.toSet(),
        )
    }

    @Test
    fun `files of a session that disconnects in the background log in themselves`() {
        val manager = manager()
        val stored = Connection(protocol = Protocol.SSH, host = "example.org", port = 22, backgroundPolicy = BackgroundPolicy.DISCONNECT)
        val connection = stored.copy(id = run { database.connections().save(stored, emptyList()) })
        val session = manager.start(connection).connected()
        val terminal = latest
        val browser = manager.browse(session)
        settle("logging in") { browser.core != null }
        assertNull(browser.terminal)
        assertTrue(latest !== terminal)
    }

    @Test
    fun `a folder that cannot be read is left out of a download`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val core = latest
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        val queued = run { manager.download(browser, listOf(folder("/home/me/gone"), folder("/home/me/photos")), SessionManager.Destination.Open) }
        assertTrue(queued)
        settle("downloaded") { manager.transfers.items.size == 2 && manager.transfers.active.isEmpty() }
        assertEquals(setOf("/home/me/photos/a.jpg", "/home/me/photos/2024/b.jpg"), core.remote.transferred.toSet())
        assertEquals("Left out a folder that could not be read", browser.problem)
    }

    @Test
    fun `reconnecting the files ends their earlier login`() {
        val manager = manager()
        val browser = manager.browse(connection(Protocol.MOSH))
        settle("logging in") { browser.core != null }
        val first = latest
        first.emit(SessionEvent.Connected)
        settle("listed") { browser.folder == "/home/me" }
        manager.reconnectBrowser(browser)
        settle("logging in again") { browser.core != null && latest !== first }
        assertEquals(1, first.disconnects.get())
    }

    @Test
    fun `picked files stay readable until their transfers are done`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        val picked = android.net.Uri.parse("content://org.example.documents/document/report.pdf")
        val sources = run { manager.filesToUpload(listOf(picked), openNow = false) }
        assertEquals("report.pdf", sources.single().name)
        assertEquals(listOf(picked), context.contentResolver.persistedUriPermissions.map { it.uri })
        // Not uploaded after all: given up with the screen.
        manager.leaveBrowser(browser)
        settle("released") { context.contentResolver.persistedUriPermissions.isEmpty() }
    }

    @Test
    fun `files open at home when the last folder is gone`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val core = latest
        val first = manager.browse(session)
        settle("listed") { first.folder == "/home/me" }
        run { first.show("/home/me/photos") }
        manager.leaveBrowser(first)
        core.remote.gone += "/home/me/photos"
        val again = manager.browse(session)
        settle("listed again") { again.folder != null }
        assertEquals("/home/me", again.folder)
    }

    @Test
    fun `an upload that has not finished takes its name`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val core = latest
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        val hold = core.remote.hold("/home/me/new.txt")
        run { manager.upload(browser, listOf(UploadSource("new.txt", 10, null, FakeLocalFile())), SessionManager.Conflict.REPLACE) }
        settle("running") { manager.transfers.active.isNotEmpty() }
        assertEquals(setOf("new.txt"), manager.conflicts(browser, listOf("new.txt", "other.txt")))
        run { manager.upload(browser, listOf(UploadSource("new.txt", 10, null, FakeLocalFile())), SessionManager.Conflict.KEEP_BOTH) }
        hold.countDown()
        settle("uploaded") { manager.transfers.active.isEmpty() }
        assertEquals(setOf("/home/me/new.txt", "/home/me/new (1).txt"), core.remote.transferred.toSet())
    }

    @Test
    fun `names that Shellock cannot use are left out of a download`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val core = latest
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        assertTrue(run { manager.download(browser, listOf(folder("/home/me/old")), SessionManager.Destination.Open) })
        settle("downloaded") { manager.transfers.active.isEmpty() }
        assertEquals(setOf("/home/me/old/plain.txt"), core.remote.transferred.toSet())
        assertEquals("Left out a name that Shellock cannot use", browser.problem)
    }

    @Test
    fun `opening the app gives background transfers their time again`() {
        val manager = manager()
        SessionService.refuseDataSync()
        assertFalse(SessionService.dataSyncAllowed())
        manager.onForeground()
        assertTrue(SessionService.dataSyncAllowed())
    }

    @Test
    fun `leaving the files does not stop queuing halfway`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val core = latest
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        val slow = core.remote.hold("/home/me/photos/2024")
        manager.queue(browser) { manager.download(browser, listOf(folder("/home/me/photos")), SessionManager.Destination.Open) }
        settle("listing") { browser.listing != null }
        manager.leaveBrowser(browser)
        assertTrue("stays while queuing", browser in manager.browsers.value)
        slow.countDown()
        // Once its transfers are done as well, the browser ends.
        settle("ended") { manager.browsers.value.isEmpty() }
        assertEquals(setOf("/home/me/photos/a.jpg", "/home/me/photos/2024/b.jpg"), core.remote.transferred.toSet())
    }

    @Test
    fun `names that are taken are asked about in the browser`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        manager.queue(browser) { manager.offer(browser, listOf(UploadSource("notes.txt", 10, null, FakeLocalFile()))) }
        settle("asked") { browser.pendingUpload != null }
        assertEquals(setOf("notes.txt"), browser.pendingUpload!!.taken)
        assertTrue(manager.transfers.items.isEmpty())
    }

    @Test
    fun `shared files waiting for an answer are closed when the files end`() {
        val manager = manager()
        val session = manager.start(connection(Protocol.SSH)).connected()
        val browser = manager.browse(session)
        settle("listed") { browser.folder == "/home/me" }
        val shared = FakeLocalFile(once = true)
        manager.queue(browser) { manager.offer(browser, listOf(UploadSource("notes.txt", 10, null, shared))) }
        settle("asked") { browser.pendingUpload != null }
        manager.leaveBrowser(browser)
        settle("ended") { manager.browsers.value.isEmpty() }
        assertTrue(shared.released.get())
    }
}
