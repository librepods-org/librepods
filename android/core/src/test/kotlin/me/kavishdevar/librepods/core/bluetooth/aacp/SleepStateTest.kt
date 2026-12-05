package me.kavishdevar.librepods.core.bluetooth.aacp

import me.kavishdevar.librepods.core.bluetooth.aacp.types.SleepState
import org.junit.Assert.assertEquals
import org.junit.Test

class SleepStateTest {

    private fun state(hex: String) =
        SleepState.fromPayload(hex.split(" ").map { it.toInt(16).toByte() }.toByteArray())

    // Payloads captured on the phone, 2026-12-03 to 12-05, with what the wearer was doing.
    @Test
    fun asleepOnlyWhenStateByteIsOne() {
        assertEquals(SleepState.ASLEEP, state("07 00 02 01 00 41 FF 3F 41")) // 01:21, fell asleep
        assertEquals(SleepState.ASLEEP, state("07 00 02 01 01 64 08 58 41")) // 06:10, asleep after a pod swap
        assertEquals(SleepState.ASLEEP, state("07 00 02 01 02 57 59 27 46")) // 12-05 05:46, asleep again
    }

    @Test
    fun awakeAndPodChangesDontCountAsAsleep() {
        assertEquals(SleepState.AWAKE, state("07 00 02 02 00 5D FF 09 17")) // daytime, Spotify playing
        assertEquals(SleepState.AWAKE, state("07 00 02 02 00 3F FF 07 40")) // 09:47, woke up
        assertEquals(SleepState.AWAKE, state("07 00 02 02 01 3F 44 06 45")) // 12-05 07:37, woke up
        assertEquals(SleepState.NONE, state("07 00 02 00 00 59 5D 00 00"))  // pod-in
    }

    @Test
    fun shortOrUnknownPayloadIsUnknown() {
        assertEquals(SleepState.UNKNOWN, state("07 00 02"))
        assertEquals(SleepState.UNKNOWN, state("07 00 02 05 00"))
    }
}
