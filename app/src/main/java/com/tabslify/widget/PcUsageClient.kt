package com.tabslify.widget

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.core.content.edit
import com.tabslify.core.functions.resolvePcSecret
import com.tabslify.core.logging.Log
import com.tabslify.core.logging.LogThrottle
import com.tabslify.quiethoursnotificationhelper.laptopIp
import com.tabslify.tabs.authenticator.TotpGenerator
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToLong

data class OneAndOneSnapshot(
    val usedGb: Double,
    val capGb: Double,
    val resetDay: Int?,
    val updatedAt: String?,
    val stale: Boolean = false
) {
    val pct: Double get() = if (capGb > 0.0) (usedGb / capGb) * 100.0 else 0.0
    val pacePct: Double? get() = OneAndOnePace.pacePercent(System.currentTimeMillis(), resetDay)
    val paceDeltaMb: Long?
        get() {
            val pace = pacePct ?: return null
            val paceGb = capGb * pace / 100.0
            return ((usedGb - paceGb) * 1024.0).roundToLong()
        }
}

object OneAndOnePace {

    fun pacePercent(nowMs: Long, resetDay: Int?): Double? {
        val day = resetDay ?: return null
        if (day !in 1..31) return null
        val calendar = java.util.Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(java.util.Calendar.DAY_OF_MONTH, 1)
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        calendar.set(java.util.Calendar.DAY_OF_MONTH, day)
        var start = calendar.timeInMillis
        if (start > nowMs) {
            calendar.add(java.util.Calendar.MONTH, -1)
            start = calendar.timeInMillis
        }
        calendar.add(java.util.Calendar.MONTH, 1)
        val end = calendar.timeInMillis
        val span = end - start
        if (span <= 0L) return null
        return ((nowMs - start).toDouble() / span * 100.0).coerceIn(0.0, 100.0)
    }
}

object PcUsageClient {

    private const val TAG = "CommandCodeWidget"
    private const val PREFS = "commandcode_usage"
    private const val KEY_PC_HOST = "pc_host"
    private const val KEY_ACCOUNTS = "accounts_cache"
    private const val KEY_LEGACY_LABEL = "accounts_legacy"
    private const val ACCOUNTS_ENDPOINT = "/commandcode/accounts"
    private const val COOKIE_ENDPOINT = "/commandcode/cookie"
    private const val ONEANDONE_ENDPOINT = "/oneandone/usage"
    private const val API_PORT = 8886
    private const val LAN_WAIT_MS = 4_000L
    private const val CELLULAR_WAIT_MS = 1_500L
    private const val LAN_POLL_MS = 150L
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val SCAN_THREADS = 64
    private const val SCAN_BUDGET_MS = 4_000L

    fun knownAccounts(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACCOUNTS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                array.optString(index).takeIf { it.isNotBlank() }
            }
        }.getOrDefault(emptyList())
    }

    fun legacyLabel(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LEGACY_LABEL, null)?.takeIf { it.isNotBlank() }
            ?: knownAccounts(context).firstOrNull().orEmpty()
    }

    fun rememberAccounts(context: Context, accounts: List<String>, legacy: String? = null) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putString(KEY_ACCOUNTS, JSONArray(accounts).toString())
            if (!legacy.isNullOrBlank()) putString(KEY_LEGACY_LABEL, legacy)
        }
    }

    fun knownHost(context: Context): String = runCatching {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PC_HOST, "").orEmpty()
    }.getOrDefault("")

    fun rememberHost(context: Context, host: String) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit { putString(KEY_PC_HOST, host) }
        }.onFailure { Log.w(TAG, "PC-Host konnte nicht gespeichert werden: ${it.message}") }
    }

    suspend fun fetchAccounts(context: Context): List<String>? {
        val cloud = CommandCodeCredentials.load(context)
        if (cloud != null && cloud.accounts.isNotEmpty()) {
            rememberAccounts(context, cloud.accounts, cloud.legacy)
            return cloud.accounts
        }
        return fetchAccountsFromPc(context)
    }

    private fun fetchAccountsFromPc(context: Context): List<String>? {
        val body = request(context, "GET", ACCOUNTS_ENDPOINT) ?: return null
        return runCatching {
            val root = JSONObject(body)
            val array = root.optJSONArray("accounts") ?: return@runCatching null
            val legacy = root.optString("legacy").takeIf { it.isNotBlank() }
            val accounts = (0 until array.length()).mapNotNull { index ->
                array.optString(index).takeIf { it.isNotBlank() }
            }
            rememberAccounts(context, accounts, legacy)
            accounts
        }.getOrNull()
    }

    suspend fun fetchCookie(context: Context, account: String, forceRefresh: Boolean = false): String? {
        val cloudCookie = CommandCodeCredentials.load(context, force = forceRefresh)?.cookie(account)
        if (!cloudCookie.isNullOrBlank() && !forceRefresh) return cloudCookie
        val pcCookie = fetchCookieFromPc(context, account)
        if (!pcCookie.isNullOrBlank()) return pcCookie
        return cloudCookie?.takeIf { it.isNotBlank() }
    }

    private fun fetchCookieFromPc(context: Context, account: String): String? {
        val endpoint = if (account.isBlank() || account == "default") {
            COOKIE_ENDPOINT
        } else {
            "$COOKIE_ENDPOINT?account=${java.net.URLEncoder.encode(account, "UTF-8")}"
        }
        val body = request(context, "POST", endpoint) ?: return null
        return runCatching {
            JSONObject(body).optString("cookie").takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    suspend fun fetchOneAndOne(context: Context): OneAndOneSnapshot? {
        directOneAndOne(context)?.let { return it }
        return fetchOneAndOneFromPc(context)
    }

    private suspend fun directOneAndOne(context: Context): OneAndOneSnapshot? {
        val credentials = OneAndOneSession.load(context) ?: return null
        return runCatching { OneAndOneApi.fetch(credentials) }
            .onSuccess {
                LogThrottle.recovered(TAG, "oneandone-direct", "1&1 direkt wieder erreichbar")
            }
            .onFailure {
                LogThrottle.warn(TAG, "oneandone-direct", "1&1 direkt fehlgeschlagen: ${it.message}")
            }
            .getOrNull()
    }

    private fun fetchOneAndOneFromPc(context: Context): OneAndOneSnapshot? {
        val body = request(context, "GET", ONEANDONE_ENDPOINT) ?: return null
        return runCatching {
            val root = JSONObject(body)
            val used = root.optDouble("usedGb", -1.0)
            val cap = root.optDouble("capGb", -1.0)
            if (used < 0.0 || cap <= 0.0) return@runCatching null
            OneAndOneSnapshot(
                usedGb = used,
                capGb = cap,
                resetDay = if (root.has("resetDay") && !root.isNull("resetDay")) root.optInt("resetDay") else null,
                updatedAt = root.optString("updatedAt").takeIf { it.isNotBlank() },
                stale = root.optBoolean("ok", true).not() || root.optBoolean("stale", false)
            )
        }.getOrNull()
    }

    private fun request(context: Context, method: String, endpoint: String): String? {
        val secret = resolvePcSecret(context)
        if (secret.isEmpty()) {
            Log.w(TAG, "Kein PC-Sync-Secret – PC-Abruf nicht möglich")
            return null
        }
        val network = lanNetwork(context)
        for (host in priorityHosts(context)) {
            val body = call(host, method, endpoint, secret, network)
            if (body != null) {
                rememberHost(context, host)
                return body
            }
        }
        val prefix = localIpv4()?.substringBeforeLast('.') ?: return null
        if (!PcLanGate.allowsScan(prefix)) return null
        val hit = scanSubnet(prefix, network)
        if (hit == null) {
            PcLanGate.noteScanFailure(prefix)
            Log.d(TAG, "Kein PC mit Port $API_PORT im Netz $prefix.0/24 gefunden")
            return null
        }
        PcLanGate.noteReachable()
        val body = call(hit, method, endpoint, secret, network)
        if (body != null) rememberHost(context, hit)
        return body
    }

    private fun call(
        host: String,
        method: String,
        endpoint: String,
        secret: String,
        network: Network?
    ): String? {
        val connection = openConnection("http://$host:$API_PORT$endpoint", network) ?: return null
        return try {
            connection.requestMethod = method
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("X-Tabslify-Totp", TotpGenerator.generateTOTP(secret))
            if (method == "POST") {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(ByteArray(0)) }
            }
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String, network: Network?): HttpURLConnection? = try {
        if (network != null) network.openConnection(URL(url)) as? HttpURLConnection
        else URL(url).openConnection() as? HttpURLConnection
    } catch (_: Exception) {
        null
    }

    @Suppress("DEPRECATION")
    private fun lanNetwork(context: Context, waitMs: Long = LAN_WAIT_MS): Network? {
        return try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val started = SystemClock.elapsedRealtime()
            var deadline = started + waitMs
            var found: Network? = null
            search@ while (true) {
                val active = manager.activeNetwork
                val activeCaps = active?.let { manager.getNetworkCapabilities(it) }
                if (active != null && activeCaps != null && isLanTransport(activeCaps)) {
                    found = active
                    break@search
                }
                val candidate = manager.allNetworks.firstOrNull { candidate ->
                    val caps = manager.getNetworkCapabilities(candidate) ?: return@firstOrNull false
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                }
                if (candidate != null) {
                    found = candidate
                    break@search
                }
                if (activeCaps != null && activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                    deadline = started + CELLULAR_WAIT_MS
                }
                if (SystemClock.elapsedRealtime() >= deadline) break@search
                SystemClock.sleep(LAN_POLL_MS)
            }
            found
        } catch (_: Exception) {
            null
        }
    }

    private fun isLanTransport(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

    private fun priorityHosts(context: Context): List<String> {
        val remembered = knownHost(context)
        val runtime = runCatching { laptopIp }.getOrNull().orEmpty()
        if (runtime.isNotBlank() && runtime != remembered) rememberHost(context, runtime)
        return listOf(remembered, runtime)
            .filter { it.isNotBlank() && it.count { char -> char == '.' } == 3 }
            .distinct()
    }

    private fun localIpv4(): String? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        val candidates = mutableListOf<Pair<String, String>>()
        while (interfaces.hasMoreElements()) {
            val candidate = interfaces.nextElement() ?: continue
            val name = candidate.name.orEmpty()
            val addresses = candidate.inetAddresses ?: continue
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address is java.net.Inet4Address && !address.isLoopbackAddress &&
                    !address.isLinkLocalAddress
                ) {
                    val host = address.hostAddress ?: continue
                    if (isPrivateIpv4(host)) candidates.add(name to host)
                }
            }
        }
        val preferred = candidates.firstOrNull { [name, _] ->
            name.startsWith("wlan") || name.startsWith("eth")
        }
        return (preferred ?: candidates.firstOrNull())?.second
    }

    private fun isPrivateIpv4(host: String): Boolean {
        val octets = host.split('.').mapNotNull { it.toIntOrNull() }
        return octets.size == 4 && when {
            octets[0] == 192 && octets[1] == 168 -> true
            octets[0] == 10 -> true
            octets[0] == 172 && octets[1] in 16..31 -> true
            else -> false
        }
    }

    private fun scanSubnet(prefix: String, network: Network?): String? {
        val pool = Executors.newFixedThreadPool(SCAN_THREADS) { runnable ->
            Thread(runnable, "cc-usage-scan").apply { isDaemon = true }
        }
        val hit = AtomicReference<String?>(null)
        try {
            val pending = CountDownLatch(254)
            for (last in 1..254) {
                val host = "$prefix.$last"
                pool.execute {
                    try {
                        if (portOpen(host, network)) hit.compareAndSet(null, host)
                    } catch (_: Exception) {
                    } finally {
                        pending.countDown()
                    }
                }
            }
            val deadline = System.currentTimeMillis() + SCAN_BUDGET_MS
            while (System.currentTimeMillis() < deadline && hit.get() == null) {
                TimeUnit.MILLISECONDS.sleep(80)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            pool.shutdownNow()
        }
        return hit.get()
    }

    private fun portOpen(host: String, network: Network?): Boolean {
        val connection = openConnection("http://$host:$API_PORT/", network) ?: return false
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 400
            connection.readTimeout = 500
            connection.doOutput = true
            connection.outputStream.use { it.write(ByteArray(0)) }
            true
        } catch (_: Exception) {
            false
        } finally {
            connection.disconnect()
        }
    }
}
