package com.tabslify.quiethoursnotificationhelper

import android.content.Context
import android.net.Network
import android.util.Base64
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.Config
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.min

internal object LanProtocol {
    val MAGIC = "TSL1".toByteArray(Charsets.US_ASCII)
    const val VERSION = 1
    const val HEADER_SIZE = 41
    const val FLAG_FINAL = 0x01
    const val DIR_PC2PHONE = 1
    const val DIR_PHONE2PC = 2
    const val MAX_CHUNK_PLAIN = 64 * 1024
    const val MAX_FRAME_CIPHERTEXT = MAX_CHUNK_PLAIN + 16
    const val TIMESTAMP_WINDOW_MS = 60_000L
    const val REPLAY_TTL_MS = 180_000L
    const val MAX_CACHE_ENTRIES = 8192
    const val DEFAULT_MAX_MESSAGE_BYTES = 64 * 1024 * 1024
    const val DEFAULT_MAX_REQUEST_BYTES = 16 * 1024 * 1024
}

internal class LanMessage(val payload: ByteArray, val root: ByteArray)

private val lanLogTimes = ConcurrentHashMap<String, Long>()

private fun lanWarnThrottled(key: String, message: String, windowMs: Long = 10 * 60_000L) {
    val now = System.currentTimeMillis()
    val last = lanLogTimes[key] ?: 0L
    if (now - last < windowMs) return
    lanLogTimes[key] = now
    Log.w("CLOUDSA", message)
}

internal fun lanSha256(data: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(data)

internal fun lanHmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
}

internal fun lanHkdf32(ikm: ByteArray, info: String): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
    val prk = mac.doFinal(ikm)
    mac.init(SecretKeySpec(prk, "HmacSHA256"))
    mac.update(info.toByteArray(Charsets.UTF_8))
    mac.update(1)
    return mac.doFinal().copyOf(32)
}

internal fun lanHex(bytes: ByteArray): String {
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xFF))
    return sb.toString()
}

internal fun lanUnhex(text: String): ByteArray? {
    if (text.length % 2 != 0) return null
    return try {
        ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    } catch (_: Exception) {
        null
    }
}

internal fun lanB64UrlEncode(bytes: ByteArray): String =
    Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

internal fun lanB64UrlDecode(text: String): ByteArray? {
    val padded = text + "=".repeat((4 - text.length % 4) % 4)
    return runCatching { Base64.decode(padded, Base64.URL_SAFE or Base64.NO_WRAP) }.getOrNull()
}

internal fun lanRootFromEcdh(sharedSecret: ByteArray, sidHex: String): ByteArray =
    lanHkdf32(sharedSecret, "tabslify-lan-root-v1|$sidHex")

internal fun lanKid(root: ByteArray): ByteArray =
    lanSha256("tabslify-lan-kid-v1".toByteArray(Charsets.UTF_8) + root).copyOfRange(0, 8)

internal fun lanPortKey(root: ByteArray, port: Int, direction: Int): ByteArray {
    val dir = if (direction == LanProtocol.DIR_PC2PHONE) "pc2phone" else "phone2pc"
    return lanHkdf32(root, "tabslify-lan-v1|$dir|port=$port")
}

internal data class LanEcdhKeyPair(val privateKey: PrivateKey, val publicKeySpki: ByteArray)

internal fun lanGenerateEcdhKeyPair(): LanEcdhKeyPair {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(ECGenParameterSpec("secp256r1"))
    val pair: KeyPair = generator.generateKeyPair()
    return LanEcdhKeyPair(pair.private, pair.public.encoded)
}

internal fun lanParseEcdhPublic(spki: ByteArray): java.security.PublicKey? =
    runCatching {
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))
    }.getOrNull()

internal fun lanEcdhSharedSecret(privateKey: PrivateKey, peerSpki: ByteArray): ByteArray? {
    val peer = lanParseEcdhPublic(peerSpki) ?: return null
    return runCatching {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peer, true)
        val raw = agreement.generateSecret()
        val normalized = ByteArray(32)
        val source = if (raw.size > 32) raw.copyOfRange(raw.size - 32, raw.size) else raw
        System.arraycopy(source, 0, normalized, 32 - source.size, source.size)
        normalized
    }.getOrNull()
}

internal fun lanEncryptBlob(key: ByteArray, aad: ByteArray, plaintext: ByteArray): String {
    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    cipher.updateAAD(aad)
    val encrypted = cipher.doFinal(plaintext)
    val out = ByteArray(12 + encrypted.size)
    System.arraycopy(iv, 0, out, 0, 12)
    System.arraycopy(encrypted, 0, out, 12, encrypted.size)
    return lanB64UrlEncode(out)
}

internal fun lanDecryptBlob(key: ByteArray, aad: ByteArray, encoded: String): ByteArray? {
    val raw = lanB64UrlDecode(encoded) ?: return null
    if (raw.size < 12 + 16) return null
    val iv = raw.copyOfRange(0, 12)
    val body = raw.copyOfRange(12, raw.size)
    return runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        cipher.doFinal(body)
    }.getOrNull()
}

private object LanReplayCache {
    private val seen = LinkedHashMap<String, Long>(128, 0.75f, false)

    @Synchronized
    fun accept(key: String, now: Long): Boolean {
        val iterator = seen.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value < now) iterator.remove() else break
        }
        if (seen.containsKey(key)) return false
        if (seen.size >= LanProtocol.MAX_CACHE_ENTRIES) {
            seen.remove(seen.entries.iterator().next().key)
        }
        seen[key] = now + LanProtocol.REPLAY_TTL_MS
        return true
    }
}

private fun lanSealFrame(
    root: ByteArray,
    port: Int,
    direction: Int,
    flags: Int,
    timestamp: Long,
    plaintext: ByteArray
): ByteArray {
    require(plaintext.size <= LanProtocol.MAX_CHUNK_PLAIN)
    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val cipherLength = plaintext.size + 16
    val header = ByteBuffer.allocate(LanProtocol.HEADER_SIZE).order(ByteOrder.BIG_ENDIAN).apply {
        put(LanProtocol.MAGIC)
        put(LanProtocol.VERSION.toByte())
        put(flags.toByte())
        putShort(port.toShort())
        put(direction.toByte())
        put(lanKid(root))
        putLong(timestamp)
        put(iv)
        putInt(cipherLength)
    }.array()
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(lanPortKey(root, port, direction), "AES"), GCMParameterSpec(128, iv))
    cipher.updateAAD(header)
    val encrypted = cipher.doFinal(plaintext)
    val frame = ByteArray(header.size + encrypted.size)
    System.arraycopy(header, 0, frame, 0, header.size)
    System.arraycopy(encrypted, 0, frame, header.size, encrypted.size)
    return frame
}

private fun lanOpenFrame(root: ByteArray, port: Int, direction: Int, header: ByteArray, ciphertext: ByteArray): ByteArray? {
    val iv = header.copyOfRange(25, 37)
    return runCatching {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(lanPortKey(root, port, direction), "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(header)
        cipher.doFinal(ciphertext)
    }.getOrNull()
}

private fun lanReadFully(input: InputStream, buffer: ByteArray): Boolean {
    var offset = 0
    while (offset < buffer.size) {
        val read = input.read(buffer, offset, buffer.size - offset)
        if (read < 0) return false
        offset += read
    }
    return true
}

internal fun lanReadMessage(
    input: InputStream,
    expectedPort: Int,
    expectedDirection: Int,
    maxTotalBytes: Int = LanProtocol.DEFAULT_MAX_REQUEST_BYTES,
    resolveRoot: (ByteArray) -> ByteArray?
): LanMessage? {
    val output = ByteArrayOutputStream()
    var messageRoot: ByteArray? = null
    var messageKid: ByteArray? = null
    val header = ByteArray(LanProtocol.HEADER_SIZE)
    while (true) {
        if (!lanReadFully(input, header)) return null
        if (!header.copyOfRange(0, 4).contentEquals(LanProtocol.MAGIC)) return null
        if ((header[4].toInt() and 0xFF) != LanProtocol.VERSION) return null
        val flags = header[5].toInt() and 0xFF
        if (flags and LanProtocol.FLAG_FINAL.inv() != 0) return null
        val port = ByteBuffer.wrap(header, 6, 2).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF
        if (port != expectedPort) return null
        val direction = header[8].toInt() and 0xFF
        if (direction != expectedDirection) return null
        val kid = header.copyOfRange(9, 17)
        val timestamp = ByteBuffer.wrap(header, 17, 8).order(ByteOrder.BIG_ENDIAN).long
        val now = System.currentTimeMillis()
        if (abs(now - timestamp) > LanProtocol.TIMESTAMP_WINDOW_MS) return null
        val iv = header.copyOfRange(25, 37)
        val length = ByteBuffer.wrap(header, 37, 4).order(ByteOrder.BIG_ENDIAN).int
        if (length < 16 || length > LanProtocol.MAX_FRAME_CIPHERTEXT) return null
        val ciphertext = ByteArray(length)
        if (!lanReadFully(input, ciphertext)) return null
        val root = resolveRoot(kid) ?: return null
        if (messageRoot == null) {
            messageRoot = root
            messageKid = kid
        } else if (messageKid != null && !kid.contentEquals(messageKid)) {
            return null
        }
        val decrypted = lanOpenFrame(root, port, direction, header, ciphertext) ?: return null
        val replayKey = lanHex(kid) + ":" + expectedPort + ":" + expectedDirection + ":" + lanHex(iv)
        if (!LanReplayCache.accept(replayKey, now)) return null
        if (output.size() + decrypted.size > maxTotalBytes) return null
        output.write(decrypted)
        if ((flags and LanProtocol.FLAG_FINAL) != 0) {
            return LanMessage(output.toByteArray(), messageRoot)
        }
    }
}

internal fun lanWriteMessage(
    output: OutputStream,
    port: Int,
    direction: Int,
    root: ByteArray,
    payload: ByteArray
) {
    val timestamp = System.currentTimeMillis()
    if (payload.isEmpty()) {
        output.write(lanSealFrame(root, port, direction, LanProtocol.FLAG_FINAL, timestamp, ByteArray(0)))
    } else {
        var offset = 0
        while (offset < payload.size) {
            val end = min(offset + LanProtocol.MAX_CHUNK_PLAIN, payload.size)
            val chunk = payload.copyOfRange(offset, end)
            val flags = if (end >= payload.size) LanProtocol.FLAG_FINAL else 0
            output.write(lanSealFrame(root, port, direction, flags, timestamp, chunk))
            offset = end
        }
    }
    output.flush()
}

internal suspend fun handleLanConnection(
    client: Socket,
    context: Context,
    port: Int,
    maxRequestBytes: Int = LanProtocol.DEFAULT_MAX_REQUEST_BYTES,
    inputStream: InputStream? = null,
    handler: suspend (LanMessage) -> ByteArray
) {
    client.soTimeout = 10_000
    val input = BufferedInputStream(inputStream ?: client.getInputStream())
    val request = lanReadMessage(input, port, LanProtocol.DIR_PC2PHONE, maxRequestBytes) { kid ->
        resolveLanRootByKid(context, kid)
    }
    if (request == null) {
        lanWarnThrottled("lan-envelope-$port", "Ungültiger verschlüsselter Request auf Port $port abgelehnt")
        return
    }
    val response = handler(request)
    val output = client.getOutputStream()
    lanWriteMessage(output, port, LanProtocol.DIR_PHONE2PC, request.root, response)
}

internal fun lanSendMessage(
    root: ByteArray,
    ip: String,
    port: Int,
    direction: Int,
    payload: ByteArray,
    expectResponse: Boolean = true,
    timeoutMs: Int = 8_000,
    maxResponseBytes: Int = LanProtocol.DEFAULT_MAX_MESSAGE_BYTES,
    network: Network? = null
): ByteArray? {
    val socket = network?.socketFactory?.createSocket() ?: Socket()
    socket.use {
        it.connect(InetSocketAddress(ip, port), 3_000)
        it.soTimeout = timeoutMs
        val output = it.getOutputStream()
        lanWriteMessage(output, port, direction, root, payload)
        it.shutdownOutput()
        if (!expectResponse) return null
        val input = BufferedInputStream(it.getInputStream())
        val responseDirection = if (direction == LanProtocol.DIR_PC2PHONE) LanProtocol.DIR_PHONE2PC else LanProtocol.DIR_PC2PHONE
        val expectedKid = lanKid(root)
        val message = lanReadMessage(input, port, responseDirection, maxResponseBytes) { kid ->
            if (kid.contentEquals(expectedKid)) root else null
        }
        if (message == null) {
            throw java.io.IOException("LAN-Antwort ungültig")
        }
        return message.payload
    }
}

internal suspend fun lanSendMessageAsync(
    context: Context,
    pcName: String,
    ip: String,
    port: Int,
    direction: Int,
    payload: ByteArray,
    expectResponse: Boolean = true,
    timeoutMs: Int = 8_000
): ByteArray? = withContext(Dispatchers.IO) {
    val pairing = findLanPairingByPcName(context, pcName) ?: throw java.io.IOException("Kein LAN-Pairing für $pcName")
    lanSendMessage(pairing.root, ip, port, direction, payload, expectResponse, timeoutMs)
}

private fun normalizeLanIp(raw: String): String {
    val value = raw.trim()
    if (value.isEmpty()) return ""
    if (!value.contains("|")) return value
    val parts = value.split("|")
    val regex = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    return parts.firstOrNull { regex.matches(it) } ?: parts.getOrNull(1)?.trim() ?: ""
}

internal fun lanSendToLaptopSync(
    context: Context,
    payload: ByteArray,
    port: Int,
    expectResponse: Boolean = false,
    timeoutMs: Int = 3_000,
    pcNameHint: String = "",
    ipHint: String = "",
    network: Network? = null
): ByteArray? {
    val name = pcNameHint.ifEmpty { laptopName }
    val pairing = (if (name.isNotEmpty()) findLanPairingByPcName(context, name) else null)
        ?: loadLanPairings(context).maxByOrNull { it.createdAt }
        ?: throw java.io.IOException("Kein LAN-Pairing")
    val ip = normalizeLanIp(ipHint.ifEmpty { laptopIp })
    if (ip.isEmpty()) throw java.io.IOException("Keine Laptop-IP")
    return lanSendMessage(pairing.root, ip, port, LanProtocol.DIR_PHONE2PC, payload, expectResponse, timeoutMs, network = network)
}

internal suspend fun lanSendToLaptop(
    context: Context,
    payload: ByteArray,
    port: Int,
    expectResponse: Boolean = false,
    timeoutMs: Int = 3_000,
    pcNameHint: String = "",
    ipHint: String = "",
    network: Network? = null
): ByteArray? = withContext(Dispatchers.IO) {
    lanSendToLaptopSync(context, payload, port, expectResponse, timeoutMs, pcNameHint, ipHint, network)
}

internal fun lanPortOpen(host: String, port: Int, network: Network? = null, timeoutMs: Int = 400): Boolean {
    return try {
        val socket = network?.socketFactory?.createSocket() ?: Socket()
        socket.use {
            it.connect(InetSocketAddress(host, port), timeoutMs)
            true
        }
    } catch (_: Exception) {
        false
    }
}

internal data class LanApiResponse(val status: Int, val body: String)

internal fun lanPcApiCall(
    context: Context,
    host: String,
    method: String,
    path: String,
    body: String = "",
    network: Network? = null,
    timeoutMs: Int = 8_000
): LanApiResponse? {
    val payload = JSONObject().apply {
        put("method", method)
        put("path", path)
        put("body", body)
    }.toString().toByteArray(Charsets.UTF_8)
    return try {
        val responseBytes = lanSendToLaptopSync(
            context = context,
            payload = payload,
            port = Config.LAN_API_PORT,
            expectResponse = true,
            timeoutMs = timeoutMs,
            ipHint = host,
            network = network
        ) ?: return null
        val response = JSONObject(String(responseBytes, Charsets.UTF_8))
        LanApiResponse(response.optInt("status", 0), response.optString("body", ""))
    } catch (_: Exception) {
        null
    }
}
