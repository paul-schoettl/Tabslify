package com.tabslify.tabs.exploretab

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.tabslify.core.logging.LogThrottle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

object ExploreNetworkWatcher {

    private const val RECHECK_DEBOUNCE_MS = 15_000L

    @Volatile
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var manager: ConnectivityManager? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var recheckJob: Job? = null

    @Volatile
    private var pendingLabel: String? = null

    @Synchronized
    fun arm(context: Context) {
        if (callback != null) {
            return
        }
        val appCtx = context.applicationContext
        val cm = appCtx.getSystemService(ConnectivityManager::class.java) ?: return

        val watcher = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scheduleRecheck(appCtx, cm, network)
            }
        }

        try {
            cm.registerDefaultNetworkCallback(watcher)
            callback = watcher
            manager = cm
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun disarm() {
        val watcher = callback ?: return
        recheckJob?.cancel()
        recheckJob = null
        pendingLabel = null
        runCatching { manager?.unregisterNetworkCallback(watcher) }
            .exceptionOrNull()
            ?.let { error ->
                LogThrottle.warn(
                    "ExploreNetworkWatcher",
                    "unregister-network-callback",
                    "Netzwerk-Callback konnte nicht abgemeldet werden",
                    throwable = error
                )
            }
        callback = null
        manager = null
    }

    private fun scheduleRecheck(appCtx: Context, cm: ConnectivityManager, network: Network) {
        pendingLabel = transportLabel(cm, network)
        recheckJob?.cancel()
        recheckJob = scope.launch {
            delay(RECHECK_DEBOUNCE_MS.milliseconds)
            ExploreLocationTracker.recheck(appCtx, pendingLabel)
        }
    }

    private fun transportLabel(cm: ConnectivityManager, network: Network): String {
        val caps = cm.getNetworkCapabilities(network) ?: return "—"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "—"
        }
    }
}
