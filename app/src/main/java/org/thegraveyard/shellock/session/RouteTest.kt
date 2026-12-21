package org.thegraveyard.shellock.session

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import org.thegraveyard.shellock.core.ConnectStep
import org.thegraveyard.shellock.core.SessionEvent
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.Routing

/**
 * Tries one route of a connection that is being edited: reaches its server through the route's
 * hops and logs in there, then disconnects. What the user enters is not saved.
 *
 * @param routing the route to try, as the connection's own route.
 */
class RouteTest(
    connection: Connection,
    val routing: Routing,
    scope: CoroutineScope,
    onEvent: (ConnectionAttempt, SessionEvent) -> Unit,
) : ConnectionAttempt(UUID.randomUUID().toString(), connection.title, connection, scope, onEvent) {
    /** Telnet has no login that Shellock can recognise, so only whether the server answers. */
    override val steps get() = if (connection.protocol == Protocol.TELNET) listOf(ConnectStep.CONNECT) else Protocol.SSH.steps
}
