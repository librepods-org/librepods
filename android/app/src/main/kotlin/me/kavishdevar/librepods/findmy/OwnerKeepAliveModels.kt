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

import me.kavishdevar.librepods.core.devices.BatteryStatus

enum class OwnerPingTrigger(val label: String) {
    NONE("None"),
    PERIODIC("Periodic"),
    ON_CONNECT("On Connect"),
    ON_DISCONNECT("On Disconnect"),
    REACTIVE_SEPARATED("Reactive (Separated)"),
    MANUAL("Manual")
}

enum class CaseBeaconMode(val label: String) {
    UNKNOWN("Unknown"),
    NEARBY("Nearby"),
    SEPARATED("Separated")
}

enum class CaseBatterySource(val label: String, val shortBadge: String) {
    NONE("None", "–"),
    AAP("AAP", "AAP"),
    BLE_GATT("BLE GATT", "BLE"),
    BLE_CASE_ADV("BLE Case Adv", "BLE"),
    BEACON_0X12("Beacon 0x12", "Beacon 0x12")
}

/**
 * Coarse 2-bit battery level decoded from Apple Find My `0x12` status byte (bits 6–7).
 * Never faked as an exact percentage.
 */
enum class CoarseBatteryLevel(val label: String, val approximateFraction: Float) {
    FULL("Full", 0.90f),
    MEDIUM("Medium", 0.55f),
    LOW("Low", 0.25f),
    CRITICAL("Critical", 0.10f);

    companion object {
        fun fromFindMyStatusByte(statusByte: Int): CoarseBatteryLevel {
            return when ((statusByte ushr 6) and 0x03) {
                0 -> FULL
                1 -> MEDIUM
                2 -> LOW
                else -> CRITICAL
            }
        }
    }
}

data class CaseBatteryReading(
    /** Exact 0–100% when read from AAP, BLE GATT `0x2A19`, or decrypted `0x07/0x06` CaseAdv; null for coarse `0x12`. */
    val percent: Int? = null,
    val chargingStatus: BatteryStatus = BatteryStatus.UNKNOWN,
    /** Non-null when [source] is [CaseBatterySource.BEACON_0X12]. */
    val coarseLevel: CoarseBatteryLevel? = null,
    val source: CaseBatterySource = CaseBatterySource.NONE,
    val timestampMs: Long = 0L,
    val rawHex: String = "–"
) {
    val isExact: Boolean get() = percent != null && percent in 0..100
    val isAvailable: Boolean get() = isExact || coarseLevel != null
}

data class OwnerKeepAliveState(
    val enabled: Boolean = true,
    val intervalMinutes: Int = DEFAULT_INTERVAL_MINUTES,
    val isBusy: Boolean = false,
    val phaseMessage: String? = null,
    val lastError: String? = null,
    val hasBeaconKeys: Boolean = false,
    val ownerBridgeArmed: Boolean = false,
    val bluetoothEnabled: Boolean = true,
    val hasPermissions: Boolean = true,
    val lastPingTimestampMs: Long = 0L,
    val lastPingSuccess: Boolean? = null,
    val lastPingTrigger: OwnerPingTrigger = OwnerPingTrigger.NONE,
    val nextScheduledPingMs: Long = 0L,
    val backoffMultiplier: Int = 1,
    val beaconMode: CaseBeaconMode = CaseBeaconMode.UNKNOWN,
    val lastCaseSightingMs: Long = 0L,
    val lastTargetMac: String? = null,
    /** Best active Case battery considering priority: live AAP -> BLE GATT -> BLE CaseAdv -> Beacon 0x12. */
    val effectiveCaseBattery: CaseBatteryReading = CaseBatteryReading(),
    /** Last persisted BLE-sourced Case battery (BLE GATT or encrypted 0x07/0x06 CaseAdv). */
    val bleCaseBattery: CaseBatteryReading? = null,
    /** Last passive coarse `0x12` status-byte fallback reading. */
    val beaconCoarseBattery: CaseBatteryReading? = null,
    /** Live AAP Case battery when Buds are in Case / connected. */
    val aapCaseBattery: CaseBatteryReading? = null,
    /** True when both Buds are out of the Case or classic BT is disconnected (so BLE fallback is active). */
    val isUsingBleFallback: Boolean = false,
    val lastKeepAliveTxRx: String = "–",
    val gattServiceDump: List<String> = emptyList(),
    val debugLogs: List<String> = emptyList()
) {
    companion object {
        const val DEFAULT_INTERVAL_MINUTES = 10
        val INTERVAL_OPTIONS_MINUTES = listOf(8, 10, 12, 14)
    }
}
