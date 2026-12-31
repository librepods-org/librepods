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
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Der Import muss die JSON-Form lesen, die die iCloud-Bruecke liefert.
 *
 * Der Fall kam aus einem Geraetelauf: von vier Records wurde genau **einer** importiert, die
 * anderen drei galten als "privateKey/sharedSecret fehlt". Diese Testdatei haelt die Form fest,
 * damit das nicht wieder unbemerkt passiert.
 */
class BridgeJsonImportTest {

    /** Ein Record so, wie `_flatten_beacon` ihn schreibt (kompakt, wie JSONArray.toString()). */
    private fun record(
        identifier: String,
        name: String,
        privateKey: String,
        sharedSecret: String,
        secondary: String?,
        secureLocations: String? = null,
        alignment: String? = null
    ): String = buildString {
        append("{\"identifier\":\"").append(identifier).append("\",")
        append("\"privateKey\":\"").append(privateKey).append("\",")
        append("\"publicKey\":\"BAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\",")
        append("\"sharedSecret\":\"").append(sharedSecret).append("\",")
        append("\"secondarySharedSecret\":").append(secondary?.let { "\"$it\"" } ?: "null").append(',')
        append("\"secureLocationsSharedSecret\":")
            .append(secureLocations?.let { "\"$it\"" } ?: "null").append(',')
        append("\"productId\":8231,\"model\":\"AirPods Pro (3rd generation)\",")
        append("\"pairingDate\":\"2026-12-14T14:18:07.675228+00:00\",")
        append("\"alignmentDate\":").append(alignment?.let { "\"$it\"" } ?: "null").append(',')
        append("\"name\":\"").append(name).append("\",\"emoji\":\"\uD83D\uDE00\"}")
    }

    /** 85 Byte: 57 Byte Public-Key-Praefix plus 28 Byte `d0`. */
    private val privateKey85 = "BIRWYjL6DUtFa+Umbe6n7NjdWvAybu2cPR58fue8YtXCNH20NuX56/ig" +
        "C2XWzJuwjDnpWr5qkaHnOVR3sT6ZO+5h/PaIB3J9nvuv7QRW2a56s7yW1g=="
    private val sharedSecret32 = "PuuWvNvo0tV47UNuKvCbfh39x/7nxpa05Qt9hJ49oC8="
    private val secondary32 = "qSasf6ygDyG6afuG0czoCSIWOEuoqxLoK0Xit4mEfbA="

    @Test
    fun readsEveryRecordOfTheBridgePayload() {
        val payload = "{\"beacons\":[" +
            record("A21DFE65-1709-4291-8A31-12DFA790AB52", "iPhone", privateKey85, sharedSecret32,
                secondary = null, secureLocations = "HHLD4vQKY2JqlDeRqMNJcKZBQc5FiJ1PDTk0jKS8YnU=") + "," +
            record("F62D794F-1638-4A68-B2FB-5C092F4122B9", "right", privateKey85, sharedSecret32,
                secondary = secondary32, alignment = "2026-12-14T14:08:03.059878+00:00") + "," +
            record("8030227D-D2F1-4FCD-A67E-79DA1FFC80BF", "left", privateKey85, sharedSecret32,
                secondary = secondary32, alignment = "2026-12-14T14:18:07.675266+00:00") + "," +
            record("369F7B06-3031-4033-AB0F-9D6E21743BD6", "Case", privateKey85, sharedSecret32,
                secondary = secondary32, alignment = "2026-12-14T14:18:15.427416+00:00") +
            "]}"

        val materials = FindMyKeyImport.parse(payload)

        assertEquals("jeder Record mit Schluesselmaterial muss ankommen", 4, materials.size)
        materials.forEach { material ->
            assertEquals(28, material.privateKey.size)
            assertEquals(32, material.sharedSecret.size)
            assertNotNull("pairingDate fehlt", material.pairingDateEpochMs)
        }
        assertEquals(32, materials[1].secondarySharedSecret?.size)
        assertNotNull("alignmentDate des zweiten Records fehlt", materials[1].alignmentDateEpochMs)
    }
}
