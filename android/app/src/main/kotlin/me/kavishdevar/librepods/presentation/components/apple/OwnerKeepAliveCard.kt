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

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.findmy.CaseBatteryReading
import me.kavishdevar.librepods.findmy.CaseBatterySource
import me.kavishdevar.librepods.findmy.CaseBeaconMode
import me.kavishdevar.librepods.findmy.OwnerKeepAliveState
import me.kavishdevar.librepods.findmy.OwnerPingTrigger
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle
import me.kavishdevar.librepods.presentation.design.LocalDesign
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun DebugCaseModeButton() {
    if (!LocalDebugMode.current) return
    val manager = (LocalContext.current.applicationContext as? LibrePodsApplication)
        ?.ownerKeepAliveManager ?: return
    val scope = rememberCoroutineScope()
    val entries = remember { androidx.compose.runtime.mutableStateListOf<String>() }
    val clock = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val context = LocalContext.current
    fun record(message: String) {
        entries.add(0, clock.format(Date()) + "  " + message)
        if (entries.size > 12) entries.removeAt(entries.lastIndex)
    }
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<CaseBeaconMode?>(null) }
    var checkedAt by remember { mutableStateOf("") }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        StyledButton(
            enabled = !checking,
            onClick = {
                checking = true
                result = null
                entries.clear()
                scope.launch {
                    try {
                        result = manager.checkCaseMode(::record)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: SecurityException) {
                        record(context.getString(R.string.mode_log_perm))
                    } catch (_: Exception) {
                        record(context.getString(R.string.mode_log_error))
                    } finally {
                        checkedAt = clock.format(Date())
                        checking = false
                    }
                }
            },
            backdrop = rememberLayerBackdrop(),
            materialButtonStyle = MaterialButtonStyle.Tonal,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(if (checking) R.string.case_mode_checking else R.string.case_mode_check))
        }
        if (entries.isNotEmpty()) {
            Text(stringResource(R.string.mode_log_title), style = MaterialTheme.typography.labelLarge)
            Text(
                text = entries.joinToString("\n"),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        result?.let { mode ->
            val label = when (mode) {
                CaseBeaconMode.NEARBY -> "Near Owner (Nearby)"
                CaseBeaconMode.SEPARATED -> "Separated"
                CaseBeaconMode.UNKNOWN -> stringResource(R.string.case_mode_unconfirmed)
            }
            Text("$checkedAt - $label", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/**
 * Normal LibrePods settings & status section for **Owner Keep-Alive** and **BLE Case Battery**
 * (Phase 1 – works in both Liquid Glass `DesignSystem.Apple` and Material 3).
 *
 * Includes a collapsible Debug & GATT Service/Characteristic Dump panel for live verification
 * on a real AirPods Charging Case.
 */
@Composable
fun OwnerKeepAliveSection(
    modifier: Modifier = Modifier,
    showSectionTitle: Boolean = true
) {
    val context = LocalContext.current
    val design = LocalDesign.current
    val isGlass = design.system == DesignSystem.Apple
    val cardRadius = if (isGlass) 28.dp else 20.dp

    val manager = remember(context) {
        (context.applicationContext as? LibrePodsApplication)?.ownerKeepAliveManager
    } ?: return

    val state by manager.state.collectAsState()
    var showDebug by remember { mutableStateOf(false) }
    var nowTickMs by remember { mutableStateOf(System.currentTimeMillis()) }

    LaunchedEffect(Unit) {
        manager.refreshPrerequisites()
        while (true) {
            delay(30_000L)
            nowTickMs = System.currentTimeMillis()
        }
    }

    val prereqsOk = state.bluetoothEnabled &&
        state.hasPermissions &&
        state.hasBeaconKeys &&
        state.ownerBridgeArmed

    val toggleDesc = when {
        state.isBusy -> state.phaseMessage ?: "Running Owner Keep-Alive…"
        !state.bluetoothEnabled -> "Turn on Bluetooth to keep the Charging Case in Nearby mode."
        !state.hasPermissions -> "Bluetooth Scan/Connect permissions are required."
        !state.hasBeaconKeys -> "Import Find My keys to enable Owner Keep-Alive."
        !state.ownerBridgeArmed -> stringResource(R.string.owner_bridge_unavailable)
        state.enabled -> buildString {
            append("Keeps the Case in Nearby mode every ${state.intervalMinutes} min")
            if (state.lastPingTimestampMs > 0L) {
                append(" · Last ping: ${formatRelativeAge(state.lastPingTimestampMs, nowTickMs)}")
            }
        }
        else -> "Periodically pings the Charging Case to prevent Separated alerts and refresh Case battery."
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Live / Persisted Case Battery Summary Card (especially useful when Buds are out or disconnected)
        CaseBleBatterySummaryBanner(
            reading = state.effectiveCaseBattery,
            beaconMode = state.beaconMode,
            nowMs = nowTickMs,
            cardRadius = cardRadius
        )

        // 2. Owner Keep-Alive Main Toggle
        StyledList(
            title = if (showSectionTitle) "Owner Keep-Alive" else null,
            key = Triple(state.enabled, state.isBusy, toggleDesc),
            surfaceColor = Color.Transparent
        ) {
            styledToggle(
                label = "Owner Keep-Alive",
                description = toggleDesc,
                checked = state.enabled,
                enabled = prereqsOk,
                onCheckedChange = { on ->
                    manager.setEnabled(on)
                }
            )
        }

        // 3. Interval Picker + Manual Ping Button
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(cardRadius),
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Keep-Alive Interval",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (state.enabled) {
                            "${state.intervalMinutes} min" +
                                if (state.backoffMultiplier > 1) " (backoff ${state.backoffMultiplier}x)" else ""
                        } else {
                            "Off"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OwnerKeepAliveState.INTERVAL_OPTIONS_MINUTES.forEach { mins ->
                        FilterChip(
                            selected = state.enabled && state.intervalMinutes == mins,
                            onClick = {
                                if (!state.enabled) manager.setEnabled(true)
                                manager.setIntervalMinutes(mins)
                            },
                            enabled = prereqsOk,
                            label = {
                                Text(
                                    text = "${mins}m",
                                    style = MaterialTheme.typography.labelMedium
                                )
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                StyledButton(
                    onClick = { manager.triggerOwnerPing(OwnerPingTrigger.MANUAL) },
                    enabled = prereqsOk && !state.isBusy,
                    backdrop = rememberLayerBackdrop(),
                    materialButtonStyle = MaterialButtonStyle.Tonal,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (state.isBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp
                            )
                        }
                        Text(
                            text = if (state.isBusy) {
                                state.phaseMessage ?: "Refreshing Case…"
                            } else {
                                "Refresh Case Battery & Owner Ping Now"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (!state.isBusy && state.lastPingTimestampMs > 0L && state.lastPingSuccess == null) {
                    Text(
                        text = stringResource(R.string.mode_ping_sent),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                state.lastError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

        // 4. Collapsible Debug & GATT Service/Characteristic Dump Section
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(cardRadius),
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
                    Text(
                        text = "Owner Keep-Alive Debug & GATT Dump",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "${state.beaconMode.label}  ${if (showDebug) "▲" else "▼"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (state.beaconMode == CaseBeaconMode.SEPARATED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                    )
                }

                if (showDebug) {
                    Spacer(modifier = Modifier.height(10.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    Spacer(modifier = Modifier.height(8.dp))

                    val pingTsLabel = if (state.lastPingTimestampMs > 0L) {
                        "${formatClockTime(state.lastPingTimestampMs)} (${formatRelativeAge(state.lastPingTimestampMs, nowTickMs)})"
                    } else {
                        "Never"
                    }
                    val pingResultLabel = when (state.lastPingSuccess) {
                        true -> "OK"
                        false -> "Failed"
                        null -> if (state.lastPingTimestampMs > 0L) stringResource(R.string.mode_ping_sent) else "-"
                    }

                    KeepAliveDebugRow("Last Owner Ping", "$pingTsLabel · $pingResultLabel")
                    KeepAliveDebugRow("Trigger", state.lastPingTrigger.label)
                    KeepAliveDebugRow("Beacon Mode", state.beaconMode.label)
                    KeepAliveDebugRow("Target MAC", state.lastTargetMac ?: "–")
                    KeepAliveDebugRow("Battery Source", state.effectiveCaseBattery.source.label)
                    KeepAliveDebugRow("Battery Raw Hex", state.effectiveCaseBattery.rawHex)
                    KeepAliveDebugRow("4F860002 TX/RX", state.lastKeepAliveTxRx)
                    if (state.nextScheduledPingMs > 0L && state.enabled) {
                        KeepAliveDebugRow("Next Periodic Ping", formatClockTime(state.nextScheduledPingMs))
                    }

                    if (state.gattServiceDump.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Last Owner Connect GATT Dump",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                                .padding(8.dp)
                        ) {
                            Text(
                                text = state.gattServiceDump.joinToString("\n"),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    lineHeight = 14.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (state.debugLogs.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Recent Logs",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                                .padding(8.dp)
                        ) {
                            Text(
                                text = state.debugLogs.takeLast(12).joinToString("\n"),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    lineHeight = 14.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CaseBleBatterySummaryBanner(
    reading: CaseBatteryReading,
    beaconMode: CaseBeaconMode,
    nowMs: Long,
    cardRadius: androidx.compose.ui.unit.Dp
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(cardRadius),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Charging Case Battery",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(2.dp))
                val meta = when {
                    reading.isExact -> buildString {
                        append("Case · ${reading.source.shortBadge}")
                        if (reading.chargingStatus == BatteryStatus.CHARGING ||
                            reading.chargingStatus == BatteryStatus.OPTIMIZED_CHARGING
                        ) {
                            append(" · Charging")
                        }
                        if (reading.timestampMs > 0L) {
                            append(" · ${formatRelativeAge(reading.timestampMs, nowMs)}")
                        }
                    }
                    reading.coarseLevel != null -> buildString {
                        append("Case · Beacon 0x12 (est.)")
                        if (reading.timestampMs > 0L) {
                            append(" · ${formatRelativeAge(reading.timestampMs, nowMs)}")
                        }
                    }
                    else -> "No Case battery reading yet"
                }
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Column(horizontalAlignment = Alignment.End) {
                val valueText = when {
                    reading.isExact -> "${reading.percent}%"
                    reading.coarseLevel != null -> "~${reading.coarseLevel.label}"
                    else -> "–"
                }
                val accentColor = when {
                    reading.isExact && (reading.percent ?: 100) <= 20 -> MaterialTheme.colorScheme.error
                    reading.coarseLevel?.name in setOf("LOW", "CRITICAL") -> MaterialTheme.colorScheme.error
                    reading.isAvailable -> Color(0xFF34C759)
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    text = valueText,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = accentColor
                )
                if (beaconMode != CaseBeaconMode.UNKNOWN) {
                    Text(
                        text = beaconMode.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (beaconMode == CaseBeaconMode.SEPARATED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun KeepAliveDebugRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 8.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

internal fun formatRelativeAge(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (timestampMs <= 0L) return "–"
    val diffSec = ((nowMs - timestampMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "just now"
        diffSec < 3600L -> "${diffSec / 60L}m ago"
        diffSec < 86_400L -> "${diffSec / 3600L}h ago"
        else -> "${diffSec / 86_400L}d ago"
    }
}

private fun formatClockTime(timestampMs: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMs))
