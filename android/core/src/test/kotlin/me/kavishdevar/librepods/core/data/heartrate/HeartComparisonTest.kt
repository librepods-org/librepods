package me.kavishdevar.librepods.core.data.heartrate

import kotlin.time.Instant
import org.junit.Assert.*
import org.junit.Test

class HeartComparisonTest {
    private fun sample(ms: Long, bpm: Int) = HeartRateSample(bpm, Instant.fromEpochMilliseconds(ms))

    @Test fun roundsAndKeepsLastObservedValueWithoutFillingGaps() {
        val readings = listOf(sample(4500, 92), sample(1499, 120), sample(900, 110),
            sample(1500, 100), sample(3500, 0))
        assertEquals(mapOf(1L to 120, 2L to 100, 5L to 92), HeartComparison.seconds(readings))
    }

    @Test fun missingSecondsAreNeverMatchedToNeighbours() {
        assertNull(HeartComparison.compare(mapOf(5L to 130), mapOf(6L to 130)))
        assertNull(HeartComparison.compare(emptyMap(), emptyMap()))
    }

    @Test fun computesDirectionAndLargestDisagreementOnlyFromPairs() {
        val air = mapOf(1L to 110, 2L to 120, 3L to 155, 4L to 200, 7L to 130)
        val fit = mapOf(1L to 150, 2L to 120, 3L to 150, 5L to 100, 7L to 140)
        assertEquals(HeartComparison.Summary(4, 2, 1, 7.5, 40, 1L), HeartComparison.compare(air, fit))
    }

    @Test fun identicalValuesCanBeIndependentSamples() {
        val a = mapOf(1L to 171, 2L to 171, 3L to 171)
        assertEquals(HeartComparison.Summary(3, 0, 0, 0.0, 0, 1L), HeartComparison.compare(a, a))
    }

    @Test fun sessionsSplitAtFiveMinutesOfSilence() {
        val all = listOf(sample(0, 90), sample(300000, 100), sample(599999, 105))
        assertEquals(all.drop(1), HeartComparison.latestSession(all))
        assertTrue(HeartComparison.latestSession(emptyList()).isEmpty())
    }
}
