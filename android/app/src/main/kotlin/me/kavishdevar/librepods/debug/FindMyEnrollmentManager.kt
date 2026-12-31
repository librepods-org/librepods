/*
    LibrePods - AirPods liberated from Apple's ecosystem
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

package me.kavishdevar.librepods.debug

import me.kavishdevar.librepods.core.bluetooth.ble.startBudgetedScan

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.lsposed.hiddenapibypass.HiddenApiBypass
import me.kavishdevar.librepods.core.bluetooth.aacp.LocalBluetoothAddress
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.findmy.EnrollmentTraceDirection
import me.kavishdevar.librepods.core.findmy.EnrollmentTracePacket
import me.kavishdevar.librepods.core.findmy.FindMyEnrollmentTrace
import me.kavishdevar.librepods.core.findmy.FindMyReplayPayload
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.services.LibrePodsService
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.resume

private const val TAG = "FindMyEnroll"

/** Full packet hex is disabled so keys, account data and certificates never enter logs. */
private const val REDACT_SENSITIVE_PAYLOAD_LOGS = true
private const val MAX_LOG_CHARS = 200_000

/** Apple, Inc. Bluetooth Company Identifier (Manufacturer Specific Data) */
private const val APPLE_MANUFACTURER_ID = 0x004C

/**
 * DULT – **Detecting Unwanted Location Trackers** (Service-UUID `0xFCB2`).
 *
 * Herstellerübergreifender Beacon aus dem IETF-Entwurf von Apple und Google: ein Gerät
 * sendet ihn, sobald es als **lokalisierbarer Tracker** registriert ist. Das ist der
 * eigentliche Erfolgsindikator für ein Find-My-Enrollment.
 *
 * Nutzlast: `[0]` NetworkID (`0x01` Apple, `0x02` Google) · `[1]` Bit0 = near-owner
 * (`1` = Besitzer in der Nähe, Warnungen werden unterdrückt).
 *
 * Gemessen an den AirPods: vor dem Enrollment kein `0xFCB2`, danach `01 01 AA 00`
 * (Apple, near-owner=1).
 */
private val DULT_SERVICE_UUID = UUID.fromString("0000fcb2-0000-1000-8000-00805f9b34fb")

/** Dauer des BLE-Scans vor dem Verbindungsaufbau */
private const val BLE_SCAN_DURATION_MS = 5_000L

/** Mindest-RSSI, damit ein Advertisement als "nah" gilt */
private const val BLE_SCAN_MIN_RSSI = -65

/** Timeout für den BLE-Bond-Vorgang (createBond) */
private const val BOND_TIMEOUT_MS = 10_000L

/** Maximale ATT-Payload laut BLE-Spezifikation (MTU 517 - 3) */
private const val MAX_ATT_PAYLOAD = 512

/** Synthetischer Status-Code für Timeouts / lokale Fehler */
private const val STATUS_LOCAL_TIMEOUT = 0x133

/**
 * Timeout für einen einzelnen GATT-Connect-Versuch. Der Android-Stack bricht einen LE-Connect
 * selbst nach 30 s mit GATT_CONNECTION_TIMEOUT (147) ab – wir greifen kurz davor ein, damit
 * die State-Machine nicht 30 s pro Versuch blockiert.
 */
private const val CONNECT_TIMEOUT_MS = 18_000L

/**
 * Timeout für den Background-Connect (autoConnect=true).
 *
 * Der ColorOS-Stack setzt einen direkten LE-Connect auf "Accept-List + connectability ARMED":
 * er lässt den Controller mit der Accept-List scannen und verbindet erst, wenn der Peer ein
 * *connectable* Advertisement sendet. Bei ADV_NONCONN_IND passiert das nie.
 * Der Background-Connect bleibt dagegen in der Background-Connection-List registriert und
 * greift in dem Moment, in dem die AirPods (z. B. im Pairing-Mode) connectable advertisen.
 * Deshalb bekommt diese Runde ein deutlich längeres Zeitfenster.
 */
private const val BACKGROUND_CONNECT_TIMEOUT_MS = 90_000L

/**
 * Anzahl der Verbindungs-Runden:
 * 1 = direkter LE-Connect, 2 = TRANSPORT_AUTO, 3 = Background-Connect (autoConnect=true).
 * Jede Runde nach der ersten beginnt mit einem Re-Scan.
 */
private const val CONNECT_ATTEMPTS = 3

/** Dauer des Re-Scans zwischen zwei Verbindungs-Runden */
private const val BLE_RESCAN_DURATION_MS = 3_000L

/**
 * Timeout für eine einzelne GATT-Operation (Descriptor-Read/Write, Characteristic-Write).
 *
 * Messung aus dem letzten Lauf: bei einem Connection-Interval von ~2 s dauert **jede**
 * Operation ~4 s (CCCD-Read 3,6 s, Init-Write 4,0 s, Indications im 4-s-Takt). Die früheren
 * 5 s waren damit zu knapp – ein Timeout lässt die Operation im Stack hängen und alle
 * Folgeoperationen scheitern mit ERROR_GATT_WRITE_REQUEST_BUSY (201).
 */
private const val GATT_OP_TIMEOUT_MS = 15_000L

/** Wiederholungen, wenn der Stack mit ERROR_GATT_WRITE_REQUEST_BUSY (201) antwortet. */
private const val GATT_BUSY_RETRIES = 4

/** Wartezeit zwischen zwei Busy-Retries, damit sich die GATT-Queue leeren kann. */
private const val GATT_BUSY_RETRY_DELAY_MS = 500L

/** Nachlauf nach dem letzten Write: so lange werden eingehende Indications gesammelt. */
private const val INDICATION_TAIL_MS = 5_000L

/**
 * Ab dieser Dauer gilt eine GATT-Operation als "langsam" (langsames Connection-Interval).
 * Bei 11,25 ms Interval dauert ein 244-Byte-Write < 50 ms, bei 2 s Interval ~4.000 ms.
 */
private const val SLOW_OP_THRESHOLD_MS = 300L

/**
 * Legacy-Bonding vor der Service-Discovery (ohne Probe-Reconnect).
 * Empirisch wirkungslos, deshalb aus. Der aktive Pfad ist [PROBE_RECONNECT_BEFORE_BOND].
 */
private const val BOND_BEFORE_ENROLLMENT = false

/**
 * iPhone-Muster aus dem sysdiagnose-HCI-Log (btsnoop):
 *
 * ```
 * t=145,8 s  LE Connect #1 (Handle 0x004e) → MTU → Service Discovery → Error Response → TRENNEN
 * t=154,2 s  LE Connect #2 (Handle 0x0051) → MTU → Service Discovery
 * t=154,9 s  SMP-Pairing (Opcode 01→09)
 * t=155,5 s  ERST JETZT die 0xFD44-Writes (Handle 0x0014) und Indications (Handle 0x0013)
 * ```
 *
 * Die AirPods geben den 0xFD44-Austausch also erst nach einem abgeschlossenen LE-Pairing
 * auf einer **frisch aufgebauten** Verbindung heraus. Ohne Probe-Reconnect bekommen wir
 * nur die 116-Byte-Geräteinfo-Antwort.
 */
private const val PROBE_RECONNECT_BEFORE_BOND = true

/**
 * Bonding im Probe-Pfad (nach dem Reconnect).
 *
 * **Aus**, weil im bluetoothd-Log nachweisbar ist, dass `createBond(TRANSPORT_LE)` trotzdem
 * ein BR/EDR-Bond erzeugt:
 *
 * ```
 * smp_proc_pairing_cmpl: Pairing process has completed successfully remote:..:fd:25 sec_level:0x1
 * oplus_btm_sec_use_smp_br_chnl: link_key_type = 0x7   // LINK_KEY_TYPE_UNAUTHENTICATED_P256 (BR/EDR)
 * ```
 *
 * sec_level 0x1 = SMP_SEC_UNAUTHENTICATE (Just Works). Das Pairing läuft also über den
 * **BR/EDR-Kanal** (SMP-over-BR/EDR), nicht über LE — im Log auch am Pairing-Dialog
 * „Zugriff auf Kontakte und Anrufliste“ (PBAP) zu erkennen.
 *
 * Und obwohl das SMP-Pairing erfolgreich abschließt, liefert `01 0B 01` im selben Lauf
 * weiterhin nur 116 Byte. Verschlüsselung ist damit **nicht** das entscheidende Kriterium.
 * Das Bonding kostet nur einen blockierenden System-Dialog und kann den Link sogar
 * verschlechtern (im Lauf 14:55: Bond-Timeout → 7,9 s / 11,9 s pro GATT-Op → Peer-Disconnect).
 */
private const val BOND_IN_PROBE_BRANCH = false

/** Wartezeit zwischen Probe-Trennung und zweiter LE-Verbindung (iPhone-Muster). */
private const val PROBE_RECONNECT_DELAY_MS = 600L

/**
 * Wartezeit nach dem AACP-Aufbau, bevor `0x0026` gesendet wird.
 *
 * `AACPManager.connect()` startet `sendDelayedInitPackets()`: Handshake, Capabilities,
 * Notification-Register, Country-Code, Magic-Keys und CONNECT_PRIORITY_LIST – sechs Pakete
 * mit je 200 ms Abstand, dazu das Warten auf `socket.isConnected`. Vor Abschluss dieser
 * Sequenz ignorieren die AirPods jeden weiteren Opcode.
 */
private const val AACP_INIT_SETTLE_MS = 2_500L

/** Wartezeit auf die `0x0027`-Antwort nach `CERTIFICATES_REQUEST` (Capture: 55 ms). */
private const val CERTIFICATES_WAIT_MS = 1_500L

/** Wie oft CONNECTION_PRIORITY_HIGH pro Lauf erneut angefordert werden darf. */
private const val MAX_REPRIORITIZATIONS = 3

/**
 * Mindestgröße der Antwort auf `01 0B 01`.
 *
 * **Korrigiert gegen den Capture:** das iPhone bekommt dort ebenfalls nur **116 Byte**
 * (`01 0C 01 03` + Seriennummernfelder + RPA). Frame 155.622 im
 * `bluetoothd-hci-latest.pklg` zeigt exakt dieselben Bytes, die auch wir empfangen.
 *
 * Eine frühere Fassung dieses Codes verglich hier gegen 2.071 B und erklärte die
 * 116-Byte-Antwort zum Fehlschlag. Das war falsch: 116 B sind der **Normalfall**, und
 * die echte Attestation kommt erst als Antwort auf den `00 01 F6`-Block.
 */
private const val EXPECTED_INIT_RESPONSE_MIN_SIZE = 100

/** Original ATT value size observed in both authorized HCI captures (MTU 247). */
private const val REPLAY_ATT_VALUE_BYTES = FindMyReplayPayload.ORIGINAL_ATT_VALUE_BYTES

/**
 * Dauer des Verifikations-Scans nach dem Enrollment.
 *
 * Das DULT-Beacon läuft im **Duty-Cycle** und wandert zwischen den Adressen: gemessen wurden
 * `78:79:84:2C:FD:25` und `C0:00:00:00:00:00`, jeweils nur wenige Minuten lang, dazwischen
 * senden die AirPods nur `0xFD44`. Ein 5-Sekunden-Fenster trifft deshalb meist die falsche
 * Phase – 120 s geben dem Beacon mehrere Duty-Cycle-Fenster.
 */
private const val FINDMY_VERIFY_SCAN_MS = 120_000L

/**
 * Schreibzugriffe auf `4f860002` (Handle `0x0016`) am Ende des Ablaufs.
 *
 * **Standardmäßig aus**, weil sie nicht Teil des iPhone-Flows sind: im
 * `bluetoothd-hci-latest.pklg` geht kein einziger Write auf Handle `0x0016`. Alle Writes des
 * iPhone gehen auf `0x0013` (Wert von 4f860001, 11×) und `0x0014` (CCCD, 3×).
 *
 * Zusätzlich verlangt diese Characteristic eine **autorisierte** Verbindung: der letzte Write
 * scheitert mit `status=8 GATT_INSUFFICIENT_AUTHORIZATION` und der Peer trennt den Link,
 * bevor der Lauf ausgewertet werden kann. Einschalten nur für gezielte Experimente.
 */
private const val CONFIG_WRITES_ENABLED = false

/**
 * Die Classic-Adresse kommt ausschließlich aus dem aktuellen Lauf/UI-Eingabefeld.
 * Eine gerätespezifische Adresse darf nicht im Quellcode fest verdrahtet sein.
 */

/**
 * Früher stand hier eine fest eingetragene RPA aus dem Entwicklungs-Setup
 * (`78:79:84:2C:FD:25`). Sie wurde jedem Scan als Kandidat angehängt — auch auf fremden
 * Geräten, wo sie ins Leere zeigt und pro Verbindungsrunde 18 s Timeout kostet.
 *
 * Entfernt: das Ziel kommt ausschließlich aus dem Scan.
 */

/**
 * Apples Platzhalter-Adresse für AirPods im **Pairing-Mode** (`C0:00:00:00:00:00`).
 *
 * In diesem Zustand advertisen die AirPods mit Apple Proximity Pairing
 * (Manufacturer-Typ `0x07`) und Service Data `0xFCB2` statt `0xFD44`. Das 0xFD44-Service
 * ist am Gerät trotzdem vorhanden, der GATT-Ablauf wird aber verweigert:
 * CCCD-Read erst nach 7,6 s, danach `status=19 GATT_CONN_TERMINATE_PEER_USER`.
 */
private const val PAIRING_MODE_PLACEHOLDER_ADDR = "C0:00:00:00:00:00"

/** Entspricht BluetoothDevice.ADDRESS_TYPE_PUBLIC / ADDRESS_TYPE_RANDOM (System-API). */
private const val ADDRESS_TYPE_PUBLIC = 0
private const val ADDRESS_TYPE_RANDOM = 1

/**
 * Test-Option: Classic-Link vor dem Scan automatisch trennen.
 *
 * Default `false`, weil die AirPods laut Capture gerade **während/nach einer aktiven
 * Classic-Verbindung** bzw. beim Öffnen des Case-Deckels connectable auf ihrer RPA
 * advertisen. Das Trennen ist per `startEnrollment(suspendClassicLink = true)` aktivierbar.
 */
private const val DEFAULT_SUSPEND_CLASSIC_LINK = false

/** Maximale Wartezeit, bis der Classic-Link nach dem Trennen wirklich weg ist */
private const val CLASSIC_LINK_TIMEOUT_MS = 3_000L

/** Find My Network (0xFD44) GATT Service UUID */
private val FIND_MY_SERVICE_UUID = UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb")

/** Characteristic UUID family 4f860001..4f860006 */
private val CHAR_01_UUID = UUID.fromString("4f860001-943b-49ef-bed4-2f730304427a")
private val CHAR_02_UUID = UUID.fromString("4f860002-943b-49ef-bed4-2f730304427a")
private val CHAR_03_UUID = UUID.fromString("4f860003-943b-49ef-bed4-2f730304427a")
private val CHAR_04_UUID = UUID.fromString("4f860004-943b-49ef-bed4-2f730304427a")
private val CHAR_05_UUID = UUID.fromString("4f860005-943b-49ef-bed4-2f730304427a")
private val CHAR_06_UUID = UUID.fromString("4f860006-943b-49ef-bed4-2f730304427a")

/** Alle Characteristics des 0xFD44-Service in Reihenfolge (für die CCCD-Fallback-Probe) */
private val FIND_MY_CHARACTERISTIC_UUIDS = listOf(
    CHAR_01_UUID,
    CHAR_02_UUID,
    CHAR_03_UUID,
    CHAR_04_UUID,
    CHAR_05_UUID
)

/** Standard Client Characteristic Configuration Descriptor (CCCD) */
private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/** Step 2: 3-byte Initiate Pairing trigger on 4f860001 */
private val INITIATE_PAIRING_CMD = byteArrayOf(0x01, 0x0B, 0x01)

/** Step 5: Configuration writes on 4f860002 (each expects an indication response) */
private val CONFIG_STEP_WRITES: List<ByteArray> = listOf(
    byteArrayOf(0x01, 0x09, 0x02),
    byteArrayOf(0x01, 0x08, 0x02, 0x1D, 0xE2.toByte(), 0xAC.toByte(), 0x4A, 0xBE.toByte(), 0x00, 0x00, 0x00),
    byteArrayOf(0x01, 0x06, 0x02),
    byteArrayOf(0x01, 0x03, 0x02, 0xC0.toByte(), 0x03),
    byteArrayOf(0x01, 0x27, 0x02),
    byteArrayOf(0x01, 0x07, 0x02, 0x02),
    byteArrayOf(0x01, 0x05, 0x02, 0xCA.toByte(), 0xB0.toByte(), 0x08, 0x00, 0x42, 0x00, 0x00, 0x00)
)

enum class EnrollmentMode {
    /** Mode A: Local NIST P-224 {d, P} + 32-byte SK0 without Apple signature */
    UNSIGNED_TEST,
    /** Mode B: Raw captured hex/binary payload; framing and size are validated at runtime. */
    REPLAY_PAYLOAD
}

enum class EnrollmentPhase {
    IDLE,
    SCANNING,
    CONNECTING,
    BONDING,
    MTU_REQUEST,
    SERVICE_DISCOVERY,
    ENABLE_CCCD,
    INITIATE_PAIRING,
    RECEIVING_ATTESTATION,
    SENDING_PAYLOAD,
    WAITING_PAYLOAD_RESPONSE,
    CONFIG_WRITES,
    COMPLETED,
    ERROR
}

enum class EnrollmentOutcome {
    NONE,
    TRANSPORT_FINISHED,
    BEACON_OBSERVED,
    NO_BEACON_OBSERVED,
    SCAN_UNRELIABLE
}

data class EnrollmentState(
    val phase: EnrollmentPhase = EnrollmentPhase.IDLE,
    val statusMessage: String = "Bereit",
    val isRunning: Boolean = false,
    val outcome: EnrollmentOutcome = EnrollmentOutcome.NONE,
    val negotiatedMtu: Int? = null,
    val lastResponseSummary: String? = null,
    val errorMessage: String? = null
)

private data class IndicationFragment(
    val characteristicUuid: UUID,
    val value: ByteArray
)

/**
 * Shared singleton holder so state & logs persist across screen navigation.
 */
object FindMyEnrollmentHolder {
    @Volatile
    private var instance: FindMyEnrollmentManager? = null

    fun get(context: Context): FindMyEnrollmentManager {
        return instance ?: synchronized(this) {
            instance ?: FindMyEnrollmentManager(context.applicationContext).also { instance = it }
        }
    }
}

/**
 * Experimental GATT State Machine for Apple Find My Network (0xFD44) AirPods enrollment.
 */
@SuppressLint("MissingPermission")
class FindMyEnrollmentManager(private val context: Context) {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _state = MutableStateFlow(EnrollmentState())
    val state: StateFlow<EnrollmentState> = _state.asStateFlow()

    private val _log = MutableStateFlow("")
    val log: StateFlow<String> = _log.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var enrollJob: Job? = null
    private var negotiatedMtu: Int = 23

    /**
     * Serialisiert **alle** GATT-Operationen (Descriptor-Read/Write, Characteristic-Write).
     *
     * Ein BluetoothGatt führt nur eine Operation gleichzeitig aus. Wird trotzdem eine zweite
     * gestartet, antwortet der Stack mit ERROR_GATT_WRITE_REQUEST_BUSY (201) – genau daran ist
     * der CONFIG_WRITES-Schritt im letzten Lauf gescheitert.
     */
    private val gattMutex = Mutex()

    @Volatile
    private var pendingConnectionResult: CancellableContinuation<BluetoothGatt>? = null
    @Volatile
    private var pendingMtuResult: CompletableDeferred<Int>? = null
    @Volatile
    private var pendingServiceDiscovery: CompletableDeferred<Int>? = null
    @Volatile
    private var pendingDescriptorWrite: CompletableDeferred<Int>? = null
    @Volatile
    private var pendingDescriptorRead: CompletableDeferred<Pair<Int, ByteArray?>>? = null
    @Volatile
    private var pendingWriteResult: CompletableDeferred<Int>? = null

    /** Letzter von onConnectionStateChange gemeldeter Link-State (für Reconnect nach Bonding). */
    @Volatile
    private var lastConnectionState: Int = BluetoothProfile.STATE_DISCONNECTED

    /** Aktiver BroadcastReceiver für ACTION_BOND_STATE_CHANGED. */
    @Volatile
    private var bondReceiver: BroadcastReceiver? = null

    /** Snapshot der Classic-Verbindung, damit sie nach dem Enrollment wiederhergestellt wird. */
    @Volatile
    private var classicSnapshot: ClassicLinkSnapshot? = null

    private var indicationChannel = Channel<IndicationFragment>(Channel.UNLIMITED)
    private val queuedIndications = ConcurrentHashMap<UUID, ConcurrentLinkedQueue<IndicationFragment>>()
    private val enrollmentTracePackets = ConcurrentLinkedQueue<EnrollmentTracePacket>()

    private val dateFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // ──────────────────────────────────── Logging ────────────────────────────────────

    private fun appendLog(msg: String) {
        val timestamp = dateFormat.format(Date())
        val line = "[$timestamp] $msg"
        Log.d(TAG, line)
        _log.update { previous ->
            val combined = if (previous.isEmpty()) line else "$previous\n$line"
            if (combined.length <= MAX_LOG_CHARS) combined else combined.takeLast(MAX_LOG_CHARS)
        }
    }

    private fun logHex(direction: String, label: String, data: ByteArray) {
        val sensitive = data.size > 16 || label.contains("key", ignoreCase = true) ||
            label.contains("payload", ignoreCase = true) ||
            label.contains("attestation", ignoreCase = true) ||
            label.contains("cert", ignoreCase = true) ||
            label.contains("pkt#", ignoreCase = true)
        if (REDACT_SENSITIVE_PAYLOAD_LOGS && sensitive) {
            appendLog("$direction [$label] (${data.size} B, Nutzdaten redigiert)")
        } else {
            appendLog("$direction [$label] (${data.size} B): ${data.toHexSpaced()}")
        }
    }

    private val receivedPacketCounters = ConcurrentHashMap<String, Int>()

    /** Zähler für erneute HIGH-Priority-Anforderungen innerhalb eines Laufs. */
    @Volatile
    private var slowLinkReprioritizations = 0

    /**
     * Wird gesetzt, sobald der Peer die LE-Verbindung beendet.
     *
     * Danach darf keine weitere GATT-Operation mehr gestartet werden – sonst feuert der Flow
     * weiter auf einen geschlossenen Socket und produziert nur noch GATT_PREPARE_QUEUE_FULL (9).
     */
    @Volatile
    private var linkLost = false

    /** Antwort der AirPods auf das erste `01 0B 01` – Referenz für den Zustands-Re-Check. */
    @Volatile
    private var lastInitResponse: ByteArray? = null

    /** Ergebnis des Zustands-Re-Checks für die Abschluss-Zusammenfassung. */
    @Volatile
    private var reCheckResult: String = "nicht durchgeführt"

    /** Ergebnis des Find-My-Scans für die Abschluss-Zusammenfassung. */
    @Volatile
    private var findMyAdvertisementFound: Boolean? = null

    @Volatile
    private var findMyScanReliable: Boolean = false

    /** LE-Adressen, die während dieses autorisierten Laufs tatsächlich verbunden waren. */
    private val enrollmentLeAddresses = ConcurrentHashMap.newKeySet<String>()

    /**
     * Protokolliert eingehende Indications ohne Klartext-Payload. Länge und Digest
     * erlauben den Vergleich mit einem Referenzlauf, ohne Schlüsselmaterial zu loggen.
     */
    private fun logIncomingIndication(uuid: UUID, value: ByteArray) {
        val label = uuid.shortLabel()
        enrollmentTracePackets.add(
            EnrollmentTracePacket(
                direction = EnrollmentTraceDirection.INBOUND,
                characteristic = label,
                valueBytes = value.size
            )
        )
        synchronized(receivedPacketCounters) {
            val next = (receivedPacketCounters[label] ?: 0) + 1
            receivedPacketCounters[label] = next
            logHex("RX←IND", "$label pkt#$next", value)
            appendLog(
                "TRACE INBOUND: char=$label packet=${next} bytes=${value.size} " +
                    "sha256_64=${traceDigest(value)}"
            )
        }
    }

    private fun traceDigest(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value)
            .take(8)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun getFullLog(): String = _log.value

    fun clearLog() {
        _log.value = ""
    }

    // ──────────────────────────────── Public API ─────────────────────────────────────

    fun startEnrollment(
        macAddress: String,
        mode: EnrollmentMode,
        customHexPayload: String? = null,
        customBinaryPayload: ByteArray? = null,
        /** Wenn true, wird ausschließlich assets/replay_payload.bin verwendet. */
        useBundledReplayPayload: Boolean = false,
        /** Test-Option: Classic-Link vor dem Scan trennen (Default: aus). */
        suspendClassicLink: Boolean = DEFAULT_SUSPEND_CLASSIC_LINK
    ) {
        if (_state.value.isRunning) {
            appendLog("⚠ Enrollment läuft bereits")
            return
        }

        val normalizedMac = macAddress.trim().uppercase(Locale.US)
        if (!normalizedMac.matches(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}"))) {
            val err = "Ungültige BLE-MAC-Adresse: '$macAddress'"
            appendLog("✖ $err")
            _state.value = EnrollmentState(
                phase = EnrollmentPhase.ERROR,
                statusMessage = err,
                isRunning = false,
                errorMessage = err
            )
            return
        }

        val missingPermissions = listOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN
        ).filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missingPermissions.isNotEmpty()) {
            val err = "Berechtigung(en) fehlen: ${missingPermissions.joinToString()}"
            appendLog("✖ $err")
            _state.value = EnrollmentState(
                phase = EnrollmentPhase.ERROR,
                statusMessage = err,
                isRunning = false,
                errorMessage = err
            )
            return
        }

        clearLog()
        indicationChannel.close()
        indicationChannel = Channel(Channel.UNLIMITED)
        queuedIndications.clear()

        enrollJob = scope.launch {
            try {
                _state.value = EnrollmentState(
                    phase = EnrollmentPhase.SCANNING,
                    statusMessage = "Suche nahe Apple-BLE-Geräte (${BLE_SCAN_DURATION_MS / 1000}s Scan) …",
                    isRunning = true
                )
                appendLog("════════════════════════════════════════")
                appendLog("Find My Enrollment (Experimental) gestartet")
                appendLog("Modus: $mode | Ziel: ${redactBluetoothAddress(normalizedMac)}")
                appendLog("════════════════════════════════════════")

                runEnrollmentSequence(
                    macAddress = normalizedMac,
                    mode = mode,
                    customHexPayload = customHexPayload,
                    customBinaryPayload = customBinaryPayload,
                    useBundledReplayPayload = useBundledReplayPayload,
                    suspendClassicLink = suspendClassicLink
                )

                _state.update {
                    it.copy(
                        phase = EnrollmentPhase.COMPLETED,
                        outcome = when {
                            findMyAdvertisementFound == true -> EnrollmentOutcome.BEACON_OBSERVED
                            !findMyScanReliable -> EnrollmentOutcome.SCAN_UNRELIABLE
                            findMyAdvertisementFound == false -> EnrollmentOutcome.NO_BEACON_OBSERVED
                            else -> EnrollmentOutcome.TRANSPORT_FINISHED
                        },
                        statusMessage = "Transport abgeschlossen; Beacon-Ergebnis: " +
                            when {
                                findMyAdvertisementFound == true -> "beobachtet"
                                !findMyScanReliable -> "Scan nicht belastbar"
                                findMyAdvertisementFound == false -> "nicht beobachtet"
                                else -> "unbekannt"
                            },
                        isRunning = false
                    )
                }
                appendLog("═══ Find My Enrollment beendet ═══")
            } catch (e: Exception) {
                val msg = e.message ?: e::class.java.simpleName
                appendLog("✖ FEHLER: $msg")
                Log.e(TAG, "Enrollment failed", e)
                _state.update {
                    it.copy(
                        phase = EnrollmentPhase.ERROR,
                        statusMessage = "Fehler: $msg",
                        isRunning = false,
                        errorMessage = msg
                    )
                }
            } finally {
                try {
                    gatt?.disconnect()
                    gatt?.close()
                } catch (_: Exception) {
                }
                gatt = null

                // AAP/Classic-Verbindung wieder aufbauen
                try {
                    restoreClassicLink(classicSnapshot)
                } catch (_: Exception) {
                }
                classicSnapshot = null
            }
        }
    }

    fun cancel() {
        appendLog("▶ Abgebrochen durch Benutzer")
        enrollJob?.cancel()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null

        try {
            restoreClassicLink(classicSnapshot)
        } catch (_: Exception) {
        }
        classicSnapshot = null

        _state.update {
            it.copy(
                phase = EnrollmentPhase.IDLE,
                statusMessage = "Abgebrochen",
                isRunning = false
            )
        }
    }

    // ──────────────────────────── Main State Machine ─────────────────────────────────

    private suspend fun runEnrollmentSequence(
        macAddress: String,
        mode: EnrollmentMode,
        customHexPayload: String?,
        customBinaryPayload: ByteArray?,
        useBundledReplayPayload: Boolean,
        suspendClassicLink: Boolean
    ) {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = btManager.adapter
            ?: throw IllegalStateException("BluetoothAdapter nicht verfügbar")
        if (!adapter.isEnabled) {
            throw IllegalStateException("BluetoothAdapter ist deaktiviert")
        }

        slowLinkReprioritizations = 0
        linkLost = false
        lastInitResponse = null
        reCheckResult = "nicht durchgeführt"
        findMyAdvertisementFound = null
        findMyScanReliable = false
        enrollmentLeAddresses.clear()
        receivedPacketCounters.clear()

        // ── Step 0a: Classic-Link optional trennen ────────────────────────────────
        if (suspendClassicLink) {
            updatePhase(EnrollmentPhase.BONDING, "Trenne Classic-Verbindung …")
            classicSnapshot = suspendClassicLink(macAddress)
        } else {
            appendLog(
                "ℹ Classic-Link bleibt aktiv (Test-Option aus). Die AirPods advertisen oft gerade " +
                    "dann bzw. beim Öffnen des Case-Deckels connectable auf ihrer RPA."
            )
        }

        // ── Step 0a: Classic-Authentifizierung wie im iPhone-Capture (t = 128 s) ─────
        // Läuft dort 17 s VOR der ersten LE-Verbindung; LibrePods hatte sie bisher übersprungen.
        runClassicGapa(macAddress)

        // ── Step 0b: Echter BLE-Scan (5 s, SCAN_MODE_LOW_LATENCY) ────────────────────
        updatePhase(EnrollmentPhase.SCANNING, "Suche nahe Apple-BLE-Geräte (${BLE_SCAN_DURATION_MS / 1000}s Scan) …")
        val scanResults = scanForAppleBleDevices(excludedAddress = macAddress)

        // Stärkster connectabler Treffer; bevorzugt einer, der 0xFD44 direkt advertised.
        val fd44Candidate = scanResults.firstOrNull { result ->
            result.scanRecord?.serviceUuids?.any { it.uuid == FIND_MY_SERVICE_UUID } == true
        }
        val bestScanResult = fd44Candidate ?: scanResults.firstOrNull()

        if (bestScanResult != null) {
            appendLog(
                "✔ Ausgewählt: ${redactBluetoothAddress(bestScanResult.device.address)} " +
                    "(rssi=${bestScanResult.rssi} dBm, type=${deviceTypeName(bestScanResult.device.type)}, " +
                    "fd44=${fd44Candidate != null})"
            )
        } else {
            appendLog(
                "⚠ Kein connectables Apple-Advertisement – Ziel ist die Classic-BD_ADDR " +
                    "${redactBluetoothAddress(macAddress)}, die bewusst NICHT verwendet wird."
            )
        }

        // Kandidaten ausschließlich aus connectablen Scan-Treffern (+ Fallback-RPA).
        // Die Classic-BD_ADDR und der eingegebene Classic-MAC tauchen hier nie auf.
        val candidateDevices: List<BluetoothDevice> =
            buildLeCandidates(adapter, scanResults, macAddress)

        if (candidateDevices.isEmpty()) {
            throw IllegalStateException(
                "Kein connectables LE-Ziel gefunden. Die Classic-BD_ADDR " +
                    "${redactBluetoothAddress(macAddress)} ist als " +
                    "LE-Ziel unbrauchbar (ADV_NONCONN_IND), und im Scan war kein passendes " +
                    "Advertisement."
            )
        }

        candidateDevices.forEach { candidate ->
            appendLog(
                "▶ Kandidat: ${redactBluetoothAddress(candidate.address)} | " +
                    "type=${deviceTypeName(candidate.type)} | " +
                    "bondState=${bondStateName(candidate.bondState)}"
            )
        }

        // ── Step 1: GATT verbinden ────────────────────────────────────────────────
        // Runde 1: direkter LE-Connect (TRANSPORT_LE, autoConnect=false)
        // Runde 2: direkter Connect mit TRANSPORT_AUTO
        // Runde 3: Background-Connect (autoConnect=true) mit langem Zeitfenster
        updatePhase(EnrollmentPhase.CONNECTING, "Verbinde GATT (TRANSPORT_LE) …")
        var gattAttempt: BluetoothGatt? = null
        var deviceAttempt: BluetoothDevice? = null
        var lastConnectError: Exception? = null
        var activeCandidates: List<BluetoothDevice> = candidateDevices
        var usedTransport = BluetoothDevice.TRANSPORT_LE
        var usedAutoConnect = false

        // Wenn der Classic-Link (A2DP/HFP) zu den AirPods steht, advertisen sie nur
        // non-connectable – dann ist ein LE-Connect physikalisch zum Scheitern verurteilt.
        if (isClassicLinkActive(context, macAddress)) {
            appendLog(
                "ℹ Classic-Link zu ${redactBluetoothAddress(macAddress)} ist aktiv. Das ist kein Fehler – die AirPods " +
                    "advertisen laut Capture oft gerade dann connectable auf ihrer RPA."
            )
        }

        // Dem Stack Zeit geben, das Scan-Disable und die Filter-Accept-List-Aktualisierung
        // abzuschließen. ColorOS stellt createLeConnection sonst hinter eine Accept-List-
        // Operation ("Deferred until filter accept list has completed") und sendet nie ein
        // CONNECT_IND.
        delay(400)

        connectLoop@ for (round in 1..CONNECT_ATTEMPTS) {
            val transport = if (round == 2) {
                BluetoothDevice.TRANSPORT_AUTO
            } else {
                BluetoothDevice.TRANSPORT_LE
            }
            // Letzte Runde: Background-Connect. Er wartet in der Background-Connection-List
            // und greift, sobald die AirPods connectable advertisen (Pairing-Mode).
            val autoConnect = round == 3
            val roundTimeoutMs =
                if (autoConnect) BACKGROUND_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS

            if (round == 3) {
                appendLog(
                    "ℹ Runde 3 ist ein Background-Connect (${roundTimeoutMs / 1000}s): JETZT die " +
                        "AirPods in den Pairing-Mode bringen (Deckel offen, Case-Taste ~15 s halten, " +
                        "bis die LED weiß blinkt). Der Connect greift automatisch, sobald sie " +
                        "connectable advertisen."
                )
            }

            if (round > 1) {
                appendLog("↻ Re-Scan vor Runde $round (Apple-Geräte advertisen in Bursts) …")
                updatePhase(EnrollmentPhase.SCANNING, "Re-Scan vor Verbindungsrunde $round …")
                val rescan = scanForAppleBleDevices(
                    scanDurationMs = BLE_RESCAN_DURATION_MS,
                    excludedAddress = macAddress
                )
                if (rescan.isNotEmpty()) {
                    val rebuilt = buildLeCandidates(adapter, rescan, macAddress)
                    if (rebuilt.isNotEmpty()) activeCandidates = rebuilt
                }
                delay(400)
                updatePhase(
                    EnrollmentPhase.CONNECTING,
                    "Verbinde GATT (${transportName(transport)}, autoConnect=$autoConnect) …"
                )
            }

            for (candidate in activeCandidates) {
                try {
                    appendLog(
                        "▶ Verbindungsversuch Runde $round/$CONNECT_ATTEMPTS " +
                            "(${transportName(transport)}, autoConnect=$autoConnect) zu " +
                            "${redactBluetoothAddress(candidate.address)} …"
                    )
                    gattAttempt = connectGatt(candidate, transport, autoConnect, roundTimeoutMs)
                    deviceAttempt = candidate
                    usedTransport = transport
                    usedAutoConnect = autoConnect
                    break@connectLoop
                } catch (e: Exception) {
                    lastConnectError = e
                    appendLog(
                        "✖ Verbindungsversuch Runde $round/$CONNECT_ATTEMPTS fehlgeschlagen: ${e.message}"
                    )
                }
            }
        }

        if (gattAttempt == null) {
            appendLog("  ℹ Versuchte LE-Ziele (alle connectable oder Fallback-RPA):")
            activeCandidates.forEach { candidate ->
                appendLog(
                    "  ℹ ${redactBluetoothAddress(candidate.address)}: " +
                        "type=${deviceTypeName(candidate.type)}, " +
                        "bondState=${bondStateName(candidate.bondState)}"
                )
            }
            appendLog("  ℹ Nur non-connectable Advertisements gesehen ⇒ ADV_NONCONN_IND. Der Controller kann darauf kein CONNECT_IND senden – der Stack wartet mit der Filter-Accept-List auf ein connectables Advertisement und bricht nach dem Timeout ab.")
            appendLog("  ℹ Im bluetoothd-Log nachweisbar: 'set_connectability_state: ARMING → ARMED' und danach Stille bis 'leConnectionCancelConnect' – kein LE_CREATE_CONNECTION.")
            appendLog("  ℹ Lösung: AirPods in den Pairing-Mode bringen (Deckel offen, Case-Taste ~15 s halten bis die LED weiß blinkt) und dabei einen Background-Connect (Runde 3) laufen lassen.")
            appendLog("  ℹ Ebenfalls prüfen: AirPods noch mit iPhone/Mac/iPad verbunden? Dort Bluetooth ausschalten.")
        }

        var connectedGatt: BluetoothGatt = gattAttempt
            ?: throw IllegalStateException(
                "Keine GATT-Verbindung möglich: ${lastConnectError?.message ?: "unbekannter Fehler"}"
            )
        val device: BluetoothDevice = deviceAttempt ?: candidateDevices.first()
        gatt = connectedGatt
        enrollmentLeAddresses.add(device.address.uppercase(Locale.US))
        appendLog(
            "✔ GATT verbunden über ${transportName(usedTransport)} " +
                "(autoConnect=$usedAutoConnect, lastConnectionState=${deviceStateName(lastConnectionState)})"
        )
        // Sofort nach dem Link: schnelles Connection-Interval anfordern.
        requestHighPriority(connectedGatt, "direkt nach dem Connect")

        // ── Step 1a: Probe – MTU + Service Discovery auf der ersten Verbindung ──────
        // Genau das tut das iPhone im Capture: verbinden, MTU, Service Discovery – und die
        // Verbindung danach wieder trennen (Handle 0x004e endet mit einem Error Response).
        updatePhase(EnrollmentPhase.MTU_REQUEST, "Fordere MTU 517 an (Probe-Verbindung) …")
        var probedService: BluetoothGattService? = probeLink(connectedGatt, "Probe-Verbindung")

        // ── Step 1b: iPhone-Muster – trennen, neu verbinden, dann LE-bonden ─────────
        if (PROBE_RECONNECT_BEFORE_BOND) {
            appendLog(
                "▶ iPhone-Muster: Probe-Verbindung trennen, neu verbinden, dann LE-bonden " +
                    "(Capture: Handle 0x004e → 0x0051, SMP vor dem 0xFD44-Austausch)."
            )
            try {
                connectedGatt.disconnect()
                connectedGatt.close()
            } catch (_: Exception) {
            }
            // Der absichtliche Disconnect setzt linkLost – für die neue Verbindung zurücksetzen.
            linkLost = false
            delay(PROBE_RECONNECT_DELAY_MS)

            connectedGatt = connectGatt(device)
            gatt = connectedGatt
            appendLog("✔ GATT erneut verbunden (2. Verbindung)")
            requestHighPriority(connectedGatt, "2. Verbindung")
            probedService = probeLink(connectedGatt, "2. Verbindung")

            if (!BOND_IN_PROBE_BRANCH) {
                appendLog(
                    "ℹ Bonding im Probe-Pfad übersprungen (BOND_IN_PROBE_BRANCH=false): " +
                        "createBond(TRANSPORT_LE) erzeugt laut bluetoothd-Log trotzdem einen " +
                        "BR/EDR-Bond (link_key_type=0x7), und das SMP-Pairing ändert an der " +
                        "116-Byte-Antwort nichts."
                )
            } else if (device.bondState != BluetoothDevice.BOND_BONDED) {
                updatePhase(EnrollmentPhase.BONDING, "Bonding (SMP) vor dem 0xFD44-Austausch …")
                if (ensureBonded(device)) {
                    appendLog("✔ Bonding/Encryption aktiv (bondState=${bondStateName(device.bondState)})")
                    requestHighPriority(connectedGatt, "nach BOND_BONDED")
                } else {
                    appendLog("⚠ Bonding fehlgeschlagen – fahre ohne Encryption fort")
                }
            } else {
                appendLog("✔ Gerät ist bereits gebondet – SMP-Schritt entfällt")
            }

            // Der Bond kann den Link neu aushandeln → erneut verbinden, falls nötig.
            if (lastConnectionState != BluetoothProfile.STATE_CONNECTED) {
                appendLog(
                    "ℹ Link nach Bonding getrennt (${deviceStateName(lastConnectionState)}) – verbinde erneut …"
                )
                try {
                    connectedGatt.close()
                } catch (_: Exception) {
                }
                linkLost = false
                connectedGatt = connectGatt(device)
                gatt = connectedGatt
                appendLog("✔ GATT erneut verbunden (nach Bonding)")
                requestHighPriority(connectedGatt, "nach Bonding-Reconnect")
                probedService = probeLink(connectedGatt, "nach Bonding")
            }
        } else if (BOND_BEFORE_ENROLLMENT) {
            updatePhase(EnrollmentPhase.BONDING, "Prüfe Bonding (bondState=${bondStateName(device.bondState)}) …")
            if (ensureBonded(device)) {
                appendLog("✔ Bonding/Encryption aktiv (bondState=${bondStateName(device.bondState)})")
                requestHighPriority(connectedGatt, "direkt nach BOND_BONDED")
            } else {
                appendLog("⚠ Gerät ist nicht gebondet – CCCD-Writes können mit status=14/5/15 scheitern")
            }
            if (lastConnectionState != BluetoothProfile.STATE_CONNECTED) {
                appendLog(
                    "ℹ LE-Link nach Bonding nicht verbunden (${deviceStateName(lastConnectionState)}) – verbinde erneut …"
                )
                try {
                    connectedGatt.close()
                } catch (_: Exception) {
                }
                linkLost = false
                connectedGatt = connectGatt(device)
                gatt = connectedGatt
                appendLog("✔ GATT erneut verbunden")
                probedService = probeLink(connectedGatt, "nach Bonding")
            }
        } else {
            appendLog("ℹ Bonding übersprungen (BOND_BEFORE_ENROLLMENT=false, PROBE_RECONNECT_BEFORE_BOND=false).")
        }

        // ── Step 1c: Service 0xFD44 auflösen ──────────────────────────────────────
        val service = probedService
            ?: connectedGatt.getService(FIND_MY_SERVICE_UUID)
            ?: run {
                val found = connectedGatt.services.joinToString { it.uuid.toString() }
                throw IllegalStateException("Service 0xFD44 nicht gefunden! Gefundene Services: [$found]")
            }

        appendLog("✔ Service 0xFD44 gefunden (${service.characteristics.size} Characteristics):")
        service.characteristics.forEach { c ->
            appendLog("  • ${c.uuid} (instanceId=${c.instanceId}, props=0x${c.properties.toString(16)})")
        }

        val char01 = service.getCharacteristic(CHAR_01_UUID)
            ?: throw IllegalStateException("Characteristic 4f860001-... nicht gefunden")
        val char02 = service.getCharacteristic(CHAR_02_UUID)

        // ── Step 1d: CCCD-Read + Write auf 4f860001 (mit Fallback-Probe) ────────────
        updatePhase(EnrollmentPhase.ENABLE_CCCD, "Aktiviere Indications auf 4f860001 …")
        val cccdStatus = enableIndications(connectedGatt, char01)
        if (cccdStatus == BluetoothGatt.GATT_SUCCESS) {
            appendLog("✔ CCCD (ENABLE_INDICATION_VALUE) auf 4f860001 geschrieben")
        } else {
            appendLog("✖ CCCD-Write auf 4f860001 fehlgeschlagen: status=$cccdStatus (${gattStatusName(cccdStatus)})")
            probeAllCccdWrites(connectedGatt, service)
            throw IllegalStateException(
                "CCCD-Write auf 4f860001 fehlgeschlagen (status=$cccdStatus – ${gattStatusName(cccdStatus)})"
            )
        }

        // Step 1e: iPhone-Muster – CONNECT_PRIORITY_LIST über AACP, direkt vor dem BLE-Austausch.
        notifyConnectPriorityList(macAddress)

        // Step 2: Initiate Pairing [01 0B 01]
        updatePhase(EnrollmentPhase.INITIATE_PAIRING, "Sende Initiate Pairing [01 0B 01] …")
        logHex("TX→", "4f860001/init", INITIATE_PAIRING_CMD)
        writeCharacteristic(connectedGatt, char01, INITIATE_PAIRING_CMD)
        appendLog("✔ Initiate Pairing gesendet")

        // Step 3: Receive AirPods initial response / attestation (e.g., 01 0C 01 ...)
        updatePhase(EnrollmentPhase.RECEIVING_ATTESTATION, "Empfange Indications von 4f860001 …")
        val firstMessage = receiveReassembledIndication(
            expectedUuid = CHAR_01_UUID,
            firstFragmentTimeoutMs = 10_000,
            interFragmentTimeoutMs = 600
        )
        if (firstMessage != null) {
            logReassembled("4f860001/step3-1", firstMessage)
            analyzeIndicationPayload("Step 3 (Init-Antwort)", firstMessage.reassembled)
            // Für den Zustands-Re-Check die Rohgröße einschließlich des einen ATT-Framing-Bytes
            // aufbewahren; die Analyse selbst nutzt weiterhin den deframten Payload.
            lastInitResponse = firstMessage.rawConcatenated.copyOf()

            // Vorab-Prüfung: Antwortet der AirPods überhaupt?
            val initLen = firstMessage.rawConcatenated.size
            if (initLen < EXPECTED_INIT_RESPONSE_MIN_SIZE) {
                appendLog("⚠ Die Antwort auf 01 0B 01 ist unerwartet kurz ($initLen B).")
                appendLog(
                    "  ℹ Erwartet werden ~116 B Geräteinformation (Seriennummern + RPA). " +
                        "Die eigentliche Attestation folgt erst auf den 00 01 F6-Block."
                )
            } else {
                appendLog(
                    "✔ Init-Antwort empfangen ($initLen B) – entspricht dem iPhone-Capture " +
                        "(dort ebenfalls 116 B). Die Attestation folgt auf den 00 01 F6-Block."
                )
            }

            // Some firmware versions push a second multi-fragment attestation block immediately after 01 0C 01
            val followUp = receiveReassembledIndication(
                expectedUuid = CHAR_01_UUID,
                firstFragmentTimeoutMs = 800,
                interFragmentTimeoutMs = 600
            )
            if (followUp != null) {
                logReassembled("4f860001/step3-2", followUp)
                analyzeIndicationPayload("Step 3 (Attestation)", followUp.reassembled)
            }
        } else {
            appendLog("⚠ Keine Indication innerhalb von 10 s nach 01 0B 01 empfangen")
        }

        // Step 4: Send Pairing Payload (Mode A or Mode B)
        // Ab hier wird nur der eigentliche Payload-Dialog vermessen; Init/Service-Discovery
        // bleiben getrennt, damit OUTBOUND und INBOUND nicht vermischt werden.
        enrollmentTracePackets.clear()
        updatePhase(EnrollmentPhase.SENDING_PAYLOAD, "Sende Pairing-Payload ($mode) …")
        // Die AirPods ziehen das Interval nach dem Pairing-Austausch wieder auf ~2 s hoch
        // (Log: CCCD-Write 25 ms, aber frag#0 dann 3619 ms). Vor dem Bulk-Transfer deshalb
        // erneut HIGH anfordern und kurz wirken lassen.
        requestHighPriority(connectedGatt, "vor dem Payload-Versand")
        delay(300)
        ensureLinkAlive("SENDING_PAYLOAD")
        var replayCommitTail: ByteArray? = null
        when (mode) {
            EnrollmentMode.UNSIGNED_TEST -> {
                val (initBody, _) = buildUnsignedTestPayloads()

                // Phase 4b kommt jetzt aus dem Capture – **kein Null-Padding** mehr.
                //
                // Das ist das eigentliche Experiment: 4a trägt eigene P-224-Keys, 4b den
                // vollständigen aufgezeichneten Block (1.626 B). Kommt trotzdem die Quittung
                // `01 03 01 …`, ist die Bindung zwischen 4a und 4b schwach – dann lassen sich
                // eigene Keys provisionieren. Bleibt sie aus, ist sie stark und der BLE-Pfad
                // ist damit erledigt; es bleibt nur CloudKit.
                val capturedRaw = run {
                    val packets = resolveReplayPayloadPackets(
                        customHexPayload,
                        customBinaryPayload,
                        useBundledReplayPayload = false
                    )
                    val buf = ByteArray(packets.sumOf { it.size })
                    var off = 0
                    packets.forEach { p -> p.copyInto(buf, off); off += p.size }
                    buf
                }
                val capturedPayload = FindMyReplayPayload.parse(capturedRaw)
                replayCommitTail = capturedPayload.commitTail
                val testBlobBody = capturedPayload.phase4bFramed

                // Phase 4a: Send 00 01 F6 ... block framed with 0x00 / 0x01 fragment byte -> starts with 00 00 01 F6 ...
                val initChunks = chunkPayload(initBody, prefixFraming = true)
                appendLog("Sende Phase-4a Block (00 00 01 F6 …, ${initBody.size} B Payload in ${initChunks.size} Fragment(en)):")
                initChunks.forEachIndexed { idx, chunk ->
                    logHex("TX→", "4f860001/f6#$idx", chunk)
                    writeCharacteristic(connectedGatt, char01, chunk)
                }

                // Wait for AirPods BAA Attestation (~1762 B across fragments starting with 00 01 01 ...)
                updatePhase(EnrollmentPhase.RECEIVING_ATTESTATION, "Warte auf AirPods-Attestation (nach 00 00 01 F6) …")
                val attestationResp = receiveReassembledIndication(
                    expectedUuid = CHAR_01_UUID,
                    firstFragmentTimeoutMs = 10_000,
                    interFragmentTimeoutMs = 700
                )
                if (attestationResp != null) {
                    logReassembled("4f860001/attestation", attestationResp)
                    analyzeIndicationPayload("AirPods Attestation", attestationResp.reassembled)
                } else {
                    appendLog("⚠ Keine Attestation-Indication nach 00 00 01 F6 (Timeout)")
                }

                // Der Capture-4b-Block ist nach dem HCI-Vergleich eine eingehende
                // Geräteantwort (1626 B), kein ausgehender Write. Der echte Apple-Host sendet
                // an dieser Stelle einen separaten 1762-B-Block, der noch dynamisch erzeugt
                // werden muss. Deshalb wird der 1626-B-Block nicht fälschlich zurückgesendet.
                appendLog(
                    "⏸ Unsigned-Test: Capture-4b (${testBlobBody.size} B) als INBOUND markiert; " +
                        "OUTBOUND-Block mit ${FindMyReplayPayload.REFERENCE_OUTBOUND_PAIRING_BYTES} B fehlt noch."
                )
            }

            EnrollmentMode.REPLAY_PAYLOAD -> {
                val payloadPackets = resolveReplayPayloadPackets(
                    customHexPayload,
                    customBinaryPayload,
                    useBundledReplayPayload
                )
                // Die Aufzeichnung enthält ZWEI gerahmte Blöcke:
                //   0..277   : Phase-4a  `00 01 F6`  (Framing 00 am Anfang, 01 am Ende)
                //   278..END : Phase-4b  `02 01 04`  (Framing 00 bei 278, Header ab 279)
                // Im iPhone-Flow kommt zwischen beiden eine Antwort der AirPods. Deshalb hier
                // an der echten Blockgrenze teilen und dazwischen auf die Indication warten.
                val raw = ByteArray(payloadPackets.sumOf { it.size })
                var writeOffset = 0
                payloadPackets.forEach { chunk ->
                    chunk.copyInto(raw, writeOffset)
                    writeOffset += chunk.size
                }

                val splitAt = replaySplitIndex(raw)
                if (splitAt <= 0) {
                    throw IllegalArgumentException(
                        "Replay-Payload enthält keinen gültigen Phase-4b-Marker 02 01 04"
                    )
                } else {
                    val parsedPayload = FindMyReplayPayload.parse(raw)
                    replayCommitTail = parsedPayload.commitTail
                    val partA = parsedPayload.phase4aFramed
                    val partB = parsedPayload.phase4bFramed
                    appendLog(
                        "ℹ Replay geteilt: Profil=${parsedPayload.profile}, " +
                            "Phase-4a=${partA.size} B, Phase-4b=${partB.size} B, " +
                            "Tail=${parsedPayload.commitTail?.size ?: 0} B"
                    )

                    // iPhone-Capture: vor Phase 4a wird der CCCD erneut beschrieben
                    // (Handle 0x0014 = 0x0002, t = 155,631 s) – unmittelbar nach der
                    // 116-Byte-Antwort und vor dem 00 00 01 F6-Block.
                    rearmIndications(connectedGatt, char01, "vor Phase-4a")

                    sendCapturedBlock(connectedGatt, char01, partA, "4a")
                    ensureLinkAlive("nach Phase-4a")

                    updatePhase(
                        EnrollmentPhase.RECEIVING_ATTESTATION,
                        "Warte auf Antwort nach Replay-Phase-4a …"
                    )
                    val partAResp = receiveReassembledIndication(
                        expectedUuid = CHAR_01_UUID,
                        firstFragmentTimeoutMs = 15_000,
                        interFragmentTimeoutMs = 700
                    )
                    if (partAResp != null) {
                        logReassembled("4f860001/replay-4a-resp", partAResp)
                        analyzeIndicationPayload("Replay Phase-4a", partAResp.reassembled)

                        // Entscheidende Prüfung: die AirPods schicken in ihrer Attestation ein
                        // 52-Byte-Geräte-ID-Feld (A2 36 04 34 + 52 B). Steht dasselbe Feld im
                        // Capture-Payload, gehört die Aufzeichnung zu genau diesem Pairing und ist
                        // damit überhaupt erst wiederverwendbar.
                        val attestationId = extractDeviceIdentifier(partAResp.reassembled)
                        if (attestationId != null) {
                            if (containsBytes(raw, attestationId)) {
                                appendLog(
                                    "✔ Geräte-ID in Attestation und Payload identisch – " +
                                        "der Capture passt zu genau diesen AirPods."
                                )
                            } else {
                                appendLog(
                                    "⚠ Geräte-ID aus der Attestation kommt im Payload NICHT vor – " +
                                        "Capture gehört zu einem anderen Pairing."
                                )
                                appendLog("  Attestation-Geräte-ID: vorhanden, Wert redigiert")
                            }
                        } else {
                            appendLog("ℹ Geräte-ID-Feld (36 04 34 + 52 B) in der Attestation nicht gefunden.")
                        }
                    } else {
                        appendLog(
                            "⚠ Keine Antwort auf Replay-Phase-4a (Timeout) – " +
                                "die AirPods akzeptieren den aufgezeichneten 00 01 F6-Block nicht."
                        )
                    }
                    ensureLinkAlive("nach Replay-Phase-4a-Antwort")

                    // Die 1762 B oben sind die AirPods-Antwort auf 4a. Danach folgt
                    // im Host-Ablauf der aufgezeichnete 1626-B-Block als 4b-Write.
                    rearmIndications(connectedGatt, char01, "vor Phase-4b")
                    sendCapturedBlock(connectedGatt, char01, partB, "4b")
                    appendLog(
                        "✔ Replay-Phase-4b gesendet: ${partB.size} B; " +
                            "warte anschließend auf die Geräteantwort."
                    )
                }
            }
        }
        appendLog("✔ Pairing-Payload komplett gesendet")

        // Wait for attestation / status indication after pairing payload
        updatePhase(EnrollmentPhase.WAITING_PAYLOAD_RESPONSE, "Warte auf Antwort-Indication nach Payload …")
        val postPayload1 = receiveReassembledIndication(
            expectedUuid = CHAR_01_UUID,
            firstFragmentTimeoutMs = 20_000,
            interFragmentTimeoutMs = 700
        )
        if (postPayload1 != null) {
            logReassembled("4f860001/post-payload-1", postPayload1)
            analyzeIndicationPayload("Step 4 (Payload-Antwort)", postPayload1.reassembled)

            // Check if another indication follows (e.g., error or confirmation)
            val postPayload2 = receiveReassembledIndication(
                expectedUuid = CHAR_01_UUID,
                firstFragmentTimeoutMs = 1_500,
                interFragmentTimeoutMs = 600
            )
            if (postPayload2 != null) {
                logReassembled("4f860001/post-payload-2", postPayload2)
                analyzeIndicationPayload("Step 4 (Folge-Antwort)", postPayload2.reassembled)
            }
        } else {
            appendLog("⚠ Keine Antwort-Indication nach Pairing-Payload (Timeout)")
        }

        // Der iPhone-Capture-Tail ist im aktuellen iPad-Asset nicht angehängt.
        // Für den expliziten Replay-Test verwenden wir deshalb den bytegenau bekannten
        // 7-Byte-Tail und kennzeichnen ihn als Fallback. Das Ergebnis bleibt experimentell.
        val commitTailToSend = replayCommitTail ?: if (mode == EnrollmentMode.REPLAY_PAYLOAD) {
            FindMyReplayPayload.COMMIT_TAIL.copyOf()
        } else {
            null
        }
        commitTailToSend?.let { commitTail ->
            updatePhase(
                EnrollmentPhase.WAITING_PAYLOAD_RESPONSE,
                "Sende Commit-Tail …"
            )
            logHex("TX→", "4f860001/commit", commitTail)
            try {
                writeCharacteristic(connectedGatt, char01, commitTail)
                appendLog(
                    if (replayCommitTail != null) {
                        "✔ Capture-Commit-Tail gesendet"
                    } else {
                        "✔ iPhone-Commit-Tail-Fallback gesendet (7 B)"
                    }
                )
            } catch (e: Exception) {
                appendLog("⚠ Commit-Tail fehlgeschlagen: ${e.message}")
            }
            delay(3_000)
        } ?: appendLog("ℹ Kein Commit-Tail für diesen Modus – kein Nachlauf gesendet")

        val traceSummary = FindMyEnrollmentTrace.summarize(enrollmentTracePackets)
        appendLog(
            "Trace Pairing-Dialog: OUT=${traceSummary.outboundValueSizes.joinToString("/")} " +
                "(${traceSummary.outboundBytes} B), IN=${traceSummary.inboundValueSizes.joinToString("/")} " +
                "(${traceSummary.inboundBytes} B)"
        )
        if (!traceSummary.matchesReferencePairingShape) {
            appendLog(
                "⚠ Die Laufzeit-Richtung/Längenstruktur entspricht nicht exakt den " +
                    "beiden Apple-Referenz-Captures. Das ist kein Beweis für ein erfolgreiches Enrollment."
            )
        } else {
            appendLog("✔ Richtung/Längenstruktur entspricht dem Apple-Referenz-Enrollment")
        }

        // Step 5: Indications auf allen weiteren 0xFD44-Characteristics aktivieren
        // (im letzten Lauf vorhanden: 4f860002, 4f860004, 4f860006).
        // Die Config-Writes laufen auf 4f860002; die übrigen liefern Status-/Abschluss-Indications.
        if (linkLost) {
            appendLog(
                "✖ LE-Link wurde vom Peer beendet – CCCD-Aktivierung und Config-Writes werden übersprungen."
            )
        }
        updatePhase(
            EnrollmentPhase.CONFIG_WRITES,
            "Aktiviere Indications auf allen 0xFD44-Characteristics …"
        )
        service.characteristics.forEach { ch ->
            if (ch.uuid == CHAR_01_UUID) return@forEach
            val supportsIndicate =
                ch.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
            val supportsNotify =
                ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            if (!supportsIndicate && !supportsNotify) {
                appendLog("ℹ ${ch.uuid.shortLabel()}: keine Indicate/Notify-Property – übersprungen")
                return@forEach
            }
            val status = enableIndications(connectedGatt, ch)
            appendLog(
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    "✔ Indications aktiviert auf ${ch.uuid.shortLabel()}  " +
                        "[${componentLabel(ch.uuid)}]"
                } else {
                    "⚠ Indications auf ${ch.uuid.shortLabel()} fehlgeschlagen: " +
                        "status=$status (${gattStatusName(status)})"
                }
            )
        }

        // Step 6: Configuration Writes on 4f860002 (nicht Teil des iPhone-Flows, siehe Konstante)
        if (char02 != null && CONFIG_WRITES_ENABLED) {
            updatePhase(EnrollmentPhase.CONFIG_WRITES, "Konfigurations-Writes auf 4f860002 …")
            var configFailed = 0
            for ((index, configCmd) in CONFIG_STEP_WRITES.withIndex()) {
                logHex("TX→", "4f860002/cfg#$index", configCmd)
                try {
                    writeCharacteristic(connectedGatt, char02, configCmd)
                } catch (e: Exception) {
                    appendLog("✖ Config #$index fehlgeschlagen: ${e.message}")
                    if (isAuthorizationFailure(e)) {
                        appendLog(
                            "  ℹ GATT_INSUFFICIENT_AUTHORIZATION: die AirPods verlangen eine " +
                                "autorisierte Verbindung (authenticated bond). Unser LE-Bond ist " +
                                "Just Works (key_type 0x33, ohne LENC) – deshalb trennt der Peer."
                        )
                        appendLog(
                            "  ℹ Diese Writes sind NICHT Teil des iPhone-Flows: dort geht kein " +
                                "einziger Write auf Handle 0x0016 (4f860002). Zum Auswerten daher " +
                                "mit CONFIG_WRITES_ENABLED=false wiederholen."
                        )
                    }
                    appendLog("  ℹ Breche Config-Writes ab – Nachlauf sammelt trotzdem alle Indications")
                    configFailed = CONFIG_STEP_WRITES.size - index
                    break
                }

                val cfgResp = receiveReassembledIndication(
                    expectedUuid = CHAR_02_UUID,
                    firstFragmentTimeoutMs = 5_000,
                    interFragmentTimeoutMs = 400
                )
                if (cfgResp != null) {
                    logReassembled("4f860002/cfg#$index-resp", cfgResp)
                    analyzeIndicationPayload("Config #$index", cfgResp.reassembled)
                } else {
                    appendLog("⚠ Config #$index: Keine Indication-Antwort (Timeout)")
                }
            }
            appendLog(
                if (configFailed == 0) "✔ Alle ${CONFIG_STEP_WRITES.size} Config-Writes abgeschlossen"
                else "⚠ Config-Writes mit $configFailed Fehler(n) abgebrochen"
            )
        } else if (char02 == null) {
            appendLog("ℹ Characteristic 4f860002 auf dieser Adresse nicht vorhanden (evtl. nur auf rotierender Adresse nach Pairing)")
        } else {
            appendLog(
                "ℹ Konfigurations-Writes übersprungen (CONFIG_WRITES_ENABLED=false) – im " +
                    "iPhone-Capture geht kein einziger Write auf Handle 0x0016."
            )
        }

        // Step 7: Nachlauf – alle eingehenden Indications/Notifications sammeln.
        // Sie werden bereits im GATT-Callback mit voller Hex-Ausgabe geloggt; hier werden
        // zusätzlich die noch nicht konsumierten Pakete aus dem Kanal ausgegeben.
        updatePhase(
            EnrollmentPhase.COMPLETED,
            "Nachlauf: sammle Indications (${INDICATION_TAIL_MS / 1000} s) …"
        )
        val tailFragments = mutableListOf<IndicationFragment>()
        val tailDeadline = SystemClock.elapsedRealtime() + INDICATION_TAIL_MS
        while (true) {
            val remaining = tailDeadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            val fragment = withTimeoutOrNull(remaining) { indicationChannel.receive() } ?: break
            tailFragments.add(fragment)
        }
        appendLog(
            "══ Nachlauf beendet: ${tailFragments.size} weitere Indication(s) nach dem letzten Write ══"
        )
        tailFragments.forEach { fragment ->
            logHex("RX←TAIL", fragment.characteristicUuid.shortLabel(), fragment.value)
        }
        val totals = synchronized(receivedPacketCounters) { receivedPacketCounters.toMap() }
        if (totals.isEmpty()) {
            appendLog("ℹ Es wurde überhaupt keine Indication/Notification empfangen.")
        } else {
            appendLog(
                "ℹ Empfangene Pakete gesamt: " +
                    totals.entries.joinToString(", ") { "${it.key}=${it.value}" }
            )
        }
        // Step 7b: Zustands-Re-Check – hat sich das Verhalten von 4f860001 geändert?
        // Das ist die einzige direkt messbare Rückmeldung darüber, ob die AirPods den
        // Enrollment-Zustand übernommen haben: ein bereits gekoppeltes Gerät antwortet auf
        // 01 0B 01 anders als ein ungekoppeltes.
        val initReference = lastInitResponse
        if (!linkLost && initReference != null) {
            appendLog("▶ Re-Check: sende [01 0B 01] erneut und vergleiche die Antwort …")
            try {
                writeCharacteristic(connectedGatt, char01, INITIATE_PAIRING_CMD)
                val again = receiveReassembledIndication(
                    expectedUuid = CHAR_01_UUID,
                    firstFragmentTimeoutMs = 10_000,
                    interFragmentTimeoutMs = 700
                )
                if (again != null) {
                    logReassembled("4f860001/init-again", again)
                    val againRaw = again.rawConcatenated
                    if (againRaw.contentEquals(initReference)) {
                        reCheckResult = "unverändert (${againRaw.size} B)"
                        appendLog(
                            "ℹ Antwort unverändert (${againRaw.size} B) – die AirPods melden " +
                                "denselben Zustand wie vor dem Enrollment."
                        )
                    } else {
                        reCheckResult = "GEÄNDERT (${initReference.size} B → ${againRaw.size} B)"
                        appendLog(
                            "✔ Antwort hat sich geändert (${initReference.size} B → " +
                                "${againRaw.size} B) – der Zustand der AirPods ist jetzt anders!"
                        )
                        logHex("RX←VORHER", "init", initReference)
                        logHex("RX←NACHHER", "init", againRaw)
                    }
                } else {
                    reCheckResult = "keine Antwort"
                    appendLog("⚠ Re-Check: keine Antwort auf das erneute 01 0B 01")
                }
            } catch (e: Exception) {
                val message = e.message ?: "unbekannt"
                if (message.contains("status=3 ") || message.contains("WRITE_NOT_PERMITTED")) {
                    // Das ist kein technischer Fehler, sondern eine Zustandsänderung:
                    // vor dem Pairing-Block war derselbe Write erlaubt.
                    reCheckResult = "Write nicht mehr erlaubt (status=3)"
                    appendLog(
                        "ℹ Re-Check: `01 0B 01` wird jetzt mit GATT_WRITE_NOT_PERMITTED abgelehnt – " +
                            "vor dem Pairing-Block war derselbe Write erlaubt. Das ist eine " +
                            "**Zustandsänderung** der AirPods, kein Fehler."
                    )
                    appendLog(
                        "  ℹ Die Characteristic 4f860001 ist nach dem Pairing-Block schreibgeschützt; " +
                            "ein erneuter Zustandsvergleich ist auf dieser Verbindung nicht mehr möglich."
                    )
                } else {
                    reCheckResult = "fehlgeschlagen: $message"
                    appendLog("⚠ Re-Check fehlgeschlagen: $message")
                }
            }
        }

        // Step 8: Link trennen, damit die AirPods wieder frei advertisen, und danach prüfen,
        // ob sie Find My (Typ 0x12) senden.
        updatePhase(EnrollmentPhase.COMPLETED, "Trenne Link für die Find-My-Verifikation …")
        try {
            connectedGatt.disconnect()
            connectedGatt.close()
            gatt = null
        } catch (_: Exception) {
        }
        linkLost = false
        delay(2_000)

        updatePhase(
            EnrollmentPhase.COMPLETED,
            "Prüfe auf DULT-Beacon (${FINDMY_VERIFY_SCAN_MS / 1000} s Scan) …"
        )
        findMyAdvertisementFound = scanForFindMyAdvertisement(FINDMY_VERIFY_SCAN_MS)

        // Abschluss-Zusammenfassung: die vier entscheidenden Messgrößen auf einen Blick.
        appendLog("════════════ ERGEBNIS ════════════")
        appendLog(
            "  Init-Antwort 01 0B 01 : ${lastInitResponse?.size ?: 0} B " +
                "(iPhone-Referenz 116 B)"
        )
        if ((lastInitResponse?.size ?: 0) < EXPECTED_INIT_RESPONSE_MIN_SIZE) {
            appendLog("    → Antwort unerwartet kurz")
        } else {
            appendLog("    → Geräteinfo-Antwort, wie erwartet (kein Fehler)")
        }
        appendLog("  Zustands-Re-Check     : $reCheckResult")
        appendLog(
            "  DULT-Beacon (0xFCB2)  : " +
                when (findMyAdvertisementFound) {
                    true ->
                        "GEFUNDEN (Netzwerk Apple) – fluechtig: nur wenige Minuten nach dem " +
                            "Enrollment, dann dauerhaft weg"
                    false -> "nicht im Scanfenster – entweder bereits abgeklungen oder verpasst"
                    null -> "uebersprungen"
                }
        )
        appendLog("══════════════════════════════════")

        appendLog("✔ Enrollment-Sequenz abgeschlossen")
    }

    // ────────────────────────── Mode A & Mode B Payloads ─────────────────────────────

    /**
     * Mode A: Generate local NIST P-224 {d, P} + 32-byte SK0 and assemble:
     *  1) the 276-byte 00 01 F6 ... initiation body (with 0x00/0x01 framing -> starts with 00 00 01 F6 ...)
     *  2) the ~1914-byte unsigned 02 01 04 ... pairing body (with 0x00/0x01 framing -> starts with 00 02 01 04 ...)
     *
     * Uses pure BigInteger EC arithmetic over FIPS 186-4 secp224r1 so it never fails on Android
     * builds where Conscrypt/BoringSSL removed secp224r1 from KeyPairGenerator.
     */
    private fun buildUnsignedTestPayloads(): Pair<ByteArray, ByteArray> {
        appendLog("Erzeuge lokales NIST P-224 Schlüsselpaar {d, P} & 32-Byte SK0 …")

        val keyPair = NistP224.generateKeyPair()
        val sk0 = ByteArray(32).also { SecureRandom().nextBytes(it) }

        logHex("KEY", "P-224 d (priv, 28B)", keyPair.privateD)
        logHex("KEY", "P-224 P (uncompressed 04||X||Y, 57B)", keyPair.publicUncompressed)
        logHex("KEY", "SK0 (32B)", sk0)

        // 1) 00 01 F6 ... initiation body (276 B -> 278 B framed across 2 fragments at MTU 247)
        val initOut = ByteArrayOutputStream()
        initOut.write(byteArrayOf(0x00, 0x01, 0xF6.toByte()))
        initOut.write(keyPair.publicXY)
        initOut.write(sk0)
        val initRemaining = 276 - initOut.size()
        if (initRemaining > 0) {
            initOut.write(ByteArray(initRemaining))
        }
        val initBody = initOut.toByteArray()

        // 2) ~1914-byte unsigned pairing body (02 01 04 ... without Apple BAA signature)
        val blobOut = ByteArrayOutputStream()
        blobOut.write(byteArrayOf(0x02, 0x01, 0x04))
        blobOut.write(keyPair.publicXY)
        blobOut.write(sk0)
        val blobRemaining = 1914 - blobOut.size()
        if (blobRemaining > 0) {
            blobOut.write(ByteArray(blobRemaining))
        }
        val testBlobBody = blobOut.toByteArray()

        appendLog("✔ Unsigned Test-Payloads gebaut: init=${initBody.size} B, blob=${testBlobBody.size} B")
        return initBody to testBlobBody
    }

    /**
     * Mode B: Resolve replay payload from custom hex input, picked binary, or assets/.
     * The returned entries are concatenated later; source ATT boundaries are preserved until
     * the capture parser restores the original 244-byte values.
     */
    private fun resolveReplayPayloadPackets(
        customHexPayload: String?,
        customBinaryPayload: ByteArray?,
        useBundledReplayPayload: Boolean
    ): List<ByteArray> {
        if (useBundledReplayPayload) {
            val data = context.assets.open("replay_payload.bin").use { it.readBytes() }
            appendLog("✔ Verwende eingebautes Replay-Payload assets/replay_payload.bin (${data.size} Bytes)")
            describeReplayPayload(data)
            return listOf(data)
        }

        if (customBinaryPayload != null && customBinaryPayload.isNotEmpty()) {
            appendLog("✔ Verwende ausgewählte Binärdatei (${customBinaryPayload.size} Bytes)")
            return listOf(customBinaryPayload.copyOf())
        }

        if (!customHexPayload.isNullOrBlank()) {
            val lines = customHexPayload.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }

            if (lines.size > 1) {
                appendLog("✔ Verwende ${lines.size} manuelle Hex-Pakete aus Eingabefeld")
                return lines.map { line -> parseHexString(line) }
            } else {
                val raw = parseHexString(customHexPayload)
                appendLog("✔ Verwende Custom-Hex-Payload (${raw.size} Bytes)")
                return listOf(raw)
            }
        }

        // Try assets/ binary & hex files
        val binCandidates = listOf(
            "replay_payload.bin",
            "findmy_enrollment_payload.bin",
            "findmy_replay.bin",
            "enrollment_payload.bin"
        )
        for (name in binCandidates) {
            try {
                val data = context.assets.open(name).use { it.readBytes() }
                appendLog("✔ Replay-Payload aus assets/$name geladen (${data.size} Bytes)")
                describeReplayPayload(data)
                return listOf(data)
            } catch (_: Exception) {
            }
        }

        val hexCandidates = listOf(
            "replay_payload.hex",
            "findmy_enrollment_payload.hex",
            "findmy_replay.hex",
            "enrollment_payload.hex"
        )
        for (name in hexCandidates) {
            try {
                val text = context.assets.open(name).bufferedReader().use { it.readText() }
                val lines = text.lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                appendLog("✔ Replay-Payload aus assets/$name geladen (${lines.size} Zeile(n))")
                return if (lines.size > 1) {
                    lines.map { parseHexString(it) }
                } else {
                    listOf(parseHexString(text))
                }
            } catch (_: Exception) {
            }
        }

        throw IllegalStateException(
            "Kein Replay-Payload vorhanden! Bitte Hex-Payload eingeben, Datei wählen oder " +
                "assets/replay_payload.bin (.hex) ablegen."
        )
    }

    /**
     * Effektive ATT-Payload-Größe pro Write: ausgehandelte MTU - 3 Byte ATT-Header,
     * begrenzt auf das BLE-Maximum von 512 Byte und nie kleiner als 20 Byte.
     */
    private fun effectiveAttPayloadSize(): Int = (negotiatedMtu - 3).coerceIn(20, MAX_ATT_PAYLOAD)

    /**
     * Liest das 52-Byte-Geräte-ID-Feld aus **der AirPods-Attestation**.
     *
     * In der Attestation ist es als `A2 36 04 34` + 52 Byte eingepackt, im iPhone-Payload
     * dagegen als `BF 87 68 36 04 34` + 52 Byte (Apple-Extension 1.2.840.113635.100.8.3).
     * Gemeinsam ist nur `36 04 34` – deshalb wird der Wert aus der Attestation gezogen und
     * anschließend als Ganzes im Payload gesucht.
     */
    private fun extractDeviceIdentifier(attestation: ByteArray): ByteArray? {
        val marker = byteArrayOf(0x36, 0x04, 0x34)
        val candidates = findAllOccurrences(attestation, marker)
        for (index in candidates) {
            val start = index + marker.size
            if (start + 52 > attestation.size) continue
            val value = attestation.copyOfRange(start, start + 52)
            // Plausibilität: eine Geräte-ID ist nicht komplett null.
            if (value.any { it != 0.toByte() }) return value
        }
        return null
    }

    /**
     * Liefert den Byte-Offset, an dem der Phase-4b-Block im Replay-Payload beginnt.
     *
     * Der `02 01 04`-Header steht bei Offset 279; direkt davor liegt das 0x00-Framing-Byte
     * des ersten Fragments, also beginnt Phase-4b bei 278 und Phase-4a endet bei 277.
     *
     * @return Offset des Blockanfangs von Phase-4b, oder -1 wenn kein Marker vorhanden ist.
     */
    private fun replaySplitIndex(data: ByteArray): Int {
        val marker = findAllOccurrences(data, byteArrayOf(0x02, 0x01, 0x04)).firstOrNull()
            ?: return -1
        return if (marker > 0) marker - 1 else -1
    }

    /**
     * Schreibt den CCCD von `4f860001` erneut auf `0x0002` (Indication).
     *
     * Das iPhone im Capture macht das **dreimal**, jeweils vor einem eigenen Block:
     * ```text
     * t = 155,502  CCCD 0x0014 = 0x0002   vor `01 0b 01`
     * t = 155,631  CCCD 0x0014 = 0x0002   vor Phase-4a
     * t = 161,783  CCCD 0x0014 = 0x0002   vor Phase-4b
     * ```
     * Der Wert ist immer identisch (`0x0002` = Indication, keine Notification). Unsere
     * Implementierung setzte ihn bisher nur einmal – diese Nachschaltung macht die Sequenz
     * byte-genau. Fehler werden nur protokolliert, nicht geworfen: funktional sind die
     * Indications zu diesem Zeitpunkt bereits aktiv.
     */
    private suspend fun rearmIndications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        label: String
    ) {
        val status = try {
            enableIndications(gatt, characteristic)
        } catch (e: Exception) {
            appendLog("  ℹ CCCD-Neuschaltung ($label) fehlgeschlagen: ${e.message}")
            return
        }
        appendLog(
            if (status == BluetoothGatt.GATT_SUCCESS)
                "  ✔ CCCD erneut aktiviert ($label, 0x0002)"
            else
                "  ℹ CCCD-Neuschaltung ($label): status=$status (${gattStatusName(status)})"
        )
    }

    /** Sends a captured block using the original 244-byte ATT value boundaries. */
    private suspend fun sendCapturedBlock(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        block: ByteArray,
        label: String
    ) {
        check(effectiveAttPayloadSize() >= REPLAY_ATT_VALUE_BYTES) {
            "Replay benötigt MTU 247 (mindestens $REPLAY_ATT_VALUE_BYTES ATT-Nutzbytes), " +
                "aktuell sind nur ${effectiveAttPayloadSize()} verfügbar"
        }
        val fragments = FindMyReplayPayload.fragment(block, REPLAY_ATT_VALUE_BYTES)
        appendLog(
            "Sende Capture-Block [$label], ${block.size} B in ${fragments.size} " +
                "Original-ATT-Fragment(en): ${fragments.joinToString { it.size.toString() }} B"
        )
        fragments.forEachIndexed { index, fragment ->
            logHex("TX→", "4f860001/$label#$index", fragment)
            writeCharacteristic(gatt, characteristic, fragment)
        }
    }

    /** Replay-4b bleibt exakt so fragmentiert wie im ausgewählten Capture. */
    private suspend fun sendReplayPhase4b(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        block: ByteArray
    ) = sendCapturedBlock(gatt, characteristic, block, "4b")

    /** Zerlegt [data] in ATT-Writes passend zur MTU und protokolliert jedes Fragment. */
    private suspend fun sendPayloadChunks(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        data: ByteArray,
        label: String
    ) {
        val chunks = chunkPayload(data)
        appendLog(
            "Sende ${chunks.size} ATT-Fragment(e) [$label], ${data.size} B " +
                "(MTU=$negotiatedMtu → max ${effectiveAttPayloadSize()} B):"
        )
        chunks.forEachIndexed { idx, chunk ->
            logHex("TX→", "4f860001/$label#$idx", chunk)
            writeCharacteristic(gatt, characteristic, chunk)
        }
    }

    /** Sucht alle Vorkommen von [pattern] in [data]. */
    private fun findAllOccurrences(data: ByteArray, pattern: ByteArray): List<Int> {
        if (pattern.isEmpty() || data.size < pattern.size) return emptyList()
        val hits = mutableListOf<Int>()
        for (i in 0..(data.size - pattern.size)) {
            var match = true
            for (j in pattern.indices) {
                if (data[i + j] != pattern[j]) {
                    match = false
                    break
                }
            }
            if (match) hits.add(i)
        }
        return hits
    }

    /** Liefert alle ASCII-Zeichenketten (>= [minLen]) inklusive Offset. */
    private fun asciiStringsIn(data: ByteArray, minLen: Int = 8): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        val sb = StringBuilder()
        var start = 0
        for (i in data.indices) {
            val c = data[i].toInt() and 0xFF
            if (c in 0x20..0x7E) {
                if (sb.isEmpty()) start = i
                sb.append(c.toChar())
            } else {
                if (sb.length >= minLen) out.add(start to sb.toString())
                sb.setLength(0)
            }
        }
        if (sb.length >= minLen) out.add(start to sb.toString())
        return out
    }

    /**
     * Dokumentiert die Struktur des Replay-Payloads, ohne den Inhalt zu protokollieren.
     * Die mitgelieferte Datei ist ein iPad-artiges Capture mit 278 B Phase 4a und 1626 B
     * Phase 4b. Ein iPhone-Capture kann zusätzlich den 7-B-Tail enthalten.
     *
     * Wichtig: der 4b-Block enthält Apple-signiertes Material. Er darf nicht mit fremden
     * Schlüsseln oder Nonces vermischt werden; das würde die Signatur ungültig machen.
     */
    private fun describeReplayPayload(data: ByteArray) {
        appendLog("══ Struktur des Replay-Payloads (${data.size} B) ══")
        appendLog(
            "  Inhalt redigiert; Nicht-Null: erstes=${data.indexOfFirst { it != 0.toByte() }}, " +
                "letztes=${data.indexOfLast { it != 0.toByte() }}"
        )
        // Das vierte Byte des 4a-Blocks ist **nicht** konstant: im iPhone-Capture war es
        // `F6`, im iPad-Capture vom 04.12. `27`. Nur die ersten drei Bytes sind fest.
        // Vorher stand hier exakt `00 01 F6` – bei jedem neueren Payload lief die Prüfung
        // deshalb ins Leere („Phase-4a (00 01 F6): nicht gefunden“), obwohl der Block da war.
        listOf(
            byteArrayOf(0x00, 0x00, 0x01) to "Phase-4a (00 00 01 XX)",
            byteArrayOf(0x02, 0x01, 0x04) to "Phase-4b (02 01 04)"
        ).forEach { (sig, label) ->
            val hits = findAllOccurrences(data, sig)
            appendLog("  $label: ${if (hits.isEmpty()) "nicht gefunden" else "Offset " + hits.joinToString()}")
        }
        val derOffsets = findAllOccurrences(data, byteArrayOf(0x30, 0x82.toByte()))
        appendLog("  X.509/DER-Sequenzen (30 82): ${if (derOffsets.isEmpty()) "keine" else derOffsets.joinToString()}")
        appendLog("  ASCII-Strings: redigiert")
        logCertificateValidity(data)
    }

    /**
     * Liest die `UTCTime`-Gültigkeitsfenster der im Payload eingebetteten X.509-Kette aus
     * (ASN.1-Tag `17 0D`, 13 ASCII-Zeichen `YYMMDDHHMMSSZ`) und vergleicht sie mit der
     * Systemzeit.
     *
     * Die Gültigkeit ist capture- und zeitabhängig. Die konkreten Zertifikatsdaten werden
     * nicht in den Log geschrieben; es wird nur der Status der frühesten Ablaufzeit bewertet.
     */
    private fun logCertificateValidity(data: ByteArray) {
        val dates = mutableListOf<String>()
        for (i in 0..(data.size - 15)) {
            if (data[i] != 0x17.toByte() || data[i + 1] != 0x0D.toByte()) continue
            val raw = String(data, i + 2, 13, Charsets.US_ASCII)
            if (!raw.matches(Regex("\\d{12}Z"))) continue
            dates += raw
        }
        if (dates.isEmpty()) {
            appendLog("  ℹ Keine UTCTime-Gültigkeiten im Payload gefunden")
            return
        }

        val now = System.currentTimeMillis()
        val format = java.text.SimpleDateFormat("yyMMddHHmmss'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        val readableFormat = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss'Z'", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }

        appendLog("  X.509-Gültigkeiten im Payload (UTC):")
        dates.forEach { value ->
            val millis = runCatching { format.parse(value)?.time }.getOrNull()
            appendLog("    ${if (millis != null) readableFormat.format(java.util.Date(millis)) else value}")
        }

        // Eine Kette ist nur bis zum **frühesten notAfter** gültig.
        //
        // Die gefundenen Zeitstempel stehen in DER-Reihenfolge: pro Zertifikat erst
        // notBefore, dann notAfter. Deshalb werden sie paarweise ausgewertet und nur die
        // geraden Indizes (notAfter) betrachtet – ein `min()` über alle Werte hatte das
        // notBefore der Root CA (2017) erwischt und „seit 3511 Tagen abgelaufen“ gemeldet.
        val parsed = dates.mapNotNull { runCatching { format.parse(it)?.time }.getOrNull() }
        val notAfter = parsed.filterIndexed { index, _ -> index % 2 == 1 }
        val newest = (if (notAfter.isNotEmpty()) notAfter else parsed).minOrNull()
        if (newest == null) return

        if (newest < now) {
            val daysAgo = (now - newest) / 86_400_000L
            appendLog("  ✖ ABGELAUFEN: die Zertifikatskette im Payload ist seit $daysAgo Tag(en) ungültig.")
            appendLog(
                "    Die AirPods verwerfen den Payload deshalb zwangsläufig – unabhängig davon, " +
                    "wie korrekt er gesendet wird."
            )
            appendLog("    Abhilfe: einen frischen Mitschnitt verwenden (Sub CA gilt nur ~3 Tage).")
        } else {
            appendLog("  ✔ Payload-Kette noch gültig (noch ~${(newest - now) / 3_600_000L} h)")
        }
    }

    /**
     * Automatically chunks payloads larger than (negotiatedMtu - 3) into ATT Write Requests.
     * When [prefixFraming] is true, prepends 0x00 on continuation chunks and 0x01 on the final chunk.
     */
    private fun chunkPayload(data: ByteArray, prefixFraming: Boolean = false): List<ByteArray> {
        val maxAttPayload = effectiveAttPayloadSize()
        if (!prefixFraming) {
            if (data.size <= maxAttPayload) return listOf(data)
            val chunks = mutableListOf<ByteArray>()
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + maxAttPayload, data.size)
                chunks.add(data.copyOfRange(offset, end))
                offset = end
            }
            return chunks
        }

        val bodyPerChunk = (maxAttPayload - 1).coerceAtLeast(19)
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + bodyPerChunk, data.size)
            val isLast = end >= data.size
            val prefix: Byte = if (isLast) 0x01 else 0x00
            val chunk = ByteArray(1 + (end - offset))
            chunk[0] = prefix
            System.arraycopy(data, offset, chunk, 1, end - offset)
            chunks.add(chunk)
            offset = end
        }
        return chunks
    }

    // ────────────────────────── Indication Reassembly ────────────────────────────────

    private data class ReassembledMessage(
        val fragments: List<ByteArray>,
        val rawConcatenated: ByteArray,
        val reassembled: ByteArray,
        /** Characteristic, über die die Nachricht kam (Case / linke / rechte Bud). */
        val sourceUuid: UUID? = null
    )

    /**
     * Receives one logical indication message (single or multi-fragment) for [expectedUuid].
     * Logs every individual fragment as it arrives, then returns both raw & reassembled bytes.
     *
     * Protocol framing observed in TShark/PKLG:
     *   Byte 0 = 0x00 -> continuation / more fragments follow
     *   Byte 0 = 0x01 -> final (or single) fragment
     */
    private suspend fun receiveReassembledIndication(
        expectedUuid: UUID?,
        firstFragmentTimeoutMs: Long,
        interFragmentTimeoutMs: Long
    ): ReassembledMessage? {
        val fragments = mutableListOf<ByteArray>()
        val rawOut = ByteArrayOutputStream()
        val strippedOut = ByteArrayOutputStream()

        // Wait for first fragment
        val firstFragment = waitForFragment(expectedUuid, firstFragmentTimeoutMs) ?: return null
        val sourceUuid = firstFragment.characteristicUuid
        val first = firstFragment.value
        fragments.add(first)
        rawOut.write(first)
        if (first.size > 1 && (first[0] == 0x00.toByte() || first[0] == 0x01.toByte())) {
            strippedOut.write(first, 1, first.size - 1)
        } else {
            strippedOut.write(first)
        }

        // If byte 0 == 0x00, expect continuation fragments until byte 0 == 0x01 or idle timeout
        var moreExpected = first.isNotEmpty() && first[0] == 0x00.toByte()
        var fragIdx = 1

        while (true) {
            val waitMs = if (moreExpected) firstFragmentTimeoutMs else interFragmentTimeoutMs
            val next = waitForFragment(sourceUuid, waitMs)?.value ?: break
            fragments.add(next)
            rawOut.write(next)
            // Strip 1-byte continuation header (0x00 / 0x01) on fragments 1..N for clean DER/TLV inspection
            if (next.size > 1 && (next[0] == 0x00.toByte() || next[0] == 0x01.toByte())) {
                strippedOut.write(next, 1, next.size - 1)
            } else {
                strippedOut.write(next)
            }
            fragIdx++

            if (next.isNotEmpty() && next[0] == 0x01.toByte()) {
                // Final fragment reached
                break
            }
            moreExpected = next.isNotEmpty() && next[0] == 0x00.toByte()
        }

        return ReassembledMessage(
            fragments = fragments,
            rawConcatenated = rawOut.toByteArray(),
            reassembled = strippedOut.toByteArray(),
            sourceUuid = sourceUuid
        )
    }

    /**
     * Wartet auf das nächste Indication-Fragment.
     *
     * `expectedUuid == null` akzeptiert **alle** 0xFD44-Charakteristiken – nötig, weil jede
     * Komponente (Case, linke Bud, rechte Bud) ihre Antwort auf ihrer eigenen Charakteristik
     * abliefert und wir sie sonst verwerfen würden.
     */
    private suspend fun waitForFragment(expectedUuid: UUID?, timeoutMs: Long): IndicationFragment? {
        return withTimeoutOrNull(timeoutMs) {
            while (!linkLost) {
                if (expectedUuid != null) {
                    queuedIndications[expectedUuid]?.poll()?.let {
                        return@withTimeoutOrNull it
                    }
                }

                // Kurz pollen, damit ein Peer-Disconnect sofort erkannt wird und nicht den
                // vollen Timeout abwartet.
                val item = withTimeoutOrNull(200) { indicationChannel.receive() } ?: continue
                if (expectedUuid == null || item.characteristicUuid == expectedUuid) {
                    return@withTimeoutOrNull item
                }

                // Antworten anderer Characteristics bleiben für deren nächsten Consumer erhalten.
                queuedIndications
                    .computeIfAbsent(item.characteristicUuid) { ConcurrentLinkedQueue() }
                    .add(item)
            }
            null
        }
    }

    /** Bricht den Flow sofort ab, wenn der Peer die Verbindung beendet hat. */
    private fun ensureLinkAlive(step: String) {
        if (!linkLost) return
        throw IllegalStateException(
            "LE-Link wurde vom Peer beendet (status=19 GATT_CONN_TERMINATE_PEER_USER) – " +
                "'$step' wird nicht mehr ausgeführt. Die AirPods haben den gesendeten Payload abgelehnt."
        )
    }

    private fun logReassembled(label: String, msg: ReassembledMessage) {
        appendLog(
            "══ Zusammengesetzte Indication [$label]: " +
                "${msg.fragments.size} Fragment(e), raw=${msg.rawConcatenated.size} B, " +
                "payload=${msg.reassembled.size} B ══"
        )
        logHex("RX←FULL-RAW", label, msg.rawConcatenated)
        if (!msg.reassembled.contentEquals(msg.rawConcatenated)) {
            logHex("RX←FULL-DEFRAMED", label, msg.reassembled)
        }
    }

    private fun analyzeIndicationPayload(contextLabel: String, data: ByteArray) {
        if (data.isEmpty()) return
        val header = data.take(minOf(4, data.size)).toByteArray().toHexSpaced()
        val hasDerCert = containsBytes(data, byteArrayOf(0x30, 0x82.toByte()))

        val summary = buildString {
            append("$contextLabel: Header=[$header], Len=${data.size}B")
            if (hasDerCert) append(", ASN.1/DER erkannt; Text redigiert")
        }
        appendLog("ℹ Analyse: $summary")
        // Welche Komponente antwortet? Der Trailer der Attestation enthält den Namen
        // (im Log: … 41 00 02 43 61 73 65 → „Case“). Wichtig, weil das Find-My-Identität
        // möglicherweise an den Buds hängt und nicht am Case.
        val component = listOf("Case", "Left", "Right", "AirPods")
            .firstOrNull { containsBytes(data, it.toByteArray()) }
        if (component != null) {
            appendLog("  Komponente: $component")
        }
        _state.update { it.copy(lastResponseSummary = summary) }
    }

    // ──────────────────── Classic-Link (AAP) trennen & wiederherstellen ──────────────

    /**
     * Zustand der Classic-Verbindung vor dem Enrollment, damit sie danach wieder
     * aufgebaut werden kann.
     */
    private class ClassicLinkSnapshot(
        val appleDevice: AppleDevice?,
        val wasConnected: Boolean
    )

    /** Sucht das [AppleDevice] zu [macAddress] in der Device-Registry des LibrePodsService. */
    private fun findAppleDevice(macAddress: String): AppleDevice? =
        LibrePodsService.instance?.devices?.value
            ?.values
            ?.filterIsInstance<AppleDevice>()
            ?.firstOrNull { it.macAddress.value.equals(macAddress, ignoreCase = true) }

    /**
     * Stellt den AACP-Socket her, falls er zu ist. Liefert das AppleDevice oder `null`.
     */
    private suspend fun ensureAacpConnected(macAddress: String, step: String): AppleDevice? {
        val appleDevice = findAppleDevice(macAddress)
        if (appleDevice == null) {
            appendLog(
                "  ℹ Kein AppleDevice im LibrePodsService – $step kann nicht gesendet werden " +
                    "(Classic-Link läuft nicht über LibrePods?)"
            )
            return null
        }
        try {
            appleDevice.aacp.connect()
        } catch (e: Exception) {
            appendLog("  ⚠ AACP-connect() fehlgeschlagen: ${e.message}")
            return null
        }
        return appleDevice
    }

    /**
     * Führt die Classic-Authentifizierung aus dem iPhone-Capture aus (`0x0026` + `0x002c`).
     *
     * Im Capture (t = 128,192–128,946 s) läuft diese Sequenz **17 Sekunden vor** der ersten
     * LE-Verbindung. LibrePods hat sie bisher übersprungen; ob sie eine Voraussetzung für
     * das BLE-Enrollment ist, ist offen.
     *
     * Wichtig: GAPA authentifiziert den **Accessory gegenüber dem Host** (die AirPods signieren
     * die Nonce des Telefons) — also die umgekehrte Richtung zum BAA-Schritt.
     */
    private suspend fun runClassicGapa(macAddress: String) {
        appendLog("▶ [GAPA] Classic-Authentifizierung (0x0026 + 0x002c) …")
        val appleDevice = ensureAacpConnected(macAddress, "GAPA") ?: return

        // WICHTIG: connect() startet sendDelayedInitPackets() – Handshake, Capabilities,
        // Notification-Register, Country-Code, Magic-Keys und CONNECT_PRIORITY_LIST, jeweils
        // mit 200 ms Abstand. Vorher verarbeiten die AirPods gar nichts: ein 0x0026 mitten in
        // dieser Sequenz wird stillschweigend ignoriert. Deshalb erst abwarten.
        appendLog("  ⏳ Warte auf den AACP-Handshake (Init-Sequenz) …")
        delay(AACP_INIT_SETTLE_MS)

        val sent = appleDevice.aacp.sendCertificatesRequest()
        appendLog(
            if (sent) "  ✔ CERTIFICATES_REQUEST (0x0026) gesendet"
            else "  ⚠ CERTIFICATES_REQUEST (0x0026) fehlgeschlagen"
        )
        // Ohne Classic-Verbindung ist der Rest sinnlos: der LE-Teil würde sich mit
        // irgendeinem Gerät verbinden und dann an „Service 0xFD44 fehlt" scheitern — genau
        // das passierte in einem fremden Testlauf und kostete 36 s Timeouts.
        // Früher stand hier nur `return`; der Aufrufer lief trotzdem weiter zum Scan.
        check(sent) {
            "Classic-AACP nicht verfügbar (0x0026 fehlgeschlagen) – Enrollment abgebrochen. " +
                "Prüfe, ob die AirPods mit Android verbunden sind."
        }

        // Im Capture antworten die AirPods nach 55 ms mit den ersten Zertifikaten.
        delay(CERTIFICATES_WAIT_MS)
        val certs = appleDevice.aacp.gapaCertificates
        if (certs.isEmpty()) {
            appendLog("  ⚠ Keine Zertifikatskette empfangen – GAPA wird übersprungen")
            return
        }
        certs.forEach { (name, der) ->
            appendLog("  ✔ Zertifikat [$name]: ${der.size} B")
        }

        val nonce = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val challenged = appleDevice.aacp.sendGapaChallenge(nonce)
        appendLog(
            if (challenged) "  ✔ GAPA_CHALLENGE (0x002c) mit Nonce gesendet"
            else "  ⚠ GAPA_CHALLENGE (0x002c) fehlgeschlagen"
        )
        if (!challenged) return

        // Im Capture antworten die AirPods nach 526 ms mit der Signatur.
        delay(1_200)
        appendLog("  ℹ GAPA-Prüfung: ${appleDevice.aacp.gapaVerification ?: "keine Antwort"}")
    }

    /**
     * Sendet den AACP-Opcode `0x0014` (`CONNECT_PRIORITY_LIST`) über den bestehenden
     * Classic-/AAP-Link.
     *
     * Aus dem iPhone-Capture: das Paket geht **mitten im Find-My-Fenster** raus
     * (t = 150,225 s, während der BLE-Austausch zwischen 149,5 und 152,6 s läuft) — nicht
     * beim AACP-Verbindungsaufbau. Deshalb steht der Aufruf hier und nicht in
     * `AACPManager.sendDelayedInitPackets`.
     */
    private suspend fun notifyConnectPriorityList(macAddress: String) {
        val appleDevice = findAppleDevice(macAddress)
        if (appleDevice == null) {
            appendLog(
                "  ℹ Kein AppleDevice im LibrePodsService – CONNECT_PRIORITY_LIST (0x0014) kann " +
                    "nicht gesendet werden (Classic-Link läuft nicht über LibrePods?)"
            )
            return
        }

        val localMac = withContext(Dispatchers.IO) { LocalBluetoothAddress.get(context) }
        if (localMac == null) {
            appendLog(
                "  ⚠ Lokale BT-Adresse nicht ermittelbar (LOCAL_MAC_ADDRESS fehlt, su-Fallback " +
                    "ergebnislos) – CONNECT_PRIORITY_LIST (0x0014) wird übersprungen"
            )
            return
        }

        val macs = listOf(localMac)

        fun trySend(): Boolean = try {
            appleDevice.aacp.sendConnectPriorityList(macs)
        } catch (e: Exception) {
            appendLog("  ⚠ CONNECT_PRIORITY_LIST (0x0014) fehlgeschlagen: ${e.message}")
            false
        }

        var sent = trySend()

        // Der AACP-Socket ist häufig geschlossen, obwohl das AppleDevice bekannt ist
        // (LibrePods baut ihn nur bei Bedarf auf). Dann hier aufbauen und erneut senden —
        // im iPhone-Capture ist der Classic-/AAP-Link während der BLE-Session offen.
        if (!sent) {
            appendLog(
                "  ℹ AACP-Socket ist zu – baue Classic-/AAP-Verbindung auf und sende erneut …"
            )
            val opened = try {
                appleDevice.aacp.connect()
            } catch (e: Exception) {
                appendLog("  ⚠ AACP-connect() fehlgeschlagen: ${e.message}")
                false
            }
            if (opened) {
                // sendDelayedInitPackets() schickt zuerst Handshake, Capabilities,
                // Notification-Register, Country-Code und Magic-Keys – danach sind die
                // AirPods bereit für 0x0014.
                delay(2_000)
                sent = trySend()
            } else {
                appendLog("  ⚠ Classic-/AAP-Verbindung konnte nicht aufgebaut werden")
            }
        }

        appendLog(
            if (sent) "  ✔ AACP CONNECT_PRIORITY_LIST (0x0014) gesendet: $macs"
            else "  ⚠ AACP CONNECT_PRIORITY_LIST (0x0014) nicht gesendet (AACP-Socket getrennt?)"
        )
    }

    /**
     * Trennt die Classic-Verbindung (AAP-L2CAP + ACL) zu den AirPods.
     *
     * Solange ein Classic-Link steht, advertisen AirPods nur ein non-connectable
     * Proximity-Advertisement – ein LE-Connect ist dann unmöglich. Erst nach dem Trennen
     * (bzw. im Pairing-Mode) wird das Advertisement connectable.
     *
     * @return Snapshot, aus dem [restoreClassicLink] die Verbindung wiederherstellen kann.
     */
    private suspend fun suspendClassicLink(macAddress: String): ClassicLinkSnapshot {
        val appleDevice = findAppleDevice(macAddress)
        val wasConnected = appleDevice?.connectionState?.value == ConnectionState.CONNECTED

        appendLog(
            "▶ [CLASSIC] Trenne Classic-Link zu $macAddress " +
                "(AppleDevice=${appleDevice != null}, state=${appleDevice?.connectionState?.value})"
        )

        if (appleDevice == null) {
            appendLog("  ℹ Kein AppleDevice im LibrePodsService – kein AAP-Link zu trennen")
        } else {
            try {
                appleDevice.disconnect()
                appendLog("  ✔ disconnect() ausgeführt (AAP-Socket + ACL)")
            } catch (e: Exception) {
                appendLog("  ⚠ disconnect() fehlgeschlagen: ${e.message}")
            }
        }

        // Warten, bis der ACL-Link (A2DP/HFP) wirklich weg ist
        val dropped = withTimeoutOrNull(CLASSIC_LINK_TIMEOUT_MS) {
            while (isClassicLinkActive(context, macAddress)) {
                delay(150)
            }
            true
        } ?: false

        appendLog(
            if (dropped) {
                "  ✔ Classic-Link ist weg – AirPods sollten jetzt connectable advertisen"
            } else {
                "  ⚠ Classic-Link nach ${CLASSIC_LINK_TIMEOUT_MS} ms noch aktiv – " +
                    "Advertisement bleibt vermutlich non-connectable"
            }
        )
        // Den AirPods einen Moment geben, das Advertisement neu aufzubauen
        delay(600)
        return ClassicLinkSnapshot(appleDevice, wasConnected)
    }

    /** Baut die AAP-Verbindung nach dem Enrollment wieder auf (best effort). */
    private fun restoreClassicLink(snapshot: ClassicLinkSnapshot?) {
        val appleDevice = snapshot?.appleDevice ?: return
        if (!snapshot.wasConnected) return
        appendLog("▶ [CLASSIC] Stelle AAP-Verbindung wieder her …")
        val ok = try {
            appleDevice.connect()
        } catch (e: Exception) {
            appendLog("  ⚠ Reconnect fehlgeschlagen: ${e.message}")
            false
        }
        appendLog(
            if (ok) "  ✔ AAP-Verbindung wiederhergestellt"
            else "  ⚠ AAP-Reconnect fehlgeschlagen – ggf. AirPods manuell neu verbinden"
        )
    }

    // ──────────────────── LE-Kandidaten, Adresstyp & Hidden API ─────────────────────

    @Volatile
    private var hiddenApiUnlocked = false

    /** Schaltet die Hidden-API-Sperre frei (nötig für @SystemApi wie getRemoteLeDevice). */
    private fun ensureHiddenApiAccess() {
        if (hiddenApiUnlocked) return
        hiddenApiUnlocked = true
        try {
            HiddenApiBypass.addHiddenApiExemptions("")
        } catch (_: Throwable) {
            // Kein Bypass verfügbar – dann bleibt nur der PUBLIC-Fallback über getRemoteDevice.
        }
    }

    /**
     * Erzeugt ein [BluetoothDevice] für eine LE-Adresse **inklusive Adresstyp**.
     *
     * `BluetoothAdapter.getRemoteLeDevice(String, int)` ist `@SystemApi` und deshalb nur per
     * Reflection erreichbar. [addressType]: 0 = PUBLIC, 1 = RANDOM
     * (entspricht BluetoothDevice.ADDRESS_TYPE_PUBLIC / ADDRESS_TYPE_RANDOM).
     */
    private fun remoteLeDevice(
        adapter: BluetoothAdapter,
        address: String,
        addressType: Int
    ): BluetoothDevice? {
        ensureHiddenApiAccess()
        return try {
            val method = BluetoothAdapter::class.java.getMethod(
                "getRemoteLeDevice",
                String::class.java,
                Int::class.javaPrimitiveType
            )
            method.isAccessible = true
            (method.invoke(adapter, address, addressType) as? BluetoothDevice)?.also {
                appendLog("  ✔ getRemoteLeDevice($address, type=$addressType)")
            }
        } catch (e: Throwable) {
            appendLog(
                "  ⚠ getRemoteLeDevice($address, type=$addressType) fehlgeschlagen: " +
                    "${e::class.java.simpleName}: ${e.message}"
            )
            null
        }
    }

    /**
     * Baut die LE-Kandidatenliste.
     *
     * Verwendet **ausschließlich** connectable Scan-Treffer. Die pro Lauf gelieferte
     * Classic-Adresse ist als LE-Ziel gesperrt (ADV_NONCONN_IND). Ist kein connectables
     * Apple-Advertisement im Scanfenster, wird ausschließlich der aktuelle Scan ausgewertet.
     */
    private fun buildLeCandidates(
        adapter: BluetoothAdapter,
        scanResults: List<ScanResult>,
        typedAddress: String
    ): List<BluetoothDevice> {
        val result = mutableListOf<BluetoothDevice>()
        scanResults.sortedByDescending { it.rssi }.forEach { r ->
            val addr = r.device.address
            if (addr.equals(typedAddress, ignoreCase = true)) return@forEach
            if (result.none { it.address.equals(addr, ignoreCase = true) }) {
                result.add(r.device)
            }
        }

        // Adresse C0:00:00:00:00:00 ist Apples Platzhalter für "AirPods im Pairing-Mode".
        // Dort ist das 0xFD44-Service zwar vorhanden, der GATT-Ablauf wird aber verweigert
        // (Messung: CCCD-Read nach 7,6 s, danach status=19 GATT_CONN_TERMINATE_PEER_USER).
        // Deshalb immer nach hinten sortieren, damit die echte RPA zuerst probiert wird.
        if (result.size > 1 && result.first().address.equals(PAIRING_MODE_PLACEHOLDER_ADDR, true)) {
            appendLog(
                "ℹ $PAIRING_MODE_PLACEHOLDER_ADDR ist die Pairing-Mode-Adresse – wird als " +
                    "letzter Kandidat probiert (dort verweigert der AirPods den GATT-Ablauf)."
            )
            result.sortBy { it.address.equals(PAIRING_MODE_PLACEHOLDER_ADDR, true) }
        }

        if (result.isEmpty()) {
            appendLog(
                "ℹ Eingegebene Adresse ${redactBluetoothAddress(typedAddress)} wird als " +
                    "Classic-BD_ADDR nicht als LE-Ziel verwendet."
            )
            appendLog("⚠ Kein passendes Advertisement im Scanfenster – kein Ziel gefunden.")
            appendLog(
                "  Prüfe: AirPods im Pairing-Modus (Deckel offen, Taste halten), nicht mit einem " +
                    "anderen Gerät verbunden, und in Reichweite (RSSI ≥ −65 dBm)."
            )
        }
        return result
    }

    /**
     * Kurzer Scan, der nach dem Enrollment prüft, ob die AirPods nun ein Apple
     * Offline-Finding-Advertisement (ManufacturerId 0x004C, Typ 0x12) senden.
     *
     * Typ-Bytes im Apple-Manufacturer-Data:
     *  - 0x12 = Find My / Offline Finding  → deutet auf erfolgreiches Enrollment hin
     *  - 0x07 = Proximity Pairing (normaler Case-Zustand)
     *  - 0x10 = Nearby Info
     *  - 0x0F = Nearby Action
     */
    private suspend fun scanForFindMyAdvertisement(scanDurationMs: Long): Boolean {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = btManager?.adapter?.bluetoothLeScanner
        if (scanner == null) {
            appendLog("⚠ Find-My-Check: kein BluetoothLeScanner verfügbar")
            return false
        }

        var findMyFound = false
        var dultFound = false
        var callbackCount = 0
        var scanErrorCode: Int? = null
        val seen = ConcurrentHashMap<String, Boolean>()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                callbackCount++
                val record = result.scanRecord ?: return
                val mfr = record.getManufacturerSpecificData(APPLE_MANUFACTURER_ID)
                if (mfr == null || mfr.isEmpty()) return
                val type = mfr[0].toInt() and 0xFF
                val key = "${result.device.address}:$type"
                if (seen.put(key, true) != null) return

                val meaning = when (type) {
                    0x12 -> "Find My / Offline Finding ← ENROLLED?"
                    0x07 -> "Proximity Pairing (In-Case-Zustand)"
                    0x10 -> "Nearby Info"
                    0x0F -> "Nearby Action"
                    else -> "unbekannt"
                }
                val address = result.device.address.uppercase(Locale.US)
                val targetMatched = enrollmentLeAddresses.contains(address)
                appendLog(
                    "  ▸ ${redactBluetoothAddress(address)} rssi=${result.rssi} dBm " +
                        "mfr[0x004C] Typ=0x%02X (%s), %d B, target=$targetMatched".format(type, meaning, mfr.size)
                )
                appendLog("    Manufacturer-Daten: ${redactBytes(mfr)}")

                // Service Data mitschreiben – 0xFCB2 tritt nur im In-Case-Zustand auf.
                record.serviceData?.forEach { (uuid, data) ->
                    val short = uuid.toString().substring(4, 8).uppercase()
                    appendLog("    serviceData 0x$short: ${redactBytes(data)}")
                }

                if (type == 0x12) {
                    if (targetMatched) {
                        findMyFound = true
                        appendLog("  ✔ Apple Offline Finding (Typ 0x12) am verbundenen Ziel beobachtet")
                    } else {
                        appendLog("  ℹ Typ 0x12 von unbekannter Adresse – nicht als Zielerfolg gewertet")
                    }
                }

                // DULT (Detecting Unwanted Location Trackers) – der eigentliche Erfolgsindikator.
                // Datenformat: [0]=NetworkID (0x01 Apple, 0x02 Google), [1]&0x01 = near-owner.
                record.serviceData?.forEach { (uuid, data) ->
                    if (uuid.uuid != DULT_SERVICE_UUID || data.size < 2) return@forEach
                    val networkId = data[0].toInt() and 0xFF
                    val nearOwner = (data[1].toInt() and 0x01) == 1
                    val network = when (networkId) {
                        0x01 -> "Apple"
                        0x02 -> "Google"
                        else -> "unbekannt (0x%02X)".format(networkId)
                    }
                    // Die Find-My-Adresse rotiert; C0:00:00:00:00:00 ist ein
                    // beobachteter Platzhalter. Deshalb darf die Zielprüfung den Beacon
                    // nicht verwerfen. Die Beobachtung ist trotzdem kein Beweis für
                    // eine persistente Apple-Account-Registrierung.
                    dultFound = true
                    findMyFound = true
                    if (targetMatched) {
                        appendLog(
                            "  ✔ DULT-Location-Beacon am verbundenen Ziel: Netzwerk=$network, nearOwner=$nearOwner"
                        )
                    } else {
                        appendLog(
                            "  ✔ DULT-Location-Beacon beobachtet: Netzwerk=$network, " +
                                "nearOwner=$nearOwner, Adresse rotiert/Platzhalter"
                        )
                    }
                    appendLog(
                        "  ⚠ Das ist ein FLUECHTIGER Zustand: der Beacon erscheint nach einem " +
                            "Enrollment-Versuch nur fuer wenige Minuten und verschwindet dann " +
                            "dauerhaft. Er belegt, dass die AirPods den Enrollment-Block " +
                            "verarbeitet haben – NICHT, dass er persistiert wurde."
                    )
                    if (nearOwner) {
                        appendLog(
                            "    (nearOwner=1 heisst: Besitzer in der Naehe, Warnungen werden " +
                                "unterdrueckt.)"
                        )
                    }
                }
                if (type == 0x07 &&
                    result.device.address.equals(PAIRING_MODE_PLACEHOLDER_ADDR, ignoreCase = true)
                ) {
                    appendLog(
                        "  ℹ In-Case-Advertisement ($PAIRING_MODE_PLACEHOLDER_ADDR, Proximity Pairing). " +
                            "Beobachtung: erscheint nur fuer wenige Minuten nach einem " +
                            "Enrollment-Versuch und kehrt danach nicht zurueck."
                    )
                }
            }

            override fun onScanFailed(errorCode: Int) {
                scanErrorCode = errorCode
                appendLog("  ✖ Find-My-Scan fehlgeschlagen: errorCode=$errorCode")
            }
        }

        appendLog(
            "▶ Find-My-Check: ${scanDurationMs / 1000}s Scan auf DULT (0xFCB2) und Apple-Typ 0x12 …"
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setReportDelay(0L)
            .build()
        var scanStarted = false
        try {
            scanner.startBudgetedScan(null, settings, callback)
            scanStarted = true
            delay(scanDurationMs)
        } catch (e: Exception) {
            appendLog("  ✖ Find-My-Scan nicht startbar: ${e.message}")
        } finally {
            try {
                scanner.stopScan(callback)
            } catch (_: Exception) {
            }
        }

        findMyScanReliable = scanStarted && callbackCount > 0 && scanErrorCode == null
        if (!scanStarted) {
            appendLog("ℹ Find-My-Scan wurde nicht gestartet; Ergebnis ist unbekannt.")
        } else if (callbackCount == 0) {
            appendLog("ℹ Find-My-Scan erhielt keine Scan-Callbacks; Ergebnis ist nicht belastbar.")
        } else if (scanErrorCode != null) {
            appendLog("ℹ Find-My-Scan endete mit Fehler $scanErrorCode; Ergebnis ist nicht belastbar.")
        } else if (!findMyFound) {
            appendLog("ℹ Kein passendes DULT-Beacon (0xFCB2) und kein Ziel-Typ-0x12-Advertisement gefunden.")
            appendLog(
                "ℹ Hinweis: das DULT-Beacon läuft im Duty-Cycle und wandert zwischen den " +
                    "Adressen (gemessen: 78:79:84:2C:FD:25 und C0:00:00:00:00:00, jeweils nur " +
                    "wenige Minuten, dazwischen nur 0xFD44). Ein kurzes Scanfenster trifft " +
                    "deshalb oft nur die 0xFD44-Phase."
            )
            appendLog(
                "  → Für die Verifikation FINDMY_VERIFY_SCAN_MS erhöhen oder den Lauf " +
                    "wiederholen, bis das Beacon im Fenster auftaucht."
            )
        } else if (!dultFound) {
            appendLog(
                "ℹ Nur Typ 0x12 gesehen, kein DULT-Beacon – für moderne Firmware ist 0xFCB2 " +
                    "der maßgebliche Indikator."
            )
        }
        return findMyFound
    }

    // ────────────────────────── BLE-Scan & Bonding ────────────────────────────────

    /**
     * BLE-Scan (SCAN_MODE_LOW_LATENCY) für die Find-My-RPA der AirPods.
     *
     * Filterregeln (aus dem sysdiagnose-Capture abgeleitet):
     *  - [excludedAddress] (die Classic-BD_ADDR) wird **immer** verworfen – ihr Advertisement
     *    ist ADV_NONCONN_IND, der Controller sendet darauf nie ein CONNECT_IND.
     *  - Nur Pakete mit `isConnectable == true` sind als Ziel brauchbar.
     *  - Die Enrollment-RPA sendet **ohne Gerätenamen**; entscheidend sind ManufacturerId
     *    `0x004C` (Payload-Start `0x07`/`0x12`/`0x0F`) oder die Service-UUID `0xFD44`.
     *
     * Der Scan läuft das volle [scanDurationMs]-Fenster und bricht nur vorzeitig ab, wenn ein
     * **connectables** Apple-Advertisement gefunden wurde.
     *
     * @return connectable Apple-Treffer mit RSSI >= [minRssi], absteigend nach RSSI sortiert.
     */
    private suspend fun scanForAppleBleDevices(
        scanDurationMs: Long = BLE_SCAN_DURATION_MS,
        minRssi: Int = BLE_SCAN_MIN_RSSI,
        excludedAddress: String? = null
    ): List<ScanResult> {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner: BluetoothLeScanner? = btManager?.adapter?.bluetoothLeScanner
        if (scanner == null) {
            appendLog("✖ BluetoothLeScanner nicht verfügbar (Bluetooth aus?) – überspringe Scan")
            return emptyList()
        }

        val candidates = ConcurrentHashMap<String, ScanResult>()
        val seenAddresses = ConcurrentHashMap<String, Boolean>()
        // Erfüllt, sobald ein *connectables* Apple-Advertisement gesehen wurde → Scan darf stoppen.
        val connectableAppleFound = CompletableDeferred<ScanResult>()

        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val record = result.scanRecord
                val address = result.device.address
                val manufacturerIds = record?.manufacturerSpecificData?.let { data ->
                    (0 until data.size()).map { data.keyAt(it) }
                } ?: emptyList()
                val hasAppleManufacturer = manufacturerIds.contains(APPLE_MANUFACTURER_ID)
                val hasFindMyService = record?.serviceUuids?.any { it.uuid == FIND_MY_SERVICE_UUID } ?: false
                // Das Enrollment-Advertisement der AirPods nutzt AD-Type 0x16 (Service Data, 16-bit):
                //   18 16 44 FD 4C 00 ...  ->  UUID 0xFD44 + Service-Daten
                // Diese UUID steht NICHT in serviceUuids (Log: uuids=[-]) und es gibt KEINE
                // Manufacturer-Data. Ohne diesen Check fällt der Scan immer auf den Fallback zurück.
                val findMyServiceData = record?.serviceData
                    ?.entries
                    ?.firstOrNull { it.key.uuid == FIND_MY_SERVICE_UUID }
                    ?.value
                val hasFindMyServiceData = findMyServiceData != null

                // 1) Classic-BD_ADDR niemals als LE-Ziel
                if (excludedAddress != null && address.equals(excludedAddress, ignoreCase = true)) {
                    if (seenAddresses.put("x:$address", true) == null) {
                        appendLog(
                            "  ✕ ${redactBluetoothAddress(address)} ignoriert – Classic-BD_ADDR (kein LE-Ziel, " +
                                "ADV_NONCONN_IND)"
                        )
                    }
                    return
                }

                // 2) Nicht-connectable Advertisements sind unbrauchbar
                if (!result.isConnectable) {
                    if (seenAddresses.put("nc:$address", true) == null) {
                        appendLog(
                            "  · ${redactBluetoothAddress(address)} rssi=${result.rssi} dBm connectable=false → ignoriert " +
                                "(appleMfr=$hasAppleManufacturer fd44=$hasFindMyService " +
                                "fd44Data=$hasFindMyServiceData)"
                        )
                    }
                    return
                }

                // 3) Ab hier: connectables Advertisement – alles loggen, auch ohne Gerätenamen
                if (seenAddresses.put("c:$address", true) == null) {
                    val appleMfrData =
                        record?.getManufacturerSpecificData(APPLE_MANUFACTURER_ID)
                    val serviceUuids = record?.serviceUuids
                        ?.joinToString(", ") { it.uuid.toString() }
                        ?.ifEmpty { null } ?: "-"
                    appendLog(
                        "  ▸ ${redactBluetoothAddress(address)} rssi=${result.rssi} dBm connectable=true " +
                            "type=${deviceTypeName(result.device.type)} " +
                            "name=<redigiert> " +
                            "appleMfr=$hasAppleManufacturer fd44=$hasFindMyService fd44Data=$hasFindMyServiceData"
                    )
                    appendLog("    mfr[0x%04X]=%s".format(APPLE_MANUFACTURER_ID, appleMfrData?.let(::redactBytes) ?: "<keine>"))
                    appendLog("    fd44-serviceData=${findMyServiceData?.let(::redactBytes) ?: "<keine>"}")
                    appendLog("    uuids=[$serviceUuids]")
                    appendLog("    adv=${record?.bytes?.let(::redactBytes) ?: "<leer>"}")
                }

                if (result.rssi < minRssi) return

                // Nur Advertisements, die tatsächlich zum 0xFD44-Enrollment-Service gehören.
                //
                // Vorher genügte `hasAppleManufacturer`. Damit wurden Find-My-Beacons (Typ 0x12)
                // und Nearby-Info (Typ 0x10) **fremder** Geräte als Ziel akzeptiert — ein
                // Testlauf verband sich so mit einem Nordic-UART-Adapter (6e400001-…) statt
                // mit den AirPods und lief 36 s in Timeouts.
                if (!hasFindMyServiceData && !hasFindMyService) {
                    if (seenAddresses.put("rej:$address", true) == null) {
                        appendLog(
                            "  · ${redactBluetoothAddress(address)} rssi=${result.rssi} dBm → ignoriert " +
                                "(kein 0xFD44-Service, nur appleMfr=$hasAppleManufacturer)"
                        )
                    }
                    return
                }

                val previous = candidates[address]
                if (previous == null || result.rssi > previous.rssi) {
                    candidates[address] = result
                }
                if (!connectableAppleFound.isCompleted) {
                    connectableAppleFound.complete(result)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                appendLog("✖ BLE-Scan fehlgeschlagen: errorCode=$errorCode")
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setReportDelay(0L)
            .build()

        appendLog("▶ BLE-Scan (SCAN_MODE_LOW_LATENCY, ${scanDurationMs / 1000}s, RSSI ≥ $minRssi dBm) …")
        var scanStarted = false
        for (attempt in 1..2) {
            try {
                scanner.startBudgetedScan(null, settings, scanCallback)
                scanStarted = true
                break
            } catch (e: Exception) {
                appendLog("✖ startScan fehlgeschlagen (Versuch $attempt): ${e.message}")
                if (attempt == 1) delay(1_000)
            }
        }
        if (!scanStarted) {
            appendLog("✖ BLE-Scan konnte nicht gestartet werden – fahre ohne Scan fort")
            return emptyList()
        }

        val scanStartedAt = SystemClock.elapsedRealtime()
        try {
            // Volles Fenster scannen – vorzeitiger Stopp nur bei einem *connectables*
            // Apple-Advertisement.
            val hit = withTimeoutOrNull(scanDurationMs) { connectableAppleFound.await() }
            val elapsed = SystemClock.elapsedRealtime() - scanStartedAt
            if (hit != null) {
                appendLog(
                    "✔ Connectables Apple-Advertisement nach ${elapsed} ms " +
                        "(${redactBluetoothAddress(hit.device.address)}, rssi=${hit.rssi} dBm) – Scan gestoppt"
                )
            } else {
                appendLog(
                    "⚠ Kein connectables Apple-Advertisement in ${scanDurationMs} ms – " +
                        "Scanfenster voll ausgeschöpft"
                )
            }
        } finally {
            try {
                scanner.stopScan(scanCallback)
            } catch (_: Exception) {
            }
        }

        val sorted = candidates.values.sortedByDescending { it.rssi }
        appendLog("✔ BLE-Scan beendet: ${sorted.size} connectable Apple-Treffer (RSSI ≥ $minRssi dBm)")
        sorted.forEach { r ->
            val mfr = r.scanRecord?.getManufacturerSpecificData(APPLE_MANUFACTURER_ID)
            appendLog(
                "  • ${redactBluetoothAddress(r.device.address)}  rssi=${r.rssi} dBm  " +
                    "type=${deviceTypeName(r.device.type)}  " +
                    "mfr[0x004C]=${if (mfr == null) "<keine>" else redactBytes(r.scanRecord?.getManufacturerSpecificData(APPLE_MANUFACTURER_ID)!!)}"
            )
        }
        return sorted
    }

    /**
     * Führt MTU-Aushandlung und Service-Discovery auf [gatt] aus und liefert den
     * 0xFD44-Service zurück (oder `null`, wenn die Discovery fehlschlägt).
     *
     * Wird für die Probe-Verbindung und die zweite Verbindung nach dem iPhone-Muster genutzt.
     */
    private suspend fun probeLink(gatt: BluetoothGatt, label: String): BluetoothGattService? {
        requestHighPriority(gatt, "$label: vor MTU")
        // Dem Controller Zeit geben, das neue Interval tatsächlich anzuwenden.
        delay(300)

        updatePhase(EnrollmentPhase.MTU_REQUEST, "Fordere MTU 517 an [$label] …")
        negotiatedMtu = requestMtu(gatt, 517)
        _state.update { it.copy(negotiatedMtu = negotiatedMtu) }
        appendLog(
            "✔ MTU ausgehandelt: $negotiatedMtu Bytes " +
                "(max ATT Payload = ${negotiatedMtu - 3} Bytes) [$label]"
        )

        updatePhase(EnrollmentPhase.SERVICE_DISCOVERY, "Suche GATT-Services (0xFD44) [$label] …")
        val status = discoverServices(gatt)
        if (status != BluetoothGatt.GATT_SUCCESS) {
            appendLog(
                "✖ discoverServices fehlgeschlagen (status=$status – ${gattStatusName(status)}) [$label]"
            )
            return null
        }

        val service = gatt.getService(FIND_MY_SERVICE_UUID)
        appendLog(
            if (service != null) {
                "✔ Service 0xFD44 vorhanden (${service.characteristics.size} Characteristics) [$label]"
            } else {
                "⚠ Service 0xFD44 fehlt auf dieser Verbindung [$label]"
            }
        )
        return service
    }

    /**
     * Startet das Bonding – bevorzugt **LE-only**.
     *
     * `createBond()` ohne Transport benutzt TRANSPORT_AUTO. Kennt der Stack das Gerät nicht
     * (`getType() == UNKNOWN`, bei RPA-Adressen der Normalfall), wählt er BR/EDR – im Log
     * sichtbar am Pairing-Dialog „Zugriff auf Kontakte und Anrufliste“ (PBAP). Ein BR/EDR-Bond
     * hinterlässt nur einen `LinkKey` in `bt_config.conf`, aber **keine** `LE_KEY_PENC` /
     * `LE_KEY_LENC` – der LE-Link bleibt damit unverschlüsselt.
     *
     * Deshalb zuerst `createBond(TRANSPORT_LE)` per Reflection versuchen und nur bei Fehlschlag
     * auf das transportlose `createBond()` zurückfallen.
     */
    private fun startBond(device: BluetoothDevice): Boolean {
        ensureHiddenApiAccess()
        try {
            val method = BluetoothDevice::class.java.getMethod(
                "createBond",
                Int::class.javaPrimitiveType
            )
            method.isAccessible = true
            val transport = method.invoke(device, BluetoothDevice.TRANSPORT_LE) as? Boolean ?: false
            if (transport) {
                appendLog("  ✔ createBond(TRANSPORT_LE) gestartet – LE-only, kein PBAP-Dialog")
                return true
            }
            appendLog("  ⚠ createBond(TRANSPORT_LE) gab false zurück – Fallback auf createBond()")
        } catch (e: Throwable) {
            appendLog(
                "  ℹ createBond(TRANSPORT_LE) nicht verfügbar (${e::class.java.simpleName}) – " +
                    "Fallback auf createBond()"
            )
        }
        return device.createBond()
    }

    /**
     * Loggt den bondState des BLE-Geräts und stellt bei Bedarf per createBond() eine
     * LE-Bond/Encryption her. Wartet über ACTION_BOND_STATE_CHANGED auf BOND_BONDED.
     *
     * @return true, wenn das Gerät gebondet ist (oder bereits war).
     */
    private suspend fun ensureBonded(device: BluetoothDevice): Boolean {
        val initialBondState = device.bondState
        appendLog(
            "▶ [BONDING] ${redactBluetoothAddress(device.address)} bondState=${bondStateName(initialBondState)}, " +
                "type=${deviceTypeName(device.type)}"
        )
        if (device.type != BluetoothDevice.DEVICE_TYPE_LE) {
            appendLog(
                "  ⚠ Der Stack führt ${redactBluetoothAddress(device.address)} als ${deviceTypeName(device.type)} " +
                    "(nicht LE). Ein createBond() mit TRANSPORT_AUTO wählt dann BR/EDR und zeigt " +
                    "den PBAP-Dialog („Zugriff auf Kontakte und Anrufliste“)."
            )
            appendLog(
                "  ℹ Ein BR/EDR-Bond liefert nur einen LinkKey, aber KEINEN LE-LTK – der LE-Link " +
                    "bleibt damit unverschlüsselt."
            )
        }
        if (initialBondState == BluetoothDevice.BOND_BONDED) {
            appendLog("✔ Gerät ist bereits gebondet – LE-Link sollte verschlüsselt sein")
            return true
        }

        val bondResult = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val changed = intent.getParcelableExtra(
                    BluetoothDevice.EXTRA_DEVICE,
                    BluetoothDevice::class.java
                ) ?: return
                if (!changed.address.equals(device.address, ignoreCase = true)) return

                val previous = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
                val current = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                appendLog(
                    "  BOND_STATE_CHANGED ${changed.address}: " +
                        "${bondStateName(previous)} → ${bondStateName(current)}"
                )
                when (current) {
                    BluetoothDevice.BOND_BONDED -> bondResult.complete(true)
                    BluetoothDevice.BOND_NONE -> bondResult.complete(false)
                }
            }
        }

        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        bondReceiver = receiver
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (e: Exception) {
            appendLog("✖ BroadcastReceiver-Registrierung fehlgeschlagen: ${e.message}")
            bondReceiver = null
            return false
        }

        try {
            appendLog(
                "  ℹ Falls Android einen Pairing-Dialog anzeigt, muss er mit „Pair“ bestätigt " +
                    "werden – ohne Bestätigung läuft der Bond in den Timeout."
            )
            if (!startBond(device)) {
                appendLog("⚠ createBond() gab false zurück – fahre ohne Bond fort")
                return false
            }
            appendLog("… Bond gestartet, warte auf BOND_BONDED (max ${BOND_TIMEOUT_MS} ms) …")
            val bonded = withTimeoutOrNull(BOND_TIMEOUT_MS) { bondResult.await() }
            if (bonded == null) {
                appendLog("⚠ Bond-Timeout – aktueller bondState=${bondStateName(device.bondState)}")
                return false
            }
            appendLog("✔ Bond abgeschlossen – bondState=${bondStateName(device.bondState)}")
            return bonded
        } catch (e: Exception) {
            appendLog("✖ Bonding-Fehler: ${e.message}")
            return false
        } finally {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            bondReceiver = null
        }
    }

    /**
     * Liest den CCCD (0x2902) wie im iPhone-Capture vor dem Write und liefert (status, value).
     *
     * **Muss unter [gattMutex] aufgerufen werden** – ein zweiter paralleler GATT-Request führt
     * zu ERROR_GATT_WRITE_REQUEST_BUSY (201).
     */
    private suspend fun readDescriptorLocked(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor
    ): Pair<Int, ByteArray?> {
        val deferred = CompletableDeferred<Pair<Int, ByteArray?>>()
        pendingDescriptorRead = deferred
        if (!gatt.readDescriptor(descriptor)) {
            pendingDescriptorRead = null
            appendLog("⚠ readDescriptor(${descriptor.uuid.shortLabel()}) gab false zurück")
            return STATUS_LOCAL_TIMEOUT to null
        }
        return try {
            withTimeoutOrNull(GATT_OP_TIMEOUT_MS) { deferred.await() } ?: run {
                appendLog(
                    "⚠ Timeout bei readDescriptor(${descriptor.uuid.shortLabel()}) " +
                        "nach ${GATT_OP_TIMEOUT_MS / 1000} s – GATT-Queue ist jetzt blockiert"
                )
                STATUS_LOCAL_TIMEOUT to null
            }
        } finally {
            if (pendingDescriptorRead === deferred) pendingDescriptorRead = null
        }
    }

    /**
     * Fallback-Diagnose: schreibt das CCCD-Enable auf 4f860001..4f860005, damit im Log sichtbar
     * wird, ob nur ...0001 oder der gesamte 0xFD44-Service blockiert ist.
     */
    private suspend fun probeAllCccdWrites(
        gatt: BluetoothGatt,
        service: BluetoothGattService
    ) {
        appendLog("══ CCCD-Fallback-Probe über alle 0xFD44-Characteristics ══")
        for (uuid in FIND_MY_CHARACTERISTIC_UUIDS) {
            val characteristic = service.getCharacteristic(uuid)
            if (characteristic == null) {
                appendLog("  • ${uuid.shortLabel()}: nicht vorhanden")
                continue
            }
            val status = enableIndications(gatt, characteristic)
            appendLog(
                "  • ${uuid.shortLabel()} (props=0x%02X) → status=$status (%s)".format(
                    characteristic.properties,
                    gattStatusName(status)
                )
            )
        }
        appendLog("══ CCCD-Probe beendet ══")
    }

    /**
     * Fordert CONNECTION_PRIORITY_HIGH an (~11 ms Connection-Interval statt ~2 s).
     *
     * Achtung: das ist nur ein **Wunsch** an den Controller. Der Peripheral kann die
     * Parameteränderung ablehnen – dann bleibt es beim langsamen Interval, und jede
     * GATT-Operation dauert weiter ~4 s. Der Rückgabewert wird deshalb geloggt.
     */
    private fun requestHighPriority(gatt: BluetoothGatt, reason: String) {
        val accepted = try {
            gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        } catch (e: Exception) {
            appendLog("⚠ requestConnectionPriority(HIGH) fehlgeschlagen ($reason): ${e.message}")
            false
        }
        appendLog(
            if (accepted) {
                "✔ Connection-Priority HIGH angefordert ($reason) – ATT-Operationen laufen jetzt im ms-Bereich"
            } else {
                "⚠ Connection-Priority HIGH abgelehnt ($reason) – Link bleibt langsam, Timeouts greifen"
            }
        )
    }

    /**
     * Misst die Dauer einer GATT-Operation und fordert bei einem langsamen Link erneut
     * HIGH-Priority an. Damit wird sichtbar, ob die AirPods die Parameteränderung akzeptieren.
     */
    private fun noteOperationLatency(gatt: BluetoothGatt, what: String, elapsedMs: Long) {
        appendLog("⏱ $what: ${elapsedMs} ms")
        if (elapsedMs < SLOW_OP_THRESHOLD_MS) return
        if (slowLinkReprioritizations >= MAX_REPRIORITIZATIONS) return
        slowLinkReprioritizations++
        appendLog(
            "⚠ Link läuft im langsamen Interval ($what dauerte ${elapsedMs} ms) – " +
                "fordere HIGH erneut an (${slowLinkReprioritizations}/$MAX_REPRIORITIZATIONS)"
        )
        requestHighPriority(gatt, "langsame Operation: $what")
    }

    // ────────────────────────── Low-level GATT Helpers ───────────────────────────────

    /**
     * Verbindet sich mit [device] über den angegebenen [transport] (TRANSPORT_LE oder
     * TRANSPORT_AUTO) und wartet auf onConnectionStateChange.
     * Bricht nach [timeoutMs] ab, damit die State-Machine nicht ewig hängt.
     */
    private suspend fun connectGatt(
        device: BluetoothDevice,
        transport: Int = BluetoothDevice.TRANSPORT_LE,
        autoConnect: Boolean = false,
        timeoutMs: Long = CONNECT_TIMEOUT_MS
    ): BluetoothGatt {
        return try {
            withTimeout(timeoutMs) { awaitGattConnection(device, transport, autoConnect) }
        } catch (e: TimeoutCancellationException) {
            appendLog(
                "✖ GATT-Connect-Timeout nach ${timeoutMs / 1000} s " +
                    "(${redactBluetoothAddress(device.address)}, ${transportName(transport)}, autoConnect=$autoConnect)"
            )
            connectionFailHint(147)?.let { appendLog("  ℹ $it") }
            throw IllegalStateException(
                "GATT-Connect-Timeout nach ${timeoutMs / 1000} s – " +
                    "${redactBluetoothAddress(device.address)} " +
                    "antwortet nicht (${transportName(transport)}, autoConnect=$autoConnect)"
            )
        }
    }

    private suspend fun awaitGattConnection(
        device: BluetoothDevice,
        transport: Int = BluetoothDevice.TRANSPORT_LE,
        autoConnect: Boolean = false
    ): BluetoothGatt {
        return suspendCancellableCoroutine { cont ->
            pendingConnectionResult = cont
            appendLog(
                "⏳ connectGatt (${transportName(transport)}, autoConnect=$autoConnect) an " +
                    "${redactBluetoothAddress(device.address)} – warte auf Link …"
            )
            val gattRef = device.connectGatt(
                context,
                autoConnect,
                gattCallback,
                transport
            )
            if (gattRef == null) {
                pendingConnectionResult = null
                cont.cancel(IllegalStateException("device.connectGatt gab null zurück"))
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation {
                try {
                    gattRef.disconnect()
                    gattRef.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Handelt die MTU aus.
     *
     * Wichtig: `onMtuChanged` kann **nach** dem Timeout eintreffen (im Log: Timeout nach 5 s,
     * Callback 79 ms später mit mtu=247). Deshalb wird nicht hart auf 23 zurückgefallen,
     * sondern der zuletzt bekannte [negotiatedMtu] zurückgegeben – der Callback aktualisiert
     * ihn unabhängig vom Timeout.
     */
    private suspend fun requestMtu(gatt: BluetoothGatt, mtu: Int): Int {
        repeat(2) { attempt ->
            val deferred = CompletableDeferred<Int>()
            pendingMtuResult = deferred
            if (!gatt.requestMtu(mtu)) {
                pendingMtuResult = null
                appendLog("⚠ requestMtu($mtu) gab false zurück (Versuch ${attempt + 1})")
                return@repeat
            }
            val result = try {
                withTimeoutOrNull(GATT_OP_TIMEOUT_MS) { deferred.await() }
            } finally {
                if (pendingMtuResult === deferred) pendingMtuResult = null
            }
            if (result != null) return result
            appendLog(
                "⚠ Timeout bei requestMtu($mtu) nach ${GATT_OP_TIMEOUT_MS / 1000} s " +
                    "(Versuch ${attempt + 1})"
            )
        }
        appendLog("⚠ MTU-Aushandlung fehlgeschlagen – nutze aktuellen Wert $negotiatedMtu")
        return negotiatedMtu
    }

    private suspend fun discoverServices(gatt: BluetoothGatt): Int {
        val deferred = CompletableDeferred<Int>()
        pendingServiceDiscovery = deferred
        if (!gatt.discoverServices()) {
            pendingServiceDiscovery = null
            throw IllegalStateException("gatt.discoverServices() gab false zurück")
        }
        return try {
            withTimeout(10_000) { deferred.await() }
        } finally {
            if (pendingServiceDiscovery === deferred) pendingServiceDiscovery = null
        }
    }

    /**
     * Aktiviert Notifications/Indications auf [characteristic]: liest zuerst den CCCD (wie im
     * iPhone-Capture) und schreibt anschließend den passenden Enable-Wert.
     *
     * @return GATT-Status des Descriptor-Writes (0 = GATT_SUCCESS).
     */
    private suspend fun enableIndications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ): Int = gattMutex.withLock {
        if (linkLost) {
            return@withLock STATUS_LOCAL_TIMEOUT
        }
        val label = characteristic.uuid.shortLabel()
        if (!gatt.setCharacteristicNotification(characteristic, true)) {
            appendLog("⚠ setCharacteristicNotification(true) für $label gab false zurück")
        }

        val cccd = characteristic.getDescriptor(CCCD_UUID)
        if (cccd == null) {
            appendLog("✖ CCCD 0x2902 nicht gefunden auf $label")
            return@withLock BluetoothGatt.GATT_FAILURE
        }

        // 1) CCCD zuerst lesen (Read-First wie im iPhone-Capture)
        val (readStatus, readValue) = readDescriptorLocked(gatt, cccd)
        if (readStatus == BluetoothGatt.GATT_SUCCESS) {
            appendLog("✔ CCCD-Read $label: status=0, value=${readValue?.toHexSpaced() ?: "<leer>"}")
        } else {
            appendLog("⚠ CCCD-Read $label: status=$readStatus (${gattStatusName(readStatus)})")
            // Queue ist nach einem Timeout blockiert – kurz warten, damit der Write nicht 201 bekommt.
            delay(GATT_BUSY_RETRY_DELAY_MS)
        }

        // 2) Enable-Wert passend zu den Properties wählen (INDICATE vs. NOTIFY)
        val supportsIndicate =
            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
        val writeValue = if (supportsIndicate) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }

        // 3) Descriptor-Write mit Busy-Retry
        var attempt = 0
        while (true) {
            attempt++
            val deferred = CompletableDeferred<Int>()
            pendingDescriptorWrite = deferred

            val startRes: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, writeValue)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = writeValue
                @Suppress("DEPRECATION")
                if (gatt.writeDescriptor(cccd)) BluetoothGatt.GATT_SUCCESS
                else BluetoothGatt.GATT_FAILURE
            }

            if (startRes != BluetoothStatusCodes.SUCCESS) {
                pendingDescriptorWrite = null
                if (startRes == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY &&
                    attempt <= GATT_BUSY_RETRIES
                ) {
                    appendLog(
                        "  ↻ writeDescriptor($label) busy (201) – Retry $attempt/$GATT_BUSY_RETRIES " +
                            "in ${GATT_BUSY_RETRY_DELAY_MS} ms"
                    )
                    delay(GATT_BUSY_RETRY_DELAY_MS)
                    continue
                }
                appendLog("✖ writeDescriptor($label) gab code=$startRes zurück (${gattStatusName(startRes)})")
                return@withLock startRes
            }

            val opStart = SystemClock.elapsedRealtime()
            val status = try {
                withTimeoutOrNull(GATT_OP_TIMEOUT_MS) { deferred.await() } ?: run {
                    appendLog(
                        "⚠ Timeout beim CCCD-Write auf $label nach ${GATT_OP_TIMEOUT_MS / 1000} s"
                    )
                    STATUS_LOCAL_TIMEOUT
                }
            } finally {
                if (pendingDescriptorWrite === deferred) pendingDescriptorWrite = null
            }
            noteOperationLatency(gatt, "writeDescriptor($label)", SystemClock.elapsedRealtime() - opStart)
            return@withLock status
        }
        @Suppress("UNREACHABLE_CODE")
        STATUS_LOCAL_TIMEOUT
    }

    private suspend fun writeCharacteristic(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        data: ByteArray
    ) {
        gattMutex.withLock {
            if (linkLost) {
                throw IllegalStateException(
                    "LE-Link ist getrennt – writeCharacteristic(${characteristic.uuid.shortLabel()}) abgebrochen"
                )
            }
            val label = characteristic.uuid.shortLabel()
            var attempt = 0
            while (true) {
                attempt++
                val deferred = CompletableDeferred<Int>()
                pendingWriteResult = deferred

                val startRes: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(
                        characteristic,
                        data,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    )
                } else {
                    @Suppress("DEPRECATION")
                    characteristic.value = data
                    @Suppress("DEPRECATION")
                    characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    if (gatt.writeCharacteristic(characteristic)) BluetoothGatt.GATT_SUCCESS
                    else BluetoothGatt.GATT_FAILURE
                }

                if (startRes != BluetoothStatusCodes.SUCCESS) {
                    pendingWriteResult = null
                    if (startRes == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY &&
                        attempt <= GATT_BUSY_RETRIES
                    ) {
                        appendLog(
                            "  ↻ writeCharacteristic($label) busy (201) – Retry $attempt/$GATT_BUSY_RETRIES " +
                                "in ${GATT_BUSY_RETRY_DELAY_MS} ms"
                        )
                        delay(GATT_BUSY_RETRY_DELAY_MS)
                        continue
                    }
                    throw IllegalStateException(
                        "writeCharacteristic($label) fehlgeschlagen (code=$startRes – ${gattStatusName(startRes)})"
                    )
                }

                val opStart = SystemClock.elapsedRealtime()
                val status = try {
                    withTimeout(GATT_OP_TIMEOUT_MS) { deferred.await() }
                } finally {
                    if (pendingWriteResult === deferred) pendingWriteResult = null
                }
                noteOperationLatency(gatt, "writeCharacteristic($label, ${data.size} B)", SystemClock.elapsedRealtime() - opStart)
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    throw IllegalStateException("ATT Write fehlgeschlagen (GATT status=$status)")
                }
                enrollmentTracePackets.add(
                    EnrollmentTracePacket(
                        direction = EnrollmentTraceDirection.OUTBOUND,
                        characteristic = label,
                        valueBytes = data.size
                    )
                )
                appendLog(
                    "TRACE OUTBOUND: char=$label bytes=${data.size} " +
                        "sha256_64=${traceDigest(data)}"
                )
                return@withLock
            }
        }
    }

    // ────────────────────────────── GATT Callback ────────────────────────────────────

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            lastConnectionState = newState
            appendLog(
                "GATT onConnectionStateChange: status=$status (${gattStatusName(status)}) " +
                    "newState=${deviceStateName(newState)}"
            )
            if (status != BluetoothGatt.GATT_SUCCESS) {
                connectionFailHint(status)?.let { appendLog("  ℹ $it") }
            }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                pendingConnectionResult?.let {
                    pendingConnectionResult = null
                    it.resume(gatt)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                val msg = "GATT getrennt / Fehler (status=$status – ${gattStatusName(status)}, " +
                    "newState=${deviceStateName(newState)})"
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    linkLost = true
                }
                pendingConnectionResult?.let {
                    pendingConnectionResult = null
                    it.cancel(IllegalStateException(msg))
                }
                pendingMtuResult?.completeExceptionally(IllegalStateException(msg))
                pendingServiceDiscovery?.completeExceptionally(IllegalStateException(msg))
                pendingDescriptorWrite?.completeExceptionally(IllegalStateException(msg))
                pendingDescriptorRead?.completeExceptionally(IllegalStateException(msg))
                pendingWriteResult?.completeExceptionally(IllegalStateException(msg))
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (!isCurrentGatt(gatt)) return
            appendLog("GATT onMtuChanged: mtu=$mtu status=$status (${gattStatusName(status)})")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = mtu
                _state.update { it.copy(negotiatedMtu = mtu) }
            }
            pendingMtuResult?.complete(if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23)
            pendingMtuResult = null
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (!isCurrentGatt(gatt)) return
            appendLog("GATT onServicesDiscovered: status=$status (${gatt.services.size} Services)")
            pendingServiceDiscovery?.complete(status)
            pendingServiceDiscovery = null
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (!isCurrentGatt(gatt)) return
            appendLog(
                "GATT onDescriptorWrite: ${descriptor.uuid.shortLabel()} status=$status " +
                    "(${gattStatusName(status)})"
            )
            pendingDescriptorWrite?.complete(status)
            pendingDescriptorWrite = null
        }

        override fun onDescriptorRead(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
            value: ByteArray
        ) {
            if (!isCurrentGatt(gatt)) return
            appendLog(
                "GATT onDescriptorRead: ${descriptor.uuid.shortLabel()} status=$status " +
                    "(${gattStatusName(status)})"
            )
            if (status == BluetoothGatt.GATT_SUCCESS) {
                logHex("RX←CCCD", descriptor.uuid.shortLabel(), value)
            }
            pendingDescriptorRead?.complete(status to value.copyOf())
            pendingDescriptorRead = null
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (!isCurrentGatt(gatt)) return
            appendLog(
                "GATT onCharacteristicWrite: ${characteristic.uuid.shortLabel()} status=$status " +
                    "(${gattStatusName(status)})"
            )
            pendingWriteResult?.complete(status)
            pendingWriteResult = null
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (!isCurrentGatt(gatt)) return
            logIncomingIndication(characteristic.uuid, value)
            indicationChannel.trySend(IndicationFragment(characteristic.uuid, value.copyOf()))
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (!isCurrentGatt(gatt)) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                val value = characteristic.value ?: return
                logIncomingIndication(characteristic.uuid, value)
                indicationChannel.trySend(IndicationFragment(characteristic.uuid, value.copyOf()))
            }
        }
    }

    private fun isCurrentGatt(callbackGatt: BluetoothGatt): Boolean {
        val activeGatt = gatt
        if (activeGatt == null || activeGatt === callbackGatt) return true
        appendLog("ℹ Später Callback eines alten GATT-Objekts ignoriert")
        return false
    }

    private fun updatePhase(phase: EnrollmentPhase, message: String) {
        _state.update { it.copy(phase = phase, statusMessage = message) }
        appendLog("▶ [$phase] $message")
    }

    fun destroy() {
        cancel()
        scope.cancel()
    }

    // ────────────────────────── Helpers & NIST P-224 ─────────────────────────────────

    companion object {
        fun parseHexString(hex: String): ByteArray {
            val cleaned = hex.replace(Regex("[\\s,:-]+"), "")
            require(cleaned.isNotEmpty()) { "Hex-String ist leer" }
            require(cleaned.length % 2 == 0) { "Ungültige Hex-Länge (${cleaned.length} Zeichen)" }
            require(cleaned.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                "Ungültige Zeichen im Hex-String"
            }
            return ByteArray(cleaned.length / 2) { i ->
                cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}

private fun ByteArray.toHexSpaced(): String = joinToString(" ") { "%02X".format(it) }

private fun redactBytes(data: ByteArray): String = "${data.size} B (redigiert)"

private fun redactBluetoothAddress(address: String): String {
    val parts = address.split(':')
    return if (parts.size == 6) {
        "…:${parts.takeLast(2).joinToString(":")}"
    } else {
        "<Adresse redigiert>"
    }
}

private fun UUID.shortLabel(): String = toString().substringBefore("-")

/**
 * Erkennt `GATT_INSUFFICIENT_AUTHORIZATION` (8) in einer Exception-Meldung.
 *
 * Der Fehler bedeutet: die Verbindung ist zwar bonded, aber nicht **autorisiert** — die
 * AirPods verlangen einen authenticated Bond (MITM), unser LE-Bond ist Just Works
 * (`key_type 0x33`, ohne `LENC`).
 */
private fun isAuthorizationFailure(e: Throwable): Boolean {
    val message = e.message ?: return false
    return message.contains("status=8 ") ||
        message.contains("GATT_INSUFFICIENT_AUTHORIZATION")
}

/**
 * Ordnet eine 0xFD44-Charakteristik ihrer AirPods-Komponente zu.
 *
 * Die vier Charakteristiken sind nicht redundant: jede repräsentiert eine eigene Komponente
 * mit eigenem Enrollment-Status. Die Init-Antwort (`01 0C 01 03 …`) führt dafür drei
 * getrennte Kennungsfelder mit, und die Attestation schließt mit einer Komponentenangabe
 * (`41 00 02 "Case"`).
 *
 * Die Zuordnung von `4f860002`/`4f860004` zu links/rechts ist aus dem Capture nicht belegbar
 * – beide werden deshalb neutral benannt.
 */
private fun componentLabel(uuid: UUID?): String = when (uuid) {
    CHAR_01_UUID -> "Case"
    CHAR_02_UUID -> "Komponente 2"
    CHAR_04_UUID -> "Komponente 3"
    CHAR_06_UUID -> "Komponente 4"
    else -> "unbekannt"
}

/** Lesbarer Name eines GATT-/ATT-Status-Codes. */
private fun gattStatusName(status: Int): String = when (status) {
    0 -> "GATT_SUCCESS"
    1 -> "GATT_INVALID_HANDLE"
    2 -> "GATT_READ_NOT_PERMITTED"
    3 -> "GATT_WRITE_NOT_PERMITTED"
    4 -> "GATT_INVALID_PDU"
    5 -> "GATT_INSUFFICIENT_AUTHENTICATION"
    6 -> "GATT_REQUEST_NOT_SUPPORTED"
    7 -> "GATT_INVALID_OFFSET"
    8 -> "GATT_INSUFFICIENT_AUTHORIZATION"
    9 -> "GATT_PREPARE_QUEUE_FULL"
    10 -> "GATT_ATTRIBUTE_NOT_FOUND"
    11 -> "GATT_ATTRIBUTE_NOT_LONG"
    12 -> "GATT_INSUFFICIENT_ENCRYPTION_KEY_SIZE"
    13 -> "GATT_INVALID_ATTRIBUTE_VALUE_LENGTH"
    14 -> "GATT_UNLIKELY_ERROR (ATT_ERR_UNLIKELY)"
    15 -> "GATT_INSUFFICIENT_ENCRYPTION"
    19 -> "GATT_CONN_TERMINATE_PEER_USER (19)"
    22 -> "GATT_CONN_TERMINATE_LOCAL_HOST (22)"
    34 -> "GATT_CONN_TIMEOUT (34)"
    62 -> "GATT_CONN_FAIL_ESTABLISH (62)"
    0x101 -> "GATT_CONNECTION_CONGESTED (257)"
    0x102 -> "GATT_FAILURE (258)"
    133 -> "GATT_ERROR (133 / Link verloren oder Encryption fehlt)"
    147 -> "GATT_CONNECTION_TIMEOUT (147 / Peer antwortet nicht – HCI_ERR_HOST_TIMEOUT)"
    else -> "STATUS_$status"
}

/** Zusatzhinweis für typische Verbindungsfehler. */
private fun connectionFailHint(status: Int): String? = when (status) {
    147, 34, 133 -> "AirPods antworten nicht auf den LE-Connect. Prüfe: Case-Deckel offen, " +
        "AirPods außerhalb des Case, nicht mit dem iPhone/anderem Gerät verbunden, in Reichweite."
    19 -> "Peer hat die Verbindung beendet (AirPods haben den Connect abgelehnt)."
    8, 5 -> "Encryption/Bonding fehlt oder der LE-Link-Key passt nicht (CTKD aus dem Classic-Bond)."
    22 -> "Lokaler Host hat die Verbindung beendet."
    62 -> "Verbindungsaufbau fehlgeschlagen (HCI connect failed)."
    else -> null
}

/** Lesbarer Name des BluetoothDevice.bondState. */
private fun bondStateName(bondState: Int): String = when (bondState) {
    BluetoothDevice.BOND_NONE -> "BOND_NONE"
    BluetoothDevice.BOND_BONDING -> "BOND_BONDING"
    BluetoothDevice.BOND_BONDED -> "BOND_BONDED"
    else -> "BOND_UNKNOWN($bondState)"
}

/** Lesbarer Name des BluetoothDevice.type. */
private fun deviceTypeName(type: Int): String = when (type) {
    BluetoothDevice.DEVICE_TYPE_CLASSIC -> "CLASSIC"
    BluetoothDevice.DEVICE_TYPE_LE -> "LE"
    BluetoothDevice.DEVICE_TYPE_DUAL -> "DUAL"
    else -> "UNKNOWN($type)"
}

/** Lesbarer Name des Connect-Transports. */
private fun transportName(transport: Int): String = when (transport) {
    BluetoothDevice.TRANSPORT_AUTO -> "TRANSPORT_AUTO"
    BluetoothDevice.TRANSPORT_BREDR -> "TRANSPORT_BREDR"
    BluetoothDevice.TRANSPORT_LE -> "TRANSPORT_LE"
    else -> "TRANSPORT_$transport"
}

/**
 * Prüft, ob zu [macAddress] ein aktives Classic-Link (A2DP oder HFP) besteht.
 * Solange das der Fall ist, advertisen AirPods nur ein non-connectable
 * Proximity-Advertisement – ein LE-Connect kann dann nicht gelingen.
 */
private fun isClassicLinkActive(context: Context, macAddress: String): Boolean {
    val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        ?: return false
    return listOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET).any { profile ->
        try {
            btManager.getConnectedDevices(profile).any {
                it.address.equals(macAddress, ignoreCase = true)
            }
        } catch (_: Exception) {
            false
        }
    }
}

/** Lesbarer Name des BluetoothProfile-Link-States. */
private fun deviceStateName(state: Int): String = when (state) {
    BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
    BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
    BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
    BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
    else -> "STATE_$state"
}

private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
    if (needle.isEmpty() || haystack.size < needle.size) return false
    outer@ for (i in 0..(haystack.size - needle.size)) {
        for (j in needle.indices) {
            if (haystack[i + j] != needle[j]) continue@outer
        }
        return true
    }
    return false
}

/**
 * Pure BigInteger NIST P-224 (secp224r1 / FIPS 186-4) EC KeyPair generator.
 */
private object NistP224 {
    private val P = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF000000000000000000000001", 16)
    private val A = P.subtract(BigInteger.valueOf(3))
    private val GX = BigInteger("B70E0CBD6BB4BF7F321390B94A03C1D356C21122343280D6115C1D21", 16)
    private val GY = BigInteger("BD376388B5F723FB4C22DFE6CD4375A05A07476444D5819985007E34", 16)
    private val N = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFF16A2E0B8F03E13DD29455C5C2A3D", 16)
    private val TWO = BigInteger.valueOf(2)
    private val THREE = BigInteger.valueOf(3)

    private data class Point(val x: BigInteger?, val y: BigInteger?) {
        val isInfinity: Boolean get() = x == null || y == null
    }

    data class KeyPair(
        val privateD: ByteArray,
        val publicXY: ByteArray,
        val publicUncompressed: ByteArray
    )

    fun generateKeyPair(): KeyPair {
        val rng = SecureRandom()
        var d: BigInteger
        do {
            d = BigInteger(224, rng)
        } while (d <= BigInteger.ZERO || d >= N)

        val q = scalarMultiply(Point(GX, GY), d)
        val xBytes = q.x!!.toFixedBytes(28)
        val yBytes = q.y!!.toFixedBytes(28)
        val dBytes = d.toFixedBytes(28)
        val xy = xBytes + yBytes
        val uncompressed = byteArrayOf(0x04) + xy
        return KeyPair(dBytes, xy, uncompressed)
    }

    private fun pointDouble(p: Point): Point {
        if (p.isInfinity || p.y == BigInteger.ZERO) return Point(null, null)
        val x = p.x!!
        val y = p.y!!
        val num = THREE.multiply(x.pow(2)).add(A).mod(P)
        val den = TWO.multiply(y).modInverse(P)
        val lambda = num.multiply(den).mod(P)
        val rx = lambda.pow(2).subtract(TWO.multiply(x)).mod(P)
        val ry = lambda.multiply(x.subtract(rx)).subtract(y).mod(P)
        return Point(rx, ry)
    }

    private fun pointAdd(p: Point, q: Point): Point {
        if (p.isInfinity) return q
        if (q.isInfinity) return p
        if (p.x == q.x) {
            return if (p.y == q.y) pointDouble(p) else Point(null, null)
        }
        val num = q.y!!.subtract(p.y!!).mod(P)
        val den = q.x!!.subtract(p.x!!).modInverse(P)
        val lambda = num.multiply(den).mod(P)
        val rx = lambda.pow(2).subtract(p.x).subtract(q.x).mod(P)
        val ry = lambda.multiply(p.x.subtract(rx)).subtract(p.y).mod(P)
        return Point(rx, ry)
    }

    private fun scalarMultiply(g: Point, k: BigInteger): Point {
        var result = Point(null, null)
        var addend = g
        for (bit in 0 until k.bitLength()) {
            if (k.testBit(bit)) {
                result = pointAdd(result, addend)
            }
            addend = pointDouble(addend)
        }
        return result
    }

    private fun BigInteger.toFixedBytes(length: Int): ByteArray {
        val raw = toByteArray()
        return when {
            raw.size == length -> raw
            raw.size > length -> raw.copyOfRange(raw.size - length, raw.size)
            else -> ByteArray(length - raw.size) + raw
        }
    }
}
