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

/** One decrypted location report, tied to the component ([record]) it belongs to. */
data class FindMySighting(
    val record: String,
    val publishedAtEpochMs: Long,
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Int,
    val confidence: Int,
    val step: Int = -1,
    val extended: Boolean = false
)

/**
 * Adds [fetched] to the [stored] sightings, newest first.
 *
 * The limit applies per component: many reports for one bud must not push out the only known
 * location of the case.
 */
fun mergeSightings(
    stored: List<FindMySighting>,
    fetched: List<FindMySighting>,
    maxPerRecord: Int = 20
): List<FindMySighting> = (fetched + stored)
    .distinctBy { listOf(it.record, it.publishedAtEpochMs, it.latitude, it.longitude) }
    .groupBy { it.record }
    .values
    .flatMap { sightings -> sightings.sortedByDescending { it.publishedAtEpochMs }.take(maxPerRecord) }
    .sortedByDescending { it.publishedAtEpochMs }
