package com.tabslify.tabs

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.tabslify.R
import com.tabslify.core.activities.Tabslify.Companion.appScope
import com.tabslify.core.objects.Config.requestPermission
import com.tabslify.core.objects.prvt
import com.tabslify.core.ui.AccentViolet
import com.tabslify.core.ui.AppBackground
import com.tabslify.core.ui.BgCard
import com.tabslify.core.ui.TextPrimary
import com.tabslify.core.ui.TextSecondary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun RemoteDesktopTabContent() {
    val context = LocalContext.current
    val resources = LocalResources.current
    val forbiddenText = stringResource(R.string.forbidden)
    if (!prvt()) {
        Toast.makeText(context, forbiddenText, Toast.LENGTH_SHORT).show()
        return
    }

    var profiles by remember { mutableStateOf(StreamdProfile.load(context)) }
    var selectedIndex by remember { mutableIntStateOf(StreamdProfile.selection(context)) }
    var profile by remember { mutableStateOf(profiles.getOrNull(selectedIndex) ?: StreamProfile()) }
    var portText by remember { mutableStateOf((profiles.getOrNull(selectedIndex) ?: StreamProfile()).port.toString()) }
    var advancedExpanded by remember { mutableStateOf(false) }
    var streamActive by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    if (streamActive) {
        StreamdScreen(profile = profile, onBack = { streamActive = false })
        return
    }

    fun applySelection(index: Int) {
        val chosen = profiles.getOrNull(index) ?: return
        selectedIndex = index
        profile = chosen
        portText = chosen.port.toString()
        notice = null
        StreamdProfile.save(context, profiles, index)
    }

    fun currentProfile(): StreamProfile {
        val port = portText.toIntOrNull() ?: 0
        return profile.copy(
            name = profile.name.trim(),
            host = profile.host.trim(),
            port = port,
            pcName = profile.pcName.trim(),
            mac = profile.mac.trim()
        )
    }

    fun saveProfile() {
        val entry = currentProfile().let { it.copy(name = it.name.ifBlank { it.host }) }
        if (entry.name.isBlank()) return
        val updated = profiles.toMutableList()
        val existingIndex = updated.indexOfFirst { it.name == entry.name }
        if (existingIndex >= 0) {
            updated[existingIndex] = entry
            selectedIndex = existingIndex
        } else {
            updated.add(entry)
            selectedIndex = updated.lastIndex
        }
        profiles = updated
        profile = entry
        portText = entry.port.toString()
        StreamdProfile.save(context, updated, selectedIndex)
    }

    fun deleteProfile() {
        if (profiles.isEmpty()) return
        val updated = profiles.toMutableList()
        updated.removeAt(selectedIndex.coerceIn(0, updated.lastIndex))
        val remaining = if (updated.isEmpty()) listOf(StreamProfile()) else updated
        profiles = remaining
        selectedIndex = 0
        profile = remaining[0]
        portText = remaining[0].port.toString()
        StreamdProfile.save(context, remaining, 0)
    }

    val wgPermission = WIREGUARD_PERMISSION

    fun startStream() {
        appScope.launch {
            val entry = currentProfile()
            if (!entry.isValid) {
                notice = resources.getString(R.string.stream_ungueltig)
                return@launch
            }
            profile = entry.copy(name = entry.name.ifBlank { entry.host })
            saveProfile()
            notice = null
            streamActive = true
        }
    }

    val wgLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) notice = resources.getString(R.string.stream_vpn_rechte)
    }

    val portValid = portText.toIntOrNull()?.let { it in 1..65535 } == true
    val startReady = profile.host.isNotBlank() && portValid

    AppBackground(Modifier.fillMaxSize()) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = BgCard)
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Computer, contentDescription = null, tint = AccentViolet)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.remote_desktop), color = TextPrimary)
                }
                Text(stringResource(R.string.stream_hinweis), color = TextSecondary)
                val autoText = stringResource(R.string.stream_auto)

                var profileMenuOpen by remember { mutableStateOf(false) }
                ExposedDropdownMenuBox(
                    expanded = profileMenuOpen,
                    onExpandedChange = { profileMenuOpen = it }
                ) {
                    OutlinedTextField(
                        value = profiles.getOrNull(selectedIndex)?.displayName ?: "",
                        onValueChange = {},
                        readOnly = true,
                        singleLine = true,
                        label = { Text(stringResource(R.string.stream_profil)) },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = profileMenuOpen)
                        },
                        modifier = Modifier
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth()
                    )
                    ExposedDropdownMenu(
                        expanded = profileMenuOpen,
                        onDismissRequest = { profileMenuOpen = false }
                    ) {
                        profiles.forEachIndexed { index, entry ->
                            DropdownMenuItem(
                                text = { Text(entry.displayName) },
                                onClick = {
                                    profileMenuOpen = false
                                    applySelection(index)
                                }
                            )
                        }
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = profile.name,
                        onValueChange = { profile = profile.copy(name = it) },
                        label = { Text(stringResource(R.string.stream_name)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { saveProfile() }, enabled = profile.host.isNotBlank()) {
                        Icon(
                            Icons.Default.Save,
                            contentDescription = stringResource(R.string.stream_speichern),
                            tint = TextPrimary
                        )
                    }
                    IconButton(onClick = { deleteProfile() }) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = stringResource(R.string.stream_loeschen),
                            tint = TextPrimary
                        )
                    }
                }

                OutlinedTextField(
                    value = profile.host,
                    onValueChange = { profile = profile.copy(host = it); notice = null },
                    label = { Text(stringResource(R.string.stream_host)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { input ->
                            portText = input.filter { it.isDigit() }.take(5)
                        },
                        label = { Text(stringResource(R.string.stream_port)) },
                        singleLine = true,
                        isError = portText.isNotEmpty() && !portValid,
                        modifier = Modifier.weight(1f),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                    SelectionField(
                        label = stringResource(R.string.stream_qualitaet),
                        value = qualityLabel(profile.height, autoText),
                        options = listOf(0 to qualityLabel(0, autoText), 720 to "720p", 1080 to "1080p"),
                        modifier = Modifier.weight(1f)
                    ) { height -> profile = profile.copy(height = height) }
                }

                SelectionField(
                    label = stringResource(R.string.stream_codec),
                    value = codecLabel(profile.codec, autoText),
                    options = listOf(0 to codecLabel(0, autoText), 1 to "H.264", 2 to "HEVC"),
                    modifier = Modifier.fillMaxWidth()
                ) { codec -> profile = profile.copy(codec = codec) }

                if (profile.codec == 0) {
                    Text(stringResource(R.string.stream_codec_auto_info), color = TextSecondary)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.stream_sparsam), color = TextPrimary)
                        Text(stringResource(R.string.stream_sparsam_info), color = TextSecondary)
                        if (!profile.lowBandwidth) {
                            Text(stringResource(R.string.stream_sparsam_auto), color = TextSecondary)
                        }
                    }
                    Switch(
                        checked = profile.lowBandwidth,
                        onCheckedChange = { profile = profile.copy(lowBandwidth = it) }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(stringResource(R.string.stream_erweitert), color = TextSecondary)
                    IconButton(onClick = { advancedExpanded = !advancedExpanded }) {
                        Icon(
                            if (advancedExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = stringResource(R.string.stream_erweitert),
                            tint = TextPrimary
                        )
                    }
                }
                if (advancedExpanded) {
                    OutlinedTextField(
                        value = profile.pcName,
                        onValueChange = { profile = profile.copy(pcName = it) },
                        label = { Text(stringResource(R.string.stream_pc_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = profile.mac,
                        onValueChange = { profile = profile.copy(mac = it) },
                        label = { Text(stringResource(R.string.stream_mac)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = profile.tunnel,
                        onValueChange = { profile = profile.copy(tunnel = it) },
                        label = { Text(stringResource(R.string.stream_tunnel)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(stringResource(R.string.stream_tunnel_info), color = TextSecondary)
                }

                notice?.let { Text(it, color = TextSecondary) }

                Button(
                    onClick = {
                        if (!streamHasWireguardPermission(context)) {
                            wgLauncher.launch(wgPermission)
                        }
                        startStream()
                    },
                    enabled = startReady,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentViolet)
                ) {
                    Text(stringResource(R.string.stream_start), color = TextPrimary)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionField(
    label: String,
    value: String,
    options: List<Pair<Int, String>>,
    modifier: Modifier = Modifier,
    onSelect: (Int) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = open,
        onExpandedChange = { open = it },
        modifier = modifier
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = open) },
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth()
        )
        ExposedDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (id, text) ->
                DropdownMenuItem(
                    text = { Text(text) },
                    onClick = {
                        open = false
                        onSelect(id)
                    }
                )
            }
        }
    }
}

private fun qualityLabel(height: Int, autoLabel: String): String = when (height) {
    720 -> "720p"
    1080 -> "1080p"
    else -> autoLabel
}

private fun codecLabel(codec: Int, autoLabel: String): String = when (codec) {
    1 -> "H.264"
    2 -> "HEVC"
    else -> autoLabel
}
