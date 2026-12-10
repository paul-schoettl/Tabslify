package com.tabslify.tabs.virustotal

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.tabslify.R
import com.tabslify.core.functions.launchSafely
import com.tabslify.core.ui.Accent
import com.tabslify.core.ui.AccentDim
import com.tabslify.core.ui.BgCard
import com.tabslify.core.ui.BgSurface
import com.tabslify.core.ui.Border
import com.tabslify.core.ui.Callout
import com.tabslify.core.ui.CalloutType
import com.tabslify.core.ui.ErrorRed
import com.tabslify.core.ui.SuccessGreen
import com.tabslify.core.ui.TextPrimary
import com.tabslify.core.ui.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun VirusTotalTabContent() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val jobs by VirusTotalScanManager.jobs.collectAsState()

    DisposableEffect(Unit) {
        VirusTotalScanManager.ensureLoaded(context)
        VirusTotalScanManager.vtTabVisible = true
        onDispose { VirusTotalScanManager.vtTabVisible = false }
    }

    var mode by rememberSaveable { mutableStateOf(VirusTotalMode.URL) }
    var input by rememberSaveable { mutableStateOf("") }
    var selectedJobId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedFileUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var selectedFileName by rememberSaveable { mutableStateOf<String?>(null) }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            selectedFileUri = uri
            selectedFileName = queryDisplayName(context, uri)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Transparent)
            .verticalScroll(rememberScrollState())
            .padding(20.dp)
    ) {
        Text(
            text = stringResource(R.string.virustotal),
            fontSize = 28.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            modifier = Modifier.padding(bottom = 20.dp)
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            VirusTotalMode.entries.forEach { entry ->
                val selected = mode == entry
                Button(
                    onClick = {
                        mode = entry
                        input = ""
                        selectedFileUri = null
                        selectedFileName = null
                        selectedJobId = null
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (selected) Accent else BgCard
                    )
                ) {
                    Text(
                        text = stringResource(entry.labelRes()),
                        color = if (selected) Color.White else TextSecondary,
                        fontSize = 13.sp
                    )
                }
            }
        }

        Spacer(Modifier.height(20.dp))

        when (mode) {
            VirusTotalMode.URL -> {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text(stringResource(R.string.virustotal_url_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = tabTextFieldColors()
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = {
                        selectedJobId = null
                        VirusTotalScanManager.startUrl(context, input)
                    },
                    enabled = input.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.virustotal_prufen))
                }
            }

            VirusTotalMode.HASH -> {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text(stringResource(R.string.virustotal_hash_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = tabTextFieldColors()
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = {
                        selectedJobId = null
                        VirusTotalScanManager.startHash(context, input)
                    },
                    enabled = input.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.virustotal_prufen))
                }
            }

            VirusTotalMode.FILE -> {
                OutlinedButton(
                    onClick = { filePicker.launch("*/*") },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = selectedFileName ?: stringResource(R.string.virustotal_datei_auswahlen),
                        color = TextPrimary
                    )
                }
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = {
                        val uri = selectedFileUri ?: return@Button
                        val name = selectedFileName ?: "file"
                        selectedJobId = null
                        scope.launch {
                            val bytes = withContext(Dispatchers.IO) {
                                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            }
                            if (bytes != null) VirusTotalScanManager.startFile(context, name, bytes)
                        }
                    },
                    enabled = selectedFileUri != null,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.virustotal_hochladen_prufen))
                }
            }
        }

        Spacer(Modifier.height(24.dp))

        androidx.compose.runtime.LaunchedEffect(pendingVirusTotalReport) {
            pendingVirusTotalReport?.let { id ->
                selectedJobId = id
                pendingVirusTotalReport = null
            }
        }

        val relevantJob = selectedJobId?.let { id -> jobs.find { it.id == id } }
            ?: jobs.lastOrNull { it.mode == mode }

        when (val current = relevantJob?.state ?: VirusTotalState.Idle) {
            VirusTotalState.Idle -> {}

            VirusTotalState.Loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = Accent)
                }
            }

            is VirusTotalState.Error -> {
                Callout(type = CalloutType.DANGER, content = {
                    Text(current.message, color = TextPrimary)
                })
            }

            is VirusTotalState.Result -> {
                relevantJob?.let {
                    Text(
                        text = it.target,
                        color = TextSecondary,
                        fontSize = 13.sp,
                        maxLines = 2,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                }
                VirusTotalResultCard(current.stats, current.permalink)
            }
        }

        Spacer(Modifier.height(28.dp))

        VirusTotalHistorySection(
            jobs = jobs,
            selectedId = relevantJob?.id,
            onSelect = { selectedJobId = it },
            onDelete = { id ->
                if (selectedJobId == id) selectedJobId = null
                VirusTotalScanManager.deleteReport(context, id)
            },
            onClear = {
                selectedJobId = null
                VirusTotalScanManager.clearHistory(context)
            }
        )
    }
}

@Composable
private fun VirusTotalHistorySection(
    jobs: List<VirusTotalScanJob>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onDelete: (String) -> Unit,
    onClear: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = stringResource(R.string.virustotal_verlauf),
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp
        )
        if (jobs.any { it.state !is VirusTotalState.Loading }) {
            TextButton(onClick = onClear) {
                Text(stringResource(R.string.virustotal_verlauf_leeren), color = TextSecondary, fontSize = 13.sp)
            }
        }
    }

    Spacer(Modifier.height(8.dp))

    if (jobs.isEmpty()) {
        Text(
            text = stringResource(R.string.virustotal_verlauf_leer),
            color = TextSecondary,
            fontSize = 13.sp
        )
        return
    }

    jobs.sortedByDescending { it.startedAt }.forEach { job ->
        VirusTotalHistoryRow(
            job = job,
            selected = job.id == selectedId,
            onSelect = { onSelect(job.id) },
            onDelete = { onDelete(job.id) }
        )
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun VirusTotalHistoryRow(
    job: VirusTotalScanJob,
    selected: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit
) {
    val statusColor = when (val state = job.state) {
        is VirusTotalState.Result -> when {
            state.stats.malicious > 0 -> ErrorRed
            state.stats.suspicious > 0 -> AccentDim
            else -> SuccessGreen
        }
        is VirusTotalState.Error -> ErrorRed
        else -> Accent
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect() },
        colors = CardDefaults.cardColors(
            containerColor = if (selected) BgSurface else BgCard
        ),
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (job.state is VirusTotalState.Loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    color = statusColor,
                    strokeWidth = 2.dp
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .background(statusColor, CircleShape)
                )
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = job.target.ifBlank { job.label },
                    color = TextPrimary,
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.sp,
                    maxLines = 1
                )
                val subText = when (val state = job.state) {
                    is VirusTotalState.Loading -> stringResource(R.string.virustotal_wird_gescannt)
                    is VirusTotalState.Result -> stringResource(
                        R.string.virustotal_verlauf_treffer,
                        state.stats.malicious,
                        state.stats.total
                    )
                    is VirusTotalState.Error -> state.message
                    else -> ""
                }
                Text(
                    text = "${formatScanTime(job.startedAt)} · $subText",
                    color = TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 2
                )
            }

            if (job.state !is VirusTotalState.Loading) {
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = stringResource(R.string.virustotal_bericht_loschen),
                        tint = TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

private fun formatScanTime(millis: Long): String {
    if (millis <= 0L) return ""
    return SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(millis))
}

@Composable
private fun VirusTotalResultCard(stats: VirusTotalStats, permalink: String) {
    val calloutType = when {
        stats.malicious > 0 -> CalloutType.DANGER
        stats.suspicious > 0 -> CalloutType.WARNING
        else -> CalloutType.SUCCESS
    }
    val context = LocalContext.current

    Callout(type = calloutType, content = {
        Column {
            Text(
                text = stringResource(
                    R.string.virustotal_ergebnis,
                    stats.malicious,
                    stats.total
                ),
                color = TextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp
            )
        }
    })

    Spacer(Modifier.height(12.dp))

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = BgCard),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            VirusTotalStatRow(stringResource(R.string.virustotal_bosartig), stats.malicious)
            VirusTotalStatRow(stringResource(R.string.virustotal_verdachtig), stats.suspicious)
            VirusTotalStatRow(stringResource(R.string.virustotal_harmlos), stats.harmless)
            VirusTotalStatRow(stringResource(R.string.virustotal_unentdeckt), stats.undetected)
        }
    }

    Spacer(Modifier.height(12.dp))

    OutlinedButton(
        onClick = {
            val intent = Intent(Intent.ACTION_VIEW, permalink.toUri())
            launchSafely(context, intent, "VirusTotal")
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(stringResource(R.string.virustotal_bericht_offnen))
    }
}

@Composable
private fun VirusTotalStatRow(label: String, value: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, color = TextSecondary, fontSize = 14.sp)
        Text(value.toString(), color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    }
}

@Composable
private fun tabTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Accent,
    unfocusedBorderColor = Border,
    focusedTextColor = Color.White,
    unfocusedTextColor = Color.White,
    cursorColor = Accent
)

private fun VirusTotalMode.labelRes(): Int = when (this) {
    VirusTotalMode.URL -> R.string.virustotal_modus_url
    VirusTotalMode.HASH -> R.string.virustotal_modus_hash
    VirusTotalMode.FILE -> R.string.virustotal_modus_datei
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    if (uri.scheme == "file") return uri.lastPathSegment
    return runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx) else null
            } else null
        }
    }.getOrNull()
}
