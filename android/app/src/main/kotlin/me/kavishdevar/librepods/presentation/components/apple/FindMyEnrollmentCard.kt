/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.components.apple

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import me.kavishdevar.librepods.debug.EnrollmentMode
import me.kavishdevar.librepods.debug.EnrollmentPhase
import me.kavishdevar.librepods.debug.FindMyEnrollmentHolder
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList

@SuppressLint("MissingPermission")
@Composable
fun FindMyEnrollmentCard(
    defaultMacAddress: String? = null,
    backdrop: Backdrop = rememberLayerBackdrop()
) {
    val context = LocalContext.current
    val manager = remember(context) { FindMyEnrollmentHolder.get(context) }
    val state by manager.state.collectAsState()
    val logText by manager.log.collectAsState()

    // Collect bonded BT devices as quick-pick candidates
    val bondedDevices = remember(context) {
        val hasPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            emptyList()
        } else {
            val btMgr = context.getSystemService(BluetoothManager::class.java)
            btMgr?.adapter?.bondedDevices
                ?.map { (it.alias ?: it.name ?: "Unknown") to it.address }
                ?.sortedByDescending { (name, _) -> name.contains("AirPods", ignoreCase = true) }
                ?: emptyList()
        }
    }

    var macInput by remember(defaultMacAddress) {
        mutableStateOf(
            defaultMacAddress
                ?: bondedDevices.firstOrNull { it.first.contains("AirPods", ignoreCase = true) }?.second
                ?: bondedDevices.firstOrNull()?.second
                ?: ""
        )
    }
    var customHexInput by remember { mutableStateOf("") }
    var pickedBinaryPayload by remember { mutableStateOf<ByteArray?>(null) }
    var pickedFileName by remember { mutableStateOf<String?>(null) }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes != null && bytes.isNotEmpty()) {
                    pickedBinaryPayload = bytes
                    pickedFileName = uri.lastPathSegment ?: "payload.bin"
                    Toast.makeText(
                        context,
                        "Payload geladen (${bytes.size} Bytes)",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                Toast.makeText(context, "Fehler beim Laden: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val logVerticalScroll = rememberScrollState()
    val logHorizontalScroll = rememberScrollState()

    LaunchedEffect(logText) {
        logVerticalScroll.animateScrollTo(logVerticalScroll.maxValue)
    }

    StyledList(
        title = "Find My Enrollment (Experimental)",
        description = "Testet die Apple 0xFD44 BLE-Enrollment-Sequenz direkt gegen die feste (oder rotierende) AirPods-BLE-Adresse."
    ) {
        item { _, _ ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Nur mit eigenen Geräten und autorisierten Captures verwenden. " +
                        "Das Replay-Payload beweist keine Registrierung im eigenen Apple-Account.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // Target MAC Address
                OutlinedTextField(
                    value = macInput,
                    onValueChange = { macInput = it },
                    label = { Text("Ziel BLE-MAC-Adresse") },
                    placeholder = { Text("AA:BB:CC:DD:EE:FF") },
                    singleLine = true,
                    enabled = !state.isRunning,
                    modifier = Modifier.fillMaxWidth()
                )

                if (bondedDevices.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        bondedDevices.take(5).forEach { (name, addr) ->
                            AssistChip(
                                onClick = { if (!state.isRunning) macInput = addr },
                                label = { Text("$name ($addr)", maxLines = 1) }
                            )
                        }
                    }
                }

                // Optional custom replay payload input + file picker
                OutlinedTextField(
                    value = customHexInput,
                    onValueChange = {
                        customHexInput = it
                        pickedBinaryPayload = null
                        pickedFileName = null
                    },
                    label = { Text("Replay-Payload Hex (optional, sonst assets/)") },
                    placeholder = { Text("00 00 01 F6 … oder mehrzeilig pro Write") },
                    maxLines = 4,
                    enabled = !state.isRunning,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StyledButton(
                        onClick = { filePickerLauncher.launch(arrayOf("*/*")) },
                        backdrop = backdrop,
                        enabled = !state.isRunning,
                        materialButtonStyle = MaterialButtonStyle.Outlined,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = pickedFileName?.let { "Datei: $it (${pickedBinaryPayload?.size ?: 0} B)" }
                                ?: "Payload-Datei (.bin/.hex) wählen",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1
                        )
                    }
                    if (pickedBinaryPayload != null) {
                        StyledButton(
                            onClick = {
                                pickedBinaryPayload = null
                                pickedFileName = null
                            },
                            backdrop = backdrop,
                            enabled = !state.isRunning,
                            materialButtonStyle = MaterialButtonStyle.Outlined
                        ) {
                            Text("Reset", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }

                // Mode A & Mode B Buttons
                StyledButton(
                    onClick = {
                        manager.startEnrollment(
                            macAddress = macInput,
                            mode = EnrollmentMode.UNSIGNED_TEST
                        )
                    },
                    backdrop = backdrop,
                    enabled = !state.isRunning && macInput.isNotBlank(),
                    surfaceColor = MaterialTheme.colorScheme.primary,
                    materialButtonStyle = MaterialButtonStyle.Filled,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Start Enrollment (Unsigned Test)",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimary,
                        textAlign = TextAlign.Center
                    )
                }

                StyledButton(
                    onClick = {
                        manager.startEnrollment(
                            macAddress = macInput,
                            mode = EnrollmentMode.REPLAY_PAYLOAD,
                            customHexPayload = customHexInput.takeIf { it.isNotBlank() },
                            customBinaryPayload = pickedBinaryPayload
                        )
                    },
                    backdrop = backdrop,
                    enabled = !state.isRunning && macInput.isNotBlank(),
                    materialButtonStyle = MaterialButtonStyle.Tonal,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Start Enrollment (Replay Payload)",
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center
                    )
                }

                StyledButton(
                    onClick = {
                        manager.startEnrollment(
                            macAddress = macInput,
                            mode = EnrollmentMode.REPLAY_PAYLOAD,
                            useBundledReplayPayload = true
                        )
                    },
                    backdrop = backdrop,
                    enabled = !state.isRunning && macInput.isNotBlank(),
                    materialButtonStyle = MaterialButtonStyle.Outlined,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Eingebautes Replay-Payload verwenden",
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center
                    )
                }

                if (state.isRunning) {
                    StyledButton(
                        onClick = { manager.cancel() },
                        backdrop = backdrop,
                        surfaceColor = MaterialTheme.colorScheme.error,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Abbrechen",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onError
                        )
                    }
                }

                // Live Status Box
                val statusColor = when (state.phase) {
                    EnrollmentPhase.ERROR -> MaterialTheme.colorScheme.error
                    EnrollmentPhase.COMPLETED -> MaterialTheme.colorScheme.primary
                    EnrollmentPhase.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.tertiary
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Status: ${state.phase.name}",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = statusColor
                    )
                    Text(
                        text = state.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Technisches Ergebnis: ${state.outcome.name}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    state.negotiatedMtu?.let { mtu ->
                        Text(
                            text = "Ausgehandelte MTU: $mtu Bytes",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Live Hex & Debug Log View + Copy Button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Live-Log (TAG: FindMyEnroll)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StyledButton(
                            onClick = { manager.clearLog() },
                            backdrop = backdrop,
                            enabled = logText.isNotEmpty() && !state.isRunning,
                            materialButtonStyle = MaterialButtonStyle.Outlined
                        ) {
                            Text("Leeren", style = MaterialTheme.typography.labelSmall)
                        }
                        StyledButton(
                            onClick = {
                                val full = manager.getFullLog()
                                if (full.isEmpty()) {
                                    Toast.makeText(context, "Log ist leer", Toast.LENGTH_SHORT).show()
                                } else {
                                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                                    clipboard?.setPrimaryClip(
                                        ClipData.newPlainText("FindMyEnrollmentLog", full)
                                    )
                                    Toast.makeText(
                                        context,
                                        "FindMy-Log in Zwischenablage kopiert",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            },
                            backdrop = backdrop,
                            enabled = logText.isNotEmpty(),
                            materialButtonStyle = MaterialButtonStyle.Tonal
                        ) {
                            Text("Log kopieren", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 320.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                        .padding(12.dp)
                ) {
                    SelectionContainer {
                        Text(
                            text = logText.ifEmpty { "Noch keine Logs. Starte einen Enrollment-Test oben." },
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .verticalScroll(logVerticalScroll)
                                .horizontalScroll(logHorizontalScroll)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))
            }
        }
    }
}
