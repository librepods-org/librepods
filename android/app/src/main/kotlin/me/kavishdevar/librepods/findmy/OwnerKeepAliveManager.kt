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
import android.app.AlarmManager
import android.app.PendingIntent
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
import android.content.Intent
import android.content.pm.PackageManager
import me.kavishdevar.librepods.R
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.services.LibrePodsService
import me.kavishdevar.librepods.utils.OwnerConfigStore
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Periodic + reactive Owner Keep-Alive & BLE Case Battery manager (Phase 1 – normal LibrePods).
 *
 * Verified against iOS `sysdiagnose` (`bluetoothd-hci-latest.pklg` & `searchpartyd`/`#durian`):
 * - **Owner Keep-Alive GATT channel:** `0xFD44` -> `4F860002-943B-49EF-BED4-2F730304427A` (CCCD `02 00`)
 *   - `01 09 02` (`HE(T) Get Multi Status`) -> `01 0C 02 <4B>`
 *   - `01 03 02 0F 00` (`HE(T) Set Near Owner Timeout`, 15 min) -> `01 0B 02 03 02 00 00`
 *   - `01 02 02 01` (`HE(T) Leashing`) -> `01 0B 02 02 02 00 00`
 *   - `01 08 02 <8B LE AppleEpochSec>` (`HE(T) Set Central Reference Time`) -> `01 0B 02 08 02 00 00`
 * - **Case Battery sources (priority order):**
 *   1. Live AAP (`BatterySource.AACP`) while Buds are in the Case / connected.
 *   2. Standard BLE Battery Service (`0x180F` -> `0x2A19` / `0x2A1A`) if exposed by Case firmware.
 *   3. Encrypted Continuity Case Advertisement (`0x004C` type `0x07`, subtype `0x06`, AES-ECB via `ENC_KEY`),
 *      which Apple's `AABatteryMonitorDaemon` (`sFL: 0x2 < CaseAdv >`) uses for exact 0–100% + charging state.
 *   4. Coarse 2-bit fallback from Find My `0x12` status byte (bits 6–7: Full / Medium / Low / Critical).
 *
 * All Case GATT sessions are serialized through [CaseGattCoordinator] so manual Case Sound or
 * Case Charging Sound operations always take priority over background keep-alives.
 */
class OwnerKeepAliveManager(context: Context) {

    companion object {
        private const val TAG = "OwnerKeepAlive"
        private const val PREFS_NAME = "owner_keep_alive_prefs"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_INTERVAL_MIN = "interval_min"
        private const val KEY_LAST_PING_MS = "last_ping_ms"
        private const val KEY_LAST_PING_OK = "last_ping_ok"
        private const val KEY_LAST_PING_TRIGGER = "last_ping_trigger"
        private const val KEY_BLE_BAT_PERCENT = "ble_bat_percent"
        private const val KEY_BLE_BAT_CHARGING = "ble_bat_charging"
        private const val KEY_BLE_BAT_SOURCE = "ble_bat_source"
        private const val KEY_BLE_BAT_TS = "ble_bat_ts"
        private const val KEY_BLE_BAT_HEX = "ble_bat_hex"
        private const val KEY_AAP_BAT_PERCENT = "aap_bat_percent"
        private const val KEY_AAP_BAT_CHARGING = "aap_bat_charging"
        private const val KEY_AAP_BAT_TS = "aap_bat_ts"
        private const val KEY_COARSE_BAT_ORD = "coarse_bat_ord"
        private const val KEY_COARSE_BAT_TS = "coarse_bat_ts"
        private const val KEY_COARSE_BAT_HEX = "coarse_bat_hex"
        private const val KEY_ENC_KEY_HEX = "persisted_enc_key_hex"
        private const val KEY_LAST_TARGET_MAC = "last_target_mac"
        private const val KEY_LAST_TARGET_MAC_TS = "last_target_mac_ts"

        private const val ALARM_REQUEST_CODE = 44010
        private const val WAKELOCK_TIMEOUT_MS = 70_000L

        private const val LTK_PREFS = "case_owner_ltk_sync"
        private const val KEY_LEARNED_STEP = "learned_step"
        private const val KEY_LEARNED_AT_MS = "learned_at_ms"
        private const val STAGE2_FLAG_PATH = "/data/misc/bluetooth/librepods_stage2"

        private const val SCAN_TIMEOUT_MS = 9_000L
        private const val POST_PING_CASE_ADV_LISTEN_MS = 20_000L
        private const val GATT_CONNECT_TIMEOUT_MS = 7_500L
        private const val DIRECT_CONNECT_TIMEOUT_MS = 4_500L
        private const val GATT_POST_CONNECT_TIMEOUT_MS = 14_000L
        private const val OWNER_LL_SETTLE_MS = 180L
        private const val COLOROS_ALARM_WINDOW_LEAD_MS = 150_000L // 2.5 min lead for ColorOS +7.5m alarm alignment
        private const val FAST_RETRY_DELAY_MS = 120_000L
        private const val LAST_MAC_DIRECT_TTL_MS = 24 * 60 * 60_000L
        private const val DIRECT_MAC_TTL_MS = 45_000L
        private const val TABLE_CACHE_TTL_MS = 5 * 60_000L
        private const val REACTIVE_COOLDOWN_MS = 75_000L
        private const val CONNECTION_EVENT_COOLDOWN_MS = 15_000L
        private const val ON_CONNECT_DELAY_MS = 3_500L
        private const val ON_DISCONNECT_DELAY_MS = 3_500L
        private const val MAX_BACKOFF_MULTIPLIER = 1
        private const val AAP_FRESHNESS_MS = 120_000L
        private const val APPLE_EPOCH_OFFSET_SECONDS = 978_307_200L

        val UUID_SVC_BATTERY: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_BATTERY_LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_BATTERY_POWER_STATE: UUID = UUID.fromString("00002a1a-0000-1000-8000-00805f9b34fb")
        val UUID_SVC_FD44: UUID = UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb")
        val UUID_CHAR_OWNER_CONFIG: UUID = UUID.fromString("4f860002-943b-49ef-bed4-2f730304427a")
        val UUID_SVC_UARP: UUID = UUID.fromString("4715650b-5e9d-4ac2-b898-a4fc0aa5df78")
        val UUID_CHAR_UARP: UUID = UUID.fromString("94110001-6d9b-4225-a4f1-6a4a7f01b0de")
        val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private val CMD_GET_MULTI_STATUS = byteArrayOf(0x01, 0x09, 0x02)
        private val CMD_SET_NEAR_OWNER_TIMEOUT_15M = byteArrayOf(0x01, 0x03, 0x02, 0x0F, 0x00)
        private val CMD_SET_LEASHING_ON = byteArrayOf(0x01, 0x02, 0x02, 0x01)

        @Volatile
        private var hiddenApiUnlocked = false
    }

    private val appContext = context.applicationContext
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val alarmManager =
        appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val wakeLockLock = Any()
    private var activeWakeLock: PowerManager.WakeLock? = null

    private val _state = MutableStateFlow(loadPersistedState())
    val state: StateFlow<OwnerKeepAliveState> = _state.asStateFlow()

    private var serviceRunning = false
    private var schedulerJob: Job? = null
    private var debugModeObserverJob: Job? = null
    private var vendorHookObserverJob: Job? = null
    private var connectionTriggerJob: Job? = null
    private var activePingJob: Job? = null
    private var stopModeCheck: (() -> Unit)? = null
    private var lastModeScanStart = 0L
    private var lastCaseAdvNs = 0L
    private var lastCaseAdvMac: String? = null
    private var postPingSignalNs = 0L
    private var postPingMode = CaseBeaconMode.UNKNOWN
    private val modeCheckLock = kotlinx.coroutines.sync.Mutex()
    private var activeLease: CaseGattCoordinator.Lease? = null

    @Volatile
    private var activeGatt: BluetoothGatt? = null
    @Volatile
    private var activeScanCallback: ScanCallback? = null

    @Volatile
    private var cachedTable: FindMyBeaconMatcher.BeaconTargetTable? = null
    @Volatile
    private var cachedTableAtMs: Long = 0L

    private var lastVerifiedMac: String? = null
    private var lastVerifiedDevice: BluetoothDevice? = null
    private var lastVerifiedStep: Int? = null
    private var lastVerifiedAtElapsedMs: Long = 0L
    private var lastReactiveTriggerElapsedMs: Long = 0L
    private var lastConnectTriggerElapsedMs: Long = 0L
    private var lastDisconnectTriggerElapsedMs: Long = 0L

    // Track current live AAP state from LibrePodsService
    private var lastAapConnected: Boolean = false
    private var lastBothBudsOutOfCase: Boolean = false

    private data class ScanHit(
        val device: BluetoothDevice,
        val macUpper: String,
        val matchedStep: Int,
        val mode: CaseBeaconMode,
        val statusByte: Int?,
        val rssi: Int
    )

    private data class DerivedCaseLtk(
        val step: Int,
        val label: String,
        val ltk: ByteArray
    )

    init {
        refreshPrerequisites()
    }

    private fun prefs() = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun loadPersistedState(): OwnerKeepAliveState {
        val p = prefs()
        val enabled = p.getBoolean(KEY_ENABLED, true)
        val interval = p.getInt(KEY_INTERVAL_MIN, OwnerKeepAliveState.DEFAULT_INTERVAL_MINUTES)
            .takeIf { it in OwnerKeepAliveState.INTERVAL_OPTIONS_MINUTES }
            ?: OwnerKeepAliveState.DEFAULT_INTERVAL_MINUTES
        val lastPingMs = p.getLong(KEY_LAST_PING_MS, 0L)
        val lastPingOk = if (p.contains(KEY_LAST_PING_OK)) p.getBoolean(KEY_LAST_PING_OK, false) else null
        val lastTrigger = runCatching {
            OwnerPingTrigger.valueOf(p.getString(KEY_LAST_PING_TRIGGER, OwnerPingTrigger.NONE.name)!!)
        }.getOrDefault(OwnerPingTrigger.NONE)

        val bleReading = if (p.contains(KEY_BLE_BAT_PERCENT) && p.getInt(KEY_BLE_BAT_PERCENT, -1) in 0..100) {
            CaseBatteryReading(
                percent = p.getInt(KEY_BLE_BAT_PERCENT, 0),
                chargingStatus = runCatching {
                    BatteryStatus.valueOf(p.getString(KEY_BLE_BAT_CHARGING, BatteryStatus.NOT_CHARGING.name)!!)
                }.getOrDefault(BatteryStatus.NOT_CHARGING),
                source = runCatching {
                    CaseBatterySource.valueOf(p.getString(KEY_BLE_BAT_SOURCE, CaseBatterySource.BLE_CASE_ADV.name)!!)
                }.getOrDefault(CaseBatterySource.BLE_CASE_ADV),
                timestampMs = p.getLong(KEY_BLE_BAT_TS, 0L),
                rawHex = p.getString(KEY_BLE_BAT_HEX, "–") ?: "–"
            )
        } else {
            null
        }

        val coarseReading = if (p.contains(KEY_COARSE_BAT_ORD)) {
            val ord = p.getInt(KEY_COARSE_BAT_ORD, -1)
            CoarseBatteryLevel.entries.getOrNull(ord)?.let { tier ->
                CaseBatteryReading(
                    coarseLevel = tier,
                    source = CaseBatterySource.BEACON_0X12,
                    timestampMs = p.getLong(KEY_COARSE_BAT_TS, 0L),
                    rawHex = p.getString(KEY_COARSE_BAT_HEX, "–") ?: "–"
                )
            }
        } else {
            null
        }

        val aapReading = if (p.contains(KEY_AAP_BAT_PERCENT) && p.getInt(KEY_AAP_BAT_PERCENT, -1) in 0..100) {
            CaseBatteryReading(
                percent = p.getInt(KEY_AAP_BAT_PERCENT, 0),
                chargingStatus = runCatching {
                    BatteryStatus.valueOf(p.getString(KEY_AAP_BAT_CHARGING, BatteryStatus.NOT_CHARGING.name)!!)
                }.getOrDefault(BatteryStatus.NOT_CHARGING),
                source = CaseBatterySource.AAP,
                timestampMs = p.getLong(KEY_AAP_BAT_TS, 0L),
                rawHex = "AAP (${p.getInt(KEY_AAP_BAT_PERCENT, 0)}%)"
            )
        } else {
            null
        }

        val base = OwnerKeepAliveState(
            enabled = enabled,
            intervalMinutes = interval,
            bluetoothEnabled = bluetoothManager?.adapter?.isEnabled == true,
            hasPermissions = hasRequiredBluetoothPermissions(),
            lastPingTimestampMs = lastPingMs,
            lastPingSuccess = lastPingOk,
            lastPingTrigger = lastTrigger,
            bleCaseBattery = bleReading,
            beaconCoarseBattery = coarseReading,
            aapCaseBattery = aapReading
        )
        return recomputeEffectiveBattery(base)
    }

    private fun isDebugModeEnabled(): Boolean {
        return (appContext as? LibrePodsApplication)?.appDataRepository?.settings?.value?.debugMode == true
    }

    /**
     * Requires "Act as an Apple device" (`vendor_id_hook`, Root/Xposed) for Owner BLE LTK pings.
     * When enabled and Debug Mode is OFF, Owner Keep-Alive always runs automatically every 10 minutes
     * (plus reactive Separated recovery). Custom disable/interval controls only apply in Debug Mode.
     */
    private fun effectiveEnabled(): Boolean =
        me.kavishdevar.librepods.utils.XposedState.isVendorIdHookEnabled &&
            (if (isDebugModeEnabled()) _state.value.enabled else true)

    private fun effectiveIntervalMinutes(): Int =
        if (isDebugModeEnabled()) _state.value.intervalMinutes else OwnerKeepAliveState.DEFAULT_INTERVAL_MINUTES

    private val bleManagerCaseAdvListener =
        me.kavishdevar.librepods.core.bluetooth.ble.BLEManager.CaseAdvListener { macUpper, _, plaintext ->
            handler.post { onCaseAdvDecrypted(plaintext, macUpper) }
        }

    fun onServiceStarted() {
        serviceRunning = true
        me.kavishdevar.librepods.core.bluetooth.ble.BLEManager.addCaseAdvListener(bleManagerCaseAdvListener)
        refreshPrerequisites()
        reschedulePeriodicLoop()
        debugModeObserverJob?.cancel()
        val settingsFlow = (appContext as? LibrePodsApplication)?.appDataRepository?.settings
        if (settingsFlow != null) {
            debugModeObserverJob = scope.launch {
                settingsFlow
                    .map { it.debugMode }
                    .distinctUntilChanged()
                    .collect {
                        if (serviceRunning) {
                            reschedulePeriodicLoop()
                        }
                    }
            }
        }
        vendorHookObserverJob?.cancel()
        vendorHookObserverJob = scope.launch {
            var wasEnabled: Boolean? = null
            me.kavishdevar.librepods.utils.XposedState.vendorIdHookFlow
                .collect { enabled ->
                    val prev = wasEnabled
                    wasEnabled = enabled
                    if (!serviceRunning) return@collect
                    refreshPrerequisites()
                    if (enabled) {
                        reschedulePeriodicLoop()
                        // If re-enabled (or starting with a stale last ping > interval), fire a catch-up ping soon
                        val lastMs = _state.value.lastPingTimestampMs
                        val overdue = lastMs <= 0L ||
                            (System.currentTimeMillis() - lastMs) >= effectiveIntervalMinutes() * 60_000L
                        if ((prev == false || overdue) && activePingJob?.isActive != true) {
                            scheduleConnectionEventPing(OwnerPingTrigger.PERIODIC, 2_000L)
                        }
                    } else {
                        schedulerJob?.cancel()
                        schedulerJob = null
                        cancelPeriodicAlarm()
                        abortActivePing("Act as an Apple device disabled")
                        _state.value = _state.value.copy(nextScheduledPingMs = 0L)
                    }
                }
        }
        appendLog("OwnerKeepAliveManager started (effectiveEnabled=${effectiveEnabled()}, effectiveInterval=${effectiveIntervalMinutes()}m)")
    }

    fun onServiceDestroyed() {
        serviceRunning = false
        fastRetryArmed = false
        me.kavishdevar.librepods.core.bluetooth.ble.BLEManager.removeCaseAdvListener(bleManagerCaseAdvListener)
        debugModeObserverJob?.cancel()
        debugModeObserverJob = null
        vendorHookObserverJob?.cancel()
        vendorHookObserverJob = null
        connectionTriggerJob?.cancel()
        connectionTriggerJob = null
        schedulerJob?.cancel()
        schedulerJob = null
        cancelPeriodicAlarm()
        abortActivePing("Service destroyed")
    }

    fun setEnabled(enabled: Boolean) {
        prefs().edit().putBoolean(KEY_ENABLED, enabled).apply()
        _state.value = _state.value.copy(
            enabled = enabled,
            backoffMultiplier = 1,
            lastError = if (!enabled) null else _state.value.lastError
        )
        if (!effectiveEnabled()) {
            schedulerJob?.cancel()
            schedulerJob = null
            cancelPeriodicAlarm()
            _state.value = _state.value.copy(nextScheduledPingMs = 0L)
        } else {
            reschedulePeriodicLoop()
        }
        appendLog("Owner Keep-Alive ${if (enabled) "enabled" else "disabled"}")
    }

    fun setIntervalMinutes(minutes: Int) {
        val clamped = if (minutes in OwnerKeepAliveState.INTERVAL_OPTIONS_MINUTES) {
            minutes
        } else {
            OwnerKeepAliveState.DEFAULT_INTERVAL_MINUTES
        }
        prefs().edit().putInt(KEY_INTERVAL_MIN, clamped).apply()
        _state.value = _state.value.copy(intervalMinutes = clamped, backoffMultiplier = 1)
        reschedulePeriodicLoop()
        appendLog("Owner Keep-Alive interval set to ${clamped}m")
    }

    fun refreshPrerequisites() {
        scope.launch {
            val btOn = bluetoothManager?.adapter?.isEnabled == true
            val hasPerm = hasRequiredBluetoothPermissions()
            val (armed, hasKeys) = withContext(Dispatchers.IO) {
                val bridge = checkOwnerBridgeArmed()
                val table = getFreshBeaconTable(forceRefresh = false)
                bridge to table.hasKeys
            }
            _state.value = _state.value.copy(
                bluetoothEnabled = btOn,
                hasPermissions = hasPerm,
                ownerBridgeArmed = armed,
                hasBeaconKeys = hasKeys
            )
        }
    }

    /**
     * Triggered from UI ("Refresh Case Battery & Owner Ping Now") or internal periodic/reactive triggers.
     */
    fun triggerOwnerPing(trigger: OwnerPingTrigger) {
        if (trigger != OwnerPingTrigger.MANUAL && !effectiveEnabled()) return
        if (activePingJob?.isActive == true) {
            if (trigger == OwnerPingTrigger.MANUAL) appendLog("Manual ping requested while ping already running")
            return
        }
        if (trigger == OwnerPingTrigger.REACTIVE_SEPARATED) {
            val nowEl = SystemClock.elapsedRealtime()
            if (lastReactiveTriggerElapsedMs != 0L && nowEl - lastReactiveTriggerElapsedMs < REACTIVE_COOLDOWN_MS) {
                appendLog("Reactive Separated trigger skipped (cooldown active)")
                return
            }
            lastReactiveTriggerElapsedMs = nowEl
        }

        startPing(trigger)
    }

    /**
     * Called by `LibrePodsService` when the AirPods transition to CONNECTED.
     * Fires an Owner Keep-Alive ping after a short settle delay so classic BT / AAP startup
     * completes cleanly while refreshing the Case battery & near-owner timer.
     */
    fun onDeviceConnected(device: AppleDevice) {
        if (!serviceRunning || !effectiveEnabled()) return
        val nowEl = SystemClock.elapsedRealtime()
        if (lastConnectTriggerElapsedMs != 0L && nowEl - lastConnectTriggerElapsedMs < CONNECTION_EVENT_COOLDOWN_MS) {
            appendLog("On-Connect Owner ping skipped (cooldown active)")
            return
        }
        lastConnectTriggerElapsedMs = nowEl
        scheduleConnectionEventPing(OwnerPingTrigger.ON_CONNECT, ON_CONNECT_DELAY_MS)
    }

    /**
     * Called by `LibrePodsService` when the AirPods transition to DISCONNECTED.
     * Fires an Owner Keep-Alive ping after a short delay (e.g. lid closed) to keep the Case
     * in Nearby mode and fetch the fresh post-disconnect Case battery.
     */
    fun onDeviceDisconnected(device: AppleDevice) {
        if (!serviceRunning || !effectiveEnabled()) return
        val nowEl = SystemClock.elapsedRealtime()
        if (lastDisconnectTriggerElapsedMs != 0L && nowEl - lastDisconnectTriggerElapsedMs < CONNECTION_EVENT_COOLDOWN_MS) {
            appendLog("On-Disconnect Owner ping skipped (cooldown active)")
            return
        }
        lastDisconnectTriggerElapsedMs = nowEl
        scheduleConnectionEventPing(OwnerPingTrigger.ON_DISCONNECT, ON_DISCONNECT_DELAY_MS)
    }

    private fun scheduleConnectionEventPing(trigger: OwnerPingTrigger, delayMs: Long) {
        connectionTriggerJob?.cancel()
        connectionTriggerJob = scope.launch {
            appendLog("Scheduled ${trigger.label} Owner ping in ${delayMs}ms")
            delay(delayMs)
            if (!serviceRunning || !effectiveEnabled()) return@launch
            // If another ping is currently finishing (e.g. quick open+close lid), wait briefly for it
            val running = activePingJob
            if (running?.isActive == true) {
                withTimeoutOrNull(8_000L) { running.join() }
            }
            if (!serviceRunning || !effectiveEnabled()) return@launch
            if (activePingJob?.isActive == true) {
                appendLog("${trigger.label} Owner ping skipped (another ping still running)")
                return@launch
            }
            triggerOwnerPing(trigger)
        }
    }

    /**
     * Called by `LibrePodsService` whenever an [AppleDevice]'s state changes (connection, battery,
     * componentState). Keeps live AAP Case battery priority accurate and automatically injects
     * persisted BLE Case battery fallback when both Buds are out of the Case or disconnected.
     */
    fun onDeviceStateUpdated(device: AppleDevice) {
        val st = device.state.value
        st.magicKeys[MagicKeyType.ENC_KEY]?.takeIf { it.size == 16 }?.let { persistEncKey(it) }
        val connected = device.connectionState.value == ConnectionState.CONNECTED
        val leftComp = st.componentState.firstOrNull { it.component == DeviceComponent.LEFT }?.status
        val rightComp = st.componentState.firstOrNull { it.component == DeviceComponent.RIGHT }?.status
        val bothOut = (leftComp == ComponentStatus.IN_EAR || leftComp == ComponentStatus.OUT_OF_EAR) &&
            (rightComp == ComponentStatus.IN_EAR || rightComp == ComponentStatus.OUT_OF_EAR)

        lastAapConnected = connected
        lastBothBudsOutOfCase = bothOut

        val aapCase = st.battery.firstOrNull {
            it.component == BatteryComponent.CASE &&
                it.source == BatterySource.AACP &&
                it.level in 1..100 &&
                it.status != BatteryStatus.DISCONNECTED
        }

        val caseAdvFromCore = st.battery.firstOrNull {
            it.component == BatteryComponent.CASE &&
                it.source == BatterySource.CASE_ADVERT &&
                it.level in 1..100 &&
                it.status != BatteryStatus.DISCONNECTED
        }

        var next = _state.value
        if (aapCase != null) {
            val aapTs = aapCase.timestamp.takeIf { it > 0L } ?: System.currentTimeMillis()
            val aapReading = CaseBatteryReading(
                percent = aapCase.level,
                chargingStatus = aapCase.status,
                source = CaseBatterySource.AAP,
                timestampMs = aapTs,
                rawHex = "AAP (${aapCase.level}%)"
            )
            val prevAap = next.aapCaseBattery
            if (prevAap == null || prevAap.percent != aapReading.percent ||
                prevAap.chargingStatus != aapReading.chargingStatus ||
                aapTs > prevAap.timestampMs
            ) {
                persistAapBattery(aapReading)
                next = next.copy(aapCaseBattery = aapReading)
            }
        }

        if (caseAdvFromCore != null) {
            val prevBleTs = next.bleCaseBattery?.timestampMs ?: 0L
            if (caseAdvFromCore.timestamp > prevBleTs) {
                val reading = CaseBatteryReading(
                    percent = caseAdvFromCore.level,
                    chargingStatus = caseAdvFromCore.status,
                    source = CaseBatterySource.BLE_CASE_ADV,
                    timestampMs = caseAdvFromCore.timestamp,
                    rawHex = "CaseAdv (${caseAdvFromCore.level}%)"
                )
                persistBleBattery(reading)
                next = next.copy(
                    bleCaseBattery = reading,
                    lastCaseSightingMs = System.currentTimeMillis(),
                    backoffMultiplier = 1
                )
            }
        }

        val updated = recomputeEffectiveBattery(next)
        if (updated != _state.value) {
            _state.value = updated
        }
    }

    /**
     * Passive hook called by `NearbyFinder`, `LeftBehindMonitor`, or our own scan whenever
     * a verified Case Find My `0x12` or `0xFCB2` beacon is observed.
     *
     * - Decodes the coarse 2-bit battery level (bits 6–7 of the `0x12` status byte).
     * - Detects `NEARBY` vs `SEPARATED` mode.
     * - Fires an immediate reactive Owner Ping (with 75s cooldown) if `SEPARATED` is detected.
     */
    fun onCaseFindMyObserved(
        macUpper: String,
        device: BluetoothDevice?,
        matchedStep: Int?,
        isSeparated: Boolean,
        findMyStatusByte: Int?,
        rssi: Int
    ) {
        val nowMs = System.currentTimeMillis()
        if (lastVerifiedMac != macUpper) {
            lastVerifiedDevice = null
            lastVerifiedStep = null
        }
        lastVerifiedMac = macUpper
        if (device != null) lastVerifiedDevice = device
        if (matchedStep != null) lastVerifiedStep = matchedStep
        lastVerifiedAtElapsedMs = SystemClock.elapsedRealtime()
        persistLastTargetMac(macUpper, nowMs)

        val mode = if (isSeparated) CaseBeaconMode.SEPARATED else CaseBeaconMode.NEARBY
        var next = _state.value.copy(
            beaconMode = mode,
            lastCaseSightingMs = nowMs,
            lastTargetMac = macUpper,
            backoffMultiplier = 1
        )

        if (findMyStatusByte != null) {
            val tier = CoarseBatteryLevel.fromFindMyStatusByte(findMyStatusByte)
            val hex = "0x%02X (bits6-7=%d)".format(
                Locale.US,
                findMyStatusByte and 0xFF,
                (findMyStatusByte ushr 6) and 0x03
            )
            val coarse = CaseBatteryReading(
                coarseLevel = tier,
                source = CaseBatterySource.BEACON_0X12,
                timestampMs = nowMs,
                rawHex = hex
            )
            persistCoarseBattery(coarse)
            next = next.copy(beaconCoarseBattery = coarse)
        }

        _state.value = recomputeEffectiveBattery(next)

        if (isSeparated && effectiveEnabled() && serviceRunning && activePingJob?.isActive != true) {
            appendLog("Detected Case in SEPARATED mode ($macUpper, rssi=$rssi dBm) – triggering reactive Owner ping")
            triggerOwnerPing(OwnerPingTrigger.REACTIVE_SEPARATED)
        }
    }

    /**
     * Passive hook called whenever an encrypted Continuity `0x07` subtype `0x06` (`CaseAdv`)
     * packet is decrypted using `ENC_KEY`. Extracts exact Case battery (0–100%) + charging flag.
     */
    fun onCaseAdvDecrypted(plaintext16: ByteArray, macUpper: String? = null) {
        if (plaintext16.size != 16) return
        val rawCaseByte = plaintext16[3].toInt() and 0xFF
        if (rawCaseByte == 0xFF) return
        val pct = rawCaseByte and 0x7F
        if (pct !in 0..100) return
        val charging = (rawCaseByte and 0x80) != 0
        val status = if (charging) BatteryStatus.CHARGING else BatteryStatus.NOT_CHARGING
        val nowMs = System.currentTimeMillis()
        lastCaseAdvNs = SystemClock.elapsedRealtimeNanos()
        lastCaseAdvMac = macUpper
        // The service and the temporary scan often deliver the same advertisement.
        val previous = _state.value.bleCaseBattery
        if (previous != null && nowMs - previous.timestampMs in 0L..999L &&
            previous.percent == pct && previous.chargingStatus == status
        ) return
        val hex = plaintext16.toSpacedHex()

        val reading = CaseBatteryReading(
            percent = pct,
            chargingStatus = status,
            source = CaseBatterySource.BLE_CASE_ADV,
            timestampMs = nowMs,
            rawHex = "CaseAdv[3]=0x%02X (%s)".format(Locale.US, rawCaseByte, hex.take(26))
        )
        persistBleBattery(reading)
        val next = _state.value.copy(
            bleCaseBattery = reading,
            lastCaseSightingMs = nowMs,
            lastTargetMac = macUpper ?: _state.value.lastTargetMac,
            backoffMultiplier = 1
        )
        _state.value = recomputeEffectiveBattery(next)
        pushBleBatteryIntoActiveDeviceIfFallback(reading)
    }

    /**
     * Returns a synthetic [Battery] entry for the Charging Case when live AAP does not have
     * a valid Case reading (e.g. both Buds are out of the Case or classic BT is disconnected).
     */
    fun fallbackCaseBatteryForUi(existingBatteries: Set<Battery>): CaseBatteryReading? {
        val liveAapCase = existingBatteries.firstOrNull {
            it.component == BatteryComponent.CASE &&
                it.source == BatterySource.AACP &&
                it.level in 1..100 &&
                it.status != BatteryStatus.DISCONNECTED
        }
        val st = _state.value
        if (liveAapCase != null && !lastBothBudsOutOfCase && lastAapConnected) {
            return null
        }
        return st.bleCaseBattery ?: st.beaconCoarseBattery
    }

    /**
     * Returns the newest exact (0..100%) Case battery reading across Buds/AAP and BLE
     * (CaseAdv / GATT), so neither normal LibrePods nor ColorOS ever blanks or greys out
     * the Case battery when Buds leave the Case or classic Bluetooth disconnects.
     */
    fun bestExactCaseBattery(): CaseBatteryReading? {
        val st = _state.value
        val aap = st.aapCaseBattery?.takeIf { it.isExact }
        val ble = st.bleCaseBattery?.takeIf { it.isExact }
        val now = System.currentTimeMillis()
        val aapLiveFresh = aap != null &&
            lastAapConnected &&
            !lastBothBudsOutOfCase &&
            (now - aap.timestampMs) <= AAP_FRESHNESS_MS

        if (aapLiveFresh && (ble == null || aap.timestampMs >= ble.timestampMs)) {
            return aap
        }
        return when {
            ble != null && aap != null -> if (ble.timestampMs >= aap.timestampMs) ble else aap
            ble != null -> ble
            aap != null -> aap
            else -> null
        }
    }

    private fun pushBleBatteryIntoActiveDeviceIfFallback(reading: CaseBatteryReading) {
        // BatteryView, DeviceListScreen, ColorOS, and OwnerKeepAliveSection observe
        // OwnerKeepAliveManager.state directly so live AAP data inside core AppleDevice is never clobbered.
        appendLog(
            "BLE Case battery updated: ${reading.percent?.let { "$it%" } ?: reading.coarseLevel?.label ?: "?"} " +
                "(${reading.source.label}, ${reading.chargingStatus.name})"
        )
    }

    private fun recomputeEffectiveBattery(st: OwnerKeepAliveState): OwnerKeepAliveState {
        val now = System.currentTimeMillis()
        val aap = st.aapCaseBattery?.takeIf { it.isExact }
        val ble = st.bleCaseBattery?.takeIf { it.isExact }
        val aapFresh = aap != null &&
            lastAapConnected &&
            !lastBothBudsOutOfCase &&
            (now - aap.timestampMs) <= AAP_FRESHNESS_MS

        val (effective, usingBle) = when {
            aapFresh && (ble == null || aap.timestampMs >= ble.timestampMs) -> aap to false
            ble != null && aap != null ->
                if (ble.timestampMs >= aap.timestampMs) ble to true else aap to false
            ble != null -> ble to true
            aap != null -> aap to false
            st.beaconCoarseBattery != null && st.beaconCoarseBattery.isAvailable ->
                st.beaconCoarseBattery to true
            else -> CaseBatteryReading() to false
        }
        return st.copy(
            effectiveCaseBattery = effective,
            isUsingBleFallback = usingBle
        )
    }

    private fun buildAlarmPendingIntent(): PendingIntent {
        val intent = Intent(appContext, OwnerKeepAliveAlarmReceiver::class.java).apply {
            action = OwnerKeepAliveAlarmReceiver.ACTION_PERIODIC_PING
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(appContext, ALARM_REQUEST_CODE, intent, flags)
    }

    private fun cancelPeriodicAlarm() {
        runCatching { alarmManager?.cancel(buildAlarmPendingIntent()) }
    }

    private fun acquirePingWakeLock() {
        synchronized(wakeLockLock) {
            val wl = activeWakeLock ?: powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "LibrePods:OwnerKeepAlive"
            )?.apply { setReferenceCounted(false) }?.also { activeWakeLock = it }
            runCatching { wl?.acquire(WAKELOCK_TIMEOUT_MS) }
        }
    }

    private fun releasePingWakeLock() {
        synchronized(wakeLockLock) {
            runCatching {
                if (activeWakeLock?.isHeld == true) {
                    activeWakeLock?.release()
                }
            }
        }
    }

    /**
     * Schedules the next periodic wakeup via [AlarmManager] (`ELAPSED_REALTIME_WAKEUP`) instead of
     * coroutine `delay()`, because `delay()` freezes when the screen turns off and Android/ColorOS
     * Doze suspends the CPU.
     */
    private var fastRetryArmed = false

    private fun reschedulePeriodicLoop(customWaitMs: Long? = null) {
        schedulerJob?.cancel()
        schedulerJob = null
        if (!serviceRunning || !effectiveEnabled()) {
            fastRetryArmed = false
            cancelPeriodicAlarm()
            _state.value = _state.value.copy(nextScheduledPingMs = 0L)
            return
        }
        val baseMs = effectiveIntervalMinutes() * 60_000L
        val mult = _state.value.backoffMultiplier.coerceIn(1, MAX_BACKOFF_MULTIPLIER)
        val rawWaitMs = customWaitMs ?: (baseMs * mult)
        // ColorOS OplusAlarmManager aligns ELAPSED_REALTIME_WAKEUP alarms with up to a +7.5 min window.
        // Apply a 2.5 min lead on standard >= 9 min intervals so real wakeups land reliably at ~8–11 min
        // (staying under the Case's 15 min Separated timeout) instead of drifting to 14–17 min.
        val waitMs = if (customWaitMs == null && rawWaitMs >= 9 * 60_000L) {
            (rawWaitMs - COLOROS_ALARM_WINDOW_LEAD_MS).coerceAtLeast(5 * 60_000L)
        } else {
            rawWaitMs
        }
        val nextAtWall = System.currentTimeMillis() + waitMs
        val triggerAtElapsed = SystemClock.elapsedRealtime() + waitMs
        _state.value = _state.value.copy(nextScheduledPingMs = nextAtWall)

        val am = alarmManager
        if (am != null) {
            val pi = buildAlarmPendingIntent()
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            runCatching {
                if (canExact) {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsed, pi)
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsed, pi)
                }
            }.onSuccess {
                val mins = waitMs / 60_000L
                val secs = (waitMs % 60_000L) / 1000L
                appendLog(
                    "Scheduled periodic OwnerKeepAlive alarm in ${mins}m${if (secs > 0) "${secs}s" else ""} " +
                        "(exact=$canExact${if (customWaitMs != null) ", fastRetry=true" else ""})"
                )
            }.onFailure { e ->
                appendLog("AlarmManager schedule failed (${e.message}), using coroutine fallback")
                schedulerJob = scope.launch {
                    delay(waitMs)
                    if (serviceRunning && effectiveEnabled()) onPeriodicAlarmFired()
                }
            }
        } else {
            schedulerJob = scope.launch {
                delay(waitMs)
                if (serviceRunning && effectiveEnabled()) onPeriodicAlarmFired()
            }
        }
    }

    /**
     * Invoked by [OwnerKeepAliveAlarmReceiver] on `ELAPSED_REALTIME_WAKEUP`.
     * Acquires a short partial WakeLock synchronously before `onReceive()` returns so the CPU
     * stays awake through the BLE scan + Owner GATT ping + CaseAdv battery capture.
     */
    fun onPeriodicAlarmFired() {
        if (!effectiveEnabled()) {
            cancelPeriodicAlarm()
            _state.value = _state.value.copy(nextScheduledPingMs = 0L)
            return
        }
        if (!serviceRunning) {
            // Service may have been restarted/unbound; still mark running if LibrePodsService is alive
            if (LibrePodsService.instance != null) {
                serviceRunning = true
            }
        }
        // Always arm the next 10-minute alarm immediately so the periodic chain can never break
        reschedulePeriodicLoop()

        if (activePingJob?.isActive == true || CaseGattCoordinator.isUserHighActiveOrPending()) {
            appendLog("Periodic wakeup busy – scheduling 45s retry")
            reschedulePeriodicLoop(customWaitMs = 45_000L)
            return
        }
        // A retry gets one attempt. The following regular alarm starts a new cycle.
        val retry = fastRetryArmed
        fastRetryArmed = false
        startPing(OwnerPingTrigger.PERIODIC, retry)
    }

    private fun abortActivePing(reason: String) {
        appendLog("Aborting Owner ping: $reason")
        activePingJob?.cancel()
        activePingJob = null
        stopScanOnly()
        teardownGattOnly()
        val lease = activeLease
        activeLease = null
        CaseGattCoordinator.releaseImmediate(lease)
        _state.value = _state.value.copy(isBusy = false, phaseMessage = null)
    }

    private fun startPing(trigger: OwnerPingTrigger, retry: Boolean = false) {
        // Publish the job before Main.immediate can process a reactive scan callback.
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                stopModeCheck?.invoke()
                runOwnerPingInternal(trigger, retry)
            } finally {
                releasePingWakeLock()
            }
        }
        activePingJob = job
        acquirePingWakeLock()
        job.start()
    }

    @SuppressLint("MissingPermission")
    private suspend fun runOwnerPingInternal(trigger: OwnerPingTrigger, retry: Boolean) {
        val btOn = bluetoothManager?.adapter?.isEnabled == true
        val hasPerm = hasRequiredBluetoothPermissions()
        if (!btOn || !hasPerm) {
            _state.value = _state.value.copy(
                bluetoothEnabled = btOn,
                hasPermissions = hasPerm,
                isBusy = false,
                phaseMessage = null,
                lastError = if (!btOn) "Bluetooth is off." else "Bluetooth Scan/Connect permissions missing."
            )
            return
        }

        val (armed, table) = withContext(Dispatchers.IO) {
            checkOwnerBridgeArmed() to getFreshBeaconTable(forceRefresh = false)
        }
        _state.value = _state.value.copy(
            bluetoothEnabled = true,
            hasPermissions = true,
            ownerBridgeArmed = armed,
            hasBeaconKeys = table.hasKeys
        )
        if (!table.hasKeys) {
            _state.value = _state.value.copy(
                isBusy = false,
                lastError = "Import Find My keys first to enable Owner Keep-Alive."
            )
            return
        }
        if (!armed) {
            _state.value = _state.value.copy(
                isBusy = false,
                lastError = "Owner BLE bridge (Stage 2) is not active."
            )
            return
        }

        val priority = if (trigger == OwnerPingTrigger.MANUAL) {
            CaseGattCoordinator.Priority.USER_HIGH
        } else {
            CaseGattCoordinator.Priority.BACKGROUND
        }

        val lease = CaseGattCoordinator.acquire(
            owner = "OwnerKeepAlive(${trigger.name})",
            priority = priority,
            waitTimeoutMs = if (priority == CaseGattCoordinator.Priority.USER_HIGH) 4_000L else 6_000L,
            onPreempt = {
                handler.post { abortActivePing("Preempted by user action") }
            }
        )
        if (lease == null) {
            appendLog("Deferring ${trigger.label} ping – Case GATT busy with ${CaseGattCoordinator.currentOwner()} (retry in 30s)")
            if (trigger != OwnerPingTrigger.MANUAL && serviceRunning && effectiveEnabled()) {
                reschedulePeriodicLoop(customWaitMs = 30_000L)
            }
            return
        }
        activeLease = lease

        val pingStartedMs = System.currentTimeMillis()
        var sawCaseAdvDuringPing = false
        var sawGattBatteryDuringPing = false

        _state.value = _state.value.copy(
            isBusy = true,
            phaseMessage = "Scanning for Charging Case…",
            lastError = null
        )
        appendLog("=== Owner Ping START (${trigger.label}) ===")

        val isBackgroundScan = trigger != OwnerPingTrigger.MANUAL
        try {
            // 1. Resolve Case MAC & latest passive adv (0x12 + 0x07/0x06 CaseAdv)
            val nowEl = SystemClock.elapsedRealtime()
            val usedCachedHit =
                trigger == OwnerPingTrigger.REACTIVE_SEPARATED &&
                    lastVerifiedMac != null &&
                    lastVerifiedDevice != null &&
                    lastVerifiedStep != null &&
                    (nowEl - lastVerifiedAtElapsedMs) <= DIRECT_MAC_TTL_MS
            var hit: ScanHit? = if (usedCachedHit) {
                ScanHit(
                    device = lastVerifiedDevice!!,
                    macUpper = lastVerifiedMac!!,
                    matchedStep = lastVerifiedStep!!,
                    mode = _state.value.beaconMode,
                    statusByte = null,
                    rssi = 0
                )
            } else {
                scanForCaseHit(table, backgroundMode = isBackgroundScan) { sawCaseAdvDuringPing = true }
            }

            var succeeded = false
            var sawCaseConnected = false
            var lastErr = "Owner Keep-Alive timed out."
            var connectedMac: String? = null

            suspend fun tryHitCandidates(activeHit: ScanHit): Boolean {
                appendLog("Target Case ${activeHit.macUpper} (step=${activeHit.matchedStep}, mode=${activeHit.mode.label}, rssi=${activeHit.rssi} dBm)")
                _state.value = _state.value.copy(
                    lastTargetMac = activeHit.macUpper,
                    beaconMode = activeHit.mode,
                    lastCaseSightingMs = System.currentTimeMillis(),
                    backoffMultiplier = 1,
                    phaseMessage = "Connecting to Charging Case…"
                )

                // 2. Derive Owner LTK candidates (matchedStep FIRST!)
                val candidates = withContext(Dispatchers.Default) {
                    deriveRotatingCaseLtkCandidates(table, activeHit.macUpper, activeHit.matchedStep)
                }
                if (candidates.isEmpty()) {
                    lastErr = "Could not derive rotating Owner LTK for Case ${activeHit.macUpper}."
                    return false
                }

                // 3. Connect + Send 4F860002 Keep-Alive FIRST + optional 0x180F Battery read
                var retriedPrimary0x08 = false
                for ((idx, cand) in candidates.take(5).withIndex()) {
                    var result = executeSingleOwnerGattSession(
                        macUpper = activeHit.macUpper,
                        fallbackDevice = activeHit.device,
                        cand = cand,
                        connectTimeoutMs = GATT_CONNECT_TIMEOUT_MS,
                        postConnectTimeoutMs = GATT_POST_CONNECT_TIMEOUT_MS
                    )
                    if (result.gattBatteryRead) sawGattBatteryDuringPing = true
                    if (result.connectedOnMac) sawCaseConnected = true
                    // If the primary/learned LTK hit a transient 0x08 link supervision timeout
                    // (e.g. Classic BT coexistence), retry the SAME LTK once before trying wrong neighbor steps.
                    if (!result.success && !result.fatal && idx == 0 && result.transient0x08 && !retriedPrimary0x08) {
                        retriedPrimary0x08 = true
                        appendLog("Transient 0x08 on primary LTK step=${cand.step}; retrying same LTK after 800ms")
                        delay(800L)
                        result = executeSingleOwnerGattSession(
                            macUpper = activeHit.macUpper,
                            fallbackDevice = activeHit.device,
                            cand = cand,
                            connectTimeoutMs = GATT_CONNECT_TIMEOUT_MS,
                            postConnectTimeoutMs = GATT_POST_CONNECT_TIMEOUT_MS
                        )
                        if (result.gattBatteryRead) sawGattBatteryDuringPing = true
                        if (result.connectedOnMac) sawCaseConnected = true
                    }
                    if (result.success) {
                        saveLearnedOwnerStep(cand.step)
                        connectedMac = activeHit.macUpper
                        return true
                    } else {
                        lastErr = result.error ?: lastErr
                        if (result.fatal) break
                        delay(500L)
                    }
                }
                return false
            }

            if (hit != null) {
                succeeded = tryHitCandidates(hit)
                if (!succeeded && usedCachedHit && !sawCaseConnected) {
                    appendLog("Cached Case MAC missed – running live BLE scan fallback")
                    hit = scanForCaseHit(table, backgroundMode = isBackgroundScan) { sawCaseAdvDuringPing = true }
                    if (hit != null) {
                        succeeded = tryHitCandidates(hit)
                    }
                }
            }
            if (!succeeded && hit == null) {
                // Direct deterministic ratchet fallback: immune to Android/ColorOS BLE scan throttling
                // when the app is in the background or screen is off (HCI LE_Create_Connection runs in controller).
                val directProbes = withContext(Dispatchers.Default) {
                    buildDirectRatchetCaseProbes(table)
                }
                val adapter = bluetoothManager?.adapter
                if (directProbes.isNotEmpty() && adapter != null) {
                    appendLog(
                        "BLE scan missed Case – trying direct ratchet connect " +
                            "(${directProbes.joinToString { "${it.macUpper}@${it.step}(${it.label})" }})"
                    )
                    _state.value = _state.value.copy(phaseMessage = "Connecting directly to Charging Case…")
                    for (probe in directProbes) {
                        val dev = remoteLeDevice(adapter, probe.macUpper, addressType = 1) ?: continue
                        val result = executeSingleOwnerGattSession(
                            macUpper = probe.macUpper,
                            fallbackDevice = dev,
                            cand = DerivedCaseLtk(probe.step, probe.label, probe.ltk),
                            connectTimeoutMs = DIRECT_CONNECT_TIMEOUT_MS,
                            postConnectTimeoutMs = GATT_POST_CONNECT_TIMEOUT_MS
                        )
                        if (result.gattBatteryRead) sawGattBatteryDuringPing = true
                        if (result.connectedOnMac) sawCaseConnected = true
                        if (result.success) {
                            saveLearnedOwnerStep(probe.step)
                            persistLastTargetMac(probe.macUpper, System.currentTimeMillis())
                            connectedMac = probe.macUpper
                            lastVerifiedMac = probe.macUpper
                            lastVerifiedDevice = dev
                            lastVerifiedStep = probe.step
                            lastVerifiedAtElapsedMs = SystemClock.elapsedRealtime()
                            succeeded = true
                            break
                        } else {
                            lastErr = result.error ?: lastErr
                            if (result.fatal) break
                            // If GATT connected on this MAC (status 0x8 / CCCD reject), the MAC is alive
                            // and only the 15-min LTK step ticked over – try adjacent steps immediately
                            // with full post-connect timeout so the Case's natural 0x08 finishes cleanly!
                            if (result.connectedOnMac) {
                                val retryCands = withContext(Dispatchers.Default) {
                                    deriveRotatingCaseLtkCandidates(table, probe.macUpper, -1)
                                        .filter { it.step != probe.step }
                                        .take(4)
                                }
                                for (cand in retryCands) {
                                    delay(450L)
                                    val r2 = executeSingleOwnerGattSession(
                                        macUpper = probe.macUpper,
                                        fallbackDevice = dev,
                                        cand = cand,
                                        connectTimeoutMs = GATT_CONNECT_TIMEOUT_MS,
                                        postConnectTimeoutMs = GATT_POST_CONNECT_TIMEOUT_MS
                                    )
                                    if (r2.gattBatteryRead) sawGattBatteryDuringPing = true
                                    if (r2.success) {
                                        saveLearnedOwnerStep(cand.step)
                                        persistLastTargetMac(probe.macUpper, System.currentTimeMillis())
                                        connectedMac = probe.macUpper
                                        lastVerifiedMac = probe.macUpper
                                        lastVerifiedDevice = dev
                                        lastVerifiedStep = cand.step
                                        lastVerifiedAtElapsedMs = SystemClock.elapsedRealtime()
                                        succeeded = true
                                        break
                                    } else {
                                        lastErr = r2.error ?: lastErr
                                        if (r2.fatal) break
                                    }
                                }
                                // We already know this MAC is the live Case; no need to probe other dead MACs.
                                break
                            }
                            delay(250L)
                        }
                    }
                }
            }

            teardownGattOnly()
            if (!succeeded) {
                val reason = if (hit == null && !sawCaseConnected) "Charging Case not found via BLE." else lastErr
                failPing(trigger, reason)
                scheduleUnconfirmedRetry(trigger, retry)
                return
            }

            // Transport success and a fresh battery reading do not prove a mode change.
            val target = checkNotNull(connectedMac)
            val needsBattery = !sawGattBatteryDuringPing && !sawCaseAdvDuringPing &&
                (_state.value.bleCaseBattery?.let { System.currentTimeMillis() - it.timestampMs }
                    ?: Long.MAX_VALUE) > 90_000L
            _state.value = _state.value.copy(
                phaseMessage = "Checking Nearby broadcast.",
                beaconMode = CaseBeaconMode.UNKNOWN
            )
            // Renew the bounded wake lock after a potentially long connection attempt.
            acquirePingWakeLock()
            val observed = listenBrieflyForCaseAdv(table, target, needsBattery).mode
            _state.value = _state.value.copy(beaconMode = observed)
            if (observed != CaseBeaconMode.NEARBY) {
                if (observed == CaseBeaconMode.SEPARATED) {
                    failPing(trigger, "Case still broadcasts Separated after ping.")
                } else {
                    val sentAt = System.currentTimeMillis()
                    persistPingMeta(sentAt, null, trigger)
                    _state.value = _state.value.copy(
                        lastPingTimestampMs = sentAt, lastPingSuccess = null,
                        lastPingTrigger = trigger, lastError = null
                    )
                    appendLog("Owner ping sent; no conclusive mode signal")
                }
                scheduleUnconfirmedRetry(trigger, retry)
                return
            }

            fastRetryArmed = false
            val doneMs = System.currentTimeMillis()
            persistPingMeta(doneMs, true, trigger)
            appendLog("Owner Ping confirmed by Nearby broadcast (${doneMs - pingStartedMs} ms)")
            _state.value = recomputeEffectiveBattery(
                _state.value.copy(
                    isBusy = false,
                    phaseMessage = null,
                    lastError = null,
                    lastPingTimestampMs = doneMs,
                    lastPingSuccess = true,
                    lastPingTrigger = trigger,
                    backoffMultiplier = 1
                )
            )
            if (serviceRunning && effectiveEnabled()) reschedulePeriodicLoop()
        } finally {
            stopScanOnly()
            teardownGattOnly()
            val toRelease = activeLease
            activeLease = null
            CaseGattCoordinator.release(toRelease)
            if (_state.value.isBusy) {
                _state.value = _state.value.copy(isBusy = false, phaseMessage = null)
            }
        }
    }

    private fun scheduleUnconfirmedRetry(trigger: OwnerPingTrigger, retry: Boolean) {
        if (trigger == OwnerPingTrigger.MANUAL || retry || fastRetryArmed ||
            !serviceRunning || !effectiveEnabled()
        ) return
        val remaining = _state.value.nextScheduledPingMs - System.currentTimeMillis()
        fastRetryArmed = true
        if (remaining in 1L..FAST_RETRY_DELAY_MS) return
        reschedulePeriodicLoop(customWaitMs = FAST_RETRY_DELAY_MS)
    }

    private fun failPing(trigger: OwnerPingTrigger, message: String) {
        val nowMs = System.currentTimeMillis()
        persistPingMeta(nowMs, false, trigger)
        appendLog("Owner Ping FAILED (${trigger.label}): $message")
        _state.value = _state.value.copy(
            isBusy = false,
            phaseMessage = null,
            lastPingTimestampMs = nowMs,
            lastPingSuccess = false,
            lastPingTrigger = trigger,
            lastError = message
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun scanForCaseHit(
        table: FindMyBeaconMatcher.BeaconTargetTable,
        backgroundMode: Boolean,
        onCaseAdvCaptured: () -> Unit
    ): ScanHit? {
        val scanner = bluetoothManager?.adapter?.bluetoothLeScanner ?: return null
        val hitDeferred = CompletableDeferred<ScanHit?>()
        val checkedUnknown = HashSet<String>()
        val encKey = resolveEncKey()
        var applePkts = 0
        var dultPkts = 0
        var caseAdvPkts = 0

        fun processResult(result: ScanResult) {
            val mac = result.device?.address?.uppercase(Locale.US) ?: return
            val rec = result.scanRecord ?: return
            val mfg = rec.getManufacturerSpecificData(FindMyBeaconMatcher.APPLE_COMPANY_ID)
            val dult = rec.getServiceData(FindMyBeaconMatcher.DULT_PARCEL)
            if (mfg != null) applePkts++
            if (dult != null) dultPkts++

            // Parse Apple 0x004C TLVs for both 0x07/0x06 CaseAdv (exact battery) and 0x12 FindMy
            var found0x12 = false
            var isSeparated = false
            var statusByte: Int? = null
            if (mfg != null) {
                var offset = 0
                while (offset + 2 <= mfg.size) {
                    val type = mfg[offset].toInt() and 0xFF
                    val rawLen = mfg[offset + 1].toInt() and 0xFF
                    val len = if (type == FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING) rawLen and 0x1F else rawLen
                    val start = offset + 2
                    val end = start + len
                    if (end > mfg.size) break

                    if (type == FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING &&
                        len >= 17 && mfg[start] == 0x06.toByte() && encKey != null
                    ) {
                        val pt = FindMyBeaconMatcher.decryptBlock(
                            mfg.copyOfRange(start + 1, start + 17),
                            encKey
                        )
                        if (pt != null && isValidCasePlaintext(pt)) {
                            caseAdvPkts++
                            handler.post { onCaseAdvDecrypted(pt, mac) }
                            onCaseAdvCaptured()
                        }
                    } else if (type == FindMyBeaconMatcher.SUBTYPE_OFFLINE_FINDING && len >= 2) {
                        found0x12 = true
                        statusByte = mfg[start].toInt() and 0xFF
                        // 2-byte 0x12 = Nearby; >= 25-byte 0x12 = Separated (contains 22-byte pubkey suffix)
                        isSeparated = len >= 25
                    }
                    offset = end
                }
            }
            when (FindMyBeaconMatcher.isDultNearOwner(dult)) {
                true -> isSeparated = false
                false -> isSeparated = true
                else -> if (!found0x12) return
            }
            if (hitDeferred.isCompleted) return

            val directHit = table.byMac[mac]?.firstOrNull { it.kind == NearbyTargetKind.CASE }
            if (directHit != null) {
                val mode = if (isSeparated) CaseBeaconMode.SEPARATED else CaseBeaconMode.NEARBY
                handler.post {
                    onCaseFindMyObserved(mac, result.device, directHit.step, isSeparated, statusByte, result.rssi)
                }
                hitDeferred.complete(ScanHit(result.device, mac, directHit.step, mode, statusByte, result.rssi))
                return
            }

            if (result.rssi >= -88 && checkedUnknown.size < 24 && checkedUnknown.add(mac)) {
                val dev = result.device
                val rssi = result.rssi
                val sepCopy = isSeparated
                val sbCopy = statusByte
                scope.launch(FindMyBeaconMatcher.wideSearchDispatcher) {
                    val wide = FindMyBeaconMatcher.wideSearchMac(
                        context = appContext,
                        records = table.records,
                        macUpper = mac,
                        shouldAbort = { hitDeferred.isCompleted }
                    )?.first?.takeIf { it.kind == NearbyTargetKind.CASE }
                        ?: return@launch
                    val mode = if (sepCopy) CaseBeaconMode.SEPARATED else CaseBeaconMode.NEARBY
                    handler.post {
                        onCaseFindMyObserved(mac, dev, wide.step, sepCopy, sbCopy, rssi)
                    }
                    hitDeferred.complete(ScanHit(dev, mac, wide.step, mode, sbCopy, rssi))
                }
            }
        }

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                processResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { processResult(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                appendLog("BLE scan failed (code=$errorCode)")
                hitDeferred.complete(null)
            }
        }

        activeScanCallback = cb
        val knownMacs = withContext(Dispatchers.Default) {
            FindMyBeaconMatcher.buildKnownCaseMacs(appContext, table)
        }
        runCatching { FindMyScan.attach(scanner, cb, knownMacs) }.onFailure { e ->
            activeScanCallback = null
            appendLog("Could not start BLE scan: ${e.message}")
            return null
        }

        val hit = try {
            withTimeoutOrNull(SCAN_TIMEOUT_MS) { hitDeferred.await() }
        } finally {
            stopScanOnly()
        }
        if (hit == null) {
            appendLog(
                "BLE scan finished without Case FindMy hit " +
                    "(bg=$backgroundMode, applePkts=$applePkts, dultPkts=$dultPkts, caseAdvPkts=$caseAdvPkts, encKey=${encKey != null})"
            )
        }
        return hit
    }

    /** Read a fresh broadcast without updating owner state or triggering a reactive ping. */
    internal suspend fun checkCaseMode(log: (String) -> Unit): CaseBeaconMode? =
        withContext(Dispatchers.Main.immediate) {
            fun message(id: Int) = log(appContext.getString(id))
            if (!isDebugModeEnabled()) return@withContext null
            if (!modeCheckLock.tryLock()) {
                message(R.string.mode_log_busy)
                return@withContext null
            }
            val requestedAt = SystemClock.elapsedRealtimeNanos()
            try {
                message(R.string.mode_log_prep)
                val table = getFreshBeaconTable(forceRefresh = false)
                val cases = table.records.count { it.kind == NearbyTargetKind.CASE }
                if (!table.hasKeys || cases == 0) {
                    message(R.string.mode_log_keys)
                    return@withContext null
                }
                if (cases > 1) {
                    message(R.string.mode_log_many)
                    return@withContext null
                }
                repeat(4) {
                    val ping = activePingJob
                    if (ping != null && ping.isActive) {
                        message(R.string.mode_log_wait)
                        if (withTimeoutOrNull(90_000L) { ping.join() } == null) {
                            message(R.string.mode_log_busy)
                            return@withContext null
                        }
                    }
                    if (postPingSignalNs >= requestedAt) {
                        message(R.string.mode_log_shared)
                        return@withContext postPingMode
                    }
                    if (!hasRequiredBluetoothPermissions()) {
                        message(R.string.mode_log_perm)
                        return@withContext null
                    }
                    if (bluetoothManager?.adapter?.isEnabled != true) {
                        message(R.string.mode_log_bt)
                        return@withContext null
                    }
                    val wait = lastModeScanStart + 15_000L - SystemClock.elapsedRealtime()
                    if (lastModeScanStart != 0L && wait > 0) {
                        message(R.string.mode_log_cool)
                        delay(wait)
                    }
                    if (!isDebugModeEnabled()) return@withContext null
                    if (activePingJob?.isActive == true || postPingSignalNs >= requestedAt) return@repeat
                    if (CaseGattCoordinator.isUserHighActiveOrPending()) {
                        message(R.string.mode_log_busy)
                        return@withContext null
                    }
                    message(R.string.mode_log_scan)
                    val result = listenBrieflyForCaseAdv(table, null, false, log)
                    if (activePingJob?.isActive == true || postPingSignalNs >= requestedAt) return@repeat
                    if (result.mode == CaseBeaconMode.UNKNOWN) {
                        if (result.seen) {
                            message(R.string.mode_log_seen_only)
                            return@withContext null
                        }
                        message(R.string.mode_log_timeout)
                    }
                    return@withContext result.mode
                }
                message(R.string.mode_log_busy)
                null
            } finally {
                modeCheckLock.unlock()
            }
        }

    private data class CaseObservation(val mode: CaseBeaconMode, val seen: Boolean)

    @SuppressLint("MissingPermission")
    private suspend fun listenBrieflyForCaseAdv(
        table: FindMyBeaconMatcher.BeaconTargetTable,
        target: String?,
        needsBattery: Boolean,
        log: ((String) -> Unit)? = null
    ): CaseObservation {
        val passiveCheck = target == null
        val scanner = bluetoothManager?.adapter?.bluetoothLeScanner ?: run {
            if (passiveCheck) error("Scanner unavailable")
            return CaseObservation(CaseBeaconMode.UNKNOWN, false)
        }
        var scanFailure: Int? = null
        var latestNs = 0L
        var packets = 0
        val encKey = resolveEncKey()
        val done = CompletableDeferred<Unit>()
        val startedNs = SystemClock.elapsedRealtimeNanos()
        val singleCase = table.records.count { it.kind == NearbyTargetKind.CASE } == 1
        var mode = CaseBeaconMode.UNKNOWN
        var batteryReady = !needsBattery || encKey == null

        var casePackets = 0
        var dultPackets = 0
        var applePackets = 0
        var validatedMac: String? = null

        fun processResult(result: ScanResult) {
            if (done.isCompleted || result.timestampNanos < startedNs) return
            val mac = result.device?.address?.uppercase(Locale.US) ?: return
            val record = result.scanRecord ?: return
            val mfg = record.getManufacturerSpecificData(FindMyBeaconMatcher.APPLE_COMPANY_ID)
            var appleMode: CaseBeaconMode? = null
            var status: Int? = null
            var offset = 0
            while (mfg != null && offset + 2 <= mfg.size) {
                val type = mfg[offset].toInt() and 0xFF
                val rawLen = mfg[offset + 1].toInt() and 0xFF
                val len = if (type == FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING) rawLen and 0x1F else rawLen
                val start = offset + 2
                val end = start + len
                if (end > mfg.size) break
                if (type == FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING &&
                    len >= 17 && mfg[start] == 0x06.toByte() && encKey != null
                ) {
                    val pt = FindMyBeaconMatcher.decryptBlock(mfg.copyOfRange(start + 1, start + 17), encKey)
                    if (pt != null && isValidCasePlaintext(pt)) {
                        if (casePackets++ == 0) log?.invoke(appContext.getString(R.string.mode_log_case_adv))
                        validatedMac = mac
                        if (!passiveCheck && !batteryReady) {
                            onCaseAdvDecrypted(pt, mac)
                            batteryReady = true
                        }
                    }
                } else if (type == FindMyBeaconMatcher.SUBTYPE_OFFLINE_FINDING && (len == 2 || len == 25)) {
                    appleMode = if (len == 25) CaseBeaconMode.SEPARATED else CaseBeaconMode.NEARBY
                    status = mfg[start].toInt() and 0xFF
                }
                offset = end
            }
            // DULT service data may arrive without any Apple manufacturer field.
            val hit = table.byMac[mac]?.firstOrNull { it.kind == NearbyTargetKind.CASE }
            val liveCase = lastCaseAdvNs >= startedNs && mac == lastCaseAdvMac
            val recentlyVerified = mac == lastVerifiedMac &&
                SystemClock.elapsedRealtime() - lastVerifiedAtElapsedMs in 0L..DIRECT_MAC_TTL_MS
            if (mac != target && !(singleCase && (hit != null || mac == validatedMac || liveCase || recentlyVerified))) return
            val dult = record.getServiceData(FindMyBeaconMatcher.DULT_PARCEL)
            val dultMode = FindMyBeaconMatcher.isDultNearOwner(dult)?.let { nearOwner ->
                if (nearOwner) CaseBeaconMode.NEARBY else CaseBeaconMode.SEPARATED
            }
            if (dultMode != null) dultPackets++
            if (appleMode != null) applePackets++
            val observed = dultMode ?: appleMode
            if (observed != null && result.timestampNanos > latestNs) {
                latestNs = result.timestampNanos
                val previous = mode
                mode = observed
                packets++
                if (passiveCheck) {
                    if (previous != mode || packets % 5 == 0) {
                        val id = if (mode == CaseBeaconMode.SEPARATED) R.string.mode_log_sep else R.string.mode_log_near
                        val source = if (dultMode != null) "DULT" else "0x12"
                        log?.invoke(source + " - " + appContext.getString(id))
                    }
                } else {
                    postPingSignalNs = latestNs
                    postPingMode = mode
                    onCaseFindMyObserved(mac, result.device, hit?.step, mode == CaseBeaconMode.SEPARATED, status, result.rssi)
                }
            }
            if (!passiveCheck && batteryReady && mode == CaseBeaconMode.NEARBY) done.complete(Unit)
        }

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                processResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { processResult(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                if (done.isCompleted) return
                scanFailure = errorCode
                appendLog("Case mode scan failed (code=$errorCode)")
                done.complete(Unit)
            }
        }
        // A debug scan owns only its own callback, even if a scheduled ping starts.
        if (!passiveCheck) activeScanCallback = cb
        if (passiveCheck) lastModeScanStart = SystemClock.elapsedRealtime()
        runCatching { FindMyScan.attach(scanner, cb, listOfNotNull(target, lastVerifiedMac)) }.onFailure { e ->
            if (passiveCheck) throw e
            if (activeScanCallback === cb) activeScanCallback = null
            appendLog("Could not start Case mode scan: ${e.message}")
            return CaseObservation(CaseBeaconMode.UNKNOWN, false)
        }
        var stopped = false
        if (passiveCheck) stopModeCheck = {
            stopped = true
            runCatching { FindMyScan.detach(cb) }
            log?.invoke(appContext.getString(R.string.mode_log_pause))
            done.complete(Unit)
        }
        try {
            if (passiveCheck) {
                val deadline = SystemClock.elapsedRealtime() + 20_000L
                while (!done.isCompleted) {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) break
                    withTimeoutOrNull(minOf(5_000L, remaining)) { done.await() }
                    val seconds = (deadline - SystemClock.elapsedRealtime() + 999L) / 1_000L
                    if (!done.isCompleted && seconds > 0) {
                        log?.invoke(appContext.getString(R.string.mode_log_progress, seconds, packets + casePackets))
                    }
                }
            } else {
                withTimeoutOrNull(POST_PING_CASE_ADV_LISTEN_MS) { done.await() }
            }
            if (passiveCheck && scanFailure != null) {
                log?.invoke(appContext.getString(R.string.mode_log_failed, scanFailure))
                error("BLE scan failed")
            }
            val seen = casePackets > 0 || lastCaseAdvNs >= startedNs || packets > 0
            appendLog("Case scan passive=$passiveCheck seen=$seen CaseAdv=$casePackets DULT=$dultPackets 0x12=$applePackets mode=$mode")
            return CaseObservation(mode, seen)
        } finally {
            if (passiveCheck) stopModeCheck = null
            done.cancel()
            if (activeScanCallback === cb) activeScanCallback = null
            if (!stopped) runCatching { FindMyScan.detach(cb) }
        }
    }

    private data class DirectCaseProbe(
        val macUpper: String,
        val step: Int,
        val label: String,
        val ltk: ByteArray
    )

    private fun buildDirectRatchetCaseProbes(
        table: FindMyBeaconMatcher.BeaconTargetTable
    ): List<DirectCaseProbe> {
        val caseRec = table.records.firstOrNull { it.kind == NearbyTargetKind.CASE } ?: return emptyList()
        val primarySeed = caseRec.primarySecrets.firstOrNull()?.second ?: return emptyList()
        val nowMs = System.currentTimeMillis()
        val learnedStep = loadLearnedOwnerStep(nowMs)
        val wallStep = estimateWallClockPrimaryStep(caseRec, nowMs)
        val ltkStep = learnedStep ?: wallStep ?: return emptyList()
        val priSteps = buildList {
            add(ltkStep)
            add(ltkStep + 1)
            if (ltkStep > 1) add(ltkStep - 1)
            if (wallStep != null && wallStep != ltkStep) add(wallStep)
            add(ltkStep + 2)
        }.distinct()
        val ltkMap = BeaconRatchet.deriveOwnerLtks(primarySeed, priSteps)
        val ltk = ltkMap[ltkStep] ?: return emptyList()

        val probes = mutableListOf<DirectCaseProbe>()
        val seenMacs = HashSet<String>()

        fun addProbe(mac: String?, step: Int, label: String, probeLtk: ByteArray) {
            val clean = mac?.uppercase(Locale.US)?.takeIf { it.length == 17 } ?: return
            if (seenMacs.add(clean)) {
                probes += DirectCaseProbe(clean, step, label, probeLtk)
            }
        }

        // 1. Live verified Case MAC from CaseSoundPlayer / NearbyFinder (0ms fresh!)
        OwnerConfigStore.getFreshRandomMac()?.let { addProbe(it, ltkStep, "live-verified-mac", ltk) }

        // 2. Last verified / connected Case MAC persisted by OwnerKeepAlive
        loadPersistedLastTargetMac(nowMs)?.let { addProbe(it, ltkStep, "last-mac", ltk) }

        // 3. Current & adjacent Primary 15m Case MACs FIRST (Case is in NEAR_OWNER mode 99% of the time!)
        val priMat = me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial(
            privateKey = caseRec.privateKey,
            sharedSecret = primarySeed
        )
        for (pStep in priSteps) {
            val pLtk = ltkMap[pStep] ?: ltk
            val priDk = runCatching { BeaconRatchet.deriveRange(priMat, pStep, pStep).firstOrNull() }.getOrNull()
            if (priDk != null) {
                addProbe(BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(priDk.advKey)), pStep, "pri-$pStep", pLtk)
            }
        }

        // 4. Secondary 24h Case MACs (only needed if Case already drifted into Separated mode)
        val sharedPairing = table.records.firstNotNullOfOrNull { it.pairingDateEpochMs }
        val secCenters = FindMyBeaconMatcher.candidateSecondaryDays(appContext, caseRec, sharedPairing, nowMs)
        val secSeed = caseRec.secondarySecrets.firstOrNull()?.second
        if (secSeed != null && secCenters.isNotEmpty()) {
            val secMat = me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial(
                privateKey = caseRec.privateKey,
                sharedSecret = secSeed,
                secondarySharedSecret = secSeed
            )
            val baseSec = secCenters.first()
            for (secStep in listOf(baseSec, baseSec + 1).distinct()) {
                val secDk = runCatching { BeaconRatchet.deriveRange(secMat, secStep, secStep).firstOrNull() }.getOrNull()
                if (secDk != null) {
                    addProbe(BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(secDk.advKey)), ltkStep, "sec-day-$secStep", ltk)
                }
            }
        }

        return probes.take(8)
    }

    private data class GattSessionOutcome(
        val success: Boolean,
        val gattBatteryRead: Boolean = false,
        val connectedOnMac: Boolean = false,
        val transient0x08: Boolean = false,
        val fatal: Boolean = false,
        val error: String? = null
    )

    @SuppressLint("MissingPermission")
    private suspend fun executeSingleOwnerGattSession(
        macUpper: String,
        fallbackDevice: BluetoothDevice,
        cand: DerivedCaseLtk,
        connectTimeoutMs: Long = GATT_CONNECT_TIMEOUT_MS,
        postConnectTimeoutMs: Long = GATT_POST_CONNECT_TIMEOUT_MS
    ): GattSessionOutcome {
        val staged = withContext(Dispatchers.IO) {
            OwnerConfigStore.updateRandomSlot(mac = macUpper, ltk = cand.ltk, reverse = false)
        }
        if (!staged) {
            return GattSessionOutcome(false, fatal = true, error = "Could not stage Owner LTK slot (check root access).")
        }
        appendLog("Owner LTK staged: step=${cand.step} (${cand.label}, hash=${fnv1aHex(cand.ltk)})")

        val adapter = bluetoothManager?.adapter
        val leDevice = if (adapter != null) {
            remoteLeDevice(adapter, macUpper, addressType = 1) ?: fallbackDevice
        } else {
            fallbackDevice
        }

        val connectedDeferred = CompletableDeferred<Boolean>()
        val outcome = CompletableDeferred<GattSessionOutcome>()
        val commands = listOf(
            CMD_GET_MULTI_STATUS,
            CMD_SET_NEAR_OWNER_TIMEOUT_15M,
            CMD_SET_LEASHING_ON,
            buildSetCentralReferenceTimeCommand()
        )
        var cmdIndex = 0
        var writeInFlight = false
        var waitingForIndication = false
        var readBatteryPending = false
        var readPowerStatePending = false
        var gattBatteryRead = false
        var sawGattConnected = false
        var gattBatteryPercent: Int? = null
        var gattBatteryStatus: BatteryStatus = BatteryStatus.UNKNOWN
        val batteryHexParts = mutableListOf<String>()
        val txRxTranscript = mutableListOf<String>()
        var ownerChar: BluetoothGattCharacteristic? = null
        var ownerCccd: BluetoothGattDescriptor? = null
        var ownerCommandsStarted = false

        fun startOptionalBatteryReadAfterOwner(gatt: BluetoothGatt) {
            val batLevelChar = gatt.getService(UUID_SVC_BATTERY)?.getCharacteristic(UUID_CHAR_BATTERY_LEVEL)
            if (batLevelChar != null && gatt.readCharacteristic(batLevelChar)) {
                readBatteryPending = true
                appendLog("RD 0x2A19 Battery Level after Owner Keep-Alive")
                handler.postDelayed({
                    if (gatt === activeGatt && !outcome.isCompleted && (readBatteryPending || readPowerStatePending)) {
                        appendLog("Post-Owner 0x180F battery read timed out; completing Owner Keep-Alive")
                        outcome.complete(GattSessionOutcome(true, gattBatteryRead = gattBatteryRead, connectedOnMac = sawGattConnected))
                    }
                }, 2_000L)
            } else {
                outcome.complete(GattSessionOutcome(true, gattBatteryRead = gattBatteryRead, connectedOnMac = sawGattConnected))
            }
        }

        var ownerWriteBusyRetries = 0
        fun sendNextOwnerCommand(gatt: BluetoothGatt) {
            val ch = ownerChar ?: return
            if (cmdIndex >= commands.size) {
                _state.value = _state.value.copy(
                    lastKeepAliveTxRx = txRxTranscript.joinToString(" | ").ifBlank { "OK" }
                )
                startOptionalBatteryReadAfterOwner(gatt)
                return
            }
            val payload = commands[cmdIndex]
            val hex = payload.toSpacedHex()
            writeInFlight = true
            waitingForIndication = true
            val rc = writeCharValue(gatt, ch, payload)
            appendLog("TX 4F860002 [${cmdIndex + 1}/${commands.size}] = $hex (rc=$rc)")
            txRxTranscript += "TX:$hex"
            if (rc == 201 && ownerWriteBusyRetries < 6) {
                // ColorOS reports ERROR_GATT_WRITE_REQUEST_BUSY while the previous
                // write/encryption handshake is still draining. Back off cleanly and retry.
                ownerWriteBusyRetries++
                writeInFlight = false
                waitingForIndication = false
                val delayMs = 350L + (ownerWriteBusyRetries * 150L)
                appendLog("Owner write busy (201); retry $ownerWriteBusyRetries/6 in ${delayMs}ms")
                handler.postDelayed({
                    if (gatt === activeGatt && !outcome.isCompleted && cmdIndex < commands.size) {
                        sendNextOwnerCommand(gatt)
                    }
                }, delayMs)
            } else if (rc != BluetoothStatusCodes.SUCCESS) {
                outcome.complete(GattSessionOutcome(false, gattBatteryRead = gattBatteryRead, connectedOnMac = sawGattConnected, error = "4F860002 write failed (rc=$rc)"))
            } else {
                ownerWriteBusyRetries = 0
                // ColorOS may accept the write but omit both onCharacteristicWrite
                // and the indication callback. Advance this command once after a
                // bounded grace period so the remaining Owner commands still run.
                val sentIndex = cmdIndex
                handler.postDelayed({
                    if (gatt === activeGatt && !outcome.isCompleted &&
                        cmdIndex == sentIndex && writeInFlight
                    ) {
                        appendLog("Owner command callback missing; advancing queue")
                        writeInFlight = false
                        waitingForIndication = false
                        cmdIndex++
                        sendNextOwnerCommand(gatt)
                    }
                }, 3_500L)
            }
        }

        fun startOwnerCommandsOnce(gatt: BluetoothGatt) {
            if (ownerCommandsStarted || gatt !== activeGatt || outcome.isCompleted) return
            ownerCommandsStarted = true
            cmdIndex = 0
            sendNextOwnerCommand(gatt)
        }

        fun writeOwnerCccdWithRetry(gatt: BluetoothGatt, cccd: BluetoothGattDescriptor, attempt: Int) {
            if (gatt !== activeGatt || outcome.isCompleted) return
            val rc = writeDescriptorValue(gatt, cccd, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
            appendLog("TX CCCD 4F860002 = 02 00 (rc=$rc, try ${attempt + 1})")
            if (rc == 201 && attempt < 6) {
                val delayMs = 300L + (attempt * 150L)
                appendLog("CCCD write busy (201); retrying in ${delayMs}ms")
                handler.postDelayed({
                    writeOwnerCccdWithRetry(gatt, cccd, attempt + 1)
                }, delayMs)
                return
            }
            if (rc != BluetoothStatusCodes.SUCCESS) {
                outcome.complete(GattSessionOutcome(false, gattBatteryRead = gattBatteryRead, connectedOnMac = sawGattConnected, error = "CCCD write failed (rc=$rc)"))
            } else {
                // Allow enough time for SMP LTK encryption handshake (~1.0-1.8s) before falling back
                // so we don't fire sendNextOwnerCommand while CCCD is still in flight (which causes rc=201).
                handler.postDelayed({
                    if (gatt === activeGatt && !outcome.isCompleted && !ownerCommandsStarted) {
                        appendLog("CCCD callback missing; continuing Owner command queue")
                        startOwnerCommandsOnce(gatt)
                    }
                }, 3_200L)
            }
        }

        fun proceedToOwnerCccd(gatt: BluetoothGatt) {
            val ch = ownerChar
            val cccd = ownerCccd
            if (ch == null || cccd == null) {
                outcome.complete(
                    GattSessionOutcome(
                        success = gattBatteryRead,
                        gattBatteryRead = gattBatteryRead,
                        connectedOnMac = sawGattConnected,
                        fatal = !gattBatteryRead,
                        error = "FMNA 4F860002 characteristic missing."
                    )
                )
                return
            }
            _state.value = _state.value.copy(phaseMessage = "Sending Owner Keep-Alive…")
            gatt.setCharacteristicNotification(ch, true)
            writeOwnerCccdWithRetry(gatt, cccd, 0)
        }

        val gattCb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    appendLog("GATT state=$newState status=0x${status.toString(16)}")
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        OwnerConfigStore.markRandomMacVerified(macUpper)
                        sawGattConnected = true
                        connectedDeferred.complete(true)
                        _state.value = _state.value.copy(phaseMessage = "Discovering Case services…")
                        // Avoid sending LL_CONNECTION_UPDATE_IND (CONNECTION_PRIORITY_HIGH) before
                        // discovery/encryption completes: on ColorOS/Qualcomm it frequently triggers
                        // HCI 0x08 supervision timeout against the AirPods Case.
                        handler.postDelayed({
                            if (gatt === activeGatt && !outcome.isCompleted) {
                                gatt.discoverServices()
                            }
                        }, OWNER_LL_SETTLE_MS)
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        connectedDeferred.complete(false)
                        // If Timeout (15m) + Leashing=ON already succeeded (cmdIndex >= 3) and the
                        // Case drops the link naturally with 0x08/0x13 during/after the last command
                        // or optional post-Owner battery read, treat the Keep-Alive as succeeded!
                        val coreKeepAliveDone = ownerCommandsStarted && cmdIndex >= 3 && (status == 0x08 || status == 0x13)
                        if (coreKeepAliveDone) {
                            appendLog("Case disconnected (0x${status.toString(16)}) after core Owner Keep-Alive commands (cmdIndex=$cmdIndex) – treating as success")
                            _state.value = _state.value.copy(
                                lastKeepAliveTxRx = txRxTranscript.joinToString(" | ").ifBlank { "OK" }
                            )
                            outcome.complete(
                                GattSessionOutcome(
                                    success = true,
                                    gattBatteryRead = gattBatteryRead,
                                    connectedOnMac = sawGattConnected
                                )
                            )
                        } else {
                            outcome.complete(
                                GattSessionOutcome(
                                    success = false,
                                    gattBatteryRead = gattBatteryRead,
                                    connectedOnMac = sawGattConnected,
                                    transient0x08 = sawGattConnected && status == 0x08 && cmdIndex == 0,
                                    error = "GATT disconnected (0x${status.toString(16)})"
                                )
                            )
                        }
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        outcome.complete(GattSessionOutcome(false, connectedOnMac = sawGattConnected, error = "discoverServices failed (0x${status.toString(16)})"))
                        return@post
                    }

                    // 1) Build complete GATT Service/Characteristic dump for Debug UI!
                    val dump = buildGattDump(gatt)
                    _state.value = _state.value.copy(gattServiceDump = dump)
                    appendLog("Discovered ${gatt.services.size} services")

                    ownerChar = gatt.getService(UUID_SVC_FD44)?.getCharacteristic(UUID_CHAR_OWNER_CONFIG)
                    ownerCccd = ownerChar?.getDescriptor(UUID_CCCD)

                    // 2) Send Owner Keep-Alive (4F860002) FIRST after a brief LL settle so a slow
                    // or unauthenticated 0x180F battery read can never cause a 0x08 before Keep-Alive.
                    handler.postDelayed({
                        if (gatt === activeGatt && !outcome.isCompleted) proceedToOwnerCccd(gatt)
                    }, OWNER_LL_SETTLE_MS)
                }
            }

            @Suppress("DEPRECATION")
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                handleCharRead(gatt, characteristic, characteristic.value ?: ByteArray(0), status)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                handleCharRead(gatt, characteristic, value, status)
            }

            private fun handleCharRead(
                gatt: BluetoothGatt,
                ch: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    val hex = value.toSpacedHex()
                    appendLog("RD RSP ${shortUuid(ch.uuid)} status=0x${status.toString(16)} data=$hex")
                    if (readBatteryPending && ch.uuid == UUID_CHAR_BATTERY_LEVEL) {
                        readBatteryPending = false
                        if (status == BluetoothGatt.GATT_SUCCESS && value.isNotEmpty()) {
                            val pct = value[0].toInt() and 0xFF
                            if (pct in 0..100) {
                                gattBatteryPercent = pct
                                gattBatteryRead = true
                                batteryHexParts += "2A19=$hex"
                            }
                        }
                        val pwrChar = gatt.getService(UUID_SVC_BATTERY)?.getCharacteristic(UUID_CHAR_BATTERY_POWER_STATE)
                        if (pwrChar != null && gatt.readCharacteristic(pwrChar)) {
                            readPowerStatePending = true
                            return@post
                        }
                        commitGattBatteryIfPresent()
                        outcome.complete(GattSessionOutcome(true, gattBatteryRead = gattBatteryRead, connectedOnMac = sawGattConnected))
                    } else if (readPowerStatePending && ch.uuid == UUID_CHAR_BATTERY_POWER_STATE) {
                        readPowerStatePending = false
                        if (status == BluetoothGatt.GATT_SUCCESS && value.isNotEmpty()) {
                            val b = value[0].toInt() and 0xFF
                            val chargingBits = (b ushr 4) and 0x03
                            gattBatteryStatus = when (chargingBits) {
                                3 -> BatteryStatus.CHARGING
                                2 -> BatteryStatus.NOT_CHARGING
                                else -> BatteryStatus.UNKNOWN
                            }
                            batteryHexParts += "2A1A=$hex"
                        }
                        commitGattBatteryIfPresent()
                        outcome.complete(GattSessionOutcome(true, gattBatteryRead = gattBatteryRead, connectedOnMac = sawGattConnected))
                    }
                }
            }

            private fun commitGattBatteryIfPresent() {
                val pct = gattBatteryPercent ?: return
                val reading = CaseBatteryReading(
                    percent = pct,
                    chargingStatus = gattBatteryStatus,
                    source = CaseBatterySource.BLE_GATT,
                    timestampMs = System.currentTimeMillis(),
                    rawHex = batteryHexParts.joinToString(", ")
                )
                persistBleBattery(reading)
                _state.value = recomputeEffectiveBattery(_state.value.copy(bleCaseBattery = reading))
                pushBleBatteryIntoActiveDeviceIfFallback(reading)
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int
            ) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    appendLog("CCCD 4F860002 status=0x${status.toString(16)}")
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        outcome.complete(
                            GattSessionOutcome(
                                false,
                                gattBatteryRead = gattBatteryRead,
                                connectedOnMac = sawGattConnected,
                                error = "Owner encryption rejected (CCCD 0x${status.toString(16)})"
                            )
                        )
                        return@post
                    }
                    scope.launch {
                        if (gatt !== activeGatt || outcome.isCompleted) return@launch
                        startOwnerCommandsOnce(gatt)
                    }
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    writeInFlight = false
                    appendLog("Write RSP 4F860002 status=0x${status.toString(16)}")
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        outcome.complete(
                            GattSessionOutcome(
                                false,
                                gattBatteryRead = gattBatteryRead,
                                error = "4F860002 write rejected (0x${status.toString(16)})"
                            )
                        )
                        return@post
                    }
                    if (!waitingForIndication) {
                        cmdIndex++
                        sendNextOwnerCommand(gatt)
                    }
                }
            }

            @Suppress("DEPRECATION")
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                handleOwnerIndication(gatt, characteristic.value?.copyOf() ?: return)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                handleOwnerIndication(gatt, value.copyOf())
            }

            private fun handleOwnerIndication(gatt: BluetoothGatt, value: ByteArray) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    val hex = value.toSpacedHex()
                    appendLog("RX 4F860002 = $hex")
                    txRxTranscript += "RX:$hex"
                    if (!waitingForIndication) return@post
                    waitingForIndication = false
                    if (!writeInFlight) {
                        cmdIndex++
                        sendNextOwnerCommand(gatt)
                    }
                }
            }
        }

        teardownGattOnly()
        activeGatt = leDevice.connectGatt(
            appContext,
            false,
            gattCb,
            BluetoothDevice.TRANSPORT_LE
        )
        if (activeGatt == null) {
            return GattSessionOutcome(false, error = "connectGatt returned null.")
        }

        val gotConnected = withTimeoutOrNull(connectTimeoutMs) { connectedDeferred.await() }
        val res = if (gotConnected != true) {
            if (outcome.isCompleted) {
                outcome.getCompleted()
            } else {
                GattSessionOutcome(
                    false,
                    gattBatteryRead = gattBatteryRead,
                    connectedOnMac = sawGattConnected,
                    error = "GATT connect timed out (${connectTimeoutMs / 1000}s)."
                )
            }
        } else {
            withTimeoutOrNull(postConnectTimeoutMs) { outcome.await() }
                ?: GattSessionOutcome(
                    false,
                    gattBatteryRead = gattBatteryRead,
                    connectedOnMac = true,
                    error = "GATT session timed out (${postConnectTimeoutMs / 1000}s)."
                )
        }
        teardownGattOnly()
        return res
    }

    /**
     * Strictly **READ-ONLY** Charging Case firmware query over the encrypted Owner BLE GATT link
     * using the Case's native UARP-over-GATT characteristic (`4715650b` / `94110001`).
     *
     * Sends only `Sync (0x00)`, `VersionDiscovery (0x01)`, and `AccessoryInfoRequest (0x03, tag 5)`.
     * Returns `[major, minor, release, build]` (e.g. `[9, 1, 47, 0]` for `9B47`), or `null` if
     * Owner BLE GATT is not armed or the Case is out of range.
     */
    @SuppressLint("MissingPermission")
    suspend fun readCaseFirmwareOverOwnerGatt(
        onLog: ((String) -> Unit)? = null
    ): IntArray? {
        fun log(msg: String) {
            Log.i(TAG, "[CaseUARP] $msg")
            onLog?.invoke("[CaseGATT] $msg")
        }

        if (!me.kavishdevar.librepods.utils.XposedState.isVendorIdHookEnabled) {
            log("Skipped: Act as an Apple device (vendor_id_hook) is OFF")
            return null
        }
        val adapter = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            log("Skipped: Bluetooth adapter unavailable/off")
            return null
        }
        if (!hasRequiredBluetoothPermissions()) {
            log("Skipped: missing BLUETOOTH_SCAN/CONNECT permission")
            return null
        }

        val (armed, table) = withContext(Dispatchers.IO) {
            checkOwnerBridgeArmed() to getFreshBeaconTable(forceRefresh = false)
        }
        log("Prereqs: ownerBridgeArmed=$armed hasBeaconKeys=${table.hasKeys} derivedMacs=${table.byMac.size}")
        if (!armed || !table.hasKeys) return null

        val lease = CaseGattCoordinator.acquire(
            owner = "CaseFirmwareRead",
            priority = CaseGattCoordinator.Priority.USER_HIGH,
            waitTimeoutMs = 5_000L
        )
        if (lease == null) {
            log("Could not acquire CaseGattCoordinator lease (held by ${CaseGattCoordinator.currentOwner()})")
            return null
        }

        try {
            // 1. Fast path: if we already have a recent verified/persisted Case MAC, try connecting
            // directly first (sub-second, immune to BLE scan crowd drops — same as CaseChargingSoundsController!)
            val nowMs = System.currentTimeMillis()
            val recentMac = loadPersistedLastTargetMac(nowMs)
            if (recentMac != null) {
                val dev = remoteLeDevice(adapter, recentMac, addressType = 1)
                if (dev != null) {
                    val fastCands = withContext(Dispatchers.Default) {
                        deriveRotatingCaseLtkCandidates(table, recentMac, -1)
                    }
                    log("Fast direct reuse on recent Case MAC $recentMac (ltks=${fastCands.take(3).joinToString { it.step.toString() }})")
                    for (cand in fastCands.take(3)) {
                        val outcome = executeCaseUarpReadSession(
                            macUpper = recentMac,
                            fallbackDevice = dev,
                            cand = cand,
                            connectTimeoutMs = DIRECT_CONNECT_TIMEOUT_MS,
                            log = ::log
                        )
                        if (outcome.versionQuad != null) {
                            saveLearnedOwnerStep(cand.step)
                            persistLastTargetMac(recentMac, System.currentTimeMillis())
                            return outcome.versionQuad
                        }
                        if (outcome.fatal) break
                        if (!outcome.connectedOnMac) {
                            log("Recent MAC $recentMac did not answer connect – falling back to BLE scan…")
                            break
                        }
                        delay(420L)
                    }
                }
            }

            // 2. BLE scan fallback (handles rotated MACs)
            val directProbes = withContext(Dispatchers.Default) {
                buildDirectRatchetCaseProbes(table)
            }
            log("Scanning for Case beacon (6s)…")
            val hit = scanForCaseHit(table, backgroundMode = false) {}
            if (hit != null) {
                log("Scan matched Case ${hit.macUpper} (step=${hit.matchedStep}, rssi=${hit.rssi} dBm, mode=${hit.mode.label})")
                val cands = withContext(Dispatchers.Default) {
                    deriveRotatingCaseLtkCandidates(table, hit.macUpper, hit.matchedStep)
                }
                log("LTK candidates: ${cands.take(4).joinToString { "${it.step}(${it.label})" }}")
                for (cand in cands.take(4)) {
                    val outcome = executeCaseUarpReadSession(
                        macUpper = hit.macUpper,
                        fallbackDevice = hit.device,
                        cand = cand,
                        connectTimeoutMs = GATT_CONNECT_TIMEOUT_MS,
                        log = ::log
                    )
                    if (outcome.versionQuad != null) {
                        saveLearnedOwnerStep(cand.step)
                        persistLastTargetMac(hit.macUpper, System.currentTimeMillis())
                        return outcome.versionQuad
                    }
                    if (outcome.fatal) break
                    delay(450L)
                }
            } else {
                val remainingProbes = directProbes.filterNot { it.macUpper.equals(recentMac, ignoreCase = true) }
                log("BLE scan missed Case; trying direct ratchet probes: ${remainingProbes.joinToString { "${it.macUpper}@${it.step}(${it.label})" }}")
                for (probe in remainingProbes.take(3)) {
                    val dev = remoteLeDevice(adapter, probe.macUpper, addressType = 1) ?: continue
                    val outcome = executeCaseUarpReadSession(
                        macUpper = probe.macUpper,
                        fallbackDevice = dev,
                        cand = DerivedCaseLtk(probe.step, probe.label, probe.ltk),
                        connectTimeoutMs = DIRECT_CONNECT_TIMEOUT_MS,
                        log = ::log
                    )
                    if (outcome.versionQuad != null) {
                        saveLearnedOwnerStep(probe.step)
                        persistLastTargetMac(probe.macUpper, System.currentTimeMillis())
                        return outcome.versionQuad
                    }
                    if (outcome.connectedOnMac) {
                        log("Connected on ${probe.macUpper} but LTK step=${probe.step} rejected; trying adjacent steps…")
                        val retryCands = withContext(Dispatchers.Default) {
                            deriveRotatingCaseLtkCandidates(table, probe.macUpper, -1)
                                .filter { it.step != probe.step }
                                .take(4)
                        }
                        for (cand in retryCands) {
                            delay(450L)
                            val r2 = executeCaseUarpReadSession(
                                macUpper = probe.macUpper,
                                fallbackDevice = dev,
                                cand = cand,
                                connectTimeoutMs = GATT_CONNECT_TIMEOUT_MS,
                                log = ::log
                            )
                            if (r2.versionQuad != null) {
                                saveLearnedOwnerStep(cand.step)
                                persistLastTargetMac(probe.macUpper, System.currentTimeMillis())
                                return r2.versionQuad
                            }
                            if (r2.fatal) break
                        }
                        break
                    }
                    delay(400L)
                }
            }
            log("All Case GATT UARP attempts finished without firmware version.")
            return null
        } finally {
            stopScanOnly()
            teardownGattOnly()
            CaseGattCoordinator.release(lease)
        }
    }

    private data class UarpGattReadOutcome(
        val versionQuad: IntArray? = null,
        val connectedOnMac: Boolean = false,
        val fatal: Boolean = false
    )

    @SuppressLint("MissingPermission")
    private suspend fun executeCaseUarpReadSession(
        macUpper: String,
        fallbackDevice: BluetoothDevice,
        cand: DerivedCaseLtk,
        connectTimeoutMs: Long,
        log: (String) -> Unit
    ): UarpGattReadOutcome {
        val staged = withContext(Dispatchers.IO) {
            OwnerConfigStore.updateRandomSlot(mac = macUpper, ltk = cand.ltk, reverse = false)
        }
        if (!staged) {
            log("OwnerConfigStore.updateRandomSlot failed for $macUpper")
            return UarpGattReadOutcome(fatal = true)
        }
        log("Staged LTK step=${cand.step} (${cand.label}, hash=${fnv1aHex(cand.ltk)}) -> connecting $macUpper")

        val adapter = bluetoothManager?.adapter
        val leDevice = if (adapter != null) {
            remoteLeDevice(adapter, macUpper, addressType = 1) ?: fallbackDevice
        } else {
            fallbackDevice
        }

        val connectedDeferred = CompletableDeferred<Boolean>()
        val outcome = CompletableDeferred<UarpGattReadOutcome>()
        var sawConnected = false
        var uarpChar: BluetoothGattCharacteristic? = null
        val rxBuf = java.io.ByteArrayOutputStream()

        // Strictly serialized GATT write + indication queue (prevents ERROR_GATT_WRITE_REQUEST_BUSY=201!)
        val msgSync = byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01)
        val msgVerReq = byteArrayOf(0x01, 0x00, 0x01, 0x00, 0x02, 0x00, 0x02, 0x00, 0x06)
        val msgInfoTag5 = byteArrayOf(0x01, 0x00, 0x03, 0x00, 0x04, 0x00, 0x03, 0x00, 0x00, 0x00, 0x05)
        var stage = 0 // 0=Sync, 1=VerReq, 2=InfoTag5
        var writeInFlight = false
        var waitingForResponse = false
        var pendingNextWrite: ByteArray? = null

        fun readU16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
        fun readU32(b: ByteArray, o: Int) =
            ((b[o].toInt() and 0xFF) shl 24) or
                ((b[o + 1].toInt() and 0xFF) shl 16) or
                ((b[o + 2].toInt() and 0xFF) shl 8) or
                (b[o + 3].toInt() and 0xFF)

        fun sendOrQueueUarpWrite(gatt: BluetoothGatt, payload: ByteArray, label: String) {
            val ch = uarpChar ?: return
            if (writeInFlight) {
                pendingNextWrite = payload
                log("Queued TX $label (waiting for onCharacteristicWrite)")
                return
            }
            writeInFlight = true
            waitingForResponse = true
            val rc = writeCharValue(gatt, ch, payload)
            log("TX $label: ${payload.toSpacedHex()} (rc=$rc)")
            if (rc != BluetoothStatusCodes.SUCCESS) {
                writeInFlight = false
                outcome.complete(UarpGattReadOutcome(connectedOnMac = true))
            }
        }

        var servicesStarted = false

        fun startServiceDiscoveryOnce(gatt: BluetoothGatt) {
            if (servicesStarted || gatt !== activeGatt || outcome.isCompleted) return
            servicesStarted = true
            gatt.discoverServices()
        }

        val gattCb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    log("GATT state=$newState status=0x${status.toString(16)}")
                    if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                        OwnerConfigStore.markRandomMacVerified(macUpper)
                        sawConnected = true
                        connectedDeferred.complete(true)
                        runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                        // Request MTU 247 BEFORE discovering/reading UARP: InfoResp(tag=5) is 33 bytes
                        // and gets truncated at 20 bytes on Android's default 23-byte ATT MTU!
                        val mtuRequested = runCatching { gatt.requestMtu(247) }.getOrDefault(false)
                        log("requestMtu(247) -> $mtuRequested")
                        if (mtuRequested) {
                            handler.postDelayed({ startServiceDiscoveryOnce(gatt) }, 700L)
                        } else {
                            startServiceDiscoveryOnce(gatt)
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        connectedDeferred.complete(false)
                        outcome.complete(UarpGattReadOutcome(connectedOnMac = sawConnected))
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    log("onMtuChanged mtu=$mtu status=0x${status.toString(16)}")
                    startServiceDiscoveryOnce(gatt)
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    log("onServicesDiscovered status=0x${status.toString(16)} (${gatt.services.size} services)")
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        outcome.complete(UarpGattReadOutcome(connectedOnMac = true))
                        return@post
                    }
                    val ch = gatt.getService(UUID_SVC_UARP)?.getCharacteristic(UUID_CHAR_UARP)
                    val cccd = ch?.getDescriptor(UUID_CCCD)
                    if (ch == null || cccd == null) {
                        val svcs = gatt.services.joinToString { shortUuid(it.uuid) }
                        log("Service 4715650B/94110001 missing (found: $svcs)")
                        outcome.complete(UarpGattReadOutcome(connectedOnMac = true, fatal = true))
                        return@post
                    }
                    uarpChar = ch
                    gatt.setCharacteristicNotification(ch, true)
                    fun writeUarpCccd(attempt: Int) {
                        if (gatt !== activeGatt || outcome.isCompleted) return
                        val rc = writeDescriptorValue(gatt, cccd, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
                        log("TX CCCD 94110001 = 02 00 (rc=$rc, try ${attempt + 1})")
                        if (rc == 201 && attempt < 5) {
                            handler.postDelayed({ writeUarpCccd(attempt + 1) }, 300L + attempt * 150L)
                            return
                        }
                        if (rc != BluetoothStatusCodes.SUCCESS) {
                            outcome.complete(UarpGattReadOutcome(connectedOnMac = true))
                        }
                    }
                    handler.postDelayed({ writeUarpCccd(0) }, 180L)
                }
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    log("onDescriptorWrite status=0x${status.toString(16)}")
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        outcome.complete(UarpGattReadOutcome(connectedOnMac = true))
                        return@post
                    }
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            OwnerConfigStore.updateRandomMac("00:00:00:00:00:00")
                        }
                        if (gatt !== activeGatt || outcome.isCompleted) return@launch
                        stage = 0
                        sendOrQueueUarpWrite(gatt, msgSync, "Sync")
                    }
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted) return@post
                    writeInFlight = false
                    log("onCharacteristicWrite status=0x${status.toString(16)}")
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        outcome.complete(UarpGattReadOutcome(connectedOnMac = true))
                        return@post
                    }
                    val queued = pendingNextWrite
                    if (queued != null) {
                        pendingNextWrite = null
                        val lbl = when (stage) {
                            1 -> "VersionDiscovery(queued)"
                            2 -> "InfoTag5(queued)"
                            else -> "Next(queued)"
                        }
                        sendOrQueueUarpWrite(gatt, queued, lbl)
                    }
                }
            }

            @Suppress("DEPRECATION")
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                handleUarpInd(gatt, characteristic.value?.copyOf() ?: return)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                handleUarpInd(gatt, value.copyOf())
            }

            private fun handleUarpInd(gatt: BluetoothGatt, raw: ByteArray) {
                handler.post {
                    if (gatt !== activeGatt || outcome.isCompleted || raw.size < 2) return@post
                    log("RX 94110001 (${raw.size}B): ${raw.toSpacedHex()}")
                    val fragHdr = raw[0].toInt() and 0xFF
                    rxBuf.write(raw, 1, raw.size - 1)
                    if ((fragHdr and 0x01) == 0) {
                        log("Buffered fragment (hdr=0x%02X, total=${rxBuf.size()}B)".format(fragHdr))
                        return@post
                    }

                    val msg = rxBuf.toByteArray()
                    rxBuf.reset()
                    if (msg.size < 6) {
                        log("Short assembled UARP msg (${msg.size}B)")
                        return@post
                    }
                    val type = readU16(msg, 0)
                    val payloadLen = readU16(msg, 2)
                    waitingForResponse = false
                    log("UARP RX type=0x%04X payloadLen=$payloadLen total=${msg.size}B".format(type))

                    when (type) {
                        0x0000 -> if (stage == 0) {
                            stage = 1
                            sendOrQueueUarpWrite(gatt, msgVerReq, "VersionDiscovery")
                        }
                        0x0002 -> if (stage == 1) {
                            val ver = if (msg.size >= 10) readU16(msg, 8) else -1
                            log("Case UARP negotiated protocol v$ver")
                            stage = 2
                            sendOrQueueUarpWrite(gatt, msgInfoTag5, "InfoTag5")
                        }
                        0x0004 -> if (msg.size >= 16) {
                            val st = readU16(msg, 6)
                            val tag = readU32(msg, 8)
                            val len = readU32(msg, 12)
                            log("Case UARP InfoResp status=$st tag=$tag len=$len")
                            if (st == 0 && tag == 5 && len >= 16 && 16 + 16 <= msg.size) {
                                val quad = intArrayOf(
                                    readU32(msg, 16),
                                    readU32(msg, 20),
                                    readU32(msg, 24),
                                    readU32(msg, 28)
                                )
                                log("Case Active FW = ${quad.joinToString(".")}")
                                outcome.complete(UarpGattReadOutcome(versionQuad = quad, connectedOnMac = true))
                            }
                        }
                    }
                }
            }
        }

        teardownGattOnly()
        activeGatt = leDevice.connectGatt(appContext, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        if (activeGatt == null) {
            log("connectGatt returned null")
            return UarpGattReadOutcome()
        }

        val connected = withTimeoutOrNull(connectTimeoutMs) { connectedDeferred.await() }
        val result = if (connected != true) {
            if (outcome.isCompleted) {
                outcome.getCompleted()
            } else {
                log("Connect timed out (${connectTimeoutMs / 1000}s) on $macUpper")
                UarpGattReadOutcome(connectedOnMac = sawConnected)
            }
        } else {
            withTimeoutOrNull(8_000L) { outcome.await() } ?: run {
                log("UARP GATT session timed out after connect (stage=$stage)")
                UarpGattReadOutcome(connectedOnMac = true)
            }
        }
        teardownGattOnly()
        return result
    }

    private fun buildSetCentralReferenceTimeCommand(): ByteArray {
        val appleEpochSec = (System.currentTimeMillis() / 1000L) - APPLE_EPOCH_OFFSET_SECONDS
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(appleEpochSec).array()
        return byteArrayOf(0x01, 0x08, 0x02) + buf
    }

    private fun buildGattDump(gatt: BluetoothGatt): List<String> {
        val lines = mutableListOf<String>()
        for (svc in gatt.services) {
            lines += "SVC ${shortUuid(svc.uuid)} (${svc.uuid})"
            for (ch in svc.characteristics) {
                val props = buildList {
                    val p = ch.properties
                    if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("R")
                    if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("W")
                    if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("WnR")
                    if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("N")
                    if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("I")
                }.joinToString("/")
                lines += "  └ CH ${shortUuid(ch.uuid)} [$props]"
            }
        }
        return lines
    }

    private fun deriveRotatingCaseLtkCandidates(
        table: FindMyBeaconMatcher.BeaconTargetTable,
        macUpper: String,
        matchedStep: Int
    ): List<DerivedCaseLtk> {
        val caseRec = table.records.firstOrNull { it.kind == NearbyTargetKind.CASE } ?: return emptyList()
        val primarySeed = caseRec.primarySecrets.firstOrNull()?.second ?: return emptyList()
        val nowMs = System.currentTimeMillis()
        val learnedStep = loadLearnedOwnerStep(nowMs)
        val wallStep = estimateWallClockPrimaryStep(caseRec, nowMs)

        // Prioritize learnedStep FIRST even on primary MACs (the Case's advertised primary MAC
        // can lag 1 step behind its internal LTK counter, e.g. MAC=1137 while live LTK=1138).
        val matchedIsPrimary = matchedStep >= 0 && (wallStep == null || kotlin.math.abs(matchedStep - wallStep) <= 48)
        val steps = linkedSetOf<Int>()
        if (learnedStep != null) {
            steps += learnedStep
        }
        if (matchedIsPrimary) {
            steps += matchedStep
        }
        if (learnedStep != null) {
            steps += learnedStep + 1
            steps += (learnedStep - 1).coerceAtLeast(0)
            steps += learnedStep + 2
            steps += (learnedStep - 2).coerceAtLeast(0)
        }
        if (matchedIsPrimary) {
            steps += matchedStep + 1
            steps += (matchedStep - 1).coerceAtLeast(0)
        }
        if (wallStep != null) {
            steps += wallStep
            steps += wallStep + 1
            steps += (wallStep - 1).coerceAtLeast(0)
        }

        val ordered = steps.take(6)
        appendLog("Owner LTK plan: learned=$learnedStep matched=$matchedStep(primary=$matchedIsPrimary) wall=$wallStep queue=$ordered")
        val ltkMap = BeaconRatchet.deriveOwnerLtks(primarySeed, ordered)
        return ordered.mapNotNull { step ->
            val ltk = ltkMap[step] ?: return@mapNotNull null
            val tag = when {
                step == learnedStep -> "learned-step"
                matchedIsPrimary && step == matchedStep -> "mac-step"
                else -> "probe-step"
            }
            DerivedCaseLtk(step, tag, ltk)
        }
    }

    private suspend fun getFreshBeaconTable(forceRefresh: Boolean): FindMyBeaconMatcher.BeaconTargetTable {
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

    @SuppressLint("MissingPermission")
    private fun stopScanOnly() {
        activeScanCallback?.let { cb ->
            runCatching { FindMyScan.detach(cb) }
            activeScanCallback = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun teardownGattOnly() {
        val g = activeGatt
        activeGatt = null
        if (g != null) {
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
    }

    private fun persistPingMeta(ts: Long, ok: Boolean?, trigger: OwnerPingTrigger) {
        prefs().edit()
            .putLong(KEY_LAST_PING_MS, ts)
            .apply { if (ok == null) remove(KEY_LAST_PING_OK) else putBoolean(KEY_LAST_PING_OK, ok) }
            .putString(KEY_LAST_PING_TRIGGER, trigger.name)
            .apply()
    }

    private fun persistBleBattery(reading: CaseBatteryReading) {
        val pct = reading.percent ?: return
        prefs().edit()
            .putInt(KEY_BLE_BAT_PERCENT, pct)
            .putString(KEY_BLE_BAT_CHARGING, reading.chargingStatus.name)
            .putString(KEY_BLE_BAT_SOURCE, reading.source.name)
            .putLong(KEY_BLE_BAT_TS, reading.timestampMs)
            .putString(KEY_BLE_BAT_HEX, reading.rawHex)
            .apply()
    }

    private fun persistAapBattery(reading: CaseBatteryReading) {
        val pct = reading.percent ?: return
        prefs().edit()
            .putInt(KEY_AAP_BAT_PERCENT, pct)
            .putString(KEY_AAP_BAT_CHARGING, reading.chargingStatus.name)
            .putLong(KEY_AAP_BAT_TS, reading.timestampMs)
            .apply()
    }

    private fun persistCoarseBattery(reading: CaseBatteryReading) {
        val tier = reading.coarseLevel ?: return
        prefs().edit()
            .putInt(KEY_COARSE_BAT_ORD, tier.ordinal)
            .putLong(KEY_COARSE_BAT_TS, reading.timestampMs)
            .putString(KEY_COARSE_BAT_HEX, reading.rawHex)
            .apply()
    }

    private fun persistEncKey(encKey: ByteArray) {
        if (encKey.size != 16) return
        val hex = encKey.joinToString("") { "%02x".format(Locale.US, it) }
        val p = prefs()
        if (p.getString(KEY_ENC_KEY_HEX, null) != hex) {
            p.edit().putString(KEY_ENC_KEY_HEX, hex).apply()
        }
    }

    private fun persistLastTargetMac(macUpper: String, nowMs: Long) {
        val clean = macUpper.uppercase(Locale.US).takeIf { it.length == 17 } ?: return
        prefs().edit()
            .putString(KEY_LAST_TARGET_MAC, clean)
            .putLong(KEY_LAST_TARGET_MAC_TS, nowMs)
            .apply()
    }

    private fun loadPersistedLastTargetMac(nowMs: Long): String? {
        val p = prefs()
        val mac = p.getString(KEY_LAST_TARGET_MAC, null) ?: return null
        val ts = p.getLong(KEY_LAST_TARGET_MAC_TS, 0L)
        if (ts <= 0L || (nowMs - ts) > LAST_MAC_DIRECT_TTL_MS) return null
        return mac
    }

    private fun resolveEncKey(): ByteArray? {
        activeAppleDevice()?.state?.value?.magicKeys?.get(MagicKeyType.ENC_KEY)
            ?.takeIf { it.size == 16 }
            ?.let {
                persistEncKey(it)
                return it
            }
        val hex = prefs().getString(KEY_ENC_KEY_HEX, null)?.takeIf { it.length == 32 } ?: return null
        return runCatching {
            ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    private fun activeAppleDevice(): AppleDevice? {
        val list = LibrePodsService.instance?.devices?.value?.values
            ?.filterIsInstance<AppleDevice>()
            ?: return null
        return list.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
            ?: list.firstOrNull()
    }

    private fun isValidCasePlaintext(pt: ByteArray): Boolean {
        if (pt.size != 16) return false
        if (pt[1] != 0x20.toByte() || pt[15] != 0x00.toByte()) return false
        return (3..5).all { idx ->
            val b = pt[idx].toInt() and 0xFF
            b == 0xFF || (b and 0x7F) <= 100
        }
    }

    private fun checkOwnerBridgeArmed(): Boolean {
        if (OwnerConfigStore.isStage2Enabled()) {
            android.util.Log.i(TAG, "Owner bridge active from stage2 flag")
            return true
        }
        // The bridge is provisioned after the iCloud key import. Keep this check
        // device-independent by allowing a rooted device to create the flag on
        // first use, while still requiring the vendor hook preference.
        val rootAvailable = OwnerConfigStore.isRootAvailable()
        if (rootAvailable) {
            // Treat a successful root provisioning as the authoritative bridge
            // result. The Xposed preference is optional on rooted tablets.
            if (OwnerConfigStore.ensureStage2Enabled()) return true
            if (!me.kavishdevar.librepods.utils.XposedState.isVendorIdHookEnabled) {
                me.kavishdevar.librepods.utils.XposedState.setVendorIdHook(true)
            }
        }
        // Some rooted tablets do not expose the Xposed preference provider even
        // though the native Bluetooth hook is already present. Root plus the
        // stage-2 flag is sufficient for the owner bridge in that case.
        if (!me.kavishdevar.librepods.utils.XposedState.isVendorIdHookEnabled && !rootAvailable) return false
        val directStage2 = File(STAGE2_FLAG_PATH).exists()
        val directConf = OwnerConfigStore.read()
        if (directStage2 && directConf != null && directConf.enabled) {
            return directConf.values.containsKey("random_ltk") || directConf.values.containsKey("public_ltk")
        }
        // A fresh device has no LTK slot yet. The first owner session derives
        // and stages it from the imported Find-My material.
        if (directStage2 && rootAvailable) return true
        return runCatching {
            val cmd = "[ -f '$STAGE2_FLAG_PATH' ] && [ -f '${OwnerConfigStore.PATH}' ] && " +
                "grep -q '^enabled=1$' '${OwnerConfigStore.PATH}' && " +
                "if grep -Eq '^(random_ltk|public_ltk)=[0-9a-fA-F]{32}$' '${OwnerConfigStore.PATH}'; then echo ARMED; else echo STAGE2; fi"
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
            proc.waitFor() == 0 && out in setOf("ARMED", "STAGE2")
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
        Log.i(TAG, line)
        _state.value = _state.value.copy(
            debugLogs = (_state.value.debugLogs + "$ts  $line").takeLast(40)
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
