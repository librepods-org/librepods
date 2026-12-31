package me.kavishdevar.librepods.core.bluetooth.aacp.packet

import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BatteryInfoPacketTest {
    @Test
    fun unsupportedCaseStatusDoesNotDiscardTheNextEarbud() {
        val report = byteArrayOf(
            4, 0, 4, 0, 4, 0, 2,
            8, 1, 0, 3, 1,
            2, 1, 80, 1, 1
        )

        val packet = BatteryInfoPacket.parse(report)

        val right = packet.batteries.single()
        assertEquals(BatteryComponent.RIGHT, right.component)
        assertEquals(80, right.level)
        assertEquals(BatteryStatus.CHARGING, right.status)
        assertArrayEquals(report, packet.rawPacket)
    }

    @Test
    fun unsupportedStatusBetweenReadingsPreservesRealZeroAndKnownStatusCodes() {
        val packet = BatteryInfoPacket.parse(byteArrayOf(
            4, 0, 4, 0, 4, 0, 3,
            4, 1, 0, 2, 1,
            8, 1, 0, 3, 1,
            2, 1, 55, 0, 1
        ))

        val readings = packet.batteries.associateBy { it.component }
        assertEquals(setOf(BatteryComponent.LEFT, BatteryComponent.RIGHT), readings.keys)
        assertEquals(0, readings.getValue(BatteryComponent.LEFT).level)
        assertEquals(BatteryStatus.NOT_CHARGING, readings.getValue(BatteryComponent.LEFT).status)
        assertEquals(BatteryStatus.UNKNOWN, readings.getValue(BatteryComponent.RIGHT).status)
    }

    @Test
    fun reportWithOnlyUnsupportedStatusesIsStillRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            BatteryInfoPacket.parse(byteArrayOf(4, 0, 4, 0, 4, 0, 1, 8, 1, 0, 3, 1))
        }
    }
}
