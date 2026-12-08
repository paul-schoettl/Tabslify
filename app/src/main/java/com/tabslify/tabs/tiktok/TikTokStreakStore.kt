package com.tabslify.tabs.tiktok

import com.tabslify.core.logging.Log
import com.tabslify.core.objects.Config
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Columns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

object TikTokStreakStore {

    private const val TAG = "TikTokStreakStore"
    private const val TABLE = "tiktok_streak_days"
    private const val MAX_AGE_MS = 72L * 60L * 60L * 1000L

    data class DayStreak(val days: Int, val grey: Boolean)

    suspend fun load(): Map<String, DayStreak> = withContext(Dispatchers.IO) {
        runCatching {
            val result = Config.safeCall {
                Config.client
                    .from(TABLE)
                    .select(columns = Columns.list("conv_id", "days", "grey", "fetched_at"))
                    .data
            }
            val rows = JSONArray(result)
            val cutoff = System.currentTimeMillis() - MAX_AGE_MS
            val out = LinkedHashMap<String, DayStreak>()
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val convId = row.optString("conv_id").trim()
                if (convId.isEmpty()) continue
                val days = row.optInt("days", 0)
                if (days <= 0) continue
                val stamp = row.optString("fetched_at")
                if (stamp.isNotEmpty() && !isFresh(stamp, cutoff)) continue
                out[convId] = DayStreak(days, row.optBoolean("grey", false))
            }
            Log.i(TAG, "Serienzahlen aus Supabase: ${out.size}")
            out
        }.getOrElse {
            Log.w(TAG, "Serienzahlen nicht ladbar: ${it.message}")
            emptyMap()
        }
    }

    private fun isFresh(stamp: String, cutoff: Long): Boolean = runCatching {
        java.time.OffsetDateTime.parse(stamp.replace(" ", "T"))
            .toInstant()
            .toEpochMilli() >= cutoff
    }.getOrElse {
        Log.w(TAG, "Zeitstempel unlesbar: $stamp")
        true
    }
}
