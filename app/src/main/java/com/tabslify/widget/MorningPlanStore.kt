package com.tabslify.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import com.tabslify.core.functions.ExactAlarms
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.Config
import com.tabslify.core.objects.prvt
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.query.Columns
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

object MorningPlanStore {

    private const val TAG = "MorningWidget"
    private const val TABLE = "morning_plan"
    private const val PREFS = "morning_plan_prefs"
    private const val KEY_PLAN = "plan_json"
    private const val KEY_OPT_DATE = "opt_date"
    private const val KEY_OPT_VALUE = "opt_value"
    private const val KEY_OPT_AT = "opt_at"
    private const val OPT_WINDOW_MS = 20_000L
    private const val MIN_DELAY_MS = 60_000L

    data class Plan(
        val date: String,
        val mode: String,
        val reason: String?,
        val lightAt: String?,
        val wlanAt: String,
        val wakeAt: String?,
        val skip: Boolean,
        val doneAt: String?
    )

    fun isVisible(now: LocalTime = LocalTime.now()): Boolean =
        !now.isBefore(LocalTime.of(20, 0)) || now.isBefore(LocalTime.of(10, 0))

    fun targetDate(now: LocalTime = LocalTime.now(), today: LocalDate = LocalDate.now()): LocalDate =
        if (now.isBefore(LocalTime.of(10, 0))) today else today.plusDays(1)

    fun isForToday(now: LocalTime = LocalTime.now()): Boolean =
        now.isBefore(LocalTime.of(10, 0))

    fun isFinished(plan: Plan, now: LocalTime = LocalTime.now()): Boolean {
        if (!isForToday(now)) return false
        if (plan.doneAt != null) return true
        val raw = if (plan.mode == "free") plan.wakeAt ?: plan.wlanAt else plan.wlanAt
        val end = runCatching {
            val parts = raw.trim().split(':')
            LocalTime.of(parts[0].toInt(), parts[1].toInt()).plusMinutes(30)
        }.getOrNull() ?: return false
        return !now.isBefore(end)
    }

    fun shortTime(raw: String?): String {
        if (raw.isNullOrBlank()) return "–"
        val hhmm = raw.trim().take(5)
        val hour = hhmm.substringBefore(':').trimStart('0').ifBlank { "0" }
        return "$hour:${hhmm.substringAfter(':', "00")}"
    }

    fun timePair(plan: Plan): String {
        val start = if (plan.mode == "free") plan.wlanAt else plan.lightAt
        val second = if (plan.mode == "free") plan.wakeAt ?: plan.wlanAt else plan.wlanAt
        if (plan.mode != "free") return "${shortTime(start)}/${shortTime(second)}"
        fun minutesOf(raw: String?): Int {
            val parts = (raw ?: "").trim().split(':')
            val hour = parts.getOrNull(0)?.toIntOrNull() ?: return Int.MAX_VALUE
            val minute = parts.getOrNull(1)?.toIntOrNull() ?: 0
            return hour * 60 + minute
        }
        val ordered = listOf(start, second).sortedBy { minutesOf(it) }
        return "${shortTime(ordered[0])}/${shortTime(ordered[1])}"
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun cached(context: Context): Plan? {
        val raw = prefs(context).getString(KEY_PLAN, null) ?: return null
        return runCatching { parse(JSONObject(raw)) }.getOrNull()
    }

    private fun cache(context: Context, plan: Plan) {
        prefs(context).edit {
            putString(KEY_PLAN, toJson(plan).toString())
        }
    }

    private fun toJson(plan: Plan): JSONObject = JSONObject().apply {
        put("date", plan.date)
        put("mode", plan.mode)
        put("reason", plan.reason ?: JSONObject.NULL)
        put("light_at", plan.lightAt ?: JSONObject.NULL)
        put("wlan_at", plan.wlanAt)
        put("wake_at", plan.wakeAt ?: JSONObject.NULL)
        put("skip", plan.skip)
        put("done_at", plan.doneAt ?: JSONObject.NULL)
    }

    private fun parse(row: JSONObject): Plan = Plan(
        date = row.optString("date"),
        mode = row.optString("mode", "school"),
        reason = if (row.has("reason") && !row.isNull("reason")) row.optString("reason") else null,
        lightAt = if (row.has("light_at") && !row.isNull("light_at")) row.optString("light_at") else null,
        wlanAt = row.optString("wlan_at", "06:30:00"),
        wakeAt = if (row.has("wake_at") && !row.isNull("wake_at")) row.optString("wake_at") else null,
        skip = row.optBoolean("skip", false),
        doneAt = if (row.has("done_at") && !row.isNull("done_at")) row.optString("done_at") else null
    )

    suspend fun refresh(context: Context): Plan? {
        if (!prvt()) return null
        val target = targetDate().toString()
        return try {
            val raw = Config.safeCall {
                Config.client.from(TABLE)
                    .select(
                        columns = Columns.list(
                            "date", "mode", "reason", "light_at", "wlan_at", "wake_at", "skip", "done_at"
                        )
                    ) {
                        filter { eq("date", target) }
                    }.data
            }
            val row = JSONArray(raw).optJSONObject(0) ?: return null
            parse(row).also { cache(context, it) }
        } catch (e: Exception) {
            Log.w(TAG, "Plan-Abruf fehlgeschlagen: ${e.message}")
            null
        }
    }

    suspend fun setSkip(context: Context, date: String, skip: Boolean): Boolean {
        return try {
            Config.safeCall {
                Config.client.from(TABLE).update(
                    buildJsonObject {
                        put("skip", skip)
                        put("updated_at", Instant.now().toString())
                        put("updated_by", "tabslify:widget")
                    }
                ) {
                    filter { eq("date", date) }
                }
            }
            clearOptimistic(context)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Skip-Schreiben fehlgeschlagen: ${e.message}")
            false
        }
    }

    fun markOptimistic(context: Context, date: String, value: Boolean) {
        prefs(context).edit {
            putString(KEY_OPT_DATE, date)
            putBoolean(KEY_OPT_VALUE, value)
            putLong(KEY_OPT_AT, System.currentTimeMillis())
        }
    }

    fun clearOptimistic(context: Context) {
        prefs(context).edit {
            remove(KEY_OPT_DATE)
            remove(KEY_OPT_VALUE)
            remove(KEY_OPT_AT)
        }
    }

    fun optimisticSkip(context: Context, plan: Plan): Boolean? {
        val p = prefs(context)
        val date = p.getString(KEY_OPT_DATE, null) ?: return null
        val at = p.getLong(KEY_OPT_AT, 0L)
        if (date != plan.date || System.currentTimeMillis() - at > OPT_WINDOW_MS) return null
        return p.getBoolean(KEY_OPT_VALUE, plan.skip)
    }

    fun nextBoundaryDelayMs(plan: Plan?): Long? {
        val now = LocalDateTime.now()
        val today = now.toLocalDate()
        val candidates = mutableListOf<LocalDateTime>()
        candidates += today.atTime(20, 0)
        candidates += today.atTime(10, 0)
        candidates += today.plusDays(1).atTime(0, 0)
        val currentTime = now.toLocalTime()
        val visible = !currentTime.isBefore(LocalTime.of(20, 0)) || currentTime.isBefore(LocalTime.of(10, 0))
        if (visible && plan?.mode == "free") {
            val rounded = now.withSecond(0).withNano(0)
            var nextQuarter = rounded.plusMinutes(((15 - rounded.minute % 15) % 15).toLong())
            if (!nextQuarter.isAfter(now)) nextQuarter = nextQuarter.plusMinutes(15L)
            candidates += nextQuarter
        }
        plan?.let { p ->
            val base = targetDate(now.toLocalTime(), today)
            val startRaw = if (p.mode == "free") p.wlanAt else p.lightAt
            if (!startRaw.isNullOrBlank()) {
                runCatching {
                    val parts = startRaw.trim().split(':')
                    base.atTime(parts[0].toInt(), parts[1].toInt())
                }.getOrNull()?.let { candidates += it }
            }
            val endRaw = if (p.mode == "free") p.wakeAt ?: p.wlanAt else p.wlanAt
            if (!endRaw.isNullOrBlank()) {
                runCatching {
                    val parts = endRaw.trim().split(':')
                    base.atTime(parts[0].toInt(), parts[1].toInt()).plusMinutes(6)
                }.getOrNull()?.let { candidates += it }
            }
        }
        val next = candidates
            .map { it.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() }
            .filter { it - System.currentTimeMillis() > MIN_DELAY_MS }
            .minOrNull() ?: return null
        return next - System.currentTimeMillis()
    }

    fun scheduleWakeEvidence(context: Context, plan: Plan?) {
        plan ?: return
        if (plan.mode != "free") return
        val wake = plan.wakeAt ?: return
        val trigger = runCatching {
            val parts = wake.trim().split(':')
            LocalDate.parse(plan.date)
                .atTime(parts[0].toInt(), parts[1].toInt())
                .minusMinutes(10)
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        }.getOrNull() ?: return
        if (trigger <= System.currentTimeMillis()) return

        val pending = PendingIntent.getBroadcast(
            context,
            7,
            Intent(context, WakeEvidenceReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        ExactAlarms.setExactOrWindow(manager, trigger, pending, 5 * 60_000L)
    }

    fun scheduleNextBoundary(context: Context, plan: Plan?) {
        val delay = nextBoundaryDelayMs(plan) ?: return
        val triggerAt = System.currentTimeMillis() + delay
        val pi = PendingIntent.getBroadcast(
            context,
            6,
            Intent(context, CommandCodeUsageWidget::class.java)
                .setAction(CommandCodeUsageWidget.ACTION_REFRESH),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val exact = manager != null &&
            ExactAlarms.setExactOrWindow(manager, triggerAt, pi, 10 * 60_000L)
        if (!exact) CommandCodeWidgetRefreshWorker.enqueue(context, delay)
    }
}
