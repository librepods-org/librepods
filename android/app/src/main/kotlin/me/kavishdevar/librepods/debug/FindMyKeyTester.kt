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

package me.kavishdevar.librepods.debug

import me.kavishdevar.librepods.core.bluetooth.ble.startBudgetedScan

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Prüft importiertes Schlüsselmaterial live gegen die Advertisements des Geräts.
 *
 * Zwei Wege, je nach Zustand des Trackers:
 *
 * - **Separated** (`0x004C`, Subtyp `12 19`): 25-Byte-Payload, daraus wird zusammen mit der
 *   MAC der 28-Byte-`advKey` rekonstruiert und mit [BeaconRatchet.matchAdvertisementKey]
 *   verglichen.
 * - **Near-Owner** (DULT-Service `0xFCB2`): die MAC-Adresse selbst enthält die ersten
 *   6 Byte des aktuellen Keys (`(advKey[0] | 0xC0) ‖ advKey[1..5]`) – damit lässt sich das
 *   Ratchet sofort prüfen, ohne auf den Separated-Modus zu warten.
 */
class FindMyKeyTester(private val context: Context) {

    companion object {
        private const val APPLE_COMPANY_ID = 0x004C
        private const val APPLE_SUBTYPE_OFFLINE_FINDING = 0x12
        private const val OFFLINE_FINDING_PAYLOAD_LEN = 0x19
        private const val DULT_UUID_16 = 0xFCB2
        private const val SCAN_DURATION_MS = 20_000L

        val UUID_DULT: UUID = UUID.fromString("0000fcb2-0000-1000-8000-00805f9b34fb")

        /** `ScanRecord.getServiceData` erwartet eine [ParcelUuid]. */
        private val DULT_PARCEL: ParcelUuid = ParcelUuid.fromString(UUID_DULT.toString())
    }

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log = _log.asStateFlow()

    private val handler = Handler(Looper.getMainLooper())
    private var scanning = false
    private var materials: List<BeaconKeyMaterial> = emptyList()
    private val alreadyLogged = mutableSetOf<String>()

    private fun log(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        _log.value = _log.value + "$stamp  $message"
    }

    fun clear() {
        _log.value = emptyList()
        alreadyLogged.clear()
    }

    /**
     * Importiert den eingefügten Export-Text und meldet klar, wenn nichts Brauchbares
     * dabei war – statt nur „0 Record(s)“ zu zeigen.
     */
    fun importFrom(text: String) {
        if (text.isBlank()) {
            log("FEHLER: kein Text eingefügt")
            return
        }
        val parsed = me.kavishdevar.librepods.core.findmy.FindMyKeyImport.parse(text)
        if (parsed.isEmpty()) {
            log(
                "FEHLER: keine vollständigen Records – erwartet privateKey (28 B, auch als " +
                    "Public-Key-Präfix) und sharedSecret (32 B)"
            )
            return
        }
        setMaterials(parsed)
    }

    /** Haengt einen mehrzeiligen Fremdbericht (z. B. Python-Smoke-Test) an das Log an. */
    fun appendReport(title: String, report: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val block = mutableListOf("$stamp  $title")
        report.lines().filter { it.isNotBlank() }.forEach { block += "        $it" }
        _log.value = _log.value + block
    }

    fun setMaterials(list: List<BeaconKeyMaterial>) {
        materials = list
        log("Material hinterlegt: ${list.size} Record(s)")
        list.forEachIndexed { index, material ->
            val anchor = material.ratchetAnchorEpochMs
            log(
                "  #$index d₀=${material.privateKey.hexHead()} " +
                    "SK₀=${material.sharedSecret.hexHead()} " +
                    "secondary=${if (material.secondarySharedSecret != null) "ja" else "nein"} " +
                    "anchor=${if (anchor != null) isoDate(anchor) else "fehlt"}"
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun scanAndCompare() {
        if (materials.isEmpty()) {
            log("FEHLER: kein Schlüsselmaterial – zuerst Export einfügen und importieren")
            return
        }
        stop()

        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        if (adapter == null || !adapter.isEnabled) {
            log("FEHLER: Bluetooth ist aus")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            log("FEHLER: kein LE-Scanner verfügbar")
            return
        }

        alreadyLogged.clear()
        scanning = true
        log("Scan (${SCAN_DURATION_MS / 1000} s) – suche 0x004C/0x12 und DULT 0xFCB2 …")

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        handler.postDelayed({
            stop()
            if (!_log.value.any { it.contains("MATCH") }) {
                log("Scan-Ende ohne MATCH – Material/Zeitanker prüfen (Log oben)")
            } else {
                log("Scan-Ende (Treffer gefunden)")
            }
        }, SCAN_DURATION_MS)

        try {
            scanner.startBudgetedScan(null, settings, scanCallback)
        } catch (t: Throwable) {
            scanning = false
            log("FEHLER beim startScan: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!scanning) return
        scanning = false
        try {
            context.getSystemService(BluetoothManager::class.java).adapter
                ?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Throwable) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val mac = result.device.address.toMacBytes() ?: return
            val macText = result.device.address
            val now = System.currentTimeMillis()

            record.getManufacturerSpecificData(APPLE_COMPANY_ID)?.let { mfg ->
                val payload = extractOfflineFindingPayload(mfg) ?: return@let
                val advKey = reconstructAdvertisementKey(mac, payload)

                if (alreadyLogged.add("0x12:$macText")) {
                    log(
                        "0x12 $macText rssi=${result.rssi} status=${payload[0].hex()} " +
                            "advKey=${advKey.hexHead()}…${advKey.hexTail()} erwartet step=${expectedStep(now)}"
                    )
                }

                val match = BeaconRatchet.matchAdvertisementKey(materials, advKey, now)
                if (match != null) {
                    log(
                        "MATCH ${match.kind.name.lowercase()} step=${match.step} " +
                            "(delta=${match.delta}) material#${match.materialIndex} mac=$macText"
                    )
                }
            }

            val dult = record.getServiceData(DULT_PARCEL)
            if (dult != null) {
                if (alreadyLogged.add("dult:$macText")) {
                    log(
                        "DULT $macText rssi=${result.rssi} data=${dult.hex()} erwartet step=${expectedStep(now)}"
                    )
                }
                val match = BeaconRatchet.matchMacPrefix(materials, mac, now)
                if (match != null) {
                    log(
                        "MATCH primary (MAC-Prefix) step=${match.step} (delta=${match.delta}) " +
                            "material#${match.materialIndex} mac=$macText"
                    )
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            log("onScanFailed: errorCode=$errorCode")
        }
    }

    /**
     * Läuft die Apple-TLVs durch statt Index 0 anzunehmen.
     *
     * `getManufacturerSpecificData(0x004C)` liefert die Bytes **nach** `4C 00` und kann
     * mehrere Continuity-Subframes enthalten. Typ `0x12` existiert sowohl als `12 02`
     * (Near-Owner, ohne Key) als auch als `12 19` (Separated, 25 Byte mit Key) – der
     * Längen-Check trennt beide Fälle.
     */
    internal fun extractOfflineFindingPayload(mfgData: ByteArray): ByteArray? {
        var index = 0
        while (index + 1 < mfgData.size) {
            val type = mfgData[index].toInt() and 0xFF
            val length = mfgData[index + 1].toInt() and 0xFF
            val start = index + 2
            if (start + length > mfgData.size) break
            if (type == APPLE_SUBTYPE_OFFLINE_FINDING && length == OFFLINE_FINDING_PAYLOAD_LEN) {
                return mfgData.copyOfRange(start, start + length)
            }
            index = start + length
        }
        return null
    }

    /**
     * Setzt den 28-Byte-Key aus MAC und 25-Byte-Payload zusammen.
     *
     * `advKey[0]` kombiniert die unteren 6 Bit der MAC mit den oberen 2 Bit aus `p[23]`,
     * `advKey[1..5]` kommt aus der MAC, `advKey[6..27]` aus `p[1..22]` (p[0] ist das
     * Status-Byte).
     */
    internal fun reconstructAdvertisementKey(mac: ByteArray, payload: ByteArray): ByteArray {
        require(mac.size == 6) { "MAC muss 6 Byte haben" }
        require(payload.size == OFFLINE_FINDING_PAYLOAD_LEN) {
            "Payload muss $OFFLINE_FINDING_PAYLOAD_LEN Byte haben"
        }

        val advKey = ByteArray(BeaconRatchet.ADV_KEY_BYTES)
        advKey[0] = ((mac[0].toInt() and 0x3F) or ((payload[23].toInt() and 0x03) shl 6)).toByte()
        System.arraycopy(mac, 1, advKey, 1, 5)
        System.arraycopy(payload, 1, advKey, 6, 22)
        return advKey
    }

    /** Erwartetes Zeitfenster für das erste Material – nur fürs Log. */
    private fun expectedStep(now: Long): String {
        val anchor = materials.firstOrNull()?.ratchetAnchorEpochMs ?: return "n/a"
        return ((now - anchor) / (15 * 60 * 1000L)).toString()
    }

    private fun isoDate(epochMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(epochMs))

    private fun String.toMacBytes(): ByteArray? {
        val parts = split(':')
        if (parts.size != 6) return null
        return try {
            ByteArray(6) { parts[it].toInt(16).toByte() }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun ByteArray.hex(): String = joinToString(" ") { "%02x".format(it) }

    private fun ByteArray.hexHead(): String =
        take(4).joinToString("") { "%02x".format(it) }

    private fun ByteArray.hexTail(): String =
        takeLast(4).joinToString("") { "%02x".format(it) }

    private fun Byte.hex(): String = "%02x".format(this)
}
