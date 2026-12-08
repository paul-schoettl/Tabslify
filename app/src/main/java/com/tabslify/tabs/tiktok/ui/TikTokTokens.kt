package com.tabslify.tabs.tiktok.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

object TikTokTokens {

    val ScreenPadding = 16.dp
    val RowPaddingH = 16.dp
    val RowPaddingV = 10.dp
    val ItemGap = 2.dp

    val AvatarInbox = 52.dp
    val AvatarProfile = 96.dp
    val AvatarRingWidth = 2.dp

    val BubbleRadius = 18.dp
    val BubbleRadiusTail = 6.dp
    val BubblePaddingH = 12.dp
    val BubblePaddingV = 8.dp

    val PillRadius = 999.dp

    val ComposerRadius = 22.dp

    val OwnBubbleColor = Color(0xFF5A4AD8)
    val PeerBubbleColor = Color(0xFF1D1D25)
    val OwnBubbleText = Color(0xFFF4F4F7)
    val PeerBubbleText = Color(0xFFEDEDF2)
    const val TIMESTAMP_ALPHA = 0.55f
    const val REPLY_QUOTE_ALPHA = 0.14f

    val AccentRing = Color(0xFF7C6CFF)
    val UnreadDot = Color(0xFF7C6CFF)
    val StreakFlame = Color(0xFFFF8A3D)
    val StreakGrey = Color(0xFF9AA0A6)

    val DatePillShape = RoundedCornerShape(PillRadius)
    val BubbleShapePeer = RoundedCornerShape(
        topStart = BubbleRadiusTail,
        topEnd = BubbleRadius,
        bottomEnd = BubbleRadius,
        bottomStart = BubbleRadius
    )
    val BubbleShapeOwn = RoundedCornerShape(
        topStart = BubbleRadius,
        topEnd = BubbleRadiusTail,
        bottomEnd = BubbleRadius,
        bottomStart = BubbleRadius
    )
}
