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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeTarget(
    override var isConnected: Boolean = true,
    override var hrmState: BuddyState = BuddyState.INACTIVE,
    override var alertEnabled: Boolean = false,
) : HrmTarget {
    var starts = 0
    var stops = 0
    var startSucceeds = true
    var stopSucceeds = true

    override fun startHr(): Boolean {
        starts++
        if (startSucceeds) hrmState = BuddyState.WAITING
        return startSucceeds
    }

    override fun stopHr(): Boolean {
        stops++
        if (stopSucceeds) hrmState = BuddyState.INACTIVE
        return stopSucceeds
    }
}

class HrmSessionCoordinatorTest {
    private val gymmane = "uid:10001"
    private val other = "uid:10002"
    private val HOUR = 60L * 60 * 1000

    private var now = 0L

    private fun coordinator(target: FakeTarget?) =
        HrmSessionCoordinator(targetProvider = { target }, clockMs = { now }, maxSessionMs = HOUR * 8)

    @Test
    fun requestStartsMonitoringOnceAndReleaseStopsIt() {
        val t = FakeTarget()
        val c = coordinator(t)

        val snap = c.request(gymmane)
        assertEquals(1, t.starts)
        assertTrue(snap.externalSession)
        assertEquals(ExternalHrmState.WAITING, snap.state)

        c.release(gymmane)
        assertEquals(1, t.stops)
        assertEquals(BuddyState.INACTIVE, t.hrmState)
        assertFalse(c.snapshot().externalSession)
    }

    @Test
    fun duplicateRequestsNeverStartASecondSession() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        c.request(gymmane)
        c.request(gymmane)
        assertEquals(1, t.starts)
    }

    @Test
    fun aSessionStartedByTheUserIsNeverStoppedByRelease() {
        val t = FakeTarget(hrmState = BuddyState.ACTIVE)
        val c = coordinator(t)

        val snap = c.request(gymmane)
        assertEquals(0, t.starts)
        assertFalse(snap.externalSession)

        c.release(gymmane)
        assertEquals(0, t.stops)
        assertEquals(BuddyState.ACTIVE, t.hrmState)
    }

    @Test
    fun userTakingOverDuringAnExternalSessionKeepsItRunning() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        c.onManualStart()
        c.release(gymmane)
        assertEquals(0, t.stops)
    }

    @Test
    fun aPackageThatHoldsNoRequestCannotStopAnything() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        c.release(other)
        assertEquals(0, t.stops)
        assertEquals(BuddyState.WAITING, t.hrmState)
    }

    @Test
    fun monitoringStopsOnlyWhenTheLastOwnerReleases() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        c.request(other)
        assertEquals(1, t.starts)

        c.release(gymmane)
        assertEquals(0, t.stops)
        c.release(other)
        assertEquals(1, t.stops)
    }

    @Test
    fun requestWithoutDeviceIsAppliedWhenTheDeviceConnects() {
        val t = FakeTarget(isConnected = false)
        val c = coordinator(t)

        val snap = c.request(gymmane)
        assertEquals(0, t.starts)
        assertEquals(ExternalHrmState.NO_DEVICE, snap.state)

        t.isConnected = true
        c.onTargetConnected()
        assertEquals(1, t.starts)
        assertTrue(c.snapshot().externalSession)
    }

    @Test
    fun reconnectRestartsMonitoringForAnActiveRequest() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)

        // Bluetooth drops: the device resets its state.
        t.isConnected = false
        t.hrmState = BuddyState.INACTIVE
        t.isConnected = true
        c.onTargetConnected()

        assertEquals(2, t.starts)
        assertEquals(BuddyState.WAITING, t.hrmState)
    }

    @Test
    fun reconnectWithoutOwnersDoesNothing() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        c.release(gymmane)
        c.onTargetConnected()
        assertEquals(1, t.starts)
    }

    @Test
    fun releaseWhileDisconnectedDoesNotTryToStopAndClearsOwnership() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        t.isConnected = false
        c.release(gymmane)
        assertEquals(0, t.stops)
        assertFalse(c.snapshot().externalSession)
    }

    @Test
    fun failedStartIsNotRecordedAsAnExternalSession() {
        val t = FakeTarget().apply { startSucceeds = false }
        val c = coordinator(t)
        assertFalse(c.request(gymmane).externalSession)
        c.release(gymmane)
        assertEquals(0, t.stops)
    }

    @Test
    fun failedStopIsRetriedByTheNextRelease() {
        val t = FakeTarget().apply { stopSucceeds = false }
        val c = coordinator(t)
        c.request(gymmane)
        c.release(gymmane)
        assertEquals(1, t.stops)
        assertTrue(c.snapshot().externalSession)

        t.stopSucceeds = true
        c.request(gymmane)
        c.release(gymmane)
        assertEquals(2, t.stops)
        assertFalse(c.snapshot().externalSession)
    }

    @Test
    fun releaseAllStopsAnExternalSessionButNotAUserSession() {
        val external = FakeTarget()
        coordinator(external).also { it.request(gymmane); it.releaseAll() }
        assertEquals(1, external.stops)

        val user = FakeTarget(hrmState = BuddyState.WAITING)
        coordinator(user).also { it.request(gymmane); it.releaseAll() }
        assertEquals(0, user.stops)
    }

    @Test
    fun noTargetMeansNoDeviceAndNoCrash() {
        val c = coordinator(null)
        assertEquals(ExternalHrmState.NO_DEVICE, c.request(gymmane).state)
        assertEquals(setOf(gymmane), c.snapshot().owners)
        assertNull(c.releaseAll().owners.firstOrNull())
    }

    @Test
    fun aManualStopSticksAcrossReconnectsAndRepeatedRequests() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        assertEquals(1, t.starts)

        t.hrmState = BuddyState.INACTIVE
        c.onManualStop()
        assertTrue(c.snapshot().userStopped)

        c.request(gymmane)
        c.onTargetConnected()
        c.request(other)
        assertEquals(1, t.starts)
        assertEquals(BuddyState.INACTIVE, t.hrmState)
    }

    @Test
    fun theUserStartingAgainLiftsTheManualStop() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        t.hrmState = BuddyState.INACTIVE
        c.onManualStop()

        c.onManualStart()
        assertFalse(c.snapshot().userStopped)
        c.request(gymmane)
        assertEquals(2, t.starts)
    }

    @Test
    fun theManualStopEndsWhenEveryRequestIsGone() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        t.hrmState = BuddyState.INACTIVE
        c.onManualStop()
        c.release(gymmane)
        assertFalse(c.snapshot().userStopped)

        c.request(gymmane)
        assertEquals(2, t.starts)
    }

    @Test
    fun aManualStopWithoutAnyRequestChangesNothing() {
        val c = coordinator(FakeTarget())
        c.onManualStop()
        assertFalse(c.snapshot().userStopped)
    }

    @Test
    fun theUserStoppingTellsTheService() {
        val c = coordinator(FakeTarget())
        var told = 0
        c.onUserStopped = { told++ }
        c.onManualStop()
        assertEquals(0, told)
        c.request(gymmane)
        c.onManualStop()
        assertEquals(1, told)
    }

    @Test
    fun monitoringRunByTheAlertSettingIsNeverStoppedByAnApp() {
        val t = FakeTarget(alertEnabled = true)
        val c = coordinator(t)

        val snap = c.request(gymmane)
        assertEquals(1, t.starts)
        assertFalse(snap.externalSession)

        c.release(gymmane)
        assertEquals(0, t.stops)
        assertEquals(BuddyState.WAITING, t.hrmState)
    }

    @Test
    fun theAlertSettingTurnedOnDuringASessionKeepsItRunning() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        assertTrue(c.snapshot().externalSession)

        t.alertEnabled = true
        c.release(gymmane)
        assertEquals(0, t.stops)
        assertFalse(c.snapshot().externalSession)
    }

    @Test
    fun askingAgainDoesNotPushTheDeadlineBack() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        now = 7 * HOUR
        c.request(gymmane)
        assertEquals(HOUR, c.msUntilNextDeadline())

        now = 8 * HOUR
        assertEquals(setOf(gymmane), c.expireDue())
        assertEquals(1, t.stops)
        assertNull(c.msUntilNextDeadline())
    }

    @Test
    fun eachOwnerHasItsOwnDeadline() {
        val t = FakeTarget()
        val c = coordinator(t)
        c.request(gymmane)
        now = 3 * HOUR
        c.request(other)

        now = 8 * HOUR
        assertEquals(setOf(gymmane), c.expireDue())
        assertEquals(0, t.stops)
        assertEquals(3 * HOUR, c.msUntilNextDeadline())

        now = 11 * HOUR
        assertEquals(setOf(other), c.expireDue())
        assertEquals(1, t.stops)
    }

    @Test
    fun nothingExpiresEarly() {
        val c = coordinator(FakeTarget())
        c.request(gymmane)
        now = 8 * HOUR - 1
        assertTrue(c.expireDue().isEmpty())
    }

    @Test
    fun requestsSurviveTheTargetDisappearingAndComingBack() {
        var target: FakeTarget? = FakeTarget()
        val c = HrmSessionCoordinator(targetProvider = { target }, clockMs = { now })
        c.request(gymmane)

        target = null
        assertEquals(setOf(gymmane), c.snapshot().owners)

        val back = FakeTarget()
        target = back
        c.onTargetConnected()
        assertEquals(1, back.starts)
        assertTrue(c.snapshot().externalSession)
    }
}
