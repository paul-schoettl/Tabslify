package com.tabslify.core.functions

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tabslify.core.activities.MainActivity
import com.tabslify.core.objects.Config
import com.tabslify.quiethoursnotificationhelper.laptopIp
import com.tabslify.quiethoursnotificationhelper.laptopName
import com.tabslify.tabs.audiorecordertab.AudioForegroundService

const val EXTRA_MIC_STREAM_START = "mic_stream_start"

object MicStreamState {
    @Volatile
    var streaming: Boolean = false
}

private const val MIC_STREAM_CHANNEL = "phone_mic_stream"
private const val MIC_STREAM_TAP_ID = 40003

private fun micHost(raw: String): String {
    if (!raw.contains('|')) return raw.trim()
    val parts = raw.split('|')
    return parts.firstOrNull { it.matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")) }
        ?: parts.getOrNull(1)?.trim()
        ?: raw.trim()
}

fun tryStartMicStreamService(context: Context, host: String, port: Int, pcName: String): Boolean {
    return try {
        val intent = Intent(context, AudioForegroundService::class.java).apply {
            putExtra("streamMic", true)
            putExtra("host", host)
            putExtra("port", port)
            putExtra("pcName", pcName)
        }
        ContextCompat.startForegroundService(context, intent)
        true
    } catch (_: Exception) {
        false
    }
}

fun startMicStreamNow(context: Context): Boolean {
    if (MicStreamState.streaming) return true
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
        PackageManager.PERMISSION_GRANTED
    ) return false
    val host = micHost(laptopIp)
    if (host.isEmpty()) return false
    return tryStartMicStreamService(context, host, Config.MIC_STREAM_PORT, laptopName)
}

fun postMicStreamTapNotification(context: Context): Boolean {
    return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED && try {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(MIC_STREAM_CHANNEL, "Handy-Mikrofon", NotificationManager.IMPORTANCE_HIGH)
        )
        val tap = PendingIntent.getActivity(
            context,
            MIC_STREAM_TAP_ID,
            Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_MIC_STREAM_START, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, MIC_STREAM_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("🎤 Handy-Mikrofon")
            .setContentText("Tippen zum Freigeben")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .build()
        manager.notify(MIC_STREAM_TAP_ID, notification)
        true
    } catch (_: Exception) {
        false
    }
}

fun cancelMicStreamNotification(context: Context) {
    try {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(MIC_STREAM_TAP_ID)
    } catch (_: Exception) {
    }
}
