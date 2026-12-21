package org.thegraveyard.shellock.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkMonitorTest {
    @Test
    fun takesTheQuotesOffWifiNames() {
        assertEquals("Netgear-5G", cleanWifiName("\"Netgear-5G\""))
        assertEquals("caf\u00e9 \"Wi-Fi\"", cleanWifiName("\"caf\u00e9 \"Wi-Fi\"\""))
        // Names that are not UTF-8 come as hexadecimal digits, without quotes.
        assertEquals("0102ff", cleanWifiName("0102ff"))
        for (unknown in listOf(null, "", "\"\"", "<unknown ssid>")) assertNull(unknown, cleanWifiName(unknown))
    }

    @Test
    fun describesTheNetworkForRoutes() {
        val home = networkState(defaultCellular = false, defaultWifi = true, defaultVpn = false, wifiNames = listOf("home"))
        assertEquals(NetworkState(onWifi = true, wifiName = "home"), home)
        val hidden = networkState(defaultCellular = false, defaultWifi = true, defaultVpn = false, wifiNames = listOf(null))
        assertEquals(NetworkState(onWifi = true), hidden)
        val mobile = networkState(defaultCellular = true, defaultWifi = false, defaultVpn = false, wifiNames = emptyList())
        assertEquals(NetworkState(mobile = true), mobile)
        // A VPN is the default network itself; what is under it shows in the Wi-Fi networks.
        val vpnOnWifi = networkState(defaultCellular = false, defaultWifi = false, defaultVpn = true, wifiNames = listOf("home"))
        assertEquals(NetworkState(onWifi = true, wifiName = "home", vpn = true), vpnOnWifi)
        val vpnOnMobile = networkState(defaultCellular = false, defaultWifi = false, defaultVpn = true, wifiNames = emptyList())
        assertEquals(NetworkState(mobile = true, vpn = true), vpnOnMobile)
        assertEquals(NetworkState(), networkState(false, false, false, emptyList()))
    }
}
