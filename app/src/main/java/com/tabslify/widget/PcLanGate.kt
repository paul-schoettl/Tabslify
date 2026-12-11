package com.tabslify.widget

import android.content.Context
import androidx.core.content.edit

object PcLanGate {

    private const val PREFS = "pc_lan_gate"
    private const val KEY_PREFIX = "failed_prefix"
    private const val KEY_AT = "failed_at"
    private const val KEY_STRIKES = "strikes"
    private const val BASE_BACKOFF_MS = 10 * 60_000L
    private const val MAX_BACKOFF_MS = 30 * 60_000L

    @Volatile
    private var loaded = false

    @Volatile
    private var failedPrefix = ""

    @Volatile
    private var failedAt = 0L

    @Volatile
    private var strikes = 0

    fun allowsScan(context: Context, prefix: String): Boolean {
        load(context)
        if (prefix.isEmpty()) return false
        if (prefix != failedPrefix) return true
        return System.currentTimeMillis() - failedAt >= backoffMs()
    }

    fun noteScanFailure(context: Context, prefix: String) {
        load(context)
        if (prefix.isEmpty()) return
        strikes = if (prefix == failedPrefix) (strikes + 1).coerceAtMost(6) else 0
        failedPrefix = prefix
        failedAt = System.currentTimeMillis()
        persist(context)
    }

    fun noteReachable(context: Context) {
        load(context)
        if (failedPrefix.isEmpty() && failedAt == 0L && strikes == 0) return
        failedPrefix = ""
        failedAt = 0L
        strikes = 0
        persist(context)
    }

    private fun backoffMs(): Long =
        (BASE_BACKOFF_MS shl strikes.coerceAtMost(3)).coerceAtMost(MAX_BACKOFF_MS)

    private fun load(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            failedPrefix = prefs.getString(KEY_PREFIX, "").orEmpty()
            failedAt = prefs.getLong(KEY_AT, 0L)
            strikes = prefs.getInt(KEY_STRIKES, 0)
            loaded = true
        }
    }

    private fun persist(context: Context) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
                putString(KEY_PREFIX, failedPrefix)
                putLong(KEY_AT, failedAt)
                putInt(KEY_STRIKES, strikes)
            }
        } catch (_: Exception) {
        }
    }
}
