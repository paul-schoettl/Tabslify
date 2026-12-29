package com.tabslify.tabs.tiktok

import java.util.Calendar
import java.util.TimeZone

internal const val REPLY_VIDEO_LABEL = "Antwort auf Video"

internal fun isVideoQuoteText(value: String): Boolean {
    val text = value.trim()
    return text == "[Video]" || text == REPLY_VIDEO_LABEL ||
        text.startsWith("[Video] ") || text.startsWith("🎬 Video") ||
        text.startsWith("🎬 TikTok-Video")
}

internal fun isVideoReply(message: TikTokMessage, parent: TikTokMessage? = null): Boolean {
    if (parent?.mediaKind == "video") return true
    if (message.replyToId.isEmpty() && message.replyToText.isEmpty() && message.replyToQuote.isEmpty()) return false
    return isVideoQuoteText(message.replyToQuote) || isVideoQuoteText(message.replyToText)
}

internal fun replyTargetLabel(message: TikTokMessage): String = when (message.mediaKind) {
    "video" -> "Video"
    "photo" -> "Foto"
    "sticker" -> "Sticker"
    "voice" -> "Sprachnachricht"
    else -> message.text.ifEmpty { "Medien" }
}

internal fun stripTrailingHashtags(value: String): String =
    value.replace(Regex("(?:\\s*[#＃][^\\s#＃]+)+$"), "").trim()

private fun shareTitle(value: String): String {
    val separator = value.indexOf(" — ")
    if (separator < 0) return ""
    return value.substring(separator + 3).replace(Regex("\\s+"), " ").trim()
}

internal fun quoteToken(message: TikTokMessage): String {
    val kind = message.mediaKind
    val raw = message.text.replace("\r", "").trim()
    val flat = raw.replace(Regex("\\s+"), " ").trim()
    if (kind == "sticker" || flat == TikTokProto.PLACEHOLDER_STICKER) return "[Sticker]"
    if (kind == "voice" || flat.startsWith("🎤 Sprache")) return "[Sprachnachricht]"
    if (flat.startsWith("🔴 Live")) return "[LIVE]"
    if (flat.startsWith("📖 Story") || flat.contains("Story-Reaktion")) return "[Story]"
    if (kind == "photo" || flat.startsWith("🖼️ Bild") || flat.startsWith("🖼️ TikTok-Foto")) {
        val title = shareTitle(flat)
        return if (title.isNotEmpty()) "[Foto] $title" else "[Foto]"
    }
    if (kind == "video" || flat.startsWith("🎬 Video") || flat.startsWith("🎬 TikTok-Video")) {
        val title = stripTrailingHashtags(shareTitle(flat))
        return if (title.isNotEmpty()) "[Video] $title" else "[Video]"
    }
    var body = raw
    if (body.startsWith("↩ ")) {
        val newline = body.indexOf('\n')
        body = if (newline >= 0) body.substring(newline + 1).trim()
        else body.removePrefix("↩").trim()
    }
    body = body.replace(Regex("^(ℹ️|👉|👋|🐾|📨|📖)\\s*"), "")
    return body.replace(Regex("\\s+"), " ").trim()
}

internal fun previewAge(
    timestamp: Long,
    now: Long = System.currentTimeMillis(),
    zone: TimeZone = TimeZone.getDefault()
): String {
    if (timestamp <= 0L) return ""
    val diff = (now - timestamp).coerceAtLeast(0L)
    if (diff < 60_000L) return "gerade"
    val day = dayStart(timestamp, zone)
    val yesterday = Calendar.getInstance(zone).apply {
        timeInMillis = now
        add(Calendar.DAY_OF_YEAR, -1)
    }.timeInMillis
    if (day == dayStart(yesterday, zone) && day != dayStart(now, zone)) return "gestern"
    val minutes = diff / 60_000L
    if (minutes < 60L) return "vor $minutes ${if (minutes == 1L) "Minute" else "Minuten"}"
    val hours = diff / 3_600_000L
    if (hours < 24L) return "vor $hours ${if (hours == 1L) "Stunde" else "Stunden"}"
    val days = maxOf(2L, diff / 86_400_000L)
    return "vor $days ${if (days == 1L) "Tag" else "Tagen"}"
}

private fun dayStart(timestamp: Long, zone: TimeZone): Long =
    Calendar.getInstance(zone).apply {
        timeInMillis = timestamp
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

private fun reactionWord(emoji: String): String = when (emoji) {
    "❤️", "❤", "♥️" -> "Herz"
    else -> emoji
}

private fun peerReaction(message: TikTokMessage): String {
    if (message.peerReaction.isNotEmpty()) return message.peerReaction
    return message.reactions.firstOrNull { it.isNotEmpty() && it != message.myReaction }.orEmpty()
}

fun previewOf(
    conversation: TikTokConversation,
    latest: TikTokMessage? = null,
    peerReadIndexUs: Long = 0L,
    now: Long = System.currentTimeMillis()
): String {
    val newest = latest?.takeIf { it.timestamp >= conversation.lastTimestamp }
    val kind = newest?.mediaKind ?: conversation.lastKind
    val own = newest?.isOwn ?: conversation.lastIsOwn
    val timestamp = newest?.timestamp ?: conversation.lastTimestamp
    val age = previewAge(timestamp, now)
    val text = newest?.text ?: conversation.lastMessage
    val flat = text.replace(Regex("\\s+"), " ").trim()
    fun clip(line: String) = if (line.length > 140) line.take(139) + "…" else line
    if (own && newest != null && kind.isEmpty()) {
        val reaction = peerReaction(newest)
        if (reaction.isNotEmpty()) return clip("hat mit ${reactionWord(reaction)} auf deine Nachricht reagiert")
    }
    val isVideo = kind == "video" || flat.startsWith("🎬 TikTok-Video") || flat.startsWith("🎬 Video")
    if (isVideo) {
        val read = newest != null && own && newest.timestampUs > 0L &&
            newest.timestampUs <= peerReadIndexUs
        if (own && read) return "gesehen"
        return if (own) "Du hast ein Video geteilt" else "Hat ein Video geteilt"
    }
    if (own && kind.isEmpty()) {
        val read = newest != null && newest.timestampUs > 0L && newest.timestampUs <= peerReadIndexUs
        if (read) return "Du: [gelesen]"
        return if (age.isNotEmpty()) "$age gesendet" else "gesendet"
    }
    if (kind == "sticker" || flat == TikTokProto.PLACEHOLDER_STICKER) {
        return if (own) "Du hast einen Sticker gesendet" else "hat einen Sticker gesendet"
    }
    if (kind == "photo" || flat.startsWith("🖼️ Bild") || flat.startsWith("🖼️ TikTok-Foto")) {
        return if (own) "Du hast ein 📷 gesendet" else "hat ein 📷 gesendet"
    }
    val body = if (newest != null) quoteToken(newest) else {
        val kindText = conversation.lastKind
        val tmp = TikTokMessage(
            id = conversation.convId,
            convId = conversation.convId,
            convHash = 0L,
            senderId = conversation.peerId,
            text = conversation.lastMessage,
            timestamp = conversation.lastTimestamp,
            isOwn = conversation.lastIsOwn,
            mediaKind = kindText
        )
        quoteToken(tmp)
    }
    return if (body.isNotEmpty()) clip(body) else "Noch keine Nachrichten"
}
