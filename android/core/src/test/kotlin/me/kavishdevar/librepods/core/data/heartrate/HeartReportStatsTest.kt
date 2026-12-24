package me.kavishdevar.librepods.core.data.heartrate

import org.junit.Assert.*
import org.junit.Test

class HeartReportStatsTest {
    @Test fun preservesUnsignedBpmIndependentOfOtherFields() {
        for (value in 1..255) for (field in listOf(0, 20, 127, 128, 240, 255)) {
            val payload = ByteArray(18)
            payload[1] = value.toByte()
            payload[2] = field.toByte()
            val (stats, bpm) = HeartReportStats().read(payload, null)
            assertEquals(value, bpm)
            assertEquals(field, stats.byte2)
            assertEquals(if (field < 128) 1 else 0, stats.below128)
        }
    }

    @Test fun distinguishesStableBpmFromMatchingReports() {
        val payload = ByteArray(18)
        payload[1] = 171.toByte()
        payload[3] = -1
        val first = HeartReportStats().read(payload, null).first
        payload[3] = 0
        val second = first.read(payload, 171).first
        assertEquals(2, second.sameBpmRun)
        assertEquals(0, second.matchingPackets)
        val third = second.read(payload, 171).first
        assertEquals(1, third.matchingPackets)
        assertEquals(1, third.repeatedByte3)
        payload[1] = 110
        val fourth = third.read(payload, 171).first
        assertEquals(1, fourth.sameBpmRun)
        assertEquals(3, fourth.maxSameBpmRun)
    }

    @Test fun preservesRejectionRules() {
        val status = ByteArray(18)
        status[1] = 100
        status[17] = -128
        var stats = HeartReportStats()
        for (report in listOf(status, ByteArray(18), ByteArray(17), ByteArray(19))) {
            val (next, bpm) = stats.read(report, null)
            assertNull(bpm)
            stats = next
        }
        assertEquals(0, stats.accepted)
        assertEquals(1, stats.statusRejected)
        assertEquals(1, stats.zero)
        assertEquals(2, stats.malformed)
    }
}
