package me.kavishdevar.librepods.audio

import kotlin.math.PI
import kotlin.math.sin

internal object CueSamples {
    const val BLOCKS = 900

    // Three 3 s sequences. Each chirp sweeps from 1.8 to 3.6 kHz in 450 ms.
    fun fill(samples: ShortArray, left: Boolean, block: Int) {
        samples.fill(0)
        val pulse = block % 300
        if (pulse >= 260 || pulse % 65 >= 45) return
        val peak = when (pulse / 65) {
            0 -> 2048
            1 -> 8192
            2 -> 16384
            else -> 24576
        }
        val channel = if (left) 0 else 1
        for (frame in 0 until 480) {
            val position = pulse % 65 * 480 + frame
            val time = position / 48000.0
            val envelope = minOf(position, 21600 - position, 480) / 480.0
            val wave = sin(2 * PI * time * (1800 + 2000 * time))
            samples[frame * 2 + channel] = (peak * envelope * wave).toInt().toShort()
        }
    }
}
