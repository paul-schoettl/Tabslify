package com.tabslify.tabs.tiktok

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

@OptIn(UnstableApi::class)
internal object TikTokVideoWarm {
    private const val TTL_MS = 300_000L
    private data class Entry(
        val key: String,
        val urls: List<String>,
        val cookie: String,
        val player: ExoPlayer,
        val at: Long
    )

    private var entry: Entry? = null
    private var activeKey: String = ""

    fun warm(context: Context, key: String, urls: List<String>, cookie: String) {
        if (key.isEmpty() || urls.isEmpty()) return
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (activeKey == key) return
            val existing = entry
            if (existing != null && existing.key == key && existing.urls == urls &&
                existing.cookie == cookie && now - existing.at < TTL_MS
            ) {
                return
            }
            releaseEntry()
            val dataSource = DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(
                    mapOf(
                        "Cookie" to cookie,
                        "User-Agent" to TikTokOfflineDownloader.APP_USER_AGENT,
                        "Referer" to TikTokOfflineDownloader.REFERER
                    )
                )
            val player = ExoPlayer.Builder(context.applicationContext)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
                .setLoadControl(
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(15_000, 50_000, 1_000, 1_500)
                        .build()
                )
                .build()
            player.repeatMode = Player.REPEAT_MODE_ONE
            player.playWhenReady = false
            player.setMediaItem(MediaItem.fromUri(urls.first()))
            player.prepare()
            entry = Entry(key, urls, cookie, player, now)
        }
    }

    fun take(context: Context, key: String, urls: List<String>, cookie: String): ExoPlayer? {
        if (key.isEmpty() || urls.isEmpty()) return null
        val now = System.currentTimeMillis()
        synchronized(this) {
            val existing = entry ?: return null
            if (existing.player.playerError != null) {
                releaseEntry()
                return null
            }
            if (existing.key != key || existing.urls != urls || existing.cookie != cookie ||
                now - existing.at >= TTL_MS
            ) {
                releaseEntry()
                return null
            }
            entry = null
            activeKey = key
            return existing.player
        }
    }

    fun activate(key: String) {
        if (key.isNotEmpty()) synchronized(this) { activeKey = key }
    }

    fun release(key: String) {
        synchronized(this) {
            if (activeKey == key) activeKey = ""
        }
    }

    fun clear() {
        synchronized(this) {
            releaseEntry()
        }
    }

    private fun releaseEntry() {
        entry?.player?.release()
        entry = null
    }
}
