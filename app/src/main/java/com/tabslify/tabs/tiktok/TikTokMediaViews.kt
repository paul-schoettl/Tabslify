package com.tabslify.tabs.tiktok

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

@Composable
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
fun TikTokVideoPlayer(
    urls: List<String>,
    modifier: Modifier = Modifier,
    startMuted: Boolean = false,
    autoPlay: Boolean = false,
    warmKey: String = "",
    onExhausted: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val cookie = remember(urls) { TikTokCookieRepository.cachedCookie(context) }
    val exhaustedState = rememberUpdatedState(onExhausted)
    val retryState = rememberUpdatedState(onRetry)
    var isMuted by remember(urls) { mutableStateOf(startMuted) }
    var index by remember(urls) { mutableIntStateOf(0) }
    var failed by remember(urls) { mutableStateOf(false) }
    val current = urls.getOrNull(index).orEmpty()
    val warmed = remember(warmKey, urls, cookie) {
        if (warmKey.isNotEmpty()) TikTokVideoWarm.take(context, warmKey, urls, cookie) else null
    }
    val exo = remember(warmed, urls, cookie) {
        warmed ?: run {
            val dataSource = DefaultHttpDataSource.Factory()
                .setDefaultRequestProperties(
                    mapOf(
                        "Cookie" to cookie,
                        "User-Agent" to TikTokOfflineDownloader.APP_USER_AGENT,
                        "Referer" to TikTokOfflineDownloader.REFERER
                    )
                )
            ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
                .setLoadControl(
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMs(
                            15_000,
                            50_000,
                            1_000,
                            1_500
                        )
                        .build()
                )
                .build()
                .apply {
                    repeatMode = Player.REPEAT_MODE_ONE
                    playWhenReady = autoPlay
                }
        }
    }
    var preparedUrl by remember(exo) { mutableStateOf(if (warmed != null) current else "") }
    LaunchedEffect(exo, warmKey) {
        if (warmKey.isNotEmpty() && warmed == null) TikTokVideoWarm.activate(warmKey)
    }
    DisposableEffect(exo) {
        val horcher = object : Player.Listener {
            override fun onPlayerError(playbackError: PlaybackException) {
                Log.w(
                    TAG_MEDIA,
                    "Video-Variante ${index + 1}/${urls.size} fehlgeschlagen: " +
                        "${playbackError.errorCodeName} ${playbackError.message}"
                )
                if (index + 1 < urls.size) index++ else {
                    failed = true
                    exhaustedState.value?.invoke()
                }
            }
        }
        exo.addListener(horcher)
        onDispose {
            exo.removeListener(horcher)
            exo.release()
            if (warmKey.isNotEmpty()) TikTokVideoWarm.release(warmKey)
        }
    }
    LaunchedEffect(exo, current) {
        if (current.isEmpty()) return@LaunchedEffect
        failed = false
        if (preparedUrl != current) {
            exo.setMediaItem(MediaItem.fromUri(current))
            exo.prepare()
            preparedUrl = current
        }
        exo.playWhenReady = autoPlay
    }
    LaunchedEffect(exo, isMuted) {
        exo.volume = if (isMuted) 0f else 1f
    }
    Box(modifier = modifier) {
        if (failed) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Video nicht abspielbar",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium
                )
                if (retryState.value != null) {
                    TextButton(onClick = { retryState.value?.invoke() }) {
                        Text("Erneut laden", color = Color.White)
                    }
                }
            }
        } else {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = true
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    }
                },
                update = { view -> view.player = exo },
                modifier = Modifier.fillMaxSize()
            )
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color.Black.copy(alpha = 0.45f),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 58.dp, bottom = 14.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .clickable { isMuted = !isMuted }
            ) {
                Text(
                    text = if (isMuted) "🔇" else "🔊",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }
    }
}

@Composable
fun TikTokVideoMessage(
    message: TikTokMessage,
    modifier: Modifier = Modifier,
    startMuted: Boolean = false,
    autoPlay: Boolean = false
) {
    val context = LocalContext.current
    val direct = usableVideoUrls(listOf(message.mediaStream))
    var urls by remember(message.convId, message.id) { mutableStateOf(direct) }
    var resolving by remember(message.convId, message.id) { mutableStateOf(direct.isEmpty()) }
    var loadError by remember(message.convId, message.id) { mutableStateOf(false) }
    var attempt by remember(message.convId, message.id) { mutableIntStateOf(0) }
    var autoRetried by remember(message.convId, message.id) { mutableStateOf(false) }
    LaunchedEffect(message.convId, message.id, attempt) {
        if (attempt == 0 && direct.isNotEmpty()) return@LaunchedEffect
        resolving = true
        loadError = false
        urls = try {
            if (message.mediaVid.isNotEmpty()) {
                TikTokFeedApi.videoById(context, message.mediaVid, forceRefresh = attempt > 0)
                    ?.urls.orEmpty().let { usableVideoUrls(it) }
            } else {
                usableVideoUrls(listOf(TikTokDmClient.refreshVideoStream(context, message)))
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG_MEDIA, "Videoquelle konnte nicht geladen werden: ${error.javaClass.simpleName}")
            emptyList()
        }
        resolving = false
        loadError = urls.isEmpty()
    }
    fun retry() {
        attempt++
        urls = emptyList()
        resolving = true
        loadError = false
    }
    Box(modifier = modifier) {
        TikTokMedia(
            message = message,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize()
        )
        when {
            urls.isNotEmpty() -> key(message.id, attempt, urls) {
                TikTokVideoPlayer(
                    urls = urls,
                    modifier = Modifier.fillMaxSize(),
                    startMuted = startMuted,
                    autoPlay = autoPlay,
                    warmKey = message.id,
                    onExhausted = {
                        if (!autoRetried) {
                            autoRetried = true
                            retry()
                        }
                    },
                    onRetry = { retry() }
                )
            }

            resolving -> CircularProgressIndicator(color = Color.White)

            loadError -> Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Video nicht abspielbar",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium
                )
                TextButton(onClick = { retry() }) {
                    Text("Erneut laden", color = Color.White)
                }
            }

            else -> Text(
                text = "Video nicht abspielbar",
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.align(Alignment.Center)
            )
        }
    }
}

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class TikTokVoicePlayback(private val context: Context, private val scope: CoroutineScope) {
    var activeId by mutableStateOf("")
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var isBuffering by mutableStateOf(false)
        private set
    var hasError by mutableStateOf(false)
        private set
    var position by mutableLongStateOf(0L)
        private set
    var duration by mutableLongStateOf(0L)
        private set

    private var player: ExoPlayer? = null
    private var progressJob: Job? = null
    private var retryJob: Job? = null
    private var generation = 0
    private var triedRemoteFallback = false
    private var triedUrlRenewal = false

    fun toggle(message: TikTokMessage) {
        if (activeId == message.id && player != null && !hasError) {
            if (player!!.isPlaying) player!!.pause() else player!!.play()
            return
        }
        triedRemoteFallback = false
        triedUrlRenewal = false
        start(message, TikTokVoiceStore.path(context, message.id).ifEmpty { message.mediaStream })
    }

    private fun start(message: TikTokMessage, source: String) {
        releasePlayer()
        activeId = message.id
        duration = message.mediaDuration
        position = 0L
        hasError = source.isEmpty()
        if (source.isEmpty()) return
        val currentGeneration = ++generation
        val cookie = TikTokCookieRepository.cachedCookie(context)
        val dataSource = DefaultHttpDataSource.Factory().setDefaultRequestProperties(
            mapOf(
                "Cookie" to cookie,
                "User-Agent" to TikTokOfflineDownloader.APP_USER_AGENT,
                "Referer" to TikTokOfflineDownloader.REFERER
            )
        )
        val local = !source.startsWith("http")
        val exo = ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                if (local) DefaultMediaSourceFactory(context) else DefaultMediaSourceFactory(dataSource)
            ).build()
        player = exo
        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                if (currentGeneration != generation) return
                isPlaying = playing
                if (playing) {
                    progressJob?.cancel()
                    progressJob = scope.launch {
                        while (isActive) {
                            position = exo.currentPosition.coerceAtLeast(0L)
                            delay(200.milliseconds)
                        }
                    }
                } else {
                    progressJob?.cancel()
                    position = exo.currentPosition.coerceAtLeast(0L)
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (currentGeneration != generation) return
                isBuffering = state == Player.STATE_BUFFERING
                if (state == Player.STATE_READY && exo.duration > 0L) duration = exo.duration
                if (state == Player.STATE_ENDED) {
                    exo.pause()
                    exo.seekTo(0L)
                    position = 0L
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (currentGeneration != generation) return
                if (local && !triedRemoteFallback && message.mediaStream.isNotEmpty()) {
                    triedRemoteFallback = true
                    scope.launch {
                        if (currentGeneration == generation) start(message, message.mediaStream)
                    }
                    return
                }
                if (triedUrlRenewal) {
                    hasError = true
                    isBuffering = false
                    return
                }
                triedUrlRenewal = true
                retryJob = scope.launch {
                    TikTokDmClient.renewMediaUrl(context, message.convId)
                    if (currentGeneration != generation) return@launch
                    val fresh = TikTokDmClient.feed.value.messages
                        .firstOrNull { it.convId == message.convId && it.id == message.id }
                        ?.mediaStream.orEmpty()
                    if (fresh.isNotEmpty()) {
                        retryJob = null
                        start(message, fresh)
                    }
                    else { hasError = true; isBuffering = false }
                }
            }
        })
        exo.setMediaItem(MediaItem.fromUri(source))
        exo.prepare()
        exo.play()
    }

    fun seekTo(value: Long) {
        player?.seekTo(value.coerceIn(0L, duration))
        position = value.coerceIn(0L, duration)
    }

    private fun releasePlayer() {
        generation++
        retryJob?.cancel()
        progressJob?.cancel()
        player?.release()
        player = null
        isPlaying = false
        isBuffering = false
    }

    fun release() {
        releasePlayer()
        activeId = ""
    }
}

@Composable
fun TikTokVoicePlayer(
    modifier: Modifier = Modifier,
    message: TikTokMessage,
    playback: TikTokVoicePlayback,
    tint: Color = Color.White
) {
    val active = playback.activeId == message.id
    val isPlaying = active && playback.isPlaying
    val isBuffering = active && playback.isBuffering
    val hasError = active && playback.hasError
    val position = if (active) playback.position else 0L
    val total = if (active) playback.duration else message.mediaDuration
    if (hasError) {
        Text("🎤 Sprachnachricht · Ton nicht abrufbar", color = tint,
            style = MaterialTheme.typography.bodyMedium, modifier = modifier.clickable { playback.toggle(message) })
        return
    }
    val progress = if (total > 0L) (position.toFloat() / total).coerceIn(0f, 1f) else 0f
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.18f))
                .clickable { playback.toggle(message) },
            contentAlignment = Alignment.Center
        ) {
            if (isBuffering && !isPlaying) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = tint
                )
            } else {
                Icon(
                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (isPlaying) "Pause" else "Abspielen",
                    tint = tint,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(22.dp)
                    .pointerInput(total) {
                        detectTapGestures { point ->
                            if (total > 0L && size.width > 0) {
                                if (active) playback.seekTo((point.x / size.width * total).toLong())
                            }
                        }
                    },
                contentAlignment = Alignment.CenterStart
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(CircleShape)
                        .background(tint.copy(alpha = 0.25f))
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress)
                        .height(5.dp)
                        .clip(CircleShape)
                        .background(tint)
                )
            }
            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = durationText(position),
                    color = tint.copy(alpha = 0.75f),
                    style = MaterialTheme.typography.labelSmall
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = durationText(total),
                    color = tint.copy(alpha = 0.75f),
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
    }
}

@Composable
fun MediaViewer(
    messages: List<TikTokMessage>,
    startIndex: Int,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (messages.isEmpty()) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(
        initialPage = startIndex.coerceIn(0, messages.lastIndex),
        pageCount = { messages.size }
    )
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(pagerState.currentPage) {
        scale = 1f
        offset = Offset.Zero
    }
    val reset = {
        scale = 1f
        offset = Offset.Zero
    }
    androidx.activity.compose.BackHandler(enabled = true) {
        if (scale > 1f) reset() else onDismiss()
    }
    val current = messages.getOrNull(pagerState.currentPage)
    Box(
        modifier = modifier.background(Color(0xF2000000)),
        contentAlignment = Alignment.Center
    ) {
        HorizontalPager(
            state = pagerState,
            userScrollEnabled = scale <= 1.01f,
            modifier = Modifier.fillMaxSize()
        ) { page ->
            val message = messages[page]
            val isCurrent = page == pagerState.currentPage
            val isVideo = message.mediaKind == "video"
            if (isVideo) {
                if (isCurrent) {
                    TikTokVideoMessage(
                        message = message,
                        autoPlay = true,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(6.dp)
                    )
                } else {
                    Box(Modifier.fillMaxSize())
                }
            } else {
                FullscreenImage(
                    message = message,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = if (isCurrent) scale else 1f,
                            scaleY = if (isCurrent) scale else 1f,
                            translationX = if (isCurrent) offset.x else 0f,
                            translationY = if (isCurrent) offset.y else 0f
                        )
                        .pointerInput(message.id, isCurrent) {
                            if (!isCurrent) return@pointerInput
                            detectTransformGestures { _, pan, zoom, _ ->
                                val next = (scale * zoom).coerceIn(1f, 6f)
                                scale = next
                                offset = if (next > 1f) {
                                    val bound = size.width.toFloat() * (next - 1f) / 2f
                                    Offset(
                                        (offset.x + pan.x).coerceIn(-bound, bound),
                                        (offset.y + pan.y).coerceIn(-bound, bound)
                                    )
                                } else {
                                    Offset.Zero
                                }
                            }
                        }
                        .pointerInput(message.id, isCurrent) {
                            if (!isCurrent) return@pointerInput
                            detectTapGestures(
                                onDoubleTap = {
                                    if (scale > 1f) reset() else scale = 2.5f
                                }
                            )
                        }
                )
            }
        }
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onDismiss) {
                Text("✕", color = Color.White, style = MaterialTheme.typography.titleLarge)
            }
            Text(
                text = "${pagerState.currentPage + 1} / ${messages.size}",
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center
            )
            var isSaving by remember { mutableStateOf(false) }
            if (current != null && current.mediaKind != "video" && current.mediaUrl.isNotEmpty()) {
                TextButton(
                    onClick = {
                        if (isSaving) return@TextButton
                        isSaving = true
                        scope.launch {
                            val path = TikTokImageStore.loadPreview(context, current)
                            val saved = path.isNotEmpty() &&
                                saveImageToGallery(context, File(path), "tiktok_${current.id}")
                            toast(
                                context,
                                if (saved) "Bild gespeichert" else "Speichern fehlgeschlagen"
                            )
                            isSaving = false
                        }
                    },
                    enabled = !isSaving
                ) {
                    Text(
                        text = if (isSaving) "…" else "Speichern",
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            } else {
                Spacer(Modifier.width(64.dp))
            }
        }
    }
}

@Composable
fun FullscreenImage(message: TikTokMessage, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val cacheKey = TikTokImageStore.keyFor(message)
    var file by remember(cacheKey) {
        mutableStateOf(TikTokImageStore.path(context, cacheKey).takeIf { it.isNotEmpty() })
    }
    var hasError by remember(cacheKey) { mutableStateOf(false) }
    LaunchedEffect(cacheKey, message.mediaUrl, message.mediaKey) {
        if (file != null) return@LaunchedEffect
        val loaded = TikTokImageStore.loadPreview(context, message)
        if (loaded.isNotEmpty()) {
            file = loaded
            hasError = false
        } else {
            hasError = true
        }
    }
    when {
        file != null -> AsyncImage(
            model = File(file!!),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = modifier
        )

        hasError -> Text(
            text = "Bild nicht ladbar",
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium
        )

        else -> CircularProgressIndicator(color = Color.White)
    }
}

private suspend fun saveImageToGallery(context: Context, file: File, name: String): Boolean =
    withContext(Dispatchers.IO) {
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "$name.${extensionOf(file)}")
                put(MediaStore.Images.Media.MIME_TYPE, mimeOf(file))
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Tabslify")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val target: Uri = resolver.insert(collection, values) ?: return@runCatching false
            resolver.openOutputStream(target)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(target, values, null, null)
            true
        }.getOrDefault(false)
    }

private fun mimeOf(file: File): String {
    val header = ByteArray(12)
    val read = runCatching {
        file.inputStream().use { it.read(header) }
    }.getOrDefault(0)
    if (read >= 12 && String(header, 0, 4, Charsets.ISO_8859_1) == "RIFF") return "image/webp"
    if (read >= 3 && header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte()) return "image/jpeg"
    if (read >= 4 && header[0] == 0x89.toByte() && header[1] == 'P'.code.toByte()) return "image/png"
    if (read >= 4 && String(header, 0, 3, Charsets.ISO_8859_1) == "GIF") return "image/gif"
    return "image/*"
}

private fun extensionOf(file: File): String = when (mimeOf(file)) {
    "image/webp" -> "webp"
    "image/jpeg" -> "jpg"
    "image/png" -> "png"
    "image/gif" -> "gif"
    else -> "img"
}

@Composable
fun TikTokMedia(
    message: TikTokMessage,
    contentScale: ContentScale,
    modifier: Modifier = Modifier,
    failureLabel: String? = null,
    scheduledPath: String? = null,
    scheduled: Boolean = false
) {
    val context = LocalContext.current
    val cacheKey = TikTokImageStore.keyFor(message)
    var localPath by remember(cacheKey, message.mediaUrl) {
        mutableStateOf<String?>(TikTokImageStore.path(context, cacheKey).takeIf { it.isNotEmpty() })
    }
    LaunchedEffect(cacheKey, message.mediaUrl, message.mediaStream, message.mediaKey, scheduled) {
        if (!scheduled && localPath.isNullOrEmpty()) {
            localPath = TikTokImageStore.loadPreview(context, message)
        }
    }
    val path = (if (scheduled) scheduledPath else localPath)
        ?: TikTokImageStore.path(context, cacheKey).takeIf { it.isNotEmpty() }
    if (!path.isNullOrEmpty()) {
        val request = remember(path, cacheKey) {
            ImageRequest.Builder(context)
                .data(File(path))
                .memoryCacheKey(cacheKey)
                .build()
        }
        AsyncImage(
            model = request,
            contentDescription = null,
            contentScale = contentScale,
            modifier = modifier
        )
    } else if (path == "" && failureLabel != null) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text(
                text = failureLabel,
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}


private const val TAG_MEDIA = "TikTokTab"
