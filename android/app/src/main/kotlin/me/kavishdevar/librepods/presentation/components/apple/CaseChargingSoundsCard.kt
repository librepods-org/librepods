/*
    LibrePods - AirPods liberated from Apple’s ecosystem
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

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.findmy.CaseChargingSoundsController
import me.kavishdevar.librepods.findmy.CaseChargingSoundsPhase
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledToggle
import me.kavishdevar.librepods.presentation.design.LocalDesign
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode

/**
 * Normal LibrePods settings section for **Enable Charging Case Sounds**.
 * Automatically adapts to both Material 3 and Liquid Glass (`DesignSystem.Apple`).
 * Debug telemetry is hidden unless LibrePods Debug Mode ([LocalDebugMode]) is enabled.
 */
@Composable
fun CaseChargingSoundsSection(
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val debugMode = LocalDebugMode.current
    val design = LocalDesign.current
    val controller = remember(context) { CaseChargingSoundsController.getInstance(context) }
    val state by controller.state.collectAsState()
    var showDebug by remember { mutableStateOf(false) }
    var didInitialSync by remember { mutableStateOf(false) }

    DisposableEffect(controller, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                controller.disconnectIfIdle()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.disconnectIfIdle()
        }
    }

    LaunchedEffect(
        state.bluetoothEnabled,
        state.hasPermissions,
        state.hasBeaconKeys,
        state.ownerBridgeArmed
    ) {
        if (!didInitialSync &&
            state.bluetoothEnabled &&
            state.hasPermissions &&
            state.hasBeaconKeys &&
            state.ownerBridgeArmed
        ) {
            didInitialSync = true
            controller.refreshState()
        }
    }

    val prereqsOk = state.bluetoothEnabled &&
        state.hasPermissions &&
        state.hasBeaconKeys &&
        state.ownerBridgeArmed

    val description = when {
        state.isBusy -> state.statusMessage ?: "Syncing with Charging Case…"
        !state.bluetoothEnabled -> "Turn on Bluetooth to adjust Charging Case sounds."
        !state.hasPermissions -> "Bluetooth Scan/Connect permissions are required."
        !state.hasBeaconKeys -> "Import Find My keys to adjust Charging Case sounds."
        !state.ownerBridgeArmed -> androidx.compose.ui.res.stringResource(me.kavishdevar.librepods.R.string.owner_bridge_unavailable)
        state.errorMessage != null -> state.errorMessage!!
        else -> "Play sounds when your Charging Case starts charging or has low battery."
    }

    Column(modifier = modifier.fillMaxWidth()) {
        StyledToggle(
            label = "Toggle Charging Case Sounds",
            description = description,
            checked = state.pendingEnabled ?: state.enabled ?: true,
            enabled = prereqsOk,
            onCheckedChange = { wantEnabled ->
                controller.setCaseChargingSoundsEnabled(wantEnabled)
            }
        )

        if (debugMode) {
            Spacer(modifier = Modifier.height(8.dp))

            val cardShape = RoundedCornerShape(
                if (design.system == DesignSystem.Apple) 24.dp else 16.dp
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = cardShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showDebug = !showDebug },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Case Sounds Debug",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (state.isBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(12.dp),
                                    strokeWidth = 1.8.dp
                                )
                            }
                        }
                        Text(
                            text = buildString {
                                append(
                                    when {
                                        state.isBusy -> state.phase.name
                                        state.phase == CaseChargingSoundsPhase.ERROR -> "ERR"
                                        state.isSyncedWithCase -> if (state.enabled == true) "SYNC: ON" else "SYNC: OFF"
                                        else -> "READY"
                                    }
                                )
                                append(if (showDebug) "  ▲" else "  ▼")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (state.phase == CaseChargingSoundsPhase.ERROR) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                        )
                    }

                    AnimatedVisibility(visible = showDebug) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            DebugKeyValueRow("Channel", "BLE GATT 2EE26CD4 / 71060001 (Owner LTK)")
                            DebugKeyValueRow("Case MAC", state.targetMac ?: "–")
                            DebugKeyValueRow(
                                "Status",
                                when {
                                    state.enabled == null -> "Unknown"
                                    state.isSyncedWithCase -> if (state.enabled == true) "ON (live)" else "OFF / Muted (live)"
                                    else -> if (state.enabled == true) "ON (cached)" else "OFF / Muted (cached)"
                                }
                            )
                            DebugKeyValueRow("Sent (TX)", state.lastSentHex)
                            DebugKeyValueRow("Received (RX)", state.lastReceivedHex)

                            Spacer(modifier = Modifier.height(8.dp))
                            StyledButton(
                                onClick = { controller.refreshState() },
                                enabled = prereqsOk && !state.isBusy,
                                backdrop = rememberLayerBackdrop(),
                                materialButtonStyle = MaterialButtonStyle.Outlined,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Query Case status (01 02 08)")
                            }

                            if (state.debugLogs.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = state.debugLogs.takeLast(10).joinToString("\n"),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    lineHeight = 13.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DebugKeyValueRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
