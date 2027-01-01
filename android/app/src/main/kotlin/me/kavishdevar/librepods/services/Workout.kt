package me.kavishdevar.librepods.services

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

// One optional in-memory session. The normal Health Connect path stays independent.
internal data class Workout(
    val address: String,
    val since: Long?,
    val elapsed: Long = 0,
    val ended: Boolean = false,
    val last: Long = 0,
    val count: Int = 0,
    val total: Long = 0,
    val low: Int = Int.MAX_VALUE,
    val high: Int = 0,
    val recent: List<Int> = emptyList(),
    val zones: List<Long> = List(4) { 0L }
) {
    fun duration(now: Long) = elapsed + (since?.let { (now - it).coerceAtLeast(0) } ?: 0)

    fun sample(time: Long, bpm: Int): Workout {
        if (since == null || ended || time <= last || bpm <= 0) return this
        // Attribute only observed intervals. Do not extrapolate across signal losses.
        val delta = time - last
        val previous = recent.lastOrNull() ?: 0
        val zone = when {
            previous < 100 -> 0
            previous < 130 -> 1
            previous < 160 -> 2
            else -> 3
        }
        return copy(last = time, count = count + 1, total = total + bpm,
            low = minOf(low, bpm), high = maxOf(high, bpm), recent = recent.takeLast(59) + bpm,
            zones = if (last == 0L || delta > 10000) zones else zones.mapIndexed { i, ms ->
                if (i == zone) ms + delta else ms
            })
    }
}

internal object Workouts {
    private val current = MutableStateFlow<Workout?>(null)
    val state = current.asStateFlow()

    fun start(address: String) {
        current.update { if (it == null || it.ended) Workout(address, SystemClock.elapsedRealtime()) else it }
    }

    fun sample(address: String, time: Long, bpm: Int) {
        current.update { if (it?.address == address) it.sample(time, bpm) else it }
    }

    fun pause(address: String, end: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        current.update {
            if (it?.address != address || it.ended) it
            else it.copy(since = null, elapsed = it.duration(now), last = 0, ended = end)
        }
    }

    fun resume(address: String) {
        current.update {
            if (it?.address == address && !it.ended && it.since == null)
                it.copy(since = SystemClock.elapsedRealtime()) else it
        }
    }

    fun clear() { current.value = null }
}
