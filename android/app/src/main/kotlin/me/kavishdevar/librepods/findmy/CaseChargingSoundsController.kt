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

package me.kavishdevar.librepods.findmy



import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.utils.OwnerConfigStore
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class CaseChargingSoundsPhase {
    IDLE,
    SCANNING,
    CONNECTING,
    DISCOVERING,
    ENABLING_CCCD,
    READING,
    WRITING,
    SYNCED,
    ERROR
}

data class CaseChargingSoundsState(
    val enabled: Boolean? = null,
    val pendingEnabled: Boolean? = null,
    val isSyncedWithCase: Boolean = false,
    val isLinkWarm: Boolean = false,
    val isBusy: Boolean = false,
    val phase: CaseChargingSoundsPhase = CaseChargingSoundsPhase.IDLE,
    val bluetoothEnabled: Boolean = true,
    val hasPermissions: Boolean = true,
    val hasBeaconKeys: Boolean = false,
    val ownerBridgeArmed: Boolean = false,
    val targetMac: String? = null,
    val lastSentHex: String = "–",
    val lastReceivedHex: String = "–",
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val debugLogs: List<String> = emptyList()
)

/**
 * BLE GATT controller for **Case Charging Sounds** (`Enable Charging Case Sounds` / `SetSilentMode`).
 *
 * Protocol behavior verified against iOS captures and the corresponding case implementation:
 *
 * - **Channel:** Encrypted BLE GATT to the Charging Case's rotating Find-My Random MAC using the
 *   rotating Owner LTK (`IK_i = X9.63-KDF(SKN_i, "intermediate", 32)` → `LTK_i = X9.63-KDF(IK_i, "connect", 16)`).
 * - **Service UUID:** `2ee26cd4-c04e-41ce-905a-b4054f5d1770`
 * - **Characteristic UUID:** `71060001-413a-41ea-af86-8cecfa21d057` (CCCD `0x2902` = `02 00` Indications)
 * - **GET status:** `01 02 08` → Indication `01 03 08 <silent>`
 *   - `<silent> = 00` → Charging Case Sounds **ON** (`enabled = true`)
 *   - `<silent> = 01` → Charging Case Sounds **OFF / Silent** (`enabled = false`)
 * - **SET status:**
 *   - Sounds **ON** (`SetSilentMode enable=no`): `01 00 08 00`
 *   - Sounds **OFF** (`SetSilentMode enable=yes`): `01 00 08 01`
 *   - ACK Indication: `01 01 08 00 00` (`status == 0x0000`), followed by GET `01 02 08` verification.
 *
 * Keeps the encrypted GATT session warm for 20 seconds of inactivity (matching iOS `0x0052`
 * behavior so rapid ON/OFF toggles complete in ~120 ms) and serializes `writeCharacteristic`
 * calls strictly on `onCharacteristicWrite` so Android's `BluetoothGatt` busy lock is never hit.
 */
class CaseChargingSoundsController(context: Context) {

    companion object {
        private const val TAG = "CaseChargingSounds"
        private const val SCAN_TIMEOUT_MS = 5_000L
        private const val CONNECT_TIMEOUT_MS = 8_000L
        private const val DISCOVER_TIMEOUT_MS = 12_000L
        private const val DIRECT_REUSE_CONNECT_TIMEOUT_MS = 3_500L
        private const val CCCD_TIMEOUT_MS = 10_000L
        private const val OP_TIMEOUT_MS = 12_000L
        private const val PREP_TIMEOUT_MS = 10_000L
        private const val WIDE_SEARCH_MIN_RSSI = -84
        private const val WIDE_SEARCH_MAX_PER_SCAN = 8
        // Close warm link just before AirPods Case throttles BLE interval to 1584 (2.0s/pkt at ~5s idle)
        private const val IDLE_KEEPALIVE_MS = 4_500L
        private const val DIRECT_MAC_REUSE_TTL_MS = 12 * 60_000L
        private const val SHARED_MAC_REUSE_TTL_MS = 15 * 60_000L
        private const val TABLE_CACHE_TTL_MS = 5 * 60_000L
        private const val GATT_CLOSE_COOLDOWN_MS = 380L
        private const val OWNER_LL_SETTLE_MS = 120L
        private const val MAX_SAME_CANDIDATE_RF_RETRIES = 1
        private const val MAX_FULL_CYCLE_RETRIES = 1

        private const val STAGE2_FLAG_PATH = "/data/misc/bluetooth/librepods_stage2"
        private const val LTK_PREFS = "case_owner_ltk_sync"
        private const val KEY_LEARNED_STEP = "learned_step"
        private const val KEY_LEARNED_AT_MS = "learned_at_ms"

        private const val STATE_PREFS = "case_charging_sounds_prefs"
        private const val KEY_LAST_ENABLED = "last_enabled"

        val UUID_SVC_CASE_SOUND: UUID = UUID.fromString("2ee26cd4-c04e-41ce-905a-b4054f5d1770")
        val UUID_CHAR_CASE_SOUND: UUID = UUID.fromString("71060001-413a-41ea-af86-8cecfa21d057")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Command framing verified against iOS protocol captures.
        val CMD_GET_SILENT_MODE = byteArrayOf(0x01, 0x02, 0x08)
        val CMD_SET_SOUNDS_ON = byteArrayOf(0x01, 0x00, 0x08, 0x00)   // SilentMode = false
        val CMD_SET_SOUNDS_OFF = byteArrayOf(0x01, 0x00, 0x08, 0x01)  // SilentMode = true

        @Volatile
        private var hiddenApiUnlocked = false

        @Volatile
        private var sharedInstance: CaseChargingSoundsController? = null

        /**
         * Shared process-wide controller so LibrePods UI, ColorOS fallback, and native ColorOS
         * IPC never fight over the Case's single BLE GATT slot or `OwnerConfigStore`.
         */
        fun getInstance(context: Context): CaseChargingSoundsController {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: CaseChargingSoundsController(context.applicationContext).also {
                    sharedInstance = it
                }
            }
        }
    }

    private sealed class Operation {
        data object ReadState : Operation()
        data class SetEnabled(val enabled: Boolean) : Operation()
    }

    private data class DerivedCaseLtk(
        val step: Int,
        val label: String,
        val ltk: ByteArray
    )

    private val appContext = context.applicationContext
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<CaseChargingSoundsState> = _state.asStateFlow()

    private var activeGatt: BluetoothGatt? = null
    private var activeGattLease: CaseGattCoordinator.Lease? = null
    private var activeChar: BluetoothGattCharacteristic? = null
    private var linkEncryptedAndReady: Boolean = false
    private var activeOperation: Operation? = null
    private var queuedUserOperation: Operation.SetEnabled? = null
    private var writeInFlight: Boolean = false
    private var queuedNextWrite: ByteArray? = null
    private var pendingAckHex: String? = null
    private var didRetryOnWarmDrop: Boolean = false
    private var reachedConnected: Boolean = false
    private var reachedCccdWrite: Boolean = false
    private var sameCandidateConnectRetries: Int = 0
    private var fullCycleRetries: Int = 0
    private var lastGattCloseAtMs: Long = 0L

    private var pendingCandidates: ArrayDeque<DerivedCaseLtk> = ArrayDeque()
    private var currentCandidate: DerivedCaseLtk? = null
    private var targetDevice: BluetoothDevice? = null
    private var targetMac: String? = null

    // Fast-path caches so follow-up toggles skip 3-4s BLE scan and 1s key table rebuild
    @Volatile
    private var cachedTable: FindMyBeaconMatcher.BeaconTargetTable? = null
    @Volatile
    private var cachedTableAtMs: Long = 0L
    private var lastVerifiedDevice: BluetoothDevice? = null
    private var lastVerifiedMac: String? = null
    private var lastVerifiedStep: Int? = null
    private var lastVerifiedAtMs: Long = 0L
    private var tryingDirectReuseMac: Boolean = false

    private var sessionToken: Int = 0
    private var timeoutJob: Job? = null
    private var idleCloseJob: Job? = null
    private var scanJob: Job? = null
    private var wideSearchJobs = mutableListOf<Job>()
    private var directFallbackQueue: ArrayDeque<String> = ArrayDeque()
    private var tryingDirectFallbackMac: Boolean = false
    private var activeScanCallback: ScanCallback? = null
    @Volatile
    private var prereqsChecked: Boolean = false

    init {
        refreshPrerequisites()
    }

    private fun loadInitialState(): CaseChargingSoundsState {
        val prefs = appContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
        val cached = if (prefs.contains(KEY_LAST_ENABLED)) {
            prefs.getBoolean(KEY_LAST_ENABLED, true)
        } else {
            null
        }
        return CaseChargingSoundsState(
            enabled = cached,
            bluetoothEnabled = bluetoothManager?.adapter?.isEnabled == true,
            hasPermissions = hasRequiredBluetoothPermissions()
        )
    }

    fun refreshPrerequisites() {
        scope.launch {
            val btOn = bluetoothManager?.adapter?.isEnabled == true
            val hasPerm = hasRequiredBluetoothPermissions()
            val (armed, hasKeys) = withContext(Dispatchers.IO) {
                val bridge = checkOwnerBridgeArmed()
                val table = FindMyBeaconMatcher.loadAndDeriveTable(appContext)
                cachedTable = table
                cachedTableAtMs = SystemClock.elapsedRealtime()
                val caseRec = table.records.firstOrNull { it.kind == NearbyTargetKind.CASE }
                val seed = caseRec?.primarySecrets?.firstOrNull()?.second
                if (caseRec != null && seed != null) {
                    val step = loadLearnedOwnerStep(System.currentTimeMillis())
                        ?: estimateWallClockPrimaryStep(caseRec, System.currentTimeMillis())
                    if (step != null && step > 0) {
                        runCatching { BeaconRatchet.deriveSymmetricKey(seed, (step - 2).coerceAtLeast(0)) }
                    }
                }
                bridge to table.hasKeys
            }
            prereqsChecked = true
            _state.value = _state.value.copy(
                bluetoothEnabled = btOn,
                hasPermissions = hasPerm,
                ownerBridgeArmed = armed,
                hasBeaconKeys = hasKeys
            )
        }
    }

    /** Connects (or reuses warm encrypted link), queries `01 02 08`, and updates state. */
    fun refreshState() {
        // Never abort an in-flight read or user write just because a UI mounted/resumed!
        if (activeOperation != null) {
            appendLog("Skipping redundant refreshState (operation already in flight)")
            return
        }
        runOperation(Operation.ReadState, allowRetryOnDrop = true)
    }

    /** Writes `01 00 08 00` (ON) or `01 00 08 01` (OFF), waits for ACK, verifies via `01 02 08`. */
    fun setCaseChargingSoundsEnabled(enabled: Boolean) {
        val op = Operation.SetEnabled(enabled)
        // If we are currently scanning/connecting/discovering for a ReadState (or earlier SetEnabled),
        // seamlessly upgrade activeOperation in-place instead of tearing down GATT (avoids GATT 133!).
        if (activeOperation != null && !linkEncryptedAndReady) {
            activeOperation = op
            queuedUserOperation = null
            fullCycleRetries = 0
            appendLog("Upgraded in-flight connect op to SetEnabled($enabled)")
            _state.value = _state.value.copy(
                pendingEnabled = enabled,
                isBusy = true,
                statusMessage = if (enabled) {
                    "Turning on Charging Case sounds…"
                } else {
                    "Muting Charging Case sounds…"
                },
                errorMessage = null
            )
            return
        }
        // If a write/read is actively executing on the encrypted link, queue the latest user intent!
        if (activeOperation != null && linkEncryptedAndReady) {
            queuedUserOperation = op
            appendLog("Queued SetEnabled($enabled) behind active link operation")
            _state.value = _state.value.copy(
                pendingEnabled = enabled,
                isBusy = true,
                statusMessage = if (enabled) {
                    "Turning on Charging Case sounds…"
                } else {
                    "Muting Charging Case sounds…"
                },
                errorMessage = null
            )
            return
        }
        fullCycleRetries = 0
        runOperation(op, allowRetryOnDrop = true)
    }

    /** Disconnects only when idle (safe to call from individual screens' `ON_PAUSE` / `onDispose`). */
    fun disconnectIfIdle() {
        if (activeOperation != null || queuedUserOperation != null) return
        teardownGattOnly()
        _state.value = _state.value.copy(isLinkWarm = false)
    }

    /** Disconnects any warm idle link immediately. */
    fun disconnectIdle() {
        sessionToken++
        activeOperation = null
        queuedUserOperation = null
        teardownAll()
        _state.value = _state.value.copy(
            isLinkWarm = false,
            isBusy = false,
            pendingEnabled = null
        )
    }

    fun close() {
        if (this === sharedInstance) {
            disconnectIfIdle()
            return
        }
        sessionToken++
        activeOperation = null
        queuedUserOperation = null
        teardownAll()
        scope.cancel()
    }

    @SuppressLint("MissingPermission")
    private fun runOperation(op: Operation, allowRetryOnDrop: Boolean) {
        val btOn = bluetoothManager?.adapter?.isEnabled == true
        val hasPerm = hasRequiredBluetoothPermissions()
        if (!btOn) {
            _state.value = _state.value.copy(
                bluetoothEnabled = false,
                phase = CaseChargingSoundsPhase.ERROR,
                isBusy = false,
                pendingEnabled = null,
                errorMessage = "Bluetooth is turned off."
            )
            return
        }
        if (!hasPerm) {
            _state.value = _state.value.copy(
                hasPermissions = false,
                phase = CaseChargingSoundsPhase.ERROR,
                isBusy = false,
                pendingEnabled = null,
                errorMessage = "Bluetooth Scan/Connect permissions are missing."
            )
            return
        }

        idleCloseJob?.cancel()
        idleCloseJob = null
        didRetryOnWarmDrop = !allowRetryOnDrop

        val pendingTarget = (op as? Operation.SetEnabled)?.enabled
        val actionLabel = when (op) {
            Operation.ReadState -> "Syncing with Charging Case…"
            is Operation.SetEnabled -> if (op.enabled) {
                "Turning on Charging Case sounds…"
            } else {
                "Muting Charging Case sounds…"
            }
        }

        // Fast path: reuse already-connected, already-encrypted GATT session! (~120 ms total!)
        val warmGatt = activeGatt
        val warmChar = activeChar
        if (warmGatt != null && warmChar != null && linkEncryptedAndReady && !writeInFlight) {
            val token = sessionToken
            activeOperation = op
            pendingAckHex = null
            queuedNextWrite = null
            _state.value = _state.value.copy(
                bluetoothEnabled = true,
                hasPermissions = true,
                pendingEnabled = pendingTarget,
                isBusy = true,
                phase = if (op is Operation.ReadState) {
                    CaseChargingSoundsPhase.READING
                } else {
                    CaseChargingSoundsPhase.WRITING
                },
                statusMessage = actionLabel,
                errorMessage = null
            )
            appendLog("Reusing warm encrypted link to ${targetMac ?: "Case"}")
            runCatching { warmGatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
            armOperationTimeout(token, OP_TIMEOUT_MS)
            executeOperationOnReadyLink(warmGatt, warmChar, op, token)
            return
        }

        // Cold path: preempt any background OwnerKeepAlive ping immediately so the Case stops being
        // held in a background GATT connection and answers our connect / scan right away!
        CaseGattCoordinator.preemptBackgroundNow("CaseChargingSoundsController")
        teardownAll()
        val token = ++sessionToken
        activeOperation = op
        pendingAckHex = null
        queuedNextWrite = null
        writeInFlight = false
        reachedConnected = false
        reachedCccdWrite = false
        sameCandidateConnectRetries = 0
        directFallbackQueue.clear()
        tryingDirectFallbackMac = false

        _state.value = _state.value.copy(
            bluetoothEnabled = true,
            hasPermissions = true,
            pendingEnabled = pendingTarget,
            phase = CaseChargingSoundsPhase.SCANNING,
            isBusy = true,
            isLinkWarm = false,
            statusMessage = actionLabel,
            errorMessage = null
        )

        scope.launch {
            val (armed, hasKeys) = if (prereqsChecked) {
                _state.value.ownerBridgeArmed to _state.value.hasBeaconKeys
            } else {
                withContext(Dispatchers.IO) {
                    checkOwnerBridgeArmed() to FindMyBeaconMatcher.loadAndDeriveTable(appContext).hasKeys
                }.also { (a, k) ->
                    prereqsChecked = true
                    _state.value = _state.value.copy(ownerBridgeArmed = a, hasBeaconKeys = k)
                }
            }
            if (token != sessionToken) return@launch

            if (!hasKeys) {
                fail(token, "Import Find My keys first to connect to the Charging Case.")
                return@launch
            }
            if (!armed) {
                fail(token, "Owner BLE bridge (Stage 2) is not active.")
                return@launch
            }

            // Fast-path: try direct connect FIRST using either our in-memory verified MAC (<12m)
            // OR the shared persisted Case MAC from OwnerKeepAlive (<15m, or 24h secondary MAC)!
            // Skips the 2-6s BLE scan completely; if the Case rotated its MAC, a crisp 3.5s
            // timeout falls back seamlessly to a fresh BLE scan.
            val nowEl = SystemClock.elapsedRealtime()
            val reuseDev = lastVerifiedDevice
            val reuseMac = lastVerifiedMac
            val reuseStep = lastVerifiedStep
            if (reuseDev != null && reuseMac != null &&
                (nowEl - lastVerifiedAtMs) <= DIRECT_MAC_REUSE_TTL_MS
            ) {
                tryingDirectReuseMac = true
                appendLog("Direct reconnect to verified MAC $reuseMac (${(nowEl - lastVerifiedAtMs) / 1000}s old)")
                beginEncryptedConnect(reuseDev, reuseMac, reuseStep, token)
            } else {
                val adapter = bluetoothManager?.adapter
                val sharedMac = loadFreshSharedCaseMac()
                val sharedDev = if (adapter != null && sharedMac != null) {
                    remoteLeDevice(adapter, sharedMac, addressType = 1)
                } else null
                if (sharedDev != null && sharedMac != null) {
                    tryingDirectReuseMac = true
                    appendLog("Direct fast-connect to shared Case MAC $sharedMac")
                    beginEncryptedConnect(sharedDev, sharedMac, -1, token)
                } else {
                    tryingDirectReuseMac = false
                    scanForCaseDevice(token)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun scanForCaseDevice(token: Int) {
        val scanner = bluetoothManager?.adapter?.bluetoothLeScanner
        if (scanner == null) {
            fail(token, "BLE scanner unavailable.")
            return
        }

        // Always arm a safety timeout immediately so we can never stay stuck in SCANNING/CONNECTING.
        armOperationTimeout(token, SCAN_TIMEOUT_MS + PREP_TIMEOUT_MS)

        scope.launch {
            val table = getFreshBeaconTable(forceRefresh = false)
            if (token != sessionToken) return@launch
            if (!table.hasKeys) {
                fail(token, "No BeaconStore keys found.")
                return@launch
            }

            val knownCaseMacs = withContext(Dispatchers.Default) {
                FindMyBeaconMatcher.buildKnownCaseMacs(appContext, table)
            }
            if (token != sessionToken) return@launch

            appendLog("Scanning for Charging Case (${table.byMac.size} derived MACs, ${knownCaseMacs.size} known MACs)…")
            var matched = false
            val checkedUnknownMacs = HashSet<String>()
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (matched || token != sessionToken) return
                    val mac = result.device?.address?.uppercase(Locale.US) ?: return
                    val rec = result.scanRecord
                    val mfg = rec?.getManufacturerSpecificData(FindMyBeaconMatcher.APPLE_COMPANY_ID)
                    val dult = rec?.getServiceData(FindMyBeaconMatcher.DULT_PARCEL)
                    val hasDultUuid = rec?.serviceUuids?.contains(FindMyBeaconMatcher.DULT_PARCEL) == true

                    var has0x12 = false
                    var longAdvKeyHit: FindMyBeaconMatcher.DerivedTarget? = null
                    if (mfg != null) {
                        var offset = 0
                        while (offset + 2 <= mfg.size) {
                            val type = mfg[offset].toInt() and 0xFF
                            val rawLen = mfg[offset + 1].toInt() and 0xFF
                            val len = if (type == FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING) rawLen and 0x1F else rawLen
                            val start = offset + 2
                            val end = start + len
                            if (len <= 0 || end > mfg.size) break
                            if (type == FindMyBeaconMatcher.SUBTYPE_OFFLINE_FINDING && len >= 2) {
                                has0x12 = true
                                if (len == FindMyBeaconMatcher.OFFLINE_FINDING_LONG_LEN) {
                                    val macBytes = runCatching {
                                        mac.split(':').map { it.toInt(16).toByte() }.toByteArray()
                                    }.getOrNull()?.takeIf { it.size == 6 }
                                    if (macBytes != null) {
                                        val payload = mfg.copyOfRange(start, end)
                                        val advKey = ByteArray(28)
                                        advKey[0] = ((macBytes[0].toInt() and 0x3F) or ((payload[23].toInt() and 0x03) shl 6)).toByte()
                                        System.arraycopy(macBytes, 1, advKey, 1, 5)
                                        System.arraycopy(payload, 1, advKey, 6, 22)
                                        val hex = advKey.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                                        val byKey = table.byAdvKey[hex]?.takeIf { it.kind == NearbyTargetKind.CASE }
                                        if (byKey != null) longAdvKeyHit = byKey
                                    }
                                }
                            }
                            offset = end
                        }
                    }

                    val directHit = longAdvKeyHit
                        ?: table.byMac[mac]?.firstOrNull { it.kind == NearbyTargetKind.CASE }
                    if (directHit != null) {
                        matched = true
                        stopScanOnly()
                        appendLog("Matched Case MAC $mac (step=${directHit.step}, rssi=${result.rssi} dBm)")
                        beginEncryptedConnect(result.device, mac, directHit.step, token)
                        return
                    }

                    // If we matched one of our persisted/known Case MACs directly, connect even if
                    // its TLV wasn't in the narrow table window.
                    if (mac in knownCaseMacs) {
                        matched = true
                        stopScanOnly()
                        appendLog("Matched known Case MAC $mac (rssi=${result.rssi} dBm)")
                        beginEncryptedConnect(result.device, mac, -1, token)
                        return
                    }

                    if (!has0x12 && dult == null && !hasDultUuid) return

                    // Bound wide P-224 searches strictly in crowded environments so strangers cannot
                    // saturate Dispatchers.Default or starve beginEncryptedConnect()!
                    if (result.rssi < WIDE_SEARCH_MIN_RSSI) return
                    if (checkedUnknownMacs.size >= WIDE_SEARCH_MAX_PER_SCAN) return
                    if (checkedUnknownMacs.add(mac)) {
                        val dev = result.device
                        val rssi = result.rssi
                        val job = scope.launch(FindMyBeaconMatcher.wideSearchDispatcher) {
                            val wide = FindMyBeaconMatcher.wideSearchMac(
                                context = appContext,
                                records = table.records,
                                macUpper = mac,
                                shouldAbort = { matched || token != sessionToken }
                            )?.first?.takeIf { it.kind == NearbyTargetKind.CASE }
                                ?: return@launch
                            withContext(Dispatchers.Main.immediate) {
                                if (matched || token != sessionToken) return@withContext
                                matched = true
                                stopScanOnly()
                                appendLog("Matched Case MAC $mac via wide search (step=${wide.step}, rssi=$rssi dBm)")
                                beginEncryptedConnect(dev, mac, wide.step, token)
                            }
                        }
                        wideSearchJobs += job
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    if (token != sessionToken) return
                    stopScanOnly()
                    if (!tryDirectFallbackFromKnownMacs(knownCaseMacs, token)) {
                        fail(token, "BLE scan failed (code $errorCode).")
                    }
                }
            }
            activeScanCallback = cb

        runCatching { FindMyScan.attach(scanner, cb, knownCaseMacs) }.onFailure { e ->
                activeScanCallback = null
                if (!tryDirectFallbackFromKnownMacs(knownCaseMacs, token)) {
                    fail(token, "Could not start BLE scan: ${e.message}")
                }
                return@launch
            }

            scanJob = scope.launch {
                delay(SCAN_TIMEOUT_MS)
                if (!matched && token == sessionToken) {
                    stopScanOnly()
                    if (!tryDirectFallbackFromKnownMacs(knownCaseMacs, token)) {
                        fail(
                            token,
                            "Charging Case not found via BLE. Briefly open the lid and try again."
                        )
                    }
                }
            }
        }
    }

    private fun tryDirectFallbackFromKnownMacs(knownCaseMacs: List<String>, token: Int): Boolean {
        val adapter = bluetoothManager?.adapter ?: return false
        if (knownCaseMacs.isEmpty() || token != sessionToken) return false
        directFallbackQueue = ArrayDeque(knownCaseMacs.take(3))
        return launchNextDirectFallbackMac(adapter, token)
    }

    private fun launchNextDirectFallbackMac(adapter: BluetoothAdapter, token: Int): Boolean {
        if (token != sessionToken) return false
        val nextMac = directFallbackQueue.removeFirstOrNull() ?: return false
        val dev = remoteLeDevice(adapter, nextMac, addressType = 1) ?: return launchNextDirectFallbackMac(adapter, token)
        tryingDirectReuseMac = false
        tryingDirectFallbackMac = true
        appendLog("BLE scan missed Case in crowd – direct ratchet connect to $nextMac")
        beginEncryptedConnect(dev, nextMac, -1, token)
        return true
    }

    private fun beginEncryptedConnect(
        device: BluetoothDevice,
        macUpper: String,
        knownMatchedStep: Int?,
        token: Int
    ) {
        targetDevice = device
        targetMac = macUpper
        // Arm timeout BEFORE async key derivation / lease acquire so UI can NEVER freeze on "Connecting…"
        armOperationTimeout(token, PREP_TIMEOUT_MS)
        _state.value = _state.value.copy(
            targetMac = macUpper,
            phase = CaseChargingSoundsPhase.CONNECTING,
            statusMessage = "Connecting to Charging Case…"
        )

        scope.launch {
            val candidates = withContext(Dispatchers.Default) {
                deriveRotatingCaseLtkCandidates(macUpper, knownMatchedStep)
            }
            if (token != sessionToken) return@launch
            if (candidates.isEmpty()) {
                fail(token, "Could not derive rotating Owner LTK for Case $macUpper.")
                return@launch
            }
            pendingCandidates = ArrayDeque(candidates)
            tryNextCandidate(token)
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryNextCandidate(token: Int) {
        if (token != sessionToken) return
        val cand = pendingCandidates.removeFirstOrNull()
        if (cand == null) {
            val adapter = bluetoothManager?.adapter
            if (adapter != null && directFallbackQueue.isNotEmpty() && !reachedConnected) {
                if (launchNextDirectFallbackMac(adapter, token)) return
            }
            val op = activeOperation
            if (op != null && fullCycleRetries < MAX_FULL_CYCLE_RETRIES) {
                fullCycleRetries++
                lastVerifiedAtMs = 0L
                cachedTable = null
                directFallbackQueue.clear()
                tryingDirectReuseMac = false
                tryingDirectFallbackMac = false
                appendLog("Exhausted candidates; running clean fresh-scan retry #$fullCycleRetries…")
                handler.postDelayed({
                    if (token == sessionToken) scanForCaseDevice(token)
                }, 420L)
                return
            }
            fail(
                token,
                "Could not reach Charging Case. Briefly open the lid and try again."
            )
            return
        }
        currentCandidate = cand
        sameCandidateConnectRetries = 0
        connectWithCandidate(cand, token)
    }

    @SuppressLint("MissingPermission")
    private fun connectWithCandidate(cand: DerivedCaseLtk, token: Int) {
        if (token != sessionToken) return
        val mac = targetMac ?: return
        reachedConnected = false
        reachedCccdWrite = false

        // Keep watchdog armed during CaseGattCoordinator.acquire() and OwnerConfigStore root IO
        armOperationTimeout(token, PREP_TIMEOUT_MS)

        scope.launch {
            if (activeGattLease == null) {
                val acquired = CaseGattCoordinator.acquire(
                    owner = "CaseChargingSoundsController",
                    priority = CaseGattCoordinator.Priority.USER_HIGH,
                    waitTimeoutMs = 4_000L
                )
                if (token != sessionToken) {
                    CaseGattCoordinator.releaseImmediate(acquired)
                    return@launch
                }
                activeGattLease = acquired
            } else if (token != sessionToken) {
                return@launch
            }
            if (activeGattLease == null) {
                fail(token, "Bluetooth Case channel is busy. Try again in a moment.")
                return@launch
            }

            val updated = withContext(Dispatchers.IO) {
                OwnerConfigStore.updateRandomSlot(mac = mac, ltk = cand.ltk, reverse = false)
            }
            if (token != sessionToken) {
                teardownGattOnly(releaseLease = true)
                return@launch
            }
            if (!updated) {
                fail(token, "Could not stage Owner LTK slot (check root access).")
                return@launch
            }
            appendLog(
                "Owner LTK staged: step=${cand.step} (${cand.label}, " +
                    "try=${sameCandidateConnectRetries + 1}, hash=${fnv1aHex(cand.ltk)})"
            )

            val adapter = bluetoothManager?.adapter
            val leDevice = if (adapter != null) {
                remoteLeDevice(adapter, mac, addressType = 1) ?: targetDevice
            } else {
                targetDevice
            }
            if (leDevice == null) {
                fail(token, "BluetoothDevice unavailable for $mac.")
                return@launch
            }

            teardownGattOnly(releaseLease = false)
            // Enforce post-close Bluetooth stack cooldown so Fluoride never returns transient GATT 133!
            val elapsedSinceClose = SystemClock.elapsedRealtime() - lastGattCloseAtMs
            if (lastGattCloseAtMs > 0L && elapsedSinceClose < GATT_CLOSE_COOLDOWN_MS) {
                delay(GATT_CLOSE_COOLDOWN_MS - elapsedSinceClose)
                if (token != sessionToken) return@launch
            }

            armOperationTimeout(
                token,
                if (tryingDirectReuseMac || tryingDirectFallbackMac) {
                    DIRECT_REUSE_CONNECT_TIMEOUT_MS
                } else {
                    CONNECT_TIMEOUT_MS
                }
            )
            _state.value = _state.value.copy(
                phase = CaseChargingSoundsPhase.CONNECTING,
                statusMessage = "Connecting to Charging Case…"
            )

            val gattCb = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    handler.post {
                        if (token != sessionToken || gatt !== activeGatt) return@post
                        appendLog("GATT state=$newState status=0x${status.toString(16)}")
                        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                            reachedConnected = true
                            tryingDirectReuseMac = false
                            tryingDirectFallbackMac = false
                            directFallbackQueue.clear()
                            // Immediately request fast BLE connection interval (cuts 7.5s discover + 3.7s writes -> <1s!)
                            runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                            armOperationTimeout(token, DISCOVER_TIMEOUT_MS)
                            _state.value = _state.value.copy(
                                phase = CaseChargingSoundsPhase.DISCOVERING,
                                statusMessage = "Syncing with Charging Case…"
                            )
                            gatt.discoverServices()
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            val opInProgress = activeOperation
                            val wasWarm = linkEncryptedAndReady
                            val wasDirectReuse = tryingDirectReuseMac
                            val wasConnected = reachedConnected
                            tryingDirectReuseMac = false
                            teardownGattOnly()
                            _state.value = _state.value.copy(isLinkWarm = false)

                            if (opInProgress == null) {
                                // Normal idle disconnect after finishing – nothing to complain about
                                appendLog("Warm Case link closed cleanly")
                                return@post
                            }
                            if (wasDirectReuse) {
                                // Case likely rotated its MAC or missed ad window; fall back to fresh BLE scan!
                                lastVerifiedAtMs = 0L
                                appendLog("Direct MAC reconnect failed (0x${status.toString(16)}); scanning fresh…")
                                handler.postDelayed({
                                    if (token == sessionToken) scanForCaseDevice(token)
                                }, 350L)
                                return@post
                            }
                            if (wasWarm && !didRetryOnWarmDrop) {
                                appendLog("Warm link dropped mid-op; reconnecting cleanly…")
                                runOperation(opInProgress, allowRetryOnDrop = false)
                                return@post
                            }
                            // Only retry the SAME LTK if disconnect happened BEFORE STATE_CONNECTED (RF/133 drop).
                            // Once STATE_CONNECTED fired, Fluoride already attempted encryption with this LTK.
                            val curCand = currentCandidate
                            if (!wasConnected && curCand != null &&
                                sameCandidateConnectRetries < MAX_SAME_CANDIDATE_RF_RETRIES
                            ) {
                                sameCandidateConnectRetries++
                                appendLog(
                                    "Transient pre-connect drop (0x${status.toString(16)}); " +
                                        "retrying same LTK step=${curCand.step} (#$sameCandidateConnectRetries)…"
                                )
                                handler.postDelayed({ connectWithCandidate(curCand, token) }, 450L)
                                return@post
                            }
                            if (pendingCandidates.isNotEmpty()) {
                                appendLog("Retry next Owner LTK candidate after status=0x${status.toString(16)}")
                                handler.postDelayed({ tryNextCandidate(token) }, 420L)
                            } else {
                                lastVerifiedAtMs = 0L
                                tryNextCandidate(token)
                            }
                        }
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    handler.post {
                        if (token != sessionToken || gatt !== activeGatt) return@post
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            teardownGattOnly()
                            val curCand = currentCandidate
                            if (curCand != null && sameCandidateConnectRetries < MAX_SAME_CANDIDATE_RF_RETRIES) {
                                sameCandidateConnectRetries++
                                handler.postDelayed({ connectWithCandidate(curCand, token) }, 420L)
                            } else {
                                tryNextCandidate(token)
                            }
                            return@post
                        }
                        val svc = gatt.getService(UUID_SVC_CASE_SOUND)
                        val ch = svc?.getCharacteristic(UUID_CHAR_CASE_SOUND)
                        val cccd = ch?.getDescriptor(UUID_CCCD)
                        if (ch == null || cccd == null) {
                            val svcs = gatt.services.joinToString { shortUuid(it.uuid) }
                            appendLog("Service 2EE26CD4/71060001 missing (found: $svcs)")
                            fail(
                                token,
                                "Charging Case does not expose the Case Sound service."
                            )
                            return@post
                        }
                        activeChar = ch
                        _state.value = _state.value.copy(
                            phase = CaseChargingSoundsPhase.ENABLING_CCCD,
                            statusMessage = "Syncing with Charging Case…"
                        )
                        handler.postDelayed({
                            if (token != sessionToken || gatt !== activeGatt) return@postDelayed
                            // Mark that encryption via this LTK candidate is now actively being tested
                            reachedCccdWrite = true
                            armOperationTimeout(token, CCCD_TIMEOUT_MS)
                            gatt.setCharacteristicNotification(ch, true)
                            val rc = writeDescriptorValue(
                                gatt,
                                cccd,
                                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                            )
                            appendLog("TX CCCD 0x2902 = 02 00 (rc=$rc)")
                            if (rc != BluetoothStatusCodes.SUCCESS) {
                                reachedCccdWrite = false
                                teardownGattOnly()
                                val curCand = currentCandidate
                                if (curCand != null && sameCandidateConnectRetries < MAX_SAME_CANDIDATE_RF_RETRIES) {
                                    sameCandidateConnectRetries++
                                    handler.postDelayed({ connectWithCandidate(curCand, token) }, 420L)
                                } else {
                                    tryNextCandidate(token)
                                }
                            }
                        }, OWNER_LL_SETTLE_MS)
                    }
                }

                override fun onDescriptorWrite(
                    gatt: BluetoothGatt,
                    descriptor: BluetoothGattDescriptor,
                    status: Int
                ) {
                    handler.post {
                        if (token != sessionToken || gatt !== activeGatt) return@post
                        appendLog("CCCD write status=0x${status.toString(16)}")
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            teardownGattOnly()
                            if (pendingCandidates.isNotEmpty()) {
                                handler.postDelayed({ tryNextCandidate(token) }, 420L)
                            } else {
                                tryNextCandidate(token)
                            }
                            return@post
                        }

                        // Encrypted Owner link confirmed! Persist step & verified MAC for instant follow-up hits.
                        currentCandidate?.let { saveLearnedOwnerStep(it.step) }
                        lastVerifiedDevice = targetDevice
                        lastVerifiedMac = targetMac
                        lastVerifiedStep = currentCandidate?.step
                        lastVerifiedAtMs = SystemClock.elapsedRealtime()
                        directFallbackQueue.clear()
                        targetMac?.let { confirmedMac ->
                            appContext.getSharedPreferences("owner_keep_alive_prefs", Context.MODE_PRIVATE)
                                .edit()
                                .putString("last_target_mac", confirmedMac)
                                .putLong("last_target_mac_ts", System.currentTimeMillis())
                                .apply()
                        }
                        val ch = activeChar ?: return@post
                        val op = activeOperation ?: return@post
                        // Park random_mac right after CCCD encryption succeeded so pre-reboot
                        // Bluetooth GATT hooks never rewrite writeType (2 -> 1) on 71060001.
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                OwnerConfigStore.updateRandomMac("00:00:00:00:00:00")
                            }
                            if (token != sessionToken || gatt !== activeGatt) return@launch
                            linkEncryptedAndReady = true
                            _state.value = _state.value.copy(isLinkWarm = true)
                            armOperationTimeout(token, OP_TIMEOUT_MS)
                            executeOperationOnReadyLink(gatt, ch, op, token)
                        }
                    }
                }

                override fun onCharacteristicWrite(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    handler.post {
                        if (token != sessionToken || gatt !== activeGatt) return@post
                        writeInFlight = false
                        appendLog("Write RSP 71060001 status=0x${status.toString(16)}")
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            queuedNextWrite = null
                            fail(token, "GATT write rejected (status 0x${status.toString(16)}).")
                            return@post
                        }
                        // Flush any queued follow-up write (e.g., GET 01 02 08 queued when
                        // 01 01 08 00 00 Indication arrived before this Write Response!).
                        val next = queuedNextWrite
                        if (next != null) {
                            queuedNextWrite = null
                            val ch = activeChar
                            if (ch != null) {
                                sendCommandSerialized(gatt, ch, next, token)
                            }
                        }
                    }
                }

                @Suppress("DEPRECATION")
                @Deprecated("Deprecated in Java")
                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic
                ) {
                    val value = characteristic.value?.copyOf() ?: return
                    handleIndication(gatt, value, token)
                }

                override fun onCharacteristicChanged(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    handleIndication(gatt, value.copyOf(), token)
                }
            }

            activeGatt = leDevice.connectGatt(
                appContext,
                false,
                gattCb,
                BluetoothDevice.TRANSPORT_LE
            )
            if (activeGatt == null) {
                fail(token, "Could not start BLE GATT connection.")
            }
        }
    }

    private fun executeOperationOnReadyLink(
        gatt: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        op: Operation,
        token: Int
    ) {
        when (op) {
            Operation.ReadState -> {
                _state.value = _state.value.copy(
                    phase = CaseChargingSoundsPhase.READING,
                    statusMessage = "Syncing with Charging Case…"
                )
                sendCommandSerialized(gatt, ch, CMD_GET_SILENT_MODE, token)
            }
            is Operation.SetEnabled -> {
                _state.value = _state.value.copy(
                    phase = CaseChargingSoundsPhase.WRITING,
                    statusMessage = if (op.enabled) {
                        "Turning on Charging Case sounds…"
                    } else {
                        "Muting Charging Case sounds…"
                    }
                )
                val cmd = if (op.enabled) CMD_SET_SOUNDS_ON else CMD_SET_SOUNDS_OFF
                sendCommandSerialized(gatt, ch, cmd, token)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendCommandSerialized(
        gatt: BluetoothGatt,
        ch: BluetoothGattCharacteristic,
        payload: ByteArray,
        token: Int
    ) {
        if (writeInFlight) {
            // Queue cleanly until Android finishes the prior write (prevents mDeviceBusy race!)
            queuedNextWrite = payload
            appendLog("Queued TX 71060001 = ${payload.toSpacedHex()} (waiting for prior Write RSP)")
            return
        }
        writeInFlight = true
        val hex = payload.toSpacedHex()
        val rc = writeCharValue(gatt, ch, payload)
        appendLog("TX 71060001 = $hex (rc=$rc)")
        _state.value = _state.value.copy(lastSentHex = hex)
        if (rc != BluetoothStatusCodes.SUCCESS) {
            writeInFlight = false
            val op = activeOperation
            if (linkEncryptedAndReady && !didRetryOnWarmDrop && op != null) {
                appendLog("Warm write rc=$rc; reconnecting cleanly…")
                teardownGattOnly()
                runOperation(op, allowRetryOnDrop = false)
            } else {
                fail(token, "GATT write failed (rc=$rc).")
            }
        }
    }

    private fun handleIndication(gatt: BluetoothGatt, value: ByteArray, token: Int) {
        handler.post {
            if (token != sessionToken || gatt !== activeGatt) return@post
            val hex = value.toSpacedHex()
            appendLog("RX 71060001 = $hex")

            // 1) SET ACK: 01 01 08 <status_lo> <status_hi>
            if (value.size >= 5 &&
                value[0] == 0x01.toByte() &&
                value[1] == 0x01.toByte() &&
                value[2] == 0x08.toByte()
            ) {
                val errCode = (value[3].toInt() and 0xFF) or ((value[4].toInt() and 0xFF) shl 8)
                pendingAckHex = hex
                _state.value = _state.value.copy(lastReceivedHex = hex)
                if (errCode != 0) {
                    fail(token, "Charging Case rejected change (status 0x${errCode.toString(16)}).")
                    return@post
                }
                // Status 0x0000 confirms the Case applied SetSilentMode! Complete immediately
                // without burning another 4-7s BLE roundtrip on a redundant GET 01 02 08.
                val appliedTarget = (activeOperation as? Operation.SetEnabled)?.enabled
                if (appliedTarget != null) {
                    completeOperation(
                        soundsEnabled = appliedTarget,
                        rxHex = hex,
                        wasSet = true,
                        token = token
                    )
                    return@post
                }
                val ch = activeChar
                if (ch != null) {
                    armOperationTimeout(token, OP_TIMEOUT_MS)
                    _state.value = _state.value.copy(
                        phase = CaseChargingSoundsPhase.READING,
                        statusMessage = "Confirming with Charging Case…"
                    )
                    sendCommandSerialized(gatt, ch, CMD_GET_SILENT_MODE, token)
                }
                return@post
            }

            // 2) GET Status Response: 01 03 08 <silentByte> (00 = Sounds ON, 01 = Silent/OFF)
            if (value.size >= 4 &&
                value[0] == 0x01.toByte() &&
                value[1] == 0x03.toByte() &&
                value[2] == 0x08.toByte()
            ) {
                val silentByte = value[3].toInt() and 0xFF
                val soundsEnabled = (silentByte == 0x00)
                val combinedRx = if (pendingAckHex != null) {
                    "$pendingAckHex · $hex"
                } else {
                    hex
                }
                completeOperation(
                    soundsEnabled = soundsEnabled,
                    rxHex = combinedRx,
                    wasSet = activeOperation is Operation.SetEnabled,
                    token = token
                )
                return@post
            }

            _state.value = _state.value.copy(lastReceivedHex = hex)
        }
    }

    private fun completeOperation(
        soundsEnabled: Boolean,
        rxHex: String,
        wasSet: Boolean,
        token: Int
    ) {
        persistEnabledState(soundsEnabled)
        timeoutJob?.cancel()
        timeoutJob = null

        activeOperation = null
        pendingAckHex = null
        fullCycleRetries = 0
        appendLog(
            "Confirmed Case Charging Sounds = ${if (soundsEnabled) "ON" else "OFF"} (rx=$rxHex)"
        )
        val nextQueued = queuedUserOperation
        if (nextQueued != null && nextQueued.enabled != soundsEnabled) {
            queuedUserOperation = null
            appendLog("Running queued SetEnabled(${nextQueued.enabled}) on warm link")
            _state.value = _state.value.copy(
                enabled = soundsEnabled,
                pendingEnabled = nextQueued.enabled,
                isSyncedWithCase = true,
                isLinkWarm = linkEncryptedAndReady,
                isBusy = true,
                lastReceivedHex = rxHex,
                errorMessage = null
            )
            runOperation(nextQueued, allowRetryOnDrop = true)
            return
        }
        queuedUserOperation = null
        _state.value = _state.value.copy(
            enabled = soundsEnabled,
            pendingEnabled = null,
            isSyncedWithCase = true,
            isLinkWarm = linkEncryptedAndReady,
            isBusy = false,
            phase = CaseChargingSoundsPhase.SYNCED,
            lastReceivedHex = rxHex,
            statusMessage = if (soundsEnabled) {
                "Charging Case sounds enabled"
            } else {
                "Charging Case sounds muted"
            },
            errorMessage = null
        )
        // Keep encrypted link warm briefly so follow-up toggles are instant
        scheduleIdleClose(token)
    }

    private fun scheduleIdleClose(token: Int) {
        idleCloseJob?.cancel()
        idleCloseJob = scope.launch {
            delay(IDLE_KEEPALIVE_MS)
            if (token == sessionToken && activeOperation == null && queuedUserOperation == null) {
                appendLog("Idle timeout (${IDLE_KEEPALIVE_MS / 1000}s) – closing warm link")
                teardownGattOnly()
                _state.value = _state.value.copy(isLinkWarm = false)
            }
        }
    }

    private fun armOperationTimeout(token: Int, durationMs: Long) {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(durationMs)
            if (token == sessionToken && _state.value.isBusy) {
                appendLog("Timeout after ${durationMs}ms")
                val op = activeOperation
                val wasWarm = linkEncryptedAndReady
                val wasDirectReuse = tryingDirectReuseMac
                val wasDirectFallback = tryingDirectFallbackMac
                val wasConnected = reachedConnected
                tryingDirectReuseMac = false
                tryingDirectFallbackMac = false
                teardownGattOnly()
                _state.value = _state.value.copy(isLinkWarm = false)
                if (wasDirectReuse) {
                    lastVerifiedAtMs = 0L
                    appendLog("Direct MAC timed out; falling back to fresh BLE scan…")
                    handler.postDelayed({
                        if (token == sessionToken) scanForCaseDevice(token)
                    }, 350L)
                } else if (wasDirectFallback && !wasConnected) {
                    // This candidate MAC did not answer LE_Create_Connection – skip remaining LTKs for it
                    // and immediately advance to the next predicted Case MAC (or fail cleanly).
                    pendingCandidates.clear()
                    currentCandidate = null
                    tryNextCandidate(token)
                } else if (wasWarm && !didRetryOnWarmDrop && op != null) {
                    appendLog("Warm link timed out; reconnecting fresh…")
                    runOperation(op, allowRetryOnDrop = false)
                } else if (!wasConnected && currentCandidate != null &&
                    sameCandidateConnectRetries < MAX_SAME_CANDIDATE_RF_RETRIES
                ) {
                    val curCand = currentCandidate!!
                    sameCandidateConnectRetries++
                    appendLog("Pre-connect timed out; retrying same LTK step=${curCand.step} (#$sameCandidateConnectRetries)…")
                    handler.postDelayed({ connectWithCandidate(curCand, token) }, 420L)
                } else {
                    lastVerifiedAtMs = 0L
                    tryNextCandidate(token)
                }
            }
        }
    }

    private fun fail(token: Int, message: String) {
        if (token != sessionToken) return
        appendLog("ERROR: $message")
        activeOperation = null
        queuedUserOperation = null
        teardownAll()
        _state.value = _state.value.copy(
            isBusy = false,
            isLinkWarm = false,
            pendingEnabled = null,
            phase = CaseChargingSoundsPhase.ERROR,
            statusMessage = null,
            errorMessage = message
        )
    }

    @SuppressLint("MissingPermission")
    private fun stopScanOnly() {
        scanJob?.cancel()
        scanJob = null
        wideSearchJobs.forEach { it.cancel() }
        wideSearchJobs.clear()
        activeScanCallback?.let { cb ->
            FindMyScan.detach(cb)
            activeScanCallback = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun teardownGattOnly(releaseLease: Boolean = true) {
        timeoutJob?.cancel()
        timeoutJob = null
        idleCloseJob?.cancel()
        idleCloseJob = null
        linkEncryptedAndReady = false
        writeInFlight = false
        queuedNextWrite = null
        activeChar = null
        val g = activeGatt
        activeGatt = null
        if (g != null) {
            lastGattCloseAtMs = SystemClock.elapsedRealtime()
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
        if (releaseLease) {
            val lease = activeGattLease
            activeGattLease = null
            CaseGattCoordinator.releaseImmediate(lease)
        }
    }

    private fun teardownAll() {
        stopScanOnly()
        teardownGattOnly()
        handler.removeCallbacksAndMessages(null)
    }

    private suspend fun getFreshBeaconTable(
        forceRefresh: Boolean
    ): FindMyBeaconMatcher.BeaconTargetTable {
        val now = SystemClock.elapsedRealtime()
        val existing = cachedTable
        if (!forceRefresh && existing != null && (now - cachedTableAtMs) <= TABLE_CACHE_TTL_MS) {
            return existing
        }
        return withContext(Dispatchers.Default) {
            FindMyBeaconMatcher.loadAndDeriveTable(appContext).also {
                cachedTable = it
                cachedTableAtMs = SystemClock.elapsedRealtime()
            }
        }
    }

    private fun persistEnabledState(enabled: Boolean) {
        appContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LAST_ENABLED, enabled)
            .apply()
    }

    private suspend fun deriveRotatingCaseLtkCandidates(
        macUpper: String,
        knownMatchedStep: Int?
    ): List<DerivedCaseLtk> {
        val table = getFreshBeaconTable(forceRefresh = false)
        if (!table.hasKeys) return emptyList()

        val caseRec = table.records.firstOrNull { it.kind == NearbyTargetKind.CASE } ?: return emptyList()
        val matchedStep: Int? = knownMatchedStep?.takeIf { it >= 0 }
            ?: table.byMac[macUpper]?.firstOrNull { it.kind == NearbyTargetKind.CASE }?.step

        val primarySeed = caseRec.primarySecrets.firstOrNull()?.second ?: return emptyList()
        val nowMs = System.currentTimeMillis()
        val learnedStep = loadLearnedOwnerStep(nowMs)
        val wallStep = estimateWallClockPrimaryStep(caseRec, nowMs)

        // Always prioritize learnedStep FIRST when present, because the Case's advertised
        // primary MAC often lags 1 step behind its internal LTK counter (e.g. MAC=1137 while live LTK=1138).
        val matchedIsPrimary = matchedStep != null &&
            (wallStep == null || kotlin.math.abs(matchedStep - wallStep) <= 48)
        val candidateSteps = linkedSetOf<Int>()
        if (learnedStep != null) {
            candidateSteps += learnedStep
        }
        if (matchedIsPrimary && matchedStep != null) {
            candidateSteps += matchedStep
        }
        if (learnedStep != null) {
            candidateSteps += learnedStep + 1
            candidateSteps += (learnedStep - 1).coerceAtLeast(0)
            candidateSteps += learnedStep + 2
            candidateSteps += (learnedStep - 2).coerceAtLeast(0)
        }
        if (matchedIsPrimary && matchedStep != null) {
            candidateSteps += matchedStep + 1
            candidateSteps += (matchedStep - 1).coerceAtLeast(0)
        }
        if (wallStep != null) {
            candidateSteps += wallStep
            candidateSteps += wallStep + 1
            candidateSteps += (wallStep - 1).coerceAtLeast(0)
        }
        val orderedSteps = candidateSteps.take(5)
        appendLog("Owner LTK plan: learned=$learnedStep matched=$matchedStep(primary=$matchedIsPrimary) wall=$wallStep queue=$orderedSteps")

        val ltkMap = BeaconRatchet.deriveOwnerLtks(primarySeed, orderedSteps)
        return orderedSteps.mapNotNull { step ->
            val ltk = ltkMap[step] ?: return@mapNotNull null
            val tag = when {
                step == learnedStep -> "learned-step"
                matchedIsPrimary && step == matchedStep -> "mac-step"
                else -> "probe-step"
            }
            DerivedCaseLtk(step = step, label = tag, ltk = ltk)
        }
    }

    private fun loadFreshSharedCaseMac(): String? {
        return runCatching {
            val p = appContext.getSharedPreferences("owner_keep_alive_prefs", Context.MODE_PRIVATE)
            val mac = p.getString("last_target_mac", null)?.uppercase(Locale.US) ?: return@runCatching null
            val ts = p.getLong("last_target_mac_ts", 0L)
            if (mac.length == 17 && ts > 0L && (System.currentTimeMillis() - ts) <= SHARED_MAC_REUSE_TTL_MS) {
                mac
            } else {
                null
            }
        }.getOrNull()
    }

    private fun checkOwnerBridgeArmed(): Boolean {
        if (OwnerConfigStore.isStage2Enabled()) {
            android.util.Log.i("CaseChargingSounds", "Owner bridge active from stage2 flag")
            return true
        }
        if (OwnerConfigStore.ensureStage2Enabled()) return true
        if (!me.kavishdevar.librepods.utils.XposedState.isVendorIdHookEnabled) return false
        val directStage2 = File(STAGE2_FLAG_PATH).exists()
        val directConf = OwnerConfigStore.read()
        if (directStage2 && directConf != null && directConf.enabled) {
            return directConf.values.containsKey("random_ltk") || directConf.values.containsKey("public_ltk")
        }
        return runCatching {
            val cmd = "[ -f '$STAGE2_FLAG_PATH' ] && [ -f '${OwnerConfigStore.PATH}' ] && " +
                "grep -q '^enabled=1$' '${OwnerConfigStore.PATH}' && " +
                "grep -Eq '^(random_ltk|public_ltk)=[0-9a-fA-F]{32}$' '${OwnerConfigStore.PATH}' && echo ARMED || echo NO"
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
            proc.waitFor() == 0 && out == "ARMED"
        }.getOrDefault(false)
    }

    private fun saveLearnedOwnerStep(step: Int) {
        appContext.getSharedPreferences(LTK_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_LEARNED_STEP, step)
            .putLong(KEY_LEARNED_AT_MS, System.currentTimeMillis())
            .apply()
    }

    private fun loadLearnedOwnerStep(nowMs: Long): Int? {
        val prefs = appContext.getSharedPreferences(LTK_PREFS, Context.MODE_PRIVATE)
        val savedStep = prefs.getInt(KEY_LEARNED_STEP, -1)
        val savedAt = prefs.getLong(KEY_LEARNED_AT_MS, 0L)
        if (savedStep < 0 || savedAt <= 0L) return null
        val elapsedSteps = ((nowMs - savedAt) / BeaconRatchet.PRIMARY_STEP_MS).toInt()
        return (savedStep + elapsedSteps).coerceAtLeast(0)
    }

    private fun estimateWallClockPrimaryStep(
        rec: FindMyBeaconMatcher.ParsedBeaconRecord,
        nowMs: Long
    ): Int? {
        val align = rec.alignmentDateEpochMs
        val lastIdx = rec.lastIndexObserved
        if (align != null && lastIdx != null) {
            return (lastIdx + ((nowMs - align) / BeaconRatchet.PRIMARY_STEP_MS).toInt()).coerceAtLeast(0)
        }
        val pairing = rec.pairingDateEpochMs
        if (pairing != null) {
            return ((nowMs - pairing) / BeaconRatchet.PRIMARY_STEP_MS).toInt().coerceAtLeast(0)
        }
        return null
    }

    private fun remoteLeDevice(
        adapter: BluetoothAdapter,
        address: String,
        addressType: Int
    ): BluetoothDevice? {
        if (!hiddenApiUnlocked) {
            hiddenApiUnlocked = true
            runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
        }
        return runCatching {
            val method = BluetoothAdapter::class.java.getMethod(
                "getRemoteLeDevice",
                String::class.java,
                Int::class.javaPrimitiveType
            )
            method.isAccessible = true
            method.invoke(adapter, address, addressType) as? BluetoothDevice
        }.getOrNull() ?: runCatching { adapter.getRemoteDevice(address) }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun writeDescriptorValue(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray
    ): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value)
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            if (gatt.writeDescriptor(descriptor)) BluetoothStatusCodes.SUCCESS else -1
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCharValue(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                value,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            characteristic.value = value
            @Suppress("DEPRECATION")
            if (gatt.writeCharacteristic(characteristic)) BluetoothStatusCodes.SUCCESS else -1
        }
    }

    private fun hasRequiredBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun appendLog(line: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val entry = "$ts  $line"
        Log.i(TAG, line)
        _state.value = _state.value.copy(
            debugLogs = (_state.value.debugLogs + entry).takeLast(40)
        )
    }

    private fun shortUuid(uuid: UUID): String {
        val s = uuid.toString().uppercase(Locale.US)
        return if (s.endsWith("-0000-1000-8000-00805F9B34FB")) {
            "0x${s.substring(4, 8)}"
        } else {
            s.substring(0, 8)
        }
    }

    private fun fnv1aHex(bytes: ByteArray): String {
        var h = 2166136261u
        for (b in bytes) {
            h = h xor (b.toUInt() and 0xFFu)
            h *= 16777619u
        }
        return "%08x".format(Locale.US, h.toInt())
    }

    private fun ByteArray.toSpacedHex(): String =
        joinToString(" ") { "%02X".format(Locale.US, it.toInt() and 0xFF) }
}
