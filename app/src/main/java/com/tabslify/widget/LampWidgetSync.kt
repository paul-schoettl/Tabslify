package com.tabslify.widget

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.Config
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.postgresChangeFlow
import io.github.jan.supabase.realtime.realtime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.json.JSONObject

object LampWidgetSync {

    private const val TAG = "LampWidget"
    private const val CHANNEL_NAME = "lamp_state_widget"
    private const val NETWORK_DEBOUNCE_MS = 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val realtimeLock = Any()

    @Volatile
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var realtimeJob: Job? = null

    @Volatile
    private var realtimeChannel: RealtimeChannel? = null

    @Volatile
    private var teardownJob: Job? = null

    @Volatile
    private var lastNetworkRefreshAt = 0L

    @Volatile
    private var lastValidated: Boolean? = null

    fun updateIcon(context: Context) {
        CommandCodeWidgetRenderer.pushCurrent(context.applicationContext)
    }

    fun requestRefresh(context: Context) {
        CommandCodeWidgetRefreshWorker.enqueueUnique(context.applicationContext)
    }

    fun reportOff(context: Context, source: String) {
        val app = context.applicationContext
        scope.launch {
            runCatching { HandyLampClient.reportExplicitState(app, false, source) }
                .onFailure { Log.w(TAG, "Lampenstatus konnte nicht gemeldet werden: ${it.message}") }
            updateIcon(app)
        }
    }

    fun reportHosesOff(context: Context, source: String) {
        val app = context.applicationContext
        scope.launch {
            runCatching { HandyLampClient.reportHosesOff(app, source) }
                .onFailure { Log.w(TAG, "Lichtschlauch-Status konnte nicht gemeldet werden: ${it.message}") }
            updateIcon(app)
        }
    }

    fun start(appContext: Context) {
        startNetworkObserver(appContext.applicationContext)
        startRealtime(appContext.applicationContext)
    }

    fun stop(appContext: Context) {
        runCatching {
            networkCallback?.let { callback ->
                val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                manager?.unregisterNetworkCallback(callback)
            }
        }.onFailure { Log.w(TAG, "Netzwerk-Observer konnte nicht beendet werden: ${it.message}") }
        networkCallback = null
        realtimeJob?.cancel()
        realtimeJob = null
        teardownRealtime()
    }

    private fun teardownRealtime() {
        val channel = synchronized(realtimeLock) {
            val current = realtimeChannel
            realtimeChannel = null
            current
        } ?: return
        teardownJob = scope.launch {
            try {
                Config.client.realtime.removeChannel(channel)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Realtime-Kanal konnte nicht entfernt werden: ${e.message}")
            }
        }
    }

    private fun startNetworkObserver(appContext: Context) {
        if (networkCallback != null) return
        val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onNetworkChanged(appContext)
            }

            override fun onLost(network: Network) {
                onNetworkChanged(appContext)
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (validated == lastValidated) return
                lastValidated = validated
                onNetworkChanged(appContext)
            }
        }
        runCatching { manager.registerNetworkCallback(NetworkRequest.Builder().build(), callback) }
            .onSuccess { networkCallback = callback }
            .onFailure { Log.w(TAG, "Netzwerk-Observer startet nicht: ${it.message}") }
    }

    private fun onNetworkChanged(appContext: Context) {
        val now = System.currentTimeMillis()
        if (now - lastNetworkRefreshAt < NETWORK_DEBOUNCE_MS) return
        lastNetworkRefreshAt = now
        requestRefresh(appContext)
    }

    private fun startRealtime(appContext: Context) {
        synchronized(realtimeLock) {
            if (realtimeJob != null || realtimeChannel != null) return
            realtimeJob = scope.launch {
                try {
                    teardownJob?.join()
                    val channel = Config.client.channel(CHANNEL_NAME)
                    synchronized(realtimeLock) { realtimeChannel = channel }
                    channel.postgresChangeFlow<PostgresAction.Update>(schema = "public") {
                        table = "lamp_state"
                    }.onEach { change ->
                        applyRecord(appContext, change.record.toString())
                    }.launchIn(this)
                    channel.postgresChangeFlow<PostgresAction.Insert>(schema = "public") {
                        table = "lamp_state"
                    }.onEach { change ->
                        applyRecord(appContext, change.record.toString())
                    }.launchIn(this)
                    channel.postgresChangeFlow<PostgresAction.Update>(schema = "public") {
                        table = "hose_state"
                    }.onEach { change ->
                        applyHoseRecord(appContext, change.record.toString())
                    }.launchIn(this)
                    channel.postgresChangeFlow<PostgresAction.Insert>(schema = "public") {
                        table = "hose_state"
                    }.onEach { change ->
                        applyHoseRecord(appContext, change.record.toString())
                    }.launchIn(this)
                    channel.postgresChangeFlow<PostgresAction.Update>(schema = "public") {
                        table = "shutter_state"
                    }.onEach { change ->
                        applyShutterRecord(appContext, change.record.toString())
                    }.launchIn(this)
                    channel.postgresChangeFlow<PostgresAction.Insert>(schema = "public") {
                        table = "shutter_state"
                    }.onEach { change ->
                        applyShutterRecord(appContext, change.record.toString())
                    }.launchIn(this)
                    channel.subscribe(blockUntilSubscribed = true)
                    Log.i(TAG, "Lampen-Realtime aktiv")
                } catch (e: CancellationException) {
                    teardownRealtime()
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Lampen-Realtime startet nicht: ${e.message}")
                    synchronized(realtimeLock) { realtimeJob = null }
                    teardownRealtime()
                }
            }
        }
    }

    private fun applyRecord(appContext: Context, record: String) {
        val json = runCatching { JSONObject(record) }.getOrNull() ?: return
        if (json.has("is_on") && !json.isNull("is_on")) {
            val on = json.optBoolean("is_on")
            if (HandyLampClient.applyRemoteState(appContext, on)) updateIcon(appContext)
        }
        if (json.has("gaming_look") && !json.isNull("gaming_look")) {
            val gaming = json.optBoolean("gaming_look")
            if (HandyLampClient.applyRemoteGamingLook(appContext, gaming)) updateIcon(appContext)
        }
    }

    private fun applyHoseRecord(appContext: Context, record: String) {
        val state = runCatching {
            val json = JSONObject(record)
            val name = json.optString("state")
            if (name.isBlank()) null else HandyLampClient.HoseState.valueOf(name)
        }.getOrNull() ?: return
        val changed = HandyLampClient.applyRemoteHoseState(appContext, state)
        if (changed) updateIcon(appContext)
    }

    private fun applyShutterRecord(appContext: Context, record: String) {
        val json = runCatching { JSONObject(record) }.getOrNull() ?: return
        val id = json.optString("id")
        if (id.isBlank() || json.isNull("percent_closed")) return
        val percent = json.optInt("percent_closed")
        val moving = json.optBoolean("moving", false)
        val changed = HandyLampClient.applyRemoteShutter(appContext, id, percent, moving)
        if (changed) updateIcon(appContext)
    }
}
