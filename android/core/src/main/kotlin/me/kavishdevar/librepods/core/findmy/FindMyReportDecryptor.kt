/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/

package me.kavishdevar.librepods.core.findmy

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Entschluesselt einen `LocationReport` aus `acsnservice/fetch`.
 *
 * **Der Aufbau.** Ein Report ist die Sicht eines fremden Apple-Geraets auf einen Beacon:
 * ephemerer P-224-Public-Key, damit die gemeinsame X-Koordinate berechnet werden kann, und
 * die Koordinaten selbst, mit einem daraus abgeleiteten AES-Schluessel verschluesselt. Der
 * Besitzer kann das nur lesen, weil er `dᵢ` kennt - den privaten Schluessel genau des
 * 15-Minuten-(Primary)- oder 24-Stunden-(Secondary)-Fensters, in dem der Report entstand.
 *
 * **Zwei Laengen, ein Layout.** Es gibt Reports mit 88 und mit 89 Byte. Das zusaetzliche Byte
 * sitzt **hinter dem 4-Byte-Zeitstempel an Index 4**, nicht am Anfang:
 *
 * ```text
 * 88 Byte: [0..3] ts  [4] confidence  [5..61] ephPub(57)  [62..71] encData(10)  [72..87] tag(16)
 * 89 Byte: [0..3] ts  [4] status      [5] confidence  [6..62] ephPub  [63..72] encData  [73..88] tag
 * ```
 *
 * Deshalb wird bei mehr als 88 Byte **Byte 4 entfernt** und danach geprueft, ob das
 * Ephemeral-Public-Key-Byte `0x04` (unkomprimierter Punkt) an der erwarteten Stelle steht.
 * Ein „einfach vorne abschneiden" verschiebt alles um eins und scheitert erst beim GCM-Tag -
 * also an der Stelle, an der die Fehlermeldung nichts mehr ueber die Ursache sagt.
 */
object FindMyReportDecryptor {

    /** Differenz zwischen Apple-Epoche (2001-01-01) und Unix-Epoche, in Sekunden. */
    private const val APPLE_EPOCH_OFFSET_SECONDS = 978_307_200L

    /** `dᵢ` ist ein P-224-Punkt-Abstand: 28 Byte. */
    private const val PRIVATE_KEY_BYTES = 28

    private const val TIMESTAMP_BYTES = 4
    private const val PUBLIC_KEY_BYTES = 57
    private const val ENCRYPTED_BYTES = 10
    private const val TAG_BYTES = 16
    private const val PLAIN_BYTES = 10

    /** Ein entschluesselter Report. */
    data class DecryptedReport(
        val latitude: Double,
        val longitude: Double,
        val horizontalAccuracyMeters: Int,
        val confidence: Int,
        /** Das Status-/Flag-Byte aus der 89-Byte-Variante, sonst 0. */
        val status: Byte,
        val publishedAtEpochMs: Long,
        /** Ob der Report die 89-Byte-Variante war - fuer die Diagnose im Log. */
        val extended: Boolean
    )

    /**
     * @param privateKeyD `dᵢ` des Zeitfensters, 28 Byte
     * @param payload der Report, wie er in `results[].payload` steht
     * @return `null`, wenn der Report nicht zu diesem Schluessel passt oder unvollstaendig ist
     */
    fun decrypt(privateKeyD: ByteArray, payload: ByteArray): DecryptedReport? {
        if (privateKeyD.size != PRIVATE_KEY_BYTES) return null

        val extended = payload.size > 88
        val data = if (extended) {
            // Byte 4 ist das zusaetzliche Status-Byte - dahinter bleibt das Layout gleich.
            ByteArray(payload.size - 1).also {
                payload.copyInto(it, 0, 0, 4)
                payload.copyInto(it, 4, 5, payload.size)
            }
        } else {
            payload
        }

        if (data.size != TIMESTAMP_BYTES + 1 + PUBLIC_KEY_BYTES + ENCRYPTED_BYTES + TAG_BYTES) {
            return null
        }

        val confidence = data[TIMESTAMP_BYTES].toInt() and 0xFF
        val ephemeral = data.copyOfRange(TIMESTAMP_BYTES + 1, TIMESTAMP_BYTES + 1 + PUBLIC_KEY_BYTES)
        if (ephemeral[0] != 0x04.toByte()) return null

        val encryptedStart = TIMESTAMP_BYTES + 1 + PUBLIC_KEY_BYTES
        val encrypted = data.copyOfRange(encryptedStart, encryptedStart + ENCRYPTED_BYTES)
        val tag = data.copyOfRange(encryptedStart + ENCRYPTED_BYTES, data.size)

        val plain = try {
            decryptAes(privateKeyD, ephemeral, encrypted, tag)
        } catch (t: Throwable) {
            // Ein falscher Schluessel scheitert am GCM-Tag - das ist der Normalfall, wenn der
            // Report zu einem anderen Zeitfenster gehoert, und kein Fehler zum Melden.
            return null
        }
        if (plain.size != PLAIN_BYTES) return null

        val latitude = readInt(plain, 0) / 10_000_000.0
        val longitude = readInt(plain, 4) / 10_000_000.0
        val accuracy = plain[8].toInt() and 0xFF
        val status = plain[9]

        val appleSeconds = readInt(data, 0).toLong() and 0xFFFFFFFFL
        return DecryptedReport(
            latitude = latitude,
            longitude = longitude,
            horizontalAccuracyMeters = accuracy,
            confidence = confidence,
            status = status,
            publishedAtEpochMs = (appleSeconds + APPLE_EPOCH_OFFSET_SECONDS) * 1000L,
            extended = extended
        )
    }

    private fun decryptAes(
        privateKeyD: ByteArray,
        ephemeralPublic: ByteArray,
        encrypted: ByteArray,
        tag: ByteArray
    ): ByteArray {
        // ECDH ueber die Kurvenarithmetik von `BeaconRatchet`: `secp224r1` ist auf Android
        // vorhanden, auf dem Desktop-JDK aber nicht - und die Tests muessen auf beiden laufen.
        val shared = BeaconRatchet.sharedSecretX(privateKeyD, ephemeralPublic)
            ?: throw IllegalArgumentException("the ephemeral point is not on P-224")

        // **Der Zaehler kommt aus der KDF, nicht aus dem SharedInfo.** Die Referenz rechnet
        // `sha256(shared ‖ 00000001 ‖ ephPub)`; `BeaconRatchet.kdf` schreibt dieses
        // `00000001` selbst. Ein zusaetzliches Prefix ergab `… ‖ 00000001 ‖ 00000001 ‖ ephPub`
        // - und damit scheiterte jeder echte Report am GCM-Tag, waehrend selbst gebaute
        // Testreports weiter passten (beide Seiten hatten denselben Fehler).
        val derived = BeaconRatchet.kdf(shared, ephemeralPublic, 32)
        val aesKey = derived.copyOfRange(0, 16)
        val iv = derived.copyOfRange(16, 32)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(aesKey, "AES"),
            GCMParameterSpec(128, iv)
        )
        cipher.updateAAD(ByteArray(0))
        cipher.update(encrypted)
        return cipher.doFinal(tag)
    }

    private fun normalise(value: ByteArray, size: Int): ByteArray =
        when {
            value.size == size -> value
            value.size > size -> value.copyOfRange(value.size - size, value.size)
            else -> ByteArray(size).also { value.copyInto(it, size - value.size) }
        }

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    // ------------------------------------------------------------------------------------
    // Nur fuer Tests: einen Report bauen, den `decrypt` wieder lesen muss.
    // ------------------------------------------------------------------------------------

    /**
     * Baut einen Report zu [privateKeyD] - fuer Unit-Tests des Layouts.
     *
     * Der Aufbau ist der Gegenweg von [decrypt]: ephemeres Schluesselpaar erzeugen,
     * gemeinsame X-Koordinate berechnen, KDF, AES-GCM verschluesseln, Felder
     * zusammensetzen. Ein Test, der nur eine feste Bytefolge prueft, wuerde einen falschen
     * Off-by-One im 89-Byte-Fall nicht bemerken - dieser hier schon, weil er beide Wege
     * symmetrisch haelt.
     */
    internal fun buildForTest(
        privateKeyD: ByteArray,
        latitude: Double,
        longitude: Double,
        accuracy: Int,
        status: Int,
        confidence: Int,
        publishedAtEpochMs: Long,
        extended: Boolean,
        ephemeralScalar: ByteArray = randomScalar()
    ): ByteArray {
        val encoded = BeaconRatchet.pointForScalar(ephemeralScalar)
        val shared = BeaconRatchet.sharedSecretX(privateKeyD, encoded)
            ?: throw IllegalArgumentException("the test key is not a valid P-224 scalar")
        // Denselben Weg wie `decrypt`: Zaehler aus der KDF, ephPub als SharedInfo.
        val derived = BeaconRatchet.kdf(shared, encoded, 32)

        val plain = ByteArray(PLAIN_BYTES)
        writeInt(plain, 0, (latitude * 10_000_000.0).toLong().toInt())
        writeInt(plain, 4, (longitude * 10_000_000.0).toLong().toInt())
        plain[8] = accuracy.toByte()
        plain[9] = status.toByte()

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(derived.copyOfRange(0, 16), "AES"),
            GCMParameterSpec(128, derived.copyOfRange(16, 32))
        )
        cipher.updateAAD(ByteArray(0))
        val sealed = cipher.doFinal(plain)               // 10 Byte + 16 Byte Tag
        val encrypted = sealed.copyOfRange(0, ENCRYPTED_BYTES)
        val tag = sealed.copyOfRange(ENCRYPTED_BYTES, sealed.size)

        val appleSeconds = (publishedAtEpochMs / 1000L - APPLE_EPOCH_OFFSET_SECONDS)
        val out = if (extended) {
            ByteArray(89).also {
                writeInt(it, 0, appleSeconds.toInt())
                it[4] = status.toByte()               // das zusaetzliche Byte hinter dem ts
                it[5] = confidence.toByte()
                encoded.copyInto(it, 6)
                encrypted.copyInto(it, 63)
                tag.copyInto(it, 73)
            }
        } else {
            ByteArray(88).also {
                writeInt(it, 0, appleSeconds.toInt())
                it[4] = confidence.toByte()
                encoded.copyInto(it, 5)
                encrypted.copyInto(it, 62)
                tag.copyInto(it, 72)
            }
        }
        return out
    }

    /** Ein zufaelliger Skalar fuer den ephemeren Punkt im Test. */
    internal fun randomScalar(): ByteArray =
        ByteArray(PRIVATE_KEY_BYTES).also { SecureRandom().nextBytes(it) }

    private fun writeInt(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }

}
