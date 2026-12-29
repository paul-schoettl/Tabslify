package com.tabslify.tabs.tiktok

private fun reconcileKey(message: TikTokMessage): String =
    message.id.ifEmpty { "${message.convId}:${message.timestamp}:${message.text}" }

internal fun countFreshIncoming(
    messages: List<TikTokMessage>,
    knownKeys: Set<String>,
    previousLatest: Long,
    conversationOpen: Boolean
): Int {
    if (conversationOpen || previousLatest <= 0L) return 0
    return messages.count {
        !it.isOwn && reconcileKey(it) !in knownKeys && it.timestamp > previousLatest
    }
}

internal fun stabilizeMessage(
    previous: TikTokMessage?,
    incoming: TikTokMessage
): TikTokMessage {
    if (previous == null) return incoming
    var merged = incoming
    if (incoming.mediaKind == previous.mediaKind) {
        if (merged.mediaUrl.isEmpty()) merged = merged.copy(mediaUrl = previous.mediaUrl)
        if (merged.mediaStream.isEmpty()) merged = merged.copy(mediaStream = previous.mediaStream)
        if (merged.mediaKey.isEmpty()) merged = merged.copy(mediaKey = previous.mediaKey)
        if (merged.mediaComment.isEmpty()) merged = merged.copy(mediaComment = previous.mediaComment)
        if (merged.mediaVid.isEmpty()) merged = merged.copy(mediaVid = previous.mediaVid)
        if (merged.mediaDuration <= 0L) merged = merged.copy(mediaDuration = previous.mediaDuration)
        if (merged.mediaWave.isEmpty()) merged = merged.copy(mediaWave = previous.mediaWave)
    }
    val previousReplyId = previous.replyToId
    val incomingReplyId = merged.replyToId
    if (incomingReplyId.isEmpty() && previousReplyId.isNotEmpty()) {
        merged = merged.copy(
            replyToId = previousReplyId,
            replyToText = previous.replyToText,
            replyToQuote = previous.replyToQuote
        )
    } else if (incomingReplyId.isNotEmpty() && incomingReplyId == previousReplyId) {
        if (merged.replyToText.isEmpty()) merged = merged.copy(replyToText = previous.replyToText)
        if (merged.replyToQuote.isEmpty()) merged = merged.copy(replyToQuote = previous.replyToQuote)
    }
    return merged
}

internal fun reconcileFetchedMessages(
    beforeFetch: List<TikTokMessage>,
    current: List<TikTokMessage>,
    fetched: List<TikTokMessage>
): List<TikTokMessage> {
    val before = beforeFetch.associateBy(::reconcileKey)
    val result = LinkedHashMap<String, TikTokMessage>()
    for (message in current) result[reconcileKey(message)] = message
    for (message in fetched) {
        val key = reconcileKey(message)
        val previous = before[key] ?: result[key]
        val latest = result[key]
        if (before[key] != null && latest == null) continue
        result[key] = if (before[key] != null && latest != null && latest != previous) {
            latest
        } else {
            stabilizeMessage(previous, message)
        }
    }
    return result.values.toList()
}
