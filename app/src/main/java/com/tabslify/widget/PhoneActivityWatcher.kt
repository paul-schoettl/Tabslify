package com.tabslify.widget

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log as AndroidLog
import androidx.core.content.edit
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.Config
import com.tabslify.core.objects.prvt
import io.github.jan.supabase.postgrest.from
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

object PhoneActivityWatcher {

    private const val TAG = "PhoneActivity"
    private const val PREFS = "phone_activity_prefs"
    private const val KEY_LAST_UNLOCK_MS = "last_unlock_ms"
    private const val KEY_PUSHED_MS = "pushed_ms"
    private const val KEY_LAST_PUSH = "last_push_at"
    private const val TABLE = "phone_activity"
    private const val PUSH_THROTTLE_MS = 10 * 60_000L
    private const val CUTOFF_HOUR = 6
    private const val CUTOFF_MINUTE = 30

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var receiver: BroadcastReceiver? = null

    fun start(context: Context) {
        if (!prvt()) return
        if (receiver != null) return
        val ctx = context.applicationContext
        val reg = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_USER_PRESENT) return
                sync(ctx)
            }
        }
        runCatching {
            ctx.registerReceiver(reg, IntentFilter(Intent.ACTION_USER_PRESENT), Context.RECEIVER_NOT_EXPORTED)
        }.onSuccess {
            receiver = reg
            AndroidLog.i(TAG, "unlock receiver registered")
        }.onFailure {
            Log.w(TAG, "Receiver konnte nicht registriert werden: ${it.message}")
        }
    }

    fun sync(context: Context) {
        if (!prvt()) return
        val ctx = context.applicationContext
        val last = firstUnlockSinceCutoff(ctx) ?: return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (last <= prefs.getLong(KEY_PUSHED_MS, 0L)) return
        publish(ctx, last)
    }

    private fun firstUnlockSinceCutoff(context: Context): Long? {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val start = today.atTime(CUTOFF_HOUR, CUTOFF_MINUTE).atZone(zone).toInstant().toEpochMilli()
        val end = System.currentTimeMillis()
        if (end <= start) return null

        val events = usm.queryEvents(start, end) ?: return null
        val event = UsageEvents.Event()
        var best = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.KEYGUARD_HIDDEN && event.timeStamp > best) {
                best = event.timeStamp
            }
        }
        return best.takeIf { it > 0L }
    }

    private fun publish(ctx: Context, millis: Long) {
        val iso = Instant.ofEpochMilli(millis).toString()
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit { putLong(KEY_LAST_UNLOCK_MS, millis) }

        val lastPush = prefs.getLong(KEY_LAST_PUSH, 0L)
        val throttled = System.currentTimeMillis() - lastPush < PUSH_THROTTLE_MS
        AndroidLog.i(TAG, "unlock $iso push=${!throttled}")
        if (throttled) return
        prefs.edit { putLong(KEY_LAST_PUSH, System.currentTimeMillis()) }

        scope.launch {
            runCatching {
                Config.safeCall {
                    Config.client.from(TABLE).upsert(
                        buildJsonObject {
                            put("id", "phone")
                            put("last_unlock_at", iso)
                            put("updated_at", Instant.now().toString())
                        }
                    ) { onConflict = "id" }
                }
                prefs.edit { putLong(KEY_PUSHED_MS, millis) }
                AndroidLog.i(TAG, "pushed $iso")
            }.onFailure {
                AndroidLog.w(TAG, "push failed: ${it.message}")
                Log.w(TAG, "push failed: ${it.message}")
            }
        }
    }
}
