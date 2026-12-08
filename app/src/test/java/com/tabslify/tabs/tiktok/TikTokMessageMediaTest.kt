package com.tabslify.tabs.tiktok

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class TikTokMessageMediaTest {

    @Test
    fun sharedVideoCardBecomesPlayableVideo() {
        val json = """
            {"reference_video_id":"7312345678901234567",
             "reference_video_aweme_type":0,
             "reference_video_cover_url":{"url_list":["https://p16-sign.tiktokcdn.com/cover.jpeg"]},
             "text":"Schau mal"}
        """.trimIndent()

        val message = singleMessage(json)

        assertEquals("video", message.mediaKind)
        assertEquals("7312345678901234567", message.mediaVid)
        assertEquals("https://p16-sign.tiktokcdn.com/cover.jpeg", message.mediaUrl)
        assertTrue(message.text.contains("Schau mal"))
    }

    @Test
    fun photoPostCardStaysAPhoto() {
        val json = """
            {"itemId":"7312345678901234567","aweType":810,
             "cover_url":{"url_list":["https://p16-sign.tiktokcdn.com/photo.jpeg"]}}
        """.trimIndent()

        val message = singleMessage(json)

        assertEquals("photo", message.mediaKind)
        assertTrue(message.mediaStream.isEmpty())
    }

    @Test
    fun undecoratedVideoPostCardIsAVideoWithAwemeId() {
        val json = """
            {"itemId":"7312345678901234567","aweType":800,
             "cover_url":{"url_list":["https://p16-sign.tiktokcdn.com/cover.jpeg"]}}
        """.trimIndent()

        val message = singleMessage(json)

        assertEquals("video", message.mediaKind)
        assertEquals("7312345678901234567", message.mediaVid)
    }

    private fun singleMessage(contentJson: String): TikTokMessage {
        val message = stringField(1, CONVERSATION) +
            varintField(3, 1L) +
            varintField(7, 200L) +
            varintField(10, 1_000L) +
            bytesField(8, contentJson.toByteArray())
        val frame = bytesField(6, bytesField(203, bytesField(1, message)))
        return TikTokProto.parse(frame).messages.single()
    }

    private fun stringField(number: Int, value: String): ByteArray =
        bytesField(number, value.toByteArray())

    private fun bytesField(number: Int, value: ByteArray): ByteArray =
        ByteArrayOutputStream().use { out ->
            writeVarint(out, (number shl 3 or 2).toLong())
            writeVarint(out, value.size.toLong())
            out.write(value)
            out.toByteArray()
        }

    private fun varintField(number: Int, value: Long): ByteArray =
        ByteArrayOutputStream().use { out ->
            writeVarint(out, (number shl 3).toLong())
            writeVarint(out, value)
            out.toByteArray()
        }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var remaining = value
        while (remaining and -128L != 0L) {
            out.write((remaining.toInt() and 127) or 128)
            remaining = remaining ushr 7
        }
        out.write(remaining.toInt())
    }

    private companion object {
        const val CONVERSATION = "0:7469077275818066977:7469075901474161686:7696878946750939424"
    }
}
