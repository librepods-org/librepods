/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/

package me.kavishdevar.librepods.core.findmy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * Der 88-/89-Byte-Fall ist die Stelle, an der ein Off-by-One still falsche Koordinaten
 * liefert statt zu scheitern: das zusaetzliche Byte sitzt **hinter dem Zeitstempel**, nicht
 * davor. Deshalb bauen diese Tests beide Varianten und lesen sie zurueck.
 */
class FindMyReportDecryptorTest {

    private val privateKeyD = ByteArray(28).also { SecureRandom().nextBytes(it) }

    private val latitude = 52.520008
    private val longitude = 13.404954
    private val accuracy = 12
    private val confidence = 3
    private val status = 0x40
    private val publishedAt = 1_766_000_000_000L

    @Test
    fun readsTheEightyEightByteLayout() {
        val payload = FindMyReportDecryptor.buildForTest(
            privateKeyD, latitude, longitude, accuracy, status, confidence, publishedAt,
            extended = false
        )
        assertEquals(88, payload.size)

        val report = FindMyReportDecryptor.decrypt(privateKeyD, payload)
        assertNotNull("88-Byte-Report muss lesbar sein", report)
        assertEquals(latitude, report!!.latitude, 1e-6)
        assertEquals(longitude, report.longitude, 1e-6)
        assertEquals(accuracy, report.horizontalAccuracyMeters)
        assertEquals(confidence, report.confidence)
        assertEquals(publishedAt, report.publishedAtEpochMs)
        assertTrue("88-Byte-Variante darf nicht als erweitert gelten", !report.extended)
    }

    @Test
    fun readsTheEightyNineByteLayoutWithTheExtraByteBehindTheTimestamp() {
        val payload = FindMyReportDecryptor.buildForTest(
            privateKeyD, latitude, longitude, accuracy, status, confidence, publishedAt,
            extended = true
        )
        assertEquals(89, payload.size)

        val report = FindMyReportDecryptor.decrypt(privateKeyD, payload)
        assertNotNull("89-Byte-Report muss lesbar sein", report)
        assertEquals(latitude, report!!.latitude, 1e-6)
        assertEquals(longitude, report.longitude, 1e-6)
        assertEquals(accuracy, report.horizontalAccuracyMeters)
        assertEquals("das Confidence-Byte rutscht bei 89 Byte um eins", confidence, report.confidence)
        assertEquals("Status-Byte der erweiterten Variante", status, report.status.toInt() and 0xFF)
        assertEquals(publishedAt, report.publishedAtEpochMs)
        assertTrue(report.extended)
    }

    /**
     * **Der Regressionstest fuer den Doppelzaehler.**
     *
     * Der Bericht wird hier mit der Formel der Referenz gebaut
     * (`sha256(shared ‖ 00000001 ‖ ephPub)`), also **ohne** `BeaconRatchet.kdf`. Vorher bauten
     * Test und Entschluessler denselben Fehler ein - beide hatten den Zaehler zweimal -,
     * sodass die Tests gruen blieben, waehrend jeder echte Report am GCM-Tag scheiterte.
     */
    @Test
    fun decryptsTheReferenceFormat() {
        val ephPub = BeaconRatchet.pointForScalar(FindMyReportDecryptor.randomScalar())
        val shared = BeaconRatchet.sharedSecretX(privateKeyD, ephPub)
        assertNotNull("Testpunkt muss auf der Kurve liegen", shared)

        val symmetric = java.security.MessageDigest.getInstance("SHA-256").digest(
            shared!! + byteArrayOf(0, 0, 0, 1) + ephPub
        )
        val aesKey = symmetric.copyOfRange(0, 16)
        val iv = symmetric.copyOfRange(16, 32)

        val plain = ByteArray(10)
        val latRaw = (52.520008 * 10_000_000.0).toLong().toInt()
        val lonRaw = (13.404954 * 10_000_000.0).toLong().toInt()
        plain[0] = (latRaw ushr 24).toByte(); plain[1] = (latRaw ushr 16).toByte()
        plain[2] = (latRaw ushr 8).toByte(); plain[3] = latRaw.toByte()
        plain[4] = (lonRaw ushr 24).toByte(); plain[5] = (lonRaw ushr 16).toByte()
        plain[6] = (lonRaw ushr 8).toByte(); plain[7] = lonRaw.toByte()
        plain[8] = 12
        plain[9] = 0

        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(aesKey, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, iv)
        )
        cipher.updateAAD(ByteArray(0))
        val sealed = cipher.doFinal(plain)

        val appleSeconds = 1_766_000_000L - 978_307_200L
        val payload = ByteArray(88)
        payload[0] = (appleSeconds ushr 24).toByte(); payload[1] = (appleSeconds ushr 16).toByte()
        payload[2] = (appleSeconds ushr 8).toByte(); payload[3] = appleSeconds.toByte()
        payload[4] = 8                                    // confidence
        ephPub.copyInto(payload, 5)                       // 57 Byte, beginnt mit 0x04
        sealed.copyOfRange(0, 10).copyInto(payload, 62)
        sealed.copyOfRange(10, 26).copyInto(payload, 72)

        val report = FindMyReportDecryptor.decrypt(privateKeyD, payload)
        assertNotNull("Report im Referenzformat muss lesbar sein", report)
        assertEquals(52.520008, report!!.latitude, 1e-6)
        assertEquals(13.404954, report.longitude, 1e-6)
        assertEquals(8, report.confidence)
        assertEquals(1_766_000_000_000L, report.publishedAtEpochMs)
    }

    @Test
    fun rejectsAReportThatBelongsToAnotherWindow() {
        val payload = FindMyReportDecryptor.buildForTest(
            privateKeyD, latitude, longitude, accuracy, status, confidence, publishedAt,
            extended = false
        )
        val otherKey = ByteArray(28).also { SecureRandom().nextBytes(it) }

        assertNull(
            "ein fremder Schluessel darf nicht entschluesseln",
            FindMyReportDecryptor.decrypt(otherKey, payload)
        )
    }

    @Test
    fun rejectsTruncatedOrMalformedPayloads() {
        val payload = FindMyReportDecryptor.buildForTest(
            privateKeyD, latitude, longitude, accuracy, status, confidence, publishedAt,
            extended = false
        )

        assertNull(FindMyReportDecryptor.decrypt(privateKeyD, payload.copyOfRange(0, 40)))

        // Falsches Punkt-Praefix an der erwarteten Stelle.
        val broken = payload.copyOf()
        broken[5] = 0x02
        assertNull(FindMyReportDecryptor.decrypt(privateKeyD, broken))
    }

    @Test
    fun handlesALeadingZeroInTheSharedSecret() {
        // Ein Schluessel, dessen ECDH-X mit einer Null beginnt: `BigInteger` schneidet sie ab,
        // und ohne Auffuellen auf 28 Byte passt der KDF-Input nicht mehr.
        repeat(48) { attempt ->
            val candidate = ByteArray(28).also { SecureRandom().nextBytes(it) }
            val payload = FindMyReportDecryptor.buildForTest(
                candidate, latitude, longitude, accuracy, status, confidence, publishedAt,
                extended = attempt % 2 == 0
            )
            val report = FindMyReportDecryptor.decrypt(candidate, payload)
            assertNotNull("Versuch $attempt muss lesbar sein", report)
            assertEquals(latitude, report!!.latitude, 1e-6)
        }
    }
}
