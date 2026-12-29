package com.tabslify.tabs

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.view.KeyEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.KeyboardAlt
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tabslify.R
import com.tabslify.core.logging.Log
import com.tabslify.core.ui.TextPrimary
import com.tabslify.core.ui.TextSecondary
import com.tabslify.core.ui.streamVollbild
import com.tabslify.quiethoursnotificationhelper.resolveLanStreamRoot
import com.tabslify.tabs.exploretab.ExploreLocationTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.time.Duration.Companion.milliseconds

private enum class StreamStatus { CHECKING, VPN_START, CONNECTING, WAITING_FOR_FRAME, RUNNING, OFFLINE, ERROR, PAUSED }

private fun formatByteSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> "%.1f GB".format(bytes / 1024.0 / 1024.0 / 1024.0)
    bytes >= 1024L * 1024L -> "%.0f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> "%.0f kB".format(bytes / 1024.0)
    else -> "$bytes B"
}

private fun Context.findActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

@Suppress("DEPRECATION")
private fun streamdHeight(context: Context): Int {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return 720
    val hasWifi = cm.allNetworks.any { network ->
        val caps = cm.getNetworkCapabilities(network) ?: return@any false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    return if (hasWifi) 1080 else 720
}

@Suppress("DEPRECATION")
private fun streamdCellular(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return false
    val hasWifi = cm.allNetworks.any { network ->
        val caps = cm.getNetworkCapabilities(network) ?: return@any false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    return !hasWifi && cm.allNetworks.any { network ->
        val caps = cm.getNetworkCapabilities(network) ?: return@any false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

private fun isHevcAvailable(): Boolean = runCatching {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
        !info.isEncoder && info.supportedTypes.any {
            it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
        }
    }
}.getOrDefault(false)

@SuppressLint("SourceLockedOrientationActivity")
@Composable
fun StreamdScreen(profile: StreamProfile, onBack: () -> Unit) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    var codecFallback by remember { mutableStateOf(false) }
    val hevcAvailable = remember { isHevcAvailable() }
    val cellular = remember { streamdCellular(context) }
    val autoLowBandwidth = remember(profile, cellular) {
        !profile.lowBandwidth && profile.height == 0 && cellular
    }
    val lowBandwidth = profile.lowBandwidth || autoLowBandwidth
    val height = remember(profile, lowBandwidth) {
        when {
            lowBandwidth -> 720
            profile.height > 0 -> profile.height
            else -> streamdHeight(context)
        }
    }
    val effectiveCodec = when {
        codecFallback -> 1
        profile.codec == 2 -> 2
        profile.codec == 1 -> 1
        hevcAvailable -> 2
        else -> 1
    }
    val desiredFps = if (lowBandwidth) 15 else 0
    val desiredBitrate = when {
        lowBandwidth -> 1500
        effectiveCodec == 2 -> if (height >= 1080) 5100 else 2150
        else -> 0
    }
    val client = remember(profile, codecFallback) {
        StreamdClient(
            host = profile.host,
            port = profile.port,
            qualityHeight = height,
            desiredCodec = effectiveCodec,
            desiredFps = desiredFps,
            desiredBitrate = desiredBitrate,
            authCode = { streamTotp(context, profile.pcName) },
            pairingRoot = { resolveLanStreamRoot(context, profile.pcName) }
        )
    }
    val audio = remember { StreamdAudio() }
    val focusRequester = remember { FocusRequester() }
    val clipboard = remember {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    }

    var surface by remember { mutableStateOf<Surface?>(null) }
    var status by remember { mutableStateOf(StreamStatus.CHECKING) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var fullscreen by remember { mutableStateOf(false) }
    var aspectRatio by remember { mutableFloatStateOf(16f / 9f) }
    var cursor by remember { mutableStateOf<Triple<Float, Float, Boolean>?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var statisticsVisible by remember { mutableStateOf(false) }
    var statistics by remember { mutableStateOf(StreamdStatistics()) }
    var audioEnabled by remember { mutableStateOf(false) }
    var textDialog by remember { mutableStateOf(false) }
    var filesDialog by remember { mutableStateOf(false) }
    var keysDialog by remember { mutableStateOf(false) }
    var totpRetried by remember { mutableStateOf(false) }
    var magnification by remember { mutableIntStateOf(100) }
    var paused by remember { mutableStateOf(false) }
    var offlineReason by remember { mutableStateOf<StreamProbeReason?>(null) }
    var vpnActive by remember { mutableStateOf(streamVpnActive(context)) }
    var onHomeNetwork by remember { mutableStateOf(false) }
    var vpnHint by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            audio.stop()
            client.close()
            streamVollbild = false
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            activity?.let {
                WindowCompat.getInsetsController(it.window, it.window.decorView)
                    .show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    DisposableEffect(Unit) {
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiLock = wifi
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "tabslify-stream")
            ?.also { lock ->
                runCatching { lock.acquire() }.onFailure {
                    Log.w("StreamdScreen", "Wi-Fi-Lock konnte nicht aktiviert werden: ${it.message}", it)
                }
            }
        onDispose {
            if (wifiLock?.isHeld == true) {
                runCatching { wifiLock.release() }.onFailure {
                    Log.w("StreamdScreen", "Wi-Fi-Lock konnte nicht freigegeben werden: ${it.message}", it)
                }
            }
        }
    }

    DisposableEffect(fullscreen) {
        streamVollbild = fullscreen
        if (activity != null) {
            val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            if (fullscreen) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose { }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, client) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    if (!paused) {
                        paused = true
                        status = StreamStatus.PAUSED
                        client.close()
                    }
                }
                Lifecycle.Event.ON_START -> {
                    if (paused) {
                        paused = false
                        attempt++
                    }
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }.onFailure {
            Log.w("StreamdScreen", "Fokus konnte nicht angefordert werden: ${it.message}", it)
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(1000.milliseconds)
            statistics = client.statistics
        }
    }

    LaunchedEffect(surface, attempt, client) {
        if (paused) return@LaunchedEffect
        val target = surface ?: return@LaunchedEffect
        errorText = null
        offlineReason = null
        status = StreamStatus.CHECKING
        val homeSsid = ExploreLocationTracker.homeSsid(context)
        val ssid = withContext(Dispatchers.IO) { streamWifiSsid(context) }
        onHomeNetwork = homeSsid.isNotBlank() && ssid != null && ssid.equals(homeSsid, ignoreCase = true)
        vpnActive = streamVpnActive(context)
        val cellularWithoutWifi = withContext(Dispatchers.IO) { streamCellularWithoutWifi(context) }
        var vpnAttempted = false
        if (!vpnActive && cellularWithoutWifi && streamHasWireguardPermission(context)) {
            status = StreamStatus.VPN_START
            vpnAttempted = true
            streamStartVpn(context, profile.effectiveTunnel)
            vpnActive = streamVpnActive(context)
        }
        var probe = if (onHomeNetwork) {
            withContext(Dispatchers.IO) { streamTcpProbe(context, profile.host, profile.port, profile.pcName, attempts = 1, timeoutMs = 1200) }
        } else {
            withContext(Dispatchers.IO) { streamTcpProbe(context, profile.host, profile.port, profile.pcName) }
        }
        if (!probe.reachable && !vpnActive && streamHasWireguardPermission(context)) {
            status = StreamStatus.VPN_START
            vpnAttempted = true
            val started = streamStartVpn(context, profile.effectiveTunnel)
            vpnActive = streamVpnActive(context)
            if (started) {
                probe = withContext(Dispatchers.IO) {
                    streamTcpProbe(context, profile.host, profile.port, profile.pcName, attempts = 2)
                }
            }
        }
        vpnActive = streamVpnActive(context)
        if (!probe.reachable) {
            offlineReason = probe.reason
            status = StreamStatus.OFFLINE
            vpnHint = vpnAttempted || vpnActive
            return@LaunchedEffect
        }
        vpnHint = false
        status = StreamStatus.CONNECTING
        client.start(
            surface = target,
            onConfig = { cfg ->
                if (cfg.height > 0) aspectRatio = cfg.width.toFloat() / cfg.height.toFloat()
                if (status != StreamStatus.RUNNING) status = StreamStatus.WAITING_FOR_FRAME
                totpRetried = false
                client.setView(magnification)
                client.setAudioEnabled(audioEnabled)
            },
            onError = { message ->
                when {
                    message == "CODEC_HEVC" && !codecFallback -> {
                        codecFallback = true
                        attempt++
                    }
                    message.contains("Anmeldung fehlgeschlagen") && !totpRetried -> {
                        totpRetried = true
                        attempt++
                    }
                    else -> {
                        errorText = message
                        status = StreamStatus.ERROR
                    }
                }
            },
            onCursor = { x, y, visible ->
                if (!dragging && visible) cursor = Triple(x, y, true)
            },
            onClipboard = { text ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    runCatching {
                        clipboard?.setPrimaryClip(ClipData.newPlainText("PC", text))
                    }.onFailure {
                        Log.w("StreamdScreen", "Zwischenablage konnte nicht gesetzt werden: ${it.message}", it)
                    }
                }
            },
            onAudio = { data -> audio.write(data) },
            onFrame = {
                if (status != StreamStatus.RUNNING) status = StreamStatus.RUNNING
            }
        )
    }

    BackHandler(enabled = true) {
        if (fullscreen) {
            fullscreen = false
        } else {
            onBack()
        }
    }

    val density = LocalDensity.current.density

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focusRequester)
            .onPreviewKeyEvent { event ->
                val type = event.type
                if (type == KeyEventType.KeyDown || type == KeyEventType.KeyUp) {
                    val code = event.nativeKeyEvent.keyCode
                    if (code == KeyEvent.KEYCODE_BACK) {
                        false
                    } else {
                        client.key(code, type == KeyEventType.KeyDown)
                        true
                    }
                } else {
                    false
                }
            }
            .focusable()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    var mode = 0
                    var modeStart = 0L
                    var modeMoved = false
                    var downTime = 0L
                    var downX = 0f
                    var downY = 0f
                    var lastTap = 0L
                    var dragActive = false
                    var inControls = false
                    var lastX = 0f
                    var lastY = 0f
                    var lastMovement = 0L
                    var speed = 0f
                    var lastCenter = Offset.Zero
                    var scrollRest = 0f
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val active = event.changes.filter { it.pressed }
                            val change = active.lastOrNull() ?: event.changes.lastOrNull() ?: continue
                            val pos = change.position
                            val now = System.currentTimeMillis()
                            if (active.isNotEmpty()) {
                                val center = if (active.size == 1) {
                                    active[0].position
                                } else {
                                    active.fold(Offset.Zero) { sum, c -> sum + c.position } / active.size.toFloat()
                                }
                                if (active.size == 1 && mode == 0) {
                                    mode = 1
                                    modeStart = now
                                    modeMoved = false
                                    dragActive = false
                                    lastX = pos.x
                                    lastY = pos.y
                                    downTime = now
                                    downX = pos.x
                                    downY = pos.y
                                    lastMovement = now
                                    speed = 0f
                                    inControls = pos.x > size.width - 260f * density &&
                                        pos.y < 132f * density
                                    if (!inControls && now - lastTap < 350L) {
                                        dragActive = true
                                        dragging = true
                                        client.button(1, true)
                                    }
                                } else if (active.size >= 2) {
                                    if (dragActive) {
                                        dragActive = false
                                        client.button(1, false)
                                    }
                                    if (mode < 2) {
                                        mode = 2
                                        modeStart = now
                                        modeMoved = false
                                        lastCenter = center
                                    } else if (active.size >= 3 && mode == 2) {
                                        mode = 3
                                        modeStart = now
                                        modeMoved = false
                                        lastCenter = center
                                    }
                                }

                                if (mode == 1 && active.size == 1) {
                                    val dx = pos.x - lastX
                                    val dy = pos.y - lastY
                                    if (hypot(pos.x - downX, pos.y - downY) > 8f * density) {
                                        modeMoved = true
                                    }
                                    if (!inControls && (dx != 0f || dy != 0f)) {
                                        val base = cursor ?: Triple(0.5f, 0.5f, true)
                                        val unitX = dx / density
                                        val unitY = dy / density
                                        val dt = (now - lastMovement).coerceIn(1L, 200L)
                                        lastMovement = now
                                        val measured = hypot(unitX, unitY) / (dt / 1000f)
                                        speed = if (dt >= 120L) measured else speed + (measured - speed) * 0.25f
                                        val fraction = ((speed - 80f) / (800f - 80f)).coerceIn(0f, 1f)
                                        val gain = 2.6f + (5.4f - 2.6f) * fraction
                                        val cx = (base.first + unitX * gain / 1920f).coerceIn(0f, 1f)
                                        val cy = (base.second + unitY * gain / 1080f).coerceIn(0f, 1f)
                                        cursor = Triple(cx, cy, true)
                                        dragging = true
                                        client.pointer(cx, cy)
                                    }
                                } else if (mode == 2 && active.size >= 2) {
                                    val dy = center.y - lastCenter.y
                                    if (abs(dy) > 12f * density) modeMoved = true
                                    scrollRest += dy / density
                                    var steps = 0
                                    while (abs(scrollRest) >= 24f && steps < 6) {
                                        client.wheel(if (scrollRest > 0) 1 else -1)
                                        scrollRest -= if (scrollRest > 0) 24f else -24f
                                        steps++
                                    }
                                    lastCenter = center
                                }
                                if (mode == 1) {
                                    lastX = pos.x
                                    lastY = pos.y
                                }
                            }
                            if (event.type == PointerEventType.Scroll) {
                                val delta = event.changes.lastOrNull()?.scrollDelta?.y ?: 0f
                                if (delta != 0f) client.wheel(delta.toInt())
                            }

                            val stillActive = event.changes.count { it.pressed }
                            if (stillActive == 0 && mode != 0) {
                                val duration = now - modeStart
                                if (mode == 1) {
                                    if (!inControls) {
                                        if (dragActive) {
                                            dragActive = false
                                            client.button(1, false)
                                            lastTap = 0L
                                        } else if (!modeMoved && now - downTime < 260L) {
                                            client.button(1, true)
                                            client.button(1, false)
                                            lastTap = now
                                        } else if (!modeMoved && now - downTime >= 600L) {
                                            client.button(2, true)
                                            client.button(2, false)
                                            lastTap = 0L
                                        } else {
                                            lastTap = 0L
                                        }
                                    }
                                } else if (mode == 2 && !modeMoved && duration < 350L) {
                                    client.button(2, true)
                                    client.button(2, false)
                                    lastTap = 0L
                                } else if (mode == 3 && !modeMoved && duration < 350L) {
                                    client.button(3, true)
                                    client.button(3, false)
                                    lastTap = 0L
                                }
                                if (mode >= 2) lastTap = 0L
                                dragging = false
                                mode = 0
                            }
                        }
                    } finally {
                        if (dragActive) client.button(1, false)
                        dragging = false
                    }
                }
            }
    ) {
        val availableRatio = maxWidth.value / maxHeight.value
        val targetWidth = if (availableRatio > aspectRatio) maxHeight * aspectRatio else maxWidth
        val targetHeight = targetWidth / aspectRatio

        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .size(targetWidth, targetHeight)
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    SurfaceView(ctx).also { view ->
                        view.holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                Log.i("CLOUDSA", "[STREAM] Surface erstellt")
                                surface = holder.surface
                            }

                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                Log.i("CLOUDSA", "[STREAM] Surface zerstoert")
                                surface = null
                                client.close()
                            }
                        })
                    }
                }
            )
            val c = cursor
            if (c != null) {
                Canvas(Modifier.fillMaxSize()) {
                    val z = magnification / 100f
                    val rw = 1f / z
                    val rh = 1f / z
                    val left = (c.first - rw / 2f).coerceIn(0f, 1f - rw)
                    val top = (c.second - rh / 2f).coerceIn(0f, 1f - rh)
                    val vx = (c.first - left) / rw
                    val vy = (c.second - top) / rh
                    if (vx !in 0f..1f || vy !in 0f..1f) return@Canvas
                    val k = size.width / 1920f
                    val x = vx * size.width
                    val y = vy * size.height
                    val p = Path()
                    p.moveTo(x, y)
                    p.lineTo(x, y + 16f * 1.4f * k)
                    p.lineTo(x + 4f * 1.4f * k, y + 12f * 1.4f * k)
                    p.lineTo(x + 7f * 1.4f * k, y + 17f * 1.4f * k)
                    p.lineTo(x + 9f * 1.4f * k, y + 16f * 1.4f * k)
                    p.lineTo(x + 6f * 1.4f * k, y + 10f * 1.4f * k)
                    p.lineTo(x + 10f * 1.4f * k, y + 10f * 1.4f * k)
                    p.close()
                    drawPath(p, Color.White)
                    drawPath(p, Color.Black, style = Stroke(width = 2f * k))
                }
            }
        }

        if (statisticsVisible) {
            val s = statistics
            val codec = if (s.codec == 2) "HEVC" else "H.264"
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
                    .background(Color(0x99000000), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "${s.width}×${s.height} · $codec · ${"%.1f".format(s.fps)} fps · " +
                        "${"%.1f".format(s.kbit / 1000.0)} Mbit/s · ${if (s.rttMs >= 0) "${s.rttMs} ms" else "–"}" +
                        (if (magnification > 100) " · Lupe ${magnification / 100}×" else "") +
                        (if (lowBandwidth) " · ${stringResource(R.string.stream_sparsam)}" else ""),
                    color = TextPrimary
                )
                Text(
                    text = stringResource(R.string.stream_daten) + ": " + formatByteSize(s.bytes),
                    color = TextSecondary
                )
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(horizontal = 8.dp, vertical = 16.dp)
                .zIndex(10f),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { keysDialog = true }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.KeyboardAlt,
                        contentDescription = stringResource(R.string.stream_tasten),
                        tint = TextPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                IconButton(onClick = { fullscreen = !fullscreen }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        imageVector = if (fullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                        contentDescription = stringResource(R.string.vollbild),
                        tint = TextPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                IconButton(onClick = { onBack() }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.abbrechen),
                        tint = TextPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        magnification = when (magnification) {
                            100 -> 200
                            200 -> 400
                            else -> 100
                        }
                        client.setView(magnification)
                    },
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        Icons.Default.ZoomIn,
                        contentDescription = if (magnification > 100) {
                            stringResource(R.string.stream_lupe_stufe, magnification / 100)
                        } else {
                            stringResource(R.string.stream_lupe)
                        },
                        tint = if (magnification > 100) Color(0xFFFFA500) else TextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(onClick = { statisticsVisible = !statisticsVisible }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.BarChart,
                        contentDescription = stringResource(R.string.stream_statistik),
                        tint = if (statisticsVisible) Color(0xFFFFA500) else TextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    onClick = {
                        audioEnabled = !audioEnabled
                        client.setAudioEnabled(audioEnabled)
                        if (audioEnabled) audio.start() else audio.stop()
                    },
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        if (audioEnabled) Icons.AutoMirrored.Filled.VolumeUp
                        else Icons.AutoMirrored.Filled.VolumeOff,
                        contentDescription = stringResource(R.string.stream_audio),
                        tint = if (audioEnabled) Color(0xFFFFA500) else TextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    onClick = {
                        val text = clipboard?.primaryClip
                            ?.takeIf { it.itemCount > 0 }
                            ?.getItemAt(0)
                            ?.coerceToText(context)
                            ?.toString()
                        if (!text.isNullOrEmpty()) client.setClipboard(text)
                    },
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        Icons.Default.ContentPaste,
                        contentDescription = stringResource(R.string.stream_clipboard),
                        tint = TextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(onClick = { textDialog = true }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.Keyboard,
                        contentDescription = stringResource(R.string.stream_text),
                        tint = TextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(onClick = { filesDialog = true }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Default.Folder,
                        contentDescription = stringResource(R.string.stream_dateien),
                        tint = TextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        when (status) {
            StreamStatus.CHECKING, StreamStatus.VPN_START, StreamStatus.CONNECTING, StreamStatus.WAITING_FOR_FRAME -> {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color(0xCC000000), RoundedCornerShape(14.dp))
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(color = TextPrimary)
                    Text(
                        text = when (status) {
                            StreamStatus.CHECKING -> stringResource(R.string.stream_pruefe)
                            StreamStatus.VPN_START -> stringResource(R.string.stream_vpn_start, profile.effectiveTunnel)
                            StreamStatus.CONNECTING -> stringResource(R.string.stream_verbinde, profile.host)
                            else -> stringResource(R.string.stream_warte_bild)
                        },
                        color = TextPrimary
                    )
                    if (vpnActive) {
                        Text(stringResource(R.string.stream_vpn_an), color = TextSecondary)
                    }
                }
            }
            StreamStatus.PAUSED -> {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color(0xCC000000), RoundedCornerShape(14.dp))
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(stringResource(R.string.stream_pausiert), color = TextPrimary)
                }
            }
            StreamStatus.OFFLINE -> {
                Card(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xEE1E1E1E))
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(stringResource(R.string.stream_offline), color = TextSecondary)
                        Text("${profile.host}:${profile.port}", color = TextSecondary)
                        val reason = offlineReason
                        if (reason != null) {
                            Text(
                                text = when (reason) {
                                    StreamProbeReason.TIMEOUT ->
                                        stringResource(R.string.stream_probe_timeout)
                                    StreamProbeReason.REFUSED ->
                                        stringResource(R.string.stream_probe_refused)
                                    else -> stringResource(R.string.stream_probe_fehler)
                                },
                                color = TextSecondary
                            )
                        }
                        when {
                            onHomeNetwork && vpnActive ->
                                Text(stringResource(R.string.stream_vpn_heimnetz), color = TextSecondary)
                            vpnHint ->
                                Text(stringResource(R.string.stream_vpn_an), color = TextSecondary)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (profile.mac.isNotBlank()) {
                                Button(onClick = {
                                    attempt++
                                    val mac = profile.mac
                                    Thread({ streamWakeOnLan(mac) }, "stream-wol").start()
                                }) {
                                    Text(stringResource(R.string.stream_aufwecken), color = TextPrimary)
                                }
                            }
                            Button(onClick = { attempt++ }) {
                                Text(stringResource(R.string.verbinden), color = TextPrimary)
                            }
                        }
                    }
                }
            }
            StreamStatus.ERROR -> {
                val message = errorText
                if (message != null) {
                    Card(
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = Color(0xEE1E1E1E))
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(message, color = TextSecondary)
                            Text("${profile.host}:${profile.port}", color = TextSecondary)
                            Button(onClick = { attempt++ }) {
                                Text(stringResource(R.string.verbinden), color = TextPrimary)
                            }
                        }
                    }
                }
            }
            StreamStatus.RUNNING -> Unit
        }
    }

    if (textDialog) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { textDialog = false },
            title = { Text(stringResource(R.string.stream_text)) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(R.string.stream_text)) },
                    modifier = Modifier.width(320.dp)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    client.text(text)
                    textDialog = false
                }) {
                    Text(stringResource(R.string.stream_senden))
                }
            },
            dismissButton = {
                TextButton(onClick = { textDialog = false }) {
                    Text(stringResource(R.string.abbrechen))
                }
            }
        )
    }

    if (keysDialog) {
        StreamdKeysDialog(
            onClose = { keysDialog = false },
            onSequence = { sequence ->
                sequence.forEach { [code, pressed] -> client.key(code, pressed) }
            }
        )
    }

    if (filesDialog) {
        StreamdFiles(
            host = profile.host,
            pcName = profile.pcName,
            authCode = { streamTotp(context, profile.pcName) },
            onClose = { filesDialog = false }
        )
    }
}
