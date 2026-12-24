package me.kavishdevar.librepods.core.data.heartrate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartRateAlertGateTest {
    @Test
    fun alertsAfterHoldingAboveThreshold() {
        val gate = HeartRateAlertGate(holdMs = 10_000, maxGapMs = 5_000)

        assertFalse(gate.shouldAlert(timeMs = 100_000, bpm = 170, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 105_000, bpm = 172, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 109_999, bpm = 172, threshold = 160))
        assertTrue(gate.shouldAlert(timeMs = 110_000, bpm = 172, threshold = 160))
    }

    @Test
    fun resetsWhenGapExceedsMaxGap() {
        val gate = HeartRateAlertGate(holdMs = 10_000, maxGapMs = 5_000)

        assertFalse(gate.shouldAlert(timeMs = 100_000, bpm = 170, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 104_000, bpm = 170, threshold = 160))
        // 6s gap resets hold window.
        assertFalse(gate.shouldAlert(timeMs = 110_000, bpm = 170, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 115_000, bpm = 170, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 119_999, bpm = 170, threshold = 160))
        assertTrue(gate.shouldAlert(timeMs = 120_000, bpm = 170, threshold = 160))
    }

    @Test
    fun resetsOnBackwardClockJump() {
        val gate = HeartRateAlertGate(holdMs = 10_000, maxGapMs = 5_000)

        assertFalse(gate.shouldAlert(timeMs = 100_000, bpm = 170, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 105_000, bpm = 170, threshold = 160))
        // Backward jump resets hold window even though magnitude is under maxGapMs.
        assertFalse(gate.shouldAlert(timeMs = 104_000, bpm = 170, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 109_000, bpm = 170, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 113_999, bpm = 170, threshold = 160))
        assertTrue(gate.shouldAlert(timeMs = 114_000, bpm = 170, threshold = 160))
    }

    @Test
    fun resetsWhenReadingDropsToOrBelowThreshold() {
        val gate = HeartRateAlertGate(holdMs = 10_000, maxGapMs = 5_000)

        assertFalse(gate.shouldAlert(timeMs = 100_000, bpm = 170, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 105_000, bpm = 170, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 106_000, bpm = 160, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 107_000, bpm = 175, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 112_000, bpm = 175, threshold = 160))
        assertFalse(gate.shouldAlert(timeMs = 116_999, bpm = 175, threshold = 160))
        assertTrue(gate.shouldAlert(timeMs = 117_000, bpm = 175, threshold = 160))
    }
}
