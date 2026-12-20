package org.thegraveyard.shellock.session

import org.thegraveyard.shellock.core.Credentials
import org.thegraveyard.shellock.data.Connection
import org.thegraveyard.shellock.data.Identity
import org.thegraveyard.shellock.data.Protocol
import org.thegraveyard.shellock.data.ShellockDatabase
import org.thegraveyard.shellock.data.SshKey
import org.thegraveyard.shellock.vault.Sealer
import org.thegraveyard.shellock.vault.Secret
import org.thegraveyard.shellock.vault.Vault

private class SealedSecret(val kind: Secret, val data: ByteArray, val alwaysAsk: Boolean)

/**
 * The login that applies to a connection. Each field comes from the connection itself, else
 * from its identity. What is still missing is asked for while connecting.
 */
class Login private constructor(
    val username: String?,
    private val password: SealedSecret?,
    private val privateKey: SealedSecret?,
    /** Show the unlock prompt even if the vault is open. */
    val alwaysAsk: Boolean,
) {
    val hasPassword get() = password != null
    val hasKey get() = privateKey != null

    suspend fun open(vault: Vault): Credentials {
        val opened = mutableMapOf<Secret, ByteArray>()
        val secrets = listOfNotNull(password, privateKey)
        fun open(sealer: Sealer, alwaysAsk: Boolean) = secrets
            .filter { it.alwaysAsk == alwaysAsk }
            .forEach { opened[it.kind] = sealer.open(it.kind, it.data) }
        if (alwaysAsk) vault.accessAskingAlways { open(it, true) }
        if (secrets.any { !it.alwaysAsk }) vault.access { open(it, false) }
        return Credentials(username, opened[Secret.PASSWORD], opened[Secret.PRIVATE_KEY])
    }

    companion object {
        /** @param key the one [keyId] returns for the same connection and identity. */
        fun of(connection: Connection, identity: Identity?, key: SshKey?): Login {
            val username = connection.username ?: identity?.username
            // Telnet sends the password unencrypted, so only if that was explicitly chosen.
            if (connection.protocol == Protocol.TELNET && !connection.telnetAutoLogin) {
                return Login(username, null, null, false)
            }
            val password = connection.password?.let { SealedSecret(Secret.PASSWORD, it, false) }
                ?: identity?.password?.let { SealedSecret(Secret.PASSWORD, it, identity.alwaysAsk) }
            val privateKey = key?.takeIf { connection.protocol != Protocol.TELNET }
                ?.let { SealedSecret(Secret.PRIVATE_KEY, it.privateKey, it.alwaysAsk) }
            val usesIdentity = connection.password == null && identity?.password != null ||
                privateKey != null && connection.keyId == null
            val alwaysAsk = identity?.alwaysAsk == true && usesIdentity ||
                password?.alwaysAsk == true || privateKey?.alwaysAsk == true
            return Login(username, password, privateKey, alwaysAsk)
        }

        fun keyId(connection: Connection, identity: Identity?) = connection.keyId ?: identity?.keyId
    }
}

fun Credentials.wipe() {
    password?.fill(0)
    privateKey?.fill(0)
}

suspend fun ShellockDatabase.loginFor(connection: Connection): Login {
    val identity = connection.identityId?.let { identities().get(it) }
    val key = Login.keyId(connection, identity)?.let { keys().get(it) }
    return Login.of(connection, identity, key)
}
