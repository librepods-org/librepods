package me.kavishdevar.librepods.debug

import me.kavishdevar.librepods.core.bluetooth.ble.startBudgetedScan

import android.annotation.SuppressLint
import me.kavishdevar.librepods.findmy.FindMyBeaconMatcher
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.utils.OwnerConfigStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import org.lsposed.hiddenapibypass.HiddenApiBypass

/** Debug-only encrypted-owner connection. It never writes the FMNA pairing control point. */
class OwnerKeepAliveTester(private val context: Context) {
    enum class Slot { RANDOM, PUBLIC }

    companion object {
        private const val TAG = "OwnerKeepAliveTester"
        private const val APPLE_COMPANY_ID = 0x004C
        private const val FINDING_TYPE = 0x12
        private const val FINDING_LENGTH = 0x19
        private const val SCAN_MS = 10_000L
        private const val HOLD_MS = 4_000L

        val UUID_FD44 = UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb")
        private val DULT_PARCEL = ParcelUuid.fromString("0000fcb2-0000-1000-8000-00805f9b34fb")
        val UUID_CONFIG = UUID.fromString("4f860002-943b-49ef-bed4-2f730304427a")
        val UUID_FALLBACK_SERVICE = UUID.fromString("2ee26cd4-c04e-41ce-905a-b4054f5d1770")
        val UUID_FALLBACK_CHAR = UUID.fromString("71060001-413a-41ea-af86-8cecfa21d057")
        val UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        // The old BLE sound command was not observed on FD44 in the iOS capture.
        private const val APPLE_EPOCH_OFFSET_SECONDS = 978_307_200L
    }

    @Volatile
    private var hiddenApiUnlocked = false

    private fun ensureHiddenApiAccess() {
        if (hiddenApiUnlocked) return
        hiddenApiUnlocked = true
        runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
    }

    /** Creates a BluetoothDevice while preserving the LE address type.
     *  Type 1 is RANDOM, which is required for the rotating 0xFCB2 RPA.
     */
    private fun remoteLeDevice(
        adapter: BluetoothAdapter,
        address: String,
        addressType: Int
    ): BluetoothDevice? {
        ensureHiddenApiAccess()
        return runCatching {
            val method = BluetoothAdapter::class.java.getMethod(
                "getRemoteLeDevice",
                String::class.java,
                Int::class.javaPrimitiveType
            )
            method.isAccessible = true
            method.invoke(adapter, address, addressType) as? BluetoothDevice
        }.onSuccess {
            log("getRemoteLeDevice type=$addressType accepted=${it != null}")
        }.onFailure {
            log("getRemoteLeDevice type=$addressType unavailable; using fallback")
        }.getOrNull()
    }

    private val handler = Handler(Looper.getMainLooper())
    private var materials: List<BeaconKeyMaterial> = emptyList()
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var selectedSlot = Slot.RANDOM
    private var connectionStarted = false
    private var soundOnly = false
    private var controlCharacteristic: BluetoothGattCharacteristic? = null
    private var commandIndex = 0
    private var awaitingIndication = false
    private var controlScanActive = false
    private var controlScanFirstState: String? = null
    private var controlScanLastState: String? = null

    private val publicOwnerCommands: List<ByteArray>
        get() = listOf(
            byteArrayOf(0x01, 0x09, 0x02),
            byteArrayOf(0x01, 0x06, 0x02),
            byteArrayOf(0x01, 0x03, 0x02, 0xC0.toByte(), 0x03),
            byteArrayOf(0x01, 0x27, 0x02),
            byteArrayOf(0x01, 0x07, 0x02, 0x01),
            buildSetUtcCommand()
        )

    // The random/Find-My slot uses the second Apple service, as observed on
    // iOS handle 0x0052.  FD44 is the public-slot control point.
    private val randomOwnerCommands: List<ByteArray>
        get() = listOf(byteArrayOf(0x01, 0x02, 0x08))

    private val ownerCommands: List<ByteArray>
        get() = if (selectedSlot == Slot.RANDOM) randomOwnerCommands else publicOwnerCommands
    private val configExecutor = Executors.newSingleThreadExecutor()
    private val seenAddresses = mutableSetOf<String>()
    private val scanCandidates = ConcurrentHashMap<String, ScanCandidate>()
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs = _logs.asStateFlow()

    fun setMaterials(value: List<BeaconKeyMaterial>) {
        materials = value
    }

    @SuppressLint("MissingPermission")
    fun start(slot: Slot = Slot.RANDOM, sendSound: Boolean = false) {
        close()
        selectedSlot = slot
        if (sendSound) {
            log("Legacy BLE Sound (deprecated): no sound command will be sent")
        }
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            log("Bluetooth/Scanner nicht verfügbar")
            return
        }
        if (slot == Slot.PUBLIC) {
            connectionStarted = true
            connect("78:79:84:2C:FD:25")
            return
        }
        scanning = true
        seenAddresses.clear()
        scanCandidates.clear()
        log("Owner-Scan gestartet: slot=${slot.name.lowercase()} records=${materials.size} " +
            "caseRecords=${materials.count { isCaseMaterial(it) }} timeout=${SCAN_MS / 1000}s")
        candidateMaterials().forEachIndexed { index, material ->
            log(
                "record#$index name=${materialName(material)} productId=${material.productId ?: 0} " +
                    "hasAlignmentDate=${if (material.alignmentDateEpochMs != null) "ja" else "nein"}"
            )
        }
        handler.postDelayed({
            stopScan()
            if (connectionStarted) return@postDelayed
            val captured = scanCandidates.values.toList()
            log("Scan beendet; prüfe ${captured.size} eindeutige BLE-Kandidaten …")
            configExecutor.execute { matchCapturedCandidates(captured) }
        }, SCAN_MS)
        scanner.startBudgetedScan(
            null,
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            scanCallback
        )
    }

    fun startKeepAlive(slot: Slot = Slot.RANDOM) = start(slot, false)

    /** One-shot BLE sound trigger after the dynamic owner CCCD/encryption setup. */
    fun startSoundOnly(slot: Slot = Slot.RANDOM) {
        start(slot, false)
        soundOnly = true
        log("BLE sound fallback armed: waits for 4f860002 CCCD, then sends 01 00 02")
    }

    fun triggerCaseSound(slot: Slot = Slot.RANDOM) = startSoundOnly(slot)

    private var pendingAddress: String? = null

    private fun isCaseMaterial(material: BeaconKeyMaterial): Boolean {
        val metadata = listOf(material.name, material.label, material.model)
            .filterNotNull()
            .joinToString(" ")
            .lowercase()
        return material.productId == 8233 ||
            listOf("case", "ladecase", "8233").any { metadata.contains(it) }
    }

    private fun materialName(material: BeaconKeyMaterial): String =
        material.name ?: material.label ?: material.model ?: "unknown"

    private fun candidateMaterials(): List<BeaconKeyMaterial> =
        materials.sortedWith(compareByDescending { isCaseMaterial(it) })

    private data class ScanCandidate(
        val address: String,
        val mac: ByteArray,
        val finding: ByteArray?,
        val dult: ByteArray?
    )

    @SuppressLint("MissingPermission")
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val address = result.device.address
            val mac = address.toMacBytes() ?: return
            val record = result.scanRecord ?: return
            val dult = record.getServiceData(DULT_PARCEL)
            val mfg = record.getManufacturerSpecificData(APPLE_COMPANY_ID)
            val finding = mfg?.let(::extractFinding)

            if (dult != null) {
                val state = dult.fmnaState()
                if (controlScanActive) {
                    if (controlScanFirstState == null) controlScanFirstState = state
                    controlScanLastState = state
                }
                if (seenAddresses.add(address)) {
                    log(
                        "0xFCB2 seen $address rssi=${result.rssi} " +
                            "state=$state data=${dult.toHex()} records=${materials.size}"
                    )
                }
            }
            if (finding != null && seenAddresses.add("mfg:$address")) {
                log("0x004C/0x12 seen $address rssi=${result.rssi}")
            }

            if (dult != null || finding != null) {
                scanCandidates[address] = ScanCandidate(
                    address = address,
                    mac = mac.copyOf(),
                    finding = finding?.copyOf(),
                    dult = dult?.copyOf()
                )
            }
        }
    }

    private data class MatchedCandidate(
        val candidate: ScanCandidate,
        val match: BeaconRatchet.AdvertisementMatch,
        val material: BeaconKeyMaterial
    )

    private fun matchCapturedCandidates(captured: List<ScanCandidate>) {
        val candidates = candidateMaterials()
        val matches = captured.mapNotNull { candidate ->
            val match = runCatching {
                when {
                    candidate.finding != null -> BeaconRatchet.matchAdvertisementKey(
                        candidates,
                        reconstruct(candidate.mac, candidate.finding),
                        System.currentTimeMillis(),
                        primaryWindow = 96,
                        secondaryWindow = 7
                    )
                    candidate.dult != null -> BeaconRatchet.matchMacPrefix(
                        candidates,
                        candidate.mac,
                        System.currentTimeMillis(),
                        primaryWindow = 96,
                        secondaryWindow = 7
                    )
                    else -> null
                }
            }.getOrNull()
            match?.let {
                MatchedCandidate(candidate, it, candidates[it.materialIndex])
            }
        }

        handler.post {
            if (matches.isEmpty()) {
                log("keine passende Ratchet-MAC gefunden")
                return@post
            }

            matches.forEach { matched ->
                log(
                    "MATCH ${matched.match.kind.name.lowercase()} ${matched.candidate.address} " +
                        "record#${matched.match.materialIndex} " +
                        "(${materialName(matched.material)}) " +
                        "productId=${matched.material.productId ?: 0} " +
                        "step=${matched.match.step} delta=${matched.match.delta}"
                )
            }

            if (connectionStarted) return@post
            val caseMatches = matches.filter { isCaseMaterial(it.material) }
            if (caseMatches.isEmpty()) {
                log("nur Nicht-Case-Matches gefunden; Case bleibt unverbunden")
                return@post
            }

            val selected = caseMatches.first()
            val address = selected.candidate.address
            connectionStarted = true
            pendingAddress = address
            log(
                "Owner-Ziel gewählt: ${materialName(selected.material)} $address " +
                    "preState=${selected.candidate.dult?.fmnaState() ?: "UNKNOWN"}"
            )
            configExecutor.execute {
                val persisted = runCatching {
                    OwnerConfigStore.updateRandomMac(address)
                }.getOrDefault(false)
                handler.post {
                    log("owner config persisted=$persisted")
                    if (connectionStarted && pendingAddress == address) connect(address)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connect(address: String) {
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter ?: return
        val device = if (selectedSlot == Slot.RANDOM) {
            remoteLeDevice(adapter, address, 1) ?: runCatching {
                adapter.getRemoteDevice(address)
            }.getOrNull()
        } else {
            runCatching { adapter.getRemoteDevice(address) }.getOrNull()
        } ?: return
        log(
            "connectGatt TRANSPORT_LE ${maskMac(address)} " +
                "addressType=${if (selectedSlot == Slot.RANDOM) "RANDOM" else "PUBLIC"}"
        )
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private val callback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("disconnected status=0x${status.toString(16)}")
                close()
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val publicControl = g.getService(UUID_FD44)?.getCharacteristic(UUID_CONFIG)
            val randomControl = g.getService(UUID_FALLBACK_SERVICE)?.getCharacteristic(UUID_FALLBACK_CHAR)
            val characteristic = if (soundOnly) {
                // The verified case-sound path is FD44/4f860002, including for a
                // rotating-address connection. The 7106 characteristic is a
                // proximity/keep-alive channel and must not receive the sound command.
                publicControl
            } else if (selectedSlot == Slot.RANDOM) {
                randomControl ?: publicControl
            } else {
                publicControl
            }
            val cccd = characteristic?.getDescriptor(UUID_CCCD)
            if (characteristic == null || cccd == null) {
                log("owner control characteristic/CCCD not found for slot=$selectedSlot")
                close()
                return
            }
            controlCharacteristic = characteristic
            g.setCharacteristicNotification(characteristic, true)
            val requested = g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
            log("CCCD requested rc=$requested slot=$selectedSlot uuid=${characteristic.uuid}")
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            log("CCCD result=0x${status.toString(16)}")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                close()
                return
            }
            commandIndex = 0
            awaitingIndication = false
            if (soundOnly) {
                val sound = byteArrayOf(0x01, 0x00, 0x02)
                val accepted = g.writeCharacteristic(
                    controlCharacteristic ?: return,
                    sound,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                )
                log("BLE write 01 00 02 rc=$accepted")
                if (accepted != BluetoothGatt.GATT_SUCCESS) close()
            } else {
                sendNextOwnerCommand(g)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            log("onCharacteristicWrite(${characteristic.uuid}) status=0x${status.toString(16)}")
            if (soundOnly) {
                handler.postDelayed({ close() }, 1_500L)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid != controlCharacteristic?.uuid) return
            val hex = value.toHex()
            log("FMNA indication uuid=${characteristic.uuid} data=${hex.take(48)} length=${value.size}B")
            if (!awaitingIndication) return

            awaitingIndication = false
            commandIndex++
            if (commandIndex < ownerCommands.size) {
                handler.post { sendNextOwnerCommand(g) }
            } else {
                log("FMNA owner configuration completed")
                handler.postDelayed({ close(); startControlScan() }, HOLD_MS)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendNextOwnerCommand(g: BluetoothGatt) {
        val characteristic = controlCharacteristic
        val command = ownerCommands.getOrNull(commandIndex)
        if (characteristic == null || command == null) {
            log("FMNA owner command state invalid")
            close()
            return
        }

        awaitingIndication = true
        val accepted = g.writeCharacteristic(
            characteristic,
            command,
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        )
        log(
            "FMNA write #${commandIndex + 1}/${ownerCommands.size} " +
                "data=${command.toHex()} rc=$accepted"
        )
        if (accepted != BluetoothGatt.GATT_SUCCESS) {
            awaitingIndication = false
            log("FMNA write rejected; aborting")
            close()
        }
    }

    private fun buildSetUtcCommand(): ByteArray {
        val appleEpochSeconds = (System.currentTimeMillis() / 1000L) - APPLE_EPOCH_OFFSET_SECONDS
        val utc = ByteBuffer.allocate(Long.SIZE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(appleEpochSeconds)
            .array()
        log("Set_UTC encoding=Apple epoch seconds; value length=${utc.size}B")
        return byteArrayOf(0x01, 0x05, 0x02) + utc
    }

    @SuppressLint("MissingPermission")
    fun close() {
        stopScan()
        handler.removeCallbacksAndMessages(null)
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        controlCharacteristic = null
        awaitingIndication = false
        commandIndex = 0
        soundOnly = false
        pendingAddress = null
        connectionStarted = false
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (!scanning) return
        scanning = false
        runCatching {
            context.getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        }
    }

    private fun extractFinding(data: ByteArray): ByteArray? {
        var index = 0
        while (index + 1 < data.size) {
            val type = data[index].toInt() and 0xff
            val length = data[index + 1].toInt() and 0xff
            val start = index + 2
            if (start + length > data.size) return null
            if (type == FINDING_TYPE && length == FINDING_LENGTH) return data.copyOfRange(start, start + length)
            index = start + length
        }
        return null
    }

    private fun reconstruct(mac: ByteArray, payload: ByteArray): ByteArray {
        val key = ByteArray(28)
        key[0] = ((mac[0].toInt() and 0x3f) or ((payload[23].toInt() and 3) shl 6)).toByte()
        System.arraycopy(mac, 1, key, 1, 5)
        System.arraycopy(payload, 1, key, 6, 22)
        return key
    }

    @SuppressLint("MissingPermission")
    private fun startControlScan() {
        val scanner = context.getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner
            ?: return
        connectionStarted = true
        scanning = true
        controlScanActive = true
        controlScanFirstState = null
        controlScanLastState = null
        seenAddresses.clear()
        scanCandidates.clear()
        log("Kontrollscan nach Owner-Trennung gestartet: ${HOLD_MS / 1000}s")
        scanner.startBudgetedScan(
            null,
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            scanCallback
        )
        handler.postDelayed({
            stopScan()
            connectionStarted = false
            controlScanActive = false
            log(
                "Kontrollscan beendet; stateBefore=${controlScanFirstState ?: "UNKNOWN"} " +
                    "stateAfter=${controlScanLastState ?: "UNKNOWN"}"
            )
        }, HOLD_MS)
    }

    private fun ByteArray.fmnaState(): String {
        return when (FindMyBeaconMatcher.isDultNearOwner(this)) {
            true -> "NEAR_OWNER"
            false -> "SEPARATED"
            else -> "UNKNOWN"
        }
    }

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun String.toMacBytes(): ByteArray? = runCatching {
        split(':').takeIf { it.size == 6 }?.map { it.toInt(16).toByte() }?.toByteArray()
    }.getOrNull()

    private fun maskMac(value: String): String {
        val normalized = value.replace(":", "").uppercase()
        return if (normalized.length == 12) "${normalized.take(4)}…${normalized.takeLast(4)}" else "redacted"
    }

    private fun log(message: String) {
        _logs.value = (_logs.value + message).takeLast(40)
        Log.i(TAG, message)
    }
}
