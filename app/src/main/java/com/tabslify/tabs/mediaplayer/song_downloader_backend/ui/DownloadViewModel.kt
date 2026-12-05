package com.tabslify.tabs.mediaplayer.song_downloader_backend.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.tNotify
import com.tabslify.services.MediaPlayerService
import com.tabslify.tabs.mediaplayer.song_downloader_backend.domain.DownloadRepository
import com.tabslify.tabs.mediaplayer.song_downloader_backend.domain.DownloadState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.Closeable

class DownloadViewModel(
    private val repository: DownloadRepository,
    context: Context,
    private val httpClient: Closeable? = null
) : ViewModel() {

    private val appContext: Context = context.applicationContext

    override fun onCleared() {
        runCatching { httpClient?.close() }
            .onFailure { Log.w(TAG, "HTTP-Client konnte nicht geschlossen werden", it) }
    }

    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()

    private var aiDecision: CompletableDeferred<Boolean>? = null

    fun startDownload(url: String) {
        viewModelScope.launch {
            repository.downloadTrack(url) { awaitAiDecision() }.collect { state ->
                _downloadState.value = state
                if (state is DownloadState.Success) {
                    showSongDownloadedNotification(state)
                }
            }
        }
    }

    private suspend fun awaitAiDecision(): Boolean {
        val pending = CompletableDeferred<Boolean>()
        aiDecision = pending
        _downloadState.value = DownloadState.NeedsAiDecision
        return try {
            pending.await()
        } finally {
            aiDecision = null
        }
    }

    fun answerAiDecision(downloadAnyway: Boolean) {
        aiDecision?.complete(downloadAnyway)
    }

    companion object {
        private const val TAG = "DownloadViewModel"
        const val DOWNLOAD_CHANNEL_ID = "song_download_channel"
    }

    private fun showSongDownloadedNotification(state: DownloadState.Success) {
        ensureDownloadChannel()
        val songPath = resolveSongPath(state)

        val playBase = Intent(appContext, MediaPlayerService::class.java)
        playBase.action = MediaPlayerService.ACTION_PLAY_ALL_SONGS_AT_INDEX
        playBase.putExtra(MediaPlayerService.EXTRA_SONG_PATH, songPath)
        playBase.setPackage(appContext.packageName)
        val pendingIntent = PendingIntent.getForegroundService(
            appContext, state.trackId.hashCode(), playBase,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(appContext, DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("✓ Song heruntergeladen")
            .setContentText(state.note?.let { "${state.artist} – ${state.title}\n$it" }
                ?: "${state.artist} – ${state.title}")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        tNotify(appContext, state.trackId.hashCode(), notification)
    }

    private fun ensureDownloadChannel() {
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(DOWNLOAD_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    DOWNLOAD_CHANNEL_ID,
                    "Song-Downloads",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Meldet fertige Song-Downloads"
                }
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveSongPath(state: DownloadState.Success): String {
        appContext.contentResolver.query(
            state.fileUri,
            arrayOf(MediaStore.Audio.Media.DATA),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                if (idx != -1) cursor.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        return "${
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        }/Tabslify/${state.fileName}"
    }
}
