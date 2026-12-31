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
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.findmy.FindMyBeaconMatcher.toHexLower
import me.kavishdevar.librepods.presentation.activities.MainActivity
import me.kavishdevar.librepods.services.LibrePodsService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Kern-Engine für „Notify When Left Behind“ (Benachrichtigung beim Zurücklassen) in der
 * normalen LibrePods-App:
 *
 * 1. Persistenter Last-Seen-Anker (`lastSeenTimestamp`, `lastSeenLocation`, optionales WLAN,
 *    `lastKnownBudState`) bei aktiver Bluetooth/AAP-Verbindung sowie bei Find-My-(`0x12`/`0xFCB2`)
 *    oder Continuity-(`0x07`)-Treffern.
 * 2. Akkuschonender Exit-Trigger über [LocationManager] (kein Google Play Services, kein
 *    Dauer-BLE-Scan) mit 120–150 m Radius um `lastSeenLocation`.
 * 3. Bei Exit-Trigger einmaliger 15-Sekunden-Ratchet-Verifikations-Scan (`SCAN_MODE_LOW_LATENCY`
 *    + `PARTIAL_WAKE_LOCK`), der [FindMyBeaconMatcher] wiederverwendet.
 * 4. Safe-Zone-Prüfung (GPS-Radius + optional WLAN-SSID), High-Priority-Notification mit
 *    Anti-Spam-Flag und Direkt-Aktionen („Auf Karte zeigen“ & „Diesen Ort ignorieren“).
 */
class LeftBehindMonitor(context: Context) {

    companion object {
        private const val TAG = "LeftBehindMonitor"

        const val NOTIFICATION_CHANNEL_ID = "left_behind_alert"
        const val NOTIFICATION_ID = 4107

        const val EXTRA_OPEN_FIND_MY = "librepods_open_find_my"
        const val EXTRA_FOCUS_LAT = "librepods_focus_lat"
        const val EXTRA_FOCUS_LNG = "librepods_focus_lng"
        const val EXTRA_FOCUS_LABEL = "librepods_focus_label"
        const val EXTRA_TRIGGER_FETCH = "librepods_trigger_fetch"

        private const val VERIFY_SCAN_DURATION_MS = 15_000L
        private const val WAKELOCK_TIMEOUT_MS = 22_000L
        private const val ANCHOR_REFRESH_MIN_INTERVAL_MS = 45_000L
        private const val LOCATION_UPDATE_INTERVAL_MS = 15_000L
        private const val LOCATION_MIN_DISTANCE_M = 20f
        private const val FRESH_LOCATION_MAX_AGE_MS = 2 * 60_000L
        private const val EXIT_MAX_ACCURACY_M = 85f
        private const val EXIT_CONFIRM_MIN_GAP_MS = 8_000L
        private const val RECENT_CASE_SIGHTING_GRACE_MS = 90_000L
        private const val UNFILTERED_FALLBACK_AFTER_MS = 5_000L
        /** Time to put the case away before checking whether it can be detected at all. */
        private const val CASE_WATCH_START_DELAY_MS = 60_000L
    }

    private val appContext = context.applicationContext
    private val store = LeftBehindStore(appContext)
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val locationExecutor = Executors.newSingleThreadExecutor()

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<LeftBehindUiState> = _state.asStateFlow()

    @Volatile
    private var isConnectedNow: Boolean = false
    @Volatile
    private var lastAnchorRefreshElapsedMs: Long = 0L
    private val lastVerifiedSightings = ConcurrentHashMap<NearbyTargetKind, Long>()
    @Volatile
    private var exitTriggerArmed: Boolean = false
    @Volatile
    private var consecutiveOutsideCount: Int = 0
    @Volatile
    private var firstOutsideElapsedMs: Long = 0L

    /**
     * Where the case was last confirmed while the buds are in use without it.
     *
     * Only set once a scan has actually picked up the case next to the connected buds. A case that
     * cannot be detected in that state would otherwise look left behind every time.
     */
    @Volatile
    private var caseWatchAnchor: LastSeenAnchor? = null
    private var caseWatchJob: Job? = null
    /** Whether the case held a bud at the last status update of this connection. */
    private var caseHeldBud: Boolean = false
    /** The user already knows the case is missing; do not alert again after the buds disconnect. */
    @Volatile
    private var caseAlertSent: Boolean = false

    private var verifyJob: Job? = null
    private var connectedRefreshJob: Job? = null

    private val exitLocationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            handleExitTriggerLocationUpdate(location)
        }

        @Deprecated("Deprecated in Android API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    init {
        ensureNotificationChannel()
    }

    private fun loadInitialState(): LeftBehindUiState {
        val enabled = store.isEnabled()
        val records = FindMyBeaconMatcher.loadParsedRecords(appContext)
        val hasKeys = records.isNotEmpty()
        val anchor = store.loadAnchor()
        val zones = store.loadSafeZones()
        val notified = store.isNotifiedForCurrentSeparation()
        val matchingZone = findMatchingSafeZone(anchor?.location, anchor?.wifiSsid, zones)
        val status = computeTriggerStatus(
            enabled = enabled,
            hasKeys = hasKeys,
            isConnected = false,
            isScanning = false,
            armed = false,
            notified = notified,
            matchingSafeZone = matchingZone,
            anchor = anchor
        )
        return LeftBehindUiState(
            enabled = enabled,
            hasBeaconKeys = hasKeys,
            availableBeaconKinds = records.map { it.kind }.toSet(),
            exitRadiusMeters = store.getExitRadiusMeters(),
            triggerStatus = status,
            isConnected = false,
            notifiedForCurrentSeparation = notified,
            lastSeenAnchor = anchor,
            targetSightings = store.loadTargetSightings(),
            safeZones = zones,
            matchingSafeZoneName = matchingZone?.name,
            lastScanOutcome = store.loadLastOutcome()
        )
    }

    fun ensureNotificationChannel() {
        val nm = notificationManager ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            appContext.getString(R.string.left_behind_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = appContext.getString(R.string.left_behind_channel_description)
            enableVibration(true)
            setShowBadge(true)
        }
        nm.createNotificationChannel(channel)
    }

    fun refreshKeyStatus() {
        scope.launch(Dispatchers.Default) {
            val records = FindMyBeaconMatcher.loadParsedRecords(appContext)
            val hasKeys = records.isNotEmpty()
            val kinds = records.map { it.kind }.toSet()
            withContext(Dispatchers.Main.immediate) {
                _state.value = _state.value.copy(
                    hasBeaconKeys = hasKeys,
                    availableBeaconKinds = kinds
                )
                recomputeAndSyncTrigger()
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        store.setEnabled(enabled)
        _state.value = _state.value.copy(enabled = enabled)
        if (!enabled) {
            stopCaseWatch()
            disarmExitTrigger()
            verifyJob?.cancel()
            verifyJob = null
            cancelAlertNotification()
        } else {
            refreshKeyStatus()
            if (isConnectedNow) {
                scope.launch { captureAnchorNow(source = "Enabled (connected)", force = true) }
            } else {
                recomputeAndSyncTrigger()
            }
        }
        recomputeStatusOnly()
    }

    fun setExitRadiusMeters(radiusMeters: Float) {
        val clamped = radiusMeters.coerceIn(
            LeftBehindUiState.MIN_EXIT_RADIUS_METERS,
            LeftBehindUiState.MAX_EXIT_RADIUS_METERS
        )
        store.setExitRadiusMeters(clamped)
        _state.value = _state.value.copy(exitRadiusMeters = clamped)
        if (exitTriggerArmed) {
            rearmExitTrigger()
        }
    }

    // ── Service-Lifecycle & Geräte-Events ─────────────────────────────────────────

    /** Wird beim Start von [LibrePodsService] aufgerufen, um persistierten Zustand fortzusetzen. */
    fun onServiceStarted(currentlyConnectedDevice: AppleDevice?) {
        ensureNotificationChannel()
        refreshKeyStatus()
        if (currentlyConnectedDevice != null &&
            currentlyConnectedDevice.connectionState.value == ConnectionState.CONNECTED
        ) {
            onDeviceConnected(currentlyConnectedDevice)
        } else {
            isConnectedNow = false
            recomputeAndSyncTrigger()
        }
    }

    fun onServiceDestroyed() {
        stopCaseWatch()
        disarmExitTrigger()
        connectedRefreshJob?.cancel()
        connectedRefreshJob = null
        verifyJob?.cancel()
        verifyJob = null
    }

    fun onDeviceConnected(device: AppleDevice) {
        isConnectedNow = true
        caseHeldBud = NearbyTargetKind.CASE in presentKinds(device)
        stopCaseWatch()
        disarmExitTrigger()
        verifyJob?.cancel()
        verifyJob = null

        // Anti-Spam-Flag & aktive Warnung zurücksetzen
        if (store.isNotifiedForCurrentSeparation()) {
            store.setNotifiedForCurrentSeparation(false)
        }
        cancelAlertNotification()

        _state.value = _state.value.copy(
            isConnected = true,
            notifiedForCurrentSeparation = false,
            lastDistanceMeters = 0f
        )

        val budState = readBudState(device)
        val deviceName = deviceNameOf(device)
        scope.launch {
            captureAnchorNow(
                source = "Bluetooth connected",
                budStateOverride = budState,
                deviceNameOverride = deviceName,
                sightingKindsOverride = presentKinds(device),
                force = true
            )
            recomputeStatusOnly()
        }
        updateCaseWatch(device)

        // Während aktiver Verbindung Anker sanft mitführen (kein BLE-Scan, nur alle 90s Last-Known-Fix)
        connectedRefreshJob?.cancel()
        connectedRefreshJob = scope.launch {
            while (isActive && isConnectedNow) {
                delay(90_000L)
                if (!isConnectedNow) break
                val active = activeAppleDevice()
                if (active != null && active.connectionState.value == ConnectionState.CONNECTED) {
                    captureAnchorNow(
                        source = "Actively connected",
                        budStateOverride = readBudState(active),
                        deviceNameOverride = deviceNameOf(active),
                        sightingKindsOverride = presentKinds(active),
                        force = false
                    )
                    updateCaseWatch(active)
                }
            }
        }
    }

    fun onBudStateUpdated(device: AppleDevice) {
        if (device.connectionState.value != ConnectionState.CONNECTED) return
        updateCaseWatch(device)
        val present = presentKinds(device)
        // The last bud that just left the case proves the case is here, right now.
        val takenOutOfCase = caseHeldBud && present.isNotEmpty() && NearbyTargetKind.CASE !in present
        if (present.isNotEmpty()) caseHeldBud = NearbyTargetKind.CASE in present
        val newBuds = readBudState(device)
        val prev = _state.value.lastSeenAnchor
        if (prev != null &&
            prev.budState.leftOutOfCase == newBuds.leftOutOfCase &&
            prev.budState.rightOutOfCase == newBuds.rightOutOfCase
        ) {
            return
        }
        val updated = (prev ?: LastSeenAnchor(
            timestampMs = System.currentTimeMillis(),
            location = null,
            wifiSsid = readCurrentWifiSsid(),
            budState = newBuds,
            deviceName = deviceNameOf(device),
            source = "AAP bud status"
        )).copy(
            timestampMs = System.currentTimeMillis(),
            budState = newBuds,
            deviceName = deviceNameOf(device) ?: prev?.deviceName
        )
        persistAnchor(updated)
        val seen = if (takenOutOfCase) present + NearbyTargetKind.CASE else present
        scope.launch {
            val location = fetchBestLocation(allowActiveFix = true) ?: return@launch
            recordTargetSightings(seen, location, System.currentTimeMillis(), "AAP bud status")
        }
    }

    fun onDeviceDisconnected(device: AppleDevice?) {
        // Prüfen, ob noch ein anderes Apple-Gerät verbunden ist
        val stillConnected = LibrePodsService.instance?.devices?.value?.values
            ?.filterIsInstance<AppleDevice>()
            ?.any { it !== device && it.connectionState.value == ConnectionState.CONNECTED } == true
        if (stillConnected) return

        isConnectedNow = false
        stopCaseWatch()
        disarmExitTrigger()
        // A running case check no longer applies and would keep the exit trigger from being armed.
        verifyJob?.cancel()
        verifyJob = null
        connectedRefreshJob?.cancel()
        connectedRefreshJob = null

        _state.value = _state.value.copy(isConnected = false)

        val budState = device
            ?.takeIf { it.state.value.componentState.isNotEmpty() }
            ?.let(::readBudState)
            ?: _state.value.lastSeenAnchor?.budState
            ?: BudPresenceState()
        val devName = device?.let(::deviceNameOf) ?: _state.value.lastSeenAnchor?.deviceName

        scope.launch {
            // Letzten Standort direkt beim Trennen festhalten
            captureAnchorNow(
                source = "Bluetooth disconnected",
                budStateOverride = budState,
                deviceNameOverride = devName,
                sightingKindsOverride = device?.let(::presentKinds).orEmpty(),
                force = true
            )
            recomputeAndSyncTrigger()
        }
    }

    /**
     * Wird von [NearbyFinder] oder Continuity (`0x07`) bei jedem verifizierten BLE-Treffer aufgerufen,
     * um den Last-Seen-Anker aktuell zu halten und das Anti-Spam-Flag zurückzusetzen.
     */
    fun onBleTargetSeen(kind: NearbyTargetKind, sourceLabel: String) {
        val nowElapsed = SystemClock.elapsedRealtime()
        lastVerifiedSightings[kind] = nowElapsed
        if (store.isNotifiedForCurrentSeparation()) {
            store.setNotifiedForCurrentSeparation(false)
            _state.value = _state.value.copy(notifiedForCurrentSeparation = false)
            cancelAlertNotification()
        }
        if (nowElapsed - lastAnchorRefreshElapsedMs < ANCHOR_REFRESH_MIN_INTERVAL_MS) return
        scope.launch {
            captureAnchorNow(
                source = "BLE $sourceLabel (${kind.label})",
                sightingKindsOverride = setOf(kind),
                force = false
            )
            if (!isConnectedNow && _state.value.enabled) {
                recomputeAndSyncTrigger()
            }
        }
    }

    // ── Safe Zones ────────────────────────────────────────────────────────────────

    fun addSafeZone(
        name: String,
        latitude: Double,
        longitude: Double,
        radiusMeters: Float = 150f,
        wifiSsid: String? = null
    ): SafeZone {
        val zone = SafeZone(
            name = name.trim().ifBlank { "Safe Zone" },
            latitude = latitude,
            longitude = longitude,
            radiusMeters = radiusMeters.coerceIn(50f, 1000f),
            wifiSsid = wifiSsid?.trim()?.takeIf { it.isNotBlank() }
        )
        val next = _state.value.safeZones + zone
        store.saveSafeZones(next)
        _state.value = _state.value.copy(safeZones = next)
        recomputeStatusOnly()
        return zone
    }

    suspend fun addCurrentLocationAsSafeZone(
        name: String,
        radiusMeters: Float = 150f,
        includeWifi: Boolean = true
    ): Result<SafeZone> {
        val loc = fetchBestLocation(allowActiveFix = true)
            ?: _state.value.lastSeenAnchor?.location
            ?: return Result.failure(IllegalStateException(appContext.getString(R.string.left_behind_no_current_location)))
        val wifi = if (includeWifi) readCurrentWifiSsid() else null
        val zone = addSafeZone(
            name = name,
            latitude = loc.latitude,
            longitude = loc.longitude,
            radiusMeters = radiusMeters,
            wifiSsid = wifi
        )
        return Result.success(zone)
    }

    /** Wird vom Notification-Button „Diesen Ort ignorieren“ aufgerufen. */
    fun ignoreLastSeenLocationAsSafeZone(
        alertLocation: LastSeenLocation? = null,
        alertWifiSsid: String? = null
    ): SafeZone? {
        val anchor = _state.value.lastSeenAnchor ?: store.loadAnchor()
        // The place from the alert wins: with the buds in use, the anchor has moved on with them.
        val loc = alertLocation ?: anchor?.location ?: return null
        val wifiSsid = if (alertLocation != null) alertWifiSsid else anchor?.wifiSsid
        val existing = findMatchingSafeZone(loc, wifiSsid, _state.value.safeZones)
        cancelAlertNotification()
        if (existing != null) return existing
        val defaultName = buildString {
            append(appContext.getString(R.string.left_behind_ignored_place))
            wifiSsid?.takeIf { it.isNotBlank() }?.let { append(" ($it)") }
        }
        return addSafeZone(
            name = defaultName,
            latitude = loc.latitude,
            longitude = loc.longitude,
            radiusMeters = 150f,
            wifiSsid = wifiSsid
        )
    }

    fun updateSafeZoneRadius(zoneId: String, radiusMeters: Float) {
        val clamped = radiusMeters.coerceIn(50f, 1000f)
        val next = _state.value.safeZones.map {
            if (it.id == zoneId) it.copy(radiusMeters = clamped) else it
        }
        store.saveSafeZones(next)
        _state.value = _state.value.copy(safeZones = next)
        recomputeStatusOnly()
    }

    fun removeSafeZone(zoneId: String) {
        val next = _state.value.safeZones.filterNot { it.id == zoneId }
        store.saveSafeZones(next)
        _state.value = _state.value.copy(safeZones = next)
        recomputeStatusOnly()
    }

    // ── Debug / Test-Simulation ───────────────────────────────────────────────────

    /**
     * Startet sofort den echten 15-Sekunden-Ratchet-Verifikations-Scan am Schreibtisch,
     * wertet Case-/Bud-Treffer, Safe Zones und Benachrichtigung aus.
     */
    fun simulateExitTriggerNow() {
        if (verifyJob?.isActive == true) return
        scope.launch {
            // Falls noch kein Anker vorliegt, aktuellen Standort als Test-Anker sichern
            if (_state.value.lastSeenAnchor?.location == null) {
                captureAnchorNow(source = "Test simulation", force = true)
            }
            runVerificationScan(simulated = true)
        }
    }

    fun resetAntiSpamForTest() {
        store.setNotifiedForCurrentSeparation(false)
        _state.value = _state.value.copy(notifiedForCurrentSeparation = false)
        cancelAlertNotification()
        recomputeStatusOnly()
    }

    // ── Exit-Trigger (LocationManager, ohne Play Services, kein Dauer-BLE-Scan) ──

    private fun recomputeAndSyncTrigger() {
        val st = _state.value
        val shouldArm = st.enabled &&
            st.hasBeaconKeys &&
            (!isConnectedNow || caseWatchAnchor != null) &&
            !st.notifiedForCurrentSeparation &&
            exitAnchor()?.location != null &&
            verifyJob?.isActive != true

        if (shouldArm) {
            if (!exitTriggerArmed) {
                armExitTrigger()
            }
        } else {
            if (exitTriggerArmed) {
                disarmExitTrigger()
            }
        }
        recomputeStatusOnly()
    }

    @SuppressLint("MissingPermission")
    private fun armExitTrigger() {
        val lm = locationManager ?: return
        if (!hasLocationPermission()) {
            Log.w(TAG, "Kann Exit-Trigger nicht aktivieren: Standortberechtigung fehlt")
            _state.value = _state.value.copy(
                triggerDetail = "Location permission missing for exit trigger"
            )
            return
        }
        val anchor = exitAnchor()?.location ?: return

        disarmExitTrigger()

        var registeredAny = false
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                lm.allProviders.contains(LocationManager.FUSED_PROVIDER)
            ) {
                add(LocationManager.FUSED_PROVIDER)
            }
            if (lm.allProviders.contains(LocationManager.NETWORK_PROVIDER)) {
                add(LocationManager.NETWORK_PROVIDER)
            }
            if (lm.allProviders.contains(LocationManager.PASSIVE_PROVIDER)) {
                add(LocationManager.PASSIVE_PROVIDER)
            }
        }

        for (provider in providers) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    provider == LocationManager.FUSED_PROVIDER
                ) {
                    val req = LocationRequest.Builder(LOCATION_UPDATE_INTERVAL_MS)
                        .setQuality(LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
                        .setMinUpdateDistanceMeters(LOCATION_MIN_DISTANCE_M)
                        .build()
                    lm.requestLocationUpdates(provider, req, locationExecutor, exitLocationListener)
                } else {
                    lm.requestLocationUpdates(
                        provider,
                        LOCATION_UPDATE_INTERVAL_MS,
                        LOCATION_MIN_DISTANCE_M,
                        exitLocationListener,
                        Looper.getMainLooper()
                    )
                }
                registeredAny = true
            }.onFailure {
                Log.w(TAG, "LocationManager provider $provider nicht registrierbar: ${it.message}")
            }
        }

        exitTriggerArmed = registeredAny
        val radius = _state.value.exitRadiusMeters.toInt()
        Log.i(
            TAG,
            "Exit-Trigger aktiviert=$registeredAny (Radius ${radius}m um %.5f, %.5f, Provider=$providers)"
                .format(Locale.US, anchor.latitude, anchor.longitude)
        )
        _state.value = _state.value.copy(
            triggerDetail = if (registeredAny) {
                "Active (${radius} m radius around anchor)"
            } else {
                "No active location provider available"
            }
        )
    }

    // ── Case watch: buds in use, case somewhere else ──────────────────────────────

    /** What a verification scan while the buds are connected is meant to find out. */
    private sealed interface CaseCheck {
        /** Can the case be detected at all while the buds are in use? Never alerts. */
        data object Baseline : CaseCheck

        /** The user moved away from [anchor]; is the case still with them? */
        data class LeftBehind(val anchor: LastSeenAnchor) : CaseCheck
    }

    private fun exitAnchor(): LastSeenAnchor? = caseWatchAnchor ?: _state.value.lastSeenAnchor

    private fun canRearmExitTrigger(): Boolean =
        _state.value.enabled && (!isConnectedNow || caseWatchAnchor != null)

    /** Components a connected device proves to be here. The case only counts while it holds a bud. */
    private fun presentKinds(device: AppleDevice): Set<NearbyTargetKind> = buildSet {
        for (kind in listOf(NearbyTargetKind.LEFT_BUD, NearbyTargetKind.RIGHT_BUD)) {
            when (FindMyBeaconMatcher.componentStatusOf(device, kind)) {
                ComponentStatus.IN_CASE -> {
                    add(kind)
                    add(NearbyTargetKind.CASE)
                }
                ComponentStatus.IN_EAR, ComponentStatus.OUT_OF_EAR -> add(kind)
                ComponentStatus.DISCONNECTED, null -> Unit
            }
        }
    }

    /** Starts or stops watching the case, depending on whether the connected buds are away from it. */
    private fun updateCaseWatch(device: AppleDevice) {
        val present = presentKinds(device)
        if (present.isEmpty()) return
        val st = _state.value
        if (NearbyTargetKind.CASE in present || !st.enabled ||
            NearbyTargetKind.CASE !in st.availableBeaconKinds
        ) {
            if (caseWatchJob != null || caseWatchAnchor != null) {
                stopCaseWatch()
                disarmExitTrigger()
            }
            return
        }
        // One attempt per time the buds leave the case, so a case that stays silent costs one scan.
        if (caseWatchJob != null || caseWatchAnchor != null || caseAlertSent) return
        caseWatchJob = scope.launch {
            delay(CASE_WATCH_START_DELAY_MS)
            runVerificationScan(simulated = false, caseCheck = CaseCheck.Baseline)
        }
    }

    private suspend fun startCaseWatchIfDetected(detected: Boolean) {
        if (!detected) {
            Log.i(TAG, "Case not detectable while the buds are in use; not watching it")
            return
        }
        val location = fetchBestLocation(allowActiveFix = true) ?: return
        val now = System.currentTimeMillis()
        val source = "BLE scan (buds in use)"
        recordTargetSightings(setOf(NearbyTargetKind.CASE), location, now, source)
        val last = _state.value.lastSeenAnchor
        caseWatchAnchor = LastSeenAnchor(
            timestampMs = now,
            location = location,
            wifiSsid = readCurrentWifiSsid(),
            budState = last?.budState ?: BudPresenceState(),
            deviceName = last?.deviceName,
            source = source
        )
        rearmExitTrigger()
    }

    private fun stopCaseWatch() {
        caseWatchJob?.cancel()
        caseWatchJob = null
        caseWatchAnchor = null
    }

    private fun rearmExitTrigger() {
        disarmExitTrigger()
        armExitTrigger()
        recomputeStatusOnly()
    }

    private fun disarmExitTrigger() {
        consecutiveOutsideCount = 0
        firstOutsideElapsedMs = 0L
        if (exitTriggerArmed) {
            runCatching { locationManager?.removeUpdates(exitLocationListener) }
            exitTriggerArmed = false
            Log.i(TAG, "Exit-Trigger abgemeldet")
        }
    }

    private fun handleExitTriggerLocationUpdate(location: Location) {
        val caseAnchor = caseWatchAnchor
        if (!exitTriggerArmed || (isConnectedNow && caseAnchor == null) || !_state.value.enabled) return
        val anchor = caseAnchor ?: _state.value.lastSeenAnchor ?: return
        val anchorLoc = anchor.location ?: return
        val radius = _state.value.exitRadiusMeters
        val dist = anchorLoc.distanceToMeters(location.latitude, location.longitude)
        _state.value = _state.value.copy(lastDistanceMeters = dist)

        // 1) Same-WiFi Guard: Solange das Handy noch mit demselben WLAN verbunden ist wie beim Anker,
        //    hat der Nutzer den Ort nicht verlassen (jeder >120 m Sprung ist Indoor-Ortungssprung!).
        val anchorWifi = anchor.wifiSsid
        val currentWifi = readCurrentWifiSsid()
        if (!anchorWifi.isNullOrBlank() && anchorWifi.equals(currentWifi, ignoreCase = true)) {
            if (consecutiveOutsideCount > 0) {
                consecutiveOutsideCount = 0
                firstOutsideElapsedMs = 0L
            }
            if (dist >= radius) {
                Log.d(TAG, "Exit-Jump ignoriert (noch im selben WLAN '$currentWifi', dist=${dist.toInt()}m)")
            }
            return
        }

        // 2) Ungenaue Indoor-/Funkzellen-Fixes strikt verwerfen (> 85 m Genauigkeit)
        val locAcc = if (location.hasAccuracy()) location.accuracy else 25f
        if (locAcc > EXIT_MAX_ACCURACY_M) {
            Log.d(TAG, "Exit-Fix ignoriert (ungenau: acc=${locAcc.toInt()}m, dist=${dist.toInt()}m)")
            return
        }

        // 3) Konservative Untergrenze inkl. Anker- & Fix-Unsicherheit prüfen
        val combinedUncertainty = locAcc + (anchorLoc.accuracyMeters.coerceIn(0f, 80f) * 0.5f)
        val conservativeOutside = dist >= radius && (dist - combinedUncertainty) >= (radius * 0.45f)
        if (!conservativeOutside) {
            if (dist < radius * 0.85f) {
                consecutiveOutsideCount = 0
                firstOutsideElapsedMs = 0L
            }
            return
        }

        // 4) Hysterese: 2 aufeinanderfolgende Bestätigungen (mind. 8 s Abstand), damit ein einzelner
        //    GPS-/Network-Spike niemals einen Fehlalarm auslöst. Ausnahme: sehr präziser Fix (< 25 m)
        //    mit klarer Entfernung (> 2x Radius, z. B. im Auto).
        val nowEl = SystemClock.elapsedRealtime()
        val highConfidenceFarAway = locAcc <= 25f && dist >= radius * 2.0f
        if (!highConfidenceFarAway) {
            if (consecutiveOutsideCount == 0) {
                consecutiveOutsideCount = 1
                firstOutsideElapsedMs = nowEl
                Log.i(
                    TAG,
                    "Exit-Kandidat #1 (dist=${dist.toInt()}m, acc=${locAcc.toInt()}m, radius=${radius.toInt()}m) – warte auf Bestätigung"
                )
                return
            }
            if (nowEl - firstOutsideElapsedMs < EXIT_CONFIRM_MIN_GAP_MS) {
                return
            }
        }

        consecutiveOutsideCount = 0
        firstOutsideElapsedMs = 0L
        Log.i(
            TAG,
            "Exit-Trigger bestätigt! Distanz=${dist.toInt()}m (acc=${locAcc.toInt()}m) >= ${radius.toInt()}m"
        )
        disarmExitTrigger()
        scope.launch {
            runVerificationScan(
                simulated = false,
                triggerLocation = location,
                caseCheck = caseAnchor?.let { CaseCheck.LeftBehind(it) }
            )
        }
    }

    // ── 15-Sekunden-Ratchet-Verifikations-Scan ────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun runVerificationScan(
        simulated: Boolean,
        triggerLocation: Location? = null,
        caseCheck: CaseCheck? = null
    ) {
        verifyJob?.cancel()
        verifyJob = scope.launch {
            val wakeLock = runCatching {
                powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "librepods:LeftBehindScan")
                    ?.apply { setReferenceCounted(false); acquire(WAKELOCK_TIMEOUT_MS) }
            }.getOrNull()

            try {
                // 1) Prüfen, ob BeaconStore-Keys importiert sind (ohne Keys keine Fehlalarme!)
                val table = withContext(Dispatchers.Default) {
                    FindMyBeaconMatcher.loadAndDeriveTable(
                        context = appContext,
                        nowEpochMs = System.currentTimeMillis(),
                        forceFresh = true
                    )
                }

                if (!table.hasKeys) {
                    val outcome = LeftBehindScanOutcome(
                        timestampMs = System.currentTimeMillis(),
                        simulated = simulated,
                        expectedTargets = emptySet(),
                        matchedTargets = emptySet(),
                        missingTargets = emptySet(),
                        matchedDetails = emptyMap(),
                        suppressedBySafeZone = null,
                        alerted = false,
                        summary = "Aborted: no BeaconStore keys imported. Closed cases cannot be detected reliably without keys."
                    )
                    store.saveLastOutcome(outcome)
                    _state.value = _state.value.copy(
                        hasBeaconKeys = false,
                        availableBeaconKinds = emptySet(),
                        isScanningNow = false,
                        scanSecondsRemaining = 0,
                        lastScanOutcome = outcome,
                        triggerDetail = "BeaconStore keys required"
                    )
                    recomputeStatusOnly()
                    return@launch
                }

                // Falls während echter Trennung doch wieder verbunden -> abbrechen
                if (!simulated && isConnectedNow && caseCheck == null) {
                    recomputeStatusOnly()
                    return@launch
                }

                val anchor = _state.value.lastSeenAnchor
                val activeDev = activeAppleDevice()
                val budState = if (
                    activeDev != null &&
                    activeDev.connectionState.value == ConnectionState.CONNECTED &&
                    activeDev.state.value.componentState.isNotEmpty()
                ) {
                    readBudState(activeDev)
                } else {
                    anchor?.budState ?: BudPresenceState()
                }

                // Erwartete Ziele bestimmen:
                // - Das Case wird immer geprüft (sofern Case-Key vorhanden).
                // - Linker/rechter Bud werden NUR dann separat verlangt, wenn sie laut letztem
                //   Bud-Status außerhalb des Cases waren (oder kein Case-Key existiert).
                //   Liegen die Buds im geschlossenen Case, deckt der Case-Treffer sie ab und
                //   verhindert Fehlalarme für schlafende Buds im Case!
                val hasCaseKey = NearbyTargetKind.CASE in table.targetKinds
                val expectedTargets = if (caseCheck != null) setOf(NearbyTargetKind.CASE) else buildSet {
                    if (hasCaseKey || table.targetKinds.isEmpty()) {
                        add(NearbyTargetKind.CASE)
                    }
                    if (budState.leftOutOfCase || (!hasCaseKey && NearbyTargetKind.LEFT_BUD in table.targetKinds)) {
                        add(NearbyTargetKind.LEFT_BUD)
                    }
                    if (budState.rightOutOfCase || (!hasCaseKey && NearbyTargetKind.RIGHT_BUD in table.targetKinds)) {
                        add(NearbyTargetKind.RIGHT_BUD)
                    }
                    if (caseAlertSent && size > 1) remove(NearbyTargetKind.CASE)
                }

                val adapter = bluetoothManager?.adapter
                val scanner = adapter?.bluetoothLeScanner
                if (adapter == null || !adapter.isEnabled || scanner == null || !hasScanPermission()) {
                    val reason = when {
                        !hasScanPermission() -> "BLUETOOTH_SCAN permission missing"
                        adapter == null || !adapter.isEnabled -> "Bluetooth is turned off"
                        else -> "BLE scanner not available"
                    }
                    val outcome = LeftBehindScanOutcome(
                        timestampMs = System.currentTimeMillis(),
                        simulated = simulated,
                        expectedTargets = expectedTargets,
                        matchedTargets = emptySet(),
                        missingTargets = expectedTargets,
                        matchedDetails = emptyMap(),
                        suppressedBySafeZone = null,
                        alerted = false,
                        summary = "Verification scan not possible: $reason"
                    )
                    store.saveLastOutcome(outcome)
                    _state.value = _state.value.copy(
                        isScanningNow = false,
                        scanSecondsRemaining = 0,
                        lastScanOutcome = outcome,
                        triggerDetail = reason
                    )
                    recomputeStatusOnly()
                    return@launch
                }

                _state.value = _state.value.copy(
                    hasBeaconKeys = true,
                    availableBeaconKinds = table.targetKinds,
                    isScanningNow = true,
                    scanSecondsRemaining = (VERIFY_SCAN_DURATION_MS / 1000L).toInt(),
                    triggerStatus = LeftBehindTriggerStatus.VERIFYING_15S,
                    triggerDetail = "15s ratchet scan (${table.byMac.size} target MACs)…"
                )

                val matchedTargets = ConcurrentHashMap.newKeySet<NearbyTargetKind>()
                val matchedDetails = ConcurrentHashMap<NearbyTargetKind, String>()
                val wideChecked = ConcurrentHashMap<String, Boolean>()
                val rpaCache = ConcurrentHashMap<String, Boolean>()
                val totalBlePacketsSeen = java.util.concurrent.atomic.AtomicInteger(0)
                val allFoundSignal = CompletableDeferred<Unit>()

                fun markMatched(kind: NearbyTargetKind, detail: String) {
                    matchedTargets.add(kind)
                    matchedDetails.putIfAbsent(kind, detail)
                    Log.i(TAG, "15s-Scan Treffer: $kind ($detail)")
                    if (expectedTargets.all { it in matchedTargets } && !allFoundSignal.isCompleted) {
                        allFoundSignal.complete(Unit)
                    }
                }

                // Aktive Verbindung oder sehr frische Case-Sichtung (< 90 s via OwnerKeepAlive/BLEManager)
                // zählt im Echtbetrieb als Treffer!
                if (!simulated) {
                    val active = activeAppleDevice()
                    if (caseCheck == null && active != null &&
                        active.connectionState.value == ConnectionState.CONNECTED
                    ) {
                        expectedTargets.forEach { markMatched(it, "Actively connected") }
                    }
                    val kaState = (appContext as? me.kavishdevar.librepods.LibrePodsApplication)
                        ?.ownerKeepAliveManager
                        ?.state
                        ?.value
                    if (kaState != null && NearbyTargetKind.CASE in expectedTargets) {
                        val sightingAgeMs = System.currentTimeMillis() - kaState.lastCaseSightingMs
                        if (kaState.lastCaseSightingMs > 0L && sightingAgeMs in 0L..RECENT_CASE_SIGHTING_GRACE_MS) {
                            markMatched(
                                NearbyTargetKind.CASE,
                                "Recent owner/BLE sighting (${sightingAgeMs / 1000}s ago)"
                            )
                        }
                    }
                }

                val caseAdvListener =
                me.kavishdevar.librepods.core.bluetooth.ble.BLEManager.CaseAdvListener { macUpper, rssi, data ->
                    totalBlePacketsSeen.incrementAndGet()
                    markMatched(NearbyTargetKind.CASE, "BLEManager CaseAdv $macUpper ($rssi dBm)")
                    for ((index, kind) in listOf(4 to NearbyTargetKind.LEFT_BUD, 5 to NearbyTargetKind.RIGHT_BUD)) {
                        val raw = data.getOrNull(index)?.toInt()?.and(255) ?: continue
                        if (raw in 128..228 && kind in expectedTargets) markMatched(kind, "Charging in case")
                    }
                    }
                me.kavishdevar.librepods.core.bluetooth.ble.BLEManager.addCaseAdvListener(caseAdvListener)

            val scanFailed = java.util.concurrent.atomic.AtomicBoolean(false)
            val callback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        totalBlePacketsSeen.incrementAndGet()
                        processVerificationPacket(
                            result = result,
                            table = table,
                            matchedTargets = matchedTargets,
                            wideChecked = wideChecked,
                            rpaCache = rpaCache,
                            onMatch = ::markMatched
                        )
                    }

                    override fun onBatchScanResults(results: MutableList<ScanResult>) {
                        results.forEach { onScanResult(0, it) }
                    }

                    override fun onScanFailed(errorCode: Int) {
                    scanFailed.set(true)
                    Log.w(TAG, "Verification scan unavailable: $errorCode")
                    }
                }


                try {
                    if (!allFoundSignal.isCompleted) {
                    try {
                        FindMyScan.attach(scanner, callback)
                    } catch (e: Exception) {
                        Log.w(TAG, "Skipping inconclusive verification", e)
                        return@launch
                    }
                        Log.i(
                            TAG,
                            "15s-Ratchet-Verifikations-Scan gestartet (simulated=$simulated, expected=$expectedTargets, macs=${table.byMac.size})"
                        )

                        val startElapsed = SystemClock.elapsedRealtime()
                        while (isActive) {
                            val elapsed = SystemClock.elapsedRealtime() - startElapsed
                            val remainingMs = (VERIFY_SCAN_DURATION_MS - elapsed).coerceAtLeast(0L)
                            _state.value = _state.value.copy(
                                scanSecondsRemaining = ((remainingMs + 999L) / 1000L).toInt()
                            )
                            if (remainingMs <= 0L) break
                            // Wenn alle erwarteten Teile gefunden wurden, nach kurzem Feedback sauber beenden
                            if (allFoundSignal.isCompleted && elapsed >= 2_500L) break
                        if (scanFailed.get()) return@launch
                            delay(400L)
                        }
                    }
                } finally {
                    me.kavishdevar.librepods.core.bluetooth.ble.BLEManager.removeCaseAdvListener(caseAdvListener)
                FindMyScan.detach(callback)
                }

            if (scanFailed.get()) return@launch
                if (!simulated) {
                    if (isConnectedNow || !_state.value.enabled ||
                        activeAppleDevice()?.connectionState?.value == ConnectionState.CONNECTED) return@launch
                    val now = SystemClock.elapsedRealtime()
                    for (kind in expectedTargets) {
                        val seen = lastVerifiedSightings[kind] ?: continue
                        if (now - seen in 0L..VERIFY_SCAN_DURATION_MS) markMatched(kind, "Recent verified BLE")
                    }
                    val seenAt = (appContext as? me.kavishdevar.librepods.LibrePodsApplication)
                        ?.ownerKeepAliveManager?.state?.value?.lastCaseSightingMs ?: 0L
                    if (NearbyTargetKind.CASE in expectedTargets &&
                        System.currentTimeMillis() - seenAt in 0L..RECENT_CASE_SIGHTING_GRACE_MS
                    ) markMatched(NearbyTargetKind.CASE, "Recent owner sighting")
                }
                val matchedSet = matchedTargets.toSet()
                val missingSet = expectedTargets - matchedSet
                val detailsSnapshot = matchedDetails.toMap()

                if (caseCheck == CaseCheck.Baseline) {
                    startCaseWatchIfDetected(NearbyTargetKind.CASE in matchedSet)
                    return@launch
                }

                evaluateVerificationResult(
                    simulated = simulated,
                    expectedTargets = expectedTargets,
                    matchedTargets = matchedSet,
                    missingTargets = missingSet,
                    matchedDetails = detailsSnapshot,
                    triggerLocation = triggerLocation,
                    totalBlePacketsSeen = totalBlePacketsSeen.get(),
                    caseAnchor = (caseCheck as? CaseCheck.LeftBehind)?.anchor
                )
            } finally {
                _state.value = _state.value.copy(
                    isScanningNow = false,
                    scanSecondsRemaining = 0
                )
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
                recomputeStatusOnly()
            }
        }
    }

    private fun processVerificationPacket(
        result: ScanResult,
        table: FindMyBeaconMatcher.BeaconTargetTable,
        matchedTargets: MutableSet<NearbyTargetKind>,
        wideChecked: ConcurrentHashMap<String, Boolean>,
        rpaCache: ConcurrentHashMap<String, Boolean>,
        onMatch: (NearbyTargetKind, String) -> Unit
    ) {
        val rssi = result.rssi
        if (rssi == 127 || rssi < -115 || rssi > 20) return
        val record = result.scanRecord ?: return
        val macUpper = result.device?.address?.uppercase() ?: return
        val macBytes = FindMyBeaconMatcher.parseMacBytes(macUpper) ?: return

        val mfg = record.getManufacturerSpecificData(FindMyBeaconMatcher.APPLE_COMPANY_ID)
        val dult = record.getServiceData(FindMyBeaconMatcher.DULT_PARCEL)
        val hasDultUuid = record.serviceUuids?.contains(FindMyBeaconMatcher.DULT_PARCEL) == true

        var matchedFindMy = false

        // 1) Apple Manufacturer Data 0x004C: Find My 0x12 (kurz & lang) + Continuity 0x07
        if (mfg != null && mfg.isNotEmpty()) {
            var offset = 0
            while (offset + 2 <= mfg.size) {
                val type = mfg[offset].toInt() and 0xFF
                val rawLen = mfg[offset + 1].toInt() and 0xFF
                val len = if (type == FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING) rawLen and 0x1F else rawLen
                val payloadStart = offset + 2
                val payloadEnd = payloadStart + len
                if (len <= 0 || payloadEnd > mfg.size) break

                when (type) {
                    FindMyBeaconMatcher.SUBTYPE_OFFLINE_FINDING -> {
                        val payload = mfg.copyOfRange(payloadStart, payloadEnd)
                        val hit = if (len == FindMyBeaconMatcher.OFFLINE_FINDING_LONG_LEN) {
                            val advKey = FindMyBeaconMatcher.reconstructAdvKey(macBytes, payload)
                            table.byAdvKey[advKey.toHexLower()]
                                ?: table.byMac[macUpper]?.minByOrNull { abs(it.delta) }
                        } else if (len >= FindMyBeaconMatcher.OFFLINE_FINDING_SHORT_MIN_LEN) {
                            table.byMac[macUpper]?.minByOrNull { abs(it.delta) }
                        } else null

                        if (hit != null) {
                            matchedFindMy = true
                            FindMyBeaconMatcher.saveLearnedStep(
                                appContext,
                                hit.kind,
                                hit.step,
                                isSecondary = !hit.ratchetLabel.startsWith("primary")
                            )
                            val isSeparated = len == FindMyBeaconMatcher.OFFLINE_FINDING_LONG_LEN
                            if (hit.kind == NearbyTargetKind.CASE) {
                                (appContext as? me.kavishdevar.librepods.LibrePodsApplication)
                                    ?.ownerKeepAliveManager
                                    ?.onCaseFindMyObserved(
                                        macUpper = macUpper,
                                        device = null,
                                        matchedStep = hit.step,
                                        isSeparated = isSeparated,
                                        findMyStatusByte = payload.firstOrNull()?.toInt()?.and(0xFF),
                                        rssi = rssi
                                    )
                            }
                            val tag = if (isSeparated) "0x12 Separated" else "0x12 Nearby"
                            onMatch(hit.kind, "$tag $macUpper ($rssi dBm)")
                        } else {
                            triggerInlineWideSearch(macUpper, rssi, isDult = false, table, matchedTargets, wideChecked, onMatch)
                        }
                    }

                    FindMyBeaconMatcher.SUBTYPE_PROXIMITY_PAIRING -> {
                        val device = activeAppleDevice()
                        if (len >= 17 && mfg[payloadStart] == 0x06.toByte()) {
                            val encKey = device?.state?.value?.magicKeys?.get(MagicKeyType.ENC_KEY)
                                ?: loadPersistedEncKey()
                            if (encKey != null) {
                                val encrypted = mfg.copyOfRange(payloadStart + 1, payloadStart + 17)
                                val pt = FindMyBeaconMatcher.decryptBlock(encrypted, encKey)
                                if (pt != null && FindMyBeaconMatcher.decryptsAsValidCasePacket(encrypted, encKey)) {
                                    (appContext as? me.kavishdevar.librepods.LibrePodsApplication)
                                        ?.ownerKeepAliveManager
                                        ?.onCaseAdvDecrypted(pt, macUpper)
                                    onMatch(NearbyTargetKind.CASE, "Continuity 0x07 Case ($rssi dBm)")
                                }
                            }
                        } else if (device != null && FindMyBeaconMatcher.isVerifiedDeviceRpa(macUpper, device, rpaCache)) {
                            // Verifizierte AirPods-RPA: nur als Bud-Fallback, wenn nicht getrennte Bud-Keys fehlen
                            val outBuds = listOf(NearbyTargetKind.LEFT_BUD, NearbyTargetKind.RIGHT_BUD)
                                .filter { FindMyBeaconMatcher.isBudOutOfCase(FindMyBeaconMatcher.componentStatusOf(device, it)) }
                            if (outBuds.size == 1) {
                                onMatch(outBuds.first(), "Continuity 0x07 RPA ($rssi dBm)")
                            }
                        }
                    }
                }
                offset = payloadEnd
            }
        }

        // 2) Near-Owner DULT (0xFCB2) oder direkte Ratchet-MAC-Übereinstimmung
        if (!matchedFindMy) {
            val hits = table.byMac[macUpper]
            if (!hits.isNullOrEmpty()) {
                val best = hits.minBy { abs(it.delta) }
                FindMyBeaconMatcher.saveLearnedStep(
                    appContext,
                    best.kind,
                    best.step,
                    isSecondary = !best.ratchetLabel.startsWith("primary")
                )
                val tag = if (dult != null || hasDultUuid) "DULT 0xFCB2" else "FindMy 0x12"
                onMatch(best.kind, "$tag $macUpper ($rssi dBm)")
            } else if (dult != null || hasDultUuid) {
                triggerInlineWideSearch(macUpper, rssi, isDult = true, table, matchedTargets, wideChecked, onMatch)
            }
        }
    }

    private fun triggerInlineWideSearch(
        macUpper: String,
        rssi: Int,
        isDult: Boolean,
        table: FindMyBeaconMatcher.BeaconTargetTable,
        matchedTargets: Set<NearbyTargetKind>,
        wideChecked: ConcurrentHashMap<String, Boolean>,
        onMatch: (NearbyTargetKind, String) -> Unit
    ) {
        if (wideChecked.putIfAbsent(macUpper, true) != null) return
        scope.launch(Dispatchers.Default) {
            val res = FindMyBeaconMatcher.wideSearchMac(
                context = appContext,
                records = table.records,
                macUpper = macUpper,
                nowEpochMs = System.currentTimeMillis(),
                alreadyMatchedKinds = matchedTargets
            ) ?: return@launch
            val hit = res.first
            val tag = if (isDult) "DULT 0xFCB2 wide" else "0x12 wide"
            onMatch(hit.kind, "$tag $macUpper ($rssi dBm)")
        }
    }

    private fun loadPersistedEncKey(): ByteArray? {
        val hex = appContext.getSharedPreferences("owner_keep_alive_prefs", Context.MODE_PRIVATE)
            .getString("persisted_enc_key_hex", null)
            ?.takeIf { it.length == 32 }
            ?: return null
        return runCatching {
            ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    private suspend fun evaluateVerificationResult(
        simulated: Boolean,
        expectedTargets: Set<NearbyTargetKind>,
        matchedTargets: Set<NearbyTargetKind>,
        missingTargets: Set<NearbyTargetKind>,
        matchedDetails: Map<NearbyTargetKind, String>,
        triggerLocation: Location?,
        totalBlePacketsSeen: Int,
        caseAnchor: LastSeenAnchor? = null
    ) {
        val now = System.currentTimeMillis()
        val anchor = caseAnchor ?: _state.value.lastSeenAnchor
        // The buds disconnected or went back into the case during the scan: the regular path takes over.
        if (caseAnchor != null && caseWatchAnchor !== caseAnchor) return

        // Für alle im 15s-Scan gefundenen Teile sofort die aktuelle lokale Position als Sichtung speichern
        val currentScanLoc = triggerLocation?.toLastSeenLocation()
            ?: fetchBestLocation(allowActiveFix = false)
            ?: anchor?.location
        if (currentScanLoc != null && matchedTargets.isNotEmpty()) {
            val coveredKinds = buildSet {
                addAll(matchedTargets)
                val buds = anchor?.budState ?: BudPresenceState()
                if (caseAnchor == null && NearbyTargetKind.CASE in matchedTargets) {
                    if (!buds.leftOutOfCase) add(NearbyTargetKind.LEFT_BUD)
                    if (!buds.rightOutOfCase) add(NearbyTargetKind.RIGHT_BUD)
                }
            }
            recordTargetSightings(
                kinds = coveredKinds,
                location = currentScanLoc,
                timestampMs = now,
                source = if (simulated) "BLE scan (local)" else "15s scan (local)"
            )
        }

        // Fall A: Alle erwarteten Teile sind bei mir!
        if (missingTargets.isEmpty()) {
            val newLoc = currentScanLoc
            val updatedAnchor = LastSeenAnchor(
                timestampMs = now,
                location = newLoc,
                wifiSsid = readCurrentWifiSsid() ?: anchor?.wifiSsid,
                budState = anchor?.budState ?: BudPresenceState(),
                deviceName = anchor?.deviceName,
                source = if (simulated) "Test scan confirmed (with you)" else "15s scan confirmed (with you)"
            )
            if (caseAnchor != null) caseWatchAnchor = updatedAnchor else persistAnchor(updatedAnchor)
            store.setNotifiedForCurrentSeparation(false)
            _state.value = _state.value.copy(
                notifiedForCurrentSeparation = false,
                lastDistanceMeters = 0f
            )

            val summary = "All expected parts found (${formatKinds(matchedTargets)}); anchor moved along."
            val outcome = LeftBehindScanOutcome(
                timestampMs = now,
                simulated = simulated,
                expectedTargets = expectedTargets,
                matchedTargets = matchedTargets,
                missingTargets = emptySet(),
                matchedDetails = matchedDetails,
                suppressedBySafeZone = null,
                alerted = false,
                summary = summary
            )
            store.saveLastOutcome(outcome)
            _state.value = _state.value.copy(
                lastScanOutcome = outcome,
                triggerDetail = "Detected with you; new exit trigger set"
            )
            if (canRearmExitTrigger()) {
                rearmExitTrigger()
            }
            Log.i(TAG, summary)
            return
        }

        // Schutz gegen Fehlalarme im Echtbetrieb:
        // 1) Noch im selben WLAN wie beim Anker -> Indoor-GPS-Sprung, kein Verlassen!
        val currentWifi = readCurrentWifiSsid()
        if (!simulated && !anchor?.wifiSsid.isNullOrBlank() &&
            anchor?.wifiSsid.equals(currentWifi, ignoreCase = true)
        ) {
            val summary = "False alarm suppressed: still on the same Wi-Fi \"$currentWifi\" as the anchor."
            val outcome = LeftBehindScanOutcome(
                timestampMs = now,
                simulated = false,
                expectedTargets = expectedTargets,
                matchedTargets = matchedTargets,
                missingTargets = missingTargets,
                matchedDetails = matchedDetails,
                suppressedBySafeZone = "Wi-Fi $currentWifi",
                alerted = false,
                summary = summary
            )
            store.saveLastOutcome(outcome)
            _state.value = _state.value.copy(
                lastScanOutcome = outcome,
                triggerDetail = "On the same Wi-Fi ($currentWifi), no alert"
            )
            if (canRearmExitTrigger()) rearmExitTrigger()
            Log.i(TAG, summary)
            return
        }

        // 2) Wenn der 15s-BLE-Scan im Hintergrund buchstäblich 0 Pakete von irgendeinem Gerät erhielt,
        //    hat Android/ColorOS den Hintergrund-BLE-Scan gedrosselt -> keinen blinden Fehlalarm auslösen!
        if (!simulated && totalBlePacketsSeen == 0) {
            val summary = "Verification skipped: the BLE scan returned 0 packets (background throttling by the system); false alarm prevented."
            val outcome = LeftBehindScanOutcome(
                timestampMs = now,
                simulated = false,
                expectedTargets = expectedTargets,
                matchedTargets = emptySet(),
                missingTargets = missingTargets,
                matchedDetails = emptyMap(),
                suppressedBySafeZone = null,
                alerted = false,
                summary = summary
            )
            store.saveLastOutcome(outcome)
            _state.value = _state.value.copy(
                lastScanOutcome = outcome,
                triggerDetail = "BLE scan throttled (0 packets); re-armed"
            )
            if (canRearmExitTrigger()) rearmExitTrigger()
            Log.w(TAG, summary)
            return
        }

        // Fall B: Mindestens ein erwartetes Teil fehlt (Case oder einzelner Bud)!
        val matchingZone = findMatchingSafeZone(
            anchor?.location,
            anchor?.wifiSsid,
            _state.value.safeZones
        ) ?: findMatchingSafeZone(
            currentScanLoc,
            currentWifi,
            _state.value.safeZones
        )
        if (matchingZone != null) {
            val summary = "Missing: ${formatKinds(missingTargets)}; suppressed by Safe Zone \"${matchingZone.name}\"."
            val outcome = LeftBehindScanOutcome(
                timestampMs = now,
                simulated = simulated,
                expectedTargets = expectedTargets,
                matchedTargets = matchedTargets,
                missingTargets = missingTargets,
                matchedDetails = matchedDetails,
                suppressedBySafeZone = matchingZone.name,
                alerted = false,
                summary = summary
            )
            store.saveLastOutcome(outcome)
            _state.value = _state.value.copy(
                lastScanOutcome = outcome,
                matchingSafeZoneName = matchingZone.name,
                triggerDetail = "Safe Zone \"${matchingZone.name}\" active"
            )
            Log.i(TAG, summary)
            return
        }

        // Keine Safe Zone greift -> Benachrichtigung auslösen (Anti-Spam beachten!)
        val shouldNotify = simulated || !store.isNotifiedForCurrentSeparation()
        if (shouldNotify) {
            val addressLine = anchor?.location?.let { resolveAddressLine(it) }
            if (caseAnchor != null) {
                // Keep the buds covered: only the case is done for this separation.
                stopCaseWatch()
                caseAlertSent = true
            } else if (!simulated) {
                // Location lookup can take several seconds. Recheck before posting.
                if (isConnectedNow || !_state.value.enabled ||
                    activeAppleDevice()?.connectionState?.value == ConnectionState.CONNECTED) return
                if (missingTargets.any { kind ->
                        val seen = lastVerifiedSightings[kind]
                        seen != null && SystemClock.elapsedRealtime() - seen in 0L..VERIFY_SCAN_DURATION_MS
                    }) {
                    rearmExitTrigger()
                    return
                }
                store.setNotifiedForCurrentSeparation(true)
                _state.value = _state.value.copy(notifiedForCurrentSeparation = true)
            }
            postLeftBehindNotification(
                missingTargets = missingTargets,
                anchor = anchor,
                addressLine = addressLine
            )
        }

        val summary = buildString {
            append("Left behind: ${formatKinds(missingTargets)}")
            if (matchedTargets.isNotEmpty()) {
                append(" (found: ${formatKinds(matchedTargets)})")
            }
            if (shouldNotify) append("; alert sent")
        }
        val outcome = LeftBehindScanOutcome(
            timestampMs = now,
            simulated = simulated,
            expectedTargets = expectedTargets,
            matchedTargets = matchedTargets,
            missingTargets = missingTargets,
            matchedDetails = matchedDetails,
            suppressedBySafeZone = null,
            alerted = shouldNotify,
            summary = summary
        )
        store.saveLastOutcome(outcome)
        _state.value = _state.value.copy(
            lastScanOutcome = outcome,
            triggerDetail = "Alert sent for ${formatKinds(missingTargets)}"
        )
        Log.w(TAG, summary)
    }

    // ── High-Priority Notification & Direkt-Aktionen ──────────────────────────────

    @SuppressLint("MissingPermission")
    private fun postLeftBehindNotification(
        missingTargets: Set<NearbyTargetKind>,
        anchor: LastSeenAnchor?,
        addressLine: String?
    ) {
        ensureNotificationChannel()
        if (!hasNotificationPermission()) {
            Log.w(TAG, "POST_NOTIFICATIONS fehlt — kann Warnung nicht anzeigen")
            return
        }
        val nm = notificationManager ?: return

        val whatText = formatKinds(missingTargets)
        val deviceTitle = anchor?.deviceName?.takeIf { it.isNotBlank() } ?: "AirPods"
        val title = appContext.getString(R.string.left_behind_title, whatText)

        val sinceStr = anchor?.timestampMs?.takeIf { it > 0L }?.let {
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it))
        }
        val placeStr = addressLine ?: anchor?.location?.let {
            "%.5f, %.5f".format(Locale.US, it.latitude, it.longitude)
        } ?: appContext.getString(R.string.left_behind_unknown_place)

        val body = if (sinceStr != null) {
            appContext.getString(R.string.left_behind_body_since, deviceTitle, whatText, sinceStr, placeStr)
        } else {
            appContext.getString(R.string.left_behind_body, deviceTitle, whatText, placeStr)
        }

        // Aktion 1: „Auf Karte zeigen“ -> öffnet normale LibrePods Find-My-Karte direkt auf lastSeenLocation
        val mapIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_FIND_MY, true)
            putExtra(EXTRA_TRIGGER_FETCH, true)
            putExtra(EXTRA_FOCUS_LABEL, appContext.getString(R.string.left_behind_last_seen_label, whatText))
            anchor?.location?.let {
                putExtra(EXTRA_FOCUS_LAT, it.latitude)
                putExtra(EXTRA_FOCUS_LNG, it.longitude)
            }
        }
        val mapPendingIntent = PendingIntent.getActivity(
            appContext,
            NOTIFICATION_ID + 1,
            mapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Aktion 2: „Diesen Ort ignorieren“ -> speichert lastSeenLocation direkt als neue Safe Zone
        val ignoreIntent = Intent(appContext, LeftBehindActionReceiver::class.java).apply {
            action = LeftBehindActionReceiver.ACTION_IGNORE_LOCATION
            anchor?.location?.let {
                putExtra(EXTRA_FOCUS_LAT, it.latitude)
                putExtra(EXTRA_FOCUS_LNG, it.longitude)
                putExtra(LeftBehindActionReceiver.EXTRA_WIFI_SSID, anchor.wifiSsid)
            }
        }
        val ignorePendingIntent = PendingIntent.getBroadcast(
            appContext,
            NOTIFICATION_ID + 2,
            ignoreIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(appContext, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_airpods)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(mapPendingIntent)
            .addAction(0, appContext.getString(R.string.left_behind_action_show_on_map), mapPendingIntent)
            .addAction(0, appContext.getString(R.string.left_behind_action_ignore_place), ignorePendingIntent)
            .build()

        runCatching { nm.notify(NOTIFICATION_ID, notification) }
            .onFailure { Log.e(TAG, "Notification konnte nicht angezeigt werden", it) }
    }

    fun cancelAlertNotification() {
        runCatching { notificationManager?.cancel(NOTIFICATION_ID) }
    }

    // ── Standort, WLAN & Hilfsmethoden ────────────────────────────────────────────

    private suspend fun captureAnchorNow(
        source: String,
        budStateOverride: BudPresenceState? = null,
        deviceNameOverride: String? = null,
        sightingKindsOverride: Set<NearbyTargetKind>? = null,
        force: Boolean
    ) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!force && (nowElapsed - lastAnchorRefreshElapsedMs) < ANCHOR_REFRESH_MIN_INTERVAL_MS) {
            return
        }
        lastAnchorRefreshElapsedMs = nowElapsed

        val now = System.currentTimeMillis()
        val prev = _state.value.lastSeenAnchor
        val location = fetchBestLocation(allowActiveFix = force) ?: prev?.location
        val wifi = readCurrentWifiSsid()
        val device = activeAppleDevice()
        val budState = budStateOverride ?: device?.let(::readBudState) ?: prev?.budState ?: BudPresenceState()
        val deviceName = deviceNameOverride ?: device?.let(::deviceNameOf) ?: prev?.deviceName

        val anchor = LastSeenAnchor(
            timestampMs = now,
            location = location,
            wifiSsid = wifi,
            budState = budState,
            deviceName = deviceName,
            source = source
        )
        persistAnchor(anchor)

        if (location != null) {
            // Without proof for a component, keep its previous location instead of guessing.
            val kinds = sightingKindsOverride ?: device?.let(::presentKinds).orEmpty()
            recordTargetSightings(
                kinds = kinds,
                location = location,
                timestampMs = now,
                source = source
            )
        }
    }

    private fun recordTargetSightings(
        kinds: Set<NearbyTargetKind>,
        location: LastSeenLocation,
        timestampMs: Long,
        source: String
    ) {
        if (kinds.isEmpty()) return
        if (NearbyTargetKind.CASE in kinds) caseAlertSent = false
        val next = _state.value.targetSightings.toMutableMap()
        for (kind in kinds) {
            next[kind] = LocalTargetSighting(
                kind = kind,
                timestampMs = timestampMs,
                location = location,
                source = source
            )
        }
        store.saveTargetSightings(next)
        _state.value = _state.value.copy(targetSightings = next)
    }

    private fun persistAnchor(anchor: LastSeenAnchor) {
        store.saveAnchor(anchor)
        val matchingZone = findMatchingSafeZone(anchor.location, anchor.wifiSsid, _state.value.safeZones)
        _state.value = _state.value.copy(
            lastSeenAnchor = anchor,
            matchingSafeZoneName = matchingZone?.name
        )
        recomputeStatusOnly()
    }

    @SuppressLint("MissingPermission")
    private suspend fun fetchBestLocation(allowActiveFix: Boolean): LastSeenLocation? {
        if (!hasLocationPermission()) return null
        val lm = locationManager ?: return null

        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                lm.allProviders.contains(LocationManager.FUSED_PROVIDER)
            ) add(LocationManager.FUSED_PROVIDER)
            if (lm.allProviders.contains(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
            if (lm.allProviders.contains(LocationManager.NETWORK_PROVIDER)) add(LocationManager.NETWORK_PROVIDER)
            if (lm.allProviders.contains(LocationManager.PASSIVE_PROVIDER)) add(LocationManager.PASSIVE_PROVIDER)
        }

        val candidates = providers.mapNotNull { p ->
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()
        }
        val now = System.currentTimeMillis()
        val bestLast = candidates
            .sortedWith(
                compareByDescending<Location> { (now - it.time) < FRESH_LOCATION_MAX_AGE_MS }
                    .thenBy { it.accuracy }
                    .thenByDescending { it.time }
            )
            .firstOrNull()

        val lastIsFresh = bestLast != null && (now - bestLast.time) < FRESH_LOCATION_MAX_AGE_MS && bestLast.accuracy <= 65f
        if (lastIsFresh || !allowActiveFix) {
            return bestLast?.toLastSeenLocation()
        }

        // Einmaligen frischen Fix anfordern (Timeout 4 s)
        val activeProvider = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            else -> null
        } ?: return bestLast?.toLastSeenLocation()

        val fresh = withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine<Location?> { cont ->
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                runCatching {
                    lm.getCurrentLocation(activeProvider, signal, locationExecutor) { loc ->
                        if (cont.isActive) cont.resume(loc)
                    }
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
        return (fresh ?: bestLast)?.toLastSeenLocation()
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun readCurrentWifiSsid(): String? {
        if (!hasFineLocationPermission()) return null
        // 1) Moderne API via ConnectivityManager + NetworkCapabilities
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                val info = caps.transportInfo as? WifiInfo
                val cleaned = cleanWifiSsid(info?.ssid)
                if (cleaned != null) return cleaned
            }
        }
        // 2) Fallback über WifiManager
        return runCatching {
            val wm = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            cleanWifiSsid(wm?.connectionInfo?.ssid)
        }.getOrNull()
    }

    private fun cleanWifiSsid(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim().removePrefix("\"").removeSuffix("\"")
        if (trimmed.isBlank() || trimmed.equals("<unknown ssid>", ignoreCase = true)) return null
        return trimmed
    }

    private suspend fun resolveAddressLine(location: LastSeenLocation): String? =
        lookUpAddress(appContext, location.latitude, location.longitude)

    private fun findMatchingSafeZone(
        location: LastSeenLocation?,
        wifiSsid: String?,
        zones: List<SafeZone>
    ): SafeZone? = zones.firstOrNull { it.matches(location, wifiSsid) }

    private fun recomputeStatusOnly() {
        val st = _state.value
        val matchingZone = findMatchingSafeZone(
            st.lastSeenAnchor?.location,
            st.lastSeenAnchor?.wifiSsid,
            st.safeZones
        )
        val status = computeTriggerStatus(
            enabled = st.enabled,
            hasKeys = st.hasBeaconKeys,
            isConnected = isConnectedNow,
            isScanning = st.isScanningNow,
            armed = exitTriggerArmed,
            notified = st.notifiedForCurrentSeparation,
            matchingSafeZone = matchingZone,
            anchor = st.lastSeenAnchor
        )
        _state.value = st.copy(
            triggerStatus = status,
            matchingSafeZoneName = matchingZone?.name
        )
    }

    private fun computeTriggerStatus(
        enabled: Boolean,
        hasKeys: Boolean,
        isConnected: Boolean,
        isScanning: Boolean,
        armed: Boolean,
        notified: Boolean,
        matchingSafeZone: SafeZone?,
        anchor: LastSeenAnchor?
    ): LeftBehindTriggerStatus = when {
        isScanning -> LeftBehindTriggerStatus.VERIFYING_15S
        !enabled -> LeftBehindTriggerStatus.DISABLED
        !hasKeys -> LeftBehindTriggerStatus.MISSING_KEYS
        isConnected -> LeftBehindTriggerStatus.CONNECTED
        notified -> LeftBehindTriggerStatus.ALERTED
        matchingSafeZone != null && !armed -> LeftBehindTriggerStatus.SUPPRESSED_SAFE_ZONE
        armed -> LeftBehindTriggerStatus.ARMED_EXIT_TRIGGER
        anchor?.location == null -> LeftBehindTriggerStatus.WAITING_FOR_ANCHOR
        else -> LeftBehindTriggerStatus.WAITING_FOR_ANCHOR
    }

    private fun formatKinds(kinds: Set<NearbyTargetKind>): String {
        if (kinds.containsAll(setOf(NearbyTargetKind.CASE, NearbyTargetKind.LEFT_BUD, NearbyTargetKind.RIGHT_BUD))) {
            return appContext.getString(R.string.left_behind_all_parts)
        }
        return kinds.sortedBy { it.ordinal }.joinToString(" & ") {
            when (it) {
                NearbyTargetKind.CASE -> appContext.getString(R.string.left_behind_part_case)
                NearbyTargetKind.LEFT_BUD -> appContext.getString(R.string.left_behind_part_left)
                NearbyTargetKind.RIGHT_BUD -> appContext.getString(R.string.left_behind_part_right)
            }
        }.ifBlank { "AirPods" }
    }

    private fun readBudState(device: AppleDevice): BudPresenceState {
        val left = FindMyBeaconMatcher.isBudOutOfCase(
            FindMyBeaconMatcher.componentStatusOf(device, NearbyTargetKind.LEFT_BUD)
        )
        val right = FindMyBeaconMatcher.isBudOutOfCase(
            FindMyBeaconMatcher.componentStatusOf(device, NearbyTargetKind.RIGHT_BUD)
        )
        return BudPresenceState(
            leftOutOfCase = left,
            rightOutOfCase = right,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    private fun deviceNameOf(device: AppleDevice): String? =
        device.metadata.value.name.takeIf { it.isNotBlank() }
            ?: runCatching { device.bluetoothDevice.alias }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun activeAppleDevice(): AppleDevice? {
        val list = LibrePodsService.instance?.devices?.value?.values
            ?.filterIsInstance<AppleDevice>()
            ?: return null
        return list.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
            ?: list.firstOrNull()
    }

    private fun Location.toLastSeenLocation(): LastSeenLocation = LastSeenLocation(
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = accuracy,
        provider = provider.orEmpty()
    )

    // ── Berechtigungs-Checks ──────────────────────────────────────────────────────

    fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            hasFineLocationPermission()
        }

    fun hasNotificationPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    fun hasFineLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    fun hasLocationPermission(): Boolean =
        hasFineLocationPermission() ||
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

    fun hasBackgroundLocationPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            hasLocationPermission()
        }
}
