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

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.bluetooth.verifyRPA
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.core.findmy.FindMyKeyImport
import me.kavishdevar.librepods.debug.FindMyKeyVault
import org.json.JSONObject
import java.time.Instant
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Gemeinsame, wiederverwendbare Ratchet- und BLE-Matching-Engine für:
 * - [NearbyFinder] (Live-RSSI-Näherungssuche)
 * - [LeftBehindMonitor] (15-Sekunden-Verifikations-Scan beim Zurücklassen)
 *
 * Vermeidet doppelte Krypto-/Ratchet-Logik und teilt gelernte Ratchet-Offsets
 * sowie den prozessweiten 15-Minuten-Cache zwischen beiden Features.
 */
object FindMyBeaconMatcher {
    private const val TAG = "FindMyBeaconMatcher"

    const val APPLE_COMPANY_ID = 0x004C
    const val SUBTYPE_PROXIMITY_PAIRING = 0x07
    const val SUBTYPE_OFFLINE_FINDING = 0x12
    const val OFFLINE_FINDING_LONG_LEN = 0x19 // 25 Byte (Separated)
    const val OFFLINE_FINDING_SHORT_MIN_LEN = 2 // 0x12 0x02 (Nearby)

    val DULT_PARCEL: ParcelUuid =
        ParcelUuid.fromString("0000fcb2-0000-1000-8000-00805f9b34fb")

    // DULT section 3.9: network ID followed by flags. Bit 0 set means near owner.
    fun isDultNearOwner(data: ByteArray?): Boolean? =
        data?.getOrNull(1)?.let { (it.toInt() and 1) != 0 }

    const val DEFAULT_PRIMARY_HALF_WINDOW = 10
    const val DEFAULT_SECONDARY_HALF_WINDOW = 10
    const val WIDE_PRIMARY_FAST_HALF_WINDOW = 60
    const val WIDE_PRIMARY_HALF_WINDOW = 240
    const val WIDE_SECONDARY_HALF_WINDOW = 30

    private const val OFFSET_PREFS = "nearby_ratchet_offsets"
    private val savedLearnedSteps = ConcurrentHashMap<String, Int>()

    data class ParsedBeaconRecord(
        val kind: NearbyTargetKind,
        val rawName: String,
        val privateKey: ByteArray,
        val primarySecrets: List<Pair<String, ByteArray>>,
        val secondarySecrets: List<Pair<String, ByteArray>>,
        val pairingDateEpochMs: Long?,
        val alignmentDateEpochMs: Long?,
        val lastIndexObserved: Int?
    )

    data class DerivedTarget(
        val kind: NearbyTargetKind,
        val macAddress: String,
        val advKey: ByteArray,
        val ratchetLabel: String,
        val step: Int,
        val delta: Int
    )

    data class BeaconTargetTable(
        val hasKeys: Boolean,
        val records: List<ParsedBeaconRecord>,
        val byMac: Map<String, List<DerivedTarget>>,
        val byAdvKey: Map<String, DerivedTarget>,
        val summary: String,
        val derivedAtEpochMs: Long,
        val fromCache: Boolean
    ) {
        val targetKinds: Set<NearbyTargetKind> get() = records.map { it.kind }.toSet()
    }

    private data class DerivedCache(
        val vaultHash: Int,
        val bucket15m: Long,
        val primaryHalfWindow: Int,
        val secondaryHalfWindow: Int,
        val table: BeaconTargetTable
    )

    @Volatile
    private var cachedTable: DerivedCache? = null

    fun invalidateCache() {
        cachedTable = null
    }

    fun hasBeaconKeys(context: Context): Boolean {
        val raw = runCatching { FindMyKeyVault(context.applicationContext).load() }.getOrNull()
        return !raw.isNullOrBlank() && parseBeaconRecords(raw).isNotEmpty()
    }

    fun loadParsedRecords(context: Context): List<ParsedBeaconRecord> {
        val raw = runCatching { FindMyKeyVault(context.applicationContext).load() }.getOrNull()
            ?: return emptyList()
        return parseBeaconRecords(raw)
    }

    /**
     * Lädt die `BeaconStore`-Keys aus [FindMyKeyVault] und leitet parallel auf mehreren CPU-Kernen
     * die aktuell gültigen rotierenden 28-Byte-P-224-Ziel-MACs (oberste 2 Bits = `0xC0`) ab.
     * Enthält mindestens das vorherige, aktuelle und nächste 15-Minuten-Fenster (`±primaryHalfWindow`),
     * Secondary-Schritte ab 0 sowie gelernte Offsets.
     */
    suspend fun loadAndDeriveTable(
        context: Context,
        nowEpochMs: Long = System.currentTimeMillis(),
        primaryHalfWindow: Int = DEFAULT_PRIMARY_HALF_WINDOW,
        secondaryHalfWindow: Int = DEFAULT_SECONDARY_HALF_WINDOW,
        forceFresh: Boolean = false
    ): BeaconTargetTable {
        val appCtx = context.applicationContext
        val raw = runCatching { FindMyKeyVault(appCtx).load() }.getOrNull()
        if (raw.isNullOrBlank()) {
            return BeaconTargetTable(
                hasKeys = false,
                records = emptyList(),
                byMac = emptyMap(),
                byAdvKey = emptyMap(),
                summary = "none",
                derivedAtEpochMs = nowEpochMs,
                fromCache = false
            )
        }

        val bucket = nowEpochMs / BeaconRatchet.PRIMARY_STEP_MS
        val vaultHash = raw.hashCode()
        val cached = cachedTable
        if (!forceFresh &&
            cached != null &&
            cached.vaultHash == vaultHash &&
            cached.bucket15m == bucket &&
            cached.primaryHalfWindow >= primaryHalfWindow &&
            cached.secondaryHalfWindow >= secondaryHalfWindow
        ) {
            return cached.table.copy(fromCache = true)
        }

        val records = parseBeaconRecords(raw)
        if (records.isEmpty()) {
            return BeaconTargetTable(
                hasKeys = false,
                records = emptyList(),
                byMac = emptyMap(),
                byAdvKey = emptyMap(),
                summary = "none",
                derivedAtEpochMs = nowEpochMs,
                fromCache = false
            )
        }

        val table = deriveTable(
            context = appCtx,
            records = records,
            nowEpochMs = nowEpochMs,
            primaryHalfWindow = primaryHalfWindow,
            secondaryHalfWindow = secondaryHalfWindow
        )
        cachedTable = DerivedCache(
            vaultHash = vaultHash,
            bucket15m = bucket,
            primaryHalfWindow = primaryHalfWindow,
            secondaryHalfWindow = secondaryHalfWindow,
            table = table
        )
        return table
    }

    suspend fun deriveTable(
        context: Context,
        records: List<ParsedBeaconRecord>,
        nowEpochMs: Long = System.currentTimeMillis(),
        primaryHalfWindow: Int = DEFAULT_PRIMARY_HALF_WINDOW,
        secondaryHalfWindow: Int = DEFAULT_SECONDARY_HALF_WINDOW
    ): BeaconTargetTable {
        val appCtx = context.applicationContext
        val t0 = SystemClock.elapsedRealtime()
        val sharedPairing = records.firstNotNullOfOrNull { it.pairingDateEpochMs }

        val perRecordResults = coroutineScope {
            records.map { rec ->
                async(Dispatchers.Default) {
                    val localMac = HashMap<String, MutableList<DerivedTarget>>()
                    val localAdvKey = HashMap<String, DerivedTarget>()

                    val centersPrimary = candidatePrimarySteps(appCtx, rec, sharedPairing, nowEpochMs)
                    val centersSecondary = candidateSecondaryDays(appCtx, rec, sharedPairing, nowEpochMs)
                    val summaryPart =
                        "${rec.kind.label}(${rec.rawName}:p=${centersPrimary.joinToString("/")},s=${centersSecondary.joinToString("/")})"

                    // 1) Primary 15-Minuten-Fenster (immer mind. vorheriges, aktuelles, nächstes Fenster)
                    val safePrimaryHalf = maxOf(primaryHalfWindow, 2)
                    for ((label, secret) in rec.primarySecrets) {
                        val mat = BeaconKeyMaterial(rec.privateKey, secret)
                        val ranges = mergeRanges(
                            centersPrimary.map { c ->
                                (c - safePrimaryHalf).coerceAtLeast(0)..(c + safePrimaryHalf)
                            }
                        )
                        val refCenter = centersPrimary.firstOrNull() ?: 0
                        for (range in ranges) {
                            val keys = runCatching {
                                BeaconRatchet.deriveRange(mat, range.first, range.last)
                            }.getOrDefault(emptyList())
                            for (dk in keys) {
                                val mac = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(dk.advKey))
                                val dt = DerivedTarget(
                                    kind = rec.kind,
                                    macAddress = mac,
                                    advKey = dk.advKey,
                                    ratchetLabel = label,
                                    step = dk.index,
                                    delta = dk.index - refCenter
                                )
                                localMac.getOrPut(mac) { mutableListOf() }.add(dt)
                                localAdvKey[dk.advKey.toHexLower()] = dt
                            }
                        }
                    }

                    // 2) Secondary-Fenster (AirPods Left/Right 27-Byte 0xFCB2 über secondarySharedSecret)
                    for ((label, secSecret) in rec.secondarySecrets) {
                        val mat = BeaconKeyMaterial(rec.privateKey, secSecret, secSecret)
                        val rawRanges = mutableListOf<IntRange>()
                        val maxDay = centersSecondary.maxOrNull() ?: 0
                        if (maxDay <= 90) {
                            rawRanges += 0..minOf(maxDay + 7, 45)
                        } else {
                            rawRanges += 0..20
                        }
                        for (d in centersSecondary) {
                            rawRanges += (d - secondaryHalfWindow).coerceAtLeast(0)..(d + secondaryHalfWindow)
                        }
                        val ranges = mergeRanges(rawRanges)
                        val refDay = centersSecondary.firstOrNull() ?: 0
                        for (range in ranges) {
                            val keys = runCatching {
                                BeaconRatchet.deriveRange(mat, range.first, range.last)
                            }.getOrDefault(emptyList())
                            for (dk in keys) {
                                val mac = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(dk.advKey))
                                val dt = DerivedTarget(
                                    kind = rec.kind,
                                    macAddress = mac,
                                    advKey = dk.advKey,
                                    ratchetLabel = label,
                                    step = dk.index,
                                    delta = dk.index - refDay
                                )
                                localMac.getOrPut(mac) { mutableListOf() }.add(dt)
                                localAdvKey[dk.advKey.toHexLower()] = dt
                            }
                        }
                    }

                    Triple(summaryPart, localMac, localAdvKey)
                }
            }.awaitAll()
        }

        val nextByMac = HashMap<String, MutableList<DerivedTarget>>()
        val nextByAdvKey = HashMap<String, DerivedTarget>()
        val summaryParts = mutableListOf<String>()

        for ((summaryPart, localMac, localAdvKey) in perRecordResults) {
            summaryParts += summaryPart
            for ((mac, list) in localMac) {
                nextByMac.getOrPut(mac) { mutableListOf() }.addAll(list)
            }
            nextByAdvKey.putAll(localAdvKey)
        }

        val dtMs = SystemClock.elapsedRealtime() - t0
        val summary = summaryParts.joinToString(", ")
        Log.i(TAG, "Derived ${records.size} records -> ${nextByMac.size} MACs in ${dtMs} ms [$summary]")

        return BeaconTargetTable(
            hasKeys = records.isNotEmpty(),
            records = records,
            byMac = nextByMac,
            byAdvKey = nextByAdvKey,
            summary = summary,
            derivedAtEpochMs = nowEpochMs,
            fromCache = false
        )
    }

    /**
     * Single-lane dispatcher for expensive wide P-224 ratchet searches so crowded rooms with
     * dozens of nearby Apple devices can NEVER saturate `Dispatchers.Default` or starve
     * `loadAndDeriveTable` / `deriveRotatingCaseLtkCandidates` / GATT connect flows.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val wideSearchDispatcher = Dispatchers.Default.limitedParallelism(1)

    /**
     * Gestaffelte Nachsuche für unerwartete 0xFCB2-/0x12-MACs:
     * 1) Secondary-Secrets (0..60 + ±30) — ~30 ms
     * 2) Primary-Secrets ±60 (~150 ms)
     * 3) Primary-Secrets ±240
     */
    fun wideSearchMac(
        context: Context,
        records: List<ParsedBeaconRecord>,
        macUpper: String,
        nowEpochMs: Long = System.currentTimeMillis(),
        alreadyMatchedKinds: Set<NearbyTargetKind> = emptySet(),
        shouldAbort: () -> Boolean = { false }
    ): Pair<DerivedTarget, List<DerivedTarget>>? {
        if (records.isEmpty() || shouldAbort()) return null
        val appCtx = context.applicationContext
        val sharedPairing = records.firstNotNullOfOrNull { it.pairingDateEpochMs }
        val prioritized = records.sortedBy { if (it.kind in alreadyMatchedKinds) 1 else 0 }

        // Stufe 1: Secondary zuerst (extrem schnell)
        for (rec in prioritized) {
            if (shouldAbort()) return null
            val sCenters = candidateSecondaryDays(appCtx, rec, sharedPairing, nowEpochMs)
            val maxDay = sCenters.maxOrNull() ?: 0
            for ((label, secSecret) in rec.secondarySecrets) {
                if (shouldAbort()) return null
                val mat = BeaconKeyMaterial(rec.privateKey, secSecret, secSecret)
                val rawRanges = mutableListOf<IntRange>(0..maxOf(maxDay + 14, 60))
                for (d in sCenters) {
                    rawRanges += (d - WIDE_SECONDARY_HALF_WINDOW).coerceAtLeast(0)..(d + WIDE_SECONDARY_HALF_WINDOW)
                }
                val ranges = mergeRanges(rawRanges)
                val ref = sCenters.firstOrNull() ?: 0
                for (range in ranges) {
                    if (shouldAbort()) return null
                    val keys = runCatching {
                        BeaconRatchet.deriveRange(mat, range.first, range.last)
                    }.getOrDefault(emptyList())
                    for (dk in keys) {
                        val mac = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(dk.advKey))
                        if (mac == macUpper) {
                            val hit = DerivedTarget(rec.kind, mac, dk.advKey, "$label(wide)", dk.index, dk.index - ref)
                            saveLearnedStep(appCtx, rec.kind, dk.index, isSecondary = true)
                            invalidateCache()
                            val neighbors = keys.filter { abs(it.index - dk.index) <= 5 }.map { k2 ->
                                val m2 = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(k2.advKey))
                                DerivedTarget(rec.kind, m2, k2.advKey, "$label(wide)", k2.index, k2.index - ref)
                            }
                            return hit to neighbors
                        }
                    }
                }
            }
        }

        // Stufe 2 & 3: Primary gestaffelt
        for (halfWin in intArrayOf(WIDE_PRIMARY_FAST_HALF_WINDOW, WIDE_PRIMARY_HALF_WINDOW)) {
            for (rec in prioritized) {
                if (shouldAbort()) return null
                val pCenters = candidatePrimarySteps(appCtx, rec, sharedPairing, nowEpochMs)
                for ((label, secret) in rec.primarySecrets) {
                    if (shouldAbort()) return null
                    val mat = BeaconKeyMaterial(rec.privateKey, secret)
                    val ranges = mergeRanges(
                        pCenters.map { c ->
                            (c - halfWin).coerceAtLeast(0)..(c + halfWin)
                        }
                    )
                    val ref = pCenters.firstOrNull() ?: 0
                    for (range in ranges) {
                        if (shouldAbort()) return null
                        val keys = runCatching {
                            BeaconRatchet.deriveRange(mat, range.first, range.last)
                        }.getOrDefault(emptyList())
                        for (dk in keys) {
                            val mac = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(dk.advKey))
                            if (mac == macUpper) {
                                val hit = DerivedTarget(rec.kind, mac, dk.advKey, "$label(wide)", dk.index, dk.index - ref)
                                saveLearnedStep(appCtx, rec.kind, dk.index, isSecondary = false)
                                invalidateCache()
                                val neighbors = keys.filter { abs(it.index - dk.index) <= 8 }.map { k2 ->
                                    val m2 = BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(k2.advKey))
                                    DerivedTarget(rec.kind, m2, k2.advKey, "$label(wide)", k2.index, k2.index - ref)
                                }
                                return hit to neighbors
                            }
                        }
                    }
                }
            }
        }

        return null
    }

    fun saveLearnedStep(context: Context, kind: NearbyTargetKind, step: Int, isSecondary: Boolean = false) {
        if (step < 0) return
        val key = if (isSecondary) "sec_${kind.name}" else "pri_${kind.name}"
        if (savedLearnedSteps.put(key, step) == step) return
        val prefix = if (isSecondary) "sec_" else ""
        context.applicationContext
            .getSharedPreferences(OFFSET_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt("${prefix}step_${kind.name}", step)
            .putLong("${prefix}time_${kind.name}", System.currentTimeMillis())
            .apply()
    }

    fun loadLearnedPrimaryCenter(context: Context, kind: NearbyTargetKind, nowEpochMs: Long): Int? {
        val prefs = context.applicationContext.getSharedPreferences(OFFSET_PREFS, Context.MODE_PRIVATE)
        val savedStep = prefs.getInt("step_${kind.name}", -1)
        val savedTime = prefs.getLong("time_${kind.name}", 0L)
        if (savedStep <= 0 || savedTime <= 0L) return null
        val ageMs = nowEpochMs - savedTime
        if (ageMs < -60_000L || ageMs > 14L * 86_400_000L) return null
        val elapsedSteps = (ageMs / BeaconRatchet.PRIMARY_STEP_MS).toInt()
        return (savedStep + elapsedSteps).coerceAtLeast(0)
    }

    fun loadLearnedSecondaryCenter(context: Context, kind: NearbyTargetKind, nowEpochMs: Long): Int? {
        val prefs = context.applicationContext.getSharedPreferences(OFFSET_PREFS, Context.MODE_PRIVATE)
        val savedStep = prefs.getInt("sec_step_${kind.name}", -1)
        val savedTime = prefs.getLong("sec_time_${kind.name}", 0L)
        if (savedStep < 0 || savedTime <= 0L) return null
        val ageMs = nowEpochMs - savedTime
        if (ageMs < -60_000L || ageMs > 60L * 86_400_000L) return null
        return savedStep
    }

    fun candidatePrimarySteps(
        context: Context,
        rec: ParsedBeaconRecord,
        sharedPairing: Long?,
        nowEpochMs: Long
    ): List<Int> {
        val centers = linkedSetOf<Int>()
        loadLearnedPrimaryCenter(context, rec.kind, nowEpochMs)?.let { centers += it }
        val pairing = rec.pairingDateEpochMs ?: sharedPairing
        if (pairing != null) {
            centers += ((nowEpochMs - pairing) / BeaconRatchet.PRIMARY_STEP_MS).toInt().coerceAtLeast(0)
        }
        val align = rec.alignmentDateEpochMs
        if (align != null) {
            val deltaSteps = ((nowEpochMs - align) / BeaconRatchet.PRIMARY_STEP_MS).toInt().coerceAtLeast(0)
            if (rec.lastIndexObserved != null) {
                centers += (rec.lastIndexObserved + deltaSteps).coerceAtLeast(0)
            }
            centers += deltaSteps
        }
        if (centers.isEmpty()) centers += 0
        return centers.toList()
    }

    fun candidateSecondaryDays(
        context: Context,
        rec: ParsedBeaconRecord,
        sharedPairing: Long?,
        nowEpochMs: Long
    ): List<Int> {
        val centers = linkedSetOf<Int>()
        loadLearnedSecondaryCenter(context, rec.kind, nowEpochMs)?.let { centers += it }
        val pairing = rec.pairingDateEpochMs ?: sharedPairing
        if (pairing != null) {
            centers += ((nowEpochMs - pairing) / BeaconRatchet.SECONDARY_STEP_MS).toInt().coerceAtLeast(0)
        }
        val align = rec.alignmentDateEpochMs
        if (align != null) {
            centers += ((nowEpochMs - align) / BeaconRatchet.SECONDARY_STEP_MS).toInt().coerceAtLeast(0)
        }
        if (centers.isEmpty()) centers += 0
        return centers.toList()
    }

    /** Explizite 1-Byte-Wildcard-Filter (Qualcomm/APCF-kompatibel) für 0x004C & 0xFCB2. */
    fun buildScanFilters(): List<ScanFilter> = buildCaseAndFindMyScanFilters()

    /**
     * Crowd-hardened Qualcomm/APCF hardware scan filters for AirPods Find My (`0x12`),
     * DULT (`0xFCB2`), and AirPods Continuity (`0x07`), plus optional explicit MAC filters
     * for already-known Case/Bud addresses.
     *
     * Unlike a blanket `0x004C [0x00]/[0x00]` wildcard, this filters out >90% of unrelated
     * nearby iPhone/iPad Continuity spam (`0x10` NearbyInfo, `0x0C` Handoff, `0x09` AirPlay,
     * `0x05` AirDrop) directly inside the Bluetooth controller chip so our Case beacon is
     * never dropped in crowded environments.
     */
    fun buildCaseAndFindMyScanFilters(
        knownMacs: Collection<String> = emptyList(),
        includeProximity0x07: Boolean = true
    ): List<ScanFilter> = buildList {
        // 1) Explicit known Case/Bud MACs first (always pass hardware filter regardless of TLV order!)
        knownMacs
            .map { it.uppercase(Locale.US) }
            .filter { it.length == 17 }
            .distinct()
            .take(4)
            .forEach { mac ->
                runCatching {
                    add(ScanFilter.Builder().setDeviceAddress(mac).build())
                }
            }
        // 2) DULT / Near-Owner 0xFCB2 (Service Data 1-byte wildcard + Service UUID)
        add(
            ScanFilter.Builder()
                .setServiceData(DULT_PARCEL, byteArrayOf(0x00), byteArrayOf(0x00))
                .build()
        )
        add(
            ScanFilter.Builder()
                .setServiceUuid(DULT_PARCEL)
                .build()
        )
        // 3) Apple Find My Offline Finding (0x004C, TLV type 0x12)
        add(
            ScanFilter.Builder()
                .setManufacturerData(
                    APPLE_COMPANY_ID,
                    byteArrayOf(SUBTYPE_OFFLINE_FINDING.toByte()),
                    byteArrayOf(0xFF.toByte())
                )
                .build()
        )
        // 4) Apple AirPods Proximity Pairing / encrypted CaseAdv (0x004C, TLV type 0x07)
        if (includeProximity0x07) {
            add(
                ScanFilter.Builder()
                    .setManufacturerData(
                        APPLE_COMPANY_ID,
                        byteArrayOf(SUBTYPE_PROXIMITY_PAIRING.toByte()),
                        byteArrayOf(0xFF.toByte())
                    )
                    .build()
            )
        }
    }

    /**
     * Compact 3-slot hardware filter list for live NearbyFinder scanning.
     * Avoids redundant ServiceUuid / DeviceAddress entries so Qualcomm APCF filter tables
     * do not overflow (`availableSpace=0`) when GMS / ColorOS scanners are also active.
     */
    fun buildNearbyScanFilters(): List<ScanFilter> = listOf(
        ScanFilter.Builder()
            .setServiceData(DULT_PARCEL, byteArrayOf(0x00), byteArrayOf(0x00))
            .build(),
        ScanFilter.Builder()
            .setManufacturerData(
                APPLE_COMPANY_ID,
                byteArrayOf(SUBTYPE_OFFLINE_FINDING.toByte()),
                byteArrayOf(0xFF.toByte())
            )
            .build(),
        ScanFilter.Builder()
            .setManufacturerData(
                APPLE_COMPANY_ID,
                byteArrayOf(SUBTYPE_PROXIMITY_PAIRING.toByte()),
                byteArrayOf(0xFF.toByte())
            )
            .build()
    )

    /**
     * Returns an ordered, deduplicated list of the Case's most likely current BLE random static
     * MAC addresses:
     * 1) Persisted `last_target_mac` (valid up to 24h for secondary 0xFCB2 MAC)
     * 2) Current 24h secondary (`0xFCB2`) Case MAC
     * 3) Current 15m primary (`0x12`) Case MAC
     *
     * Used both to populate hardware MAC `ScanFilter`s (crowd immunity) and as a direct
     * `connectGatt(TRANSPORT_LE)` fallback when crowded RF drops BLE scan packets.
     */
    fun buildKnownCaseMacs(
        context: Context,
        table: BeaconTargetTable?,
        nowMs: Long = System.currentTimeMillis()
    ): List<String> {
        val out = linkedSetOf<String>()
        val appCtx = context.applicationContext

        // 1) Shared persisted last verified Case MAC (written by OwnerKeepAlive / CaseChargingSounds)
        runCatching {
            val p = appCtx.getSharedPreferences("owner_keep_alive_prefs", Context.MODE_PRIVATE)
            val mac = p.getString("last_target_mac", null)?.uppercase(Locale.US)
            val ts = p.getLong("last_target_mac_ts", 0L)
            if (!mac.isNullOrBlank() && mac.length == 17 && ts > 0L && (nowMs - ts) <= 24 * 60 * 60_000L) {
                out += mac
            }
        }

        val caseRec = table?.records?.firstOrNull { it.kind == NearbyTargetKind.CASE } ?: return out.toList()
        val sharedPairing = table.records.firstNotNullOfOrNull { it.pairingDateEpochMs }

        // 2) Current secondary 24h Case MAC (0xFCB2)
        val secCenters = candidateSecondaryDays(appCtx, caseRec, sharedPairing, nowMs)
        val secSeed = caseRec.secondarySecrets.firstOrNull()?.second
        if (secSeed != null && secCenters.isNotEmpty()) {
            val secMat = BeaconKeyMaterial(caseRec.privateKey, secSeed, secSeed)
            val secStep = secCenters.first()
            val secDk = runCatching { BeaconRatchet.deriveRange(secMat, secStep, secStep).firstOrNull() }.getOrNull()
            if (secDk != null) {
                out += BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(secDk.advKey))
            }
        }

        // 3) Current primary 15m Case MAC (0x12)
        val priSeed = caseRec.primarySecrets.firstOrNull()?.second
        if (priSeed != null) {
            val priCenters = candidatePrimarySteps(appCtx, caseRec, sharedPairing, nowMs)
            val priMat = BeaconKeyMaterial(caseRec.privateKey, priSeed)
            val priStep = priCenters.firstOrNull()
            if (priStep != null) {
                val priDk = runCatching { BeaconRatchet.deriveRange(priMat, priStep, priStep).firstOrNull() }.getOrNull()
                if (priDk != null) {
                    out += BeaconRatchet.formatBleMac(BeaconRatchet.expectedBleMac(priDk.advKey))
                }
            }
        }

        return out.toList()
    }

    /** Legacy 1M `SCAN_MODE_LOW_LATENCY` für 100 % Duty-Cycle auf Kanälen 37/38/39. */
    fun buildLowLatencyScanSettings(): ScanSettings {
        val builder = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
            .setReportDelay(0L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setLegacy(true)
            builder.setPhy(BluetoothDevice.PHY_LE_1M)
        }
        return builder.build()
    }

    fun parseBeaconRecords(payload: String): List<ParsedBeaconRecord> {
        val jsonOut = parseBeaconRecordsFromJson(payload)
        if (jsonOut.isNotEmpty()) return jsonOut

        val fallback = FindMyKeyImport.parse(payload)
        val used = mutableSetOf<NearbyTargetKind>()
        return fallback.mapIndexedNotNull { idx, mat ->
            val name = mat.name ?: mat.label ?: mat.model ?: "#$idx"
            if (name.equals("iPhone", ignoreCase = true)) return@mapIndexedNotNull null
            val kind = classifyKind(name, mat.productId, null, used)
            used += kind
            val sec = buildList {
                mat.secondarySharedSecret?.let { add("secondary" to it) }
            }
            ParsedBeaconRecord(
                kind = kind,
                rawName = name,
                privateKey = mat.privateKey,
                primarySecrets = listOf("primary" to mat.sharedSecret),
                secondarySecrets = sec,
                pairingDateEpochMs = mat.pairingDateEpochMs,
                alignmentDateEpochMs = mat.alignmentDateEpochMs,
                lastIndexObserved = null
            )
        }
    }

    private fun parseBeaconRecordsFromJson(payload: String): List<ParsedBeaconRecord> {
        return runCatching {
            val root = JSONObject(payload)
            val arr = root.optJSONArray("beacons") ?: return emptyList()
            val out = mutableListOf<ParsedBeaconRecord>()
            val used = mutableSetOf<NearbyTargetKind>()

            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name").orEmpty().trim()
                val model = obj.optString("model").orEmpty().trim()
                val label = obj.optString("label").orEmpty().trim()
                val roleId = if (obj.has("roleId") && !obj.isNull("roleId")) obj.optInt("roleId", -1) else null
                val productId = if (obj.has("productId") && !obj.isNull("productId")) {
                    obj.optInt("productId", -1).takeIf { it > 0 }
                } else null

                if (name.equals("iPhone", ignoreCase = true)) continue

                val rawPriv = decodeBytes(obj.optString("privateKey")) ?: continue
                val privateKey = when {
                    rawPriv.size == 28 -> rawPriv
                    rawPriv.size > 28 -> rawPriv.copyOfRange(rawPriv.size - 28, rawPriv.size)
                    else -> continue
                }
                if (privateKey.all { it == 0.toByte() }) continue

                val sharedSecret = decodeBytes(obj.optString("sharedSecret"))?.takeIf { it.size == 32 }
                    ?: continue
                val sec1 = decodeBytes(obj.optString("secondarySharedSecret"))?.takeIf { it.size == 32 }
                val sec2 = decodeBytes(obj.optString("secureLocationsSharedSecret"))?.takeIf { it.size == 32 }

                val secondaryList = buildList {
                    if (sec1 != null) add("secondary" to sec1)
                    if (sec2 != null && (sec1 == null || !sec2.contentEquals(sec1))) {
                        add("secureLoc" to sec2)
                    }
                }

                val pairingDate = decodeDate(obj.optString("pairingDate"))
                val alignmentDate = if (obj.isNull("alignmentDate")) null else decodeDate(obj.optString("alignmentDate"))
                val lastIdx = if (obj.has("lastIndexObserved") && !obj.isNull("lastIndexObserved")) {
                    obj.optInt("lastIndexObserved", -1).takeIf { it >= 0 }
                } else null

                val metaText = listOf(name, label, model).filter { it.isNotBlank() }.joinToString(" ")
                val kind = classifyKind(metaText, productId, roleId, used)
                used += kind

                out += ParsedBeaconRecord(
                    kind = kind,
                    rawName = name.ifBlank { kind.label },
                    privateKey = privateKey,
                    primarySecrets = listOf("primary" to sharedSecret),
                    secondarySecrets = secondaryList,
                    pairingDateEpochMs = pairingDate,
                    alignmentDateEpochMs = alignmentDate,
                    lastIndexObserved = lastIdx
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun classifyKind(
        metaText: String,
        productId: Int?,
        roleId: Int?,
        used: Set<NearbyTargetKind>
    ): NearbyTargetKind {
        val low = metaText.lowercase()
        return when {
            productId == 8233 || listOf("case", "ladecase", "etui", "8233").any { low.contains(it) } ->
                NearbyTargetKind.CASE

            listOf("left", "links", "linker").any { low.contains(it) } ->
                NearbyTargetKind.LEFT_BUD

            listOf("right", "rechts", "rechter").any { low.contains(it) } ->
                NearbyTargetKind.RIGHT_BUD

            roleId == 0 && NearbyTargetKind.LEFT_BUD !in used -> NearbyTargetKind.LEFT_BUD
            roleId == 1 && NearbyTargetKind.RIGHT_BUD !in used -> NearbyTargetKind.RIGHT_BUD
            roleId == 2 && NearbyTargetKind.CASE !in used -> NearbyTargetKind.CASE

            else -> listOf(
                NearbyTargetKind.CASE,
                NearbyTargetKind.LEFT_BUD,
                NearbyTargetKind.RIGHT_BUD
            ).firstOrNull { it !in used } ?: NearbyTargetKind.CASE
        }
    }

    fun reconstructAdvKey(macBytes: ByteArray, payload25: ByteArray): ByteArray {
        val out = ByteArray(28)
        System.arraycopy(macBytes, 0, out, 0, 6)
        System.arraycopy(payload25, 1, out, 6, 22)
        val topTwoBits = (payload25[23].toInt() and 0x03) shl 6
        out[0] = ((out[0].toInt() and 0x3F) or topTwoBits).toByte()
        return out
    }

    fun parseMacBytes(mac: String): ByteArray? {
        val parts = mac.split(":")
        if (parts.size != 6) return null
        return runCatching {
            ByteArray(6) { idx -> parts[idx].toInt(16).toByte() }
        }.getOrNull()
    }

    fun isVerifiedDeviceRpa(
        macUpper: String,
        device: AppleDevice,
        cache: ConcurrentHashMap<String, Boolean>? = null
    ): Boolean {
        if (macUpper.equals(device.macAddress.value, ignoreCase = true)) return true
        cache?.get(macUpper)?.let { return it }
        val irk = device.state.value.magicKeys[MagicKeyType.IRK] ?: return false
        val verified = runCatching { verifyRPA(macUpper, irk) }.getOrDefault(false)
        if (cache != null) {
            if (cache.size > 256) cache.clear()
            cache[macUpper] = verified
        }
        return verified
    }

    @SuppressLint("GetInstance")
    fun decryptBlock(encrypted: ByteArray, encKey: ByteArray): ByteArray? =
        runCatching {
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKey, "AES"))
            cipher.doFinal(encrypted)
        }.getOrNull()

    fun decryptsAsValidCasePacket(encrypted: ByteArray, encKey: ByteArray): Boolean {
        val pt = decryptBlock(encrypted, encKey) ?: return false
        return pt.size == 16 &&
            pt[1] == 0x20.toByte() &&
            pt[15] == 0x00.toByte() &&
            (3..5).all { idx ->
                val b = pt[idx].toInt() and 0xFF
                b == 0xFF || (b and 0x7F) <= 100
            }
    }

    fun componentStatusOf(device: AppleDevice, kind: NearbyTargetKind): ComponentStatus? {
        val comp = when (kind) {
            NearbyTargetKind.LEFT_BUD -> DeviceComponent.LEFT
            NearbyTargetKind.RIGHT_BUD -> DeviceComponent.RIGHT
            NearbyTargetKind.CASE -> DeviceComponent.CASE
        }
        return device.state.value.componentState.firstOrNull { it.component == comp }?.status
    }

    fun isBudOutOfCase(status: ComponentStatus?): Boolean =
        status == ComponentStatus.OUT_OF_EAR || status == ComponentStatus.IN_EAR

    fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedBy { it.first }
        val merged = mutableListOf<IntRange>()
        var cur = sorted[0]
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.first <= cur.last + 1) {
                cur = cur.first..maxOf(cur.last, next.last)
            } else {
                merged += cur
                cur = next
            }
        }
        merged += cur
        return merged
    }

    fun ByteArray.toHexLower(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun decodeBytes(token: String?): ByteArray? {
        val value = token?.trim().orEmpty()
        if (value.isEmpty() || value.equals("null", ignoreCase = true)) return null
        val looksHex = value.length % 2 == 0 &&
            value.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        if (looksHex) {
            return runCatching {
                ByteArray(value.length / 2) { idx ->
                    value.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
                }
            }.getOrNull()
        }
        return runCatching { Base64.getDecoder().decode(value) }.getOrNull()
    }

    private fun decodeDate(token: String?): Long? {
        val value = token?.trim().orEmpty()
        if (value.isEmpty() || value.equals("null", ignoreCase = true)) return null
        value.toLongOrNull()?.let { num ->
            return if (num > 10_000_000_000L) num else num * 1000L
        }
        return runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
    }
}
