package me.kavishdevar.librepods.services

import kotlinx.coroutines.delay

internal class HeartRateRetryRunner(
    private val retryDelaysMillis: List<Long> = listOf(5_000, 10_000, 20_000),
    private val finalTimeoutMillis: Long = 5_000,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun run(
        isWaiting: () -> Boolean,
        isActive: () -> Boolean,
        start: () -> Boolean,
        stop: () -> Boolean,
        onTimeout: () -> Unit,
        startInitially: Boolean = true,
    ): Boolean {
        if (startInitially && !start()) return false

        for (retryDelay in retryDelaysMillis) {
            wait(retryDelay)
            if (isActive()) return true
            if (!isWaiting()) return false

            stop()
            if (!isWaiting()) return false
            if (!start() && !isWaiting()) return false
        }

        wait(finalTimeoutMillis)
        if (isActive()) return true
        if (!isWaiting()) return false

        stop()
        onTimeout()
        return false
    }
}
