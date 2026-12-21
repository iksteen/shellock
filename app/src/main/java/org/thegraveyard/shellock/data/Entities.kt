package org.thegraveyard.shellock.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class Protocol(val defaultPort: Int) { SSH(22), MOSH(22), TELNET(23) }

/** What happens to an SSH or telnet session when the user leaves it. */
enum class BackgroundPolicy { ASK, KEEP, DISCONNECT }

enum class Echo { ADAPTIVE, ALWAYS, NEVER }

/** Where `mosh-server` listens. [AUTOMATIC]: everywhere if the connection has routes for other networks. */
enum class MoshListen { AUTOMATIC, SSH_ADDRESS, ALL_ADDRESSES }

/**
 * A private key. [privateKey] is sealed by the vault; everything else is public.
 */
@Entity(tableName = "ssh_key")
class SshKey(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val algorithm: String,
    val bits: Int?,
    /** Base64 of the key alone, without its algorithm and name. */
    val publicKey: String,
    val fingerprint: String,
    /** Sealed under the key that needs authentication for every use. */
    val alwaysAsk: Boolean,
    val privateKey: ByteArray,
) {
    /** The line for `authorized_keys`. */
    fun publicLine(name: String = this.name) = "$algorithm $publicKey ${keyComment(name)}".trimEnd()
}

/** A key's name as it goes outside the app, where it has to stay on one line. */
fun keyComment(name: String) = name.replace(Regex("\\p{Cntrl}+"), " ").trim()

@Entity(
    tableName = "identity",
    foreignKeys = [
        ForeignKey(SshKey::class, ["id"], ["keyId"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index("keyId")],
)
class Identity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val username: String?,
    /** Sealed by the vault. */
    val password: ByteArray?,
    val keyId: Long?,
    val alwaysAsk: Boolean,
)

@Entity(
    tableName = "connection",
    foreignKeys = [
        ForeignKey(Identity::class, ["id"], ["identityId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(SshKey::class, ["id"], ["keyId"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index("identityId"), Index("keyId")],
)
data class Connection(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String = "",
    val protocol: Protocol = Protocol.SSH,
    val host: String = "",
    val port: Int = Protocol.SSH.defaultPort,
    val identityId: Long? = null,
    /** These three take precedence over the identity. */
    val username: String? = null,
    /** Sealed by the vault. */
    val password: ByteArray? = null,
    val keyId: Long? = null,
    /** The global default applies if null. */
    val backgroundPolicy: BackgroundPolicy? = null,
    val moshServer: String? = null,
    val moshPorts: String? = null,
    val moshEcho: Echo = Echo.ADAPTIVE,
    val moshListen: MoshListen = MoshListen.AUTOMATIC,
    /** Hours without contact after which `mosh-server` ends. What the server has set applies if null. */
    val moshTimeout: Int? = null,
    /** Runs instead of the login shell. */
    val moshCommand: String? = null,
    val telnetAutoLogin: Boolean = false,
    /** Whether programs on the server may set the clipboard. The global default applies if null. */
    val remoteCopy: Boolean? = null,
) {
    val title get() = name.ifBlank { address }

    val address: String
        get() {
            val bracketed = if (':' in host) "[$host]" else host
            return if (port == protocol.defaultPort) host else "$bracketed:$port"
        }

    // Arrays compare by reference; a connection is only ever compared to itself.
    override fun equals(other: Any?) = this === other

    override fun hashCode() = id.hashCode()
}

/**
 * Another way to reach a connection's server, on certain networks. The connection's own host and
 * port are the route for all other networks, "Anywhere else"; routes are tried before it, in order.
 */
@Entity(
    tableName = "route",
    foreignKeys = [ForeignKey(Connection::class, ["id"], ["connectionId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("connectionId")],
)
data class Route(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val connectionId: Long = 0,
    val position: Int = 0,
    val name: String = "",
    val host: String = "",
    val port: Int = Protocol.SSH.defaultPort,
    /** Names of Wi-Fi networks (SSIDs), one per line. */
    val wifiNames: String = "",
    val mobile: Boolean = false,
    /** Any VPN: Android does not tell apps which one. */
    val vpn: Boolean = false,
) {
    val wifi get() = wifiNames.lines().filter { it.isNotEmpty() }

    fun withWifi(names: List<String>) = copy(wifiNames = names.filter { it.isNotEmpty() }.distinct().joinToString("\n"))
}

enum class HopKind { SSH, SOCKS5, HTTP }

/**
 * A jump host or proxy on the way to a connection's server, in [position] order from the phone.
 * [routeId] null: on the connection's own route.
 *
 * An SSH hop is either another saved connection, [savedConnectionId], or a host of its own with
 * its own login. A proxy has a host and an optional login of [username] and [password].
 */
@Entity(
    tableName = "hop",
    foreignKeys = [
        ForeignKey(Connection::class, ["id"], ["connectionId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Route::class, ["id"], ["routeId"], onDelete = ForeignKey.CASCADE),
        // A hop that lost its connection refuses to connect, rather than silently being left out.
        ForeignKey(Connection::class, ["id"], ["savedConnectionId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(Identity::class, ["id"], ["identityId"], onDelete = ForeignKey.SET_NULL),
        ForeignKey(SshKey::class, ["id"], ["keyId"], onDelete = ForeignKey.SET_NULL),
    ],
    indices = [Index("connectionId"), Index("routeId"), Index("savedConnectionId"), Index("identityId"), Index("keyId")],
)
class RouteHop(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val connectionId: Long = 0,
    val routeId: Long? = null,
    val position: Int = 0,
    val kind: HopKind = HopKind.SSH,
    val savedConnectionId: Long? = null,
    val host: String = "",
    val port: Int = Protocol.SSH.defaultPort,
    val identityId: Long? = null,
    val username: String? = null,
    /** Sealed by the vault. */
    val password: ByteArray? = null,
    val keyId: Long? = null,
) {
    val usesSavedConnection get() = kind == HopKind.SSH && savedConnectionId != null

    fun copy(
        id: Long = this.id,
        connectionId: Long = this.connectionId,
        routeId: Long? = this.routeId,
        position: Int = this.position,
        kind: HopKind = this.kind,
        savedConnectionId: Long? = this.savedConnectionId,
        host: String = this.host,
        port: Int = this.port,
        identityId: Long? = this.identityId,
        username: String? = this.username,
        password: ByteArray? = this.password,
        keyId: Long? = this.keyId,
    ) = RouteHop(id, connectionId, routeId, position, kind, savedConnectionId, host, port, identityId, username, password, keyId)
}

/** A route with its hops, in order. */
data class RouteWithHops(val route: Route, val hops: List<RouteHop>)

/** How a connection reaches its server: hops on its own route, and the routes tried before it. */
data class Routing(val hops: List<RouteHop> = emptyList(), val routes: List<RouteWithHops> = emptyList()) {
    val isDirect get() = hops.isEmpty() && routes.isEmpty()
}

@Entity(tableName = "snippet")
data class Snippet(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val text: String,
    /** Press Enter after the text. */
    val enter: Boolean = true,
) {
    /** The text as typed on a keyboard: terminals expect carriage returns. */
    val typed get() = text.replace("\r\n", "\n").replace('\n', '\r') + if (enter) "\r" else ""
}

/** A snippet that runs when a connection is made. */
@Entity(
    tableName = "startup_snippet",
    primaryKeys = ["connectionId", "position"],
    foreignKeys = [
        ForeignKey(Connection::class, ["id"], ["connectionId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(Snippet::class, ["id"], ["snippetId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("snippetId")],
)
data class StartupSnippet(val connectionId: Long, val position: Int, val snippetId: Long)

@Entity(tableName = "known_host", primaryKeys = ["host", "port", "algorithm"])
data class KnownHost(
    val host: String,
    val port: Int,
    val algorithm: String,
    val publicKey: String,
    val fingerprint: String,
)

/** A vault data key, encrypted by a key inside the Android Keystore. */
@Entity(tableName = "vault_key")
class VaultKey(@PrimaryKey val name: String, val sealed: ByteArray)
