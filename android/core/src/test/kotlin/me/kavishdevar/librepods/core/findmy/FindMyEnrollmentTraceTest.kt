package me.kavishdevar.librepods.core.findmy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FindMyEnrollmentTraceTest {
    @Test
    fun recognizesTheObservedPairingShape() {
        val packets = buildList {
            add(EnrollmentTracePacket(EnrollmentTraceDirection.OUTBOUND, "4f860001", 244))
            add(EnrollmentTracePacket(EnrollmentTraceDirection.OUTBOUND, "4f860001", 34))
            repeat(6) {
                add(EnrollmentTracePacket(EnrollmentTraceDirection.OUTBOUND, "4f860001", 244))
            }
            add(EnrollmentTracePacket(EnrollmentTraceDirection.OUTBOUND, "4f860001", 162))
            repeat(7) {
                add(EnrollmentTracePacket(EnrollmentTraceDirection.INBOUND, "4f860001", 244))
            }
            add(EnrollmentTracePacket(EnrollmentTraceDirection.INBOUND, "4f860001", 54))
            add(EnrollmentTracePacket(EnrollmentTraceDirection.INBOUND, "4f860001", 193))
        }

        val summary = FindMyEnrollmentTrace.summarize(packets)

        assertTrue(summary.matchesReferencePairingShape)
        assertEquals(1904, summary.outboundBytes)
        assertEquals(1955, summary.inboundBytes)
    }

    @Test
    fun ignoresOtherCharacteristicsAndRejectsReplayShapeMismatch() {
        val packets = listOf(
            EnrollmentTracePacket(EnrollmentTraceDirection.OUTBOUND, "4f860001", 278),
            EnrollmentTracePacket(EnrollmentTraceDirection.OUTBOUND, "4f860001", 1626),
            EnrollmentTracePacket(EnrollmentTraceDirection.INBOUND, "4f860002", 162)
        )

        val summary = FindMyEnrollmentTrace.summarize(packets)

        assertFalse(summary.matchesReferencePairingShape)
        assertEquals(1904, summary.outboundBytes)
        assertEquals(0, summary.inboundBytes)
    }
}
