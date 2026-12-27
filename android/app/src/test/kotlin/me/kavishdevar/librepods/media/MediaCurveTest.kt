// SPDX-License-Identifier: GPL-3.0-or-later
package me.kavishdevar.librepods.media

import org.junit.Assert.*
import org.junit.Test

class MediaCurveTest {
    @Test fun manualModeIsFlatAndOffWithoutAProfile() {
        val c = MediaCurve.flat
        assertFalse(c.enabled)
        assertFalse(c.imported)
        for (i in 0..15) assertEquals(0, c.level(i))
        assertEquals(-3.5f, c.setLevel(8, -7).gain(1, 0), 0f)
        assertFalse(c.enable(true).importThresholds(List(16) { 12f })!!.enabled)
    }

    @Test fun bothDirectionsAreSymmetricAndAttenuateTheOppositeEarFirst() {
        for (near in -20..0) for (far in -20..0) {
            val left = MediaCurve.flat.setLevel(0, near).setLevel(8, far)
            val right = MediaCurve.flat.setLevel(8, near).setLevel(0, far)
            var previousNear = near / 2f
            var previousFar = far / 2f
            for (step in 0..60) {
                val a = left.setBalance(-step)
                val b = right.setBalance(step)
                val l = a.gain(0, 0)
                val r = a.gain(1, 0)
                assertEquals(l, b.gain(1, 0), 0f)
                assertEquals(r, b.gain(0, 0), 0f)
                assertTrue(l in previousNear..0f)
                assertTrue(r in -30f..previousFar)
                assertTrue(l - r <= 30f)
                if (step <= 40) {
                    assertEquals(near / 2f, l, 0f)
                    assertEquals((far - step) / 2f, r, 0f)
                }
                if (l > near / 2f) assertEquals(-30f, r, 0f)
                previousNear = l
                previousFar = r
            }
            assertEquals(0f, previousNear, 0f)
            assertEquals(-30f, previousFar, 0f)
        }
    }

    @Test fun balanceAndTrimsResetWithoutLosingTheContour() {
        val c = MediaCurve.flat.importThresholds(List(16) { if (it < 8) 0f else 40f })!!
            .setStrength(20).enable(true)
        assertEquals(-10f, c.gain(0, 0), 0f)
        assertEquals(0f, c.gain(1, 0), 0f)
        val changed = c.setBalance(70).setLevel(0, -10)
        assertEquals(-50..-40, changed.changes(0))
        assertEquals(0..0, changed.changes(1))
        assertArrayEquals(c.encode(), changed.reset().encode())
    }

    @Test fun quantizedCurveAndManualModeRoundTripAtEveryBalancePosition() {
        val base = MediaCurve.flat.setLevel(0, -14).setLevel(15, -7)
        val profile = base.importThresholds(List(16) { 2.5f * it })!!.setStrength(13)
        for (curve in listOf(base, profile)) for (balance in -60..60) {
            val c = curve.setBalance(balance).enable(true)
            val copy = requireNotNull(MediaCurve.decode(c.encode()))
            assertEquals(balance, copy.balance)
            assertEquals(c.imported, copy.imported)
            assertTrue(copy.enabled)
            assertArrayEquals(c.encode(), copy.encode())
        }
    }

    @Test fun badInputAndCorruptSettingsAreRejected() {
        val c = MediaCurve.flat
        assertNull(c.importThresholds(List(15) { 0f }))
        assertNull(c.importThresholds(List(16) { Float.NaN }))
        assertNull(c.importThresholds(List(16) { -21f }))
        assertNull(MediaCurve.decode(c.encode().copyOf(35)))
        for (index in listOf(0, 1, 2, 3, 4, 20)) {
            assertNull(MediaCurve.decode(c.encode().apply { this[index] = 99 }))
        }
    }

    @Test fun routePlaybackAndSessionAreAllRequired() {
        assertEquals(MediaStatus.OFF, MediaPolicy.standby(false, true, false, true, true))
        assertEquals(MediaStatus.WRONG_ROUTE, MediaPolicy.standby(true, false, false, true, true))
        assertEquals(MediaStatus.SUSPENDED, MediaPolicy.standby(true, true, true, true, true))
        assertEquals(MediaStatus.WAITING, MediaPolicy.standby(true, true, false, false, true))
        assertEquals(MediaStatus.UNAVAILABLE, MediaPolicy.standby(true, true, false, true, false))
        assertNull(MediaPolicy.standby(true, true, false, true, true))
    }

    @Test fun channelPairsHaveNeutralCenterAndLfeOnSupportedLayouts() {
        assertFalse(MixerLayout.supported(1))
        assertFalse(MixerLayout.supported(10))
        for (size in listOf(2, 6, 8, 12)) for (i in 0 until size) {
            if (i == 2 || i == 3) assertNull(MixerLayout.side(size, i))
            else assertEquals(i % 2, MixerLayout.side(size, i))
        }
    }
}
