package com.tabslify.quiethoursnotificationhelper

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.min

private val lanStreamMagic = "TSLS".toByteArray(Charsets.US_ASCII)
private val lanStreamRecordMagic = "TSLR".toByteArray(Charsets.US_ASCII)
private const val LAN_STREAM_VERSION = 1
private const val LAN_STREAM_HELLO_TYPE = 1
private const val LAN_STREAM_SERVER_TYPE = 2
private const val LAN_STREAM_CLIENT_PROOF_TYPE = 3
private const val LAN_STREAM_HEADER_PREFIX = 16
private const val LAN_STREAM_NONCE = 32
private const val LAN_STREAM_PUBLIC = 65
private const val LAN_STREAM_PROOF = 32
private const val LAN_STREAM_HELLO_SIZE = LAN_STREAM_HEADER_PREFIX + LAN_STREAM_NONCE + LAN_STREAM_PUBLIC
private const val LAN_STREAM_CLIENT_FINAL_SIZE = LAN_STREAM_HEADER_PREFIX + LAN_STREAM_PROOF
private const val LAN_STREAM_RECORD_HEADER = 17
private const val LAN_STREAM_MAX_PLAIN = 64 * 1024
private const val LAN_STREAM_MAX_CIPHER = LAN_STREAM_MAX_PLAIN + 16
private const val LAN_STREAM_HANDSHAKE_TIMEOUT_MS = 5_000
private const val P256_SPKI_PREFIX = "3059301306072a8648ce3d020106082a8648ce3d030107034200"

private fun closeAfterFailure(closeable: Closeable, failure: Exception) {
    try {
        closeable.close()
    } catch (closeFailure: IOException) {
        failure.addSuppressed(closeFailure)
    }
}

private class LanRecordInputStream(
    private val input: InputStream,
    private val key: ByteArray
) : InputStream() {
    private var sequence = 0L
    private var plain = ByteArray(0)
    private var plainOffset = 0

    private fun readRecord(): Boolean {
        val header = ByteArray(LAN_STREAM_RECORD_HEADER)
        var offset = 0
        while (offset < header.size) {
            val count = input.read(header, offset, header.size - offset)
            if (count < 0) {
                if (offset == 0) return false
                throw EOFException("Verschlüsselter Record abgeschnitten")
            }
            offset += count
        }
        if (!header.copyOfRange(0, 4).contentEquals(lanStreamRecordMagic) ||
            (header[4].toInt() and 0xff) != LAN_STREAM_VERSION
        ) return throw IOException("Ungültiger verschlüsselter Record")
        val seq = ByteBuffer.wrap(header, 5, 8).long
        val cipherLength = ByteBuffer.wrap(header, 13, 4).int
        if (seq != sequence || cipherLength !in 16..LAN_STREAM_MAX_CIPHER) {
            throw IOException("Ungültige Record-Sequenz oder Länge")
        }
        val ciphertext = ByteArray(cipherLength)
        var read = 0
        while (read < ciphertext.size) {
            val count = input.read(ciphertext, read, ciphertext.size - read)
            if (count < 0) throw EOFException("Verschlüsselter Record abgeschnitten")
            read += count
        }
        val decrypted = try {
            val nonce = ByteArray(12)
            for (i in 0 until 8) {
                nonce[4 + i] = ((seq ushr (56 - i * 8)) and 0xff).toByte()
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            cipher.doFinal(ciphertext)
        } catch (e: Exception) {
            throw IOException("Verschlüsselter Record ungültig", e)
        }
        sequence += 1
        plain = decrypted
        plainOffset = 0
        return true
    }

    override fun read(): Int {
        if (plainOffset >= plain.size && !readRecord()) return -1
        val value = plain[plainOffset].toInt() and 0xff
        plainOffset += 1
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (plainOffset >= plain.size && !readRecord()) return -1
        val count = min(length, plain.size - plainOffset)
        System.arraycopy(plain, plainOffset, buffer, offset, count)
        plainOffset += count
        return count
    }
}

private class LanRecordOutputStream(
    private val output: OutputStream,
    private val key: ByteArray
) : OutputStream() {
    private var sequence = 0L
    private val pending = ByteArray(LAN_STREAM_MAX_PLAIN)
    private var pendingCount = 0

    private fun emit(data: ByteArray, length: Int) {
        val seq = sequence
        val header = ByteArray(LAN_STREAM_RECORD_HEADER)
        System.arraycopy(lanStreamRecordMagic, 0, header, 0, 4)
        header[4] = LAN_STREAM_VERSION.toByte()
        for (i in 0 until 8) {
            header[5 + i] = ((seq ushr (56 - i * 8)) and 0xff).toByte()
        }
        val cipherLength = length + 16
        header[13] = (cipherLength ushr 24).toByte()
        header[14] = (cipherLength ushr 16).toByte()
        header[15] = (cipherLength ushr 8).toByte()
        header[16] = cipherLength.toByte()
        val encrypted = try {
            val nonce = ByteArray(12)
            for (i in 0 until 8) {
                nonce[4 + i] = ((seq ushr (56 - i * 8)) and 0xff).toByte()
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            cipher.doFinal(data, 0, length)
        } catch (e: Exception) {
            throw IOException("Verschlüsseln fehlgeschlagen", e)
        }
        output.write(header)
        output.write(encrypted)
        sequence += 1
    }

    private fun flushPending() {
        if (pendingCount > 0) {
            emit(pending, pendingCount)
            pendingCount = 0
        }
    }

    override fun write(value: Int) {
        pending[pendingCount++] = value.toByte()
        if (pendingCount == pending.size) flushPending()
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        var current = offset
        var remaining = length
        while (remaining > 0) {
            val free = pending.size - pendingCount
            val count = min(free, remaining)
            System.arraycopy(buffer, current, pending, pendingCount, count)
            pendingCount += count
            current += count
            remaining -= count
            if (pendingCount == pending.size) flushPending()
        }
    }

    override fun flush() {
        flushPending()
        output.flush()
    }

    override fun close() {
        try {
            flush()
        } finally {
            output.close()
        }
    }
}

internal class LanStreamConnection(
    val socket: Socket,
    val input: InputStream,
    val output: OutputStream
) : Closeable {
    private val closed = AtomicBoolean(false)

    fun dataInput(): DataInputStream = DataInputStream(input)
    fun dataOutput(): DataOutputStream = DataOutputStream(output)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            socket.close()
        }
    }
}

internal class LanHttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: InputStream,
    private val connection: LanStreamConnection
) : Closeable {
    override fun close() = connection.close()
}

private fun lanStreamConcat(vararg parts: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    parts.forEach { out.write(it) }
    return out.toByteArray()
}

private fun lanStreamHmac(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
}

private fun lanStreamHkdf32(salt: ByteArray, ikm: ByteArray, info: ByteArray): ByteArray {
    val extract = Mac.getInstance("HmacSHA256")
    extract.init(SecretKeySpec(salt, "HmacSHA256"))
    val prk = extract.doFinal(ikm)
    val expand = Mac.getInstance("HmacSHA256")
    expand.init(SecretKeySpec(prk, "HmacSHA256"))
    expand.update(info)
    expand.update(1.toByte())
    return expand.doFinal().copyOf(32)
}

private fun lanStreamFixed32(value: java.math.BigInteger): ByteArray {
    var raw = value.toByteArray()
    if (raw.size == 33 && raw[0] == 0.toByte()) raw = raw.copyOfRange(1, 33)
    if (raw.size > 32) throw IOException("Ungültiger EC-Punkt")
    val out = ByteArray(32)
    System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
    return out
}

private fun lanStreamPublicRaw(publicKey: PublicKey): ByteArray {
    val ec = publicKey as? ECPublicKey ?: throw IOException("Ungültiger EC-Schlüssel")
    val raw = ByteArray(LAN_STREAM_PUBLIC)
    raw[0] = 4
    System.arraycopy(lanStreamFixed32(ec.w.affineX), 0, raw, 1, 32)
    System.arraycopy(lanStreamFixed32(ec.w.affineY), 0, raw, 33, 32)
    return raw
}

private fun lanStreamHelloPrefix(
    type: Int,
    port: Int,
    kid: ByteArray,
    nonce: ByteArray,
    publicKey: ByteArray
): ByteArray {
    val out = ByteArray(LAN_STREAM_HELLO_SIZE)
    System.arraycopy(lanStreamMagic, 0, out, 0, 4)
    out[4] = LAN_STREAM_VERSION.toByte()
    out[5] = type.toByte()
    out[6] = (port shr 8).toByte()
    out[7] = port.toByte()
    System.arraycopy(kid, 0, out, 8, 8)
    System.arraycopy(nonce, 0, out, 16, 32)
    System.arraycopy(publicKey, 0, out, 48, LAN_STREAM_PUBLIC)
    return out
}

private data class LanStreamKeys(
    val serverProof: ByteArray,
    val clientProof: ByteArray,
    val serverToClient: ByteArray,
    val clientToServer: ByteArray,
    val transcript: ByteArray
)

private fun lanStreamDeriveKeys(
    root: ByteArray,
    port: Int,
    clientNonce: ByteArray,
    serverNonce: ByteArray,
    shared: ByteArray,
    transcript: ByteArray
): LanStreamKeys {
    val serverProof = lanStreamHmac(
        root,
        lanStreamConcat("tabslify-stream-v1|server-proof|".toByteArray(Charsets.UTF_8), transcript)
    )
    val clientProof = lanStreamHmac(
        root,
        lanStreamConcat(
            "tabslify-stream-v1|client-proof|".toByteArray(Charsets.UTF_8),
            transcript,
            serverProof
        )
    )
    val salt = lanSha256(lanStreamConcat(clientNonce, serverNonce))
    val base = lanStreamConcat(
        "tabslify-stream-v1|".toByteArray(Charsets.UTF_8),
        byteArrayOf((port shr 8).toByte(), port.toByte()),
        transcript
    )
    val serverToClient = lanStreamHkdf32(
        salt,
        shared,
        lanStreamConcat("s2c|".toByteArray(Charsets.UTF_8), base)
    )
    val clientToServer = lanStreamHkdf32(
        salt,
        shared,
        lanStreamConcat("c2s|".toByteArray(Charsets.UTF_8), base)
    )
    return LanStreamKeys(serverProof, clientProof, serverToClient, clientToServer, transcript)
}

internal fun lanStreamHandshake(socket: Socket, port: Int, root: ByteArray): LanStreamConnection {
    if (root.size != 32) throw IOException("Ungültige Pairing-Wurzel")
    val random = SecureRandom()
    val ephemeral = lanGenerateEcdhKeyPair()
    val ephemeralPublic = lanParseEcdhPublic(ephemeral.publicKeySpki)
        ?: throw IOException("Ungültiger EC-Schlüssel")
    val clientPublic = lanStreamPublicRaw(ephemeralPublic)
    val clientNonce = ByteArray(LAN_STREAM_NONCE).also { random.nextBytes(it) }
    val kid = lanKid(root)
    val clientHello = lanStreamHelloPrefix(LAN_STREAM_HELLO_TYPE, port, kid, clientNonce, clientPublic)
    val previousTimeout = socket.soTimeout
    socket.soTimeout = LAN_STREAM_HANDSHAKE_TIMEOUT_MS
    try {
        val rawInput = DataInputStream(socket.getInputStream())
        val rawOutput = DataOutputStream(socket.getOutputStream())
        rawOutput.write(clientHello)
        rawOutput.flush()

        val serverPrefix = ByteArray(LAN_STREAM_HELLO_SIZE)
        rawInput.readFully(serverPrefix)
        val serverProofReceived = ByteArray(LAN_STREAM_PROOF)
        rawInput.readFully(serverProofReceived)
        if (!serverPrefix.copyOfRange(0, 4).contentEquals(lanStreamMagic) ||
            (serverPrefix[4].toInt() and 0xff) != LAN_STREAM_VERSION ||
            (serverPrefix[5].toInt() and 0xff) != LAN_STREAM_SERVER_TYPE ||
            ((serverPrefix[6].toInt() and 0xff) shl 8 or (serverPrefix[7].toInt() and 0xff)) != port ||
            !serverPrefix.copyOfRange(8, 16).contentEquals(kid)
        ) throw IOException("Ungültiges Server-Hello")

        val serverNonce = serverPrefix.copyOfRange(16, 48)
        val serverPublic = serverPrefix.copyOfRange(48, 113)
        val spki = lanUnhex(P256_SPKI_PREFIX)
            ?: throw IOException("EC-Parameter fehlen")
        val shared = lanEcdhSharedSecret(ephemeral.privateKey, spki + serverPublic)
            ?: throw IOException("Schlüsselaustausch fehlgeschlagen")
        val transcript = lanSha256(
            lanStreamConcat(
                "tabslify-stream-v1|transcript|".toByteArray(Charsets.UTF_8),
                clientHello,
                serverPrefix
            )
        )
        val keys = lanStreamDeriveKeys(root, port, clientNonce, serverNonce, shared, transcript)
        if (!MessageDigest.isEqual(keys.serverProof, serverProofReceived)) {
            throw IOException("Server-Authentifizierung fehlgeschlagen")
        }
        val clientFinal = lanStreamConcat(
            lanStreamMagic,
            byteArrayOf(LAN_STREAM_VERSION.toByte(), LAN_STREAM_CLIENT_PROOF_TYPE.toByte()),
            byteArrayOf((port shr 8).toByte(), port.toByte()),
            kid,
            keys.clientProof
        )
        rawOutput.write(clientFinal)
        rawOutput.flush()
        val encryptedInput = LanRecordInputStream(rawInput, keys.serverToClient)
        val encryptedOutput = LanRecordOutputStream(rawOutput, keys.clientToServer)
        return LanStreamConnection(socket, encryptedInput, encryptedOutput)
    } finally {
        socket.soTimeout = previousTimeout
    }
}

internal fun resolveLanStreamRoot(context: Context, pcName: String): ByteArray? {
    val stored = context.getSharedPreferences("sync_prefs", Context.MODE_PRIVATE)
        .getString("last_laptop_name", "").orEmpty()
    val resolvedName = pcName.trim().ifBlank { laptopName.ifBlank { stored } }
    if (resolvedName.isNotBlank()) {
        findLanPairingByPcName(context, resolvedName)?.let { return it.root }
    }
    return loadLanPairings(context).maxByOrNull { it.createdAt }?.root
}

internal fun lanStreamConnect(
    context: Context,
    host: String,
    port: Int,
    pcName: String,
    connectTimeoutMs: Int = 6_000,
    readTimeoutMs: Int = 15_000
): LanStreamConnection {
    val root = resolveLanStreamRoot(context, pcName)
        ?: throw IOException("Kein LAN-Pairing vorhanden")
    val socket = Socket()
    try {
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
        socket.soTimeout = readTimeoutMs
        return lanStreamHandshake(socket, port, root)
    } catch (e: Exception) {
        closeAfterFailure(socket, e)
        throw e
    }
}

internal enum class LanStreamProbeResult { OK, TIMEOUT, REFUSED, ERROR }

internal fun lanStreamProbe(
    context: Context,
    host: String,
    port: Int,
    pcName: String,
    timeoutMs: Int
): LanStreamProbeResult {
    return try {
        lanStreamConnect(
            context,
            host,
            port,
            pcName,
            connectTimeoutMs = timeoutMs,
            readTimeoutMs = timeoutMs
        ).close()
        LanStreamProbeResult.OK
    } catch (_: SocketTimeoutException) {
        LanStreamProbeResult.TIMEOUT
    } catch (_: ConnectException) {
        LanStreamProbeResult.REFUSED
    } catch (_: Exception) {
        LanStreamProbeResult.ERROR
    }
}

private fun lanStreamReadHttpLine(input: InputStream): String {
    val out = ByteArrayOutputStream()
    while (true) {
        val value = input.read()
        if (value < 0) throw EOFException("HTTP-Antwort unvollständig")
        if (value == '\n'.code) break
        if (value != '\r'.code) out.write(value)
        if (out.size() > 8192) throw IOException("HTTP-Zeile zu lang")
    }
    return out.toString("UTF-8")
}

internal fun lanHttpRequest(
    root: ByteArray,
    host: String,
    port: Int,
    method: String,
    path: String,
    headers: Map<String, String> = emptyMap(),
    bodyLength: Long? = null,
    writeBody: ((OutputStream) -> Unit)? = null,
    connectTimeoutMs: Int = 6_000,
    readTimeoutMs: Int = 15_000
): LanHttpResponse {
    val socket = Socket()
    try {
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
        socket.soTimeout = readTimeoutMs
        val connection = lanStreamHandshake(socket, port, root)
        try {
            val request = StringBuilder()
            request.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            request.append("Host: ").append(host).append(':').append(port).append("\r\n")
            request.append("Connection: close\r\n")
            headers.forEach { (name, value) ->
                request.append(name).append(": ").append(value).append("\r\n")
            }
            if (bodyLength != null) request.append("Content-Length: ").append(bodyLength).append("\r\n")
            request.append("\r\n")
            connection.output.write(request.toString().toByteArray(Charsets.US_ASCII))
            if (writeBody != null) writeBody(connection.output)
            connection.output.flush()

            val statusLine = lanStreamReadHttpLine(connection.input)
            val parts = statusLine.split(' ')
            val status = parts.getOrNull(1)?.toIntOrNull()
                ?: throw IOException("Ungültige HTTP-Antwort")
            val responseHeaders = LinkedHashMap<String, String>()
            while (true) {
                val line = lanStreamReadHttpLine(connection.input)
                if (line.isEmpty()) break
                val split = line.indexOf(':')
                if (split > 0) {
                    responseHeaders[line.substring(0, split).trim().lowercase()] =
                        line.substring(split + 1).trim()
                }
            }
            return LanHttpResponse(status, responseHeaders, connection.input, connection)
        } catch (e: Exception) {
            closeAfterFailure(connection, e)
            throw e
        }
    } catch (e: Exception) {
        closeAfterFailure(socket, e)
        throw e
    }
}
