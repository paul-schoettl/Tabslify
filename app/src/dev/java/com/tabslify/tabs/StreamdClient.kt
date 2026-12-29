package com.tabslify.tabs

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import com.tabslify.core.logging.Log
import com.tabslify.quiethoursnotificationhelper.lanStreamHandshake
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private const val STREAMD_TAG = "CLOUDSA"
private const val PROTOCOL_VERSION = 2
private const val MSG_CONFIG = 1
private const val MSG_FRAME = 2
private const val MSG_INPUT = 3
private const val MSG_QUALITY = 4
private const val MSG_CURSOR = 5
private const val MSG_PING = 6
private const val MSG_PONG = 7
private const val MSG_CLIPBOARD = 8
private const val MSG_CLIPBOARD_SET = 9
private const val MSG_AUDIO = 10
private const val MSG_AUTH = 11
private const val MSG_TEXT = 12
private const val MSG_ERROR = 14
private const val MSG_VIEW = 15
private const val MSG_AUDIO_STATE = 16
private const val MSG_BYE = 17
private const val MSG_KEYFRAME = 18
private const val FLAG_KEY = 1
private const val INPUT_POINTER = 0
private const val INPUT_KEY = 1
private const val INPUT_WHEEL = 2
private const val INPUT_BUTTON = 3

data class StreamdConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateKbit: Int,
    val codec: Int = 1
)

data class StreamdStatistics(
    val fps: Double = 0.0,
    val kbit: Double = 0.0,
    val rttMs: Long = -1,
    val width: Int = 0,
    val height: Int = 0,
    val codec: Int = 1,
    val bytes: Long = 0
)

private data class Outgoing(val type: Int, val data: ByteArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as Outgoing

        if (type != other.type) return false
        if (!data.contentEquals(other.data)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = type
        result = 31 * result + data.contentHashCode()
        return result
    }
}

class StreamdClient(
    private val host: String,
    private val port: Int = 48500,
    private val qualityHeight: Int = 0,
    private val desiredCodec: Int = 0,
    private val desiredFps: Int = 0,
    private val desiredBitrate: Int = 0,
    private val authCode: () -> String? = { null },
    private val pairingRoot: () -> ByteArray? = { null }
) : Closeable {

    private var socket: Socket? = null
    private val writeLock = Any()
    @Volatile private var output: DataOutputStream? = null
    @Volatile private var running = false
    private var worker: Thread? = null
    private var writer: Thread? = null
    private var pinger: Thread? = null
    private var statisticsThread: Thread? = null
    private val sendQueue = LinkedBlockingQueue<Outgoing>()
    private val frames = AtomicLong()
    private val bytesRead = AtomicLong()
    @Volatile private var lastView = -1
    @Volatile private var lastAudioState = -1
    @Volatile private var lastKeyframeRequest = 0L

    @Volatile private var rtt: Long = -1

    @Volatile
    var config: StreamdConfig? = null
        private set

    @Volatile
    var statistics: StreamdStatistics = StreamdStatistics()
        private set

    fun start(
        surface: Surface,
        onConfig: (StreamdConfig) -> Unit,
        onError: (String) -> Unit,
        onCursor: (Float, Float, Boolean) -> Unit = { _, _, _ -> },
        onClipboard: (String) -> Unit = {},
        onAudio: (ByteArray) -> Unit = {},
        onFrame: () -> Unit = {}
    ) {
        val previous = worker
        if (previous?.isAlive == true) {
            try {
                previous.join(600)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            if (previous.isAlive) return
        }
        running = true
        sendQueue.clear()
        frames.set(0)
        bytesRead.set(0)
        rtt = -1
        lastView = -1
        lastAudioState = -1
        lastKeyframeRequest = 0L
        startWriter()
        startStatistics()
        worker = Thread({ connect(surface, onConfig, onError, onCursor, onClipboard, onAudio, onFrame) }, "streamd-client").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun targetHeight(): Int {
        val h = if (qualityHeight > 0) qualityHeight else 1080
        return if (h >= 1080) 1080 else 720
    }

    private fun connect(
        surface: Surface,
        onConfig: (StreamdConfig) -> Unit,
        onError: (String) -> Unit,
        onCursor: (Float, Float, Boolean) -> Unit,
        onClipboard: (String) -> Unit,
        onAudio: (ByteArray) -> Unit,
        onFrame: () -> Unit
    ) {
        var codec: MediaCodec? = null
        try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 6000)
            s.soTimeout = 15000
            val root = pairingRoot() ?: throw IOException("Kein LAN-Pairing vorhanden")
            val connection = lanStreamHandshake(s, port, root)
            socket = s
            val out = DataOutputStream(connection.output)
            output = out
            val input = DataInputStream(connection.input)

            authCode()?.let { code ->
                writeHeader(out, MSG_AUTH, 0, 0, code.toByteArray(Charsets.UTF_8))
            }
            val request = ByteBuffer.allocate(16)
                .putInt(targetHeight())
                .putInt(desiredCodec)
                .putInt(if (desiredFps in 5..60) desiredFps else 0)
                .putInt(if (desiredBitrate in 600..12000) desiredBitrate else 0)
                .array()
            writeHeader(out, MSG_QUALITY, 0, 0, request)
            out.flush()

            val header = ByteArray(16)
            input.readFully(header)
            checkHeader(header)
            val type = header[5].toInt() and 0xff
            val length = readLength(header)
            val payload = ByteArray(length)
            input.readFully(payload)
            if (type == MSG_ERROR) {
                throw IOException(String(payload, Charsets.UTF_8).ifBlank { "Verbindung abgelehnt" })
            }
            if (type != MSG_CONFIG || payload.size < 16) throw IOException("Erwartet Config, bekam $type")
            val cfg = StreamdConfig(
                width = readInt(payload, 0),
                height = readInt(payload, 4),
                fps = readInt(payload, 8),
                bitrateKbit = readInt(payload, 12),
                codec = if (payload.size >= 20) readInt(payload, 16) else 1
            )
            config = cfg
            onConfig(cfg)
            Log.i(STREAMD_TAG, "[STREAM] verbunden: ${cfg.width}x${cfg.height} @ ${cfg.fps} fps, ${cfg.bitrateKbit} kbit/s, Codec ${cfg.codec}")

            val format = MediaFormat.createVideoFormat(
                if (cfg.codec == 2) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC,
                cfg.width,
                cfg.height
            )
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 20)
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            val decoder = try {
                MediaCodec.createDecoderByType(
                    if (cfg.codec == 2) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
                )
            } catch (e: Exception) {
                throw IOException(
                    if (cfg.codec == 2) "CODEC_HEVC" else (e.message ?: "Decoder konnte nicht erstellt werden"),
                    e
                )
            }
            codec = decoder
            try {
                decoder.configure(format, surface, null, 0)
                decoder.start()
            } catch (e: Exception) {
                runCatching { decoder.release() }.onFailure {
                    Log.w(STREAMD_TAG, "[STREAM] Decoder-Freigabe fehlgeschlagen: ${it.message}", it)
                }
                codec = null
                throw IOException(
                    if (cfg.codec == 2) "CODEC_HEVC" else (e.message ?: "Decoder-Konfiguration fehlgeschlagen"),
                    e
                )
            }

            startPinger()
            val info = MediaCodec.BufferInfo()
            val data = ByteArray(1 shl 20)
            var started = false
            val start = System.currentTimeMillis()

            while (running) {
                input.readFully(header)
                checkHeader(header)
                val kind = header[5].toInt() and 0xff
                val flags = header[6].toInt() and 0xff
                val len = readLength(header)
                val pts = readInt(header, 12)
                if (len > data.size) throw IOException("Frame zu gross: $len")
                input.readFully(data, 0, len)
                bytesRead.addAndGet(len.toLong())
                when (kind) {
                    MSG_CURSOR -> {
                        if (len >= 5) {
                            val visible = data[0].toInt() != 0
                            val x = ((data[1].toInt() and 0xff) shl 8) or (data[2].toInt() and 0xff)
                            val y = ((data[3].toInt() and 0xff) shl 8) or (data[4].toInt() and 0xff)
                            onCursor(x / 65535f, y / 65535f, visible)
                        }
                        continue
                    }
                    MSG_CLIPBOARD -> {
                        if (len > 0) onClipboard(String(data, 0, len, Charsets.UTF_8))
                        continue
                    }
                    MSG_AUDIO -> {
                        if (len > 0) onAudio(data.copyOf(len))
                        continue
                    }
                    MSG_PONG -> {
                        if (len >= 8) {
                            val ts = ByteBuffer.wrap(data, 0, 8).long
                            rtt = SystemClock.elapsedRealtime() - ts
                        }
                        continue
                    }
                    MSG_ERROR -> {
                        if (len > 0) throw IOException(String(data, 0, len, Charsets.UTF_8))
                        continue
                    }
                    MSG_FRAME -> Unit
                    else -> continue
                }

                val key = flags and FLAG_KEY != 0
                if (!started) {
                    if (!key) continue
                    started = true
                }

                var inputIndex = -1
                var attempts = 0
                while (inputIndex < 0 && attempts < 20 && running) {
                    inputIndex = decoder.dequeueInputBuffer(10_000)
                    attempts++
                }
                if (inputIndex >= 0) {
                    val inputBuffer = decoder.getInputBuffer(inputIndex)
                    if (inputBuffer != null && len <= inputBuffer.capacity()) {
                        inputBuffer.clear()
                        inputBuffer.put(data, 0, len)
                        val codecFlags = if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        decoder.queueInputBuffer(inputIndex, 0, len, pts.toLong() * 1000L, codecFlags)
                    } else {
                        decoder.queueInputBuffer(inputIndex, 0, 0, 0, 0)
                        requestKeyframe()
                        Log.w(STREAMD_TAG, "[STREAM] Frame passt nicht in den Decoder-Puffer: $len")
                    }
                } else {
                    requestKeyframe()
                    Log.w(STREAMD_TAG, "[STREAM] Kein Decoder-Puffer frei, Keyframe angefordert")
                }

                while (true) {
                    val outputIndex = decoder.dequeueOutputBuffer(info, 0)
                    if (outputIndex >= 0) {
                        decoder.releaseOutputBuffer(outputIndex, true)
                        frames.incrementAndGet()
                        onFrame()
                    } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        Log.i(STREAMD_TAG, "[STREAM] Decoder-Format: ${decoder.outputFormat}")
                    } else {
                        break
                    }
                }
                val seconds = (System.currentTimeMillis() - start) / 1000.0
                if (seconds > 0.5 && frames.get() % 300L == 0L) {
                    Log.i(STREAMD_TAG, "[STREAM] ${frames.get()} Bilder")
                }
            }
        } catch (e: Exception) {
            if (running) {
                Log.w(STREAMD_TAG, "[STREAM] Fehler: ${e.message}")
                onError(e.message ?: "Verbindungsfehler")
            }
        } finally {
            running = false
            try {
                codec?.stop()
                codec?.release()
            } catch (_: Exception) {
            }
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            socket = null
            output = null
        }
    }

    private fun writeHeader(out: DataOutputStream, type: Int, flags: Int, pts: Int, payload: ByteArray) {
        val header = ByteArray(16)
        header[0] = 'T'.code.toByte()
        header[1] = 'S'.code.toByte()
        header[2] = 'S'.code.toByte()
        header[3] = 'T'.code.toByte()
        header[4] = PROTOCOL_VERSION.toByte()
        header[5] = type.toByte()
        header[6] = flags.toByte()
        header[7] = 0
        header[8] = (payload.size shr 24).toByte()
        header[9] = (payload.size shr 16).toByte()
        header[10] = (payload.size shr 8).toByte()
        header[11] = payload.size.toByte()
        header[12] = (pts shr 24).toByte()
        header[13] = (pts shr 16).toByte()
        header[14] = (pts shr 8).toByte()
        header[15] = pts.toByte()
        out.write(header)
        out.write(payload)
    }

    private fun startWriter() {
        if (writer?.isAlive == true) return
        writer = Thread({
            while (running) {
                val entry = try {
                    sendQueue.poll(300, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                val out = output ?: continue
                try {
                    synchronized(writeLock) {
                        writeHeader(out, entry.type, 0, 0, entry.data)
                        out.flush()
                    }
                } catch (e: IOException) {
                    Log.w(STREAMD_TAG, "[STREAM] Senden fehlgeschlagen: ${e.message}")
                }
            }
        }, "streamd-sender").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun startPinger() {
        if (pinger?.isAlive == true) return
        pinger = Thread({
            while (running) {
                val ts = SystemClock.elapsedRealtime()
                send(MSG_PING, ByteBuffer.allocate(8).putLong(ts).array())
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "streamd-ping").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun startStatistics() {
        if (statisticsThread?.isAlive == true) return
        statisticsThread = Thread({
            var lastFrames = 0L
            var lastBytes = 0L
            var lastTime = SystemClock.elapsedRealtime()
            while (running) {
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
                val now = SystemClock.elapsedRealtime()
                val dt = (now - lastTime) / 1000.0
                val cfg = config
                statistics = StreamdStatistics(
                    fps = if (dt > 0) (frames.get() - lastFrames) / dt else 0.0,
                    kbit = if (dt > 0) (bytesRead.get() - lastBytes) * 8.0 / 1000.0 / dt else 0.0,
                    rttMs = rtt,
                    width = cfg?.width ?: 0,
                    height = cfg?.height ?: 0,
                    codec = cfg?.codec ?: 1,
                    bytes = bytesRead.get()
                )
                lastFrames = frames.get()
                lastBytes = bytesRead.get()
                lastTime = now
            }
        }, "streamd-stats").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun send(type: Int, payload: ByteArray) {
        if (!running) return
        if (sendQueue.size > 96) sendQueue.clear()
        sendQueue.offer(Outgoing(type, payload))
    }

    private fun sendInput(payload: ByteArray) = send(MSG_INPUT, payload)

    fun pointer(x: Float, y: Float) {
        val px = (x.coerceIn(0f, 1f) * 65535f).toInt()
        val py = (y.coerceIn(0f, 1f) * 65535f).toInt()
        sendInput(byteArrayOf(INPUT_POINTER.toByte(), (px shr 8).toByte(), px.toByte(), (py shr 8).toByte(), py.toByte()))
    }

    fun button(index: Int, pressed: Boolean) {
        sendInput(byteArrayOf(INPUT_BUTTON.toByte(), index.toByte(), (if (pressed) 1 else 0).toByte()))
    }

    fun wheel(delta: Int) {
        val d = delta.coerceIn(-32768, 32767)
        sendInput(byteArrayOf(INPUT_WHEEL.toByte(), (d shr 8).toByte(), d.toByte()))
    }

    fun key(keyCode: Int, pressed: Boolean) {
        val payload = ByteArray(6)
        payload[0] = INPUT_KEY.toByte()
        payload[1] = (keyCode shr 24).toByte()
        payload[2] = (keyCode shr 16).toByte()
        payload[3] = (keyCode shr 8).toByte()
        payload[4] = keyCode.toByte()
        payload[5] = (if (pressed) 1 else 0).toByte()
        sendInput(payload)
    }

    fun text(text: String) {
        if (text.isEmpty()) return
        send(MSG_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    fun setClipboard(text: String) {
        if (text.isEmpty()) return
        send(MSG_CLIPBOARD_SET, text.toByteArray(Charsets.UTF_8))
    }

    fun setView(zoomPercent: Int) {
        val level = zoomPercent.coerceIn(100, 800)
        if (level == lastView) return
        lastView = level
        send(MSG_VIEW, ByteBuffer.allocate(2).putShort(level.toShort()).array())
    }

    fun setAudioEnabled(enabled: Boolean) {
        val value = if (enabled) 1 else 0
        if (value == lastAudioState) return
        lastAudioState = value
        send(MSG_AUDIO_STATE, byteArrayOf(value.toByte()))
    }

    fun requestKeyframe() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyframeRequest < 1000L) return
        lastKeyframeRequest = now
        send(MSG_KEYFRAME, ByteArray(0))
    }

    private fun checkHeader(header: ByteArray) {
        if (header[0] != 'T'.code.toByte() || header[1] != 'S'.code.toByte() ||
            header[2] != 'S'.code.toByte() || header[3] != 'T'.code.toByte()
        ) {
            throw IOException("Ungueltiger Stream-Kopf")
        }
        if (header[4].toInt() != PROTOCOL_VERSION) throw IOException("Unbekannte Protokollversion ${header[4]}")
    }

    private fun readLength(header: ByteArray): Int =
        ((header[8].toInt() and 0xff) shl 24) or
            ((header[9].toInt() and 0xff) shl 16) or
            ((header[10].toInt() and 0xff) shl 8) or
            (header[11].toInt() and 0xff)

    private fun readInt(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xff) shl 24) or
            ((data[offset + 1].toInt() and 0xff) shl 16) or
            ((data[offset + 2].toInt() and 0xff) shl 8) or
            (data[offset + 3].toInt() and 0xff)

    override fun close() {
        running = false
        sendQueue.clear()
        val out = output
        if (out != null) {
            try {
                synchronized(writeLock) {
                    writeHeader(out, MSG_BYE, 0, 0, ByteArray(0))
                    out.flush()
                }
            } catch (_: Exception) {
            }
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
    }
}
