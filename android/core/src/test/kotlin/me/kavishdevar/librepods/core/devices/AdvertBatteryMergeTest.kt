package me.kavishdevar.librepods.core.devices

import org.junit.Assert.assertEquals
import org.junit.Test

class AdvertBatteryMergeTest {

    private fun battery(component: BatteryComponent, level: Int, status: BatteryStatus, source: BatterySource) =
        Battery(component, level, status, source, timestamp = 0L)

    private val aacp = setOf(
        battery(BatteryComponent.LEFT, 91, BatteryStatus.NOT_CHARGING, BatterySource.AACP),
        battery(BatteryComponent.RIGHT, 0, BatteryStatus.DISCONNECTED, BatterySource.AACP),
        battery(BatteryComponent.CASE, 0, BatteryStatus.DISCONNECTED, BatterySource.AACP),
    )

    private fun Set<Battery>.of(component: BatteryComponent) = single { it.component == component }

    @Test
    fun keepsAacpReadingWhileConnected() {
        val advert = listOf(battery(BatteryComponent.LEFT, 92, BatteryStatus.NOT_CHARGING, BatterySource.BUDS_ADVERT))
        val merged = aacp.withAdvertBatteries(advert, aacpConnected = true)
        assertEquals(91, merged.of(BatteryComponent.LEFT).level)
        assertEquals(BatterySource.AACP, merged.of(BatteryComponent.LEFT).source)
    }

    @Test
    fun fillsComponentsAacpReportsAsDisconnected() {
        val advert = listOf(
            battery(BatteryComponent.LEFT, 90, BatteryStatus.NOT_CHARGING, BatterySource.CASE_ADVERT),
            battery(BatteryComponent.RIGHT, 100, BatteryStatus.CHARGING, BatterySource.CASE_ADVERT),
            battery(BatteryComponent.CASE, 78, BatteryStatus.NOT_CHARGING, BatterySource.CASE_ADVERT),
        )
        val merged = aacp.withAdvertBatteries(advert, aacpConnected = true)
        assertEquals(91, merged.of(BatteryComponent.LEFT).level)
        assertEquals(100, merged.of(BatteryComponent.RIGHT).level)
        assertEquals(78, merged.of(BatteryComponent.CASE).level)
        assertEquals(3, merged.size)
    }

    @Test
    fun takesAdvertReadingWhenAacpIsNotConnected() {
        val advert = listOf(battery(BatteryComponent.LEFT, 88, BatteryStatus.NOT_CHARGING, BatterySource.BUDS_ADVERT))
        val merged = aacp.withAdvertBatteries(advert, aacpConnected = false)
        assertEquals(88, merged.of(BatteryComponent.LEFT).level)
    }

    @Test
    fun advertReplacesEarlierAdvertReading() {
        val previous = setOf(battery(BatteryComponent.LEFT, 92, BatteryStatus.NOT_CHARGING, BatterySource.BUDS_ADVERT))
        val advert = listOf(battery(BatteryComponent.LEFT, 91, BatteryStatus.NOT_CHARGING, BatterySource.BUDS_ADVERT))
        val merged = previous.withAdvertBatteries(advert, aacpConnected = true)
        assertEquals(91, merged.of(BatteryComponent.LEFT).level)
    }
}
