/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.findmy

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Process-wide BLE GATT coordinator for the AirPods Charging Case.
 *
 * The Charging Case accepts only a single concurrent BLE GATT connection, and Android's
 * Fluoride stack returns transient `GATT_ERROR (133)` if two clients open/close GATT or
 * overwrite `OwnerConfigStore` (`random_mac` / `random_ltk`) simultaneously.
 *
 * Priority rules:
 * - [Priority.USER_HIGH] (`CaseSoundPlayer`, `CaseChargingSoundsController`, manual ping)
 *   can preempt any running [Priority.BACKGROUND] session immediately via its registered
 *   abort callback and waits for the 380 ms Bluetooth stack post-close cooldown.
 * - [Priority.BACKGROUND] (periodic or reactive `OwnerKeepAliveManager` ping) yields
 *   immediately if a `USER_HIGH` session is active or queued.
 */
object CaseGattCoordinator {
    private const val TAG = "CaseGattCoordinator"
    const val POST_CLOSE_COOLDOWN_MS = 380L
    /** Safety ceiling: no single Case GATT operation legitimately holds the lease longer than 35 s. */
    private const val MAX_LEASE_AGE_MS = 35_000L

    enum class Priority {
        BACKGROUND,
        USER_HIGH
    }

    data class Lease(
        val owner: String,
        val priority: Priority,
        internal val token: Long,
        internal val acquiredAtElapsedMs: Long = SystemClock.elapsedRealtime()
    )

    private val mutex = Mutex()
    private var nextToken: Long = 1L

    @Volatile
    private var activeLease: Lease? = null

    @Volatile
    private var activeAbortCallback: (() -> Unit)? = null

    @Volatile
    private var lastReleaseElapsedMs: Long = 0L

    @Volatile
    private var pendingUserHighCount: Int = 0

    fun isUserHighActiveOrPending(): Boolean {
        val cur = activeLease
        if (cur != null && (SystemClock.elapsedRealtime() - cur.acquiredAtElapsedMs) > MAX_LEASE_AGE_MS) {
            return pendingUserHighCount > 0
        }
        return pendingUserHighCount > 0 || cur?.priority == Priority.USER_HIGH
    }

    fun currentOwner(): String? = activeLease?.owner

    /**
     * Requests exclusive ownership of the Charging Case BLE GATT slot.
     *
     * - Automatically reclaims any stale lease older than [MAX_LEASE_AGE_MS] so a dropped
     *   callback or cancelled coroutine can never deadlock background Owner pings.
     * - For [Priority.BACKGROUND]: waits up to [waitTimeoutMs] if a short-lived session
     *   (e.g. warm charging-sounds link) is finishing, then yields if still busy.
     * - For [Priority.USER_HIGH]: preempts any active [Priority.BACKGROUND] session via its
     *   [onPreempt] callback, waits up to [waitTimeoutMs] for release, and enforces the
     *   Bluetooth post-close cooldown before returning a [Lease].
     */
    suspend fun acquire(
        owner: String,
        priority: Priority,
        waitTimeoutMs: Long = 4_000L,
        onPreempt: (() -> Unit)? = null
    ): Lease? {
        if (priority == Priority.USER_HIGH) {
            pendingUserHighCount++
        }
        try {
            val deadline = SystemClock.elapsedRealtime() + waitTimeoutMs
            while (true) {
                var preemptFn: (() -> Unit)? = null
                var waitCooldownMs = 0L
                val granted = mutex.withLock {
                    val nowEl = SystemClock.elapsedRealtime()
                    var cur = activeLease
                    if (cur != null && (nowEl - cur.acquiredAtElapsedMs) > MAX_LEASE_AGE_MS) {
                        Log.w(
                            TAG,
                            "Reclaiming stale Case GATT lease held by ${cur.owner} " +
                                "for ${(nowEl - cur.acquiredAtElapsedMs) / 1000}s"
                        )
                        activeLease = null
                        activeAbortCallback = null
                        lastReleaseElapsedMs = nowEl
                        cur = null
                    }
                    when {
                        cur == null -> {
                            val sinceRelease = nowEl - lastReleaseElapsedMs
                            if (lastReleaseElapsedMs > 0L && sinceRelease < POST_CLOSE_COOLDOWN_MS) {
                                waitCooldownMs = POST_CLOSE_COOLDOWN_MS - sinceRelease
                                null
                            } else {
                                val lease = Lease(owner, priority, nextToken++, nowEl)
                                activeLease = lease
                                activeAbortCallback = onPreempt
                                Log.d(TAG, "Lease GRANTED to $owner ($priority, token=${lease.token})")
                                lease
                            }
                        }
                        priority == Priority.BACKGROUND -> {
                            // Wait briefly up to waitTimeoutMs instead of failing immediately
                            // if a short warm link (e.g. CaseChargingSoundsController) is about to close.
                            null
                        }
                        cur.priority == Priority.BACKGROUND -> {
                            preemptFn = activeAbortCallback
                            Log.i(TAG, "Preempting BACKGROUND lease ${cur.owner} for USER_HIGH $owner")
                            null
                        }
                        cur.owner == owner -> {
                            // Same high-priority owner re-entering (e.g., new toggle superseding old)
                            val lease = Lease(owner, priority, nextToken++, nowEl)
                            activeLease = lease
                            activeAbortCallback = onPreempt
                            Log.d(TAG, "Lease RENEWED for $owner (token=${lease.token})")
                            lease
                        }
                        else -> null
                    }
                }
                if (granted != null) return granted
                preemptFn?.let { runCatching { it.invoke() } }
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) {
                    if (priority == Priority.USER_HIGH) {
                        // Force-claim for USER_HIGH if previous background holder stalled
                        return mutex.withLock {
                            val prev = activeLease
                            if (prev?.priority == Priority.BACKGROUND) {
                                Log.w(TAG, "Force-claiming stalled background lease ${prev.owner} for $owner")
                                val lease = Lease(owner, priority, nextToken++, SystemClock.elapsedRealtime())
                                activeLease = lease
                                activeAbortCallback = onPreempt
                                lease
                            } else {
                                Log.w(TAG, "Timed out waiting for Case GATT lease ($owner; held by ${prev?.owner})")
                                null
                            }
                        }
                    }
                    Log.d(TAG, "Background lease timed out for $owner (still busy with ${activeLease?.owner})")
                    return null
                }
                delay(waitCooldownMs.coerceIn(60L, 250L).coerceAtMost(remaining))
            }
        } finally {
            if (priority == Priority.USER_HIGH) {
                pendingUserHighCount = (pendingUserHighCount - 1).coerceAtLeast(0)
            }
        }
    }

    /** Non-suspending preemption notice for synchronous USER_HIGH entry points (e.g. CaseSoundPlayer). */
    fun preemptBackgroundNow(reason: String) {
        val cur = activeLease
        if (cur?.priority == Priority.BACKGROUND) {
            Log.i(TAG, "Immediate background preemption for $reason (aborting ${cur.owner})")
            runCatching { activeAbortCallback?.invoke() }
        }
    }

    /** Releases a previously acquired [Lease] and stamps the post-close cooldown timer. */
    suspend fun release(lease: Lease?) {
        if (lease == null) return
        mutex.withLock {
            if (activeLease?.token == lease.token) {
                activeLease = null
                activeAbortCallback = null
                lastReleaseElapsedMs = SystemClock.elapsedRealtime()
                Log.d(TAG, "Lease RELEASED by ${lease.owner} (token=${lease.token})")
            }
        }
    }

    /** Fire-and-forget release for non-coroutine teardown paths (e.g. onDestroy/close). */
    fun releaseImmediate(lease: Lease?) {
        if (lease == null) return
        if (activeLease?.token == lease.token) {
            activeLease = null
            activeAbortCallback = null
            lastReleaseElapsedMs = SystemClock.elapsedRealtime()
            Log.d(TAG, "Lease RELEASED immediately by ${lease.owner} (token=${lease.token})")
        }
    }
}
