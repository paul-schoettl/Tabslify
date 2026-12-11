package com.tabslify.widget

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.net.Inet4Address
import java.net.NetworkInterface

object PcLan {

    private const val LAN_POLL_MS = 150L

    data class Target(val network: Network, val prefix: String?)

    fun resolve(context: Context, waitMs: Long = 0L): Target? {
        val network = lanNetwork(context, waitMs) ?: return null
        return Target(network, localIpv4()?.substringBeforeLast('.'))
    }

    @Suppress("DEPRECATION")
    fun lanNetwork(context: Context, waitMs: Long = 0L): Network? {
        return try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val started = SystemClock.elapsedRealtime()
            val deadline = started + waitMs
            var found: Network? = null
            search@ while (true) {
                val active = manager.activeNetwork
                val activeCaps = active?.let { manager.getNetworkCapabilities(it) }
                if (active != null && activeCaps != null && isPhysicalLan(activeCaps)) {
                    found = active
                    break@search
                }
                val physical = manager.allNetworks.firstOrNull { candidate ->
                    val caps = manager.getNetworkCapabilities(candidate) ?: return@firstOrNull false
                    isPhysicalLan(caps)
                }
                if (physical != null) {
                    found = physical
                    break@search
                }
                if (active != null && activeCaps != null &&
                    activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    found = active
                    break@search
                }
                val vpn = manager.allNetworks.firstOrNull { candidate ->
                    val caps = manager.getNetworkCapabilities(candidate) ?: return@firstOrNull false
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                }
                if (vpn != null) {
                    found = vpn
                    break@search
                }
                if (SystemClock.elapsedRealtime() >= deadline) break@search
                SystemClock.sleep(LAN_POLL_MS)
            }
            found
        } catch (_: Exception) {
            null
        }
    }

    private fun isPhysicalLan(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

    fun isLanTransport(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

    fun localIpv4(): String? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        val candidates = mutableListOf<Pair<String, String>>()
        while (interfaces.hasMoreElements()) {
            val candidate = interfaces.nextElement() ?: continue
            val name = candidate.name.orEmpty()
            val addresses = candidate.inetAddresses ?: continue
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                    val host = address.hostAddress ?: continue
                    if (isPrivateIpv4(host)) candidates.add(name to host)
                }
            }
        }
        return candidates.firstOrNull { [name, _] ->
            name.startsWith("wlan") || name.startsWith("eth")
        }?.second ?: candidates.firstOrNull { [name, _] ->
            name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("tap")
        }?.second
    }

    private fun isPrivateIpv4(host: String): Boolean {
        if (host.startsWith("192.168.") || host.startsWith("10.")) return true
        if (!host.startsWith("172.")) return false
        val second = host.split('.').getOrNull(1)?.toIntOrNull() ?: return false
        return second in 16..31
    }
}
