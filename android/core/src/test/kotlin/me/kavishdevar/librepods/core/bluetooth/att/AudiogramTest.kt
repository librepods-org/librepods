// SPDX-License-Identifier: GPL-3.0-or-later
package me.kavishdevar.librepods.core.bluetooth.att

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AudiogramTest {
    private val values = List(16) { it * 1.5f - 4f }

    private fun blank(): HearingProfile {
        val data = ByteArray(104)
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(byteArrayOf(2, 0, 0x60, 0))
        for (i in listOf(36, 40, 44, 48, 84, 88, 92, 96, 100)) buf.putFloat(i, i / 100f)
        return requireNotNull(HearingProfile.decode(data))
    }

    @Test fun ignoresUnfinishedValuesAndAcceptsDecimalSeparators() {
        for (bad in listOf("", "-", ".", "1e2", "NaN", "-21", "121", "1..2"))
            assertNull(Audiogram.parse(bad))
        assertEquals(-1.5f, Audiogram.parse(" −1,5 ")!!, 0f)
        assertEquals(0f, Audiogram.parse("0")!!, 0f)
    }

    @Test fun incompleteOrInvalidFormsDoNoIO() = runBlocking {
        for (bad in listOf(values.drop(1), values + 1f, values.drop(1) + Float.NaN,
            values.drop(1) + 121f, values.drop(1) + Float.NEGATIVE_INFINITY)) {
            assertNull(Audiogram.save(bad, { error("unexpected read") }, { error("unexpected write") }))
        }
    }

    @Test fun writesOnceAndPreservesAllNonThresholdFields() = runBlocking {
        val before = blank()
        val snapshot = before.bytes.copyOf()
        var stored = before
        var writes = 0
        var reads = 0
        val result = Audiogram.save(values, {
            if (++reads <= 2) before else stored
        }, { bytes ->
            ++writes
            stored = requireNotNull(HearingProfile.decode(bytes))
            true
        }, {})
        assertEquals(1, writes)
        assertEquals(3, reads)
        assertEquals(values, result)
        assertEquals(2, stored.bytes[1].toInt())
        assertEquals(0x64, stored.bytes[2].toInt())
        assertArrayEquals(snapshot, before.bytes)
        for (i in (36..51) + (84..103)) assertEquals(snapshot[i], stored.bytes[i])
        assertEquals(values, Audiogram.save(values, { stored }, { error("redundant write") }))
    }

    @Test fun blankZeroesAreNotAStoredMatch() = runBlocking {
        var writes = 0
        val result = Audiogram.save(List(16) { 0f }, { blank() }, { ++writes; true }, {})
        assertNull(result)
        assertEquals(1, writes)
    }

    @Test fun noWriteRetryOnRejectionOrMissingReadback() = runBlocking {
        for (ack in listOf(false, true)) {
            var reads = 0
            var writes = 0
            val result = Audiogram.save(values, { if (++reads == 1) blank() else null },
                { ++writes; ack }, {})
            assertNull(result)
            assertEquals(1, writes)
            assertEquals(if (ack) 2 else 1, reads)
        }
        assertNull(Audiogram.save(values, { null }, { error("missing original") }))
    }

    @Test fun returnsFinalMismatchInsteadOfEchoingTheForm() = runBlocking {
        val old = HearingProfile.decode(blank().bytes.apply { this[1] = 2 })!!
        var writes = 0
        var reads = 0
        val actual = Audiogram.save(values, { ++reads; old }, { ++writes; true }, {})
        assertEquals(old.thresholds, actual)
        assertEquals(6, reads)
        assertEquals(1, writes)
    }
}
