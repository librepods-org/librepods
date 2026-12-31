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

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.data.app.Design
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.findmy.CaseBatterySource
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import kotlin.math.absoluteValue
import me.kavishdevar.librepods.core.R as coreR

@Composable
fun BatteryView(
    batteryList: Set<Battery>,
    @DrawableRes primaryImageRes: Int,
    @DrawableRes caseImageRes: Int?,
    surfaceColor: Color = Color.Unspecified
) {
    Row(
        modifier = Modifier
            .widthIn(max = 350.dp)
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val headsetBattery = batteryList.find { it.component == BatteryComponent.HEADSET }
        if (headsetBattery != null) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Image(
                    bitmap = ImageBitmap.imageResource(primaryImageRes),
                    contentDescription = "Headset",
                    modifier = Modifier.fillMaxWidth()
                )

                BatteryIndicator(
                    battery = headsetBattery,
                    surfaceColor = surfaceColor,
                    showIcon = false
                )
            }
        } else {
            val left = batteryList.find { it.component == BatteryComponent.LEFT }
            val right = batteryList.find { it.component == BatteryComponent.RIGHT }
            val case = batteryList.find { it.component == BatteryComponent.CASE }

            val singleDisplayed = remember { mutableStateOf(false) }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        bitmap = ImageBitmap.imageResource(primaryImageRes),
                        contentDescription = stringResource(R.string.buds),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    if (
                        left != null && right != null &&
                        left.status == right.status &&
                        (left.level - right.level).absoluteValue < 3 &&
                        !LocalDebugMode.current
                    ) {
                        BatteryIndicator(
                            battery = left,
                            surfaceColor = surfaceColor,
                            showIcon = false
                        )
                        singleDisplayed.value = true
                    } else {
                        singleDisplayed.value = false

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center
                        ) {
                            if (left != null && left.level > 0) {
                                BatteryIndicator(
                                    battery = left,
                                    surfaceColor = surfaceColor
                                )
                            }

                            if (left != null && left.level > 0 && right != null && right.level > 0) {
                                Spacer(modifier = Modifier.width(16.dp))
                            }

                            if (right != null && right.level > 0) {
                                BatteryIndicator(
                                    battery = right,
                                    surfaceColor = surfaceColor
                                )
                            }
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        bitmap = ImageBitmap.imageResource(caseImageRes?: coreR.drawable.img_airpods_pro_3_case),
                        contentDescription = stringResource(R.string.case_alt),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                val context = LocalContext.current
                val debugMode = LocalDebugMode.current
                val keepAliveManager = remember(context) {
                    (context.applicationContext as? LibrePodsApplication)?.ownerKeepAliveManager
                }
                val keepAliveState = keepAliveManager?.state?.collectAsState()?.value
                val liveCaseValid = case != null &&
                    case.level in 1..100 &&
                    case.status != BatteryStatus.DISCONNECTED
                val bestExact = keepAliveState?.let { keepAliveManager.bestExactCaseBattery() }
                val coarseFallback = keepAliveState?.beaconCoarseBattery?.takeIf { it.coarseLevel != null }

                when {
                    liveCaseValid && (bestExact == null || (case!!.timestamp >= bestExact.timestampMs && case.source == BatterySource.AACP && keepAliveState?.isUsingBleFallback != true)) -> {
                        BatteryIndicator(
                            battery = case!!,
                            surfaceColor = surfaceColor,
                            showIcon = !singleDisplayed.value
                        )
                        if (debugMode) {
                            val badge = if (case.source == BatterySource.CASE_ADVERT) "BLE" else "AAP"
                            Text(
                                text = "$badge · ${formatRelativeAge(case.timestamp)}",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    bestExact != null && bestExact.isExact -> {
                        val safeStatus = if (bestExact.chargingStatus == BatteryStatus.DISCONNECTED) {
                            BatteryStatus.NOT_CHARGING
                        } else {
                            bestExact.chargingStatus
                        }
                        val synthetic = Battery(
                            component = BatteryComponent.CASE,
                            level = bestExact.percent!!,
                            status = safeStatus,
                            source = if (bestExact.source == CaseBatterySource.AAP) {
                                BatterySource.AACP
                            } else {
                                BatterySource.CASE_ADVERT
                            },
                            timestamp = bestExact.timestampMs
                        )
                        BatteryIndicator(
                            battery = synthetic,
                            surfaceColor = surfaceColor,
                            showIcon = !singleDisplayed.value
                        )
                        if (debugMode) {
                            Text(
                                text = "${bestExact.source.shortBadge} · ${formatRelativeAge(bestExact.timestampMs)}",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    case != null && case.level in 1..100 -> {
                        val activeCase = if (case.status == BatteryStatus.DISCONNECTED) {
                            case.copy(status = BatteryStatus.NOT_CHARGING)
                        } else {
                            case
                        }
                        BatteryIndicator(
                            battery = activeCase,
                            surfaceColor = surfaceColor,
                            showIcon = !singleDisplayed.value
                        )
                        if (debugMode) {
                            val badge = if (case.source == BatterySource.CASE_ADVERT) "BLE" else "AAP"
                            Text(
                                text = "$badge · ${formatRelativeAge(case.timestamp)}",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    coarseFallback != null && coarseFallback.coarseLevel != null -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "~${coarseFallback.coarseLevel.label}",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (debugMode) {
                                Text(
                                    text = "Beacon 0x12 · ${formatRelativeAge(coarseFallback.timestampMs)}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    case != null -> {
                        BatteryIndicator(
                            battery = case,
                            surfaceColor = surfaceColor,
                            showIcon = !singleDisplayed.value
                        )
                    }
                }
            }
        }
    }
}


@Preview
@Composable
fun BatteryViewPreview() {
    val fakeBattery = setOf(
        Battery(BatteryComponent.LEFT, 85, BatteryStatus.CHARGING, BatterySource.AACP, System.currentTimeMillis()),
        Battery(BatteryComponent.RIGHT, 40, BatteryStatus.OPTIMIZED_CHARGING, BatterySource.AACP, System.currentTimeMillis()),
        Battery(BatteryComponent.CASE, 60, BatteryStatus.NOT_CHARGING, BatterySource.AACP, System.currentTimeMillis())
    )

    LibrePodsTheme(
        design = Design(
            system = DesignSystem.Apple,
        )
    ) {
        Box(
            modifier = Modifier
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(16.dp)
        ) {
            BatteryView(
                batteryList = fakeBattery,
                primaryImageRes = coreR.drawable.img_airpods_pro_2_buds,
                caseImageRes = coreR.drawable.img_airpods_pro_2_case
            )
        }
    }
}

@Preview
@Composable
fun BatteryViewHeadsetPreview() {
    LibrePodsTheme(
        design = Design(
            system = DesignSystem.Apple
        )
    ) {
        val fakeBatteryHeadset = setOf(
            Battery(BatteryComponent.HEADSET, 50, BatteryStatus.CHARGING, BatterySource.AACP, System.currentTimeMillis()),
        )

        Box(
            modifier = Modifier
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(16.dp)
        ) {
            BatteryView(
                batteryList = fakeBatteryHeadset,
                primaryImageRes = coreR.drawable.img_airpods_max_2_black,
                caseImageRes = coreR.drawable.img_airpods_pro_2_case
            )
        }
    }
}
