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
    fun sharedCommentCardBecomesPlayableVideoWithComment() {
        val json = """
            {"aweme_id":"7312345678901234567","comment":"Geteilter Kommentar",
             "comment_id":"123","comment_media_type":0,
             "cover_url":{"url_list":["https://p16-sign.tiktokcdn.com/cover.jpeg"]},
             "reference_video":null}
        """.trimIndent()

        val message = singleMessage(json)

        assertEquals("video", message.mediaKind)
        assertEquals("7312345678901234567", message.mediaVid)
        assertEquals("https://p16-sign.tiktokcdn.com/cover.jpeg", message.mediaUrl)
        assertEquals("Geteilter Kommentar", message.mediaComment)
        assertEquals("🎬 TikTok-Video — Geteilter Kommentar", message.text)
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

    @Test
    fun referenceVideoPhotoCardStaysAPhoto() {
        val json = """
            {"reference_video_id":"7312345678901234567",
             "reference_video_aweme_type":810,
             "reference_video_cover_url":{"url_list":["https://p16-sign.tiktokcdn.com/photo.jpeg"]},
             "text":"Bildunterschrift"}
        """.trimIndent()

        val message = singleMessage(json)

        assertEquals("photo", message.mediaKind)
        assertEquals("https://p16-sign.tiktokcdn.com/photo.jpeg", message.mediaUrl)
    }

    @Test
    fun videoReplyWithoutTemplateQuoteKeepsVideoMarker() {
        val reference = """{"refmsg_template_quote":"","refmsg_content":{"itemId":"7312345678901234567","aweType":"800"}}"""
        val message = singleMessage(
            """{"aweType":703,"text":"Antwort"}""",
            varintField(1, 123L) + bytesField(2, reference.toByteArray())
        )

        assertEquals("123", message.replyToId)
        assertEquals("[Video]", message.replyToText)
        assertEquals("[Video]", message.replyToQuote)
    }

    @Test
    fun videoReplyFromTemplateQuoteBecomesVideoQuote() {
        val reference = """{"refmsg_template_quote":"[Video] Strand #urlaub"}"""
        val message = singleMessage(
            """{"aweType":703,"text":"Antwort"}""",
            varintField(1, 321L) + bytesField(2, reference.toByteArray())
        )

        assertEquals("321", message.replyToId)
        assertEquals("[Video]", message.replyToText)
        assertEquals("[Video]", message.replyToQuote)
    }

    @Test
    fun protobufVideoKeepsItsIdAndDoesNotUseTheStreamAsCover() {
        val videoId = "7312345678901234567"
        val stream = "https://cdn.example/clip.mp4?expires=2000000000"
        val message = singleMessage(
            "{}",
            mediaFields = bytesField(20, bytesField(5, stringField(1, stream))) +
                bytesField(24, stringField(1, videoId))
        )

        assertEquals("video", message.mediaKind)
        assertEquals(videoId, message.mediaVid)
        assertEquals(stream, message.mediaStream)
        assertTrue(message.mediaUrl.isEmpty())
    }

    private fun singleMessage(
        contentJson: String,
        replyField: ByteArray = ByteArray(0),
        mediaFields: ByteArray = ByteArray(0)
    ): TikTokMessage {
        val message = stringField(1, CONVERSATION) +
            varintField(3, 1L) +
            varintField(7, 200L) +
            varintField(10, 1_000L) +
            bytesField(8, contentJson.toByteArray()) +
            (if (replyField.isEmpty()) ByteArray(0) else bytesField(18, replyField)) +
            mediaFields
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
