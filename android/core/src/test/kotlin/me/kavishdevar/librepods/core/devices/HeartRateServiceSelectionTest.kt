package me.kavishdevar.librepods.core.devices

import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorServiceType
import org.junit.Assert.assertEquals
import org.junit.Test

class HeartRateServiceSelectionTest {
    @Test
    fun selectsExpectedServiceForVersion3() {
        assertEquals(SensorServiceType.HEARTRATE, heartRateServiceFor(""))
        assertEquals(SensorServiceType.HEARTRATE, heartRateServiceFor("8A358"))
        assertEquals(SensorServiceType.HEARTRATE_COMMAND, heartRateServiceFor("9A100"))
        assertEquals(SensorServiceType.HEARTRATE_COMMAND, heartRateServiceFor("10A12"))
        assertEquals(SensorServiceType.HEARTRATE, heartRateServiceFor("abc"))
    }
}
