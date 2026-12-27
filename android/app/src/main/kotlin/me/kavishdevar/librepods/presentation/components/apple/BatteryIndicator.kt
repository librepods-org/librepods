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


import android.content.res.Configuration
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.visible
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.data.app.ColorStyle
import me.kavishdevar.librepods.data.app.Design
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.design.LocalDesign
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.presentation.icons.richText
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import me.kavishdevar.librepods.presentation.utils.rememberRelativeTime
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

@Composable
fun BatteryIndicator(
    battery: Battery,
    showLabel: Boolean = true,
    surfaceColor: Color = Color.Unspecified,
    showIcon: Boolean = true
) {
    val design = LocalDesign.current
    val isDarkTheme = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val batteryFillColor = if (battery.status != BatteryStatus.DISCONNECTED) {
        if (battery.level > 25) if (isDarkTheme) Color(0xFF2ED158) else Color(0xFF35C759)
            else if (isDarkTheme) Color(0xFFFC4244) else Color(0xFFfe373C)
        }
        else MaterialTheme.colorScheme.surfaceContainerHighest

    val charging = battery.status == BatteryStatus.CHARGING || battery.status == BatteryStatus.OPTIMIZED_CHARGING
    val scaleAnim = remember { Animatable(if (charging) 1f else 0f) }

    LaunchedEffect(charging) {
        scaleAnim.animateTo(
            targetValue = if (charging) 1f else 0f,
            animationSpec = tween(durationMillis = 250)
        )
    }

    Column(
        modifier = Modifier
            .background(if (surfaceColor.isSpecified) surfaceColor else if (design.colorStyle == ColorStyle.Custom) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainer) // just for haze to work
            .padding(4.dp)
            .visible(battery.level in 0..100),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier.padding(bottom = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            if (LocalDebugMode.current ){
                Text(
                    text = "${battery.source} ${rememberRelativeTime(battery.timestamp)}",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp),
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
            val strokeWidthPx = with(LocalDensity.current) { 4.dp.toPx() }
            val gapFromCenterPx = with(LocalDensity.current) { 8.sp.toPx() }

            val trackColor = MaterialTheme.colorScheme.surfaceContainerLow
            val optimizedLimit = 0.8f
            val progress = battery.level / 100f

            Canvas(modifier = Modifier.size(34.dp)) {
                val startAngle = -90f
                val stroke = Stroke(width = strokeWidthPx, cap = StrokeCap.Round)
                val inset = strokeWidthPx / 2
                Rect(
                    left = inset,
                    top = inset,
                    right = size.width - inset,
                    bottom = size.height - inset
                )
                val radius = size.minDimension / 2

                if (battery.status == BatteryStatus.OPTIMIZED_CHARGING) {
                    drawArc(
                        color = trackColor,
                        startAngle = startAngle,
                        sweepAngle = 360f * optimizedLimit,
                        useCenter = false,
                        style = stroke
                    )

                    val sweep = 360f * min(progress, optimizedLimit)
                    drawArc(
                        color = batteryFillColor,
                        startAngle = startAngle,
                        sweepAngle = sweep,
                        useCenter = false,
                        style = stroke
                    )

                    val angleDeg = startAngle + 360f * optimizedLimit
                    val angleRad = Math.toRadians(angleDeg.toDouble())

                    val arcRadius = radius - strokeWidthPx

                    val outerX = center.x + arcRadius * cos(angleRad).toFloat()
                    val outerY = center.y + arcRadius * sin(angleRad).toFloat()

                    val dirX = center.x - outerX
                    val dirY = center.y - outerY
                    val length = sqrt(dirX * dirX + dirY * dirY)

                    val normX = dirX / length
                    val normY = dirY / length

                    val startX = outerX - normX * strokeWidthPx / 2
                    val startY = outerY - normY * strokeWidthPx / 2

                    val endX = center.x - normX * gapFromCenterPx
                    val endY = center.y - normY * gapFromCenterPx

                    drawLine(
                        color = if (battery.level >= 80) batteryFillColor else trackColor,
                        start = Offset(startX, startY),
                        end = Offset(endX, endY),
                        strokeWidth = strokeWidthPx,
                        cap = StrokeCap.Round
                    )
                } else {
                    drawArc(
                        color = trackColor,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        style = stroke
                    )

                    drawArc(
                        color = batteryFillColor,
                        startAngle = startAngle,
                        sweepAngle = 360f * progress,
                        useCenter = false,
                        style = stroke
                    )
                }
            }

            Icon(
                imageVector = LocalIcons.current.Bolt,
                contentDescription = null,
                tint = batteryFillColor,
                modifier = Modifier
                    .size(14.dp)
                    .scale(scaleAnim.value)
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        if (showLabel) {
            Row {
                val color = MaterialTheme.colorScheme.onSurface.copy(if (battery.status == BatteryStatus.DISCONNECTED) 0.3f else 1f)
                val colorHex = String.format(
                    "%08X",
                    color.toArgb()
                )

                val imageVectorName = if (showIcon) when (battery.component) {
                    BatteryComponent.LEFT -> "LeftCircleFill"
                    BatteryComponent.RIGHT -> "RightCircleFill"
                    BatteryComponent.CASE -> "AirPodsPro3CaseFill"
                    BatteryComponent.HEADSET -> "AirPodsMax"
                } else null

                val richText = if (imageVectorName != null) {
                    richText("\\icon{$imageVectorName,#${colorHex}} ${battery.level}%")
                } else {
                    richText("${battery.level}%")
                }

                Text(
                    text = richText.text,
                    inlineContent = richText.inlineContent,
                    style = MaterialTheme.typography.labelMedium,
                    color = color,
                )
            }
        }
    }
}

@Preview(uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
fun BatteryIndicatorPreview() {
    LibrePodsTheme(
        design = Design(
            system = DesignSystem.Material,
        )
    ) {
        BatteryIndicator(
            battery = Battery(
                component = BatteryComponent.LEFT,
                level = 85,
                status = BatteryStatus.CHARGING,
                source = BatterySource.AACP,
                timestamp = System.currentTimeMillis()
            ),
        )
    }
}
