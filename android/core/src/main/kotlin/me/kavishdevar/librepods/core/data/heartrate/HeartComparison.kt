package me.kavishdevar.librepods.core.data.heartrate

/** Ordered, observed seconds only. Never interpolate into missing measurements. */
object HeartComparison {
    const val FITBIT = "com.fitbit.FitbitMobile"
    const val WINDOW = 4 * 60 * 60 * 1000L
    const val SESSION_GAP = 5 * 60 * 1000L

    fun latestSession(samples: List<HeartRateSample>): List<HeartRateSample> {
        for (i in samples.lastIndex downTo 1) {
            if (samples[i].timestamp.toEpochMilliseconds() -
                samples[i - 1].timestamp.toEpochMilliseconds() >= SESSION_GAP) {
                return samples.subList(i, samples.size)
            }
        }
        return samples
    }

    fun seconds(samples: List<HeartRateSample>): Map<Long, Int> {
        val result = linkedMapOf<Long, Int>()
        for (s in samples.sortedBy { it.timestamp }) {
            if (s.bpm > 0) result[(s.timestamp.toEpochMilliseconds() + 500) / 1000] = s.bpm
        }
        return result
    }

    data class Summary(val matched: Int, val lower: Int, val higher: Int, val medianGap: Double,
                       val biggestGap: Int, val biggestAt: Long)

    fun compare(air: Map<Long, Int>, wrist: Map<Long, Int>): Summary? {
        val gaps = mutableListOf<Int>()
        var lower = 0
        var higher = 0
        var biggest = -1
        var at = 0L
        for ((second, bpm) in air) {
            val delta = bpm - (wrist[second] ?: continue)
            if (delta < 0) lower++ else if (delta > 0) higher++
            val gap = kotlin.math.abs(delta)
            gaps.add(gap)
            if (gap > biggest) {
                biggest = gap
                at = second
            }
        }
        if (gaps.isEmpty()) return null
        gaps.sort()
        val median = (gaps[(gaps.size - 1) / 2] + gaps[gaps.size / 2]) / 2.0
        return Summary(gaps.size, lower, higher, median, biggest, at)
    }
}
