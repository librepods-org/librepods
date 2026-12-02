package me.kavishdevar.librepods.services

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Streaming 64 kHz → 48 kHz mono PCM16 resampler (polyphase FIR, up 3 / down 4).
 *
 * The AirPods hi-res stream decodes to 64 kHz, but Android's remote submix only takes rates up to 48 kHz:
 * asked for 64 kHz it silently fell back to 8 kHz, which cut everything above ~4 kHz (2026-12-02). So the
 * injector runs at 48 kHz and this converts the decoded audio, keeping content up to ~22 kHz.
 */
class Resampler64To48 {
    private companion object {
        const val UP = 3
        const val DOWN = 4
        const val TAPS = 144 // 48 per phase
        const val CUTOFF_HZ = 22_000.0
        const val UP_RATE = 192_000.0
        const val KAISER_BETA = 8.0
    }

    private val h = FloatArray(TAPS).also { h ->
        val fc = CUTOFF_HZ / UP_RATE
        val mid = (TAPS - 1) / 2.0
        val i0Beta = besselI0(KAISER_BETA)
        for (k in 0 until TAPS) {
            val x = k - mid
            val sinc = if (abs(x) < 1e-9) 2 * fc else sin(2 * PI * fc * x) / (PI * x)
            val r = (k - mid) / mid
            val w = besselI0(KAISER_BETA * sqrt((1 - r * r).coerceAtLeast(0.0))) / i0Beta
            h[k] = (UP * sinc * w).toFloat()
        }
    }

    // Input history in the original rate; `t` is the next output position on the upsampled grid,
    // relative to buf[0] (upsampled index 3 * i is input sample i).
    private var buf = FloatArray(TAPS / UP + 1)
    private var t = TAPS - 1

    fun process(pcm: ByteArray, length: Int = pcm.size): ByteArray {
        val n = length / 2
        val newBuf = FloatArray(buf.size + n)
        System.arraycopy(buf, 0, newBuf, 0, buf.size)
        for (i in 0 until n) {
            val s = (pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)
            newBuf[buf.size + i] = s.toShort().toFloat()
        }
        buf = newBuf

        val last = (buf.size - 1) * UP
        val outCount = if (t > last) 0 else (last - t) / DOWN + 1
        val out = ByteArray(outCount * 2)
        var o = 0
        while (t <= last) {
            var acc = 0f
            var k = t % UP
            while (k < TAPS) {
                val idx = (t - k) / UP
                if (idx >= 0) acc += h[k] * buf[idx]
                k += UP
            }
            val v = acc.roundToInt().coerceIn(-32768, 32767)
            out[o++] = (v and 0xFF).toByte()
            out[o++] = ((v shr 8) and 0xFF).toByte()
            t += DOWN
        }

        // Keep just enough history for the filter.
        val keep = TAPS / UP + 1
        val drop = buf.size - keep
        if (drop > 0) {
            buf = buf.copyOfRange(drop, buf.size)
            t -= drop * UP
        }
        return if (o == out.size) out else out.copyOf(o)
    }

    private fun besselI0(x: Double): Double {
        var sum = 1.0
        var term = 1.0
        val q = x * x / 4
        var k = 1
        while (term > 1e-12 * sum) {
            term *= q / (k.toDouble() * k)
            sum += term
            k++
        }
        return sum
    }
}
