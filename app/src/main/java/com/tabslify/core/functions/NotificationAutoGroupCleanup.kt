package com.tabslify.core.functions

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import com.tabslify.core.logging.Log
import com.tabslify.services.QuietHoursNotificationService

private const val AUTOGROUP_SUMMARY_FLAG = 0x00000400

object NotificationAutoGroupCleanup {
    private val handler = Handler(Looper.getMainLooper())

    fun schedule(context: Context, delayMs: Long = 1_500L) {
        val appContext = context.applicationContext
        handler.postDelayed({ cleanup(appContext) }, delayMs)
    }

    fun cleanup(context: Context): Int {
        val notificationManager =
            context.getSystemService(NotificationManager::class.java) ?: return 0
        val active = try {
            notificationManager.activeNotifications
        } catch (_: Exception) {
            return 0
        }
        return cleanup(active, context.packageName) { summary ->
            val tag = summary.tag
            if (tag != null) {
                notificationManager.cancel(tag, summary.id)
            } else {
                notificationManager.cancel(summary.id)
            }
        }
    }

    fun cleanup(
        active: Array<StatusBarNotification>,
        packageName: String,
        cancel: (StatusBarNotification) -> Unit
    ): Int {
        val own = active.filter { it.packageName == packageName }
        val summaries = own.filter { sbn ->
            val flags = sbn.notification.flags
            (flags and AUTOGROUP_SUMMARY_FLAG) != 0 &&
                sbn.groupKey?.startsWith("g:") == true &&
                (flags and (Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_ONGOING_EVENT)) == 0 &&
                sbn.id != QuietHoursNotificationService.NOTIFICATION_ID
        }
        if (summaries.isEmpty()) return 0
        val normalChildren = own.filter { sbn ->
            val flags = sbn.notification.flags
            (flags and AUTOGROUP_SUMMARY_FLAG) == 0 &&
                (flags and (Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_ONGOING_EVENT)) == 0
        }
        if (normalChildren.isNotEmpty()) return 0
        var removed = 0
        for (summary in summaries) {
            try {
                cancel(summary)
                removed++
                Log.i("NotificationCleanup", "Auto-Group-Summary entfernt (${summary.groupKey})")
            } catch (_: Exception) {
            }
        }
        return removed
    }
}
