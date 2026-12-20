package org.thegraveyard.shellock.session

import android.Manifest
import android.annotation.SuppressLint
import android.os.Build
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** From Android 17, local addresses can only be reached with a runtime permission. */
object LocalNetwork {
    @SuppressLint("InlinedApi") // Only a name, and only used where it exists: see isRestricted.
    const val PERMISSION = Manifest.permission.ACCESS_LOCAL_NETWORK
    val isRestricted get() = Build.VERSION.SDK_INT >= 37

    suspend fun contains(host: String): Boolean {
        // Looking these up already takes the permission.
        if (host.trimEnd('.').endsWith(".local", ignoreCase = true)) return true
        return withContext(Dispatchers.IO) {
            try {
                InetAddress.getAllByName(host).any(::isLocal)
            } catch (_: UnknownHostException) {
                // A bare name is most likely known only to the local network.
                '.' !in host && ':' !in host
            }
        }
    }

    fun isLocal(address: InetAddress): Boolean = when {
        address.isLoopbackAddress -> false
        address.isSiteLocalAddress || address.isLinkLocalAddress -> true
        // Carrier-grade NAT, 100.64.0.0/10
        address is Inet4Address -> address.address.let { it[0].toInt() == 100 && (it[1].toInt() and 0xc0) == 64 }
        // Unique local addresses, fc00::/7
        address is Inet6Address -> (address.address[0].toInt() and 0xfe) == 0xfc
        else -> false
    }
}
