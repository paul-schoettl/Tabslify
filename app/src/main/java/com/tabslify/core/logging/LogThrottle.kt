package com.tabslify.core.logging

import java.util.concurrent.ConcurrentHashMap

object LogThrottle {

    private const val DEFAULT_WINDOW_MS = 15 * 60_000L

    private val lastLoggedAt = ConcurrentHashMap<String, Long>()
    private val openEpisodes = ConcurrentHashMap<String, Boolean>()

    fun warn(
        tag: String,
        key: String,
        message: String,
        windowMs: Long = DEFAULT_WINDOW_MS,
        throwable: Throwable? = null
    ) {
        val now = System.currentTimeMillis()
        if (!allowWindow(key, windowMs, now)) return
        if (throwable == null) Log.w(tag, message) else Log.w(tag, message, throwable)
    }

    fun error(
        tag: String,
        key: String,
        message: String,
        windowMs: Long = DEFAULT_WINDOW_MS,
        throwable: Throwable? = null
    ) {
        val now = System.currentTimeMillis()
        if (!allowWindow(key, windowMs, now)) return
        if (throwable == null) Log.e(tag, message) else Log.e(tag, message, throwable)
    }

    fun warnOnceUntilRecovered(tag: String, key: String, message: String) {
        if (!openEpisode(key)) return
        Log.w(tag, message)
    }

    fun recovered(tag: String, key: String, message: String) {
        if (!closeEpisode(key)) return
        Log.i(tag, message)
    }

    private fun allowWindow(key: String, windowMs: Long, now: Long): Boolean {
        val last = lastLoggedAt[key]
        if (last != null && !windowElapsed(last, now, windowMs)) return false
        lastLoggedAt[key] = now
        return true
    }

    private fun openEpisode(key: String): Boolean = openEpisodes.putIfAbsent(key, true) == null

    private fun closeEpisode(key: String): Boolean = openEpisodes.remove(key) != null

    internal fun windowElapsed(last: Long, now: Long, windowMs: Long): Boolean =
        now < last || now - last >= windowMs
}
