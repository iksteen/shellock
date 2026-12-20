package org.thegraveyard.shellock.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import org.thegraveyard.shellock.core.ConnectStep
import org.thegraveyard.shellock.core.SessionEvent
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.SshKey

/** Adds the public half of [key] to the account behind a connection. */
class KeyInstallation(
    val key: SshKey,
    connection: Connection,
    scope: CoroutineScope,
    onEvent: (ConnectionAttempt, SessionEvent) -> Unit,
) : ConnectionAttempt(UUID.randomUUID().toString(), connection.title, connection, scope, onEvent) {
    override val steps get() = Protocol.SSH.steps + ConnectStep.INSTALL

    /** The server already had the key. */
    var already by mutableStateOf(false)
        private set

    /** Whether the server would let the key log in. Null if that is not known. */
    var accepted by mutableStateOf<Boolean?>(null)
        private set

    override fun handle(event: SessionEvent) {
        if (event is SessionEvent.KeyInstalled) {
            already = event.already
            accepted = event.accepted
            established = true
        }
        super.handle(event)
    }
}
