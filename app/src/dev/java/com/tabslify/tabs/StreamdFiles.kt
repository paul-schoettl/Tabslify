package com.tabslify.tabs

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.tabslify.R
import com.tabslify.core.ui.BgCard
import com.tabslify.core.ui.TextPrimary
import com.tabslify.core.ui.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

private const val FILE_PORT = 48502

private data class FileEntry(val name: String, val dir: Boolean, val size: Long)

private fun fileConnection(host: String, path: String, code: String?): HttpURLConnection {
    val connection = URL("http://$host:$FILE_PORT$path").openConnection() as HttpURLConnection
    connection.connectTimeout = 4000
    connection.readTimeout = 15000
    if (!code.isNullOrBlank()) connection.setRequestProperty("X-Tabslify-Totp", code)
    return connection
}

private fun fileList(host: String, path: String, code: String?): List<FileEntry> {
    val encoded = URLEncoder.encode(path, "UTF-8")
    val connection = fileConnection(host, "/list?path=$encoded", code)
    try {
        if (connection.responseCode != 200) error("HTTP ${connection.responseCode}")
        val text = connection.inputStream.bufferedReader().readText()
        val json = JSONObject(text)
        val list = json.getJSONArray("eintraege")
        val entries = ArrayList<FileEntry>(list.length())
        for (i in 0 until list.length()) {
            val entry = list.getJSONObject(i)
            entries.add(
                FileEntry(
                    name = entry.getString("name"),
                    dir = entry.getBoolean("dir"),
                    size = entry.optLong("groesse", 0)
                )
            )
        }
        return entries
    } finally {
        connection.disconnect()
    }
}

private fun downloadFile(
    context: Context,
    host: String,
    path: String,
    name: String,
    code: String?
): Boolean {
    val encoded = URLEncoder.encode(path, "UTF-8")
    val connection = fileConnection(host, "/download?path=$encoded", code)
    return try {
        if (connection.responseCode != 200) return false
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val target = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return false
        context.contentResolver.openOutputStream(target)?.use { output ->
            connection.inputStream.use { input -> input.copyTo(output) }
        } ?: return false
        true
    } finally {
        connection.disconnect()
    }
}

private fun fileName(context: Context, uri: Uri): String? {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index)
            }
        }
    return uri.lastPathSegment?.substringAfterLast('/')
}

private fun uploadFile(
    context: Context,
    host: String,
    destinationPath: String,
    name: String,
    uri: Uri,
    code: String?
): Boolean {
    val encoded = URLEncoder.encode(destinationPath, "UTF-8")
    val connection = fileConnection(host, "/upload?path=$encoded", code)
    return try {
        connection.requestMethod = "POST"
        connection.doOutput = true
        val length = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        if (length >= 0) {
            connection.setFixedLengthStreamingMode(length)
        } else {
            val data = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return false
            connection.setFixedLengthStreamingMode(data.size)
            connection.outputStream.use { it.write(data) }
            return connection.responseCode == 200
        }
        context.contentResolver.openInputStream(uri)?.use { input ->
            connection.outputStream.use { output -> input.copyTo(output) }
        } ?: return false
        connection.responseCode == 200
    } finally {
        connection.disconnect()
    }
}

@Composable
fun StreamdFiles(host: String, authCode: () -> String?, onClose: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var path by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<FileEntry>>(emptyList()) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun load(newPath: String) {
        loading = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { fileList(host, newPath, authCode()) }
            }
            result.onSuccess {
                entries = it
                path = newPath
                errorText = null
            }.onFailure {
                errorText = it.message
            }
            loading = false
        }
    }

    LaunchedEffect(Unit) { load("") }

    val uploader = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = fileName(context, uri)
            if (name == null) {
                errorText = resources.getString(R.string.stream_fehler, "kein Dateiname")
            } else {
                val target = if (path.isBlank()) name else "$path/$name"
                scope.launch {
                    loading = true
                    val ok = withContext(Dispatchers.IO) {
                        runCatching { uploadFile(context, host, target, name, uri, authCode()) }
                            .getOrDefault(false)
                    }
                    loading = false
                    notice = if (ok) resources.getString(R.string.stream_upload_fertig, name)
                    else resources.getString(R.string.stream_fehler, "Upload")
                    load(path)
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xCC000000))
            .zIndex(20f)
    ) {
        Card(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .padding(16.dp)
                .heightIn(max = 620.dp),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = BgCard)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Folder, contentDescription = null, tint = TextPrimary)
                    Text(
                        text = if (path.isBlank()) "/" else "/$path",
                        color = TextPrimary,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                    )
                    IconButton(onClick = { uploader.launch(arrayOf("*/*")) }, enabled = !loading) {
                        Icon(
                            Icons.Default.Upload,
                            contentDescription = stringResource(R.string.stream_hochladen),
                            tint = TextPrimary
                        )
                    }
                    IconButton(onClick = onClose) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.abbrechen),
                            tint = TextPrimary
                        )
                    }
                }
                errorText?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 12.sp) }
                notice?.let { Text(it, color = TextSecondary, fontSize = 12.sp) }
                if (loading) {
                    Text(stringResource(R.string.stream_laedt), color = TextSecondary, fontSize = 12.sp)
                }
                LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                    if (path.isNotBlank()) {
                        item {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { load(path.substringBeforeLast('/', "")) }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("..", color = TextSecondary, modifier = Modifier.padding(end = 12.dp))
                                Text(stringResource(R.string.stream_zurueck), color = TextSecondary)
                            }
                        }
                    }
                    items(entries) { entry ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (entry.dir) {
                                        load(if (path.isBlank()) entry.name else "$path/${entry.name}")
                                    } else {
                                        val source = if (path.isBlank()) entry.name else "$path/${entry.name}"
                                        scope.launch {
                                            val ok = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    downloadFile(
                                                        context, host, source, entry.name, authCode()
                                                    )
                                                }.getOrDefault(false)
                                            }
                                            notice = if (ok) {
                                                resources.getString(R.string.stream_datei_gespeichert, entry.name)
                                            } else {
                                                resources.getString(R.string.stream_fehler, "Download")
                                            }
                                        }
                                    }
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                if (entry.dir) Icons.Default.Folder
                                else Icons.AutoMirrored.Filled.InsertDriveFile,
                                contentDescription = null,
                                tint = if (entry.dir) Color(0xFFFFA500) else TextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = entry.name,
                                color = TextPrimary,
                                fontSize = 14.sp,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 10.dp)
                            )
                            if (!entry.dir) {
                                Text(
                                    text = formatFileSize(entry.size),
                                    color = TextSecondary,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(end = 8.dp)
                                )
                                Icon(
                                    Icons.Default.Download,
                                    contentDescription = stringResource(R.string.stream_herunterladen),
                                    tint = TextSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatFileSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> "%.1f GB".format(bytes / 1024.0 / 1024.0 / 1024.0)
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> "%.0f kB".format(bytes / 1024.0)
    else -> "$bytes B"
}
