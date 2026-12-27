// SPDX-License-Identifier: GPL-3.0-or-later
package me.kavishdevar.librepods.core.bluetooth.att

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class HearingProfileTest {
    private fun response(): ByteArray = ByteBuffer.allocate(104).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(byteArrayOf(2, 2, 0x60, 0))
        for (band in 0..7) {
            putFloat(4 + band * 4, 1.5f + band)
            putFloat(52 + band * 4, 9f - band)
        }
    }.array()

    @Test fun readsOnlyTheHearingHandleAndKeepsEarOrder() = runBlocking {
        val sent = ByteArrayOutputStream()
        val channel = ProfileChannel(ByteArrayInputStream(byteArrayOf(0x0b) + response()), sent) { true }
        val profile = requireNotNull(channel.read())
        assertTrue(profile.stored)
        assertEquals((0..7).map { 1.5f + it } + (0..7).map { 9f - it }, profile.thresholds)
        assertArrayEquals(byteArrayOf(0x0a, 0x2a, 0), sent.toByteArray())
    }

    @Test fun rejectsUnknownLayoutsAndNonFiniteValues() {
        assertNull(HearingProfile.decode(response().copyOf(103)))
        assertNull(HearingProfile.decode(response().copyOf(105)))
        assertNull(HearingProfile.decode(response().apply { this[1] = 1 }))
        assertNull(HearingProfile.decode(response().apply { this[2] = 0 }))
        assertNull(HearingProfile.decode(response().apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putFloat(52, Float.NaN)
        }))
        assertFalse(HearingProfile.decode(response().apply { this[1] = 0 })!!.stored)
    }

    @Test fun errorsAndStaleConnectionsNeverProduceAProfile() = runBlocking {
        val sent = ByteArrayOutputStream()
        assertNull(ProfileChannel(ByteArrayInputStream(response()), sent) { false }.read())
        assertEquals(0, sent.size())
        for (op in listOf(0x01, 0x13)) {
            val input = ByteArrayInputStream(byteArrayOf(op.toByte()) + response())
            assertNull(ProfileChannel(input, sent) { true }.read())
        }
    }
}
