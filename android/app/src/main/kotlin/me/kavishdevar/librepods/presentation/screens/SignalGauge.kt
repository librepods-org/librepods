package me.kavishdevar.librepods.presentation.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

@Composable
internal fun SignalGauge(dbm: Int, trend: Int) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxWidth().height(80.dp)) {
        val step = (size.height / 2 - 2.dp.toPx()) / 5
        val strength = ((dbm + 90) / 60f).coerceIn(0f, 1f)
        for (ring in 1..5) {
            val filled = strength * 5 >= ring
            drawCircle(if (filled) color else color.copy(alpha = 0.18f),
                step * ring, center, style = Stroke(2.dp.toPx()))
        }
        drawCircle(color, 3.dp.toPx(), center)
    }
    TrendLabel(trend)
}
