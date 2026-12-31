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

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.findmy.LeftBehindMonitor
import me.kavishdevar.librepods.findmy.LeftBehindUiState
import me.kavishdevar.librepods.findmy.SafeZone
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.StyledSlider
import me.kavishdevar.librepods.presentation.components.primitives.StyledSwitch
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle
import me.kavishdevar.librepods.presentation.design.LocalDesign
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Normal LibrePods UI for **Notify When Left Behind** (English).
 * Uses LibrePods' native primitives ([StyledScaffold], [StyledList], [StyledSlider], [StyledButton])
 * so it automatically matches both **Liquid Glass** (`DesignSystem.Apple`) and **Material 3**.
 * Debug & Test controls are shown only when [LocalDebugMode] is active.
 */
@Composable
fun FindMyLeftBehindScreen(
    onClose: () -> Unit
) {
    BackHandler(onBack = onClose)

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val debugMode = LocalDebugMode.current
    val design = LocalDesign.current
    val isGlass = design.system == DesignSystem.Apple

    val monitor = remember(context) {
        (context.applicationContext as? LibrePodsApplication)?.leftBehindMonitor
            ?: LeftBehindMonitor(context.applicationContext)
    }

    val uiState by monitor.state.collectAsState()
    var permTick by remember { mutableIntStateOf(0) }
    var permissionMessage by remember { mutableStateOf<String?>(null) }
    var showBgRationale by remember { mutableStateOf(false) }
    var showAddSafeZoneDialog by remember { mutableStateOf(false) }
    var safeZoneMessage by remember { mutableStateOf<String?>(null) }
    var debugExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(monitor) {
        monitor.refreshKeyStatus()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permTick++
                monitor.refreshKeyStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val hasScan = remember(permTick) { monitor.hasScanPermission() }
    val hasNotif = remember(permTick) { monitor.hasNotificationPermission() }
    val hasFineLoc = remember(permTick) { monitor.hasFineLocationPermission() }
    val hasBgLoc = remember(permTick) { monitor.hasBackgroundLocationPermission() }

    val scanLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permTick++
        permissionMessage = if (granted) null else "Bluetooth scan permission denied. Enable it in App Settings."
    }
    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permTick++
        permissionMessage = if (granted) null else "Notification permission denied. Alerts cannot be shown without it."
    }
    val fineLocLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permTick++
        permissionMessage = if (granted) {
            null
        } else {
            "Precise location permission denied. Exit detection requires location access."
        }
    }
    val bgLocLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permTick++
        permissionMessage = if (granted) {
            null
        } else {
            "Background location was not set to 'Allow all the time'. You can enable it in App Settings."
        }
    }

    fun openAppSettings() {
        runCatching {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            )
            context.startActivity(intent)
        }
    }

    val cardRadius = if (isGlass) 28.dp else 24.dp

    StyledScaffold(
        title = "Notify When Left Behind",
        navigateBack = onClose
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Spacer(modifier = Modifier.height(topPadding + 4.dp))

            // 1. Main toggle + Alert Distance
            StyledList(title = "Alerts", surfaceColor = androidx.compose.ui.graphics.Color.Transparent) {
                styledToggle(
                    label = "Notify When Left Behind",
                    description = if (uiState.enabled && uiState.triggerDetail.isNotBlank()) {
                        uiState.triggerDetail
                    } else {
                        "Alert when you leave your Charging Case or AirPods behind."
                    },
                    checked = uiState.enabled,
                    onCheckedChange = { enabled ->
                        monitor.setEnabled(enabled)
                    }
                )
            }

            StyledSlider(
                label = "Alert Distance (${uiState.exitRadiusMeters.roundToInt()} m)",
                value = uiState.exitRadiusMeters,
                onValueChange = { monitor.setExitRadiusMeters(it) },
                valueRange = LeftBehindUiState.MIN_EXIT_RADIUS_METERS..LeftBehindUiState.MAX_EXIT_RADIUS_METERS,
                snapPoints = listOf(120f, 135f, 150f),
                startLabel = "120 m",
                endLabel = "150 m",
                independent = true,
                description = "Distance from the last known location before a 15-second BLE verification scan runs."
            )

            // 2. Missing BeaconStore Keys Banner
            if (!uiState.hasBeaconKeys) {
                Surface(
                    shape = RoundedCornerShape(cardRadius),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "Find My Keys Required",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Text(
                            text = "No BeaconStore keys imported yet. Detecting closed cases and individual earbuds reliably requires imported Find My keys. False alerts are blocked until keys are imported.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            // 3. Permissions (compact when all granted, actionable when missing)
            val missingAnyPerm = !hasScan || !hasNotif || !hasFineLoc || !hasBgLoc
            if (missingAnyPerm || debugMode) {
                Surface(
                    shape = RoundedCornerShape(cardRadius),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Permissions",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )

                        PermissionRow(
                            title = "Bluetooth Scan",
                            subtitle = "Runs a one-shot 15s BLE verification scan on exit",
                            granted = hasScan,
                            onRequest = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    scanLauncher.launch(Manifest.permission.BLUETOOTH_SCAN)
                                } else {
                                    fineLocLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                                }
                            }
                        )

                        PermissionRow(
                            title = "Notifications",
                            subtitle = "Shows high-priority left-behind alerts with quick actions",
                            granted = hasNotif,
                            onRequest = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }
                        )

                        PermissionRow(
                            title = "Precise Location",
                            subtitle = "Tracks the last-seen anchor, exit distance, and Safe Zones",
                            granted = hasFineLoc,
                            onRequest = {
                                fineLocLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                            }
                        )

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            PermissionRow(
                                title = "Background Location",
                                subtitle = if (hasFineLoc) {
                                    "Detects leaving AirPods behind while the screen is locked"
                                } else {
                                    "Grant Precise Location first"
                                },
                                granted = hasBgLoc,
                                enabled = hasFineLoc,
                                onRequest = { showBgRationale = true }
                            )
                        }

                        permissionMessage?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        if (missingAnyPerm) {
                            StyledButton(
                                onClick = ::openAppSettings,
                                backdrop = rememberLayerBackdrop(),
                                materialButtonStyle = MaterialButtonStyle.Outlined,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Open App Settings")
                            }
                        }
                    }
                }
            }

            // 4. Safe Zones
            Surface(
                shape = RoundedCornerShape(cardRadius),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Safe Zones",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Left-behind notifications are muted while at these places or connected to their saved Wi-Fi network.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    StyledButton(
                        onClick = {
                            safeZoneMessage = null
                            showAddSafeZoneDialog = true
                        },
                        backdrop = rememberLayerBackdrop(),
                        surfaceColor = MaterialTheme.colorScheme.primary,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Add Current Location",
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    safeZoneMessage?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    if (uiState.safeZones.isEmpty()) {
                        Text(
                            text = "No Safe Zones saved yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        uiState.safeZones.forEach { zone ->
                            SafeZoneCard(
                                zone = zone,
                                isGlass = isGlass,
                                onRadiusChange = { monitor.updateSafeZoneRadius(zone.id, it) },
                                onRadiusFinished = { },
                                onDelete = {
                                    monitor.removeSafeZone(zone.id)
                                }
                            )
                        }
                    }
                }
            }

            // 5. Debug & Test Section (ONLY visible when LibrePods Debug Mode is enabled)
            if (debugMode) {
                Surface(
                    shape = RoundedCornerShape(cardRadius),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { debugExpanded = !debugExpanded },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Debug & Test",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = if (debugExpanded) "▲ Collapse" else "▼ Expand",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        AnimatedVisibility(visible = debugExpanded) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                val anchor = uiState.lastSeenAnchor
                                val timeFmt = remember { SimpleDateFormat("dd.MM. HH:mm:ss", Locale.US) }

                                DebugLine(
                                    label = "Trigger Status",
                                    value = buildString {
                                        append(uiState.triggerStatus.label)
                                        uiState.lastDistanceMeters?.let { append(" (Distance: ${it.roundToInt()} m)") }
                                    }
                                )
                                DebugLine(
                                    label = "BeaconStore Keys",
                                    value = if (uiState.hasBeaconKeys) {
                                        uiState.availableBeaconKinds.joinToString(", ") { it.label }
                                    } else {
                                        "None imported"
                                    }
                                )
                                DebugLine(
                                    label = "Last-Seen Anchor",
                                    value = if (anchor == null) {
                                        "No anchor yet"
                                    } else {
                                        buildString {
                                            append(timeFmt.format(Date(anchor.timestampMs)))
                                            append(" · ${anchor.source}\n")
                                            anchor.location?.let {
                                                append("%.5f, %.5f (±%.0f m)".format(Locale.US, it.latitude, it.longitude, it.accuracyMeters))
                                            } ?: append("No GPS fix")
                                            anchor.wifiSsid?.let { append("\nWi-Fi: $it") }
                                            append("\nBuds out of case: L=${anchor.budState.leftOutOfCase}, R=${anchor.budState.rightOutOfCase}")
                                        }
                                    }
                                )
                                DebugLine(
                                    label = "Safe Zone Status",
                                    value = uiState.matchingSafeZoneName?.let { "Inside \"$it\"" }
                                        ?: "Outside all Safe Zones"
                                )
                                DebugLine(
                                    label = "Anti-Spam Flag",
                                    value = if (uiState.notifiedForCurrentSeparation) "Active (already notified)" else "Ready"
                                )

                                uiState.lastScanOutcome?.let { outcome ->
                                    DebugLine(
                                        label = "Last 15s Scan (${timeFmt.format(Date(outcome.timestampMs))})",
                                        value = buildString {
                                            append(outcome.summary)
                                            if (outcome.matchedDetails.isNotEmpty()) {
                                                append("\nMatches:\n")
                                                outcome.matchedDetails.forEach { (k, v) ->
                                                    append("• ${k.label}: $v\n")
                                                }
                                            }
                                        }.trimEnd()
                                    )
                                }

                                StyledButton(
                                    onClick = { monitor.simulateExitTriggerNow() },
                                    enabled = !uiState.isScanningNow,
                                    backdrop = rememberLayerBackdrop(),
                                    materialButtonStyle = MaterialButtonStyle.Filled,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        if (uiState.isScanningNow) {
                                            "15s verification scan running… (${uiState.scanSecondsRemaining}s)"
                                        } else {
                                            "Simulate Exit Trigger (15s Scan)"
                                        }
                                    )
                                }

                                if (uiState.notifiedForCurrentSeparation) {
                                    StyledButton(
                                        onClick = { monitor.resetAntiSpamForTest() },
                                        backdrop = rememberLayerBackdrop(),
                                        materialButtonStyle = MaterialButtonStyle.Outlined,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("Reset Anti-Spam Flag")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(bottomPadding + 16.dp))
        }
    }

    if (showBgRationale) {
        AlertDialog(
            onDismissRequest = { showBgRationale = false },
            title = { Text("Background Location") },
            text = {
                Text(
                    "To detect when you move more than ${uiState.exitRadiusMeters.roundToInt()} m away " +
                        "from your AirPods without continuous BLE scanning, LibrePods needs location " +
                        "access set to \"Allow all the time\". Location data stays on your device."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showBgRationale = false
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            bgLocLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                        }
                    }
                ) {
                    Text("Continue")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBgRationale = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showAddSafeZoneDialog) {
        AddSafeZoneDialog(
            onDismiss = { showAddSafeZoneDialog = false },
            onConfirm = { name, radius, includeWifi ->
                showAddSafeZoneDialog = false
                scope.launch {
                    val result = monitor.addCurrentLocationAsSafeZone(name, radius, includeWifi)
                    safeZoneMessage = result.fold(
                        onSuccess = {
                            "Safe Zone \"${it.name}\" saved (${it.radiusMeters.roundToInt()} m)."
                        },
                        onFailure = { "Could not get current location: ${it.message}" }
                    )
                }
            }
        )
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    enabled: Boolean = true,
    onRequest: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = (if (granted) "✓ " else "○ ") + title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (granted) FontWeight.Normal else FontWeight.Medium,
                color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!granted) {
            StyledButton(
                onClick = onRequest,
                enabled = enabled,
                backdrop = rememberLayerBackdrop(),
                materialButtonStyle = MaterialButtonStyle.Tonal
            ) {
                Text("Allow")
            }
        }
    }
}

@Composable
private fun SafeZoneCard(
    zone: SafeZone,
    isGlass: Boolean,
    onRadiusChange: (Float) -> Unit,
    onRadiusFinished: () -> Unit,
    onDelete: () -> Unit
) {
    var localRadius by remember(zone.id, zone.radiusMeters) { mutableFloatStateOf(zone.radiusMeters) }

    Surface(
        shape = RoundedCornerShape(if (isGlass) 20.dp else 14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = zone.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = buildString {
                            append("%.5f, %.5f · %d m".format(Locale.US, zone.latitude, zone.longitude, localRadius.roundToInt()))
                            zone.wifiSsid?.let { append(" · Wi-Fi: $it") }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onDelete) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            }
            Slider(
                value = localRadius,
                onValueChange = {
                    localRadius = it
                    onRadiusChange(it)
                },
                onValueChangeFinished = onRadiusFinished,
                valueRange = 50f..500f,
                steps = 8
            )
        }
    }
}

@Composable
private fun AddSafeZoneDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, radiusMeters: Float, includeWifi: Boolean) -> Unit
) {
    var name by remember { mutableStateOf("Home") }
    var radius by remember { mutableFloatStateOf(150f) }
    var includeWifi by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add Safe Zone") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name (e.g. Home, Office)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Column {
                    Text("Radius: ${radius.roundToInt()} m", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = radius,
                        onValueChange = { radius = it },
                        valueRange = 50f..500f,
                        steps = 8
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Include current Wi-Fi", style = MaterialTheme.typography.bodyMedium)
                    StyledSwitch(
                        checked = includeWifi,
                        onCheckedChange = { includeWifi = it },
                        backgroundColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name, radius, includeWifi) }) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun DebugLine(label: String, value: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall
        )
    }
}
