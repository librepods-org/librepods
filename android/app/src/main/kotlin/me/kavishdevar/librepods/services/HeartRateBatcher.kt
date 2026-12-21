package me.kavishdevar.librepods.services

import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample

internal data class HeartRateBatch(
    val deviceAddress: String,
    val bucketStartMillis: Long,
    val samples: List<HeartRateSample>,
)

internal class HeartRateBatcher(
    private val windowMillis: Long = 30_000,
) {
    private data class BucketKey(val deviceAddress: String, val startMillis: Long)
    private data class Bucket(
        val samples: MutableMap<Long, HeartRateSample> = sortedMapOf(),
        var dirty: Boolean = true,
    )

    private val buckets = mutableMapOf<BucketKey, Bucket>()

    fun add(deviceAddress: String, sample: HeartRateSample) {
        val timestamp = sample.timestamp.toEpochMilliseconds()
        val bucketStart = timestamp - timestamp.mod(windowMillis)
        val bucket = buckets.getOrPut(BucketKey(deviceAddress, bucketStart)) { Bucket() }
        if (bucket.samples.put(timestamp, sample) != sample) bucket.dirty = true
    }

    fun drainClosedBuckets(nowMillis: Long): List<HeartRateBatch> =
        drain(
            shouldDrain = { it.startMillis + windowMillis <= nowMillis },
            removeAfterDrain = true,
        )

    fun drainAll(): List<HeartRateBatch> =
        drain(shouldDrain = { true }, removeAfterDrain = false)

    fun restore(batch: HeartRateBatch) {
        batch.samples.forEach { add(batch.deviceAddress, it) }
        val timestamp = batch.samples.firstOrNull()?.timestamp?.toEpochMilliseconds() ?: return
        val bucketStart = timestamp - timestamp.mod(windowMillis)
        buckets[BucketKey(batch.deviceAddress, bucketStart)]?.dirty = true
    }

    private fun drain(
        shouldDrain: (BucketKey) -> Boolean,
        removeAfterDrain: Boolean,
    ): List<HeartRateBatch> {
        val keys = buckets.keys.filter(shouldDrain).sortedWith(
            compareBy<BucketKey> { it.startMillis }.thenBy { it.deviceAddress }
        )
        return keys.mapNotNull { key ->
            buckets[key]?.let { bucket ->
                val batch = if (bucket.dirty) {
                    HeartRateBatch(key.deviceAddress, key.startMillis, bucket.samples.values.toList())
                } else {
                    null
                }
                if (removeAfterDrain) {
                    buckets.remove(key)
                } else {
                    bucket.dirty = false
                }
                batch
            }
        }
    }
}
