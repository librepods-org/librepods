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
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.core.findmy.FindMyKeyImport
import me.kavishdevar.librepods.debug.FindMyAutoRefresh
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import me.kavishdevar.librepods.utils.OwnerConfigStore
import me.kavishdevar.librepods.utils.XposedState
import org.json.JSONArray
import org.json.JSONObject

data class FindMyAccountSummary(
    val hasBeaconKeys: Boolean,
    val hasAccountToken: Boolean,
    val recordCount: Int,
    val recordNames: List<String>
)

data class BeaconRecoveryResult(
    val savedKeys: Boolean,
    val savedAccount: Boolean,
    val recordCount: Int,
    val verifiedCount: Int,
    val logs: List<String>,
    val error: String? = null
)

/**
 * Central coordinator for iCloud Find My account lifecycle:
 * - Saving recovered BeaconStore keys & iCloud account tokens
 * - Signing out cleanly and forgetting all stored Find My keys, tokens, cached locations,
 *   and ratchet / BLE MAC caches so the user can sign back in to recover their keys anytime.
 *
 * Never logs passwords, 2FA codes, device passcodes, tokens, or raw key material.
 */
object FindMyAccountManager {
    private const val TAG = "FindMyAccountManager"

    fun readSummary(context: Context): FindMyAccountSummary {
        val appCtx = context.applicationContext
        val keysVault = FindMyKeyVault(appCtx)
        val accountVault = FindMyKeyVault.forAccount(appCtx)
        val raw = runCatching { keysVault.load() }.getOrNull()
        val records = if (!raw.isNullOrBlank()) {
            runCatching { FindMyBeaconMatcher.parseBeaconRecords(raw) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        return FindMyAccountSummary(
            hasBeaconKeys = keysVault.exists() && records.isNotEmpty(),
            hasAccountToken = accountVault.exists(),
            recordCount = records.size,
            recordNames = records.map { it.rawName.ifBlank { it.kind.name } }
        )
    }

    /**
     * Saves the iCloud account snapshot (`dsid` + `searchPartyToken`) into the encrypted vault.
     * Returns a short non-sensitive status message for optional debug logging.
     */
    suspend fun saveAccountSnapshot(
        context: Context,
        importer: PythonFindMyCloudImporter
    ): Result<String> = withContext(Dispatchers.IO) {
        val accountVault = FindMyKeyVault.forAccount(context.applicationContext)
        runCatching {
            val snapshot = importer.accountSnapshot()
            val json = JSONObject(snapshot)
            if (!json.optBoolean("ok") || !json.optBoolean("hasToken")) {
                error("No searchPartyToken in account snapshot")
            }
            accountVault.save(snapshot)
            "Saved encrypted account token"
        }
    }

    /**
     * Parses, verifies, and stores recovered BeaconStore records into the encrypted vault,
     * refreshes all Find My subsystems (Nearby, Left Behind, Owner Keep-Alive, Case Sounds,
     * ColorOS native state), and persists the iCloud account snapshot.
     */
    suspend fun saveRecoveredBeacons(
        context: Context,
        importer: PythonFindMyCloudImporter,
        beacons: JSONArray
    ): BeaconRecoveryResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val vault = FindMyKeyVault(appCtx)
        val logs = mutableListOf<String>()

        val document = buildString {
            append("{\"beacons\":[")
            for (index in 0 until beacons.length()) {
                if (index > 0) append(',')
                val record = beacons.optJSONObject(index) ?: continue
                append('{')
                append("\"identifier\":\"").append(record.optString("identifier")).append("\",")
                for (key in listOf(
                    "privateKey", "sharedSecret", "secondarySharedSecret",
                    "secureLocationsSharedSecret", "pairingDate", "alignmentDate"
                )) {
                    val value = record.optString(key)
                    append('"').append(key).append("\":")
                    if (value.isEmpty() || value == "null") append("null")
                    else append('"').append(value).append('"')
                    append(',')
                }
                append("\"name\":\"").append(record.optString("name")).append("\"}")
            }
            append("]}")
        }

        val materials = FindMyKeyImport.parse(document)
        logs += "Parsed ${materials.size} BeaconStore record(s)"

        var verifiedCount = 0
        for (index in 0 until beacons.length()) {
            val record = beacons.optJSONObject(index) ?: continue
            val name = record.optString("name").ifEmpty {
                record.optString("model").ifEmpty { "#$index" }
            }
            val singleDocument = buildString {
                append("{\"beacons\":[{")
                for (key in listOf(
                    "privateKey", "sharedSecret", "secondarySharedSecret",
                    "secureLocationsSharedSecret", "pairingDate", "alignmentDate"
                )) {
                    val value = record.optString(key)
                    append('"').append(key).append("\":")
                    if (value.isEmpty() || value == "null") append("null")
                    else append('"').append(value).append('"')
                    append(',')
                }
                append("\"name\":\"").append(name).append("\"}]}")
            }
            val single = FindMyKeyImport.parse(singleDocument).firstOrNull()
            if (single == null) {
                logs += "  $name: skipped (missing key material)"
                continue
            }
            val encoded = record.optString("publicKey")
            var verified = false
            if (encoded.isNotEmpty()) {
                val raw = Base64.decode(encoded, Base64.DEFAULT)
                if (raw.size >= 29) {
                    verified = BeaconRatchet.matchesPublicKey(single, raw.copyOfRange(1, 29))
                }
            }
            if (verified) verifiedCount++
            val alignment = record.optString("alignmentDate").take(19).ifEmpty { "-" }
            logs += "  $name: publicKeyMatch=${if (verified) "yes" else "no"}, alignment=$alignment"
        }

        var savedKeys = false
        var saveError: String? = null
        runCatching { vault.save(document) }
            .onSuccess {
                savedKeys = true
                logs += "Stored encrypted keys: ${FindMyKeyVault.RELATIVE_PATH}"
            }
            .onFailure {
                saveError = "${it.javaClass.simpleName}: ${it.message}"
                logs += "Failed to store keys: $saveError"
            }

        var savedAccount = false
        saveAccountSnapshot(appCtx, importer)
            .onSuccess {
                savedAccount = true
                logs += "Account snapshot: $it"
            }
            .onFailure {
                logs += "Account snapshot failed: ${it.javaClass.simpleName}"
            }

        if (savedKeys) {
            notifyKeysRecovered(appCtx)
        }

        BeaconRecoveryResult(
            savedKeys = savedKeys,
            savedAccount = savedAccount,
            recordCount = materials.size,
            verifiedCount = verifiedCount,
            logs = logs,
            error = saveError
        )
    }

    /**
     * Notifies all Find My & ColorOS subsystems that fresh BeaconStore keys are now available.
     */
    fun notifyKeysRecovered(context: Context) {
        val appCtx = context.applicationContext
        FindMyAutoRefresh.clearLastResult(appCtx)
        FindMyBeaconMatcher.invalidateCache()
        // Account keys are portable. The Bluetooth bridge flag is device-local,
        // so provision it again after every successful iCloud key import.
        runCatching {
            if (OwnerConfigStore.isRootAvailable() && OwnerConfigStore.ensureStage2Enabled()) {
                XposedState.setVendorIdHook(true)
            }
        }
        runCatching {
            val app = appCtx as? LibrePodsApplication ?: LibrePodsApplication.instance
            app?.leftBehindMonitor?.refreshKeyStatus()
            app?.ownerKeepAliveManager?.refreshPrerequisites()
        }
        runCatching {
            CaseChargingSoundsController.getInstance(appCtx).refreshPrerequisites()
        }
    }

    /**
     * Signs out of iCloud Find My and completely forgets all stored Find My keys,
     * account tokens, cached locations, background refresh state, and derived BLE/LTK caches.
     *
     * Signing back in with Apple Account + 2FA + device passcode will cleanly recover
     * all BeaconStore keys from iCloud Escrow.
     */
    suspend fun signOutAndForgetKeys(context: Context) = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        Log.i(TAG, "Signing out of iCloud Find My and wiping stored keys/caches")

        // 1. Close & discard any active in-memory Python iCloud session
        runCatching {
            PythonFindMyCloudImporter(appCtx).resetSession()
        }.onFailure {
            Log.d(TAG, "Python resetSession skipped/failed: ${it.javaClass.simpleName}")
        }

        // 2. Wipe all three encrypted Find My vaults (BeaconStore keys, iCloud token, cached locations)
        runCatching { FindMyKeyVault(appCtx).clear() }
            .onFailure { Log.w(TAG, "Failed to clear beacons vault", it) }
        runCatching { FindMyKeyVault.forAccount(appCtx).clear() }
            .onFailure { Log.w(TAG, "Failed to clear account vault", it) }
        runCatching { FindMyKeyVault.forLocation(appCtx).clear() }
            .onFailure { Log.w(TAG, "Failed to clear location vault", it) }

        // 3. Cancel & clear background Find My auto-refresh without triggering SettingsSavedToast
        runCatching { FindMyAutoRefresh.clearForSignOut(appCtx) }

        // 4. Clear derived ratchet offsets, learned Case LTK step, and cached Case BLE targets
        FindMyBeaconMatcher.invalidateCache()
        runCatching {
            appCtx.getSharedPreferences("nearby_ratchet_offsets", Context.MODE_PRIVATE)
                .edit().clear().apply()
        }
        runCatching {
            appCtx.getSharedPreferences("case_owner_ltk_sync", Context.MODE_PRIVATE)
                .edit().clear().apply()
        }
        runCatching {
            appCtx.getSharedPreferences("owner_keep_alive_prefs", Context.MODE_PRIVATE)
                .edit()
                .remove("last_target_mac")
                .remove("last_target_mac_ts")
                .remove("last_ping_ms")
                .remove("last_ping_ok")
                .remove("last_ping_trigger")
                .remove("ble_bat_percent")
                .remove("ble_bat_charging")
                .remove("ble_bat_source")
                .remove("ble_bat_ts")
                .remove("ble_bat_hex")
                .remove("coarse_bat_ord")
                .remove("coarse_bat_ts")
                .remove("coarse_bat_hex")
                .apply()
        }

        // 5. Refresh all Find My dependent controllers & monitors
        runCatching {
            val app = appCtx as? LibrePodsApplication ?: LibrePodsApplication.instance
            app?.leftBehindMonitor?.refreshKeyStatus()
            app?.ownerKeepAliveManager?.refreshPrerequisites()
        }
        runCatching {
            CaseChargingSoundsController.getInstance(appCtx).refreshPrerequisites()
        }

        Log.i(TAG, "iCloud Find My sign-out complete; all keys forgotten")
    }
}
