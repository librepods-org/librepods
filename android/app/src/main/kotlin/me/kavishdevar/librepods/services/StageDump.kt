package me.kavishdevar.librepods.services

import android.os.SystemClock
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Debug only: dumps every stage of a hi-res mic session to cacheDir, when cacheDir/hires_dump_on exists.
 * dump_aus.bin ([u16 LE length][AU]), dump_au_ms.bin (u32 LE arrival ms per AU), dump_dec64.pcm (decoder
 * output), dump_agc64.pcm (after AGC), dump_out48.pcm (resampled, what the injector gets).
 */
class StageDump private constructor(private val dir: File) {
    private fun open(name: String) = BufferedOutputStream(FileOutputStream(File(dir, name)), 1 shl 16)
    private val aus = open("dump_aus.bin")
    private val times = open("dump_au_ms.bin")
    val dec = open("dump_dec64.pcm")
    val agc = open("dump_agc64.pcm")
    val out = open("dump_out48.pcm")
    private val t0 = SystemClock.elapsedRealtime()

    fun au(b: ByteArray) {
        aus.write(b.size and 0xFF); aus.write(b.size shr 8 and 0xFF); aus.write(b)
        val t = (SystemClock.elapsedRealtime() - t0).toInt()
        for (k in 0 until 4) times.write(t shr (8 * k) and 0xFF)
    }

    fun close() {
        listOf(aus, times, dec, agc, out).forEach { runCatching { it.close() } }
        Log.i("HiResMic", "stage dump written")
    }

    companion object {
        fun openIfEnabled(dir: File): StageDump? =
            if (File(dir, "hires_dump_on").exists()) runCatching { StageDump(dir) }.getOrNull() else null
    }
}
