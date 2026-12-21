package org.thegraveyard.shellock.session

import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.HopKind
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.Route
import org.thegraveyard.shellock.data.RouteHop
import org.thegraveyard.shellock.data.RouteWithHops
import org.thegraveyard.shellock.data.Routing

/** Hops in a whole chain, saved connections included: beyond this something is wrong. */
const val MAX_HOPS = 8

/**
 * The network the device is on, as far as routes need it.
 *
 * [wifiName]: null when not on Wi-Fi, or when Android does not tell: without location access, or
 * with location turned off.
 */
data class NetworkState(
    val onWifi: Boolean = false,
    val wifiName: String? = null,
    val mobile: Boolean = false,
    val vpn: Boolean = false,
)

fun Route.matches(network: NetworkState) =
    network.wifiName != null && network.wifiName in wifi || mobile && network.mobile || vpn && network.vpn

/** Which route to take. */
sealed interface RouteChoice {
    /** The first route that matches the network. */
    data object Automatic : RouteChoice

    /** The connection's own host: "Anywhere else". */
    data object Default : RouteChoice

    data class Chosen(val routeId: Long) : RouteChoice
}

/** The route for [choice] on [network], or null for the connection's own host. */
fun Routing.choose(network: NetworkState, choice: RouteChoice = RouteChoice.Automatic): RouteWithHops? = when (choice) {
    RouteChoice.Automatic -> routes.firstOrNull { it.route.matches(network) }
    RouteChoice.Default -> null
    is RouteChoice.Chosen -> routes.firstOrNull { it.route.id == choice.routeId }
}

/** One step on the way to the server, in order from the phone. */
sealed interface Step {
    val host: String
    val port: Int

    /**
     * An SSH server that tunnels to the next step. Its login comes from [saved], another saved
     * connection, or else from [hop] itself.
     */
    data class Jump(override val host: String, override val port: Int, val hop: RouteHop?, val saved: Connection?) : Step

    data class Proxy(val hop: RouteHop) : Step {
        override val host get() = hop.host
        override val port get() = hop.port
    }
}

/** How a connection reaches its server this time. [route] null: on its own route. */
data class Plan(val connection: Connection, val route: Route?, val host: String, val port: Int, val steps: List<Step>)

/** Why a chain cannot be used, in words for the user. */
class RouteProblem(message: String) : Exception(message)

/** What planning needs from the database. */
interface RouteSource {
    suspend fun connection(id: Long): Connection?

    suspend fun routing(connectionId: Long): Routing
}

suspend fun plan(
    connection: Connection,
    network: NetworkState,
    source: RouteSource,
    choice: RouteChoice = RouteChoice.Automatic,
): Plan {
    val routing = source.routing(connection.id)
    val chosen = routing.choose(network, choice)
    if (choice is RouteChoice.Chosen && chosen == null) throw RouteProblem("That route no longer exists")
    val steps = mutableListOf<Step>()
    expand(chosen?.hops ?: routing.hops, network, source, setOf(connection.id), steps)
    val route = chosen?.route
    return Plan(connection, route, route?.host ?: connection.host, route?.port ?: connection.port, steps)
}

/** Adds the steps of [hops] to [steps]. [visiting]: the saved connections on the way to here. */
private suspend fun expand(
    hops: List<RouteHop>,
    network: NetworkState,
    source: RouteSource,
    visiting: Set<Long>,
    steps: MutableList<Step>,
) {
    for (hop in hops) {
        if (steps.size >= MAX_HOPS) throw RouteProblem("This route has more than $MAX_HOPS hops")
        when {
            hop.kind != HopKind.SSH -> {
                if (steps.isNotEmpty()) throw RouteProblem("A proxy can only be the first hop")
                if (hop.host.isBlank()) throw RouteProblem("A proxy on this route has no host")
                steps += Step.Proxy(hop)
            }

            hop.savedConnectionId != null -> {
                val id = hop.savedConnectionId
                val saved = source.connection(id) ?: throw RouteProblem("A jump host on this route was deleted")
                if (id in visiting) throw RouteProblem("The jump hosts of ${saved.title} lead back to it")
                if (saved.protocol == Protocol.TELNET) throw RouteProblem("${saved.title} uses telnet, so it cannot be a jump host")
                val routing = source.routing(id)
                val chosen = routing.choose(network)
                val ownHops = chosen?.hops ?: routing.hops
                if (ownHops.isNotEmpty() && steps.isNotEmpty()) {
                    throw RouteProblem("${saved.title} goes through hops of its own, so it can only be the first hop")
                }
                expand(ownHops, network, source, visiting + id, steps)
                val route = chosen?.route
                steps += Step.Jump(route?.host ?: saved.host, route?.port ?: saved.port, null, saved)
            }

            hop.host.isBlank() -> throw RouteProblem("A jump host on this route was deleted")

            else -> steps += Step.Jump(hop.host, hop.port, hop, null)
        }
    }
}
