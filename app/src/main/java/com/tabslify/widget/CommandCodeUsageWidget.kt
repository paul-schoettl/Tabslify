package com.tabslify.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.prvt

private const val TAG = "CommandCodeWidget"

class CommandCodeUsageWidget : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        if (!prvt()) return
        val app = context.applicationContext
        CommandCodeWidgetRenderer.invalidatePush(app)
        runCatching { LampWidgetSync.start(app) }
            .onFailure { Log.w(TAG, "Lampen-Synchronisierung konnte nicht gestartet werden", it) }
        CommandCodeWidgetRenderer.pushCurrent(app)
        CommandCodeWidgetRefreshWorker.enqueue(app, force = true)
    }

    override fun onDisabled(context: Context) {
        CommandCodeWidgetRenderer.invalidatePush(context.applicationContext)
        runCatching { LampWidgetSync.stop(context.applicationContext) }
            .onFailure { Log.w(TAG, "Lampen-Synchronisierung konnte nicht beendet werden", it) }
        super.onDisabled(context)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        if (!prvt()) return
        val app = context.applicationContext
        Log.d(TAG, "Broadcast APPWIDGET_UPDATE fuer ${ids.size} Instanzen")
        CommandCodeWidgetRenderer.pushCurrent(app)
        CommandCodeWidgetRefreshWorker.enqueueUnique(app)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (!prvt()) {
            super.onReceive(context, intent)
            return
        }
        val app = context.applicationContext
        when (intent.action) {
            ACTION_REFRESH -> {
                Log.i(TAG, "Broadcast REFRESH")
                CommandCodeWidgetRenderer.pushCurrent(app)
                CommandCodeWidgetRefreshWorker.enqueue(app, force = true)
            }

            ACTION_LAMP_TOGGLE -> {
                Log.i(TAG, "Broadcast LAMP_TOGGLE, Ansicht bleibt bis zum Worker-Ergebnis unveraendert")
                LampWidgetPending.markTap(app)
                CommandCodeWidgetRenderer.pushCurrent(app)
                LampWidgetToggleWorker.enqueue(app)
            }

            ACTION_HOSE_TOGGLE -> {
                HoseWidgetPending.markTap(app)
                CommandCodeWidgetRenderer.pushCurrent(app)
                HoseWidgetToggleWorker.enqueue(app)
            }

            ACTION_SHUTTER_UP -> {
                HandyLampClient.markShutterMove(app)
                CommandCodeWidgetRenderer.pushCurrent(app)
                ShutterWidgetMoveWorker.enqueue(app, HandyLampClient.ShutterMove.UP)
            }

            ACTION_SHUTTER_DOWN -> {
                HandyLampClient.markShutterMove(app)
                CommandCodeWidgetRenderer.pushCurrent(app)
                ShutterWidgetMoveWorker.enqueue(app, HandyLampClient.ShutterMove.DOWN)
            }

            ACTION_MORNING_TOGGLE -> {
                val plan = MorningPlanStore.cached(app)
                val target = MorningPlanStore.targetDate().toString()
                if (plan != null && plan.date == target) {
                    val current = MorningPlanStore.optimisticSkip(app, plan) ?: plan.skip
                    MorningPlanStore.markOptimistic(app, plan.date, !current)
                    CommandCodeWidgetRenderer.pushCurrent(app)
                    MorningToggleWorker.enqueue(app)
                }
            }

            else -> super.onReceive(context, intent)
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
            if (!prvt()) return
            val app = context.applicationContext
            CommandCodeWidgetRenderer.pushCurrent(app)
            CommandCodeWidgetRefreshWorker.enqueueUnique(app)
        }

        fun updateChargeFooter(context: Context) {
            if (!prvt()) return
            CommandCodeWidgetRenderer.pushCurrent(context.applicationContext)
        }
    }
}
