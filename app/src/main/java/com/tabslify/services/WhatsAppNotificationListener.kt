package com.tabslify.services

import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.tabslify.BuildConfig
import com.tabslify.core.functions.NotificationAutoGroupCleanup
import com.tabslify.core.logging.Log
import com.tabslify.core.logging.LogThrottle
import com.tabslify.core.objects.Config.NOTIFICATION_PORT
import com.tabslify.quiethoursnotificationhelper.lanSendToLaptop
import com.tabslify.core.objects.prvt
import com.tabslify.quiethoursnotificationhelper.isLaptopConnected
import com.tabslify.quiethoursnotificationhelper.laptopIp
import com.tabslify.quiethoursnotificationhelper.onPcCallFailure
import com.tabslify.quiethoursnotificationhelper.onPcCallSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import kotlin.time.Duration.Companion.milliseconds

private data class NotificationContent(val title: String, val text: String)

private const val AUTOGROUP_SUMMARY_FLAG = 0x00000400

private fun StatusBarNotification.isGroupSummary(): Boolean {
    val flags = notification.flags
    return (flags and android.app.Notification.FLAG_GROUP_SUMMARY) != 0 ||
        (flags and AUTOGROUP_SUMMARY_FLAG) != 0
}

private fun StatusBarNotification.hasProgressBar(): Boolean {
    val extras = notification.extras
    val indeterminate =
        extras.getBoolean(android.app.Notification.EXTRA_PROGRESS_INDETERMINATE, false)
    val max = extras.getInt(android.app.Notification.EXTRA_PROGRESS_MAX, 0)
    return indeterminate || max > 0
}

private fun contentOf(notification: android.app.Notification): NotificationContent {
    val extras = notification.extras
    val style = runCatching {
        NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
    }.getOrNull()
    val conversationTitle = style?.conversationTitle?.toString().orEmpty()
    val latest = style?.messages?.lastOrNull { it.text?.isNotBlank() == true }
    val styleSender = latest?.person?.name?.toString().orEmpty()
    val styleText = latest?.text?.toString().orEmpty()

    val title = conversationTitle
        .ifEmpty { extras.getCharSequence(android.app.Notification.EXTRA_CONVERSATION_TITLE)?.toString().orEmpty() }
        .ifEmpty { styleSender }
        .ifEmpty { extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty() }

    val lines = extras.getCharSequenceArray(android.app.Notification.EXTRA_TEXT_LINES)
        .orEmpty()
        .mapNotNull { it?.toString()?.takeIf { line -> line.isNotBlank() } }
    val joinedLines = lines.takeLast(2).joinToString("\n")

    var text = styleText
    if (text.isBlank()) {
        text = extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
    }
    if (text.isBlank()) {
        text = extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
    }
    if (text.isBlank() && joinedLines.isNotEmpty()) {
        text = joinedLines
    }
    if (text.isBlank()) {
        text = extras.getCharSequence(android.app.Notification.EXTRA_SUMMARY_TEXT)?.toString().orEmpty()
    }
    if (text.isBlank()) {
        text = extras.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
    }
    if (conversationTitle.isNotEmpty() && styleSender.isNotEmpty() && styleSender != conversationTitle) {
        text = "$styleSender: $text"
    }
    return NotificationContent(title, text)
}

private fun StatusBarNotification.hasText(): Boolean =
    contentOf(notification).text.isNotBlank()

private val FORWARD_NOISE_MARKERS = listOf(
    "app-schutz",
    "telefon wird gescannt",
    "usb zur dateiübertragung",
    "tippe für weitere usb-optionen"
)

private fun isForwardNoise(title: String, text: String): Boolean {
    val haystack = "$title $text".lowercase()
    return FORWARD_NOISE_MARKERS.any { haystack.contains(it) }
}

class WhatsAppNotificationListener : NotificationListenerService() {

    @Volatile
    private var listenerConnected = false

    private val serviceJob = SupervisorJob()
    private val forwardScope = CoroutineScope(Dispatchers.IO + serviceJob)

    private var pendingForwardJob: Job? = null
    private var lastForwardTime = 0L

    companion object {
        private const val FORWARD_DEBOUNCE_MS = 500L

        private var instance: WeakReference<WhatsAppNotificationListener>? = null

        private val cleanupHandler = Handler(Looper.getMainLooper())

        fun scheduleOwnAutoGroupCleanup(delayMs: Long = 1_500L) {
            cleanupHandler.postDelayed({ cleanupOwnAutoGroupSummaries() }, delayMs)
        }

        fun cleanupOwnAutoGroupSummaries() {
            val svc = instance?.get() ?: return
            if (!svc.listenerConnected) return
            try {
                val active = svc.activeNotifications ?: return
                NotificationAutoGroupCleanup.cleanup(active, BuildConfig.APPLICATION_ID) { summary ->
                    svc.cancelNotification(summary.key)
                }
            } catch (_: Exception) {
            }
        }

        fun forwardNotificationsToLaptop1() {
            val svc = instance?.get() ?: return
            if (!svc.listenerConnected) return
            try {
                svc.activeNotifications?.let {
                    svc.forwardNotificationsToLaptop(it, svc.packageManager)
                }
            } catch (_: SecurityException) {
            }
        }

        fun cancelExternalNotification(notificationId: Int): Boolean {
            val svc = instance?.get() ?: return false
            if (!svc.listenerConnected) return false
            try {
                val activeNotifs = svc.activeNotifications ?: return false
                val targetSbn = activeNotifs.find { it.id == notificationId }
                if (targetSbn != null) {
                    svc.cancelNotification(targetSbn.key)
                    Log.d("MessageListener", "Successfully cancelled notification with ID: $notificationId (key: ${targetSbn.key})")
                    return true
                }
            } catch (e: Exception) {
                Log.w("MessageListener", "Failed to cancel notification with ID $notificationId: ${e.message}")
            }
            return false
        }

        fun cancelExternalNotificationByKey(key: String): Boolean {
            val svc = instance?.get() ?: return false
            return svc.listenerConnected && try {
                val exists = svc.activeNotifications?.any { it.key == key } == true
                if (exists) {
                    svc.cancelNotification(key)
                    Log.d("MessageListener", "Successfully cancelled notification by key: $key")
                    true
                } else {
                    false
                }
            } catch (e: Exception) {
                Log.w("MessageListener", "Failed to cancel notification by key $key: ${e.message}")
                false
            }
        }
    }

    private fun forwardNotificationsToLaptop(
        notifications: Array<StatusBarNotification>,
        packageManager: PackageManager
    ) {
        if (!isLaptopConnected || !prvt()) return
        pendingForwardJob?.cancel()
        pendingForwardJob = forwardScope.launch {
            val now = System.currentTimeMillis()
            val timeSinceLast = now - lastForwardTime
            if (timeSinceLast < FORWARD_DEBOUNCE_MS) {
                delay((FORWARD_DEBOUNCE_MS - timeSinceLast).milliseconds)
            }
            lastForwardTime = System.currentTimeMillis()

            val jsonArray = org.json.JSONArray()
            val relevant = notifications
                .filter { it.packageName != BuildConfig.APPLICATION_ID && it.packageName != "com.android.systemui" }
            val packagesWithChildren = relevant
                .filter { !it.isGroupSummary() && it.hasText() }
                .map { it.packageName }
                .toSet()

            relevant
                .filter { !(it.isGroupSummary() && it.packageName in packagesWithChildren) }
                .sortedByDescending { it.postTime }
                .forEach { sbn ->
                    val content = contentOf(sbn.notification)
                    val title = content.title
                    val text = content.text
                    if (title.isBlank() && text.isBlank()) return@forEach
                    if (isForwardNoise(title, text)) return@forEach

                    val appName = try {
                        packageManager.getApplicationLabel(
                            packageManager.getApplicationInfo(
                                sbn.packageName,
                                PackageManager.GET_META_DATA
                            )
                        ).toString()
                    } catch (_: Exception) {
                        sbn.packageName
                    }

                    jsonArray.put(org.json.JSONObject().apply {
                        put("app", appName)
                        put("title", title)
                        put("text", text)
                        put("time", sbn.postTime)
                        put("id", sbn.id)
                        put("package", sbn.packageName)
                        put("category", sbn.notification.category ?: "")
                        put("ongoing", (sbn.notification.flags and android.app.Notification.FLAG_ONGOING_EVENT) != 0)
                        put("actions", org.json.JSONArray(sbn.notification.actions?.map { it.title.toString() } ?: emptyList<String>()))
                        put("key", sbn.key)
                    })
                }

            val targetIp = laptopIp.ifEmpty { null } ?: return@launch
            try {
                lanSendToLaptop(
                    this@WhatsAppNotificationListener,
                    payload = jsonArray.toString().toByteArray(Charsets.UTF_8),
                    port = NOTIFICATION_PORT,
                    expectResponse = false,
                    timeoutMs = 3_000
                )
                onPcCallSuccess()
                LogThrottle.recovered("NotifForwarder", "notif-forward", "✅ $targetIp: Benachrichtigungsweiterleitung wieder erreichbar")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogThrottle.warnOnceUntilRecovered("NotifForwarder", "notif-forward", "❌ $targetIp: ${e.message}")
                onPcCallFailure(this@WhatsAppNotificationListener)
            }
        }
    }

    override fun onDestroy() {
        serviceJob.cancel()
        listenerConnected = false
        if (instance?.get() === this) {
            instance?.clear()
            instance = null
        }
        pendingForwardJob?.cancel()
        pendingForwardJob = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!prvt() || !isWhForwardingEnabled()) return
        try {
            super.onNotificationPosted(sbn)

            if (sbn.packageName != BuildConfig.APPLICATION_ID && sbn.packageName != "com.android.systemui") {
                if (sbn.hasProgressBar()) {
                    Log.d(
                        "NotifForwarder",
                        "skip progress notification ${sbn.packageName} key=${sbn.key}"
                    )
                } else if (listenerConnected) {
                    try {
                        activeNotifications?.let {
                            forwardNotificationsToLaptop(
                                it,
                                packageManager
                            )
                        }
                    } catch (se: SecurityException) {
                        Log.w(
                            "MessageListener",
                            "getActiveNotifications not allowed yet: ${se.message}"
                        )
                    }
                }
            }
        } catch (_: DeadObjectException) {
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName == BuildConfig.APPLICATION_ID &&
            sbn.id != QuietHoursNotificationService.NOTIFICATION_ID &&
            (sbn.notification.flags and android.app.Notification.FLAG_FOREGROUND_SERVICE) == 0
        ) {
            scheduleOwnAutoGroupCleanup()
        }
        if (!prvt() || !isWhForwardingEnabled()) return
        try {
            super.onNotificationRemoved(sbn)

            if (sbn.packageName != BuildConfig.APPLICATION_ID &&
                sbn.packageName != "com.android.systemui" &&
                sbn.packageName != "com.google.android.gms.supervision" &&
                sbn.packageName != "com.spotify.music"
            ) {
                if (listenerConnected) {
                    try {
                        activeNotifications?.let {
                            forwardNotificationsToLaptop(
                                it,
                                packageManager
                            )
                        }
                    } catch (se: SecurityException) {
                        Log.w(
                            "MessageListener",
                            "getActiveNotifications not allowed yet: ${se.message}"
                        )
                    }
                }
            }
        } catch (_: DeadObjectException) {
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        listenerConnected = true
        instance = WeakReference(this)
        scheduleOwnAutoGroupCleanup(600L)
        com.tabslify.tabs.mediaplayer.SpotifyPlaybackTracker.start(applicationContext)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        listenerConnected = false
        instance = null
        com.tabslify.tabs.mediaplayer.SpotifyPlaybackTracker.stop()
    }

    private fun isWhForwardingEnabled(): Boolean {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        return prefs.getBoolean("services_master", true) && prefs.getBoolean("service_wh", false)
    }
}
