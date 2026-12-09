package com.tabslify.quicksettingsfunctions

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.tabslify.R
import com.tabslify.core.activities.Tabslify.Companion.appScope
import com.tabslify.core.logging.Log
import com.tabslify.core.objects.Config
import com.tabslify.core.objects.Config.client
import com.tabslify.core.objects.prvt
import io.github.jan.supabase.postgrest.from
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.absoluteValue
import kotlin.time.Duration.Companion.milliseconds

@Serializable
data class BatterySample(
    val timestamp: Long,
    val level: Int,
    val temperature: Float,
    val voltage: Int
)

@SuppressLint("StaticFieldLeak")
object BatteryDataRepository {
    private const val FILE_NAME = "battery_samples.jsonl"
    private const val PREF_LAST_SYNC_MS = "last_battery_sync_ms"
    private const val PREF_LAST_SYNC_COUNT = "last_battery_sync_count"

    private lateinit var context: Context
    private val json = Json { ignoreUnknownKeys = true }

    @Suppress("ObjectPropertyName")
    internal val _samples = MutableStateFlow<List<BatterySample>>(emptyList())
    val samples = _samples.asStateFlow()

    @Volatile
    private var initialized = false

    @Volatile
    private var uiActive = false

    @Volatile
    private var lastSample: BatterySample? = null

    private val fileLock = Any()

    fun init(ctx: Context) {
        context = ctx.applicationContext
        if (initialized) return
        synchronized(fileLock) {
            if (initialized) return
            initialized = true
            val file = File(context.filesDir, FILE_NAME)
            if (!file.exists() || file.length() == 0L) {
                migrateLegacyPrefs(file)
            }
        }
    }

    private fun migrateLegacyPrefs(file: File) {
        try {
            val prefs = context.getSharedPreferences("battery_data", Context.MODE_PRIVATE)
            val old = prefs.getString("samples", null)
            if (!old.isNullOrEmpty()) {
                val list = json.decodeFromString<List<BatterySample>>(old)
                if (list.isNotEmpty()) {
                    file.appendText(list.joinToString("\n") { json.encodeToString(it) } + "\n")
                    lastSample = list.last()
                    prefs.edit { remove("samples") }
                }
            }
        } catch (e: Exception) {
            Log.e("BatteryData", "Migration alter Batteriesamples fehlgeschlagen", e)
        }
    }

    fun loadForUi(ctx: Context) {
        if (!BatteryFeature.ENABLED) return
        init(ctx)
        if (!initialized) return
        uiActive = true
        appScope.launch(Dispatchers.IO) {
            var list = readAllSamples()
            val remote = fetchSamplesFromSupabase()
            if (remote.isNotEmpty()) {
                val merged = mergeSamples(list, remote)
                if (merged.size > list.size) {
                    writeAllSamples(merged)
                    list = merged
                }
            }
            lastSample = list.lastOrNull()
            if (uiActive) {
                _samples.value = list
            }
        }
    }

    fun releaseFromUi() {
        uiActive = false
        _samples.value = emptyList()
    }

    suspend fun recentSamples(maxAgeMs: Long): List<BatterySample> = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        readAllSamples().filter { it.timestamp >= cutoff }
    }

    fun addSample(sample: BatterySample) {
        if (!BatteryFeature.ENABLED) return
        if (!initialized) init(context)
        var shouldAppend = false
        val prev = lastSample
        if (prev == null || (sample.temperature - prev.temperature).absoluteValue >= 1f) {
            shouldAppend = true
        }
        if (!shouldAppend) return

        lastSample = sample

        if (uiActive) {
            _samples.update { it + sample }
        }

        appScope.launch(Dispatchers.IO) {
            appendSample(sample)
        }
    }

    private fun mergeSamples(a: List<BatterySample>, b: List<BatterySample>): List<BatterySample> {
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val byTs = HashMap<Long, BatterySample>(a.size + b.size)
        (a + b).forEach { byTs[it.timestamp] = it }
        return byTs.values.sortedBy { it.timestamp }
    }

    suspend fun syncToSupabase(context: Context): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            if (!BatteryFeature.ENABLED) return@withContext false
            if (!prvt()) return@withContext false
            if (!Config.ensureAuthSession()) {
                Log.e("BatterySync", "Überspringe Cloud-Sync, keine Auth-Session")
                return@withContext false
            }

            val local = readAllSamples()
            val remote = fetchSamplesFromSupabase()

            val merged = mergeSamples(local, remote)
            if (merged.size < remote.size) return@withContext false

            Config.safeCall {
                client.from("Tabslify").upsert(buildJsonObject {
                    put("id", 1)
                    put("battery_samples", json.encodeToString(merged))
                })
            }

            val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
            prefs.edit {
                putLong(PREF_LAST_SYNC_MS, System.currentTimeMillis())
                    .putInt(PREF_LAST_SYNC_COUNT, merged.size)
            }
            true
        }.getOrElse {
            Log.e("BatterySync", "Cloud-Sync fehlgeschlagen: ${it.message}")
            false
        }
    }

    private fun sampleFile(): File = File(context.filesDir, FILE_NAME)

    private fun appendSample(sample: BatterySample) {
        synchronized(fileLock) {
            try {
                sampleFile().appendText(json.encodeToString(sample) + "\n")
            } catch (e: Exception) {
                Log.e("BatteryData", "Batteriesample konnte nicht gespeichert werden", e)
            }
        }
    }

    private fun writeAllSamples(samples: List<BatterySample>) {
        synchronized(fileLock) {
            try {
                sampleFile().writeText(
                    samples.joinToString("\n") { json.encodeToString(it) } + "\n"
                )
            } catch (e: Exception) {
                Log.e("BatteryData", "Batteriesamples konnten nicht gespeichert werden", e)
            }
        }
    }

    private fun readAllSamples(): List<BatterySample> = synchronized(fileLock) {
        runCatching {
            val file = sampleFile()
            if (!file.exists()) return@runCatching emptyList()
            file.readLines().mapNotNull { line ->
                if (line.isBlank()) null else runCatching {
                    json.decodeFromString<BatterySample>(line)
                }.getOrNull()
            }
        }.getOrElse { emptyList() }
    }

    private suspend fun fetchSamplesFromSupabase(): List<BatterySample> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!prvt()) return@withContext emptyList()
                if (!Config.ensureAuthSession()) return@withContext emptyList()
                val row = client.from("Tabslify").select().decodeSingle<JsonObject>()
                val str =
                    row["battery_samples"]?.jsonPrimitive?.content ?: return@withContext emptyList()
                json.decodeFromString<List<BatterySample>>(str)
            }.getOrElse { emptyList() }
        }
}

fun readBatterySample(context: Context): BatterySample? {
    val intent =
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val temp =
        intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1).takeIf { it != -1 }?.div(10f)
            ?: return null
    val voltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
    return BatterySample(System.currentTimeMillis(), level, temp, voltage)
}

class BatterySamplingWorker(appContext: Context, workerParams: WorkerParameters) :
    CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        if (!BatteryFeature.ENABLED) return Result.success()
        readBatterySample(applicationContext)?.let { BatteryDataRepository.addSample(it) }
        return Result.success()
    }
}

fun startBatteryWorker(context: Context) {
    if (!BatteryFeature.ENABLED) {
        stopBatteryWorker(context)
        return
    }
    WorkManager.getInstance(context).enqueueUniquePeriodicWork(
        "BatterySampling", ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<BatterySamplingWorker>(15, TimeUnit.MINUTES).build()
    )
}

fun stopBatteryWorker(context: Context) {
    WorkManager.getInstance(context).cancelUniqueWork("BatterySampling")
}

@Composable
fun BatteryChartScreen(onDismiss: () -> Unit) {
    if (!BatteryFeature.ENABLED) return
    val context = LocalContext.current

    DisposableEffect(Unit) {
        BatteryDataRepository.loadForUi(context)
        onDispose {
            BatteryDataRepository.releaseFromUi()
        }
    }

    LaunchedEffect(Unit) {
        BatteryDataRepository.init(context)
        val prefs = context.getSharedPreferences("app_prefs", Context.MODE_PRIVATE)
        val masterEnabled = prefs.getBoolean("services_master", true)
        val batteryEnabled = prefs.getBoolean("service_battery", true)
        if (masterEnabled && batteryEnabled) {
            startBatteryWorker(context)
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                readBatterySample(context)?.let { BatteryDataRepository.addSample(it) }
                kotlinx.coroutines.delay(10_000L.milliseconds)
            }
        }
    }

    Popup(
        onDismissRequest = onDismiss,
        properties = PopupProperties(dismissOnBackPress = true, dismissOnClickOutside = false)
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.8f))
                .clickable { onDismiss() }
                .padding(10.dp)
        ) {
            if (prvt()) {
                val scope = rememberCoroutineScope()
                var loading by remember { mutableStateOf(false) }
                val context = LocalContext.current
                var result by remember { mutableStateOf<String?>(null) }
                val minBis85Pattern = stringResource(R.string.min_bis_85)
                val keineSchatzungMoglich = stringResource(R.string.keine_schatzung_moglich)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Button(
                        onClick = {
                            scope.launch {
                                loading = true
                                val minutes = predictChargingTime(context)
                                result =
                                    minutes?.let { String.format(minBis85Pattern, it) }
                                        ?: keineSchatzungMoglich
                                loading = false
                            }
                        },
                        enabled = !loading
                    ) {
                        Text(if (loading) stringResource(R.string.berechne) else stringResource(R.string.ladezeit_berechnen))
                    }
                    result?.let { Text(it, color = Color.White) }
                }
            }

            Box(
                Modifier
                    .align(Alignment.Center)
                    .sizeIn(maxWidth = 800.dp, maxHeight = 600.dp)
                    .background(Color(0xFF2A2A2A))
                    .padding(20.dp)
            ) {
                BatteryChartScreenContent(onClose = onDismiss)
            }
        }
    }
}

@Composable
fun BatteryChartScreenContent(onClose: () -> Unit) {
    var selectedDay by remember {
        mutableStateOf(
            SimpleDateFormat(
                "dd.MM.yyyy",
                Locale.getDefault()
            ).format(Date())
        )
    }
    var selectedHour by remember { mutableStateOf<Int?>(null) }
    Box(Modifier.fillMaxSize()) {
        BatteryLineChart(Modifier.fillMaxSize(), selectedDay, selectedHour)
        BatteryChartFilters(
            selectedDay,
            selectedHour,
            {
                if (it != null) {
                    selectedDay = it
                }; selectedHour = null
            },
            { selectedHour = it })
        IconButton(
            onClick = onClose,
            Modifier
                .padding(16.dp)
                .align(Alignment.TopEnd)
        ) { Icon(Icons.Default.Close, contentDescription = stringResource(R.string.schliesen), tint = Color.White) }
    }
}

@Composable
fun BatteryChartFilters(
    selectedDay: String?,
    selectedHour: Int?,
    onDaySelected: (String?) -> Unit,
    onHourSelected: (Int?) -> Unit
) {
    var showDay by remember { mutableStateOf(false) }
    var showHour by remember { mutableStateOf(false) }
    val samples by BatteryDataRepository.samples.collectAsState()
    val sdf = remember { SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()) }

    Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box {
            DropdownButton(selectedDay ?: stringResource(R.string.alle_tage)) { showDay = true }
            if (showDay) SimpleDropdown(
                samples.map { sdf.format(Date(it.timestamp)) }.distinct().sortedDescending(),
                { it },
                stringResource(R.string.alle_tage)
            ) { onDaySelected(it); showDay = false }
        }
        if (selectedDay != null) Box {
            val sUhrPattern = stringResource(R.string.s_00_uhr)
            DropdownButton(selectedHour?.let { String.format(sUhrPattern, it) } ?: stringResource(R.string.alle_stunden)) { showHour = true }
            if (showHour) {
                SimpleDropdown(
                    samples.filter { sdf.format(Date(it.timestamp)) == selectedDay }
                        .map {
                            Calendar.getInstance().apply { timeInMillis = it.timestamp }
                                .get(Calendar.HOUR_OF_DAY)
                        }
                        .distinct().sorted(),
                    { String.format(sUhrPattern, it) }, stringResource(R.string.alle_stunden)
                ) { onHourSelected(it); showHour = false }
            }
        }
    }
}

@Composable
fun DropdownButton(text: String, onClick: () -> Unit) =
    Box(
        Modifier
            .background(Color(0xFF1E1E1E), RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(12.dp)) { Text(text, color = Color.White) }

@Composable
fun <T> SimpleDropdown(
    items: List<T>,
    labelMapper: (T) -> String = { it.toString() },
    allLabel: String,
    onSelect: (T?) -> Unit
) =
    Popup(onDismissRequest = { onSelect(null) }) {
        Column(
            Modifier
                .widthIn(min = 150.dp, max = 250.dp)
                .heightIn(max = 300.dp)
                .background(Color(0xFF1E1E1E), RoundedCornerShape(8.dp))
                .padding(8.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clickable { onSelect(null) }
                    .padding(12.dp)) { Text(allLabel, color = Color.White) }
            items.forEach {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(it) }
                        .padding(12.dp)) {
                    Text(
                        labelMapper(it),
                        color = Color.White
                    )
                }
            }
        }
    }


@Composable
fun BatteryLineChart(
    modifier: Modifier = Modifier,
    selectedDay: String? = null,
    selectedHour: Int? = null
) {
    val allSamples by BatteryDataRepository.samples.collectAsState()
    var selectedSample by remember { mutableStateOf<BatterySample?>(null) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    val samples = remember(allSamples, selectedDay, selectedHour) {
        allSamples.filter {
            (selectedDay == null || SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(
                Date(
                    it.timestamp
                )
            ) == selectedDay) &&
                    (selectedHour == null || Calendar.getInstance()
                        .apply { timeInMillis = it.timestamp }
                        .get(Calendar.HOUR_OF_DAY) == selectedHour)
        }
    }

    if (samples.isEmpty()) {
        Text(stringResource(R.string.keine_daten), color = Color.White); return
    }

    val minY = samples.minOf { it.temperature } - 5f
    val maxY = samples.maxOf { it.temperature } + 5f
    val padding = 50f

    Box(modifier) {
        androidx.compose.foundation.Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(samples) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 5f); offsetX =
                        (offsetX + pan.x).coerceIn(
                            -((size.width - padding * 2) * scale - (size.width - padding * 2)),
                            0f
                        )
                    }
                }
                .pointerInput(samples) {
                    detectTapGestures { tap ->
                        selectedSample = samples.find {
                            val x =
                                padding + ((it.timestamp - samples.first().timestamp).toFloat() / (samples.last().timestamp - samples.first().timestamp)) * (size.width - padding * 2) * scale + offsetX
                            val y =
                                size.height - padding - (size.height - padding * 2) * (it.temperature - minY) / (maxY - minY)
                            (tap.x - x) * (tap.x - x) + (tap.y - y) * (tap.y - y) <= 25f * 25f
                        }
                    }
                }
        ) {
            val chartWidth = (size.width - padding * 2) * scale
            val chartHeight = size.height - padding * 2
            val textPaint = android.graphics.Paint().apply {
                color = android.graphics.Color.WHITE; textSize = 30f; textAlign =
                android.graphics.Paint.Align.RIGHT
            }

            drawLine(
                Color.White,
                Offset(padding, padding),
                Offset(padding, size.height - padding),
                3f
            )
            drawLine(
                Color.White,
                Offset(padding, size.height - padding),
                Offset(size.width - padding, size.height - padding),
                3f
            )

            val stepCount = 5
            val step = (maxY - minY) / stepCount
            for (i in 0..stepCount) {
                val y = size.height - padding - chartHeight * (i * step) / (maxY - minY)
                drawContext.canvas.nativeCanvas.drawText(
                    "%.0f°C".format(minY + i * step),
                    padding - 10,
                    y + 10,
                    textPaint
                )
                drawLine(Color(0x22FFFFFF), Offset(padding, y), Offset(size.width - padding, y), 1f)
            }

            if (samples.size > 1) {
                val earliest = samples.first().timestamp
                val timeSpan = samples.last().timestamp - earliest
                for (i in 0..4) {
                    val t = earliest + i * timeSpan / 4
                    val x = padding + chartWidth * (t - earliest) / timeSpan + offsetX
                    if (x in padding..(size.width - padding)) {
                        drawContext.canvas.nativeCanvas.drawText(
                            android.text.format.DateFormat.format(
                                "HH:mm:ss",
                                t
                            ).toString(), x, size.height - padding + 30, textPaint
                        )
                        drawLine(
                            Color(0x22FFFFFF),
                            Offset(x, padding),
                            Offset(x, size.height - padding),
                            1f
                        )
                    }
                }
            }

            clipRect(
                left = padding,
                top = padding,
                right = size.width - padding,
                bottom = size.height - padding
            ) {
                if (samples.size > 1) {
                    val path = android.graphics.Path()
                    samples.forEachIndexed { i, sample ->
                        val x =
                            padding + ((sample.timestamp - samples.first().timestamp).toFloat() / (samples.last().timestamp - samples.first().timestamp)) * chartWidth + offsetX
                        val y =
                            size.height - padding - chartHeight * (sample.temperature - minY) / (maxY - minY)
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        drawCircle(Color.Cyan, 8f, Offset(x, y))
                    }
                    drawPath(
                        path.asComposePath(),
                        Color.Red,
                        style = Stroke(4f, cap = StrokeCap.Round)
                    )
                }
            }
        }

        selectedSample?.let { BatteryInfoPopup(it) { selectedSample = null } }
    }
}

@Composable
fun BatteryInfoPopup(sample: BatterySample, onDismiss: () -> Unit) {
    val time = remember(sample.timestamp) {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(
            Date(sample.timestamp)
        )
    }
    Popup(onDismissRequest = onDismiss) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.5f))
                .clickable { onDismiss() }) {
            Column(
                Modifier
                    .align(Alignment.Center)
                    .background(
                        Color(0xFF1E1E1E),
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp)
                    )
                    .padding(20.dp)
            ) {
                Text(stringResource(R.string.zeitpunkt, time), color = Color.White)
                Text(stringResource(R.string.batteriestand, sample.level), color = Color.White)
                Text(stringResource(R.string.temperatur_c, sample.temperature), color = Color.White)
                Text(stringResource(R.string.spannung_mv, sample.voltage), color = Color.White)
            }
        }
    }
}
