package me.kavishdevar.librepods.core.data.heartrate

/** True only once readings have stayed above the threshold, without a gap, for [holdMs]. */
class HeartRateAlertGate(private val holdMs: Long = 10_000, private val maxGapMs: Long = 5_000) {
    private var since: Long? = null
    private var last = 0L

    fun shouldAlert(timeMs: Long, bpm: Int, threshold: Int): Boolean {
        if (timeMs - last !in 0..maxGapMs) since = null
        last = timeMs
        if (bpm <= threshold) {
            since = null
            return false
        }
        val start = since ?: timeMs.also { since = it }
        return timeMs - start >= holdMs
    }
}
