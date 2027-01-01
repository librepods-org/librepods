package me.kavishdevar.librepods.presentation.screens

// Compare filtered levels from the same source. A stronger signal is not a distance.
internal class SignalTrend {
    private var reference = 0
    private var since = -1L
    private var last = -1L
    private var direction = 0

    fun update(dbm: Int, timeMs: Long): Int {
        if (timeMs <= last) return direction
        if (last < 0 || timeMs - last > 4000) {
            direction = 0
        } else if (timeMs - since < 2000) {
            last = timeMs
            return direction
        } else {
            direction = when {
                dbm - reference >= 5 -> 1
                dbm - reference <= -5 -> -1
                else -> 0
            }
        }
        last = timeMs
        since = timeMs
        reference = dbm
        return direction
    }
}
