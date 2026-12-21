package me.kavishdevar.librepods.services

import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import kotlin.test.Test
import kotlin.test.assertEquals

class HeartRateBatcherTest {
    @Test
    fun batchesReadingsByThirtySecondWindowAndFlushesOnlyClosedWindows() {
        val batcher = HeartRateBatcher()
        batcher.add("device-a", sample(70, 1_000))
        batcher.add("device-a", sample(72, 29_999))
        batcher.add("device-a", sample(75, 30_000))

        assertEquals(emptyList(), batcher.drainClosedBuckets(29_999))
        val closed = batcher.drainClosedBuckets(30_000)
        assertEquals(1, closed.size)
        assertEquals(0L, closed.single().bucketStartMillis)
        assertEquals(listOf(1_000L, 29_999L), closed.single().samples.map {
            it.timestamp.toEpochMilliseconds()
        })

        val final = batcher.drainAll()
        assertEquals(1, final.size)
        assertEquals(30_000L, final.single().bucketStartMillis)
        assertEquals(listOf(75), final.single().samples.map { it.bpm })
        assertEquals(emptyList(), batcher.drainAll())
    }

    @Test
    fun repeatedTimestampDoesNotDuplicateSample() {
        val batcher = HeartRateBatcher()
        batcher.add("device-a", sample(70, 1_000))
        batcher.add("device-a", sample(71, 1_000))

        val samples = batcher.drainAll().single().samples
        assertEquals(1, samples.size)
        assertEquals(71, samples.single().bpm)
    }

    @Test
    fun partialFlushRetainsWindowSamplesForNextBatch() {
        val batcher = HeartRateBatcher()
        batcher.add("device-a", sample(70, 1_000))
        assertEquals(1, batcher.drainAll().single().samples.size)

        batcher.add("device-a", sample(72, 2_000))
        val updatedBatch = batcher.drainAll().single()

        assertEquals(listOf(70, 72), updatedBatch.samples.map { it.bpm })
        assertEquals(emptyList(), batcher.drainAll())
    }

    private fun sample(bpm: Int, millis: Long) = HeartRateSample(
        bpm = bpm,
        timestamp = kotlin.time.Instant.fromEpochMilliseconds(millis),
    )
}
