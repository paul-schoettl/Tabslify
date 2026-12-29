package com.tabslify.tabs.tiktok

import android.app.NotificationManager
import android.content.Context
import com.tabslify.core.objects.Config
import com.tabslify.core.objects.prvt

const val TIKTOK_PUSH_TOPIC = "tiktok"
const val TIKTOK_PUSH_CHANNEL = "tiktok_dm"
const val TIKTOK_PUSH_CHANNEL_ID = "tiktok_channel"
const val TIKTOK_PUSH_TAG = "tiktok"
const val TIKTOK_PUSH_GROUP = "tiktok_dm"
const val TIKTOK_PUSH_TARGET = "tiktok"
const val TIKTOK_PUSH_TABLE = "tiktok_pushes"
const val TIKTOK_PUSH_FUNCTION = "tiktok-push"
const val TIKTOK_PUSH_MAX_ROWS = 40
const val TIKTOK_NOTIFICATION_TABLE = "tiktok_notifications"
const val TIKTOK_PUSH_KIND_READ = "read"

fun tiktokPushAllowed(): Boolean = prvt() && Config.realDevice

fun tiktokPushNotificationId(convId: String): Int = convId.hashCode()

fun cancelTikTokPushNotification(context: Context, convId: String) {
    context.getSystemService(NotificationManager::class.java)
        ?.cancel(TIKTOK_PUSH_TAG, tiktokPushNotificationId(convId))
}

suspend fun cancelTikTokPushNotificationAndReport(context: Context, convId: String) {
    cancelTikTokPushNotification(context, convId)
    TikTokPushStore.forgetNotification(context, convId)
}

fun hasActiveTikTokNotification(context: Context, convId: String): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    return runCatching {
        manager.activeNotifications.any {
            it.tag == TIKTOK_PUSH_TAG && it.id == tiktokPushNotificationId(convId)
        }
    }.getOrDefault(false)
}
