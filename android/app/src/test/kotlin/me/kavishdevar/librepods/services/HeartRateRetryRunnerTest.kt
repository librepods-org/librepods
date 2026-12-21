package me.kavishdevar.librepods.services

import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.data.apple.BuddyState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HeartRateRetryRunnerTest {
    @Test
    fun retriesWithBackoffAndStopsWhenReadingsBecomeActive() = runBlocking {
        var state = BuddyState.INACTIVE
        var starts = 0
        var stops = 0
        val waits = mutableListOf<Long>()
        val runner = HeartRateRetryRunner(wait = {
            waits += it
            state = BuddyState.ACTIVE
        })

        val succeeded = runner.run(
            isWaiting = { state == BuddyState.WAITING },
            isActive = { state == BuddyState.ACTIVE },
            start = {
                starts++
                state = BuddyState.WAITING
                true
            },
            stop = {
                stops++
                state = BuddyState.INACTIVE
                true
            },
            onTimeout = { error("Unexpected timeout") },
        )

        assertTrue(succeeded)
        assertEquals(1, starts)
        assertEquals(listOf(5_000L), waits)
        assertEquals(0, stops)

        state = BuddyState.INACTIVE
        starts = 0
        stops = 0
        waits.clear()
        val retryingRunner = HeartRateRetryRunner(
            retryDelaysMillis = listOf(5_000, 10_000, 20_000),
            finalTimeoutMillis = 5_000,
            wait = {
                waits += it
                if (starts == 3 && it == 20_000L) state = BuddyState.ACTIVE
            },
        )

        val retried = retryingRunner.run(
            isWaiting = { state == BuddyState.WAITING },
            isActive = { state == BuddyState.ACTIVE },
            start = {
                starts++
                state = BuddyState.WAITING
                true
            },
            stop = {
                stops++
                state = BuddyState.INACTIVE
                true
            },
            onTimeout = { error("Unexpected timeout") },
        )

        assertTrue(retried)
        assertEquals(3, starts)
        assertEquals(2, stops)
        assertEquals(listOf(5_000L, 10_000L, 20_000L), waits)
    }

    @Test
    fun exhaustsThreeRetriesAndDoesNotRetryAfterUserStop() = runBlocking {
        var state = BuddyState.INACTIVE
        var starts = 0
        var stops = 0
        var timedOut = false
        val runner = HeartRateRetryRunner(wait = {})

        val succeeded = runner.run(
            isWaiting = { state == BuddyState.WAITING },
            isActive = { state == BuddyState.ACTIVE },
            start = {
                starts++
                state = BuddyState.WAITING
                true
            },
            stop = {
                stops++
                state = BuddyState.INACTIVE
                true
            },
            onTimeout = { timedOut = true },
        )

        assertFalse(succeeded)
        assertEquals(4, starts)
        assertEquals(4, stops)
        assertTrue(timedOut)

        state = BuddyState.INACTIVE
        starts = 0
        stops = 0
        val stoppedByUser = HeartRateRetryRunner(wait = {
            state = BuddyState.INACTIVE
        }).run(
            isWaiting = { state == BuddyState.WAITING },
            isActive = { state == BuddyState.ACTIVE },
            start = {
                starts++
                state = BuddyState.WAITING
                true
            },
            stop = {
                stops++
                state = BuddyState.INACTIVE
                true
            },
            onTimeout = { error("A user stop must cancel retries") },
        )

        assertFalse(stoppedByUser)
        assertEquals(1, starts)
        assertEquals(0, stops)
    }
}
