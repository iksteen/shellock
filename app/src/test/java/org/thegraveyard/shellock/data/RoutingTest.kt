package org.thegraveyard.shellock.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RoutingTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var database: ShellockDatabase? = null

    @After
    fun close() {
        database?.close()
        context.deleteDatabase(NAME)
    }

    private fun open() = Room.databaseBuilder(context, ShellockDatabase::class.java, NAME)
        .addMigrations(*Migrations).build().also { database = it }

    @Test
    fun connectionsOfVersion3GoStraightToTheirHost() = runTest {
        createDatabase(
            context, NAME, 3,
            "INSERT INTO connection (id, name, protocol, host, port, moshEcho, telnetAutoLogin) VALUES (3, 'web', 'SSH', 'example.org', 22, 'ADAPTIVE', 0)",
        )
        val connections = open().connections()
        assertEquals("example.org", connections.get(3)!!.host)
        assertTrue(connections.routing(3).isDirect)
    }

    @Test
    fun savesRoutesAndHopsInOrder() = runTest {
        val connections = open().connections()
        val jumpHost = connections.save(Connection(host = "jump.example.net"), emptyList())
        val routing = Routing(
            hops = listOf(RouteHop(savedConnectionId = jumpHost), RouteHop(host = "inner", username = "me", password = byteArrayOf(7))),
            routes = listOf(
                RouteWithHops(Route(name = "Home", host = "192.168.1.20").withWifi(listOf("Netgear-5G")), emptyList()),
                RouteWithHops(
                    Route(name = "Office", host = "build01.corp.internal", vpn = true),
                    listOf(RouteHop(kind = HopKind.HTTP, host = "proxy", port = 3128), RouteHop(host = "jump.acme.com")),
                ),
            ),
        )
        val id = connections.save(Connection(host = "build01.example.net"), emptyList(), routing)
        val saved = connections.routing(id)
        assertEquals(listOf(jumpHost, null), saved.hops.map { it.savedConnectionId })
        assertEquals(listOf(0, 1), saved.hops.map { it.position })
        assertArrayEquals(byteArrayOf(7), saved.hops[1].password)
        assertEquals(listOf("Home", "Office"), saved.routes.map { it.route.name })
        assertEquals(listOf("Netgear-5G"), saved.routes[0].route.wifi)
        assertEquals(listOf("proxy", "jump.acme.com"), saved.routes[1].hops.map { it.host })
        assertEquals(listOf(HopKind.HTTP, HopKind.SSH), saved.routes[1].hops.map { it.kind })
        assertEquals(listOf(id), connections.goingThrough(jumpHost).map { it.id })

        // Saving again replaces everything.
        connections.save(connections.get(id)!!, emptyList(), Routing(routes = listOf(saved.routes[1])))
        val again = connections.routing(id)
        assertTrue(again.hops.isEmpty())
        assertEquals(listOf("jump.acme.com"), again.routes.single().hops.drop(1).map { it.host })
        assertTrue(connections.goingThrough(jumpHost).isEmpty())
    }

    @Test
    fun aDeletedJumpHostLeavesAnEmptyHop() = runTest {
        val connections = open().connections()
        val jumpHost = connections.save(Connection(host = "jump.example.net"), emptyList())
        val id = connections.save(Connection(host = "server"), emptyList(), Routing(hops = listOf(RouteHop(savedConnectionId = jumpHost))))
        connections.delete(jumpHost)
        val hop = connections.routing(id).hops.single()
        assertNull(hop.savedConnectionId)
        assertEquals("", hop.host)
    }

    @Test
    fun learnsTheLoginOfAHopAndForgetsItsPasswordWithTheVault() = runTest {
        val database = open()
        val connections = database.connections()
        val id = connections.save(Connection(host = "server"), emptyList(), Routing(hops = listOf(RouteHop(host = "jump"))))
        val hop = connections.routing(id).hops.single()
        connections.keepHopLogin(hop.id, "deploy", byteArrayOf(1, 2), null)
        val learned = connections.routing(id).hops.single()
        assertEquals("deploy", learned.username)
        assertArrayEquals(byteArrayOf(1, 2), learned.password)
        database.vault().reset()
        assertNull(connections.routing(id).hops.single().password)
        assertEquals("deploy", connections.routing(id).hops.single().username)
    }

    private companion object {
        const val NAME = "routing.db"
    }
}
