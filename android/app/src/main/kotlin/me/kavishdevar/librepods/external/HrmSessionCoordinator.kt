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
    /** Packages that currently hold a request. */
    val owners: Set<String>,
)

/**
 * Decides when external apps may start and stop heart rate monitoring.
 *
 * Rules:
 *  - A start is only sent when monitoring is off. If it is already running (started by the user from
 *    the Heart Rate screen, or by the "alert" setting) it is left alone and is NOT considered an
 *    external session, so releasing never stops it.
 *  - Monitoring is stopped only when the last owner releases AND this coordinator started it.
 *  - A package that holds no request can never stop anything.
 *  - Requests made while no device is connected are remembered and applied on (re)connection.
 */
class HrmSessionCoordinator(private val targetProvider: () -> HrmTarget?) {
    private val owners = linkedSetOf<String>()
    private var startedByExternal = false

    @Synchronized
    fun request(owner: String): ExternalHrmSnapshot {
        owners += owner
        ensureRunning()
        return snapshot()
    }

    @Synchronized
    fun release(owner: String): ExternalHrmSnapshot {
        if (!owners.remove(owner)) return snapshot()
        if (owners.isEmpty()) stopIfOwned()
        return snapshot()
    }

    @Synchronized
    fun releaseAll(): ExternalHrmSnapshot {
        owners.clear()
        stopIfOwned()
        return snapshot()
    }

    /** Called every time a device reaches the connected state. */
    @Synchronized
    fun onTargetConnected() {
        if (owners.isEmpty()) {
            startedByExternal = false
            return
        }
        ensureRunning()
    }

    /** The user took control from the Heart Rate screen: whatever runs is theirs now. */
    @Synchronized
    fun onManualStart() {
        startedByExternal = false
    }

    @Synchronized
    fun onManualStop() {
        startedByExternal = false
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
        return ExternalHrmSnapshot(state, startedByExternal, owners.toSet())
    }

    private fun ensureRunning() {
        val target = targetProvider() ?: return
        if (!target.isConnected) return
        if (target.hrmState == BuddyState.INACTIVE && target.startHr()) {
            startedByExternal = true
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
        // If the stop fails the flag is kept so the next release/disconnect can retry.
        if (target.stopHr()) startedByExternal = false
    }
}
