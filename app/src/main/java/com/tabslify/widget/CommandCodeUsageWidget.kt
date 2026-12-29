package com.tabslify.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import com.tabslify.core.functions.errorInsert
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.prvt

private const val TAG = "CommandCodeWidget"

// Debounce-Mechanismus: Verhindert rasante Update-Zyklen, die den Lockscreen-Host überlasten
private var lastUpdateTime = 0L
private const val MIN_UPDATE_INTERVAL_MS = 5000L // Mindestens 5 Sekunden zwischen Widget-Updates

private fun isUpdateAllowed(): Boolean {
    val now = System.currentTimeMillis()
    if (now - lastUpdateTime < MIN_UPDATE_INTERVAL_MS) {
        Log.d(TAG, "Update ignoriert (Debounce): Letztes Update war vor ${now - lastUpdateTime}ms")
        return false
    }
    lastUpdateTime = now
    return true
}

class CommandCodeUsageWidget : AppWidgetProvider() {
    override fun onEnabled(context: Context) {
        try {
            super.onEnabled(context)
            if (!prvt()) return
            val app = context.applicationContext
            CommandCodeWidgetRenderer.invalidatePush(app)
            runCatching { LampWidgetSync.start(app) }
                .onFailure { Log.w(TAG, "Lampen-Synchronisierung konnte nicht gestartet werden", it) }

            if (isUpdateAllowed()) CommandCodeWidgetRenderer.pushCurrent(app)
            CommandCodeWidgetRefreshWorker.enqueue(app, force = true)
        } catch (e: Exception) {
            errorInsert(TAG, "Kritischer Fehler in onEnabled: ${e.message}", System.currentTimeMillis().toString(), "ERROR")
            Log.e(TAG, "Kritischer Fehler in onEnabled", e)
        }
    }

    override fun onDisabled(context: Context) {
        try {
            CommandCodeWidgetRenderer.invalidatePush(context.applicationContext)
            runCatching { LampWidgetSync.stop(context.applicationContext) }
                .onFailure { Log.w(TAG, "Lampen-Synchronisierung konnte nicht beendet werden", it) }
            super.onDisabled(context)
        } catch (e: Exception) {
            errorInsert(TAG, "Kritischer Fehler in onDisabled: ${e.message}", System.currentTimeMillis().toString(), "ERROR")
            Log.e(TAG, "Kritischer Fehler in onDisabled", e)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        try {
            if (!prvt()) return
            val app = context.applicationContext
            Log.d(TAG, "Broadcast APPWIDGET_UPDATE fuer ${ids.size} Instanzen")

            if (isUpdateAllowed()) {
                CommandCodeWidgetRenderer.pushCurrent(app)
            }
            CommandCodeWidgetRefreshWorker.enqueueUnique(app)
        } catch (e: Exception) {
            errorInsert(TAG, "Kritischer Fehler in onUpdate: ${e.message}", System.currentTimeMillis().toString(), "ERROR")
            Log.e(TAG, "Kritischer Fehler in onUpdate", e)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        try {
            if (!prvt()) {
                super.onReceive(context, intent)
                return
            }
            val app = context.applicationContext
            when (intent.action) {
                ACTION_REFRESH -> {
                    Log.i(TAG, "Broadcast REFRESH")
                    if (isUpdateAllowed()) CommandCodeWidgetRenderer.pushCurrent(app)
                    CommandCodeWidgetRefreshWorker.enqueue(app, force = true)
                }
                ACTION_LAMP_TOGGLE -> {
                    Log.i(TAG, "Broadcast LAMP_TOGGLE, Ansicht bleibt bis zum Worker-Ergebnis unveraendert")
                    LampWidgetPending.markTap(app)
                    if (isUpdateAllowed()) CommandCodeWidgetRenderer.pushCurrent(app)
                    LampWidgetToggleWorker.enqueue(app)
                }
                ACTION_HOSE_TOGGLE -> {
                    HoseWidgetPending.markTap(app)
                    if (isUpdateAllowed()) CommandCodeWidgetRenderer.pushCurrent(app)
                    HoseWidgetToggleWorker.enqueue(app)
                }
                ACTION_SHUTTER_UP -> {
                    HandyLampClient.markShutterMove(app)
                    if (isUpdateAllowed()) CommandCodeWidgetRenderer.pushCurrent(app)
                    ShutterWidgetMoveWorker.enqueue(app, HandyLampClient.ShutterMove.UP)
                }
                ACTION_SHUTTER_DOWN -> {
                    HandyLampClient.markShutterMove(app)
                    if (isUpdateAllowed()) CommandCodeWidgetRenderer.pushCurrent(app)
                    ShutterWidgetMoveWorker.enqueue(app, HandyLampClient.ShutterMove.DOWN)
                }
                ACTION_MORNING_TOGGLE -> {
                    val plan = MorningPlanStore.cached(app)
                    val target = MorningPlanStore.targetDate().toString()
                    if (plan != null && plan.date == target) {
                        val current = MorningPlanStore.optimisticSkip(app, plan) ?: plan.skip
                        MorningPlanStore.markOptimistic(app, plan.date, !current)
                        if (isUpdateAllowed()) CommandCodeWidgetRenderer.pushCurrent(app)
                        MorningToggleWorker.enqueue(app)
                    }
                }
                else -> super.onReceive(context, intent)
            }
        } catch (e: Exception) {
            errorInsert(TAG, "Kritischer Fehler in onReceive bei Action ${intent.action}: ${e.message}", System.currentTimeMillis().toString(), "ERROR")
            Log.e(TAG, "Kritischer Fehler in onReceive", e)
            super.onReceive(context, intent)
        }
    }

    companion object {
        const val ACTION_REFRESH = "com.tabslify.widget.COMMANDCODE_REFRESH"
        const val ACTION_LAMP_TOGGLE = "com.tabslify.widget.LAMP_TOGGLE"
        const val ACTION_HOSE_TOGGLE = "com.tabslify.widget.HOSE_TOGGLE"
        const val ACTION_SHUTTER_UP = "com.tabslify.widget.SHUTTER_UP"
        const val ACTION_SHUTTER_DOWN = "com.tabslify.widget.SHUTTER_DOWN"
        const val ACTION_MORNING_TOGGLE = "com.tabslify.widget.MORNING_TOGGLE"

        fun updateAll(context: Context) {
            try {
                if (!prvt()) return
                val app = context.applicationContext
                if (isUpdateAllowed()) CommandCodeWidgetRenderer.pushCurrent(app)
                CommandCodeWidgetRefreshWorker.enqueueUnique(app)
            } catch (e: Exception) {
                errorInsert(TAG, "Kritischer Fehler in updateAll: ${e.message}", System.currentTimeMillis().toString(), "ERROR")
            }
        }

        fun updateChargeFooter(context: Context) {
            try {
                if (!prvt()) return
                if (isUpdateAllowed()) CommandCodeWidgetRenderer.pushCurrent(context.applicationContext)
            } catch (e: Exception) {
                errorInsert(TAG, "Kritischer Fehler in updateChargeFooter: ${e.message}", System.currentTimeMillis().toString(), "ERROR")
            }
        }
    }
}