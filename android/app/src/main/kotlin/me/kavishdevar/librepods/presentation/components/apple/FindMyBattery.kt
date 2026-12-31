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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.findmy.CaseBatteryReading
import me.kavishdevar.librepods.findmy.CaseBatterySource
import me.kavishdevar.librepods.findmy.NearbyTargetKind
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.services.LibrePodsService

/** From this age on, a battery level is shown as last known instead of current. */
private const val BATTERY_STALE_MS = 60 * 60_000L

/**
 * Last known battery level per Find My component. Components without a known level are absent.
 *
 * The buds cannot report the level of a closed case, so for the case the newest exact reading is
 * used, including the ones the case broadcasts itself over Bluetooth.
 */
@Composable
internal fun rememberFindMyBatteries(): Map<NearbyTargetKind, Battery> {
    val context = LocalContext.current
    val keepAlive = remember(context) {
        (context.applicationContext as? LibrePodsApplication)?.ownerKeepAliveManager
    }
    // Collected so that a new case broadcast updates the screen.
    val keepAliveState = keepAlive?.state?.collectAsState()?.value
    val batteries by remember { airPodsBatteries() }.collectAsState(emptySet())

    return remember(batteries, keepAliveState) {
        fun reported(component: BatteryComponent) =
            batteries.firstOrNull { it.component == component && it.level in 1..100 }

        buildMap {
            newestCaseBattery(reported(BatteryComponent.CASE), keepAlive?.bestExactCaseBattery())
                ?.let { put(NearbyTargetKind.CASE, it) }
            reported(BatteryComponent.LEFT)?.let { put(NearbyTargetKind.LEFT_BUD, it) }
            reported(BatteryComponent.RIGHT)?.let { put(NearbyTargetKind.RIGHT_BUD, it) }
        }
    }
}

/** Batteries of the connected AirPods, or else of the AirPods that reported most recently. */
@OptIn(ExperimentalCoroutinesApi::class)
private fun airPodsBatteries(): Flow<Set<Battery>> {
    val devices = LibrePodsService.instance?.devices ?: return flowOf(emptySet())
    return devices.flatMapLatest { known ->
        val airPods = known.values.filterIsInstance<AppleDevice>()
        if (airPods.isEmpty()) return@flatMapLatest flowOf(emptySet())
        combine(
            airPods.map { device ->
                combine(device.state, device.connectionState) { state, connection ->
                    state.battery to (connection == ConnectionState.CONNECTED)
                }
            }
        ) { all ->
            all.filter { (battery, _) -> battery.any { it.level > 0 } }
                .maxWithOrNull(
                    compareBy({ (_, connected) -> connected }, { (battery, _) -> battery.maxOf { it.timestamp } })
                )
                ?.first
                .orEmpty()
        }
    }.distinctUntilChanged()
}

private fun newestCaseBattery(reported: Battery?, broadcast: CaseBatteryReading?): Battery? {
    val percent = broadcast?.percent?.takeIf { it in 1..100 } ?: return reported
    val reportedIsNewer = reported != null &&
        reported.status != BatteryStatus.DISCONNECTED &&
        reported.timestamp >= broadcast.timestampMs
    if (reportedIsNewer) return reported
    return Battery(
        component = BatteryComponent.CASE,
        level = percent,
        status = broadcast.chargingStatus,
        source = if (broadcast.source == CaseBatterySource.AAP) BatterySource.AACP else BatterySource.CASE_ADVERT,
        timestamp = broadcast.timestampMs
    )
}

/** Compact battery level. Old levels are dimmed and show their age. */
@Composable
internal fun FindMyBatteryBadge(battery: Battery, modifier: Modifier = Modifier) {
    val stale = System.currentTimeMillis() - battery.timestamp >= BATTERY_STALE_MS
    val lastKnown = stale || battery.status == BatteryStatus.DISCONNECTED
    val charging = !lastKnown && (
        battery.status == BatteryStatus.CHARGING || battery.status == BatteryStatus.OPTIMIZED_CHARGING
    )
    val color = if (battery.level > 25) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
    val label = stringResource(R.string.battery)

    Row(
        modifier = modifier.alpha(if (lastKnown) 0.6f else 1f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier.semantics { contentDescription = label },
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator(
                progress = { battery.level / 100f },
                modifier = Modifier.size(20.dp),
                color = color,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                strokeWidth = 3.dp,
                gapSize = 0.dp
            )
            if (charging) {
                Icon(
                    imageVector = LocalIcons.current.Bolt,
                    contentDescription = null,
                    tint = color,
                    modifier = Modifier.size(10.dp)
                )
            }
        }
        Column {
            Text(
                text = "${battery.level}%",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (stale) {
                Text(
                    text = formatRelativeAge(battery.timestamp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
