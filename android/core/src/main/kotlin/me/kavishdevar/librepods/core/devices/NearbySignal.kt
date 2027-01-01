package me.kavishdevar.librepods.core.devices

// ScanResult timestamps and elapsedRealtimeNanos share the same clock.
data class NearbySignal(val dbm: Int, val time: Long) {
    fun isFresh(now: Long) = now - time in 0..6_000_000_000L

    companion object {
        fun sample(previous: NearbySignal?, dbm: Int, time: Long, now: Long): NearbySignal? {
            if (dbm !in -127..-1 || time <= (previous?.time ?: 0L) ||
                now - time !in 0..6_000_000_000L) return previous
            val level = if (previous != null && previous.isFresh(time)) {
                (previous.dbm * 2 + dbm) / 3
            } else dbm
            return NearbySignal(level, time)
        }
    }
}
