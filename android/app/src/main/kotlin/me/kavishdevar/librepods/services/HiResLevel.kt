package me.kavishdevar.librepods.services

/** Per-second input level: RMS and peak in dBFS of the raw decoded stream. */
internal class LevelMeter {
    private var sum = 0.0
    private var n = 0L
    private var peak = 0
    fun add(pcm: ByteArray) {
        for (k in 0 until pcm.size / 2) {
            val v = (pcm[2 * k].toInt() and 0xFF) or (pcm[2 * k + 1].toInt() shl 8)
            sum += v.toDouble() * v; n++
            val a = kotlin.math.abs(v); if (a > peak) peak = a
        }
    }
    fun report(): String {
        val rms = if (n > 0) 10 * kotlin.math.log10(sum / n / (32768.0 * 32768.0) + 1e-12) else -120.0
        val pk = 20 * kotlin.math.log10(peak / 32768.0 + 1e-9)
        sum = 0.0; n = 0; peak = 0
        return "inRms=${"%.1f".format(rms)} inPeak=${"%.1f".format(pk)} dBFS"
    }
}

/**
 * Block AGC for the hi-res mic (one block = one decoded AU, 480 samples / 7.5 ms).
 * Speech arrives at ~-44 dBFS (95th pct of 20 ms RMS), so it needs ~+20-30 dB.
 * Envelope: fast attack, slow release. Gain falls fast and rises slowly, holds while the
 * input is below the gate (no pumping up of the noise floor), ramps linearly within a block,
 * and a soft knee above -2 dBFS keeps peaks from clipping.
 */
internal class Agc {
    companion object {
        const val TARGET_DB = -24.0
        const val MAX_GAIN_DB = 30.0
        const val GATE_DB = -62.0
        const val KNEE = 0.8
    }
    var gainDb = 18.0
        private set
    private var envDb = -90.0

    fun process(pcm: ByteArray) {
        val n = pcm.size / 2
        if (n == 0) return
        var sum = 0.0
        for (k in 0 until n) {
            val v = (pcm[2 * k].toInt() and 0xFF) or (pcm[2 * k + 1].toInt() shl 8)
            sum += v.toDouble() * v
        }
        val rmsDb = 10 * kotlin.math.log10(sum / n / (32768.0 * 32768.0) + 1e-12)
        envDb += (rmsDb - envDb) * (if (rmsDb > envDb) 0.3 else 0.02)
        val desired = if (envDb < GATE_DB) gainDb else (TARGET_DB - envDb).coerceIn(0.0, MAX_GAIN_DB)
        val newGain = gainDb + (desired - gainDb) * (if (desired < gainDb) 0.5 else 0.05)
        val g0 = Math.pow(10.0, gainDb / 20.0)
        val g1 = Math.pow(10.0, newGain / 20.0)
        for (k in 0 until n) {
            val v = (pcm[2 * k].toInt() and 0xFF) or (pcm[2 * k + 1].toInt() shl 8)
            val g = g0 + (g1 - g0) * k / n
            var y = v / 32768.0 * g
            val ay = kotlin.math.abs(y)
            if (ay > KNEE) y = kotlin.math.sign(y) * (KNEE + (1 - KNEE) * kotlin.math.tanh((ay - KNEE) / (1 - KNEE)))
            val c = (y * 32767.0).toInt().coerceIn(-32768, 32767)
            pcm[2 * k] = c.toByte(); pcm[2 * k + 1] = (c shr 8).toByte()
        }
        gainDb = newGain
    }
}
