package me.kavishdevar.librepods.presentation.screens.apple

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.services.Workouts

@Composable
internal fun WorkoutPanel(address: String, measuring: Boolean) {
    val session by Workouts.state.collectAsStateWithLifecycle()
    val data = session?.takeIf { it.address == address }
    if (data == null || data.ended) {
        TextButton(enabled = measuring && session?.ended != false, onClick = { Workouts.start(address) }) {
            Text(stringResource(if (measuring) R.string.training_start else R.string.training_hint))
        }
    }
    if (data == null) return
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(data.since) {
        while (data.since != null) {
            now = SystemClock.elapsedRealtime()
            delay(1000)
        }
    }
    val seconds = data.duration(now) / 1000
    Text(stringResource(if (data.ended) R.string.training_summary else R.string.training_time,
        seconds / 60, seconds % 60))
    if (data.count > 0) {
        Text(stringResource(R.string.training_stats, data.low, (data.total / data.count).toInt(), data.high))
        val color = MaterialTheme.colorScheme.primary
        Canvas(Modifier.fillMaxWidth().height(64.dp)) {
            val values = data.recent
            fun point(i: Int) = Offset(size.width * i / maxOf(1, values.lastIndex),
                size.height * (1f - (values[i] - data.low + 5f) / (data.high - data.low + 10f)))
            for (i in 1..values.lastIndex) drawLine(color, point(i-1), point(i), 2.dp.toPx())
        }
        val z = data.zones.map { it / 1000 }
        Text(stringResource(R.string.training_zones, z[0], z[1], z[2], z[3]))
    }
    Row {
        if (data.ended) {
            TextButton(onClick = { Workouts.clear() }) { Text(stringResource(R.string.training_clear)) }
        } else {
            if (data.since == null) {
                TextButton(enabled = measuring, onClick = { Workouts.resume(address) }) { Text(stringResource(R.string.training_resume)) }
            } else {
                TextButton(onClick = { Workouts.pause(address) }) { Text(stringResource(R.string.training_pause)) }
            }
            TextButton(onClick = { Workouts.pause(address, true) }) { Text(stringResource(R.string.training_end)) }
        }
    }
}
