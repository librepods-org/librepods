package me.kavishdevar.librepods.core.findmy

import me.kavishdevar.librepods.core.findmy.BeaconRatchet.AdvertisementMatch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BeaconRatchetTest {

    private fun material(
        privateKey: ByteArray = ByteArray(28).also { it[27] = 1 },
        sharedSecret: ByteArray = ByteArray(32) { it.toByte() }
    ) = BeaconKeyMaterial(privateKey, sharedSecret)

    @Test
    fun derivesTheSameWindowDeterministically() {
        val material = material()

        val first = BeaconRatchet.deriveRange(material, fromIndex = 0, toIndex = 2)
        val second = BeaconRatchet.deriveRange(material, fromIndex = 0, toIndex = 2)

        assertEquals(3, first.size)
        first.zip(second).forEach { (left, right) ->
            assertEquals(left.index, right.index)
            assertArrayEquals(left.privateKeyD, right.privateKeyD)
            assertArrayEquals(left.idHash, right.idHash)
        }
    }

    @Test
    fun producesAppleSizedKeysAndHashes() {
        val keys = BeaconRatchet.deriveRange(material(), fromIndex = 0, toIndex = 4)

        keys.forEach { key ->
            assertEquals("dᵢ muss 28 Byte lang sein", 28, key.privateKeyD.size)
            assertEquals(
                "advKey muss ${BeaconRatchet.ADV_KEY_BYTES} Byte lang sein",
                BeaconRatchet.ADV_KEY_BYTES,
                key.advKey.size
            )
            // Input des Hashes ist der 28-Byte-advKey, Output die vollen 32 Byte.
            assertEquals(
                "Such-Hash muss ${BeaconRatchet.ID_HASH_BYTES} Byte lang sein",
                BeaconRatchet.ID_HASH_BYTES,
                key.idHash.size
            )
        }
    }

    @Test
    fun matchesPrimaryAdvertisementKeyWithClockDrift() {
        val anchor = 1_700_000_000_000L
        val material = BeaconKeyMaterial(
            privateKey = ByteArray(28).also { it[27] = 1 },
            sharedSecret = ByteArray(32) { it.toByte() },
            pairingDateEpochMs = anchor
        )
        val step = 100
        val expected = BeaconRatchet.deriveRange(material, step, step).single()

        // Die Uhr des Cases läuft zwei Fenster hinterher.
        val now = anchor + step * 15L * 60_000L - 2 * 15L * 60_000L
        val match = BeaconRatchet.matchAdvertisementKey(listOf(material), expected.advKey, now)

        assertEquals(AdvertisementMatch.Kind.PRIMARY, match?.kind)
        assertEquals(step, match?.step)
        assertEquals(2, match?.delta)
        assertEquals(0, match?.materialIndex)
    }

    @Test
    fun matchesSecondaryAdvertisementKey() {
        val anchor = 1_700_000_000_000L
        val material = BeaconKeyMaterial(
            privateKey = ByteArray(28).also { it[27] = 1 },
            sharedSecret = ByteArray(32) { it.toByte() },
            secondarySharedSecret = ByteArray(32) { (it * 7).toByte() },
            pairingDateEpochMs = anchor
        )
        val day = 5
        val expected = BeaconRatchet.deriveSecondaryRange(material, day, day).single()

        val now = anchor + day * 24L * 60L * 60_000L
        val match = BeaconRatchet.matchAdvertisementKey(listOf(material), expected.advKey, now)

        assertEquals(AdvertisementMatch.Kind.SECONDARY, match?.kind)
        assertEquals(day, match?.step)
        assertEquals(0, match?.delta)
    }

    @Test
    fun matchesNearOwnerAddressByMacPrefix() {
        val anchor = 1_700_000_000_000L
        val material = BeaconKeyMaterial(
            privateKey = ByteArray(28).also { it[27] = 1 },
            sharedSecret = ByteArray(32) { it.toByte() },
            pairingDateEpochMs = anchor
        )
        val step = 42
        val derived = BeaconRatchet.deriveRange(material, step, step).single()

        // Near-Owner: MAC = (advKey[0] | 0xC0) ‖ advKey[1..5]
        val mac = ByteArray(6)
        mac[0] = ((derived.advKey[0].toInt() and 0x3F) or 0xC0).toByte()
        System.arraycopy(derived.advKey, 1, mac, 1, 5)

        val match = BeaconRatchet.matchMacPrefix(
            listOf(material),
            mac,
            anchor + step * 15L * 60_000L
        )

        assertEquals(AdvertisementMatch.Kind.PRIMARY, match?.kind)
        assertEquals(step, match?.step)
        assertEquals(0, match?.delta)
    }

    @Test
    fun reportsNoMatchForForeignAdvertisementKey() {
        val material = BeaconKeyMaterial(
            privateKey = ByteArray(28).also { it[27] = 1 },
            sharedSecret = ByteArray(32) { it.toByte() },
            pairingDateEpochMs = 1_700_000_000_000L
        )
        assertNull(
            BeaconRatchet.matchAdvertisementKey(
                listOf(material),
                ByteArray(28) { 0x11 },
                1_700_000_000_000L
            )
        )
    }

    @Test
    fun rotatesTheIdentifierInEveryWindow() {
        val keys = BeaconRatchet.deriveRange(material(), fromIndex = 0, toIndex = 8)
        val distinct = keys.map { it.idHash.toHex() }.toSet()

        assertEquals("jedes Zeitfenster braucht eine eigene Kennung", keys.size, distinct.size)
        keys.forEach { key ->
            assertFalse(
                "privateKeyD darf nicht auf 0 reduziert werden",
                key.privateKeyD.all { it == 0.toByte() }
            )
        }
    }

    @Test
    fun slidingWindowMatchesFullDerivation() {
        val material = material()
        val full = BeaconRatchet.deriveRange(material, fromIndex = 0, toIndex = 6)
        val partial = BeaconRatchet.deriveRange(material, fromIndex = 4, toIndex = 6)

        assertEquals(3, partial.size)
        partial.forEachIndexed { offset, key ->
            val reference = full[4 + offset]
            assertEquals(reference.index, key.index)
            assertArrayEquals(reference.privateKeyD, key.privateKeyD)
            assertArrayEquals(reference.idHash, key.idHash)
        }
    }

    @Test
    fun publicKeySelfCheckRejectsWrongMaterial() {
        val material = material()
        val bogus = ByteArray(28) { 0x42 }

        // d₀·G kann mit diesem Byte-Array nicht übereinstimmen.
        assertFalse(BeaconRatchet.matchesPublicKey(material, bogus))
        assertFalse(BeaconRatchet.matchesPublicKey(material, ByteArray(27)))
    }

    @Test
    fun rejectsWrongKeyMaterialLengths() {
        val invalidPrivate = BeaconKeyMaterial(ByteArray(27), ByteArray(32))
        val invalidSecret = BeaconKeyMaterial(ByteArray(28).also { it[27] = 1 }, ByteArray(31))

        assertFails { BeaconRatchet.deriveRange(invalidPrivate, 0, 0) }
        assertFails { BeaconRatchet.deriveRange(invalidSecret, 0, 0) }
    }

    @Test
    fun expectedBleMacSetsStaticRandomTopBits() {
        val advKey = ByteArray(28) { it.toByte() }
        advKey[0] = 0x1A.toByte() // obere 2 Bits sind 00 -> müssen zu 11 (0xC0) werden
        val mac = BeaconRatchet.expectedBleMac(advKey)

        assertEquals(6, mac.size)
        assertEquals((0x1A or 0xC0).toByte(), mac[0])
        for (i in 1..5) {
            assertEquals(advKey[i], mac[i])
        }
        assertEquals("DA:01:02:03:04:05", BeaconRatchet.formatBleMac(mac))
    }

    @Test
    fun deriveExpectedMacsCoversPreviousCurrentNextWindows() {
        val anchorMs = 1_700_000_000_000L
        val material = material().copy(pairingDateEpochMs = anchorMs)
        val nowMs = anchorMs + 5 * BeaconRatchet.PRIMARY_STEP_MS + 30_000L

        val entries = BeaconRatchet.deriveExpectedMacs(
            material = material,
            nowEpochMs = nowMs,
            primaryHalfWindow = 1
        )

        assertEquals(listOf(4, 5, 6), entries.map { it.step })
        assertEquals(listOf(-1, 0, 1), entries.map { it.delta })
        entries.forEach { entry ->
            assertEquals(
                BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(entry.advKey)),
                entry.macAddress
            )
        }
    }

    @Test
    fun rejectsOutOfRangeArguments() {
        assertFails { BeaconRatchet.deriveRange(material(), -1, 0) }
        assertFails { BeaconRatchet.deriveRange(material(), 3, 2) }
        assertNotEquals(0, BeaconRatchet.deriveRange(material(), 0, 0).size)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun assertFails(block: () -> Unit) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        }
        throw AssertionError("Expected invalid key material to be rejected")
    }
}
