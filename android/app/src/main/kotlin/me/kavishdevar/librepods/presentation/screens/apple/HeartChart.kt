package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.core.data.heartrate.HeartComparison
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong

@Composable
internal fun HeartChart(air: Map<Long, Int>, wrist: Map<Long, Int>) {
    val first = air.keys.first()
    val last = air.keys.last()
    val span = (last - first).coerceAtLeast(1)
    val summary = remember(air, wrist) { HeartComparison.compare(air, wrist) }
    val range = remember(air, wrist) {
        val values = air.values + wrist.values
        val min = ((values.min() - 5).coerceAtLeast(0) / 10) * 10
        val max = ((values.max() + 14) / 10) * 10
        min..max
    }
    val date = remember { DateTimeFormatter.ofPattern("MMM d, yyyy").withZone(ZoneId.systemDefault()) }
    val time = remember { DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault()) }
    fun clock(second: Long) = time.format(Instant.ofEpochSecond(second))
    var selected by remember(first) { mutableStateOf<Long?>(null) }
    val cursor = (selected ?: last).coerceIn(first, last)
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val podColor = if (dark) Color(0xFF8AC4FF) else Color(0xFF004996)
    val fitColor = if (dark) Color(0xFFFFB377) else Color(0xFF963A00)
    val label = MaterialTheme.typography.labelMedium
    Text(date.format(Instant.ofEpochSecond(first)) + "   ·   " + clock(first) + " – " + clock(last),
        style = label)
    Text("AirPods   ${air[cursor] ?: "—"} bpm", color = podColor, style = MaterialTheme.typography.titleMedium)
    if (wrist.isNotEmpty()) {
        Text("Fitbit   ${wrist[cursor] ?: "—"} bpm", color = fitColor, style = MaterialTheme.typography.titleMedium)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.height(162.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Text(range.last.toString(), style = label)
            Text(((range.first + range.last) / 2).toString(), style = label)
            Text(range.first.toString(), style = label)
        }
        Canvas(Modifier.weight(1f).height(162.dp).padding(vertical = 9.dp)) {
            fun x(t: Long) = size.width * (t - first).toFloat() / span
            fun point(t: Long, bpm: Int) = Offset(x(t),
                size.height * (range.last - bpm).toFloat() / (range.last - range.first))
            for (line in 0..4) {
                val y = size.height * line / 4
                drawLine(colors.outlineVariant, Offset(0f,y), Offset(size.width,y), 1.dp.toPx())
            }
            fun trace(values: Map<Long, Int>, color: Color) {
                val path = Path()
                var previous: Long? = null
                var isolated: Offset? = null
                for ((t, bpm) in values) {
                    val p = point(t,bpm)
                    if (previous == null || t - previous > 1) {
                        isolated?.let { drawCircle(color, 1.7.dp.toPx(), it) }
                        path.moveTo(p.x, p.y)
                        isolated = p
                    } else {
                        path.lineTo(p.x, p.y)
                        isolated = null
                    }
                    previous = t
                }
                isolated?.let { drawCircle(color, 1.7.dp.toPx(), it) }
                drawPath(path, color, style = Stroke(width = 1.8.dp.toPx()))
                values[cursor]?.let { drawCircle(color, 4.dp.toPx(), point(cursor, it)) }
            }
            drawLine(colors.onSurfaceVariant, Offset(x(cursor),0f), Offset(x(cursor),size.height), 1.dp.toPx())
            trace(air,podColor)
            trace(wrist,fitColor)
        }
    }
    if (first != last) {
        val sliderState = remember(first, span) {
            SliderState(value = (cursor - first).toFloat(), trackRange = 0f..span.toFloat())
        }
        // Button jumps and incoming readings also change the selected time.
        SideEffect { sliderState.value = (cursor - first).toFloat() }
        Slider(state = sliderState,
            onValueChange = { selected = first + it.roundToLong() },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Inspect heart rate by second" })
    }
    Text(clock(cursor) + "   ·   AirPods range ${air.values.min()}–${air.values.max()} bpm", style = label)
    if (selected != null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { selected = cursor - 1 }, enabled = cursor > first) { Text("−1 s") }
            TextButton(onClick = { selected = null }) { Text("Latest point") }
            TextButton(onClick = { selected = cursor + 1 }, enabled = cursor < last) { Text("+1 s") }
        }
    }
    if (summary != null) {
        Text("Median absolute difference   ${summary.medianGap} bpm",
            style = MaterialTheme.typography.titleSmall)
        Text("Matched ${summary.matched} of ${air.size} AirPods seconds. AirPods lower on ${summary.lower}, higher on ${summary.higher}, equal on ${summary.matched - summary.lower - summary.higher}.",
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { selected = summary.biggestAt }) {
            Text("Largest gap   ${summary.biggestGap} bpm at ${clock(summary.biggestAt)}")
        }
    } else if (wrist.isNotEmpty()) {
        Text("No readings matched in the same second.", style = label)
    }
    Text("Times round to the nearest second. Blank spots have no reading.", style = MaterialTheme.typography.bodySmall)
}
