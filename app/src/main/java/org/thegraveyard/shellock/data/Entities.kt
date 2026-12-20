package org.thegraveyard.shellock.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class Protocol(val defaultPort: Int) { SSH(22), MOSH(22), TELNET(23) }

/** What happens to an SSH or telnet session when the user leaves it. */
enum class BackgroundPolicy { ASK, KEEP, DISCONNECT }

enum class Echo { ADAPTIVE, ALWAYS, NEVER }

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
