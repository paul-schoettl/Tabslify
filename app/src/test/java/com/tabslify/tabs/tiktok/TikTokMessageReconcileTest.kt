package com.tabslify.tabs.tiktok

import org.junit.Assert.assertEquals
import org.junit.Test

class TikTokMessageReconcileTest {
    private fun message(id: String, reactions: List<String> = emptyList()) = TikTokMessage(
        id = id, convId = "chat", convHash = 1L, senderId = "peer",
        text = id, timestamp = id.toLong(), isOwn = false, reactions = reactions
    )

    @Test fun keepsPushReceivedDuringFetch() {
        val result = reconcileFetchedMessages(
            beforeFetch = listOf(message("1")),
            current = listOf(message("1"), message("2")),
            fetched = listOf(message("1"))
        )
        assertEquals(listOf("1", "2"), result.map { it.id })
    }

    @Test fun keepsReactionChangedDuringFetch() {
        val result = reconcileFetchedMessages(
            beforeFetch = listOf(message("1")),
            current = listOf(message("1", listOf("heart"))),
            fetched = listOf(message("1"))
        )
        assertEquals(listOf("heart"), result.single().reactions)
    }

    @Test fun doesNotRestoreDeletedMessageFromOlderResponse() {
        val result = reconcileFetchedMessages(
            beforeFetch = listOf(message("1")),
            current = emptyList(),
            fetched = listOf(message("1"))
        )
        assertEquals(emptyList<TikTokMessage>(), result)
    }

    @Test fun preservesReplyQuoteWhenLaterFetchOmitsIt() {
        val reply = message("2").copy(
            replyToId = "1",
            replyToText = "[Video]",
            replyToQuote = "[Video]"
        )
        val result = reconcileFetchedMessages(
            beforeFetch = listOf(message("1"), reply),
            current = listOf(message("1"), reply),
            fetched = listOf(message("1"), message("2"))
        )
        assertEquals("[Video]", result.single { it.id == "2" }.replyToText)
        assertEquals("[Video]", result.single { it.id == "2" }.replyToQuote)
        assertEquals("1", result.single { it.id == "2" }.replyToId)
    }

    @Test fun preservesMediaCommentAndStreamOnEmptyRefresh() {
        val video = message("3").copy(
            mediaKind = "video",
            mediaVid = "123",
            mediaStream = "https://cdn.invalid/new.mp4",
            mediaUrl = "https://cdn.invalid/cover.jpg",
            mediaComment = "Kommentar"
        )
        val result = reconcileFetchedMessages(
            beforeFetch = listOf(video),
            current = listOf(video),
            fetched = listOf(message("3").copy(mediaKind = "video", mediaVid = "123"))
        )
        val merged = result.single()
        assertEquals("https://cdn.invalid/new.mp4", merged.mediaStream)
        assertEquals("https://cdn.invalid/cover.jpg", merged.mediaUrl)
        assertEquals("Kommentar", merged.mediaComment)
    }

    @Test fun historyPageDoesNotBecomeUnreadCount() {
        val page = listOf(message("1"), message("2"), message("3"))
        assertEquals(0, countFreshIncoming(page, emptySet(), 0L, conversationOpen = true))
        assertEquals(0, countFreshIncoming(page, setOf("1", "2"), 3L, conversationOpen = false))
        assertEquals(1, countFreshIncoming(page, setOf("1", "2"), 2L, conversationOpen = false))
        assertEquals(0, countFreshIncoming(page, emptySet(), 0L, conversationOpen = false))
    }
}
