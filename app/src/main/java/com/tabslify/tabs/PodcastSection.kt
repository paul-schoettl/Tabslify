package com.tabslify.tabs

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.tabslify.R
import com.tabslify.core.logging.Log
import com.tabslify.core.logging.LogThrottle
import com.tabslify.core.objects.Config
import com.tabslify.core.ui.Accent
import com.tabslify.core.ui.BgCard
import com.tabslify.core.ui.ErrorRed
import com.tabslify.core.ui.TextPrimary
import com.tabslify.core.ui.TextSecondary
import com.tabslify.core.ui.TextTertiary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

private const val TAG_PODCAST = "PodcastSection"
private const val PODCAST_BUCKET = "podcasts"
private const val PODCAST_INDEX_PATH = "news/episodes.json"
private const val PODCAST_MAX_EPISODES = 30

private data class PodcastEpisode(
    val date: String,
    val title: String,
    val path: String,
    val durationSeconds: Double,
    val sizeBytes: Long,
)

private fun parseEpisodes(body: String): List<PodcastEpisode> {
    val array = try {
        JSONArray(body)
    } catch (e: Exception) {
        Log.w(TAG_PODCAST, "Index ist kein JSON-Array: ${e.message}")
        return emptyList()
    }
    val episodes = mutableListOf<PodcastEpisode>()
    for (index in 0 until array.length()) {
        val entry = array.optJSONObject(index) ?: continue
        val path = entry.optString("path").trim()
        if (path.isEmpty()) continue
        episodes += PodcastEpisode(
            date = entry.optString("date"),
            title = entry.optString("title").ifBlank { entry.optString("date") },
            path = path,
            durationSeconds = entry.optDouble("duration_seconds", 0.0),
            sizeBytes = entry.optLong("size_bytes", 0L),
        )
    }
    return episodes
}

private fun podcastBaseUrl(): String =
    "${Config.SUPABASE_URL}/storage/v1/object/public/$PODCAST_BUCKET/"

private fun episodeDateLabel(date: String): String {
    val parsed = try {
        LocalDate.parse(date)
    } catch (e: Exception) {
        return date
    }
    return parsed.format(DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.GERMANY))
}

private fun formatMinutes(seconds: Double): String {
    if (seconds <= 0.0) return ""
    return "${(seconds / 60.0).toInt()} min"
}

private suspend fun fetchEpisodes(): List<PodcastEpisode> {
    val url = podcastBaseUrl() + PODCAST_INDEX_PATH
    val body = withContext(Dispatchers.IO) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            requestMethod = "GET"
        }
        try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${connection.responseCode}")
            }
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
    return parseEpisodes(body)
}

@Composable
fun PodcastSection(modifier: Modifier = Modifier, refreshKey: Int = 0) {
    val context = LocalContext.current
    var episodes by remember { mutableStateOf<List<PodcastEpisode>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var playingPath by remember { mutableStateOf<String?>(null) }
    var isBuffering by remember { mutableStateOf(false) }
    var playbackError by remember { mutableStateOf<String?>(null) }
    var positionMs by remember { mutableFloatStateOf(0f) }
    var durationMs by remember { mutableFloatStateOf(1f) }

    LaunchedEffect(refreshKey) {
        isLoading = true
        errorText = null
        try {
            episodes = fetchEpisodes()
            LogThrottle.recovered(TAG_PODCAST, "podcast-index", "Podcast-Index wieder erreichbar")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogThrottle.warnOnceUntilRecovered(
                TAG_PODCAST,
                "podcast-index",
                "Podcast-Index nicht erreichbar: ${e.message}"
            )
            errorText = e.message ?: e.javaClass.simpleName
        } finally {
            isLoading = false
        }
    }

    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG_PODCAST, "Podcast-Wiedergabe fehlgeschlagen: ${error.errorCodeName}")
                playbackError = error.errorCodeName
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(player, playingPath) {
        if (playingPath == null) {
            player.pause()
            return@LaunchedEffect
        }
        playbackError = null
        player.setMediaItem(MediaItem.fromUri(podcastBaseUrl() + playingPath))
        player.prepare()
        player.play()
    }

    LaunchedEffect(player, playingPath) {
        while (playingPath != null) {
            positionMs = player.currentPosition.toFloat()
            val known = player.duration
            if (known > 0L) durationMs = known.toFloat()
            delay(500.milliseconds)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.Headphones,
                contentDescription = null,
                tint = Accent,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.podcast_section_title),
                color = TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(R.string.podcast_section_subtitle),
                color = TextTertiary,
                fontSize = 11.sp,
            )
        }
        Spacer(Modifier.height(10.dp))

        when {
            isLoading && episodes.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(72.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = Accent, modifier = Modifier.size(22.dp))
                }
            }

            errorText != null && episodes.isEmpty() -> {
                Text(
                    text = stringResource(R.string.podcast_section_error),
                    color = ErrorRed,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = errorText.orEmpty(),
                    color = TextTertiary,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            episodes.isEmpty() -> {
                Text(
                    text = stringResource(R.string.podcast_section_empty),
                    color = TextSecondary,
                    fontSize = 13.sp,
                )
            }

            else -> {
                episodes.take(PODCAST_MAX_EPISODES).forEach { episode ->
                    val isPlaying = playingPath == episode.path
                    PodcastEpisodeRow(
                        episode = episode,
                        isPlaying = isPlaying,
                        isBuffering = isBuffering && isPlaying,
                        positionMs = if (isPlaying) positionMs else 0f,
                        durationMs = if (isPlaying) durationMs else 1f,
                        errorText = if (isPlaying) playbackError else null,
                        onPlay = {
                            if (isPlaying) {
                                playingPath = null
                            } else {
                                positionMs = 0f
                                durationMs = (episode.durationSeconds * 1000.0).toFloat()
                                    .takeIf { it > 0f } ?: 1f
                                playingPath = episode.path
                            }
                        },
                        onSeek = { millis ->
                            player.seekTo(millis)
                            positionMs = millis.toFloat()
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}

@Composable
private fun PodcastEpisodeRow(
    episode: PodcastEpisode,
    isPlaying: Boolean,
    isBuffering: Boolean,
    positionMs: Float,
    durationMs: Float,
    errorText: String?,
    onPlay: () -> Unit,
    onSeek: (Long) -> Unit,
) {
    val range = 0f..durationMs.coerceAtLeast(1f)
    val seekState = remember(episode.path, range) {
        SliderState(
            value = positionMs.coerceIn(range.start, range.endInclusive),
            steps = 0,
            trackRange = range,
        )
    }
    if (!seekState.isDragging) {
        seekState.value = positionMs.coerceIn(range.start, range.endInclusive)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(BgCard.copy(alpha = 0.94f))
            .clickable { onPlay() }
            .padding(12.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { onPlay() },
                    modifier = Modifier.size(38.dp),
                ) {
                    when {
                        isBuffering -> CircularProgressIndicator(
                            color = Accent,
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )

                        isPlaying -> Icon(
                            imageVector = Icons.Default.Pause,
                            contentDescription = stringResource(R.string.podcast_pause),
                            tint = Accent,
                            modifier = Modifier.size(22.dp),
                        )

                        else -> Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = stringResource(R.string.podcast_play),
                            tint = Accent,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = episode.title,
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = buildString {
                            append(episodeDateLabel(episode.date))
                            val minutes = formatMinutes(episode.durationSeconds)
                            if (minutes.isNotEmpty()) {
                                append(" · ")
                                append(minutes)
                            }
                        },
                        color = TextTertiary,
                        fontSize = 11.sp,
                    )
                }
                if (isPlaying) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = null,
                        tint = Accent,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            if (isPlaying) {
                Spacer(Modifier.height(6.dp))
                Slider(
                    state = seekState,
                    onValueChange = { value ->
                        seekState.value = value
                    },
                    onValueChangeFinished = {
                        onSeek(seekState.value.toLong())
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = Accent,
                        activeTrackColor = Accent,
                    ),
                )
                Spacer(Modifier.height(2.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = formatClock(positionMs.toLong()),
                        color = TextTertiary,
                        fontSize = 10.sp,
                    )
                    Text(
                        text = formatClock(durationMs.toLong()),
                        color = TextTertiary,
                        fontSize = 10.sp,
                    )
                }
            }
            errorText?.let { message ->
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.podcast_playback_error, message),
                    color = ErrorRed,
                    fontSize = 11.sp,
                )
            }
        }
    }
}

private fun formatClock(milliseconds: Long): String {
    val totalSeconds = (milliseconds / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "%d:%02d".format(minutes, seconds)
}
