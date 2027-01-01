package me.kavishdevar.librepods.presentation.screens.apple

internal data class SessionStats(
    val last: Long = 0,
    val count: Int = 0,
    val sum: Long = 0,
    val low: Int = Int.MAX_VALUE,
    val high: Int = 0
) {
    fun add(time: Long, bpm: Int): SessionStats {
        if (time <= last || bpm <= 0) return this
        return SessionStats(time, count + 1, sum + bpm, minOf(low, bpm), maxOf(high, bpm))
    }
}
