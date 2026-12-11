package com.tabslify.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import java.time.LocalDateTime

object PhoneActivityWatcher {

    private const val TAG = "PhoneActivity"
    private const val PREFS = "phone_activity_prefs"
    private const val KEY_LAST_UNLOCK = "last_unlock_at"
    private const val KEY_LAST_PUSH = "last_push_at"
    private const val TABLE = "phone_activity"
    private const val WINDOW_START_MIN = 4 * 60
    private const val WINDOW_END_MIN = 9 * 60
    private const val PUSH_THROTTLE_MS = 10 * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var receiver: BroadcastReceiver? = null

    fun start(context: Context) {
        if (!prvt()) return
        if (receiver != null) return
        val ctx = context.applicationContext
        val reg = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_USER_PRESENT) return
                record(ctx)
            }
        }
        runCatching {
            ctx.registerReceiver(reg, IntentFilter(Intent.ACTION_USER_PRESENT), Context.RECEIVER_NOT_EXPORTED)
        }.onSuccess {
            receiver = reg
        }.onFailure {
            Log.w(TAG, "Receiver konnte nicht registriert werden: ${it.message}")
        }
    }

    private fun record(ctx: Context) {
        val now = LocalDateTime.now()
        val minutes = now.hour * 60 + now.minute
        if (minutes < WINDOW_START_MIN || minutes > WINDOW_END_MIN) return

        val iso = Instant.now().toString()
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit { putString(KEY_LAST_UNLOCK, iso) }

        val lastPush = prefs.getLong(KEY_LAST_PUSH, 0L)
        if (System.currentTimeMillis() - lastPush < PUSH_THROTTLE_MS) return
        prefs.edit { putLong(KEY_LAST_PUSH, System.currentTimeMillis()) }

        scope.launch {
            runCatching {
                Config.safeCall {
                    Config.client.from(TABLE).upsert(
                        buildJsonObject {
                            put("id", "phone")
                            put("last_unlock_at", iso)
                            put("updated_at", iso)
                        }
                    ) { onConflict = "id" }
                }
            }.onFailure {
                Log.w(TAG, "Push fehlgeschlagen: ${it.message}")
            }
        }
    }
}
