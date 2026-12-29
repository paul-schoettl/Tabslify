package com.tabslify.tabs.tiktok

import android.content.Context
import com.tabslify.core.logging.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object TikTokImageStore {

    private const val TAG = "TikTokBild"
    private const val ORDNER = "tiktok_bilder"
    private const val ENDUNG = ".img"
    private const val TEIL_ENDUNG = ".teil"
    private const val MAX_DATEIEN = 300

    private val locks = ConcurrentHashMap<String, Mutex>()
    private val downloadSlots = Semaphore(2)

    fun keyFor(message: TikTokMessage): String {
        val id = message.id.replace(Regex("[^A-Za-z0-9_-]"), "_").take(100)
        return when {
            message.mediaKind == "sticker" && message.mediaUrl.isNotEmpty() -> {
                val path = runCatching { java.net.URI(message.mediaUrl).rawPath }
                    .getOrNull()?.takeIf { it.isNotEmpty() && it != "/" }
                stickerKey(path ?: message.mediaUrl.substringBefore('?'))
            }
            message.mediaKind == "video" && message.mediaVid.isNotEmpty() -> {
                "cover-" + message.mediaVid.replace(Regex("[^A-Za-z0-9_-]"), "_")
            }
            message.mediaKind == "video" -> "video-cover-$id"
            message.mediaKind == "photo" -> "photo-$id"
            else -> "img-$id"
        }
    }

    private fun stickerKey(source: String): String {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(source.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(32)
        return "sticker-$hash"
    }

    suspend fun loadPreview(context: Context, message: TikTokMessage): String {
        val key = keyFor(message)
        val sticker = message.mediaKind == "sticker"
        val legacyKey = if (sticker) stickerKey(message.mediaUrl.substringBefore('?')) else ""
        val cached = load(context, key, message.mediaUrl, message.mediaKey, message.convId, legacyKey)
        if (cached.isNotEmpty() || !sticker || message.mediaStream == message.mediaUrl) return cached
        return load(context, key, message.mediaStream, message.mediaKey, message.convId)
    }

    fun folder(context: Context): File =
        File(context.cacheDir, ORDNER).apply { if (!exists()) mkdirs() }

    fun file(context: Context, messageId: String): File =
        File(folder(context), fileName(messageId))

    fun fileName(messageId: String): String =
        messageId.replace(Regex("[^A-Za-z0-9_-]"), "_") + ENDUNG

    fun existsLocal(context: Context, messageId: String): Boolean =
        messageId.isNotEmpty() && file(context, messageId).let { it.exists() && it.length() > 0L }

    fun path(context: Context, messageId: String): String =
        if (existsLocal(context, messageId)) file(context, messageId).absolutePath else ""

    suspend fun load(
        context: Context,
        messageId: String,
        url: String,
        keyHex: String,
        convId: String = "",
        legacyKey: String = ""
    ): String = withContext(Dispatchers.IO) {
        if (messageId.isEmpty()) return@withContext ""
        val app = context.applicationContext
        locks.computeIfAbsent(messageId) { Mutex() }.withLock {
            if (existsLocal(app, messageId)) return@withLock file(app, messageId).absolutePath
            val target = file(app, messageId)
            val part = File(target.parentFile, target.name + TEIL_ENDUNG)
            val legacy = legacyKey.takeIf { it.isNotEmpty() && it != messageId }
                ?.let { file(app, it) }?.takeIf { it.isFile && it.length() > 0L }
            if (legacy != null) {
                val copied = runCatching {
                    legacy.copyTo(part, overwrite = true)
                    part.renameTo(target)
                }.getOrDefault(false)
                if (copied) return@withLock target.absolutePath
                deleteBestEffort(part, "Bild-Teildatei nicht löschbar")
            }
            if (url.isEmpty()) return@withLock ""
            val raw = downloadSlots.withPermit { fetch(app, url) }
            if (raw == null) {
                if (convId.isNotEmpty()) {
                    Log.i(TAG, "Bild $messageId nicht ladbar, hole frische URL")
                    TikTokDmClient.renewMediaUrl(app, convId)
                }
                return@withLock ""
            }
            val bytes = if (keyHex.isEmpty()) raw else decrypt(raw, keyHex)
            if (bytes == null) {
                Log.w(TAG, "Bild $messageId nicht entschluesselbar")
                return@withLock ""
            }
            try {
                part.outputStream().use { it.write(bytes) }
                if (part.length() <= 0L) {
                    part.delete()
                    return@withLock ""
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    deleteBestEffort(part, "Bild-Teildatei nicht löschbar")
                }
                cleanup(app)
                Log.i(TAG, "Bild $messageId geladen: ${target.length()} B")
                target.absolutePath
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Bild $messageId fehlgeschlagen: ${error.message}")
                deleteBestEffort(part, "Bild-Teildatei nicht löschbar")
                ""
            }
        }
    }

    private suspend fun fetch(context: Context, url: String): ByteArray? {
        var cookie = TikTokCookieRepository.cachedCookie(context)
        var bytes = fetchWith(url, cookie)
        if (bytes == null && cookie.isNotEmpty()) {
            val fresh = runCatching { TikTokCookieRepository.refresh(context) }.getOrElse { error ->
                if (error is CancellationException) throw error
                null
            }
            if (fresh != null && fresh.cookie != cookie) {
                cookie = fresh.cookie
                bytes = fetchWith(url, cookie)
            }
        }
        return bytes
    }

    private fun fetchWith(url: String, cookie: String): ByteArray? {
        var verbindung: HttpURLConnection? = null
        val tiktok = url.contains("tiktok", ignoreCase = true)
        return try {
            verbindung = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", TikTokOfflineDownloader.APP_USER_AGENT)
                setRequestProperty("Referer", TikTokOfflineDownloader.REFERER)
                if (tiktok && cookie.isNotEmpty()) setRequestProperty("Cookie", cookie)
            }
            val code = verbindung.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "Bild HTTP $code")
                return null
            }
            verbindung.inputStream.use { it.readBytes() }
        } catch (error: Exception) {
            Log.w(TAG, "Bild Download fehlgeschlagen: ${error.message}")
            null
        } finally {
            try {
                verbindung?.disconnect()
            } catch (error: Exception) {
                Log.w(TAG, "Bild-Verbindung nicht trennbar: ${error.message}")
            }
        }
    }

    private fun decrypt(daten: ByteArray, keyHex: String): ByteArray? = runCatching {
        if (daten.size <= 12 || keyHex.length < 64) return null
        val key = ByteArray(keyHex.length / 2) {
            ((keyHex[it * 2].digitToInt(16) shl 4) or keyHex[it * 2 + 1].digitToInt(16)).toByte()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, daten.copyOfRange(0, 12))
        )
        cipher.doFinal(daten.copyOfRange(12, daten.size))
    }.getOrNull()

    private fun cleanup(context: Context) {
        val alle = folder(context).listFiles()?.filter { it.isFile } ?: return
        if (alle.size <= MAX_DATEIEN) return
        alle.sortedBy { it.lastModified() }
            .take(alle.size - MAX_DATEIEN)
            .forEach { deleteBestEffort(it, "Altes Bild nicht löschbar") }
    }

    private fun deleteBestEffort(file: File, operation: String) {
        try {
            if (!file.delete() && file.exists()) {
                Log.w(TAG, "$operation: ${file.name}")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "$operation ${file.name}: ${error.message}")
        }
    }
}
