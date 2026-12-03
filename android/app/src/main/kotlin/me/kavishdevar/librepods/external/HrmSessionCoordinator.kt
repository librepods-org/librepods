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

package me.kavishdevar.librepods.external

import me.kavishdevar.librepods.core.data.apple.BuddyState

/**
 * The device the coordinator drives. Kept as a tiny interface so the session rules can be unit
 * tested without Bluetooth or Android.
 */
interface HrmTarget {
    val isConnected: Boolean
    val hrmState: BuddyState

    /** The user's "alert" setting: when on, LibrePods itself keeps monitoring running. */
    val alertEnabled: Boolean
    fun startHr(): Boolean
    fun stopHr(): Boolean
}

enum class ExternalHrmState {
    /** A compatible device is connected and heart rate monitoring is off. */
    INACTIVE,

    /** No connected device supports heart rate monitoring (or LibrePods has no device yet). */
    NO_DEVICE,

    /** Monitoring was requested on the device, no valid reading has arrived yet. */
    WAITING,

    /** Readings are arriving. */
    ACTIVE,
}

data class ExternalHrmSnapshot(
    val state: ExternalHrmState,
    /** True when LibrePods started monitoring on behalf of external apps and will stop it again. */
    val externalSession: Boolean,
    /** True when the user turned monitoring off by hand: requests do not restart it until they turn it on. */
    val userStopped: Boolean,
    /** Callers (by uid) that currently hold a request. */
    val owners: Set<String>,
)

/**
 * Decides when external apps may start and stop heart rate monitoring.
 *
 * Rules:
 *  - A start is only sent when monitoring is off. If it is already running (started by the user from
 *    the Heart Rate screen, or by the "alert" setting) it is left alone and is NOT considered an
 *    external session, so releasing never stops it.
 *  - If the "alert" setting is on, whatever runs is never considered external, even if a request got
 *    there first.
 *  - Monitoring is stopped only when the last owner releases AND this coordinator started it.
 *  - A caller that holds no request can never stop anything.
 *  - Requests made while no device is connected are remembered and applied on (re)connection. They
 *    also survive LibrePodsService restarting.
 *  - A manual stop by the user wins: requests and reconnections do not restart monitoring until the
 *    user starts it again, or until every request is gone (the next session starts normally).
 *  - Each owner gets one deadline, set when it first asks. Asking again does not push it back.
 */
class HrmSessionCoordinator(
    private val targetProvider: () -> HrmTarget?,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxSessionMs: Long = DEFAULT_MAX_SESSION_MS,
) {
    private val owners = linkedSetOf<String>()
    private val deadlines = HashMap<String, Long>()
    private var startedByExternal = false
    private var userStopped = false

    /** Called (while holding the lock, so it must not block) when the user stops monitoring by hand during a request. */
    @Volatile
    var onUserStopped: (() -> Unit)? = null

    @Synchronized
    fun request(owner: String): ExternalHrmSnapshot {
        if (owners.add(owner)) deadlines[owner] = clockMs() + maxSessionMs
        if (!userStopped) ensureRunning()
        return snapshot()
    }

    @Synchronized
    fun release(owner: String): ExternalHrmSnapshot {
        if (owners.remove(owner)) {
            deadlines.remove(owner)
            onOwnersChanged()
        }
        return snapshot()
    }

    @Synchronized
    fun releaseAll(): ExternalHrmSnapshot {
        owners.clear()
        deadlines.clear()
        onOwnersChanged()
        return snapshot()
    }

    /** Drops the owners whose deadline has passed and returns them, so they can be told. */
    @Synchronized
    fun expireDue(): Set<String> {
        val now = clockMs()
        val due = owners.filter { (deadlines[it] ?: Long.MAX_VALUE) <= now }.toSet()
        if (due.isEmpty()) return due
        owners.removeAll(due)
        due.forEach { deadlines.remove(it) }
        onOwnersChanged()
        return due
    }

    /** Milliseconds until the next owner expires, or null when nobody holds a request. */
    @Synchronized
    fun msUntilNextDeadline(): Long? =
        deadlines.values.minOrNull()?.let { (it - clockMs()).coerceAtLeast(0L) }

    /** Called every time a device reaches the connected state. */
    @Synchronized
    fun onTargetConnected() {
        if (owners.isEmpty()) {
            startedByExternal = false
            return
        }
        if (!userStopped) ensureRunning()
    }

    /** The user took control from the Heart Rate screen: whatever runs is theirs now. */
    @Synchronized
    fun onManualStart() {
        startedByExternal = false
        userStopped = false
    }

    @Synchronized
    fun onManualStop() {
        startedByExternal = false
        if (owners.isNotEmpty()) {
            userStopped = true
            onUserStopped?.invoke()
        }
    }

    @Synchronized
    fun snapshot(): ExternalHrmSnapshot {
        val target = targetProvider()
        val state = when {
            target == null || !target.isConnected -> ExternalHrmState.NO_DEVICE
            else -> when (target.hrmState) {
                BuddyState.INACTIVE -> ExternalHrmState.INACTIVE
                BuddyState.WAITING -> ExternalHrmState.WAITING
                BuddyState.ACTIVE -> ExternalHrmState.ACTIVE
            }
        }
        return ExternalHrmSnapshot(state, startedByExternal, userStopped, owners.toSet())
    }

    private fun onOwnersChanged() {
        if (owners.isEmpty()) {
            userStopped = false
            stopIfOwned()
        }
    }

    private fun ensureRunning() {
        val target = targetProvider() ?: return
        if (!target.isConnected) return
        if (target.hrmState == BuddyState.INACTIVE && target.startHr()) {
            startedByExternal = !target.alertEnabled
        }
    }

    private fun stopIfOwned() {
        if (!startedByExternal) return
        val target = targetProvider()
        if (target == null || !target.isConnected || target.hrmState == BuddyState.INACTIVE) {
            // Nothing left to stop: the device went away (its state resets on disconnect).
            startedByExternal = false
            return
        }
        if (target.alertEnabled) {
            // The user's alert setting wants it running.
            startedByExternal = false
            return
        }
        // If the stop fails the flag is kept so the next release/disconnect can retry.
        if (target.stopHr()) startedByExternal = false
    }

    companion object {
        /** Safety net: an external request never lasts longer than this, even if the client stays bound. */
        const val DEFAULT_MAX_SESSION_MS = 8L * 60 * 60 * 1000
    }
}
