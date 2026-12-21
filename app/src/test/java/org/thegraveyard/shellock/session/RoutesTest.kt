package org.thegraveyard.shellock.session

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.HopKind
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.Route
import org.thegraveyard.shellock.data.RouteHop
import org.thegraveyard.shellock.data.RouteWithHops
import org.thegraveyard.shellock.data.Routing

class RoutesTest {
    private val connections = mutableMapOf<Long, Connection>()
    private val routings = mutableMapOf<Long, Routing>()

    private val source = object : RouteSource {
        override suspend fun connection(id: Long) = connections[id]

        override suspend fun routing(connectionId: Long) = routings[connectionId] ?: Routing()
    }

    private fun add(id: Long, host: String, routing: Routing = Routing(), protocol: Protocol = Protocol.SSH): Connection {
        val connection = Connection(id = id, host = host, protocol = protocol, port = protocol.defaultPort)
        connections[id] = connection
        routings[id] = routing
        return connection
    }

    private fun route(id: Long, host: String, wifi: List<String> = emptyList(), mobile: Boolean = false, vpn: Boolean = false, hops: List<RouteHop> = emptyList()) =
        RouteWithHops(Route(id = id, host = host, mobile = mobile, vpn = vpn).withWifi(wifi), hops)

    private fun jump(host: String) = RouteHop(host = host)

    private fun through(id: Long) = RouteHop(savedConnectionId = id)

    private fun proxy(host: String) = RouteHop(kind = HopKind.SOCKS5, host = host, port = 1080)

    private val home = NetworkState(onWifi = true, wifiName = "Netgear-5G")
    private val office = NetworkState(onWifi = true, wifiName = "acme-guest")
    private val unknownWifi = NetworkState(onWifi = true, wifiName = null)
    private val mobileWithVpn = NetworkState(mobile = true, vpn = true)

    private fun problem(block: suspend () -> Unit): String =
        assertThrows(RouteProblem::class.java) { kotlinx.coroutines.runBlocking { block() } }.message!!

    private val routed = Routing(
        hops = listOf(jump("bastion.example.net")),
        routes = listOf(
            route(1, "192.168.1.20", wifi = listOf("Netgear-5G")),
            route(2, "build01.corp.internal", wifi = listOf("acme-corp", "acme-guest"), hops = listOf(jump("jump.acme.com"))),
            route(3, "vpn.example.net", vpn = true),
        ),
    )

    @Test
    fun theFirstMatchingRouteWins() = runTest {
        val server = add(10, "build01.example.net", routed)
        val atHome = plan(server, home, source)
        assertEquals("192.168.1.20" to emptyList<Step>(), atHome.host to atHome.steps)
        val atWork = plan(server, office, source)
        assertEquals("build01.corp.internal", atWork.host)
        assertEquals(listOf("jump.acme.com"), atWork.steps.map { it.host })
        assertEquals(3L, plan(server, mobileWithVpn, source).route?.id)
    }

    @Test
    fun anywhereElseIsTheConnectionItself() = runTest {
        val server = add(10, "build01.example.net", routed)
        for (network in listOf(unknownWifi, NetworkState(mobile = true), NetworkState(onWifi = true, wifiName = "cafe"))) {
            val plan = plan(server, network, source)
            assertNull(plan.route)
            assertEquals("build01.example.net", plan.host)
            assertEquals(listOf("bastion.example.net"), plan.steps.map { it.host })
        }
    }

    @Test
    fun aRouteCanBePickedByHand() = runTest {
        val server = add(10, "build01.example.net", routed)
        assertEquals("build01.corp.internal", plan(server, home, source, RouteChoice.Chosen(2)).host)
        assertEquals("build01.example.net", plan(server, home, source, RouteChoice.Default).host)
        assertEquals("That route no longer exists", problem { plan(server, home, source, RouteChoice.Chosen(99)) })
    }

    @Test
    fun aSavedConnectionTakesItsOwnRouteForTheNetwork() = runTest {
        add(20, "jump.example.net", Routing(routes = listOf(route(5, "10.0.0.2", wifi = listOf("Netgear-5G")))))
        val server = add(10, "server", Routing(hops = listOf(through(20), jump("inner"))))
        assertEquals(listOf("10.0.0.2", "inner"), plan(server, home, source).steps.map { it.host })
        assertEquals(listOf("jump.example.net", "inner"), plan(server, office, source).steps.map { it.host })
        val first = plan(server, home, source).steps.first() as Step.Jump
        assertEquals(20L, first.saved?.id)
    }

    @Test
    fun aSavedConnectionWithHopsOfItsOwnCanOnlyBeFirst() = runTest {
        add(20, "jump.example.net", Routing(hops = listOf(proxy("proxy.example.net"), jump("outer"))))
        val first = add(10, "server", Routing(hops = listOf(through(20), jump("inner"))))
        val steps = plan(first, home, source).steps
        assertEquals(listOf("proxy.example.net", "outer", "jump.example.net", "inner"), steps.map { it.host })
        assertEquals(Step.Proxy::class, steps.first()::class)
        val second = add(11, "server", Routing(hops = listOf(jump("inner"), through(20))))
        assertEquals(
            "${connections[20]!!.title} goes through hops of its own, so it can only be the first hop",
            problem { plan(second, home, source) },
        )
    }

    @Test
    fun refusesLoops() = runTest {
        add(20, "a", Routing(hops = listOf(through(21))))
        add(21, "b", Routing(hops = listOf(through(20))))
        val server = add(10, "server", Routing(hops = listOf(through(20))))
        assertEquals("The jump hosts of a lead back to it", problem { plan(server, home, source) })
        val itself = add(12, "self", Routing(hops = listOf(through(12))))
        assertEquals("The jump hosts of self lead back to it", problem { plan(itself, home, source) })
    }

    @Test
    fun refusesWhatCannotBeAHop() = runTest {
        add(30, "telnet.example.net", protocol = Protocol.TELNET)
        val telnet = add(10, "server", Routing(hops = listOf(through(30))))
        assertEquals("telnet.example.net uses telnet, so it cannot be a jump host", problem { plan(telnet, home, source) })
        val proxyLater = add(11, "server", Routing(hops = listOf(jump("a"), proxy("p"))))
        assertEquals("A proxy can only be the first hop", problem { plan(proxyLater, home, source) })
        val deleted = add(12, "server", Routing(hops = listOf(through(99))))
        assertEquals("A jump host on this route was deleted", problem { plan(deleted, home, source) })
        // What a deleted saved connection leaves behind in the database.
        val emptied = add(13, "server", Routing(hops = listOf(RouteHop())))
        assertEquals("A jump host on this route was deleted", problem { plan(emptied, home, source) })
        val long = add(14, "server", Routing(hops = List(MAX_HOPS + 1) { jump("j$it") }))
        assertEquals("This route has more than $MAX_HOPS hops", problem { plan(long, home, source) })
    }

    @Test
    fun matchesEachKindOfCondition() {
        val wifi = Route().withWifi(listOf("Netgear-5G", "", "Netgear-5G"))
        assertEquals(listOf("Netgear-5G"), wifi.wifi)
        assertEquals(true, wifi.matches(home))
        assertEquals(false, wifi.matches(unknownWifi))
        assertEquals(true, Route(mobile = true).matches(mobileWithVpn))
        assertEquals(true, Route(vpn = true).matches(NetworkState(onWifi = true, wifiName = "x", vpn = true)))
        assertEquals(false, Route().matches(mobileWithVpn))
    }
}
