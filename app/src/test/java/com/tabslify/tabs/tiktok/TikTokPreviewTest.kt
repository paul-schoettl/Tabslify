package com.tabslify.tabs.tiktok

import org.junit.Assert.assertEquals
import org.junit.Test

class TikTokPreviewTest {
    private val now = 1_800_000_000_000L
    private fun conv(
        text: String,
        kind: String = "",
        own: Boolean = false,
        timestamp: Long = now - 180_000L
    ) = TikTokConversation(
        convId = "chat",
        peerId = "peer",
        name = "Peer",
        lastTimestamp = timestamp,
        lastMessage = text,
        lastKind = kind,
        lastIsOwn = own
    )

    @Test fun ownUnreadTextUsesGermanAge() {
        assertEquals("vor 3 Minuten gesendet", previewOf(conv("Hallo", own = true), now = now))
    }

    @Test fun ownReadTextShowsDuGelesen() {
        val message = TikTokMessage(
            id = "1", convId = "chat", convHash = 1L, senderId = "self",
            text = "Hallo", timestamp = now - 180_000L, timestampUs = now * 1000L,
            isOwn = true
        )
        assertEquals("Du: [gelesen]", previewOf(conv("Hallo", own = true), message, now * 1000L, now))
    }

    @Test fun sharedVideoUsesStatusSentence() {
        assertEquals("Hat ein Video geteilt", previewOf(conv("🎬 TikTok-Video — Strand", kind = "video")))
    }

    @Test fun seenVideoShowsGesehen() {
        val message = TikTokMessage(
            id = "2", convId = "chat", convHash = 1L, senderId = "self",
            text = "🎬 Video", timestamp = now - 180_000L, timestampUs = now * 1000L,
            isOwn = true, mediaKind = "video"
        )
        assertEquals("gesehen", previewOf(conv("🎬 Video", kind = "video", own = true), message, now * 1000L, now))
    }

    @Test fun peerReactionUsesReactionSentence() {
        val message = TikTokMessage(
            id = "3", convId = "chat", convHash = 1L, senderId = "self",
            text = "Hallo", timestamp = now - 180_000L, isOwn = true,
            reactions = listOf("❤️"), peerReaction = "❤️"
        )
        assertEquals(
            "hat mit Herz auf deine Nachricht reagiert",
            previewOf(conv("Hallo", own = true), message, now = now)
        )
    }

    @Test fun videoQuoteStripsTrailingHashtags() {
        val message = TikTokMessage(
            id = "4", convId = "chat", convHash = 1L, senderId = "peer",
            text = "🎬 TikTok-Video — Strand #urlaub #meer", timestamp = now, isOwn = false, mediaKind = "video"
        )
        assertEquals("[Video] Strand", quoteToken(message))
    }

    @Test fun videoReplyLabelSurvivesWithoutParentMessage() {
        val reply = TikTokMessage(
            id = "5", convId = "chat", convHash = 1L, senderId = "peer",
            text = "Antwort", timestamp = now, isOwn = false,
            replyToId = "4", replyToText = "[Video]", replyToQuote = "[Video]"
        )
        val video = TikTokMessage(
            id = "4", convId = "chat", convHash = 1L, senderId = "peer",
            text = "🎬 TikTok-Video — Strand", timestamp = now - 1L, isOwn = false, mediaKind = "video"
        )
        assertEquals(REPLY_VIDEO_LABEL, if (isVideoReply(reply)) REPLY_VIDEO_LABEL else "")
        assertEquals("Video", replyTargetLabel(video))
    }
}
