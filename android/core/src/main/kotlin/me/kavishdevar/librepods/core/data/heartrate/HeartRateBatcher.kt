package me.kavishdevar.librepods.core.data.heartrate

/** Groups readings so they can be written together. A batch never spans a signal gap. */
class HeartRateBatcher(private val maxSize: Int = 60, private val maxGapMs: Long = 10_000) {
    private val pending = mutableListOf<HeartRateSample>()

    /** Returns a finished batch, or an empty list while still collecting. */
    @Synchronized
    fun add(sample: HeartRateSample): List<HeartRateSample> {
        val previous = pending.lastOrNull()
        val gap = previous != null &&
            sample.timestamp.toEpochMilliseconds() - previous.timestamp.toEpochMilliseconds() !in 0..maxGapMs
        val done = if (gap) drain() else emptyList()
        pending.add(sample)
        return if (done.isEmpty() && pending.size >= maxSize) drain() else done
    }

    @Synchronized
    fun drain(): List<HeartRateSample> = pending.toList().also { pending.clear() }
}
