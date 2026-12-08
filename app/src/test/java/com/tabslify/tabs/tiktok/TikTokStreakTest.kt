package com.tabslify.tabs.tiktok

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class TikTokStreakTest {

    @Test
    fun sceneEventsSetStateWithoutRenderingSystemMessages() {
        val active = TikTokProto.parse(initResponse(
            sceneMessage("streak_new_recover_with_pet", 20)
        ))
        assertTrue(active.streaks.getValue(CONVERSATION).active)
        assertTrue(active.messages.isEmpty())

        val restorable = TikTokProto.parse(initResponse(sceneMessage("streak_end_with_restore_with_pet", 30)))
        assertTrue(restorable.streaks.getValue(CONVERSATION).restorable)

        val ended = TikTokProto.parse(initResponse(sceneMessage("streak_end_no_restore", 40)))
        assertFalse(ended.streaks.getValue(CONVERSATION).active)
        assertFalse(ended.streaks.getValue(CONVERSATION).restorable)
        assertNull(ended.streaks.getValue(CONVERSATION).value)
    }

    @Test
    fun commandCounterIsKeptUntilAnEndEvent() {
        val update = TikTokProto.parse(initResponse(commandMessage(3, 191, 20)))
        val streak = update.streaks.getValue(CONVERSATION)
        assertTrue(streak.active)
        assertEquals(191, streak.value)

        val ended = TikTokProto.parse(initResponse(commandMessage(3, 191, 20), commandMessage(2, null, 30)))
        assertNull(ended.streaks.getValue(CONVERSATION).value)
        assertFalse(ended.streaks.getValue(CONVERSATION).active)
    }

    @Test
    fun newerStateWinsWhenOlderHistoryIsMerged() {
        val current = TikTokStreak(active = true, value = 9, changedAt = 100)
        val olderEnd = TikTokStreak(changedAt = 20)
        assertEquals(current, TikTokProto.latestStreak(current, olderEnd))
    }

    @Test
    fun frontierUsesDeviceIdForUrlAndUserIdForAuth() {
        assertTrue(TikTokProto.frontierUrl("device-42").contains("device_id=device-42"))
        val auth = String(TikTokProto.buildFrontierAuth("user-99", 123), Charsets.ISO_8859_1)
        assertTrue(auth.contains("user-99"))
    }

    @Test
    fun gzipFrontierPayloadExposesCounterPush() {
        val payload = commandMessage(3, 191, 20)
        val frame = bytesField(8, gzip(payload))
        val push = TikTokProto.parseFrontierStreaks(frame).single()
        assertEquals(CONVERSATION, push.convId)
        assertEquals(3, push.cmdType)
        assertEquals(191, push.counter)
    }

    @Test
    fun conversationMetadataExposesReadState() {
        val read = TikTokProto.parse(initResponseWithConversation(conversation(maxIndex = 42, readIndex = 42)))
        val unread = TikTokProto.parse(initResponseWithConversation(conversation(maxIndex = 42, readIndex = 39)))

        assertEquals(0, read.convMeta.getValue(CONVERSATION).unread)
        assertEquals(3, unread.convMeta.getValue(CONVERSATION).unread)
    }

    @Test
    fun markReadRequestUsesV3CommandAndTimestampUs() {
        val meta = TikTokConvMeta(
            convId = CONVERSATION,
            convType = 1,
            convShortId = 2,
            ticket = "",
            maxIndex = 42,
            readIndex = 39
        )

        val request = TikTokProto.buildMarkReadRequest(
            emptyMap(),
            "device",
            meta,
            readMessageTimestampUs = 1_791_816_210_069_976L,
            conversationUnreadCount = 0,
            totalUnreadCount = 0
        )

        val description = TikTokProto.describeFrame(request)
        assertTrue(description.contains(".1 = 604"))
        assertTrue(description.contains(".2 = 1"))
        assertTrue(description.contains(".3 text 1.6.0"))
        assertTrue(description.contains("8.604.1 text $CONVERSATION"))
        assertTrue(description.contains("8.604.2 = 2"))
        assertTrue(description.contains("8.604.3 = 1"))
        assertTrue(description.contains("8.604.4 = 1791816210069976"))
        assertTrue(description.contains("8.604.5 = 0"))
        assertTrue(description.contains("8.604.6 = 0"))
    }

    @Test
    fun batchAckUsesBatchCommandAndServerMessageIds() {
        val request = TikTokProto.buildBatchAckRequest(
            emptyMap(),
            "device",
            listOf("123", "456")
        )

        val description = TikTokProto.describeFrame(request)
        assertTrue(description.contains(".1 = 707"))
        assertTrue(description.contains(".2 = 10000"))
        assertTrue(description.contains("8.707.1.1 text 123"))
        assertTrue(description.contains("8.707.1.1 text 456"))
        assertTrue(description.contains("8.707.1.3 = 7"))
        assertTrue(description.contains("8.707.1.6 = 1"))
    }

    @Test
    fun participantsReadIndexParsesBothPeers() {
        val addrA = varintField(1, 7469077275818066977L) + varintField(3, 1796476122104001L)
        val addrB = varintField(1, 7469075901474161686L) + varintField(3, 1796475748799790L)
        val group = bytesField(1, addrA) + bytesField(1, addrB)
        val frame = bytesField(6, bytesField(2000, group))

        val result = TikTokProto.parseParticipantsReadIndex(frame)

        assertEquals(1796476122104001L, result["7469077275818066977"])
        assertEquals(1796475748799790L, result["7469075901474161686"])
    }

    @Test
    fun participantsReadIndexRequestUsesShortIdFirst() {
        val request = TikTokProto.buildParticipantsReadIndexRequest(
            emptyMap(), "device", 7696878946750939424L, 1, CONVERSATION
        )
        val description = TikTokProto.describeFrame(request)
        assertTrue(description.contains(".1 = 2000"))
        assertTrue(description.contains(".2 = 10000"))
        assertTrue(description.contains("8.2000.1 = 7696878946750939424"))
        assertTrue(description.contains("8.2000.2 = 1"))
        assertTrue(description.contains("8.2000.3 text $CONVERSATION"))
    }

    private fun initResponse(vararg messages: ByteArray): ByteArray {
        val payload = messages.fold(ByteArray(0)) { all, message -> all + bytesField(1, message) }
        return bytesField(6, bytesField(203, payload))
    }

    private fun initResponseWithConversation(conversation: ByteArray): ByteArray =
        bytesField(6, bytesField(203, bytesField(2, conversation)))

    private fun sceneMessage(scene: String, timestamp: Long): ByteArray = message(timestamp = timestamp, scene = scene)

    private fun commandMessage(command: Int, counter: Int?, timestamp: Long): ByteArray {
        val value = counter?.let { varintField(3, it.toLong()) } ?: ByteArray(0)
        val commandBody = varintField(1, command.toLong()) + bytesField(2, value)
        return message(timestamp = timestamp, contentPb = bytesField(200, commandBody))
    }

    private fun conversation(maxIndex: Long, readIndex: Long): ByteArray =
        stringField(1, CONVERSATION) +
            varintField(2, 1) +
            varintField(3, 1) +
            varintField(11, maxIndex) +
            bytesField(51, varintField(17, readIndex))

    private fun message(
        timestamp: Long,
        scene: String = "",
        contentPb: ByteArray = ByteArray(0)
    ): ByteArray {
        var result = stringField(1, CONVERSATION) + varintField(3, timestamp) +
            varintField(7, 100) + varintField(10, timestamp)
        if (contentPb.isNotEmpty()) result += bytesField(20, contentPb)
        if (scene.isNotEmpty()) result += stringField(21, scene)
        return result
    }

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { it.write(bytes) }
        out.toByteArray()
    }

    private fun stringField(number: Int, value: String): ByteArray = bytesField(number, value.toByteArray())

    private fun bytesField(number: Int, value: ByteArray): ByteArray = ByteArrayOutputStream().use { out ->
        writeVarint(out, (number shl 3 or 2).toLong())
        writeVarint(out, value.size.toLong())
        out.write(value)
        out.toByteArray()
    }

    private fun varintField(number: Int, value: Long): ByteArray = ByteArrayOutputStream().use { out ->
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
        const val CONVERSATION = "0:1:100:200"
        const val SELF = "100"
    }
}
