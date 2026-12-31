/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/

package me.kavishdevar.librepods.core.findmy

/**
 * Ein Standort, den Apples Netzwerk zu einem Beacon gemeldet hat.
 *
 * Das ist die Entschlüsselung eines `LocationReport` aus `acsnservice/fetch`. Es gibt
 * **keine** Live-Position: die Reports sind Momentaufnahmen, die ein fremdes Apple-Gerät
 * in der Nähe des Trackers hochgeladen hat. Zwischen Aufnahme und Abruf können Stunden
 * liegen, und die Zahl der Reports hängt davon ab, wie viele Fremdgeräte vorbeikamen.
 *
 * @param confidence Wie viele Fremdgeräte den Beacon im selben Zeitfenster gesehen haben.
 *   Erst ab 2 ist ein Report brauchbar; bei 1 ist der Punkt reines Rauschen.
 */
data class SeekPoint(
    val latitude: Double,
    val longitude: Double,
    val horizontalAccuracyMeters: Double,
    val confidence: Int,
    val publishedAtEpochMs: Long,
    val sourceDescription: String = "Apple Find My"
)

/**
 * Der Schlüsselsatz, mit dem sich die Advertisement-Beacons eines Trackers entschlüsseln
 * lassen.
 *
 * Ein Tracker sendet alle ~15 Minuten einen anderen öffentlichen Schlüssel `Pᵢ`, abgeleitet
 * aus dem Master-Beacon-Key `(d₀, SK₀)`. Ohne `d₀` lässt sich aus einem empfangenen
 * `LocationReport` nichts rekonstruieren — die Koordinaten sind mit dem Shared Secret
 * verschlüsselt, das nur der Besitzer kennt.
 *
 * Deshalb ist [BeaconKeySource] der einzige Engpass des ganzen Features: die Karte selbst
 * ist trivial, die Schlüssel sind es nicht.
 */
data class BeaconKeyMaterial(
    /** Privater P-224-Schlüssel `d₀`, 28 Byte. */
    val privateKey: ByteArray,
    /** Symmetrischer Master-Key `SK₀`, 32 Byte. */
    val sharedSecret: ByteArray,
    /**
     * Zusätzlicher 24-Stunden-Ratchet (`secondarySharedSecret`), 32 Byte, optional.
     *
     * Im Separated-Modus wechseln Apple-Geräte je nach Trennungsdauer zwischen dem
     * Primary- (15 Minuten) und dem Secondary-Key (24 Stunden). Ohne diesen Pfad kann ein
     * Live-Beacon trotz korrekter Krypto nicht matchen.
     */
    val secondarySharedSecret: ByteArray? = null,

    /** Enrollment-Zeitpunkt; Anker für die Berechnung des aktuellen Zeitfensters. */
    val pairingDateEpochMs: Long? = null,

    /** Optionaler Alignment-Zeitpunkt aus dem Export (`KeyAlignmentRecord`). */
    val alignmentDateEpochMs: Long? = null,

    /** Optional accessory product identifier from the BeaconStore export. */
    val productId: Int? = null,

    /** Optional non-secret accessory metadata from the BeaconStore export. */
    val name: String? = null,
    val label: String? = null,
    val model: String? = null
) {
    /** Bezugspunkt für das Ratchet: Alignment, sonst Pairing. */
    val ratchetAnchorEpochMs: Long? get() = alignmentDateEpochMs ?: pairingDateEpochMs

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BeaconKeyMaterial) return false
        return privateKey.contentEquals(other.privateKey) &&
            sharedSecret.contentEquals(other.sharedSecret) &&
            (secondarySharedSecret?.contentEquals(other.secondarySharedSecret ?: ByteArray(0))
                ?: (other.secondarySharedSecret == null)) &&
            pairingDateEpochMs == other.pairingDateEpochMs &&
            alignmentDateEpochMs == other.alignmentDateEpochMs &&
            productId == other.productId &&
            name == other.name && label == other.label && model == other.model
    }

    override fun hashCode(): Int {
        var result = 31 * privateKey.contentHashCode() + sharedSecret.contentHashCode()
        result = 31 * result + (secondarySharedSecret?.contentHashCode() ?: 0)
        result = 31 * result + (pairingDateEpochMs?.hashCode() ?: 0)
        result = 31 * result + (alignmentDateEpochMs?.hashCode() ?: 0)
        result = 31 * result + (productId ?: 0)
        result = 31 * result + (name?.hashCode() ?: 0)
        result = 31 * result + (label?.hashCode() ?: 0)
        result = 31 * result + (model?.hashCode() ?: 0)
        return result
    }
}

/**
 * Woher die Schlüssel kommen.
 *
 * Zwei Implementierungen sind vorgesehen:
 *
 * 1. [CloudKitBeaconKeySource] — liest den `BeaconStore` der angemeldeten Apple-ID über
 *    CloudKit. Das ist der einzige Weg, der ohne Reverse-Engineering der Enrollment-Opcodes
 *    funktioniert, weil die Schlüssel dort bereits liegen: das iPhone hat sie beim
 *    Erst-Pairing erzeugt und in der iCloud-Keychain abgelegt.
 *
 * 2. [SelfProvisionedBeaconKeySource] — eigene Schlüssel, die per BLE auf die AirPods
 *    geschrieben wurden. Blockiert, solange der `4a`-Block nicht vollständig bekannt ist
 *    (dort stecken ~270 Byte Material, deren Aufbau wir nicht kennen).
 */
interface BeaconKeySource {
    /** `true`, wenn diese Quelle aktuell Schlüssel liefern kann. */
    suspend fun isAvailable(): Boolean

    /**
     * Liefert die Schlüssel für den Tracker mit [deviceId] — oder eine leere Liste, wenn
     * die Quelle nichts hat. Eine leere Liste ist **kein** Fehler: ohne angemeldete
     * Apple-ID ist das der Normalfall.
     */
    suspend fun keysFor(deviceId: String): List<BeaconKeyMaterial>
}

/**
 * Platzhalter für den CloudKit-Pfad.
 *
 * Nicht implementiert, und das ist Absicht: der Abruf braucht eine Anisette-gestützte
 * Anmeldung, die Apple seit Oktober 2026 nur noch für Client-Strings akzeptiert, die zur
 * Plattform der Anisette-Machine-ID passen. Ein Android-Client-String wird abgewiesen.
 * Ohne diese Anmeldung gibt es kein `searchPartyToken` und damit keinen Abruf.
 */
class CloudKitBeaconKeySource : BeaconKeySource {
    override suspend fun isAvailable(): Boolean = false

    override suspend fun keysFor(deviceId: String): List<BeaconKeyMaterial> = emptyList()
}

/**
 * Platzhalter für selbst provisionierte Schlüssel.
 *
 * Würde funktionieren, sobald der `4a`-Block vollständig nachgebaut werden kann. Bis dahin
 * liefert die Quelle nichts — sie ist der Ort, an dem der BLE-Pfad später andockt, ohne
 * dass die Karte selbst angefasst werden muss.
 */
class SelfProvisionedBeaconKeySource : BeaconKeySource {
    override suspend fun isAvailable(): Boolean = false

    override suspend fun keysFor(deviceId: String): List<BeaconKeyMaterial> = emptyList()
}
