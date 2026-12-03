package com.tabslify.tabs

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import com.tabslify.core.logging.Log
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class StreamdAudio {

    @Volatile
    private var running = false
    private var worker: Thread? = null
    private val queue = LinkedBlockingQueue<ByteArray>(96)

    fun start() {
        if (running) return
        running = true
        val previous = worker
        if (previous?.isAlive == true) return
        worker = Thread({ play() }, "streamd-audio").also {
            it.isDaemon = true
            it.start()
        }
    }

    fun stop() {
        running = false
        queue.clear()
    }

    fun write(data: ByteArray) {
        if (!running || data.isEmpty()) return
        if (queue.size > 64) queue.clear()
        queue.offer(data)
    }

    private fun play() {
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 2)
            format.setByteBuffer(
                "csd-0",
                ByteBuffer.wrap(
                    byteArrayOf(
                        0x4F, 0x70, 0x75, 0x73, 0x48, 0x65, 0x61, 0x64,
                        0x01, 0x02, 0x38, 0x01, 0x80.toByte(), 0xBB.toByte(),
                        0x00, 0x00, 0x00, 0x00, 0x00
                    )
                )
            )
            val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            val minBuffer = AudioTrack.getMinBufferSize(
                48_000,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) throw IllegalStateException("AudioTrack-Puffer $minBuffer")
            val output = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(48_000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(minBuffer * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = output
            output.play()
            Log.i("CLOUDSA", "[AUDIO] Opus-Ausgabe aktiv")

            val info = MediaCodec.BufferInfo()
            while (running) {
                val data = try {
                    queue.poll(200, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                var index = -1
                var attempts = 0
                while (index < 0 && attempts < 10 && running) {
                    index = decoder.dequeueInputBuffer(10_000)
                    attempts++
                }
                if (index >= 0) {
                    val buffer = decoder.getInputBuffer(index)
                    if (buffer != null && data.size <= buffer.capacity()) {
                        buffer.clear()
                        buffer.put(data)
                        decoder.queueInputBuffer(index, 0, data.size, 0, 0)
                    } else {
                        decoder.queueInputBuffer(index, 0, 0, 0, 0)
                    }
                }
                var outputIndex = decoder.dequeueOutputBuffer(info, 0)
                while (outputIndex >= 0) {
                    val buffer = decoder.getOutputBuffer(outputIndex)
                    if (buffer != null && info.size > 0 && running) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val pcm = ByteArray(info.size)
                        buffer.get(pcm)
                        output.write(pcm, 0, pcm.size)
                    }
                    decoder.releaseOutputBuffer(outputIndex, false)
                    outputIndex = decoder.dequeueOutputBuffer(info, 0)
                }
            }
        } catch (e: Exception) {
            Log.w("CLOUDSA", "[AUDIO] ${e.message}")
        } finally {
            running = false
            try {
                track?.stop()
                track?.release()
            } catch (_: Exception) {
            }
            try {
                codec?.stop()
                codec?.release()
            } catch (_: Exception) {
            }
        }
    }
}
