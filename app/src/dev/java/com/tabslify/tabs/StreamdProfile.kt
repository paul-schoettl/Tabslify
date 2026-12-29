package com.tabslify.tabs

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.tabslify.core.logging.Log
import com.tabslify.quiethoursnotificationhelper.LanStreamProbeResult
import com.tabslify.quiethoursnotificationhelper.lanStreamProbe
import com.tabslify.quiethoursnotificationhelper.laptopName
import com.tabslify.quiethoursnotificationhelper.resolveSyncSecret
import com.tabslify.tabs.authenticator.TotpGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds

@Serializable
data class StreamProfile(
    val name: String = "",
    val host: String = "192.168.178.72",
    val port: Int = 48500,
    val pcName: String = "",
    val mac: String = "",
    @SerialName("hoehe") val height: Int = 0,
    val codec: Int = 0,
    @SerialName("sparsam") val lowBandwidth: Boolean = false,
    val tunnel: String = ""
) {
    val displayName: String get() = name.ifBlank { host }

    val isValid: Boolean get() = host.isNotBlank() && port in 1..65535

    val effectiveTunnel: String get() = tunnel.ifBlank { STREAMD_DEFAULT_TUNNEL }
}

private val profileJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

object StreamdProfile {

    private const val PREF_FILE = "stream_profile"
    private const val KEY_LIST = "liste"
    private const val KEY_SELECTION = "auswahl"

    fun load(context: Context): List<StreamProfile> {
        val raw = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getString(KEY_LIST, null)
            ?: return listOf(StreamProfile())
        val elements = runCatching {
            profileJson.decodeFromString<List<JsonElement>>(raw)
        }.getOrNull().orEmpty()
        val list = elements.mapNotNull { element ->
            runCatching { profileJson.decodeFromJsonElement<StreamProfile>(element) }.getOrNull()
        }
        return list.ifEmpty { listOf(StreamProfile()) }
    }

    fun selection(context: Context): Int {
        val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val count = load(context).size
        return prefs.getInt(KEY_SELECTION, 0).coerceIn(0, count - 1)
    }

    fun save(context: Context, list: List<StreamProfile>, selection: Int) {
        val encoded = profileJson.encodeToString(list)
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit {
            putString(KEY_LIST, encoded)
            putInt(KEY_SELECTION, selection.coerceAtLeast(0))
        }
    }
}

enum class StreamProbeReason { OK, TIMEOUT, REFUSED, ERROR }

data class StreamProbe(val reason: StreamProbeReason) {
    val reachable: Boolean get() = reason == StreamProbeReason.OK
}

    private fun streamTcpOnce(
        context: Context,
        host: String,
        port: Int,
        pcName: String,
        timeoutMs: Int
    ): StreamProbeReason {
        return when (lanStreamProbe(context, host, port, pcName, timeoutMs)) {
            LanStreamProbeResult.OK -> StreamProbeReason.OK
            LanStreamProbeResult.TIMEOUT -> StreamProbeReason.TIMEOUT
            LanStreamProbeResult.REFUSED -> StreamProbeReason.REFUSED
            LanStreamProbeResult.ERROR -> StreamProbeReason.ERROR
        }
    }

fun streamTcpProbe(
    context: Context,
    host: String,
    port: Int,
    pcName: String,
    attempts: Int = 3,
    timeoutMs: Int = 2500,
    pauseMs: Long = 400
): StreamProbe {
    if (host.isBlank() || port !in 1..65535) return StreamProbe(StreamProbeReason.ERROR)
    var last = StreamProbeReason.TIMEOUT
    repeat(attempts.coerceAtLeast(1)) { index ->
        last = streamTcpOnce(context, host, port, pcName, timeoutMs)
        if (last == StreamProbeReason.OK) return StreamProbe(StreamProbeReason.OK)
        if (index < attempts - 1 && pauseMs > 0) Thread.sleep(pauseMs)
    }
    return StreamProbe(last)
}

fun streamVpnActive(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
    val network = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(network) ?: return false
    return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
}

@Suppress("DEPRECATION")
fun streamCellularWithoutWifi(context: Context): Boolean {
    val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        ?: return false
    val network = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(network) ?: return false
    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
    return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
}

const val WIREGUARD_PERMISSION = "com.wireguard.android.permission.CONTROL_TUNNELS"

const val STREAMD_DEFAULT_TUNNEL = "Wifi"

fun streamHasWireguardPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, WIREGUARD_PERMISSION) ==
        PackageManager.PERMISSION_GRANTED

fun streamWireGuardInstalled(context: Context): Boolean =
    context.packageManager.getLaunchIntentForPackage("com.wireguard.android") != null

suspend fun streamStartVpn(
    context: Context,
    tunnel: String,
    timeoutMs: Long = 12_000
): Boolean {
    if (streamVpnActive(context)) return true
    if (tunnel.isBlank() || !streamHasWireguardPermission(context)) return false
    if (!streamWireGuardInstalled(context)) {
        Log.w("StreamdProfile", "WireGuard ist nicht installiert, Tunnel $tunnel nicht startbar")
        return false
    }
    val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        ?: return false
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()
    val ready = CompletableDeferred<Unit>()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            ready.complete(Unit)
        }
    }
    cm.registerNetworkCallback(request, callback)
    return try {
        context.sendBroadcast(
            Intent("com.wireguard.android.action.SET_TUNNEL_UP")
                .setPackage("com.wireguard.android")
                .putExtra("tunnel", tunnel)
        )
        withTimeoutOrNull(timeoutMs.milliseconds) { ready.await() } != null
    } finally {
        runCatching { cm.unregisterNetworkCallback(callback) }.onFailure {
            Log.w("StreamdProfile", "VPN-Netzwerk-Callback konnte nicht entfernt werden: ${it.message}", it)
        }
    }
}

@SuppressLint("MissingPermission")
suspend fun streamWifiSsid(context: Context, timeoutMs: Long = 2_000): String? {
    val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        ?: return null
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .build()
    return withTimeoutOrNull(timeoutMs.milliseconds) {
        suspendCancellableCoroutine { cont ->
            val lock = Any()
            var done = false
            lateinit var callback: ConnectivityManager.NetworkCallback
            val finish: (String?) -> Unit = { ssid ->
                val first = synchronized(lock) {
                    if (done) false else {
                        done = true
                        true
                    }
                }
                if (first) {
                    runCatching { cm.unregisterNetworkCallback(callback) }.onFailure {
                        Log.w("StreamdProfile", "WLAN-Netzwerk-Callback konnte nicht entfernt werden: ${it.message}", it)
                    }
                    cont.resume(ssid)
                }
            }
            callback = object : ConnectivityManager.NetworkCallback(
                FLAG_INCLUDE_LOCATION_INFO
            ) {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val info = caps.transportInfo as? WifiInfo
                    val ssid = info?.ssid
                        ?.removeSurrounding("\"")
                        ?.takeUnless { it.isBlank() || it == WifiManager.UNKNOWN_SSID }
                    if (ssid != null) finish(ssid)
                }

                override fun onUnavailable() = finish(null)

                override fun onLost(network: Network) = finish(null)
            }
            cm.registerNetworkCallback(request, callback)
        }
    }
}

fun streamWakeOnLan(mac: String): Boolean {
    val hex = mac.filter { it.isLetterOrDigit() }
    if (hex.length != 12) return false
    val address = ByteArray(6) { i ->
        hex.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: return false
    }
    val packet = ByteArray(6 + 16 * 6)
    for (i in 0 until 6) packet[i] = 0xFF.toByte()
    for (i in 0 until 16) address.copyInto(packet, 6 + i * 6)
    return try {
        DatagramSocket().use { socket ->
            socket.broadcast = true
            for (target in listOf("255.255.255.255", "192.168.178.255")) {
                runCatching {
                    socket.send(DatagramPacket(packet, packet.size, InetAddress.getByName(target), 9))
                }.onFailure {
                    Log.w("StreamdProfile", "Wake-on-LAN an $target fehlgeschlagen: ${it.message}", it)
                }
            }
        }
        true
    } catch (_: Exception) {
        false
    }
}

fun streamTotp(context: Context, pcName: String): String? {
    val stored = context.getSharedPreferences("sync_prefs", Context.MODE_PRIVATE)
        .getString("last_laptop_name", "").orEmpty()
    val name = pcName.ifBlank { laptopName.ifBlank { stored } }
    if (name.isBlank()) return null
    val secret = resolveSyncSecret(context, name) ?: return null
    return runCatching { TotpGenerator.generateTOTP(secret) }.getOrNull()
}
