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
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Minimaler GATT-Client für den Case-Ton.
 *
 * Schreibt `01 00 02` auf `4f860002` (Service `0xFD44`) der Find-My-Verbindung. Der
 * CCCD-Write auf `0x0017` läuft zuerst und ist der Auslöser für den GattService-Hook im
 * Bluetooth-Prozess, der `authReq = AUTHENTICATION_NO_MITM` erzwingt – erst dadurch
 * verschlüsselt der Stack den Link (bzw. stößt die LTK-Injektion aus Stufe 2 an).
 *
 * Alle Status werden hexadezimal geloggt: `0x3D` = MIC Failure, `0x13` = Remote Terminate,
 * `0x08` = Timeout.
 */
class CaseSoundTester(private val context: Context) {

    companion object {
        const val TARGET_MAC = "78:79:84:2C:FD:25"

        val UUID_SVC_FD44: UUID = UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_0002: UUID = UUID.fromString("4f860002-943b-49ef-bed4-2f730304427a")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        val CMD_SOUND_START = byteArrayOf(0x01, 0x00, 0x02)

        /** Apple als Manufacturer-ID (im Advertisement der AirPods/Case). */
        private const val APPLE_COMPANY_ID = 0x004C
        private const val SCAN_DURATION_MS = 15_000L
    }

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log = _log.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private val handler = Handler(Looper.getMainLooper())
    private var scanning = false
    private var bestAddress: String? = null
    private var bestRssi = Int.MIN_VALUE

    /**
     * Gefundene Apple-Geraete als Warteschlange.
     *
     * Nicht jedes Apple-Advertisement mit Manufacturer-ID 0x004C ist der Case – es koennen
     * AirPods, Watch oder fremde Geraete in der Naehe sein. Deshalb wird der Reihe nach
     * verbunden und nur dort weitergearbeitet, wo der Service 0xFD44 existiert.
     */
    private val candidates = ArrayDeque<Pair<String, Int>>()
    private var serviceFound = false

    private fun log(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        _log.value = _log.value + "$stamp  $message"
    }

    fun clear() {
        _log.value = emptyList()
    }

    /**
     * Sucht das Case per BLE-Scan und verbindet danach automatisch.
     *
     * Die Find-My-Adresse rotiert (Apple nutzt dafuer das Static-Random-Format C0–FF).
     * Sobald das iPhone nicht mehr verbunden ist, stimmt die aus dem Capture bekannte
     * Adresse deshalb nicht mehr – gesucht wird darum ueber die Apple-Manufacturer-Daten.
     */
    @SuppressLint("MissingPermission")
    fun scanAndTrigger() {
        close()
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        if (adapter == null || !adapter.isEnabled) {
            log("FEHLER: Bluetooth ist aus")
            return
        }

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            log("FEHLER: kein LE-Scanner verfuegbar")
            return
        }

        bestAddress = null
        bestRssi = Int.MIN_VALUE
        candidates.clear()
        serviceFound = false
        scanning = true
        log("Scan nach Apple-Advertisements (${SCAN_DURATION_MS / 1000} s) …")

        val filters = listOf(
            ScanFilter.Builder().setManufacturerData(APPLE_COMPANY_ID, ByteArray(0), ByteArray(0)).build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        handler.postDelayed({
            stopScan()
            if (candidates.isEmpty()) {
                log("kein Apple-Geraet gefunden – Case in Reichweite und Deckel offen?")
            } else {
                log("${candidates.size} Kandidat(en) – pruefe der Reihe nach auf 0xFD44")
                nextCandidate()
            }
        }, SCAN_DURATION_MS)

        try {
            scanner.startBudgetedScan(filters, settings, scanCallback)
        } catch (t: Throwable) {
            scanning = false
            log("FEHLER beim startScan: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanning) return
        scanning = false
        try {
            context.getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Throwable) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val data = record.getManufacturerSpecificData(APPLE_COMPANY_ID)
            if (data == null || data.isEmpty()) return

            val hex = data.joinToString(" ") { "%02x".format(it) }
            val address = result.device.address
            log("adv $address rssi=${result.rssi} apple=[$hex]")

            if (result.rssi > bestRssi) {
                bestRssi = result.rssi
                bestAddress = address
            }

            // Einmal je Adresse vormerken (neueste RSSI gewinnt).
            val existing = candidates.indexOfFirst { it.first == address }
            if (existing >= 0) {
                if (candidates[existing].second < result.rssi) {
                    candidates[existing] = address to result.rssi
                }
            } else if (candidates.size < 8) {
                candidates.addLast(address to result.rssi)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            log("onScanFailed: errorCode=$errorCode")
        }
    }

    @SuppressLint("MissingPermission")
    fun triggerCaseSound() {
        close()
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        if (adapter == null || !adapter.isEnabled) {
            log("FEHLER: Bluetooth ist aus")
            return
        }

        connect(TARGET_MAC)
    }

    /** Naechsten Kandidaten verbinden; ohne weitere Kandidaten abbrechen. */
    @SuppressLint("MissingPermission")
    private fun nextCandidate() {
        if (candidates.isEmpty()) {
            log("kein Kandidat mit Service 0xFD44 gefunden")
            return
        }
        val (address, rssi) = candidates.removeFirst()
        log("Kandidat $address (rssi=$rssi) – verbinde …")
        connect(address)
    }

    @SuppressLint("MissingPermission")
    private fun connect(address: String) {
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter ?: return
        val device = adapter.getRemoteDevice(address)
        log("Connect LE -> $address (bondState=${device.bondState})")
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        if (gatt == null) log("FEHLER: connectGatt lieferte null")
    }

    @SuppressLint("MissingPermission")
    fun close() {
        stopScan()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
    }

    private val callback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            log("ConnState: state=$newState status=${hex(status)}")
            when {
                newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS -> {
                    log("verbunden, discoverServices()")
                    g.discoverServices()
                }

                newState == BluetoothProfile.STATE_DISCONNECTED -> {
                    log("getrennt (status=${hex(status)})")
                    close()
                    // Noch kein FD44 gefunden? Dann naechsten Kandidaten probieren.
                    if (!serviceFound && candidates.isNotEmpty()) nextCandidate()
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            log("ServicesDiscovered: status=${hex(status)}")
            if (status != BluetoothGatt.GATT_SUCCESS) return

            val characteristic = g.getService(UUID_SVC_FD44)?.getCharacteristic(UUID_CHAR_0002)
            if (characteristic == null) {
                log("dieses Geraet hat kein 0xFD44/4f860002 – naechster Kandidat")
                close()
                nextCandidate()
                return
            }

            val cccd = characteristic.getDescriptor(UUID_CCCD)
            if (cccd == null) {
                log("FEHLER: CCCD (0x2902) an 4f860002 nicht gefunden")
                close()
                nextCandidate()
                return
            }

            serviceFound = true

            val notificationsEnabled = g.setCharacteristicNotification(characteristic, true)
            log("setCharacteristicNotification=$notificationsEnabled")

            // Reihenfolge ist Pflicht: der Stack verarbeitet nur eine Operation gleichzeitig,
            // der Nutzdaten-Write darf erst in onDescriptorWrite starten.
            writeCccd(g, cccd, 0)
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            log("onDescriptorWrite: status=${hex(status)}")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("CCCD-Write fehlgeschlagen – kein Nutzdaten-Write")
                return
            }

            val characteristic = g.getService(UUID_SVC_FD44)?.getCharacteristic(UUID_CHAR_0002)
            if (characteristic == null) {
                log("FEHLER: Charakteristik nach CCCD-Write nicht gefunden")
                return
            }

            val data = CMD_SOUND_START.joinToString(" ") { "%02x".format(it) }
            val requested = g.writeCharacteristic(
                characteristic,
                CMD_SOUND_START,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
            log("writeCharacteristic($data) rc=$requested")
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            log("onCharacteristicWrite(${characteristic.uuid}): status=${hex(status)}")
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val data = characteristic.value ?: return
            onCharacteristicChanged(g, characteristic, data)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val data = value.joinToString(" ") { "%02x".format(it) }
            log("INDICATION(${characteristic.uuid}): $data")
        }
    }

    /**
     * CCCD-Write mit Wiederholung.
     *
     * Direkt nach `onServicesDiscovered` ist die GATT-Queue des Stacks regelmæssig noch
     * beschaeftigt – dann liefert `writeDescriptor` schlicht `false` und es geht **kein**
     * ATT-Paket raus (der Hook feuert dann auch nicht).
     */
    @SuppressLint("MissingPermission")
    private fun writeCccd(g: BluetoothGatt, cccd: BluetoothGattDescriptor, attempt: Int) {
        // Rueckgabe ist ein Int: 0 = BluetoothStatusCodes.SUCCESS, alles andere = Fehler.
        val requested = g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
        log("writeDescriptor(CCCD 02 00) rc=$requested (Versuch ${attempt + 1})")
        if (requested != 0 && attempt < 4) {
            handler.postDelayed({ writeCccd(g, cccd, attempt + 1) }, 300L)
        }
    }

    private fun hex(status: Int): String = "0x%02x".format(status)
}
