package com.tabslify.widget

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.core.content.edit
import com.tabslify.core.functions.PcCommands
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.Config
import com.tabslify.quiethoursnotificationhelper.laptopIp
import com.tabslify.quiethoursnotificationhelper.laptopName
import com.tabslify.quiethoursnotificationhelper.resolveSyncSecret
import com.tabslify.tabs.authenticator.TotpGenerator
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Columns
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

object HandyLampClient {

    private const val TAG = "LampWidget"
    private const val HOST_PREFS = "commandcode_usage"
    private const val KEY_PC_HOST = "pc_host"
    private const val STATE_PREFS = "lamp_widget"
    private const val KEY_ON = "on"
    private const val KEY_GAMING_LOOK = "gaming"
    private const val API_PORT = 8886
    private const val TOGGLE_ENDPOINT = "/api/switch/toggle?device=lampe"
    private const val STATE_ENDPOINT = "/api/switch/state?device=lampe"
    private const val TOGGLE_CONNECT_TIMEOUT_MS = 5_000
    private const val TOGGLE_READ_TIMEOUT_MS = 45_000
    private const val STATE_CONNECT_TIMEOUT_MS = 2_000
    private const val STATE_READ_TIMEOUT_MS = 4_000
    private const val SCAN_CONNECT_TIMEOUT_MS = 500
    private const val SCAN_READ_TIMEOUT_MS = 500
    private const val SCAN_THREADS = 64
    private const val SCAN_BUDGET_MS = 4_000L
    private const val LAN_WAIT_MS = 4_000L
    private const val CELLULAR_WAIT_MS = 1_500L
    private const val LAN_POLL_MS = 150L
    private const val SB_TABLE = "lamp_state"
    private const val SB_ROW_ID = "lampe"
    private const val HOSE_DEVICES = "steckdose%2Csteckdose2"
    private const val HOSE_STATE_ENDPOINT = "/api/switch/state?device=$HOSE_DEVICES"
    private const val HOSE_STATE_PREFS = "hose_widget"
    private const val HOSE_SB_TABLE = "hose_state"
    private const val HOSE_SB_ROW_ID = "steckdose,steckdose2"
    private const val KEY_HOSE_STATE = "state"
    private const val KEY_HOSE_TOGGLE_AT = "toggle_at"
    private const val HOSE_TOGGLE_COOLDOWN_MS = 3_000L
    private const val SHUTTER_STATE_PREFS = "shutter_widget"
    private const val SHUTTER_SB_TABLE = "shutter_state"
    private const val SHUTTER_STATE_ENDPOINT = "/shutters/state"
    private const val SHUTTER_OPEN_ENDPOINT = "/shutters/all/open"
    private const val SHUTTER_CLOSE_ENDPOINT = "/shutters/all/close"
    private const val SHUTTER_CONNECT_TIMEOUT_MS = 2_000
    private const val SHUTTER_READ_TIMEOUT_MS = 20_000
    private const val SHUTTER_MOVE_CONNECT_TIMEOUT_MS = 5_000
    private const val SHUTTER_MOVE_READ_TIMEOUT_MS = 20_000
    private const val KEY_SHUTTER_PERCENT = "percent"
    private const val KEY_SHUTTER_PARTNER = "partner_percent"
    private const val KEY_SHUTTER_MOVING = "moving"
    private const val KEY_SHUTTER_MOVE_AT = "move_at"
    private const val KEY_SHUTTER_CMD_AT = "last_cmd_at"
    private const val SHUTTER_MOVE_COOLDOWN_MS = 3_000L

    @Volatile
    private var authSecret: String = ""

    enum class HoseState { UNKNOWN, OFF, ON, P_ONLY, HOSE_ONLY }

    enum class HoseResult { DONE, QUEUED, IGNORED }

    enum class ShutterMove { UP, DOWN }

    enum class MoveResult { DONE, QUEUED, IGNORED }

    data class ShutterSnap(
        val percentS: Int?,
        val percentN: Int?,
        val moving: Boolean
    )

    data class LampState(val on: Boolean, val gamingLook: Boolean)

    fun cachedOn(context: Context): Boolean? {
        val prefs = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
        return if (prefs.contains(KEY_ON)) prefs.getBoolean(KEY_ON, false) else null
    }

    fun cachedGamingLook(context: Context): Boolean =
        context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_GAMING_LOOK, false)

    fun storeGamingLook(context: Context, active: Boolean) {
        context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .edit {putBoolean(KEY_GAMING_LOOK, active)}
    }

    fun applyRemoteGamingLook(context: Context, active: Boolean): Boolean {
        val previous = cachedGamingLook(context)
        storeGamingLook(context, active)
        return previous != active
    }

    fun storeOn(context: Context, on: Boolean) {
        context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .edit {putBoolean(KEY_ON, on)}
    }

    private fun storeLampState(context: Context, state: LampState) {
        storeOn(context, state.on)
        storeGamingLook(context, state.gamingLook)
    }

    fun cachedHoses(context: Context): HoseState {
        val name = context.getSharedPreferences(HOSE_STATE_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_HOSE_STATE, null) ?: return HoseState.UNKNOWN
        return runCatching { HoseState.valueOf(name) }.getOrDefault(HoseState.UNKNOWN)
    }

    private fun storeHoses(context: Context, state: HoseState) {
        if (state == HoseState.UNKNOWN) return
        context.getSharedPreferences(HOSE_STATE_PREFS, Context.MODE_PRIVATE)
            .edit {putString(KEY_HOSE_STATE, state.name)}
    }

    fun applyRemoteState(context: Context, on: Boolean): Boolean {
        val previous = cachedOn(context)
        storeOn(context, on)
        return previous != on
    }

    fun applyRemoteHoseState(context: Context, state: HoseState): Boolean {
        val previous = cachedHoses(context)
        storeHoses(context, state)
        return previous != state
    }

    fun cachedShutterSnap(context: Context): ShutterSnap? {
        val prefs = context.getSharedPreferences(SHUTTER_STATE_PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_SHUTTER_PERCENT)) return null
        val percent = prefs.getInt(KEY_SHUTTER_PERCENT, 0)
        val partner = if (prefs.contains(KEY_SHUTTER_PARTNER)) prefs.getInt(KEY_SHUTTER_PARTNER, percent) else null
        return ShutterSnap(
            percentS = percent,
            percentN = partner,
            moving = prefs.getBoolean(KEY_SHUTTER_MOVING, false)
        )
    }

    fun storeShutterSnap(context: Context, snap: ShutterSnap) {
        context.getSharedPreferences(SHUTTER_STATE_PREFS, Context.MODE_PRIVATE)
            .edit {
                putInt(KEY_SHUTTER_PERCENT, snap.percentS ?: 0)
                if (snap.percentN != null) putInt(KEY_SHUTTER_PARTNER, snap.percentN)
                else remove(KEY_SHUTTER_PARTNER)
                putBoolean(KEY_SHUTTER_MOVING, snap.moving)
            }
    }

    fun applyRemoteShutter(context: Context, id: String, percent: Int, moving: Boolean): Boolean {
        val prefs = context.getSharedPreferences(SHUTTER_STATE_PREFS, Context.MODE_PRIVATE)
        val currentS = if (prefs.contains(KEY_SHUTTER_PERCENT)) prefs.getInt(KEY_SHUTTER_PERCENT, percent) else percent
        val currentN = if (prefs.contains(KEY_SHUTTER_PARTNER)) prefs.getInt(KEY_SHUTTER_PARTNER, percent) else null
        val changed = when (id) {
            "S" -> currentS != percent
            "N" -> currentN != percent
            else -> false
        }
        val snap = when (id) {
            "S" -> ShutterSnap(percent, currentN, moving)
            "N" -> ShutterSnap(currentS, percent, moving)
            else -> return false
        }
        storeShutterSnap(context, snap)
        return changed
    }

    fun isShutterMovePending(context: Context): Boolean {
        val at = context.getSharedPreferences(SHUTTER_STATE_PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_SHUTTER_MOVE_AT, 0L)
        return at > 0L && System.currentTimeMillis() - at < 20_000L
    }

    fun markShutterMove(context: Context) {
        context.getSharedPreferences(SHUTTER_STATE_PREFS, Context.MODE_PRIVATE)
            .edit {putLong(KEY_SHUTTER_MOVE_AT, System.currentTimeMillis())}
    }

    fun clearShutterMove(context: Context) {
        context.getSharedPreferences(SHUTTER_STATE_PREFS, Context.MODE_PRIVATE)
            .edit {remove(KEY_SHUTTER_MOVE_AT)}
    }

    fun isCellularOnly(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching false
        val active = manager.activeNetwork ?: return@runCatching false
        val capabilities = manager.getNetworkCapabilities(active) ?: return@runCatching false
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }.getOrDefault(false)

    suspend fun readSupabaseState(): Boolean? {
        return runCatching {
            val result = Config.safeCall {
                Config.client
                    .from(SB_TABLE)
                    .select(columns = Columns.list("is_on")) {
                        filter { eq("id", SB_ROW_ID) }
                    }.data
            }
            val row = JSONArray(result).optJSONObject(0) ?: return@runCatching null
            if (!row.has("is_on") || row.isNull("is_on")) return@runCatching null
            row.optBoolean("is_on")
        }.getOrNull()
    }

    suspend fun readSupabaseGamingLook(): Boolean? {
        return runCatching {
            val result = Config.safeCall {
                Config.client
                    .from(SB_TABLE)
                    .select(columns = Columns.list("gaming_look")) {
                        filter { eq("id", SB_ROW_ID) }
                    }.data
            }
            val row = JSONArray(result).optJSONObject(0) ?: return@runCatching null
            if (!row.has("gaming_look") || row.isNull("gaming_look")) return@runCatching null
            row.optBoolean("gaming_look")
        }.getOrNull()
    }

    suspend fun writeSupabaseState(on: Boolean, source: String) {
        runCatching {
            Config.safeCall {
                Config.client.from(SB_TABLE).upsert(
                    buildJsonObject {
                        put("id", SB_ROW_ID)
                        put("is_on", on)
                        put("updated_at", Instant.now().toString())
                        put("updated_by", source)
                    }
                ) { onConflict = "id" }
            }
        }.onFailure {
            Log.w(TAG, "Supabase-Write fehlgeschlagen: ${it.message}")
        }
    }

    suspend fun readHoseSupabaseState(): HoseState? {
        return runCatching {
            val result = Config.safeCall {
                Config.client
                    .from(HOSE_SB_TABLE)
                    .select(columns = Columns.list("state")) {
                        filter { eq("id", HOSE_SB_ROW_ID) }
                    }.data
            }
            val row = JSONArray(result).optJSONObject(0) ?: return@runCatching null
            val name = row.optString("state")
            if (name.isBlank()) return@runCatching null
            HoseState.valueOf(name)
        }.getOrNull()
    }

    suspend fun writeHoseSupabaseState(state: HoseState, source: String) {
        if (state == HoseState.UNKNOWN) return
        runCatching {
            Config.safeCall {
                Config.client.from(HOSE_SB_TABLE).upsert(
                    buildJsonObject {
                        put("id", HOSE_SB_ROW_ID)
                        put("state", state.name)
                        put("updated_at", Instant.now().toString())
                        put("updated_by", source)
                    }
                ) { onConflict = "id" }
            }
        }.onFailure {
            Log.w(TAG, "hose_state-Write fehlgeschlagen: ${it.message}")
        }
    }

    suspend fun refreshBestEffort(context: Context): Boolean? {
        applyAuth(context)
        val network = lanNetwork(context, waitMs = 0L)
        if ((network != null || localIpv4() != null) && lanAttemptAllowed(context)) {
            for (host in priorityHosts(context)) {
                val state = getState(host, network)
                if (state != null) {
                    rememberHost(context, host)
                    storeLampState(context, state)
                    writeSupabaseState(state.on, "lan_refresh")
                    return state.on
                }
            }
            val prefix = localIpv4()?.substringBeforeLast('.')
            if (prefix != null) {
                val hit = findHost(prefix, network)
                if (hit != null) {
                    val state = getState(hit, network)
                    if (state != null) {
                        rememberHost(context, hit)
                        storeLampState(context, state)
                        writeSupabaseState(state.on, "lan_refresh")
                        return state.on
                    }
                }
            }
        }
        val remote = readSupabaseState()
        val remoteGaming = readSupabaseGamingLook()
        if (remoteGaming != null) storeGamingLook(context, remoteGaming)
        if (remote != null) {
            storeOn(context, remote)
            return remote
        }
        return cachedOn(context)
    }

    suspend fun refreshHosesBestEffort(context: Context): HoseState {
        applyAuth(context)
        val network = lanNetwork(context, waitMs = 0L)
        if ((network != null || localIpv4() != null) && lanAttemptAllowed(context)) {
            for (host in priorityHosts(context)) {
                val state = getHoseState(host, network)
                if (state != null && state != HoseState.UNKNOWN) {
                    rememberHost(context, host)
                    storeHoses(context, state)
                    writeHoseSupabaseState(state, "lan_refresh")
                    return state
                }
            }
            val prefix = localIpv4()?.substringBeforeLast('.')
            if (prefix != null) {
                val hit = findHost(prefix, network)
                if (hit != null) {
                    val state = getHoseState(hit, network)
                    if (state != null && state != HoseState.UNKNOWN) {
                        rememberHost(context, hit)
                        storeHoses(context, state)
                        writeHoseSupabaseState(state, "lan_refresh")
                        return state
                    }
                }
            }
        }
        val remote = readHoseSupabaseState()
        if (remote != null && remote != HoseState.UNKNOWN) {
            storeHoses(context, remote)
            return remote
        }
        return cachedHoses(context)
    }

    suspend fun refreshShuttersBestEffort(context: Context): ShutterSnap? {
        applyAuth(context)
        val network = lanNetwork(context, waitMs = 0L)
        if ((network != null || localIpv4() != null) && lanAttemptAllowed(context)) {
            for (host in priorityHosts(context)) {
                val snap = getShutterSnap(host, network)
                if (snap != null) {
                    rememberHost(context, host)
                    storeShutterSnap(context, snap)
                    return snap
                }
            }
            val prefix = localIpv4()?.substringBeforeLast('.')
            if (prefix != null) {
                val hit = findHost(prefix, network)
                if (hit != null) {
                    val snap = getShutterSnap(hit, network)
                    if (snap != null) {
                        rememberHost(context, hit)
                        storeShutterSnap(context, snap)
                        return snap
                    }
                }
            }
        }
        val remote = readShutterSupabase()
        if (remote != null) {
            storeShutterSnap(context, remote)
            return remote
        }
        return cachedShutterSnap(context)
    }

    fun moveShuttersBestEffort(context: Context, move: ShutterMove, source: String): MoveResult {
        val prefs = context.getSharedPreferences(SHUTTER_STATE_PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_SHUTTER_CMD_AT, 0L) < SHUTTER_MOVE_COOLDOWN_MS) {
            return MoveResult.IGNORED
        }
        prefs.edit {putLong(KEY_SHUTTER_CMD_AT, now)}
        applyAuth(context)
        val target = if (move == ShutterMove.UP) 0 else 100
        val endpoint = if (move == ShutterMove.UP) SHUTTER_OPEN_ENDPOINT else SHUTTER_CLOSE_ENDPOINT
        val network = lanNetwork(context, waitMs = 0L)
        if ((network != null || localIpv4() != null) && lanAttemptAllowed(context)) {
            for (host in priorityHosts(context)) {
                val snap = postShutterMove(host, endpoint, network)
                if (snap != null) {
                    rememberHost(context, host)
                    storeShutterSnap(context, snap)
                    return MoveResult.DONE
                }
            }
            val prefix = localIpv4()?.substringBeforeLast('.')
            if (prefix != null) {
                val hit = findHost(prefix, network)
                if (hit != null) {
                    val snap = postShutterMove(hit, endpoint, network)
                    if (snap != null) {
                        rememberHost(context, hit)
                        storeShutterSnap(context, snap)
                        return MoveResult.DONE
                    }
                }
            }
            Log.i(TAG, "Rollladen-LAN fehlgeschlagen, nutze Supabase-Fallback")
        } else {
            Log.i(TAG, "Rollladen-LAN uebersprungen: kein lokales Netz")
        }
        val guess = ShutterSnap(target, target, true)
        storeShutterSnap(context, guess)
        PcCommands.queueShutterMove(move == ShutterMove.UP, source)
        return MoveResult.QUEUED
    }

    private suspend fun readShutterSupabase(): ShutterSnap? {
        val s = readShutterRow("S")
        val n = readShutterRow("N")
        if (s == null && n == null) return null
        val moving = (s?.second ?: false) || (n?.second ?: false)
        return ShutterSnap(s?.first, n?.first, moving)
    }

    private suspend fun readShutterRow(id: String): Pair<Int, Boolean>? {
        return runCatching {
            val result = Config.safeCall {
                Config.client
                    .from(SHUTTER_SB_TABLE)
                    .select(columns = Columns.list("percent_closed", "moving", "available")) {
                        filter { eq("id", id) }
                    }.data
            }
            val row = JSONArray(result).optJSONObject(0) ?: return@runCatching null
            if (!row.has("percent_closed") || row.isNull("percent_closed")) return@runCatching null
            if (!row.optBoolean("available", true)) return@runCatching null
            row.optInt("percent_closed") to row.optBoolean("moving", false)
        }.getOrNull()
    }


    suspend fun toggleHosesBestEffort(context: Context, source: String): HoseResult {
        val cooldownPrefs = context.getSharedPreferences(HOSE_STATE_PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - cooldownPrefs.getLong(KEY_HOSE_TOGGLE_AT, 0L) < HOSE_TOGGLE_COOLDOWN_MS) {
            return HoseResult.IGNORED
        }
        cooldownPrefs.edit {putLong(KEY_HOSE_TOGGLE_AT, now)}
        applyAuth(context)
        val desiredOn = cachedHoses(context) != HoseState.ON
        val network = lanNetwork(context, waitMs = 0L)
        if ((network != null || localIpv4() != null) && lanAttemptAllowed(context)) {
            for (host in priorityHosts(context)) {
                val result = postSwitch(host, desiredOn, network)
                if (result.ok) {
                    rememberHost(context, host)
                    val state = result.state?.let { if (it) HoseState.ON else HoseState.OFF }
                        ?: getHoseState(host, network)
                        ?: if (desiredOn) HoseState.ON else HoseState.OFF
                    storeHoses(context, state)
                    writeHoseSupabaseState(state, source)
                    return HoseResult.DONE
                }
            }
            val prefix = localIpv4()?.substringBeforeLast('.')
            if (prefix != null) {
                val hit = findHost(prefix, network)
                if (hit != null) {
                    val result = postSwitch(hit, desiredOn, network)
                    if (result.ok) {
                        rememberHost(context, hit)
                        val state = result.state?.let { if (it) HoseState.ON else HoseState.OFF }
                            ?: getHoseState(hit, network)
                            ?: if (desiredOn) HoseState.ON else HoseState.OFF
                        storeHoses(context, state)
                        writeHoseSupabaseState(state, source)
                        return HoseResult.DONE
                    }
                }
            }
            Log.i(TAG, "Lichtschlauch-LAN fehlgeschlagen, nutze Supabase-Fallback")
        } else {
            Log.i(TAG, "Lichtschlauch-LAN uebersprungen: kein lokales Netz")
        }
        val guess = if (desiredOn) HoseState.ON else HoseState.OFF
        storeHoses(context, guess)
        writeHoseSupabaseState(guess, source)
        PcCommands.queueSwitchState(desiredOn, source)
        return HoseResult.QUEUED
    }

    suspend fun toggleBestEffort(context: Context, source: String): Boolean {
        applyAuth(context)
        val network = lanNetwork(context, waitMs = 0L)
        if ((network != null || localIpv4() != null) && lanAttemptAllowed(context)) {
            val desired = cachedOn(context)?.let { !it }
            for (host in priorityHosts(context)) {
                val result = postToggle(host, network = network)
                if (result.ok) {
                    rememberHost(context, host)
                    storeToggleResult(context, result, desired)
                    val on = cachedOn(context) ?: (desired ?: true)
                    writeSupabaseState(on, source)
                    return true
                }
            }
            val prefix = localIpv4()?.substringBeforeLast('.')
            if (prefix != null) {
                val hit = findHost(prefix, network)
                if (hit != null) {
                    val result = postToggle(hit, network = network)
                    if (result.ok) {
                        rememberHost(context, hit)
                        storeToggleResult(context, result, desired)
                        val on = cachedOn(context) ?: (desired ?: true)
                        writeSupabaseState(on, source)
                        return true
                    }
                }
            }
            val readBack = readLampState(context, network)
            if (readBack != null && desired != null && readBack.on == desired) {
                storeLampState(context, readBack)
                writeSupabaseState(readBack.on, source)
                return true
            }
            Log.i(TAG, "Lampen-LAN fehlgeschlagen, nutze Supabase-Fallback")
        } else {
            Log.i(TAG, "Lampen-LAN uebersprungen: kein lokales Netz")
        }
        val fallback = readSupabaseState()?.let { !it } ?: cachedOn(context)?.let { !it } ?: true
        storeOn(context, fallback)
        storeGamingLook(context, false)
        writeSupabaseState(fallback, source)
        PcCommands.queueLampState(fallback, source)
        return false
    }

    private fun storeToggleResult(context: Context, result: ToggleResult, desired: Boolean?) {
        val on = result.state ?: desired ?: !(cachedOn(context) ?: false)
        storeOn(context, on)
        storeGamingLook(context, result.gamingLook ?: false)
    }

    suspend fun reportExplicitState(context: Context, on: Boolean, source: String) {
        storeOn(context, on)
        storeGamingLook(context, false)
        writeSupabaseState(on, source)
        PcCommands.queueLampState(on, source)
    }

    fun refresh(context: Context) {
        applyAuth(context)
        val network = lanNetwork(context, waitMs = 0L)
        if (network == null && localIpv4() == null) return
        for (host in priorityHosts(context)) {
            val state = getState(host, network)
            if (state != null) {
                rememberHost(context, host)
                storeLampState(context, state)
                return
            }
        }
        val prefix = localIpv4()?.substringBeforeLast('.') ?: return
        val hit = findHost(prefix, network) ?: return
        getState(hit, network)?.let {
            rememberHost(context, hit)
            storeLampState(context, it)
        }
    }

    private fun readLampState(context: Context, network: Network?): LampState? {
        for (host in priorityHosts(context)) {
            getState(host, network)?.let { return it }
        }
        return null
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
        val remembered = runCatching {
            context.getSharedPreferences(HOST_PREFS, Context.MODE_PRIVATE).getString(KEY_PC_HOST, "")
        }.getOrNull().orEmpty()
        val runtime = runCatching { laptopIp }.getOrNull().orEmpty()
        if (runtime.isNotBlank() && runtime != remembered) rememberHost(context, runtime)
        return listOf(remembered, runtime)
            .filter { it.isNotBlank() && it.count { char -> char == '.' } == 3 }
            .distinct()
    }

    private fun rememberHost(context: Context, host: String) {
        PcLanGate.noteReachable()
        runCatching {
            val prefs = context.getSharedPreferences(HOST_PREFS, Context.MODE_PRIVATE)
            if (prefs.getString(KEY_PC_HOST, "") != host) {
                prefs.edit {putString(KEY_PC_HOST, host)}
            }
        }.onFailure { Log.w(TAG, "PC-Host konnte nicht gespeichert werden: ${it.message}") }
    }

    private fun lanAttemptAllowed(context: Context): Boolean {
        val prefix = localIpv4()?.substringBeforeLast('.') ?: return false
        return PcLanGate.allowsScan(prefix)
    }

    private fun findHost(prefix: String, network: Network?): String? {
        if (!PcLanGate.allowsScan(prefix)) return null
        val hit = scanSubnet(prefix, network)
        if (hit == null) {
            PcLanGate.noteScanFailure(prefix)
            Log.d(TAG, "Kein PC mit Port $API_PORT im Netz $prefix.0/24 gefunden")
        }
        return hit
    }

    private fun scanSubnet(prefix: String, network: Network? = null): String? {
        val pool = Executors.newFixedThreadPool(SCAN_THREADS) { runnable ->
            Thread(runnable, "lamp-host-scan").apply { isDaemon = true }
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

    private fun portOpen(host: String, network: Network? = null): Boolean {
        val connection = openConnection("http://$host:$API_PORT/", network)
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = SCAN_CONNECT_TIMEOUT_MS
            connection.readTimeout = SCAN_READ_TIMEOUT_MS
            connection.doOutput = true
            connection.outputStream.use { it.write(ByteArray(0)) }
            true
        } catch (_: Exception) {
            false
        } finally {
            connection.disconnect()
        }
    }

    private data class ToggleResult(val ok: Boolean, val state: Boolean?, val gamingLook: Boolean? = null)

    private fun postToggle(
        host: String,
        endpoint: String = TOGGLE_ENDPOINT,
        network: Network? = null
    ): ToggleResult = post(host, endpoint, network)

    private fun postSwitch(host: String, on: Boolean, network: Network? = null): ToggleResult {
        val action = if (on) "on" else "off"
        return post(host, "/api/switch/$action?device=$HOSE_DEVICES", network)
    }

    private fun post(host: String, endpoint: String, network: Network?): ToggleResult {
        val connection = openConnection("http://$host:$API_PORT$endpoint", network)
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = TOGGLE_CONNECT_TIMEOUT_MS
            connection.readTimeout = TOGGLE_READ_TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            applyTotp(connection)
            connection.outputStream.use { it.write(ByteArray(0)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "Toggle an $host abgelehnt: HTTP $code")
                return ToggleResult(false, null)
            }
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            ToggleResult(true, parseToggleState(body), parseToggleGamingLook(body))
        } catch (e: Exception) {
            Log.w(TAG, "Toggle an $host fehlgeschlagen: ${e.message}")
            ToggleResult(false, null)
        } finally {
            connection.disconnect()
        }
    }

    private fun parseToggleState(body: String): Boolean? = runCatching {
        val json = JSONObject(body)
        if (json.has("state") && !json.isNull("state")) json.optBoolean("state") else null
    }.getOrNull()

    private fun parseToggleGamingLook(body: String): Boolean? = runCatching {
        val json = JSONObject(body)
        if (json.has("gaming_look") && !json.isNull("gaming_look")) json.optBoolean("gaming_look") else null
    }.getOrNull()

    private fun getState(
        host: String,
        network: Network? = null,
        endpoint: String = STATE_ENDPOINT
    ): LampState? {
        val connection = openConnection("http://$host:$API_PORT$endpoint", network)
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = STATE_CONNECT_TIMEOUT_MS
            connection.readTimeout = STATE_READ_TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/json")
            applyTotp(connection)
            if (connection.responseCode !in 200..299) return null
            parseStateBody(connection.inputStream.bufferedReader().use { it.readText() })
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun parseStateBody(body: String): LampState? = runCatching {
        val json = JSONObject(body)
        val devices = json.optJSONArray("devices") ?: return null
        var on: Boolean? = null
        for (index in 0 until devices.length()) {
            val device = devices.optJSONObject(index) ?: continue
            if (device.has("state") && !device.isNull("state")) {
                on = device.optBoolean("state")
                break
            }
        }
        if (on == null) return null
        LampState(on, json.optBoolean("gaming_look", false))
    }.getOrNull()

    private fun getHoseState(host: String, network: Network? = null): HoseState? {
        val connection = openConnection("http://$host:$API_PORT$HOSE_STATE_ENDPOINT", network)
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = STATE_CONNECT_TIMEOUT_MS
            connection.readTimeout = STATE_READ_TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/json")
            applyTotp(connection)
            if (connection.responseCode !in 200..299) return null
            parseHoseStateBody(connection.inputStream.bufferedReader().use { it.readText() })
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun getShutterSnap(host: String, network: Network? = null): ShutterSnap? {
        val connection = openConnection("http://$host:$API_PORT$SHUTTER_STATE_ENDPOINT", network)
        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = SHUTTER_CONNECT_TIMEOUT_MS
            connection.readTimeout = SHUTTER_READ_TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/json")
            applyTotp(connection)
            if (connection.responseCode !in 200..299) return null
            parseShutterBody(connection.inputStream.bufferedReader().use { it.readText() })
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun postShutterMove(host: String, endpoint: String, network: Network? = null): ShutterSnap? {
        val connection = openConnection("http://$host:$API_PORT$endpoint", network)
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = SHUTTER_MOVE_CONNECT_TIMEOUT_MS
            connection.readTimeout = SHUTTER_MOVE_READ_TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            applyTotp(connection)
            connection.outputStream.use { it.write(ByteArray(0)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "Rollladen an $host abgelehnt: HTTP $code")
                return null
            }
            parseShutterBody(connection.inputStream.bufferedReader().use { it.readText() })
        } catch (e: Exception) {
            Log.w(TAG, "Rollladen an $host fehlgeschlagen: ${e.message}")
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun parseShutterBody(body: String): ShutterSnap? = runCatching {
        val json = JSONObject(body)
        val entries = json.optJSONArray("shutters") ?: return@runCatching null
        var percentS: Int? = null
        var percentN: Int? = null
        var moving = json.optBoolean("moving", false)
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index) ?: continue
            if (!entry.has("percent_closed") || entry.isNull("percent_closed")) continue
            val percent = entry.optInt("percent_closed", 0)
            when (entry.optString("id")) {
                "S" -> percentS = percent
                "N" -> percentN = percent
            }
            if (entry.optBoolean("moving", false)) moving = true
        }
        if (percentS == null && percentN == null) return@runCatching null
        ShutterSnap(percentS, percentN, moving)
    }.getOrNull()

    private fun openConnection(url: String, network: Network?): HttpURLConnection {
        val connection = if (network != null) {
            network.openConnection(URL(url))
        } else {
            URL(url).openConnection()
        }
        return connection as HttpURLConnection
    }

    private fun parseHoseStateBody(body: String): HoseState = runCatching {
        val devices = JSONObject(body).optJSONArray("devices") ?: return@runCatching HoseState.UNKNOWN
        var p: Boolean? = null
        var h: Boolean? = null
        for (index in 0 until devices.length()) {
            val device = devices.optJSONObject(index) ?: continue
            if (!device.has("state") || device.isNull("state")) continue
            when (device.optString("id")) {
                "steckdose" -> p = device.optBoolean("state")
                "steckdose2" -> h = device.optBoolean("state")
            }
        }
        when (p) {
            true if h == true -> HoseState.ON
            false if h == false -> HoseState.OFF
            true if h == false -> HoseState.P_ONLY
            false if h == true -> HoseState.HOSE_ONLY
            else -> HoseState.UNKNOWN
        }
    }.getOrDefault(HoseState.UNKNOWN)

    private fun resolveSecret(context: Context): String {
        val secrets = context.getSharedPreferences("pc_secrets", Context.MODE_PRIVATE)
        val registered = context.getSharedPreferences("registered_pcs", Context.MODE_PRIVATE)
        val names = linkedSetOf<String>()
        if (laptopName.isNotBlank()) names.add(laptopName)
        names.addAll(registered.all.keys)
        names.addAll(secrets.all.keys)
        for (name in names) {
            resolveSyncSecret(context, name)?.let { if (it.isNotBlank()) return it }
        }
        return ""
    }

    private fun applyAuth(context: Context) {
        authSecret = resolveSecret(context)
    }

    private fun applyTotp(connection: HttpURLConnection) {
        val secret = authSecret
        if (secret.isNotBlank()) {
            connection.setRequestProperty("X-Tabslify-Totp", TotpGenerator.generateTOTP(secret))
        }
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
                if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                    val host = address.hostAddress ?: continue
                    if (isPrivateIpv4(host)) candidates.add(name to host)
                }
            }
        }
        return candidates.firstOrNull { [name, _] ->
            name.startsWith("wlan") || name.startsWith("eth")
        }?.second ?: candidates.firstOrNull()?.second
    }

    private fun isPrivateIpv4(host: String): Boolean {
        if (host.startsWith("192.168.") || host.startsWith("10.")) return true
        if (!host.startsWith("172.")) return false
        val second = host.split('.').getOrNull(1)?.toIntOrNull() ?: return false
        return second in 16..31
    }
}
