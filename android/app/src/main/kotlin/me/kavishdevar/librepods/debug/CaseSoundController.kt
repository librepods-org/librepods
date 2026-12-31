package me.kavishdevar.librepods.debug

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial

/**
 * One-shot case-sound dispatcher.
 *
 * Classic Bluetooth is preferred when the known AirPods Classic ACL is connected. Its
 * GATT-over-BR/EDR ATT channel uses PSM 0x001F; the Char1 sound command is intentionally
 * not sent because it requires a fresh Apple attestation. Otherwise OwnerKeepAliveTester
 * performs the dynamic rotating-address BLE setup.
 */
class CaseSoundController(
    private val context: Context,
    private val ownerTester: OwnerKeepAliveTester
) {
    companion object {
        const val CLASSIC_CASE_ADDRESS = "DC:E5:41:68:B6:E7"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    private val _status = MutableStateFlow("Aus")
    val status = _status.asStateFlow()

    @SuppressLint("MissingPermission")
    fun play(materials: List<BeaconKeyMaterial>, slot: OwnerKeepAliveTester.Slot) {
        if (_busy.value) return
        _busy.value = true
        _status.value = "Verbinde …"
        job?.cancel()
        job = scope.launch {
            try {
                val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                val device = adapter?.getRemoteDevice(CLASSIC_CASE_ADDRESS)
                if (adapter != null && device != null && isConnected(device)) {
                    log("Transport: Classic GATT-over-BR/EDR PSM 0x001F")
                    playClassic(adapter, device)
                } else {
                    log("Transport: BLE FD44 owner fallback")
                    _status.value = "BLE FD44 …"
                    ownerTester.setMaterials(materials)
                    ownerTester.startSoundOnly(slot)
                    delay(12_000L)
                }
            } catch (t: Throwable) {
                log("Fehler: " + t.javaClass.simpleName + ": " + (t.message ?: "unbekannt"))
            } finally {
                _busy.value = false
                if (!_status.value.startsWith("Fehler")) _status.value = "Aus"
            }
        }
    }

    fun close() {
        job?.cancel()
        job = null
        ownerTester.close()
        _busy.value = false
        _status.value = "Aus"
    }

    /**
     * Diagnostic action for the Classic ATT channel. It discovers the GATT database over
     * BR/EDR without touching the pairing control point or sending a sound command.
     */
    @SuppressLint("MissingPermission")
    fun inspectClassicGatt() {
        if (_busy.value) return
        _busy.value = true
        _status.value = "Classic GATT …"
        job?.cancel()
        job = scope.launch {
            try {
                val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                    ?: throw IllegalStateException("Bluetooth unavailable")
                val device = adapter.getRemoteDevice(CLASSIC_CASE_ADDRESS)
                if (!isConnected(device)) {
                    throw IllegalStateException("Classic AirPods peer is not connected")
                }
                val result = ClassicGattOverBrEdrClient(adapter, device) { message ->
                    _status.value = message
                }.discover()
                _status.value = result
            } catch (t: Throwable) {
                _status.value = "Classic GATT Fehler: ${t.javaClass.simpleName}: ${t.message ?: "unbekannt"}"
            } finally {
                _busy.value = false
            }
        }
    }

    private suspend fun playClassic(
        adapter: android.bluetooth.BluetoothAdapter,
        device: BluetoothDevice
    ) {
        _status.value = "Classic GATT 0x001F …"
        val result = ClassicGattOverBrEdrClient(adapter, device) { message ->
            _status.value = message
        }.discover()
        _status.value = "$result; Sound benötigt Char1-Attestation"
    }

    @SuppressLint("MissingPermission")
    private fun isConnected(device: BluetoothDevice): Boolean = runCatching {
        BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as Boolean
    }.getOrDefault(false)

    private fun log(message: String) {
        _status.value = message
    }
}
