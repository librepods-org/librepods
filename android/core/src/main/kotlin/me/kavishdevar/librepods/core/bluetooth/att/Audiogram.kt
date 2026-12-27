// SPDX-License-Identifier: GPL-3.0-or-later
package me.kavishdevar.librepods.core.bluetooth.att

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.delay
import me.kavishdevar.librepods.core.devices.AppleDevice

object Audiogram {
    private val number = Regex("-?[0-9]{1,3}([.][0-9]+)?")

    fun parse(text: String): Float? {
        val value = text.trim().replace(',', '.').replace('−', '-')
        if (!number.matches(value)) return null
        return value.toFloatOrNull()?.takeIf { it in -20f..120f }
    }

    private fun valid(values: List<Float>) =
        values.size == 16 && values.all { it.isFinite() && it in -20f..120f }

    // Patch only the profile tag, length and thresholds. The two ears can have
    // different tone, conversation boost and ambient noise settings.
    private fun patch(profile: HearingProfile, values: List<Float>): ByteArray {
        val bytes = profile.bytes.copyOf()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        // A fresh profile can return 02 00 60 00. The stored layout uses tag 02
        // and a write length of 0x64 (see OpenAirCare, crates/airpods-proto/src/hearing.rs).
        buffer.put(1, 0x02)
        buffer.put(2, 0x64)
        for (band in 0..7) {
            buffer.putFloat(4 + band * 4, values[band])
            buffer.putFloat(52 + band * 4, values[band + 8])
        }
        return bytes
    }

    /** Return actual device values. Acknowledgement alone is not readback. */
    internal suspend fun save(
        values: List<Float>,
        read: suspend () -> HearingProfile?,
        write: suspend (ByteArray) -> Boolean,
        wait: suspend (Long) -> Unit = { delay(it) }
    ): List<Float>? {
        if (!valid(values)) return null
        val current = read() ?: return null
        if (current.stored && current.thresholds == values) return current.thresholds
        if (!write(patch(current, values))) return null

        // Some firmware acknowledges before it publishes the new profile.
        // Retry only reads. A dropped response may follow a successful write.
        var actual: List<Float>? = null
        for (pause in listOf(0L, 350L, 900L, 1800L, 2600L)) {
            if (pause > 0) wait(pause)
            val profile = read() ?: return null
            actual = profile.thresholds.takeIf { profile.stored }
            if (actual == values) break
        }
        return actual
    }
}

suspend fun AppleDevice.saveHearingThresholds(thresholds: List<Float>): List<Float>? {
    val snapshot = thresholds.toList()
    return withHearingProfile {
        Audiogram.save(snapshot, read = { read() }, write = { bytes ->
            val pdu = byteArrayOf(0x12, ATTHandle.HEARING_AID.value.toByte(), 0) + bytes
            exchange(pdu, 0x13)?.isEmpty() == true
        })
    }
}
