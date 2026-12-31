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
import me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.utils.OwnerConfigStore
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class CaseSoundMode(val label: String) {
    AUTO("Auto (Owner → DULT)"),
    OWNER_ONLY("Owner (4F860002)"),
    DULT_ONLY("Non-Owner / DULT")
}

enum class CaseSoundChannel(val label: String) {
    NONE("–"),
    OWNER_FD44("Owner 0xFD44 / 4F860002"),
    FMNA_NON_OWNER_FD44("FMNA Non-Owner 0xFD44 / 4F860003"),
    DULT_STANDARD("DULT 0x15190001 / 8E0C0001")
}

enum class CaseSoundPhase {
    IDLE,
    SCANNING,
    CONNECTING,
    DISCOVERING,
    ENABLING_CCCD,
    SENDING_START,
    PLAYING,
    STOPPING,
    COMPLETED,
    REJECTED,
    ERROR
}

data class CaseSoundState(
    val mode: CaseSoundMode = CaseSoundMode.AUTO,
    val phase: CaseSoundPhase = CaseSoundPhase.IDLE,
    val activeChannel: CaseSoundChannel = CaseSoundChannel.NONE,
    val isBusy: Boolean = false,
    val isPlaying: Boolean = false,
    val ownerBridgeArmed: Boolean = false,
    val targetMac: String? = null,
    val targetAddressType: String = "–",
    val fmnaAdvertisedState: String = "UNKNOWN",
    val discoveredServices: List<String> = emptyList(),
    val cccdStatus: String = "–",
    val lastSentHex: String = "–",
    val lastIndicationHex: String = "–",
    val connectionStatus: String = "Idle",
    val userMessage: String? = null,
    val errorMessage: String? = null,
    val debugLogs: List<String> = emptyList()
)

/**
 * Hybrid BLE GATT controller for playing sound on the AirPods Charging Case speaker:
 *
 * - **Path A (Owner):** Service `0xFD44` → Characteristic `4F860002-943B-49EF-BED4-2F730304427A`.
 *   Uses BLE link-layer encryption via the existing Stage-2 LTK bridge (`fluoride_hooks.cpp` +
 *   `OwnerConfigStore` + `KotlinModule` GATT auth hook). Sends `01 00 02` (Start) / `01 01 02` (Stop)
 *   without any SEP/BAA attestation — works even in the *Nearby* state.
 * - **Path B (Non-Owner / DULT):**
 *   1) Apple FMNA `0xFD44` → `4F860003-943B-49EF-BED4-2F730304427A`: `01 00 03` (Start) / `01 00 04` (Stop)
 *   2) Standard DULT `15190001-12F4-C226-88ED-2AC5579F2A85` → `8E0C0001-1D68-FB92-BF61-48377421680E`:
 *      `00 03` (Start) / `00 04` (Stop)
 *   Requires no root/LTK, works when the Case is in *Separated* mode, and surfaces clear rejection
 *   diagnostics when the Case is in *Nearby* mode.
 */
class CaseSoundPlayer(context: Context) {

    companion object {
        private const val TAG = "CaseSoundPlayer"
        private const val CONNECT_TIMEOUT_MS = 14_000L
        private const val SCAN_TIMEOUT_MS = 2_500L
        private const val STOP_WAIT_MS = 1_200L
        private const val WARM_IDLE_TIMEOUT_MS = 60_000L
        private const val OWNER_LL_SETTLE_MS = 180L
        private const val STAGE2_FLAG_PATH = "/data/misc/bluetooth/librepods_stage2"
        private const val LTK_PREFS = "case_owner_ltk_sync"
        private const val KEY_LEARNED_STEP = "learned_step"
        private const val KEY_LEARNED_AT_MS = "learned_at_ms"
        private const val KEY_VERIFIED_MAC = "verified_case_mac"
        private const val KEY_VERIFIED_MAC_AT_MS = "verified_case_mac_at_ms"

        val UUID_SVC_FD44: UUID = UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_OWNER_0002: UUID = UUID.fromString("4f860002-943b-49ef-bed4-2f730304427a")
        val UUID_CHAR_NON_OWNER_0003: UUID = UUID.fromString("4f860003-943b-49ef-bed4-2f730304427a")

        val UUID_SVC_DULT: UUID = UUID.fromString("15190001-12f4-c226-88ed-2ac5579f2a85")
        val UUID_CHAR_DULT_NON_OWNER: UUID = UUID.fromString("8e0c0001-1d68-fb92-bf61-48377421680e")

        val UUID_SVC_GAP: UUID = UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_DEVICE_NAME: UUID = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // Path A (Owner on 0xFD44 / 4F860002)
        val CMD_OWNER_START = byteArrayOf(0x01, 0x00, 0x02)
        val CMD_OWNER_STOP = byteArrayOf(0x01, 0x01, 0x02)

        // Path B1 (FMNA Non-Owner on 0xFD44 / 4F860003)
        val CMD_FMNA_NON_OWNER_START = byteArrayOf(0x01, 0x00, 0x03)
        val CMD_FMNA_NON_OWNER_STOP = byteArrayOf(0x01, 0x00, 0x04)

        // Path B2 (Standard DULT on 15190001 / 8E0C0001, IETF draft-ietf-dult-accessory-protocol, LE u16)
        // 0x0300 = Sound_Start, 0x0301 = Sound_Stop, 0x0302 = Command_Response, 0x0303 = Sound_Completed
        val CMD_DULT_START = byteArrayOf(0x00, 0x03)
        val CMD_DULT_STOP = byteArrayOf(0x01, 0x03)

        @Volatile
        private var hiddenApiUnlocked = false
    }

    private enum class AttemptKind { OWNER, DULT }

    private val appContext = context.applicationContext
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(CaseSoundState())
    val state: StateFlow<CaseSoundState> = _state.asStateFlow()

    private var activeGatt: BluetoothGatt? = null
    private var activeGattLease: CaseGattCoordinator.Lease? = null
    private var activeCharacteristic: BluetoothGattCharacteristic? = null
    private var currentAttempt: AttemptKind = AttemptKind.DULT
    private var fallbackAllowed: Boolean = false
    private var pendingOwnerCandidates: ArrayDeque<DerivedCaseLtk> = ArrayDeque()
    private var currentOwnerCandidate: DerivedCaseLtk? = null
    private var pendingTargetDevice: BluetoothDevice? = null
    private var pendingTargetMac: String? = null
    private var pendingFmnaState: String = "UNKNOWN"
    private var awaitingStopClose: Boolean = false
    private var invalidStateRetried: Boolean = false
    private var warmUpOnly: Boolean = false
    private var warmReady: Boolean = false
    private var warmIdleJob: Job? = null
    private var warmKeepAliveJob: Job? = null
    private var autoRewarmCount: Int = 0
    private var sessionToken: Int = 0
    private var timeoutJob: Job? = null
    private var scanJob: Job? = null
    private var activeScanCallback: ScanCallback? = null
    @Volatile
    private var ownerBridgeChecked: Boolean = false

    init {
        // Seed in-memory verified Case MAC from prefs if still within the 15-min rotation window
        runCatching {
            val prefs = appContext.getSharedPreferences(LTK_PREFS, Context.MODE_PRIVATE)
            val mac = prefs.getString(KEY_VERIFIED_MAC, null)
            val savedAt = prefs.getLong(KEY_VERIFIED_MAC_AT_MS, 0L)
            if (mac != null && (System.currentTimeMillis() - savedAt) in 0L..(14 * 60_000L)) {
                OwnerConfigStore.markRandomMacVerified(mac)
            }
        }
        refreshOwnerBridgeStatus()
    }

    fun setMode(mode: CaseSoundMode) {
        _state.value = _state.value.copy(mode = mode)
    }

    fun refreshOwnerBridgeStatus() {
        scope.launch {
            val armed = withContext(Dispatchers.IO) { checkOwnerBridgeArmed() }
            ownerBridgeChecked = true
            _state.value = _state.value.copy(ownerBridgeArmed = armed)
            // Warm up BeaconStore table & SK checkpoint in background so pressing Play is instant
            withContext(Dispatchers.Default) {
                runCatching {
                    val table = FindMyBeaconMatcher.loadAndDeriveTable(appContext)
                    val caseRec = table.records.firstOrNull { it.kind == NearbyTargetKind.CASE }
                    val seed = caseRec?.primarySecrets?.firstOrNull()?.second
                    if (caseRec != null && seed != null) {
                        val step = loadLearnedOwnerStep(System.currentTimeMillis())
                            ?: estimateWallClockPrimaryStep(caseRec, System.currentTimeMillis())
                        if (step != null && step > 0) {
                            BeaconRatchet.deriveSymmetricKey(seed, (step - 2).coerceAtLeast(0))
                        }
                    }
                }
            }
        }
    }

    fun clearDebugLog() {
        _state.value = _state.value.copy(debugLogs = emptyList())
    }

    /**
     * Pre-connects and encrypts the Owner GATT channel (0xFD44 / 4F860002 + CCCD) in the
     * background when a Find My / Nearby screen opens (matching iOS `searchpartyd`), so tapping
     * the Play Sound icon writes `CMD_OWNER_START` immediately (< 100ms) instead of waiting
     * several seconds for BLE scan + connect + service discovery + LTK handshake.
     */
    @SuppressLint("MissingPermission")
    fun warmUp(
        preferredDevice: BluetoothDevice? = null,
        preferredMac: String? = null,
        fmnaState: String? = null
    ) {
        if (!hasRequiredBluetoothPermissions()) return
        val adapter = bluetoothManager?.adapter ?: return
        if (!adapter.isEnabled) return
        if (_state.value.isPlaying || _state.value.isBusy || warmReady || warmUpOnly) return

        val token = ++sessionToken
        warmUpOnly = true
        warmReady = false
        scanJob?.cancel()
        scanJob = scope.launch {
            val vendorHookOn = me.kavishdevar.librepods.utils.XposedState.isVendorIdHookEnabled
            if (!vendorHookOn) {
                warmUpOnly = false
                return@launch
            }
            val armed = if (ownerBridgeChecked) {
                _state.value.ownerBridgeArmed
            } else {
                withContext(Dispatchers.IO) { checkOwnerBridgeArmed() }.also {
                    ownerBridgeChecked = true
                    _state.value = _state.value.copy(ownerBridgeArmed = it)
                }
            }
            if (!armed || token != sessionToken || !warmUpOnly) {
                warmUpOnly = false
                return@launch
            }
            // Resolve Case MAC (in-memory/prefs cache -> fast 2.5s BLE scan -> direct ratchet)
            // so warmUp ALWAYS establishes the encrypted Owner GATT before the user taps Play Sound.
            val resolved = resolveCaseTarget(
                adapter = adapter,
                preferredDevice = preferredDevice,
                preferredMac = preferredMac,
                knownFmnaState = fmnaState,
                token = token
            )
            if (resolved == null || token != sessionToken || !warmUpOnly) {
                warmUpOnly = false
                return@launch
            }
            pendingTargetDevice = resolved.device
            pendingTargetMac = resolved.mac
            pendingFmnaState = resolved.fmnaState
            fallbackAllowed = false
            pendingOwnerCandidates.clear()
            currentOwnerCandidate = null
            appendLog("Pre-warming Owner Case GATT for instant Play Sound → ${resolved.mac} (${resolved.addressTypeLabel})")
            beginAttempt(AttemptKind.OWNER, token)
        }
    }

    /**
     * Triggers sound playback on the Charging Case.
     * Reuses a pre-warmed GATT connection (< 100ms) or the rotating [BluetoothDevice] already
     * discovered by [NearbyFinder] / cached by [OwnerConfigStore]; otherwise runs a short BLE scan.
     */
    @SuppressLint("MissingPermission")
    fun startSound(
        preferredDevice: BluetoothDevice? = null,
        preferredMac: String? = null,
        fmnaState: String? = null
    ) {
        if (!hasRequiredBluetoothPermissions()) {
            _state.value = _state.value.copy(
                phase = CaseSoundPhase.ERROR,
                isBusy = false,
                isPlaying = false,
                errorMessage = "Bluetooth Scan/Connect permissions are required to ring the Case."
            )
            return
        }
        val adapter = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _state.value = _state.value.copy(
                phase = CaseSoundPhase.ERROR,
                isBusy = false,
                isPlaying = false,
                errorMessage = "Bluetooth is turned off."
            )
            return
        }

        // Instant fast-path: if warmUp() (or a previous Play/Stop cycle) already holds an
        // encrypted 4F860002 + CCCD GATT connection, write CMD_OWNER_START immediately (< 50ms)!
        val readyGatt = activeGatt
        val readyChar = activeCharacteristic
        if ((warmReady || awaitingStopClose) && readyGatt != null && readyChar != null && !_state.value.isPlaying) {
            val wasStopping = awaitingStopClose
            warmReady = false
            warmUpOnly = false
            awaitingStopClose = false
            invalidStateRetried = false
            warmIdleJob?.cancel()
            warmIdleJob = null
            warmKeepAliveJob?.cancel()
            warmKeepAliveJob = null
            autoRewarmCount = 0
            val token = sessionToken
            if (wasStopping) {
                appendLog("Instant Play Sound: reusing stopping Owner Case GATT after 120ms settle!")
                handler.postDelayed({
                    if (token == sessionToken && activeGatt === readyGatt) {
                        sendStartCommand(readyGatt, readyChar, _state.value.activeChannel, token)
                    }
                }, 120L)
            } else {
                appendLog("Instant Play Sound: reusing pre-warmed encrypted Case GATT!")
                sendStartCommand(readyGatt, readyChar, _state.value.activeChannel, token)
            }
            return
        }

        // If a warmUp is already connecting/discovering/encrypting, promote it into an active
        // startSound so it triggers immediately once CCCD finishes (no teardown/reconnect delay!).
        if (warmUpOnly && (activeGatt != null || scanJob?.isActive == true) && !_state.value.isPlaying) {
            warmUpOnly = false
            warmIdleJob?.cancel()
            warmIdleJob = null
            warmKeepAliveJob?.cancel()
            warmKeepAliveJob = null
            autoRewarmCount = 0
            fallbackAllowed = _state.value.mode == CaseSoundMode.AUTO
            appendLog("Promoting in-flight warmUp into active Play Sound…")
            _state.value = _state.value.copy(
                isBusy = true,
                userMessage = "Starting Case sound…",
                errorMessage = null
            )
            return
        }
        // User-initiated Case sound always preempts any background Owner Keep-Alive!
        CaseGattCoordinator.preemptBackgroundNow("CaseSoundPlayer")

        // Tear down any prior session cleanly
        teardownConnection(resetState = false)
        val token = ++sessionToken
        val mode = _state.value.mode

        _state.value = _state.value.copy(
            phase = CaseSoundPhase.SCANNING,
            activeChannel = CaseSoundChannel.NONE,
            isBusy = true,
            isPlaying = false,
            discoveredServices = emptyList(),
            cccdStatus = "–",
            lastSentHex = "–",
            lastIndicationHex = "–",
            connectionStatus = "Preparing…",
            userMessage = "Looking for Charging Case…",
            errorMessage = null
        )

        scanJob = scope.launch {
            val vendorHookOn = me.kavishdevar.librepods.utils.XposedState.isVendorIdHookEnabled
            val armed = if (!vendorHookOn) {
                ownerBridgeChecked = false
                _state.value = _state.value.copy(ownerBridgeArmed = false)
                false
            } else if (ownerBridgeChecked) {
                _state.value.ownerBridgeArmed
            } else {
                withContext(Dispatchers.IO) { checkOwnerBridgeArmed() }.also {
                    ownerBridgeChecked = true
                    _state.value = _state.value.copy(ownerBridgeArmed = it)
                }
            }
            if (token != sessionToken) return@launch
            appendLog("Start requested: mode=${mode.name}, ownerBridgeArmed=$armed")

            val resolved = resolveCaseTarget(
                adapter = adapter,
                preferredDevice = preferredDevice,
                preferredMac = preferredMac,
                knownFmnaState = fmnaState,
                token = token
            )
            if (token != sessionToken) return@launch
            if (resolved == null) {
                _state.value = _state.value.copy(
                    phase = CaseSoundPhase.ERROR,
                    isBusy = false,
                    isPlaying = false,
                    connectionStatus = "Case not found",
                    userMessage = null,
                    errorMessage = "Charging Case BLE beacon not found within ${SCAN_TIMEOUT_MS / 1000}s. " +
                        "Make sure Find My keys are imported and the Case is within BLE range."
                )
                return@launch
            }

            pendingTargetDevice = resolved.device
            pendingTargetMac = resolved.mac
            pendingFmnaState = resolved.fmnaState
            _state.value = _state.value.copy(
                targetMac = resolved.mac,
                targetAddressType = resolved.addressTypeLabel,
                fmnaAdvertisedState = resolved.fmnaState
            )
            appendLog(
                "Target Case resolved: mac=${resolved.mac} (${resolved.addressTypeLabel}) " +
                    "fmnaState=${resolved.fmnaState}"
            )

            when (mode) {
                CaseSoundMode.OWNER_ONLY -> {
                    fallbackAllowed = false
                    pendingOwnerCandidates.clear()
                    currentOwnerCandidate = null
                    if (armed) {
                        beginAttempt(AttemptKind.OWNER, token)
                    } else {
                        appendLog("Owner mode unavailable (Act as an Apple device off / bridge unarmed) → using DULT")
                        beginAttempt(AttemptKind.DULT, token)
                    }
                }
                CaseSoundMode.DULT_ONLY -> {
                    fallbackAllowed = false
                    pendingOwnerCandidates.clear()
                    currentOwnerCandidate = null
                    beginAttempt(AttemptKind.DULT, token)
                }
                CaseSoundMode.AUTO -> {
                    pendingOwnerCandidates.clear()
                    currentOwnerCandidate = null
                    if (armed) {
                        fallbackAllowed = true
                        beginAttempt(AttemptKind.OWNER, token)
                    } else {
                        fallbackAllowed = false
                        appendLog("Owner Stage-2 LTK not armed → using Non-Owner / DULT directly")
                        beginAttempt(AttemptKind.DULT, token)
                    }
                }
            }
        }
    }

    /** Sends the appropriate Stop opcode on the active GATT connection, then disconnects cleanly. */
    @SuppressLint("MissingPermission")
    fun stopSound() {
        val gatt = activeGatt
        val char = activeCharacteristic
        val channel = _state.value.activeChannel
        if (gatt != null && char != null && _state.value.isPlaying) {
            val stopCmd = when (channel) {
                CaseSoundChannel.OWNER_FD44 -> CMD_OWNER_STOP
                CaseSoundChannel.FMNA_NON_OWNER_FD44 -> CMD_FMNA_NON_OWNER_STOP
                CaseSoundChannel.DULT_STANDARD -> CMD_DULT_STOP
                CaseSoundChannel.NONE -> null
            }
            if (stopCmd != null) {
                awaitingStopClose = true
                val hex = stopCmd.toSpacedHex()
                appendLog("TX Stop (${channel.label}): $hex")
                _state.value = _state.value.copy(
                    phase = CaseSoundPhase.STOPPING,
                    isBusy = true,
                    lastSentHex = hex,
                    userMessage = "Stopping Case sound…"
                )
                val rc = writeCharValue(gatt, char, stopCmd)
                appendLog("writeCharacteristic(stop) rc=$rc")
                val token = sessionToken
                handler.postDelayed({
                    if (token == sessionToken && awaitingStopClose) {
                        if (channel == CaseSoundChannel.OWNER_FD44 && activeGatt === gatt && activeCharacteristic === char) {
                            keepOwnerGattWarm(token, "Case sound stopped.")
                        } else {
                            teardownConnection(resetState = false)
                            _state.value = _state.value.copy(
                                phase = CaseSoundPhase.IDLE,
                                isBusy = false,
                                isPlaying = false,
                                connectionStatus = "Disconnected",
                                userMessage = "Case sound stopped."
                            )
                        }
                    }
                }, STOP_WAIT_MS)
                return
            }
        }

        // If user tapped Stop while already warm/idle, keep the warm GATT alive!
        if (warmReady && activeGatt != null && activeCharacteristic != null && !_state.value.isPlaying) {
            _state.value = _state.value.copy(
                phase = CaseSoundPhase.IDLE,
                isBusy = false,
                isPlaying = false,
                userMessage = "Stopped."
            )
            return
        }

        sessionToken++
        teardownConnection(resetState = false)
        _state.value = _state.value.copy(
            phase = CaseSoundPhase.IDLE,
            isBusy = false,
            isPlaying = false,
            connectionStatus = "Disconnected",
            userMessage = "Stopped."
        )
    }

    /**
     * Keeps the encrypted Owner GATT connection open and ready after pre-warm, Stop Sound, or
     * Sound Completed (matching iOS `searchpartyd`) so consecutive Play Sound taps trigger in < 50ms.
     */
    private fun keepOwnerGattWarm(token: Int, message: String? = null) {
        if (token != sessionToken || activeGatt == null || activeCharacteristic == null) return
        timeoutJob?.cancel()
        timeoutJob = null
        awaitingStopClose = false
        warmUpOnly = false
        warmReady = true
        invalidStateRetried = false
        _state.value = _state.value.copy(
            phase = CaseSoundPhase.IDLE,
            isBusy = false,
            isPlaying = false,
            connectionStatus = "Case ready",
            userMessage = message ?: _state.value.userMessage
        )
        warmIdleJob?.cancel()
        warmIdleJob = scope.launch {
            delay(WARM_IDLE_TIMEOUT_MS)
            if (token == sessionToken && warmReady && !_state.value.isPlaying) {
                appendLog("Pre-warmed Case GATT idle timeout (${WARM_IDLE_TIMEOUT_MS / 1000}s) – releasing")
                teardownConnection(resetState = false)
            }
        }
        // Apple's AirPods Case firmware drops idle Owner GATT links after ~10 seconds of silence.
        // Send a harmless ATT read on GAP Device Name (0x2A00) every 6 seconds while warm so the
        // encrypted link stays alive for instant Play Sound taps.
        warmKeepAliveJob?.cancel()
        warmKeepAliveJob = scope.launch {
            while (token == sessionToken && warmReady && !_state.value.isPlaying) {
                delay(6_000L)
                if (token != sessionToken || !warmReady || _state.value.isPlaying) break
                val gatt = activeGatt ?: break
                val nameChar = gatt.getService(UUID_SVC_GAP)?.getCharacteristic(UUID_CHAR_DEVICE_NAME)
                if (nameChar != null) {
                    runCatching { gatt.readCharacteristic(nameChar) }
                } else {
                    runCatching { gatt.readRemoteRssi() }
                }
            }
        }
    }

    fun close() {
        sessionToken++
        teardownConnection(resetState = true)
        scope.cancel()
    }

    @SuppressLint("MissingPermission")
    private fun beginAttempt(attempt: AttemptKind, token: Int) {
        if (token != sessionToken) return
        val device = pendingTargetDevice ?: return
        val mac = pendingTargetMac ?: device.address.uppercase(Locale.US)
        currentAttempt = attempt
        awaitingStopClose = false
        activeCharacteristic = null

        val label = if (attempt == AttemptKind.OWNER) "Owner (4F860002)" else "Non-Owner / DULT"
        if (!warmUpOnly) {
            _state.value = _state.value.copy(
                phase = CaseSoundPhase.CONNECTING,
                isBusy = true,
                isPlaying = false,
                discoveredServices = emptyList(),
                cccdStatus = "–",
                connectionStatus = "Connecting ($label)…",
                userMessage = "Connecting to Case ($label)…",
                errorMessage = null
            )
        }

        scope.launch {
            if (activeGattLease == null) {
                val acquired = CaseGattCoordinator.acquire(
                    owner = "CaseSoundPlayer",
                    priority = CaseGattCoordinator.Priority.USER_HIGH,
                    waitTimeoutMs = 4_000L
                )
                if (token != sessionToken) {
                    CaseGattCoordinator.releaseImmediate(acquired)
                    return@launch
                }
                if (acquired == null) {
                    _state.value = _state.value.copy(phase = CaseSoundPhase.ERROR, isBusy = false,
                        isPlaying = false, errorMessage = "Case connection busy. Please retry.")
                    return@launch
                }
                activeGattLease = acquired
            } else if (token != sessionToken) {
                return@launch
            }
            if (attempt == AttemptKind.OWNER) {
                if (currentOwnerCandidate == null && pendingOwnerCandidates.isEmpty()) {
                    val candidates = withContext(Dispatchers.Default) {
                        deriveRotatingCaseLtkCandidates(mac)
                    }
                    if (token != sessionToken) return@launch
                    pendingOwnerCandidates.addAll(candidates)
                }
                val candidate = pendingOwnerCandidates.removeFirstOrNull()
                currentOwnerCandidate = candidate

                val persisted = withContext(Dispatchers.IO) {
                    if (candidate != null) {
                        runCatching {
                            OwnerConfigStore.updateRandomSlot(
                                mac = mac,
                                ltk = candidate.ltk,
                                reverse = candidate.reverse
                            )
                        }.getOrDefault(false)
                    } else {
                        runCatching { OwnerConfigStore.updateRandomMac(mac) }.getOrDefault(false)
                    }
                }
                if (token != sessionToken) return@launch
                if (candidate != null) {
                    appendLog(
                        "Trying Owner LTK for $mac: step=${candidate.step} (${candidate.label}, " +
                            "rev=${candidate.reverse}, hash=${fnv1aHex(candidate.ltk)}, " +
                            "remaining=${pendingOwnerCandidates.size}) -> persisted=$persisted"
                    )
                } else {
                    appendLog("OwnerConfigStore.updateRandomMac($mac) (fallback static LTK) -> persisted=$persisted")
                }
            } else if (_state.value.ownerBridgeArmed) {
                // Temporarily park random_mac so the Bluetooth GATT auth hook does not force
                // link-layer encryption on an unauthenticated Non-Owner / DULT connection.
                val cleared = withContext(Dispatchers.IO) {
                    runCatching { OwnerConfigStore.updateRandomMac("00:00:00:00:00:00") }.getOrDefault(false)
                }
                if (token != sessionToken) return@launch
                appendLog("Parked random_mac for unencrypted DULT attempt -> $cleared")
            }



            appendLog("connectGatt(TRANSPORT_LE) → $mac [$label]")
            startAttemptTimeout(token, label)
            val gatt = runCatching {
                device.connectGatt(appContext, false, gattCallback(token), BluetoothDevice.TRANSPORT_LE)
            }.getOrNull()

            if (gatt == null) {
                handleAttemptFailure(token, "connectGatt returned null for $mac")
                return@launch
            }
            activeGatt = gatt
        }
    }

    private fun startAttemptTimeout(token: Int, label: String) {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (token != sessionToken) return@launch
            if (_state.value.isPlaying) return@launch
            handleAttemptFailure(token, "Timeout (${CONNECT_TIMEOUT_MS / 1000}s) during $label")
        }
    }

    private fun handleAttemptFailure(
        token: Int,
        reason: String,
        isExplicitRejection: Boolean = false
    ) {
        if (token != sessionToken) return
        val wasWarmUp = warmUpOnly
        appendLog("Attempt ${currentAttempt.name} failed (warmUp=$wasWarmUp): $reason")
        if (reason.startsWith("Timeout")) {
            OwnerConfigStore.clearCachedRandomMac()
        }
        teardownGattOnly()
        if (wasWarmUp) {
            // Silent pre-warm failure: leave UI clean so manual Play Sound still works normally.
            return
        }

        if (currentAttempt == AttemptKind.OWNER && pendingOwnerCandidates.isNotEmpty() && reason.contains("0x08")) {
            val nextStep = pendingOwnerCandidates.firstOrNull()?.step
            appendLog("Owner step=${currentOwnerCandidate?.step} timed out (0x08) → trying next LTK step=$nextStep…")
            scope.launch {
                delay(350L)
                if (token == sessionToken) {
                    beginAttempt(AttemptKind.OWNER, token)
                }
            }
            return
        }

        if (currentAttempt == AttemptKind.OWNER && fallbackAllowed) {
            fallbackAllowed = false
            appendLog("Auto-fallback: switching from Owner (4F860002) → Non-Owner / DULT")
            scope.launch {
                delay(450L)
                if (token == sessionToken) {
                    beginAttempt(AttemptKind.DULT, token)
                }
            }
            return
        }

        val friendly = if (isExplicitRejection || currentAttempt == AttemptKind.DULT) {
            if (pendingFmnaState == "NEAR_OWNER" || isExplicitRejection) {
                "Case rejected sound ($reason) – Non-Owner/DULT sound only works in Separated mode. " +
                    "Use Owner mode (with BLE LTK) or RSSI Nearby Finding while nearby."
            } else {
                "Case sound failed: $reason"
            }
        } else {
            "Owner Case sound failed ($reason). Make sure Stage-2 LTK hook & random_ltk are active, " +
                "or switch to Non-Owner / DULT when Separated."
        }

        _state.value = _state.value.copy(
            phase = if (isExplicitRejection) CaseSoundPhase.REJECTED else CaseSoundPhase.ERROR,
            isBusy = false,
            isPlaying = false,
            connectionStatus = "Failed: $reason",
            userMessage = null,
            errorMessage = friendly
        )
    }

    private fun gattCallback(token: Int) = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                if (token != sessionToken || activeGatt !== gatt) {
                    runCatching { gatt.close() }
                    return@post
                }
                appendLog("onConnectionStateChange: state=$newState status=${hexStatus(status)}")
                when {
                    newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS -> {
                        pendingTargetMac?.let { saveVerifiedCaseMac(it) }
                        _state.value = _state.value.copy(
                            phase = CaseSoundPhase.DISCOVERING,
                            connectionStatus = "Connected – discovering services…"
                        )
                        val started = gatt.discoverServices()
                        appendLog("discoverServices() -> $started")
                        if (!started) {
                            handleAttemptFailure(token, "discoverServices() returned false")
                        }
                    }

                    newState == BluetoothProfile.STATE_DISCONNECTED -> {
                        val wasPlaying = _state.value.isPlaying
                        val wasStopping = awaitingStopClose
                        val wasWarm = warmReady
                        val lastMac = pendingTargetMac
                        teardownGattOnly()
                        if (wasStopping) {
                            _state.value = _state.value.copy(
                                phase = CaseSoundPhase.IDLE,
                                isBusy = false,
                                isPlaying = false,
                                connectionStatus = "Disconnected",
                                userMessage = "Case sound stopped."
                            )
                        } else if (wasPlaying) {
                            _state.value = _state.value.copy(
                                phase = CaseSoundPhase.COMPLETED,
                                isBusy = false,
                                isPlaying = false,
                                connectionStatus = "Disconnected (${hexStatus(status)})",
                                userMessage = "Case sound finished."
                            )
                        } else if (wasWarm) {
                            appendLog("Pre-warmed Case GATT closed by Case (${gattStatusExplain(status)}) – re-warming silently")
                            _state.value = _state.value.copy(
                                phase = CaseSoundPhase.IDLE,
                                isBusy = false,
                                isPlaying = false,
                                connectionStatus = "Disconnected"
                            )
                            if (autoRewarmCount < 2 && lastMac != null) {
                                autoRewarmCount++
                                handler.postDelayed({
                                    if (!_state.value.isPlaying && !_state.value.isBusy && !warmReady) {
                                        warmUp(preferredMac = lastMac)
                                    }
                                }, 350L)
                            }
                        } else {
                            handleAttemptFailure(token, "Disconnected (${gattStatusExplain(status)})")
                        }
                    }

                    status != BluetoothGatt.GATT_SUCCESS -> {
                        handleAttemptFailure(token, "GATT error ${gattStatusExplain(status)}")
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            handler.post {
                if (token != sessionToken || activeGatt !== gatt) return@post
                appendLog("onServicesDiscovered: status=${hexStatus(status)} (${gatt.services.size} services)")
                val summaries = gatt.services.map { svc ->
                    val chars = svc.characteristics.joinToString(", ") { shortUuid(it.uuid) }
                    "${shortUuid(svc.uuid)} [$chars]"
                }
                _state.value = _state.value.copy(discoveredServices = summaries)
                summaries.forEach { appendLog("  SVC $it") }

                if (status != BluetoothGatt.GATT_SUCCESS) {
                    handleAttemptFailure(token, "Service discovery failed (${hexStatus(status)})")
                    return@post
                }

                val selected: Pair<CaseSoundChannel, BluetoothGattCharacteristic>? = when (currentAttempt) {
                    AttemptKind.OWNER -> {
                        gatt.getService(UUID_SVC_FD44)
                            ?.getCharacteristic(UUID_CHAR_OWNER_0002)
                            ?.let { CaseSoundChannel.OWNER_FD44 to it }
                    }
                    AttemptKind.DULT -> {
                        gatt.getService(UUID_SVC_FD44)
                            ?.getCharacteristic(UUID_CHAR_NON_OWNER_0003)
                            ?.let { CaseSoundChannel.FMNA_NON_OWNER_FD44 to it }
                            ?: gatt.getService(UUID_SVC_DULT)
                                ?.getCharacteristic(UUID_CHAR_DULT_NON_OWNER)
                                ?.let { CaseSoundChannel.DULT_STANDARD to it }
                    }
                }

                if (selected == null) {
                    val wanted = if (currentAttempt == AttemptKind.OWNER) {
                        "0xFD44 / 4F860002"
                    } else {
                        "0xFD44 / 4F860003 or DULT 15190001 / 8E0C0001"
                    }
                    handleAttemptFailure(token, "Missing $wanted on Case")
                    return@post
                }

                val (channel, characteristic) = selected
                activeCharacteristic = characteristic
                val cccd = characteristic.getDescriptor(UUID_CCCD)
                val notifOk = gatt.setCharacteristicNotification(characteristic, true)
                appendLog("Selected ${channel.label}; setCharacteristicNotification=$notifOk")

                _state.value = _state.value.copy(
                    activeChannel = channel,
                    phase = CaseSoundPhase.ENABLING_CCCD,
                    connectionStatus = "Enabling indications (${channel.label})…",
                    userMessage = "Enabling GATT indications…"
                )

                if (cccd == null) {
                    appendLog("CCCD 0x2902 missing – proceeding directly to command write")
                    _state.value = _state.value.copy(cccdStatus = "No 0x2902 descriptor")
                    sendStartCommand(gatt, characteristic, channel, token)
                    return@post
                }

                val supportsIndicate =
                    (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                val cccdValue = if (supportsIndicate) {
                    BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                } else {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                }
                if (currentAttempt == AttemptKind.OWNER) {
                    // Wait for Android's post-discovery LL_CONNECTION_UPDATE_IND and internal
                    // GAP client (gatt_if=42) to settle so LE_START_ENCRYPTION does not collide
                    // with an in-flight Link Layer procedure or unencrypted ATT transaction.
                    appendLog("Waiting ${OWNER_LL_SETTLE_MS}ms for LL settle before Owner CCCD…")
                    handler.postDelayed({
                        if (token == sessionToken && activeGatt === gatt) {
                            writeCccdWithRetry(gatt, cccd, cccdValue, attempt = 0, token = token)
                        }
                    }, OWNER_LL_SETTLE_MS)
                } else {
                    writeCccdWithRetry(gatt, cccd, cccdValue, attempt = 0, token = token)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            handler.post {
                if (token != sessionToken || activeGatt !== gatt) return@post
                appendLog("onDescriptorWrite(${shortUuid(descriptor.uuid)}): status=${hexStatus(status)}")
                _state.value = _state.value.copy(
                    cccdStatus = if (status == BluetoothGatt.GATT_SUCCESS) {
                        "Enabled (${hexStatus(status)})"
                    } else {
                        "Failed (${gattStatusExplain(status)})"
                    }
                )
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    handleAttemptFailure(
                        token = token,
                        reason = "CCCD write failed (${gattStatusExplain(status)})",
                        isExplicitRejection = status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                            status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION
                    )
                    return@post
                }

                if (currentAttempt == AttemptKind.OWNER) {
                    currentOwnerCandidate?.let { saveLearnedOwnerStep(it.step) }
                }

                val char = activeCharacteristic
                if (char == null) {
                    handleAttemptFailure(token, "Control characteristic lost after CCCD write")
                    return@post
                }
                if (warmUpOnly) {
                    appendLog("Case GATT pre-warmed & encrypted – ready for instant Play Sound")
                    keepOwnerGattWarm(token, null)
                    return@post
                }
                invalidStateRetried = false
                sendStartCommand(gatt, char, _state.value.activeChannel, token)
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            handler.post {
                if (token != sessionToken || activeGatt !== gatt) return@post
                appendLog(
                    "onCharacteristicWrite(${shortUuid(characteristic.uuid)}): status=${hexStatus(status)}"
                )
                if (awaitingStopClose) {
                    return@post
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    handleAttemptFailure(
                        token = token,
                        reason = "Command write rejected (${gattStatusExplain(status)})",
                        isExplicitRejection = true
                    )
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            val data = characteristic.value ?: return
            handleIndication(gatt, characteristic.uuid, data, token)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleIndication(gatt, characteristic.uuid, value, token)
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCccdWithRetry(
        gatt: BluetoothGatt,
        cccd: BluetoothGattDescriptor,
        value: ByteArray,
        attempt: Int,
        token: Int
    ) {
        if (token != sessionToken) return
        val rc = writeDescriptorValue(gatt, cccd, value)
        appendLog("writeDescriptor(CCCD ${value.toSpacedHex()}) rc=$rc (try ${attempt + 1})")
        if (rc == BluetoothStatusCodes.SUCCESS) {
            _state.value = _state.value.copy(cccdStatus = "Writing ${value.toSpacedHex()}…")
            return
        }
        if (attempt < 4) {
            handler.postDelayed({
                if (token == sessionToken && activeGatt === gatt) {
                    writeCccdWithRetry(gatt, cccd, value, attempt + 1, token)
                }
            }, 260L)
        } else {
            handleAttemptFailure(token, "writeDescriptor rejected by stack (rc=$rc)")
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendStartCommand(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        channel: CaseSoundChannel,
        token: Int
    ) {
        val cmd = when (channel) {
            CaseSoundChannel.OWNER_FD44 -> CMD_OWNER_START
            CaseSoundChannel.FMNA_NON_OWNER_FD44 -> CMD_FMNA_NON_OWNER_START
            CaseSoundChannel.DULT_STANDARD -> CMD_DULT_START
            CaseSoundChannel.NONE -> return
        }
        val hex = cmd.toSpacedHex()
        _state.value = _state.value.copy(
            phase = CaseSoundPhase.SENDING_START,
            lastSentHex = hex,
            connectionStatus = "Sending start command…",
            userMessage = "Triggering Case speaker…"
        )
        val rc = writeCharValue(gatt, characteristic, cmd)
        appendLog("TX Start (${channel.label}): $hex -> rc=$rc")
        if (rc != BluetoothStatusCodes.SUCCESS) {
            handleAttemptFailure(token, "writeCharacteristic failed (rc=$rc)")
        }
    }

    private fun handleIndication(gatt: BluetoothGatt, uuid: UUID, value: ByteArray, token: Int) {
        handler.post {
                if (token != sessionToken || activeGatt !== gatt) return@post
            val hex = value.toSpacedHex()
            appendLog("RX Indication(${shortUuid(uuid)}): $hex")
            _state.value = _state.value.copy(lastIndicationHex = hex)

            when (_state.value.activeChannel) {
                CaseSoundChannel.OWNER_FD44 -> parseFmnaIndication(value, domain = 0x02, token = token)
                CaseSoundChannel.FMNA_NON_OWNER_FD44 -> parseFmnaIndication(value, domain = 0x03, token = token)
                CaseSoundChannel.DULT_STANDARD -> parseDultIndication(value, token = token)
                CaseSoundChannel.NONE -> Unit
            }
        }
    }

    private fun parseFmnaIndication(data: ByteArray, domain: Int, token: Int) {
        if (data.size < 3) return
        val b0 = data[0].toInt() and 0xFF
        val b1 = data[1].toInt() and 0xFF
        val b2 = data[2].toInt() and 0xFF

        // Current Primary Key Index notification: 01 0a 02 <u32_le_step>
        if (b0 == 0x01 && b1 == 0x0A && b2 == 0x02 && data.size >= 7) {
            val reportedStep = (data[3].toInt() and 0xFF) or
                ((data[4].toInt() and 0xFF) shl 8) or
                ((data[5].toInt() and 0xFF) shl 16) or
                ((data[6].toInt() and 0xFF) shl 24)
            if (reportedStep >= 0) {
                saveLearnedOwnerStep(reportedStep)
                appendLog("Case reported active Primary Key Index=$reportedStep (saved for instant reconnect)")
            }
            return
        }

        // Sound Completed: 01 0d <domain>
        if (b0 == 0x01 && b1 == 0x0D && b2 == domain) {
            timeoutJob?.cancel()
            if (domain == 0x02 && activeGatt != null && activeCharacteristic != null) {
                appendLog("Case sound finished – keeping Owner GATT warm for instant replay")
                keepOwnerGattWarm(token, "Case sound finished.")
            } else {
                teardownGattOnly()
                _state.value = _state.value.copy(
                    phase = CaseSoundPhase.COMPLETED,
                    isBusy = false,
                    isPlaying = false,
                    connectionStatus = "Completed",
                    userMessage = "Case sound finished."
                )
            }
            return
        }

        // Command Response: 01 0b <domain> <opLo> <opHi> <statusLo> <statusHi>
        if (b0 == 0x01 && b1 == 0x0B && b2 == domain && data.size >= 7) {
            val op = (data[3].toInt() and 0xFF) or ((data[4].toInt() and 0xFF) shl 8)
            val status = (data[5].toInt() and 0xFF) or ((data[6].toInt() and 0xFF) shl 8)
            appendLog("FMNA Response: op=0x%04x status=0x%04x".format(Locale.US, op, status))

            if (awaitingStopClose) {
                if (domain == 0x02 && activeGatt != null && activeCharacteristic != null) {
                    appendLog("Case sound stopped – keeping Owner GATT warm for instant replay")
                    keepOwnerGattWarm(token, "Case sound stopped.")
                } else {
                    teardownGattOnly()
                    _state.value = _state.value.copy(
                        phase = CaseSoundPhase.IDLE,
                        isBusy = false,
                        isPlaying = false,
                        connectionStatus = "Disconnected",
                        userMessage = "Case sound stopped."
                    )
                }
                return
            }

            if (status == 0x0000) {
                timeoutJob?.cancel()
                invalidStateRetried = false
                val modeName = if (domain == 0x02) "Owner mode" else "Non-Owner mode"
                _state.value = _state.value.copy(
                    phase = CaseSoundPhase.PLAYING,
                    isBusy = false,
                    isPlaying = true,
                    connectionStatus = "Playing ($modeName)",
                    userMessage = "Case speaker is playing ($modeName).",
                    errorMessage = null
                )
            } else if (domain == 0x02 && status == 0x0001 && !invalidStateRetried) {
                // Case returned Invalid_state (e.g. still ringing from a rapid prior tap):
                // send Stop -> brief settle -> retry Start on the same encrypted Owner GATT!
                val gatt = activeGatt
                val char = activeCharacteristic
                if (gatt != null && char != null) {
                    invalidStateRetried = true
                    appendLog("Owner Start got Invalid_state – sending Stop and retrying Start in 220ms…")
                    writeCharValue(gatt, char, CMD_OWNER_STOP)
                    handler.postDelayed({
                        if (token == sessionToken && activeGatt === gatt && activeCharacteristic === char) {
                            sendStartCommand(gatt, char, CaseSoundChannel.OWNER_FD44, token)
                        }
                    }, 220L)
                } else {
                    handleAttemptFailure(token, "Invalid_state", isExplicitRejection = true)
                }
            } else {
                val statusName = when (status) {
                    0x0001 -> "Invalid_state"
                    0x0002 -> "Invalid_configuration"
                    0x0003 -> "Invalid_length"
                    0x0004 -> "Invalid_param"
                    0xFFFF -> "Invalid_command"
                    else -> "status=0x%04x".format(Locale.US, status)
                }
                handleAttemptFailure(token, statusName, isExplicitRejection = true)
            }
        }
    }

    private fun parseDultIndication(data: ByteArray, token: Int) {
        if (data.size < 2) return
        val op = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        appendLog("DULT Indication: op=0x%04x len=${data.size}".format(Locale.US, op))

        // 0x0303 = Sound_Completed
        if (op == 0x0303) {
            timeoutJob?.cancel()
            teardownGattOnly()
            _state.value = _state.value.copy(
                phase = CaseSoundPhase.COMPLETED,
                isBusy = false,
                isPlaying = false,
                connectionStatus = "Completed",
                userMessage = "Case sound finished."
            )
            return
        }

        // 0x0302 = Command_Response (u16 op + u16 echoed_cmd + u16 response_status)
        if (op == 0x0302 && data.size >= 6) {
            val echoedCmd = (data[2].toInt() and 0xFF) or ((data[3].toInt() and 0xFF) shl 8)
            val status = (data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8)
            appendLog(
                "DULT Command_Response: cmd=0x%04x status=0x%04x".format(Locale.US, echoedCmd, status)
            )
            if (awaitingStopClose) {
                teardownGattOnly()
                _state.value = _state.value.copy(
                    phase = CaseSoundPhase.IDLE,
                    isBusy = false,
                    isPlaying = false,
                    connectionStatus = "Disconnected",
                    userMessage = "Case sound stopped."
                )
                return
            }
            if (status == 0x0000) {
                timeoutJob?.cancel()
                _state.value = _state.value.copy(
                    phase = CaseSoundPhase.PLAYING,
                    isBusy = false,
                    isPlaying = true,
                    connectionStatus = "Playing (DULT)",
                    userMessage = "Case speaker is playing (DULT).",
                    errorMessage = null
                )
            } else {
                val statusName = when (status) {
                    0x0001 -> "Invalid_state"
                    0x0002 -> "Invalid_configuration"
                    0x0003 -> "Invalid_length"
                    0x0004 -> "Invalid_param"
                    0xFFFF -> "Invalid_command"
                    else -> "DULT status=0x%04x".format(Locale.US, status)
                }
                handleAttemptFailure(token, statusName, isExplicitRejection = true)
            }
        }
    }

    private data class ResolvedCaseTarget(
        val device: BluetoothDevice,
        val mac: String,
        val addressTypeLabel: String,
        val fmnaState: String
    )

    @SuppressLint("MissingPermission")
    private suspend fun resolveCaseTarget(
        adapter: BluetoothAdapter,
        preferredDevice: BluetoothDevice?,
        preferredMac: String?,
        knownFmnaState: String?,
        token: Int
    ): ResolvedCaseTarget? {
        if (preferredDevice != null) {
            val mac = preferredDevice.address.uppercase(Locale.US)
            return ResolvedCaseTarget(
                device = preferredDevice,
                mac = mac,
                addressTypeLabel = "Scanned LE (Random)",
                fmnaState = knownFmnaState ?: "UNKNOWN"
            )
        }
        if (!preferredMac.isNullOrBlank()) {
            val mac = preferredMac.uppercase(Locale.US)
            val randomDev = remoteLeDevice(adapter, mac, addressType = 1)
            if (randomDev != null) {
                return ResolvedCaseTarget(
                    device = randomDev,
                    mac = mac,
                    addressTypeLabel = "Remote LE (Random)",
                    fmnaState = knownFmnaState ?: "UNKNOWN"
                )
            }
        }
        // Zero-scan direct connect via OwnerConfigStore's last verified Case random MAC
        // (mirrors iOS searchpartyd CBMsgIdRetrievePeripheralWithAddress) when still within the
        // 15-minute BLE address rotation window.
        val cachedOwnerMac = withContext(Dispatchers.IO) {
            OwnerConfigStore.getFreshRandomMac()
        }
        if (cachedOwnerMac != null) {
            val randomDev = remoteLeDevice(adapter, cachedOwnerMac, addressType = 1)
            if (randomDev != null) {
                appendLog("Zero-scan fast path: using cached Case MAC $cachedOwnerMac")
                return ResolvedCaseTarget(
                    device = randomDev,
                    mac = cachedOwnerMac,
                    addressTypeLabel = "Cached LE (Random)",
                    fmnaState = knownFmnaState ?: "NEAR_OWNER"
                )
            }
        }

        // Run a short targeted BLE scan using FindMyBeaconMatcher to locate the rotating Case MAC
        val table = withContext(Dispatchers.Default) {
            FindMyBeaconMatcher.loadAndDeriveTable(appContext)
        }
        if (token != sessionToken) return null
        if (!table.hasKeys) {
            appendLog("No BeaconStore keys available for Case scan")
            return null
        }

        val scanner = adapter.bluetoothLeScanner ?: return null
        appendLog("Scanning for Case beacon (${table.byMac.size} derived MACs, ${SCAN_TIMEOUT_MS / 1000}s)…")

        var found: ResolvedCaseTarget? = null
        var scanFailed = false
        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (found != null || token != sessionToken || activeScanCallback !== this) return
                val dev = result.device ?: return
                val mac = dev.address?.uppercase(Locale.US) ?: return
                val rec = result.scanRecord ?: return
                val dult = rec.getServiceData(FindMyBeaconMatcher.DULT_PARCEL)
                val mfg = rec.getManufacturerSpecificData(FindMyBeaconMatcher.APPLE_COMPANY_ID)

                val hits = table.byMac[mac]?.filter { it.kind == NearbyTargetKind.CASE }
                val matched = !hits.isNullOrEmpty() || (mfg != null && matchesLongCaseAdvKey(mac, mfg, table))
                if (matched) {
                    saveVerifiedCaseMac(mac)
                    val state = decodeFmnaState(dult, mfg)
                    found = ResolvedCaseTarget(
                        device = dev,
                        mac = mac,
                        addressTypeLabel = "Scanned LE (Random)",
                        fmnaState = state
                    )
                }
            }
            override fun onScanFailed(errorCode: Int) {
                scanFailed = true
                appendLog("Case scan failed ($errorCode)")
            }
        }
        activeScanCallback = scanCallback

        val knownCaseMacs = withContext(Dispatchers.Default) {
            FindMyBeaconMatcher.buildKnownCaseMacs(appContext, table)
        }
        if (token != sessionToken) return null

        val startMs = android.os.SystemClock.elapsedRealtime()
        try {
            runCatching { FindMyScan.attach(scanner, scanCallback, knownCaseMacs) }
                .onFailure { scanFailed = true; appendLog("Case scan unavailable: ${it.message}") }
            while (found == null && !scanFailed &&
                token == sessionToken &&
                android.os.SystemClock.elapsedRealtime() - startMs < SCAN_TIMEOUT_MS
            ) {
                delay(150L)
            }
        } finally {
            FindMyScan.detach(scanCallback)
            if (activeScanCallback === scanCallback) activeScanCallback = null
        }

        // Crowd fallback: if BLE scan missed the Case among many nearby devices, fall back directly
        // to the persisted/ratcheted Case MAC (HCI LE_Create_Connection bypasses scan congestion).
        if (found == null && token == sessionToken && knownCaseMacs.isNotEmpty()) {
            val fallbackMac = knownCaseMacs.first()
            val randomDev = remoteLeDevice(adapter, fallbackMac, addressType = 1)
            if (randomDev != null) {
                appendLog("BLE scan missed Case in crowd – direct ratchet fallback to $fallbackMac")
                return ResolvedCaseTarget(
                    device = randomDev,
                    mac = fallbackMac,
                    addressTypeLabel = "Direct Ratchet LE (Random)",
                    fmnaState = knownFmnaState ?: "UNKNOWN"
                )
            }
        }
        return found
    }

    private fun matchesLongCaseAdvKey(
        macUpper: String,
        mfg: ByteArray,
        table: FindMyBeaconMatcher.BeaconTargetTable
    ): Boolean {
        val macBytes = runCatching {
            macUpper.split(':').map { it.toInt(16).toByte() }.toByteArray()
        }.getOrNull()?.takeIf { it.size == 6 } ?: return false

        var offset = 0
        while (offset + 2 <= mfg.size) {
            val type = mfg[offset].toInt() and 0xFF
            val len = mfg[offset + 1].toInt() and 0xFF
            val start = offset + 2
            val end = start + len
            if (len <= 0 || end > mfg.size) break
            if (type == FindMyBeaconMatcher.SUBTYPE_OFFLINE_FINDING &&
                len == FindMyBeaconMatcher.OFFLINE_FINDING_LONG_LEN
            ) {
                val payload = mfg.copyOfRange(start, end)
                val key = ByteArray(28)
                key[0] = ((macBytes[0].toInt() and 0x3F) or ((payload[23].toInt() and 0x03) shl 6)).toByte()
                System.arraycopy(macBytes, 1, key, 1, 5)
                System.arraycopy(payload, 1, key, 6, 22)
                val hex = key.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
                if (table.byAdvKey[hex]?.kind == NearbyTargetKind.CASE) return true
            }
            offset = end
        }
        return false
    }

    private fun decodeFmnaState(dult: ByteArray?, mfg: ByteArray?): String {
        FindMyBeaconMatcher.isDultNearOwner(dult)?.let { nearOwner ->
            return if (nearOwner) "NEAR_OWNER" else "SEPARATED"
        }
        if (mfg != null && mfg.size >= 4) {
            var offset = 0
            while (offset + 2 <= mfg.size) {
                val type = mfg[offset].toInt() and 0xFF
                val len = mfg[offset + 1].toInt() and 0xFF
                if (len <= 0 || offset + 2 + len > mfg.size) break
                if (type == FindMyBeaconMatcher.SUBTYPE_OFFLINE_FINDING) {
                    return if (len == FindMyBeaconMatcher.OFFLINE_FINDING_LONG_LEN) "SEPARATED" else "NEAR_OWNER"
                }
                offset += 2 + len
            }
        }
        return "UNKNOWN"
    }

    @SuppressLint("MissingPermission")
    private fun teardownGattOnly() {
        timeoutJob?.cancel()
        timeoutJob = null
        warmIdleJob?.cancel()
        warmIdleJob = null
        warmKeepAliveJob?.cancel()
        warmKeepAliveJob = null
        warmUpOnly = false
        warmReady = false
        val g = activeGatt
        activeGatt = null
        activeCharacteristic = null
        awaitingStopClose = false
        if (g != null) {
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
        val lease = activeGattLease
        activeGattLease = null
        CaseGattCoordinator.releaseImmediate(lease)
    }

    @SuppressLint("MissingPermission")
    private fun teardownConnection(resetState: Boolean) {
        scanJob?.cancel()
        scanJob = null
        activeScanCallback?.let { cb ->
            FindMyScan.detach(cb)
            activeScanCallback = null
        }
        teardownGattOnly()
        handler.removeCallbacksAndMessages(null)
        if (resetState) {
            _state.value = _state.value.copy(
                phase = CaseSoundPhase.IDLE,
                isBusy = false,
                isPlaying = false,
                connectionStatus = "Idle"
            )
        }
    }

    /**
     * Checks whether the local Stage-2 Owner LTK bridge is armed (without ever logging any LTK).
     */
    private fun checkOwnerBridgeArmed(): Boolean {
        if (OwnerConfigStore.isStage2Enabled()) {
            android.util.Log.i("CaseSoundPlayer", "Owner bridge active from stage2 flag")
            return true
        }
        if (OwnerConfigStore.ensureStage2Enabled()) return true
        if (!me.kavishdevar.librepods.utils.XposedState.isVendorIdHookEnabled) return false
        val directStage2 = File(STAGE2_FLAG_PATH).exists()
        val directConf = OwnerConfigStore.read()
        if (directStage2 && directConf != null && directConf.enabled) {
            return directConf.values.containsKey("random_ltk") || directConf.values.containsKey("public_ltk")
        }
        // Files under /data/misc/bluetooth are 0600 uid 1002 (bluetooth); probe via su non-destructively
        return runCatching {
            val cmd = "[ -f '$STAGE2_FLAG_PATH' ] && [ -f '${OwnerConfigStore.PATH}' ] && " +
                "grep -q '^enabled=1$' '${OwnerConfigStore.PATH}' && " +
                "grep -Eq '^(random_ltk|public_ltk)=[0-9a-fA-F]{32}$' '${OwnerConfigStore.PATH}' && echo ARMED || echo NO"
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
            proc.waitFor() == 0 && out == "ARMED"
        }.getOrDefault(false)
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
            gatt.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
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
            debugLogs = (_state.value.debugLogs + entry).takeLast(60)
        )
    }

    private fun shortUuid(uuid: UUID): String {
        val s = uuid.toString().uppercase(Locale.US)
        return if (s.endsWith("-0000-1000-8000-00805F9B34FB")) {
            "0x" + s.substring(4, 8)
        } else {
            s.take(8)
        }
    }

    private fun hexStatus(status: Int): String = "0x%02X".format(Locale.US, status)

    private fun gattStatusExplain(status: Int): String = when (status) {
        0x00 -> "0x00 SUCCESS"
        0x05 -> "0x05 INSUFFICIENT_AUTHENTICATION"
        0x08 -> "0x08 CONN_TIMEOUT"
        0x0E -> "0x0E UNLIKELY_ERROR"
        0x0F -> "0x0F INSUFFICIENT_ENCRYPTION"
        0x13 -> "0x13 REMOTE_USER_TERMINATED"
        0x16 -> "0x16 LOCAL_HOST_TERMINATED"
        0x3D -> "0x3D MIC_FAILURE (wrong/mismatched LTK)"
        0x85 -> "0x85 GATT_ERROR"
        else -> hexStatus(status)
    }

    private data class DerivedCaseLtk(
        val step: Int,
        val label: String,
        val ltk: ByteArray,
        val reverse: Boolean
    )

    /**
     * Derives an ordered queue of candidate rotating 16-byte Owner BLE LTKs for the Case.
     *
     * Derivation verified against iOS protocol captures:
     *   IK_i  = X9.63-KDF(SKN_i, "intermediate", 32)
     *   LTK_i = X9.63-KDF(IK_i, "connect", 16), forward byte order (rev = false).
     *
     * When the Case is separated from its paired iPhone, its advertised MAC can remain frozen
     * on an older primary step while its internal primary LTK counter advances every 15 min
     * (just like iOS searchpartyd's Ambiguous primary index fallback). We therefore probe
     * both the current wall-clock primary step (±2) and the matched MAC step.
     */
    private suspend fun deriveRotatingCaseLtkCandidates(macUpper: String): List<DerivedCaseLtk> {
        val table = FindMyBeaconMatcher.loadAndDeriveTable(appContext)
        if (!table.hasKeys) return emptyList()

        val caseRec = table.records.firstOrNull { it.kind == NearbyTargetKind.CASE } ?: return emptyList()
        var hit = table.byMac[macUpper]?.firstOrNull { it.kind == NearbyTargetKind.CASE }
        if (hit == null) {
            hit = withContext(FindMyBeaconMatcher.wideSearchDispatcher) {
                FindMyBeaconMatcher.wideSearchMac(appContext, table.records, macUpper)
                    ?.first
                    ?.takeIf { it.kind == NearbyTargetKind.CASE }
            }
        }

        val primarySeed = caseRec.primarySecrets.firstOrNull()?.second ?: return emptyList()
        val nowMs = System.currentTimeMillis()
        val learnedStep = loadLearnedOwnerStep(nowMs)
        val wallStep = estimateWallClockPrimaryStep(caseRec, nowMs)
        val matchedStep = hit?.step
        if (matchedStep == null && learnedStep == null && wallStep == null) {
            appendLog("No ratchet step match for Case MAC $macUpper")
            return emptyList()
        }

        val matchedIsPrimary = matchedStep != null &&
            (wallStep == null || kotlin.math.abs(matchedStep - wallStep) <= 48)
        val candidateSteps = linkedSetOf<Int>()
        if (learnedStep != null) {
            candidateSteps += learnedStep
            candidateSteps += learnedStep + 1
            candidateSteps += (learnedStep - 1).coerceAtLeast(0)
            candidateSteps += learnedStep + 2
        }
        if (matchedIsPrimary && matchedStep != null) {
            candidateSteps += matchedStep + 1
            candidateSteps += matchedStep
        }
        if (wallStep != null) {
            candidateSteps += wallStep
            candidateSteps += (wallStep - 1).coerceAtLeast(0)
            candidateSteps += wallStep + 1
            candidateSteps += (wallStep - 2).coerceAtLeast(0)
            candidateSteps += wallStep + 2
        }

        val maxCandidates = if (_state.value.mode == CaseSoundMode.AUTO) 4 else 6
        val orderedSteps = candidateSteps.take(maxCandidates)
        appendLog("Owner LTK plan: learned=$learnedStep matched=$matchedStep wall=$wallStep queue=$orderedSteps")

        val ltkMap = BeaconRatchet.deriveOwnerLtks(primarySeed, orderedSteps)
        return orderedSteps.mapNotNull { step ->
            val ltk = ltkMap[step] ?: return@mapNotNull null
            val tag = when (step) {
                learnedStep -> "learned-step"
                matchedStep -> "mac-step"
                else -> "probe-step"
            }
            DerivedCaseLtk(
                step = step,
                label = tag,
                ltk = ltk,
                reverse = false
            )
        }
    }

    private fun saveVerifiedCaseMac(mac: String) {
        val upper = mac.uppercase(Locale.US)
        OwnerConfigStore.markRandomMacVerified(upper)
        runCatching {
            appContext.getSharedPreferences(LTK_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_VERIFIED_MAC, upper)
                .putLong(KEY_VERIFIED_MAC_AT_MS, System.currentTimeMillis())
                .apply()
        }
    }

    private fun saveLearnedOwnerStep(step: Int) {
        val prefs = appContext.getSharedPreferences(LTK_PREFS, Context.MODE_PRIVATE)
        prefs.edit()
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
