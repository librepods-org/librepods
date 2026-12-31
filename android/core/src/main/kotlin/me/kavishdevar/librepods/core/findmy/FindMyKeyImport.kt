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

import java.time.Instant
import java.util.Base64

/**
 * Importiert Schlüsselmaterial aus einem **beliebig formatierten** Export-Text.
 *
 * Gedacht für Copy-Paste des Blocks, den der PC-Export (OpenTagViewer/FindMy.py) ausgibt –
 * egal ob JSON, Plist-XML oder eine Log-Zeile. Bewusst kein echter JSON-/Plist-Parser:
 * das Format variiert je nach Export-Weg, und ein toleranter Schlüssel/Wert-Scanner ist
 * robuster gegen formatierte Ausgaben mit Zeilenumbrüchen und Einrückung.
 *
 * Unterstützt **mehrere Records** je Text (bei AirPods Pro 3 tauchen Case und Buds oft als
 * getrennte `OwnedBeacons`-Einträge mit eigenem `privateKey` auf).
 */
object FindMyKeyImport {

    /**
     * Erkennt beide Schreibweisen:
     *
     * ```text
     * "privateKey": "<base64>"            JSON
     * <key>privateKey</key><data>…</data>  Plist-XML
     * ```
     */
    private val FIELD = Regex(
        "(privateKey|sharedSecret|secondarySharedSecret|secureLocationsSharedSecret|pairingDate|alignmentDate|productId|name|label|model)" +
            "[\"']?\\s*(?:</key>\\s*<(?:data|string|integer)>\\s*|[:=]\\s*<?[\"']?)" +
            "([A-Za-z0-9+/=:._\\-]{1,})",
        RegexOption.IGNORE_CASE
    )

    private const val PRIVATE_KEY_BYTES = 28
    private const val SECRET_BYTES = 32

    /**
     * Liest alle vollständigen Datensätze aus [text].
     *
     * Datensätze ohne brauchbaren `privateKey`/`sharedSecret` werden verworfen – der
     * Aufrufer bekommt also nur Material, mit dem sich rechnen lässt.
     */
    fun parse(text: String): List<BeaconKeyMaterial> {
        if (text.isBlank()) return emptyList()

        class Pending {
            var privateKey: ByteArray? = null
            var sharedSecret: ByteArray? = null
            var secondary: ByteArray? = null
            var pairingDate: Long? = null
            var alignmentDate: Long? = null
            var productId: Int? = null
            var name: String? = null
            var label: String? = null
            var model: String? = null
        }

        val records = mutableListOf<Pending>()
        var current: Pending? = null
        // Felder, die vor dem ersten privateKey stehen, gehören zum ersten Record.
        val leading = Pending()

        for (match in FIELD.findAll(text)) {
            val key = match.groupValues[1].lowercase()
            val token = match.groupValues[2]

            if (key == "privatekey") {
                current?.let { records += it }
                val fresh = Pending().also { it.privateKey = decodeBytes(token) }
                if (leading.sharedSecret != null) fresh.sharedSecret = leading.sharedSecret
                if (leading.secondary != null) fresh.secondary = leading.secondary
                if (leading.pairingDate != null) fresh.pairingDate = leading.pairingDate
                if (leading.alignmentDate != null) fresh.alignmentDate = leading.alignmentDate
                if (leading.productId != null) fresh.productId = leading.productId
                if (leading.name != null) fresh.name = leading.name
                if (leading.label != null) fresh.label = leading.label
                if (leading.model != null) fresh.model = leading.model
                current = fresh
                continue
            }

            val target = current ?: leading
            when (key) {
                "sharedsecret" ->
                    if (target.sharedSecret == null) target.sharedSecret = decodeBytes(token)

                // Apple nennt das Feld je nach Zubehör `secureLocationsSharedSecret`.
                "secondarysharedsecret", "securelocationssharedsecret" ->
                    if (target.secondary == null) target.secondary = decodeBytes(token)

                "pairingdate" ->
                    if (target.pairingDate == null) target.pairingDate = decodeDate(token)

                "alignmentdate" ->
                    if (target.alignmentDate == null) target.alignmentDate = decodeDate(token)

                "productid" ->
                    if (target.productId == null) target.productId = token.toIntOrNull()

                "name" ->
                    if (target.name == null) target.name = token

                "label" ->
                    if (target.label == null) target.label = token

                "model" ->
                    if (target.model == null) target.model = token
            }
        }
        current?.let { records += it }

        return records.mapNotNull { record ->
            val rawPrivateKey = record.privateKey ?: return@mapNotNull null

            // Original-`OwnedBeacons`-Plists stellen dem eigentlichen `d₀` den Public Key
            // voran. In dem Fall zählen die **letzten** 28 Byte; `matchesPublicKey`
            // verifiziert das später.
            val privateKey = when {
                rawPrivateKey.size == PRIVATE_KEY_BYTES -> rawPrivateKey
                rawPrivateKey.size > PRIVATE_KEY_BYTES ->
                    rawPrivateKey.copyOfRange(
                        rawPrivateKey.size - PRIVATE_KEY_BYTES,
                        rawPrivateKey.size
                    )
                else -> return@mapNotNull null
            }

            val sharedSecret = record.sharedSecret
            if (sharedSecret == null || sharedSecret.size != SECRET_BYTES) return@mapNotNull null
            if (privateKey.all { it == 0.toByte() }) return@mapNotNull null

            BeaconKeyMaterial(
                privateKey = privateKey,
                sharedSecret = sharedSecret,
                secondarySharedSecret = record.secondary?.takeIf { it.size == SECRET_BYTES },
                pairingDateEpochMs = record.pairingDate,
                alignmentDateEpochMs = record.alignmentDate,
                productId = record.productId,
                name = record.name,
                label = record.label,
                model = record.model
            )
        }
    }

    /**
     * Dekodiert einen Token als Hex oder Base64 (Apple speichert `Data` als Base64).
     *
     * Hex wird zuerst geprüft: ein 56-stelliger Hex-String besteht ebenfalls nur aus
     * Base64-tauglichen Zeichen und würde sonst falsch interpretiert.
     */
    internal fun decodeBytes(token: String): ByteArray? {
        val value = token.trim().trim('"', '\'', '<', '>')
        if (value.isEmpty()) return null

        val looksHex = value.length % 2 == 0 &&
            value.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        if (looksHex) {
            return runCatching {
                ByteArray(value.length / 2) { index ->
                    value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
                }
            }.getOrNull()
        }

        return runCatching { Base64.getDecoder().decode(value) }.getOrNull()
    }

    /** Akzeptiert Epoch-Sekunden, Epoch-Millisekunden und ISO-8601. */
    internal fun decodeDate(token: String): Long? {
        val value = token.trim().trim('"', '\'', '<', '>')
        value.toLongOrNull()?.let { numeric ->
            return if (numeric > 10_000_000_000L) numeric else numeric * 1000
        }
        return runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
    }
}
