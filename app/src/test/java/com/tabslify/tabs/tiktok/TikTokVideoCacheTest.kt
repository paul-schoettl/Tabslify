package com.tabslify.tabs.tiktok

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TikTokVideoCacheTest {
    private val base = 1_800_000_000_000L

    private fun message(
        id: String,
        kind: String,
        url: String,
        vid: String = ""
    ) = TikTokMessage(
        id = id, convId = "chat", convHash = 1L, senderId = "peer",
        text = "", timestamp = 1L, isOwn = false,
        mediaKind = kind, mediaUrl = url, mediaVid = vid
    )

    @Test
    fun stickerKeySurvivesAChangeOfCdnHostAndTicket() {
        val message = TikTokMessage(
            id = "first", convId = "chat-one", convHash = 0L, senderId = "sender",
            text = "", timestamp = 0L, isOwn = false, mediaKind = "sticker",
            mediaUrl = "https://cdn-one.example/assets/sticker.webp?ticket=first"
        )
        val reused = message.copy(
            id = "second", convId = "chat-two",
            mediaUrl = "https://cdn-two.example/assets/sticker.webp?ticket=second"
        )
        assertEquals(TikTokImageStore.keyFor(message), TikTokImageStore.keyFor(reused))
    }

    @Test fun extractsExpiryInSecondsAndMilliseconds() {
        assertEquals(1_800_001_234_000L, videoUrlExpiry("https://x/video.mp4?expire=1800001234"))
        assertEquals(1_800_001_234_000L, videoUrlExpiry("https://x/video.mp4?expire=1800001234000"))
    }

    @Test fun filtersExpiredUrlsAndKeepsCandidateOrder() {
        val now = base
        val expired = "https://x/old.mp4?expire=${now / 1000L - 10}"
        val valid = "https://x/new.mp4?expire=${now / 1000L + 100}"
        val noExpiry = "https://x/permanent.mp4"
        val urls = usableVideoUrls(listOf(expired, valid, noExpiry, valid), now)
        assertEquals(listOf(valid, noExpiry), urls)
    }

    @Test fun stickerCacheKeyIsSharedAcrossChatsAndSignatures() {
        val first = message("m1", "sticker", "https://cdn/x/sticker.webp?sign=one")
        val second = message("m2", "sticker", "https://cdn/x/sticker.webp?sign=two")
        val other = message("m3", "sticker", "https://cdn/x/other.webp")
        assertEquals(TikTokImageStore.keyFor(first), TikTokImageStore.keyFor(second))
        assertNotEquals(TikTokImageStore.keyFor(first), TikTokImageStore.keyFor(other))
    }

    @Test fun videoCoverCacheKeyIsSharedAcrossMessages() {
        val first = message("m1", "video", "https://cdn/x/cover.jpg?sign=one", vid = "123")
        val second = message("m2", "video", "https://cdn/x/cover.jpg?sign=two", vid = "123")
        val other = message("m3", "video", "https://cdn/x/cover.jpg", vid = "456")
        assertEquals(TikTokImageStore.keyFor(first), TikTokImageStore.keyFor(second))
        assertNotEquals(TikTokImageStore.keyFor(first), TikTokImageStore.keyFor(other))
        assertTrue(TikTokImageStore.keyFor(first).startsWith("cover-"))
    }
}
