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

package me.kavishdevar.librepods.core.findmy

import org.junit.Assert.assertEquals
import org.junit.Test

class FindMySightingTest {
    private fun sighting(record: String, time: Long, latitude: Double = 1.0) =
        FindMySighting(record, time, latitude, 2.0, accuracyMeters = 10, confidence = 2)

    @Test
    fun keepsOlderCaseLocationWhenOnlyBudsAreReported() {
        val case = sighting("Case", 100)
        val merged = mergeSightings(listOf(case), listOf(sighting("left", 200), sighting("right", 300)))
        assertEquals(listOf("right", "left", "Case"), merged.map { it.record })
        assertEquals(case, merged.last())
    }

    @Test
    fun keepsComponentsSeenInTheSameSecondApart() {
        val merged = mergeSightings(emptyList(), listOf(sighting("left", 100, 1.0), sighting("right", 100, 5.0)))
        assertEquals(1.0, merged.single { it.record == "left" }.latitude, 0.0)
        assertEquals(5.0, merged.single { it.record == "right" }.latitude, 0.0)
    }

    @Test
    fun limitsEachComponentSeparately() {
        val buds = (1L..30L).map { sighting("left", 1000 + it) }
        val merged = mergeSightings(listOf(sighting("Case", 1)), buds, maxPerRecord = 5)
        assertEquals(5, merged.count { it.record == "left" })
        assertEquals(1030L, merged.first().publishedAtEpochMs)
        assertEquals(1, merged.count { it.record == "Case" })
    }

    @Test
    fun ignoresReportsThatAreAlreadyStored() {
        val known = sighting("Case", 100)
        assertEquals(listOf(known), mergeSightings(listOf(known), listOf(known)))
    }
}
