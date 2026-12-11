package com.tabslify.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.edit
import com.tabslify.R
import com.tabslify.core.logging.Log
import java.time.LocalTime
import java.util.Locale
import kotlin.math.abs

object CommandCodeWidgetRenderer {

    private const val TAG = "CommandCodeWidget"
    private const val PENDING_ALPHA = 96
    private const val NORMAL_ALPHA = 255
    private const val MAX_RINGS = 3
    private const val FP_PREFS = "commandcode_usage"
    private const val KEY_RENDER_FP = "widget_render_fp"

    private val RING_IDS = intArrayOf(
        R.id.usage_ring_1,
        R.id.usage_ring_2,
        R.id.usage_ring_3
    )

    private val RING_PERCENT_IDS = intArrayOf(
        R.id.usage_ring_percent_1,
        R.id.usage_ring_percent_2,
        R.id.usage_ring_percent_3
    )

    private val RING_LABEL_IDS = intArrayOf(
        R.id.usage_ring_label_1,
        R.id.usage_ring_label_2,
        R.id.usage_ring_label_3
    )

    private val RING_SLOTS = intArrayOf(
        R.id.usage_ring_slot_1,
        R.id.usage_ring_slot_2,
        R.id.usage_ring_slot_3
    )

    fun widgetIds(context: Context): IntArray {
        val manager = AppWidgetManager.getInstance(context)
        return manager.getAppWidgetIds(ComponentName(context, CommandCodeUsageWidget::class.java))
    }

    fun render(context: Context, snapshot: UsageRingSnapshot?): RemoteViews =
        build(context, snapshot, null)

    suspend fun renderWithFooter(
        context: Context,
        snapshot: UsageRingSnapshot?
    ): RemoteViews = build(context, snapshot, footerText(context, readChargeEstimate(context)))

    private fun build(
        context: Context,
        snapshot: UsageRingSnapshot?,
        footer: String?
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.home_bar_widget)
        views.setOnClickPendingIntent(R.id.home_bar_usage, refreshPendingIntent(context))
        views.setOnClickPendingIntent(R.id.home_bar_lamp, lampPendingIntent(context))
        views.setImageViewResource(R.id.lamp_widget_icon, lampIcon(context))
        views.setContentDescription(
            R.id.lamp_widget_icon,
            context.getString(
                if (HandyLampClient.cachedGamingLook(context)) R.string.lamp_widget_label_gaming
                else R.string.lamp_widget_label
            )
        )
        views.setInt(
            R.id.lamp_widget_icon,
            "setAlpha",
            if (LampWidgetPending.isPending(context)) PENDING_ALPHA else NORMAL_ALPHA
        )
        views.setOnClickPendingIntent(R.id.home_bar_hoses, hosePendingIntent(context))
        views.setImageViewResource(R.id.hose_widget_icon, hoseIcon(context))
        views.setInt(
            R.id.hose_widget_icon,
            "setAlpha",
            if (HoseWidgetPending.isPending(context)) PENDING_ALPHA else NORMAL_ALPHA
        )

        val shutterPending = HandyLampClient.isShutterMovePending(context)
        views.setOnClickPendingIntent(R.id.shutter_widget_up, shutterUpPendingIntent(context))
        views.setOnClickPendingIntent(R.id.shutter_widget_down, shutterDownPendingIntent(context))
        views.setTextViewText(R.id.shutter_widget_percent, shutterText(context))
        val shutterAlpha = if (shutterPending) PENDING_ALPHA else NORMAL_ALPHA
        views.setInt(R.id.shutter_widget_up, "setAlpha", shutterAlpha)
        views.setInt(R.id.shutter_widget_down, "setAlpha", shutterAlpha)

        applyRings(context, views, snapshot)
        applyFooter(context, views, footer)
        applyMorning(context, views)
        return views
    }

    private fun applyRings(
        context: Context,
        views: RemoteViews,
        snapshot: UsageRingSnapshot?
    ) {
        val rings = (snapshot?.rings ?: emptyList()).take(MAX_RINGS)
        if (rings.isEmpty()) {
            val placeholder = UsageRing("", 0.0, null, RingState.ERROR)
            for (index in 0 until MAX_RINGS) {
                bindRing(context, views, index, placeholder)
            }
            return
        }
        for (index in 0 until MAX_RINGS) {
            val ring = rings.getOrNull(index)
            if (ring == null) {
                views.setViewVisibility(RING_SLOTS[index], View.GONE)
            } else {
                bindRing(context, views, index, ring)
            }
        }
    }

    private fun bindRing(
        context: Context,
        views: RemoteViews,
        index: Int,
        ring: UsageRing
    ) {
        views.setViewVisibility(RING_SLOTS[index], View.VISIBLE)
        views.setImageViewBitmap(RING_IDS[index], UsageRingRenderer.render(ring))
        val hasValue = ring.state == RingState.DATA || ring.state == RingState.STALE
        val center = if (hasValue) centerText(ring) else null
        if (center == null) {
            views.setTextViewText(RING_PERCENT_IDS[index], "—")
            views.setViewVisibility(RING_PERCENT_IDS[index], View.INVISIBLE)
        } else {
            views.setTextViewText(RING_PERCENT_IDS[index], center.first)
            views.setTextViewTextSize(
                RING_PERCENT_IDS[index],
                TypedValue.COMPLEX_UNIT_SP,
                center.second
            )
            views.setViewVisibility(RING_PERCENT_IDS[index], View.VISIBLE)
        }
        views.setTextViewText(RING_LABEL_IDS[index], shortLabel(ring.label))
        views.setContentDescription(RING_IDS[index], ringContentDescription(context, ring))
        views.setInt(RING_IDS[index], "setAlpha", if (ring.state == RingState.STALE) PENDING_ALPHA else NORMAL_ALPHA)
    }

    private fun centerText(ring: UsageRing): Pair<String, Float> {
        val deltaMb = ring.paceDeltaMb
        if (deltaMb != null) {
            val sign = if (deltaMb >= 0) "+" else "-"
            val size = if (abs(deltaMb) >= 1000) 8f else 9f
            return "$sign${abs(deltaMb)} MB" to size
        }
        val pace = ring.pacePct ?: return String.format(Locale.GERMAN, "%.2f%%", ring.pct) to 9f
        val delta = ring.pct - pace
        val sign = if (delta >= 0) "+" else "−"
        val text = "$sign${String.format(Locale.GERMAN, "%.2f", abs(delta))}%"
        return text to if (text.length >= 7) 8f else 9f
    }

    private fun shortLabel(label: String): String {
        val cleaned = label.replace("Dezember", "Dez")
            .replace("Januar", "Jan")
            .replace("Februar", "Feb")
            .replace("März", "Mär")
            .replace("April", "Apr")
            .replace("Mai", "Mai")
            .replace("Juni", "Jun")
            .replace("Juli", "Jul")
            .replace("August", "Aug")
            .replace("September", "Sep")
            .replace("Oktober", "Okt")
            .replace("November", "Nov")
        return cleaned.take(8).ifBlank { "CC" }
    }

    private fun ringContentDescription(context: Context, ring: UsageRing): String {
        if (ring.state == RingState.DATA || ring.state == RingState.STALE) {
            val delta = ring.paceDeltaMb
            if (delta != null) {
                return context.getString(
                    R.string.usage_ring_description_mb,
                    ring.label,
                    if (delta >= 0) "+$delta" else "$delta"
                )
            }
            val pace = ring.pacePct
            if (pace != null) {
                val pctDelta = ring.pct - pace
                val text = String.format(
                    Locale.GERMAN,
                    "%s%.2f",
                    if (pctDelta >= 0) "+" else "−",
                    abs(pctDelta)
                )
                return context.getString(R.string.usage_ring_description_pace, ring.label, text)
            }
            return context.getString(
                R.string.usage_ring_description,
                ring.label,
                String.format(Locale.GERMAN, "%.2f", ring.pct)
            )
        }
        return context.getString(R.string.usage_ring_description_unavailable, ring.label)
    }

    fun push(context: Context, views: RemoteViews) {
        val ids = widgetIds(context)
        if (ids.isEmpty()) return
        AppWidgetManager.getInstance(context).updateAppWidget(ids, views)
    }

    fun pushIfChanged(context: Context, views: RemoteViews, snapshot: UsageRingSnapshot?) {
        val ids = widgetIds(context)
        if (ids.isEmpty()) return
        val prefs = context.getSharedPreferences(FP_PREFS, Context.MODE_PRIVATE)
        val key = ids.joinToString(",") + "|" + fingerprint(context, snapshot)
        if (prefs.getString(KEY_RENDER_FP, null) == key) {
            Log.d(TAG, "Kein Re-Render: Inhalt unverändert")
            return
        }
        prefs.edit { putString(KEY_RENDER_FP, key) }
        AppWidgetManager.getInstance(context).updateAppWidget(ids, views)
    }

    fun invalidatePush(context: Context) {
        context.getSharedPreferences(FP_PREFS, Context.MODE_PRIVATE).edit { remove(KEY_RENDER_FP) }
    }

    private fun fingerprint(context: Context, snapshot: UsageRingSnapshot?): String {
        val plan = MorningPlanStore.cached(context)
            ?.takeIf { it.date == MorningPlanStore.targetDate().toString() }
        val morning = when {
            !MorningPlanStore.isVisible() -> "hidden"
            plan == null -> "none"
            else -> "${plan.date}|${plan.mode}|${plan.lightAt}|${plan.wlanAt}|${plan.wakeAt}|" +
                "${MorningPlanStore.isForToday()}|${MorningPlanStore.optimisticSkip(context, plan)}"
        }
        return buildString {
            append(snapshot?.rings?.toString().orEmpty())
            append('|').append(footerText(context, readChargeEstimateFast(context)))
            append('|').append(morning)
            append('|').append(HandyLampClient.cachedOn(context))
            append('|').append(HandyLampClient.cachedGamingLook(context))
            append('|').append(LampWidgetPending.isPending(context))
            append('|').append(HandyLampClient.cachedHoses(context))
            append('|').append(HoseWidgetPending.isPending(context))
            append('|').append(shutterText(context))
            append('|').append(HandyLampClient.isShutterMovePending(context))
        }
    }

    fun pushCurrent(context: Context) {
        push(context, render(context, WidgetSnapshotStore.read(context)))
    }

    private fun applyMorning(context: Context, views: RemoteViews) {
        if (!MorningPlanStore.isVisible()) {
            views.setViewVisibility(R.id.home_bar_morning, View.GONE)
            return
        }
        val plan = MorningPlanStore.cached(context)
            ?.takeIf { it.date == MorningPlanStore.targetDate().toString() }
        if (plan != null && MorningPlanStore.isFinished(plan)) {
            views.setViewVisibility(R.id.home_bar_morning, View.GONE)
            return
        }
        views.setViewVisibility(R.id.home_bar_morning, View.VISIBLE)
        if (plan == null) {
            views.setTextViewText(R.id.morning_widget_time, context.getString(R.string.morning_widget_unavailable))
            views.setTextViewText(R.id.morning_widget_label, "")
            views.setContentDescription(
                R.id.home_bar_morning,
                context.getString(R.string.morning_widget_description_unavailable)
            )
            views.setOnClickPendingIntent(R.id.home_bar_morning, morningPendingIntent(context))
            return
        }
        val optimistic = MorningPlanStore.optimisticSkip(context, plan)
        val skipped = optimistic ?: plan.skip
        views.setTextViewText(R.id.morning_widget_time, MorningPlanStore.timePair(plan))
        val label = when {
            skipped -> context.getString(R.string.morning_widget_label_off)
            MorningPlanStore.isForToday() -> context.getString(R.string.morning_widget_label_today)
            else -> context.getString(R.string.morning_widget_label_morning)
        }
        views.setTextViewText(R.id.morning_widget_label, label)
        views.setFloat(
            R.id.morning_widget_time,
            "setAlpha",
            if (optimistic != null) PENDING_ALPHA / 255f else 1f
        )
        views.setFloat(
            R.id.morning_widget_label,
            "setAlpha",
            if (skipped) PENDING_ALPHA / 255f else 1f
        )
        val description = if (skipped) {
            context.getString(R.string.morning_widget_description_off, MorningPlanStore.timePair(plan))
        } else {
            context.getString(
                R.string.morning_widget_description,
                MorningPlanStore.timePair(plan),
                label
            )
        }
        views.setContentDescription(R.id.home_bar_morning, description)
        views.setOnClickPendingIntent(R.id.home_bar_morning, morningPendingIntent(context))
    }

    private fun applyFooter(context: Context, views: RemoteViews, footer: String?) {
        val text = footer ?: footerText(context, readChargeEstimateFast(context))
        val labelsVisible = text == null
        for (id in RING_LABEL_IDS) {
            views.setViewVisibility(id, if (labelsVisible) View.VISIBLE else View.GONE)
        }
        if (text == null) {
            views.setViewVisibility(R.id.home_bar_footer, View.GONE)
        } else {
            views.setTextViewText(R.id.home_bar_footer, text)
            views.setViewVisibility(R.id.home_bar_footer, View.VISIBLE)
        }
    }

    private fun lampIcon(context: Context): Int = when {
        HandyLampClient.cachedGamingLook(context) -> R.drawable.ic_lightbulb_gaming
        HandyLampClient.cachedOn(context) == true -> R.drawable.ic_lightbulb_on
        else -> R.drawable.ic_lightbulb_off
    }

    private fun hoseIcon(context: Context): Int = when (HandyLampClient.cachedHoses(context)) {
        HandyLampClient.HoseState.ON -> R.drawable.ic_hose_on
        HandyLampClient.HoseState.P_ONLY -> R.drawable.ic_hose_p
        HandyLampClient.HoseState.HOSE_ONLY -> R.drawable.ic_hose_h
        else -> R.drawable.ic_hose_off
    }

    private fun shutterText(context: Context): String {
        val snap = HandyLampClient.cachedShutterSnap(context)
            ?: return context.getString(R.string.shutter_widget_unavailable)
        val left = snap.percentS
        val right = snap.percentN
        return when {
            left == null && right == null -> context.getString(R.string.shutter_widget_unavailable)
            left != null && right != null && left != right ->
                context.getString(R.string.shutter_widget_pair, left, right)
            else -> context.getString(R.string.shutter_widget_percent, left ?: right ?: 0)
        }
    }

    private fun refreshPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, CommandCodeUsageWidget::class.java).setAction(CommandCodeUsageWidget.ACTION_REFRESH),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun lampPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, CommandCodeUsageWidget::class.java).setAction(CommandCodeUsageWidget.ACTION_LAMP_TOGGLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun hosePendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            2,
            Intent(context, CommandCodeUsageWidget::class.java).setAction(CommandCodeUsageWidget.ACTION_HOSE_TOGGLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun shutterUpPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            3,
            Intent(context, CommandCodeUsageWidget::class.java).setAction(CommandCodeUsageWidget.ACTION_SHUTTER_UP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun morningPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            5,
            Intent(context, CommandCodeUsageWidget::class.java)
                .setAction(CommandCodeUsageWidget.ACTION_MORNING_TOGGLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun shutterDownPendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            4,
            Intent(context, CommandCodeUsageWidget::class.java).setAction(CommandCodeUsageWidget.ACTION_SHUTTER_DOWN),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    fun logRender(snapshot: UsageRingSnapshot?, cached: Boolean) {
        val summary = snapshot?.rings?.joinToString { "${it.label}=${it.state}/${"%.1f".format(
            Locale.US, it.pct)}" }
        Log.d(TAG, "Render: Ringe=[${summary.orEmpty()}] cache=$cached")
    }
}

object LampWidgetPending {

    private const val PREFS = "lamp_widget_pending"
    private const val KEY_TAP_AT = "tap_at"
    private const val WINDOW_MS = 20_000L

    fun markTap(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit {putLong(KEY_TAP_AT, System.currentTimeMillis())}
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {clear()}
    }

    fun isPending(context: Context): Boolean {
        val at = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_TAP_AT, 0L)
        return at > 0L && System.currentTimeMillis() - at < WINDOW_MS
    }
}

object HoseWidgetPending {

    private const val PREFS = "hose_widget_pending"
    private const val KEY_TAP_AT = "tap_at"
    private const val WINDOW_MS = 20_000L

    fun markTap(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit {putLong(KEY_TAP_AT, System.currentTimeMillis())}
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {clear()}
    }

    fun isPending(context: Context): Boolean {
        val at = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_TAP_AT, 0L)
        return at > 0L && System.currentTimeMillis() - at < WINDOW_MS
    }
}
