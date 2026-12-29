package com.tabslify.tabs.tiktok

import java.net.URLDecoder

internal fun videoUrlExpiry(url: String): Long? {
    val query = url.substringAfter('?', "")
    if (query.isEmpty()) return null
    for (part in query.split('&')) {
        val separator = part.indexOf('=')
        if (separator <= 0) continue
        val name = part.substring(0, separator).lowercase()
        if (name !in setOf("expire", "expires", "exp", "x-expires", "deadline")) continue
        val raw = runCatching { URLDecoder.decode(part.substring(separator + 1), "UTF-8") }.getOrNull()
            ?: continue
        var value = raw.toDoubleOrNull() ?: continue
        if (value >= 1_000_000_000.0 && value < 10_000_000_000.0) value *= 1000.0
        if (value >= 1_000_000_000_000.0 && value < 10_000_000_000_000.0) return value.toLong()
    }
    return null
}

internal fun usableVideoUrls(urls: List<String>, now: Long = System.currentTimeMillis()): List<String> =
    urls.distinct().filter { url ->
        url.startsWith("https://") && (videoUrlExpiry(url)?.let { it > now + 5_000L } ?: true)
    }
