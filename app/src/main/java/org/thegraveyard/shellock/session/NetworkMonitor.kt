package org.thegraveyard.shellock.session

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Follows the network the device is on: to choose routes, and to let mosh move to a new network.
 *
 * Android only tells apps the name of a Wi-Fi network if they have precise location access and
 * location is turned on. Without them, routes for Wi-Fi names do not match.
 */
class NetworkMonitor(private val context: Context, private val onDefaultNetworkChanged: () -> Unit) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(NetworkState())
    val state: StateFlow<NetworkState> = _state.asStateFlow()

    private val lock = Any()
    private var defaultNetwork: Network? = null
    private var defaultCapabilities: NetworkCapabilities? = null

    /** The Wi-Fi networks that are up, with their names where Android tells them. */
    private val wifi = mutableMapOf<Network, String?>()
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    init {
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val changed = synchronized(lock) {
                    val changed = defaultNetwork != null && defaultNetwork != network
                    defaultNetwork = network
                    defaultCapabilities = capabilities
                    changed
                }
                update()
                if (changed) onDefaultNetworkChanged()
            }

            override fun onLost(network: Network) {
                synchronized(lock) {
                    if (defaultNetwork != network) return
                    defaultCapabilities = null
                }
                update()
            }
        })
        watchWifi()
    }

    val hasLocationAccess get() =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Why the name of the current Wi-Fi network is unknown, if it is. */
    val wifiNameProblem: String?
        get() {
            val current = state.value
            if (!current.onWifi || current.wifiName != null) return null
            val location = context.getSystemService(LocationManager::class.java)
            return when {
                !hasLocationAccess -> "Shellock has no access to precise location, so Android does not tell it the Wi-Fi name"
                location?.isLocationEnabled == false -> "Location is turned off, so Android does not tell Shellock the Wi-Fi name"
                else -> "Android does not tell Shellock the Wi-Fi name"
            }
        }

    /** Call after location access was granted: Android decides what callbacks get when they are registered. */
    fun refresh() {
        wifiCallback?.let(manager::unregisterNetworkCallback)
        synchronized(lock) { wifi.clear() }
        watchWifi()
    }

    private fun watchWifi() {
        val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                    wifiChanged(network, wifiName(capabilities.transportInfo as? WifiInfo))

                override fun onLost(network: Network) = wifiLost(network)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                @Suppress("DEPRECATION") // The only way before Android 12.
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                    wifiChanged(network, wifiName(context.getSystemService(WifiManager::class.java)?.connectionInfo))

                override fun onLost(network: Network) = wifiLost(network)
            }
        }
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        manager.registerNetworkCallback(request, callback)
        wifiCallback = callback
    }

    private fun wifiChanged(network: Network, name: String?) {
        synchronized(lock) { wifi[network] = name }
        update()
    }

    private fun wifiLost(network: Network) {
        synchronized(lock) { wifi.remove(network) }
        update()
    }

    private fun update() {
        _state.value = synchronized(lock) {
            val capabilities = defaultCapabilities
            networkState(
                defaultCellular = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true,
                defaultWifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
                defaultVpn = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
                wifiNames = wifi.values.toList(),
            )
        }
    }
}

/** A network's name as Android gives it, or null if it is not told. */
@Suppress("DEPRECATION") // getSSID is not deprecated, but the property for it is in some SDKs.
fun wifiName(info: WifiInfo?): String? = cleanWifiName(info?.ssid)

fun cleanWifiName(ssid: String?): String? = when {
    ssid == null || ssid == WifiManager.UNKNOWN_SSID || ssid.isEmpty() -> null
    // Names that are valid UTF-8 come in quotes; others as hexadecimal digits.
    ssid.length >= 2 && ssid.startsWith('"') && ssid.endsWith('"') -> ssid.substring(1, ssid.length - 1).ifEmpty { null }
    else -> ssid
}

/**
 * What routes see of the network. With a VPN, the default network is the VPN's: then the device
 * counts as on mobile data unless a Wi-Fi network is up.
 */
fun networkState(defaultCellular: Boolean, defaultWifi: Boolean, defaultVpn: Boolean, wifiNames: List<String?>): NetworkState {
    val onWifi = wifiNames.isNotEmpty() || defaultWifi
    return NetworkState(
        onWifi = onWifi,
        wifiName = wifiNames.firstNotNullOfOrNull { it },
        mobile = !onWifi && (defaultCellular || defaultVpn),
        vpn = defaultVpn,
    )
}
