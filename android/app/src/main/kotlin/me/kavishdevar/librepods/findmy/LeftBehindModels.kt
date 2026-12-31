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

import android.content.Context
import android.location.Location
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class LastSeenLocation(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val provider: String = ""
) {
    fun distanceToMeters(lat: Double, lng: Double): Float {
        val out = FloatArray(1)
        Location.distanceBetween(latitude, longitude, lat, lng, out)
        return out[0]
    }
}

data class BudPresenceState(
    val leftOutOfCase: Boolean = false,
    val rightOutOfCase: Boolean = false,
    val updatedAtMs: Long = 0L
)

data class LastSeenAnchor(
    val timestampMs: Long,
    val location: LastSeenLocation?,
    val wifiSsid: String?,
    val budState: BudPresenceState,
    val deviceName: String?,
    val source: String
)

data class LocalTargetSighting(
    val kind: NearbyTargetKind,
    val timestampMs: Long,
    val location: LastSeenLocation,
    val source: String
)

data class SafeZone(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val radiusMeters: Float = 150f,
    val wifiSsid: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun matches(location: LastSeenLocation?, currentOrLastWifiSsid: String?): Boolean {
        if (!wifiSsid.isNullOrBlank() &&
            !currentOrLastWifiSsid.isNullOrBlank() &&
            wifiSsid.equals(currentOrLastWifiSsid, ignoreCase = true)
        ) {
            return true
        }
        if (location != null) {
            val dist = location.distanceToMeters(latitude, longitude)
            if (dist <= radiusMeters) return true
        }
        return false
    }
}

enum class LeftBehindTriggerStatus(val label: String) {
    DISABLED("Disabled"),
    MISSING_KEYS("Find My keys missing"),
    CONNECTED("Connected (anchor active)"),
    WAITING_FOR_ANCHOR("Waiting for location anchor"),
    ARMED_EXIT_TRIGGER("Exit trigger armed"),
    VERIFYING_15S("15s verification scan running…"),
    SUPPRESSED_SAFE_ZONE("Inside Safe Zone (muted)"),
    ALERTED("Alert triggered")
}

data class LeftBehindScanOutcome(
    val timestampMs: Long,
    val simulated: Boolean,
    val expectedTargets: Set<NearbyTargetKind>,
    val matchedTargets: Set<NearbyTargetKind>,
    val missingTargets: Set<NearbyTargetKind>,
    val matchedDetails: Map<NearbyTargetKind, String>,
    val suppressedBySafeZone: String?,
    val alerted: Boolean,
    val summary: String
)

data class LeftBehindUiState(
    val enabled: Boolean = false,
    val hasBeaconKeys: Boolean = false,
    val availableBeaconKinds: Set<NearbyTargetKind> = emptySet(),
    val exitRadiusMeters: Float = DEFAULT_EXIT_RADIUS_METERS,
    val triggerStatus: LeftBehindTriggerStatus = LeftBehindTriggerStatus.DISABLED,
    val triggerDetail: String = "",
    val isConnected: Boolean = false,
    val notifiedForCurrentSeparation: Boolean = false,
    val lastSeenAnchor: LastSeenAnchor? = null,
    val targetSightings: Map<NearbyTargetKind, LocalTargetSighting> = emptyMap(),
    val safeZones: List<SafeZone> = emptyList(),
    val matchingSafeZoneName: String? = null,
    val isScanningNow: Boolean = false,
    val scanSecondsRemaining: Int = 0,
    val lastScanOutcome: LeftBehindScanOutcome? = null,
    val lastDistanceMeters: Float? = null
) {
    companion object {
        const val DEFAULT_EXIT_RADIUS_METERS = 135f
        const val MIN_EXIT_RADIUS_METERS = 120f
        const val MAX_EXIT_RADIUS_METERS = 150f
    }
}

/**
 * Persistenter Zustandsspeicher für [LeftBehindMonitor], damit ein Service-Neustart
 * weder den Last-Seen-Anker noch Safe Zones oder das Anti-Spam-Flag verliert.
 */
internal class LeftBehindStore(context: Context) {
    companion object {
        private const val PREFS_NAME = "librepods_left_behind"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_EXIT_RADIUS = "exit_radius_m"
        private const val KEY_NOTIFIED = "notified_current_sep"
        private const val KEY_ANCHOR_JSON = "last_seen_anchor"
        private const val KEY_SIGHTINGS_JSON = "target_sightings"
        private const val KEY_SAFE_ZONES_JSON = "safe_zones"
        private const val KEY_LAST_OUTCOME_JSON = "last_outcome"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getExitRadiusMeters(): Float =
        prefs.getFloat(KEY_EXIT_RADIUS, LeftBehindUiState.DEFAULT_EXIT_RADIUS_METERS)
            .coerceIn(LeftBehindUiState.MIN_EXIT_RADIUS_METERS, LeftBehindUiState.MAX_EXIT_RADIUS_METERS)

    fun setExitRadiusMeters(radiusMeters: Float) {
        prefs.edit().putFloat(KEY_EXIT_RADIUS, radiusMeters).apply()
    }

    fun isNotifiedForCurrentSeparation(): Boolean = prefs.getBoolean(KEY_NOTIFIED, false)

    fun setNotifiedForCurrentSeparation(notified: Boolean) {
        prefs.edit().putBoolean(KEY_NOTIFIED, notified).apply()
    }

    fun loadAnchor(): LastSeenAnchor? {
        val raw = prefs.getString(KEY_ANCHOR_JSON, null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val loc = if (obj.has("lat") && obj.has("lng") && !obj.isNull("lat")) {
                LastSeenLocation(
                    latitude = obj.getDouble("lat"),
                    longitude = obj.getDouble("lng"),
                    accuracyMeters = obj.optDouble("acc", 0.0).toFloat(),
                    provider = obj.optString("provider", "")
                )
            } else null
            LastSeenAnchor(
                timestampMs = obj.optLong("ts", 0L),
                location = loc,
                wifiSsid = obj.optString("wifi", "").takeIf { it.isNotBlank() },
                budState = BudPresenceState(
                    leftOutOfCase = obj.optBoolean("leftOut", false),
                    rightOutOfCase = obj.optBoolean("rightOut", false),
                    updatedAtMs = obj.optLong("budTs", 0L)
                ),
                deviceName = obj.optString("deviceName", "").takeIf { it.isNotBlank() },
                source = obj.optString("source", "")
            )
        }.getOrNull()
    }

    fun saveAnchor(anchor: LastSeenAnchor?) {
        if (anchor == null) {
            prefs.edit().remove(KEY_ANCHOR_JSON).apply()
            return
        }
        val obj = JSONObject().apply {
            put("ts", anchor.timestampMs)
            anchor.location?.let {
                put("lat", it.latitude)
                put("lng", it.longitude)
                put("acc", it.accuracyMeters.toDouble())
                put("provider", it.provider)
            }
            if (!anchor.wifiSsid.isNullOrBlank()) put("wifi", anchor.wifiSsid)
            put("leftOut", anchor.budState.leftOutOfCase)
            put("rightOut", anchor.budState.rightOutOfCase)
            put("budTs", anchor.budState.updatedAtMs)
            if (!anchor.deviceName.isNullOrBlank()) put("deviceName", anchor.deviceName)
            put("source", anchor.source)
        }
        prefs.edit().putString(KEY_ANCHOR_JSON, obj.toString()).apply()
    }

    fun loadTargetSightings(): Map<NearbyTargetKind, LocalTargetSighting> {
        val raw = prefs.getString(KEY_SIGHTINGS_JSON, null) ?: return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            buildMap {
                val it = root.keys()
                while (it.hasNext()) {
                    val key = it.next()
                    val kind = runCatching { NearbyTargetKind.valueOf(key) }.getOrNull() ?: continue
                    val o = root.optJSONObject(key) ?: continue
                    val loc = LastSeenLocation(
                        latitude = o.getDouble("lat"),
                        longitude = o.getDouble("lng"),
                        accuracyMeters = o.optDouble("acc", 0.0).toFloat(),
                        provider = o.optString("provider", "")
                    )
                    put(
                        kind,
                        LocalTargetSighting(
                            kind = kind,
                            timestampMs = o.optLong("ts", 0L),
                            location = loc,
                            source = o.optString("source", "Lokal")
                        )
                    )
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun saveTargetSightings(sightings: Map<NearbyTargetKind, LocalTargetSighting>) {
        val root = JSONObject()
        sightings.forEach { (kind, s) ->
            root.put(
                kind.name,
                JSONObject().apply {
                    put("ts", s.timestampMs)
                    put("lat", s.location.latitude)
                    put("lng", s.location.longitude)
                    put("acc", s.location.accuracyMeters.toDouble())
                    put("provider", s.location.provider)
                    put("source", s.source)
                }
            )
        }
        prefs.edit().putString(KEY_SIGHTINGS_JSON, root.toString()).apply()
    }

    fun loadSafeZones(): List<SafeZone> {
        val raw = prefs.getString(KEY_SAFE_ZONES_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        SafeZone(
                            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                            name = o.optString("name").ifBlank { "Safe Zone" },
                            latitude = o.getDouble("lat"),
                            longitude = o.getDouble("lng"),
                            radiusMeters = o.optDouble("radius", 150.0).toFloat().coerceIn(50f, 1000f),
                            wifiSsid = o.optString("wifi", "").takeIf { it.isNotBlank() },
                            createdAtMs = o.optLong("createdAt", System.currentTimeMillis())
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveSafeZones(zones: List<SafeZone>) {
        val arr = JSONArray()
        for (z in zones) {
            arr.put(
                JSONObject().apply {
                    put("id", z.id)
                    put("name", z.name)
                    put("lat", z.latitude)
                    put("lng", z.longitude)
                    put("radius", z.radiusMeters.toDouble())
                    if (!z.wifiSsid.isNullOrBlank()) put("wifi", z.wifiSsid)
                    put("createdAt", z.createdAtMs)
                }
            )
        }
        prefs.edit().putString(KEY_SAFE_ZONES_JSON, arr.toString()).apply()
    }

    fun loadLastOutcome(): LeftBehindScanOutcome? {
        val raw = prefs.getString(KEY_LAST_OUTCOME_JSON, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            fun parseKinds(key: String): Set<NearbyTargetKind> {
                val arr = o.optJSONArray(key) ?: return emptySet()
                return buildSet {
                    for (i in 0 until arr.length()) {
                        runCatching { NearbyTargetKind.valueOf(arr.getString(i)) }.getOrNull()?.let(::add)
                    }
                }
            }
            val detailsObj = o.optJSONObject("details")
            val details = buildMap {
                if (detailsObj != null) {
                    val it = detailsObj.keys()
                    while (it.hasNext()) {
                        val k = it.next()
                        runCatching { NearbyTargetKind.valueOf(k) }.getOrNull()?.let { kind ->
                            put(kind, detailsObj.optString(k))
                        }
                    }
                }
            }
            LeftBehindScanOutcome(
                timestampMs = o.optLong("ts", 0L),
                simulated = o.optBoolean("sim", false),
                expectedTargets = parseKinds("expected"),
                matchedTargets = parseKinds("matched"),
                missingTargets = parseKinds("missing"),
                matchedDetails = details,
                suppressedBySafeZone = o.optString("safeZone", "").takeIf { it.isNotBlank() },
                alerted = o.optBoolean("alerted", false),
                summary = o.optString("summary", "")
            )
        }.getOrNull()
    }

    fun saveLastOutcome(outcome: LeftBehindScanOutcome?) {
        if (outcome == null) {
            prefs.edit().remove(KEY_LAST_OUTCOME_JSON).apply()
            return
        }
        val detailsObj = JSONObject()
        outcome.matchedDetails.forEach { (k, v) -> detailsObj.put(k.name, v) }
        val o = JSONObject().apply {
            put("ts", outcome.timestampMs)
            put("sim", outcome.simulated)
            put("expected", JSONArray(outcome.expectedTargets.map { it.name }))
            put("matched", JSONArray(outcome.matchedTargets.map { it.name }))
            put("missing", JSONArray(outcome.missingTargets.map { it.name }))
            put("details", detailsObj)
            if (!outcome.suppressedBySafeZone.isNullOrBlank()) put("safeZone", outcome.suppressedBySafeZone)
            put("alerted", outcome.alerted)
            put("summary", outcome.summary)
        }
        prefs.edit().putString(KEY_LAST_OUTCOME_JSON, o.toString()).apply()
    }
}
