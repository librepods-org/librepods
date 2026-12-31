package me.kavishdevar.librepods.presentation.screens.apple

import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItem
import me.kavishdevar.librepods.presentation.components.primitives.StyledToggle
import me.kavishdevar.librepods.privileged.ListeningSlice
import me.kavishdevar.librepods.privileged.PrivilegedClient
import me.kavishdevar.librepods.utils.MediaController

@Composable
internal fun BluetoothDetails(address: String, hasModes: Boolean) {
    val service by PrivilegedClient.service.collectAsState()
    if (service == null) return
    var open by remember(address) { mutableStateOf(false) }
    StyledListItem(contentText = stringResource(R.string.audio_details), onClick = { open = true })
    if (!open) return

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var controls by remember(address) { mutableStateOf<Int?>(null) }
    var status by remember(address) { mutableStateOf("…") }
    var routed by remember(address) { mutableStateOf(false) }
    LaunchedEffect(address, service) {
        if (hasModes) controls = withContext(Dispatchers.IO) {
            PrivilegedClient.request { it.getControls(address) } ?: -1
        }
        // The profile proxies bind asynchronously. Refresh once after the first snapshot.
        repeat(2) {
            val result = withContext(Dispatchers.IO) {
                PrivilegedClient.request { it.audioStatus(address) } to MediaController.isMediaRoutedTo(MacAddress(address))
            }
            status = result.first ?: "—"
            routed = result.second
            Log.d("LabAudio", "$status routed=$routed controls=$controls")
            if (!status.contains('?')) return@LaunchedEffect
            delay(700)
        }
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.audio_details)) },
        text = {
            Column {
                Text(status)
                Text(stringResource(if (routed) R.string.audio_here else R.string.audio_elsewhere))
                if (hasModes) StyledToggle(
                    label = stringResource(R.string.settings_listening_modes),
                    description = stringResource(if (controls == -1) R.string.settings_modes_unavailable else R.string.settings_modes_hint),
                    checked = controls == 1,
                    enabled = controls == 0 || controls == 1,
                    onCheckedChange = { enabled ->
                        controls = null
                        scope.launch {
                            val changed = withContext(Dispatchers.IO) {
                                try {
                                    ListeningSlice.setEnabled(context, address, enabled)
                                } catch (_: RuntimeException) {
                                    false
                                }
                            }
                            controls = if (changed) (if (enabled) 1 else 0) else -1
                            if (!changed) Toast.makeText(context, R.string.bluetooth_control_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                )
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.ok)) } }
    )
}
