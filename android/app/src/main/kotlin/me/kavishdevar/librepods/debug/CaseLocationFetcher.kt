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

package me.kavishdevar.librepods.debug

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.findmy.BeaconKeyMaterial
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.core.findmy.FindMyFetcher
import me.kavishdevar.librepods.core.findmy.FindMyKeyImport
import me.kavishdevar.librepods.core.findmy.FindMyReportDecryptor
import me.kavishdevar.librepods.core.findmy.FindMySighting
import me.kavishdevar.librepods.core.findmy.mergeSightings
import me.kavishdevar.librepods.findmy.AnisetteHeaders
import me.kavishdevar.librepods.findmy.FindMyPython
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** How a location refresh ended, so callers do not have to interpret the log. */
enum class FindMyRefreshResult { UPDATED, NO_SIGHTINGS, NO_KEYS, SIGN_IN_REQUIRED, FAILED }

/**
 * Holt den Standort eines importierten Beacons aus Apples Netzwerk.
 *
 * <p><b>Der Ablauf.</b> Fuer das gewaehlte Zeitfenster werden alle Ratchet-Schritte abgeleitet
 * (Primary: 15 Minuten, Secondary: 24 Stunden), jede Kennung `SHA256(advKey)` mit ihrem `dᵢ` in
 * einer Tabelle gemerkt, und die Kennungen in Bloecken von hoechstens 256 an
 * `acsnservice/fetch` geschickt. Jeder zurueckkommende Report wird mit genau dem `dᵢ`
 * entschluesselt, dessen Kennung er traegt - ohne diese Zuordnung waere er unlesbar.
 *
 * <p><b>Warum ein weites Fenster.</b> Ein enges Fenster um „jetzt" liefert legitim
 * `results: []`, solange der Beacon in Reichweite des eigenen iPhones ist: dann gibt es keine
 * Fremdgeraete-Sichtungen. Erst ueber 24 Stunden - oder besser 7 Tage - kommen die Momente
 * mit hinein, in denen er unterwegs war.
 *
 * <p><b>Keine Tokens im Log.</b> Ausgegeben werden Status, Anzahlen, Zeitstempel und
 * Koordinaten. `searchPartyToken` und die Anisette-Header bleiben in der Anfrage.
 */
class CaseLocationFetcher(
    private val context: Context,
    private val keyVault: FindMyKeyVault,
    private val accountVault: FindMyKeyVault,
    private val locationVault: FindMyKeyVault,
    private val anisette: AnisetteHeaders?,
    /**
     * Holt bei einem 401 einen frischen Token - oder `null`, wenn eine neue Anmeldung noetig ist.
     *
     * Ohne diesen Haken muesste der Nutzer nach Ablauf des Tokens den ganzen Weg neu gehen,
     * obwohl die Sitzung im selben App-Lauf noch lebt.
     */
    private val refreshToken: (suspend () -> String?)? = null
) {

    private val iso = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    /**
     * @param hours Zeitfenster in Stunden (24 oder 168)
     * @param preferredName Recordname, der bevorzugt wird - „Case" beim AirPods-Case
     */
    suspend fun run(
        hours: Long,
        preferredName: String = "Case",
        log: (String) -> Unit
    ): FindMyRefreshResult = withContext(Dispatchers.IO) {
        val keysPayload = keyVault.load()
        if (keysPayload == null) {
            log("No Find My keys stored - sign in to iCloud and recover them first")
            return@withContext FindMyRefreshResult.NO_KEYS
        }
        val accountPayload = accountVault.load()
        if (accountPayload == null) {
            log("No iCloud session stored - sign in first")
            return@withContext FindMyRefreshResult.SIGN_IN_REQUIRED
        }

        val account = runCatching { JSONObject(accountPayload) }.getOrNull()
        val dsid = account?.optString("dsid").orEmpty()
        val token = account?.optString("searchPartyToken").orEmpty()
        if (dsid.isEmpty() || token.isEmpty()) {
            log("iCloud session is incomplete - sign in again")
            return@withContext FindMyRefreshResult.SIGN_IN_REQUIRED
        }
        log("Konto: dsid ok, Token len=${token.length}")

        val entries = materials(keysPayload)
        if (entries.isEmpty()) {
            log("No usable Find My keys stored")
            return@withContext FindMyRefreshResult.NO_KEYS
        }
        // **Alle Records abfragen, nicht nur einen.** Case, linke und rechte Bud werden
        // unabhaengig voneinander gesehen; nur der Case zu fragen laesst zwei Drittel der
        // moeglichen Reports liegen. Der iPhone-Record bleibt aussen vor - das ist das
        // eigene Geraet und liefert per Definition keine Fremdsichtung.
        val targets = entries.filterNot { it.second.equals("iPhone", true) }

        val now = System.currentTimeMillis()
        val start = now - hours * 3_600_000L

        val ids = LinkedHashMap<String, BeaconRatchet.DerivedKey>()
        val namesById = HashMap<String, String>()
        // **Ein Eintrag pro Zubehoer**, nicht alle Kennungen in einem: die Referenz schickt
        // `for device_keys in devices`. Case, links und rechts sind dort drei Eintraege.
        val deviceSets = ArrayList<FindMyFetcher.DeviceKeySet>()
        var primaryTotal = 0
        var secondaryTotal = 0

        targets.forEach { (material, name) ->
            val anchor = material.ratchetAnchorEpochMs
            if (anchor == null) {
                log("$name: ohne Zeitanker - übersprungen")
                return@forEach
            }
            // Kleiner Puffer auf beiden Seiten: die Uhr des Geraets und Apples Zeitfenster sind
            // nicht dieselbe, und ein Report genau an der Kante waere sonst nicht zuordenbar.
            // Vor dem Anker gibt es keine Schluessel - deshalb die untere Grenze bei 0.
            val primaryFrom = (((start - anchor) / PRIMARY_STEP_MS).toInt() - 1).coerceAtLeast(0)
            val primaryTo = (((now - anchor) / PRIMARY_STEP_MS).toInt() + 1).coerceAtLeast(0)
            val secondaryFrom = (((start - anchor) / SECONDARY_STEP_MS).toInt() - 1).coerceAtLeast(0)
            val secondaryTo = (((now - anchor) / SECONDARY_STEP_MS).toInt() + 1).coerceAtLeast(0)

            val primary = BeaconRatchet.deriveRange(material, primaryFrom, primaryTo)
            val secondary = BeaconRatchet.deriveSecondaryRange(material, secondaryFrom, secondaryTo)

            primary.forEach {
                ids[idOf(it)] = it; namesById[idOf(it)] = name
            }
            secondary.forEach {
                ids[idOf(it)] = it; namesById[idOf(it)] = name
            }
            // Bei mehr als 256 Kennungen muss geteilt werden; jedes Teil behaelt den Namen.
            primary.chunked(MAX_IDS_PER_REQUEST).forEach { chunk ->
                deviceSets += FindMyFetcher.DeviceKeySet(
                    primary = chunk.map { it.idHash },
                    secondary = secondary.map { it.idHash }
                )
            }
            primaryTotal += primary.size
            secondaryTotal += secondary.size
            log(
                "$name: Anker ${iso.format(Date(anchor))} · primary $primaryFrom..$primaryTo " +
                    "(${primary.size}) · secondary $secondaryFrom..$secondaryTo (${secondary.size})"
            )
        }

        if (ids.isEmpty()) {
            log("Could not derive any key IDs")
            return@withContext FindMyRefreshResult.FAILED
        }
        log(
            "Fenster: $hours h · ${targets.size} Record(s) · primary $primaryTotal · " +
                "secondary $secondaryTotal · IDs ${ids.size} · ${deviceSets.size} Eintrag/Einträge"
        )

        // **Ohne Anisette-Header antwortet Apple mit 401 und leerem Body.** Das sieht wie ein
        // abgelaufener Token aus, ist aber ein fehlender Maschinen-Nachweis - deshalb bricht
        // der Abruf hier ab, statt eine Anfrage zu schicken, die scheitern muss.
        // **Die Anisette-Quelle existiert erst, wenn die Bridge einmal benutzt wurde.** Sie
        // entsteht in `FindMyPython.ensureStarted`, und das rief bisher nur der Login auf -
        // deshalb war nach einem Neustart „keine Anisette-Quelle" zu sehen und der Abruf
        // brach ab, obwohl der gespeicherte Token gueltig war. Hier wird sie bei Bedarf
        // geweckt, statt den Nutzer erneut anmelden zu lassen.
        val source = anisette ?: run {
            log("Anisette-Quelle wird initialisiert …")
            FindMyPython.ensureStarted(context)
            FindMyPython.anisette()
        }
        val headers = anisetteHeaders(source, log)
            ?: return@withContext FindMyRefreshResult.FAILED

        val authorization = "Basic " + Base64.encodeToString(
            "$dsid:$token".toByteArray(Charsets.UTF_8), Base64.NO_WRAP
        )
        var httpStatus = 0
        var received = 0
        val sightings = mutableListOf<FindMySighting>()

        // Ein einzelner Retry nach einer Token-Erneuerung. Als Zustand statt als Rekursion:
        // ein Selbstaufruf im `withContext`-Block hat die Typinferenz in die Kniee gezwungen,
        // und ein Flag sagt ausserdem genau, was gemeint ist - "hoechstens einmal erneuern".
        var tokenRenewed = false
        var authorizationHeader = authorization

        run {
            var result = FindMyFetcher.fetch(
                authorizationHeader = authorizationHeader,
                devices = deviceSets,
                startDateEpochMs = start,
                endDateEpochMs = now,
                extraHeaders = headers
            )

            if (result.httpStatus == 401 && !tokenRenewed && refreshToken != null) {
                tokenRenewed = true
                log("HTTP 401 - Token wird erneuert …")
                val renewed = runCatching { refreshToken.invoke() }.getOrNull()
                val freshHeader = renewed?.let { newSnapshot ->
                    val json = runCatching { JSONObject(newSnapshot) }.getOrNull()
                    val newToken = json?.optString("searchPartyToken").orEmpty()
                    val newDsid = json?.optString("dsid").orEmpty()
                    if (json?.optBoolean("ok") == true && newToken.isNotEmpty()) {
                        "Basic " + Base64.encodeToString(
                            "${newDsid.ifEmpty { dsid }}:$newToken".toByteArray(Charsets.UTF_8),
                            Base64.NO_WRAP
                        )
                    } else {
                        null
                    }
                }
                if (freshHeader != null) {
                    authorizationHeader = freshHeader
                    log("Token erneuert - Abruf wird wiederholt")
                    result = FindMyFetcher.fetch(
                        authorizationHeader = authorizationHeader,
                        devices = deviceSets,
                        startDateEpochMs = start,
                        endDateEpochMs = now,
                        extraHeaders = headers
                    )
                }
            }

            httpStatus = result.httpStatus
            // **Immer zeigen, was zurueckkam** - auch bei 0 Treffern. Sonst ist "niemand hat
            // ihn gesehen" nicht von "Parser sucht am falschen Schluessel" zu unterscheiden.
            result.summary?.let { log("Antwort: $it") }
            if (result.error != null) {
                // 401 mit **gesetzten** Headern heisst: der gespeicherte Token gilt nicht mehr.
                // Das ist die eine Lage, in der ein neuer Login wirklich noetig ist - und der
                // Log soll sie von „Header fehlten" unterscheiden.
                val hint = if (httpStatus == 401) {
                    " - token expired, sign in again"
                } else {
                    ""
                }
                log("HTTP $httpStatus · ${result.error}$hint")
                return@withContext if (httpStatus == 401) {
                    FindMyRefreshResult.SIGN_IN_REQUIRED
                } else {
                    FindMyRefreshResult.FAILED
                }
            }
            received += result.reports.size

            result.reports.forEach { report ->
                if (report.statusCode != 0) {
                    log("Report mit statusCode=${report.statusCode} - übersprungen")
                    return@forEach
                }

                val key = ids[report.id]
                if (key == null) {
                    // Die Kennung passt zu keinem abgeleiteten Schluessel. Das kann an der
                    // Base64-Schreibweise liegen (Padding, URL-safe) - deshalb mit Laenge
                    // und Anfang im Log, statt still zu verwerfen.
                    log(
                        "Kennung nicht zugeordnet: len=${report.id.length} " +
                            "id=${report.id.take(12)}…"
                    )
                    return@forEach
                }

                val payload = runCatching {
                    Base64.decode(report.payloadBase64, Base64.DEFAULT)
                }.getOrNull()
                if (payload == null) {
                    log("Payload nicht dekodierbar (len=${report.payloadBase64.length})")
                    return@forEach
                }

                val clear = FindMyReportDecryptor.decrypt(key.privateKeyD, payload)
                if (clear == null) {
                    // Layout-Diagnose: stimmt die Laenge, und steht das 0x04 an der erwarteten
                    // Stelle? Bei 89 Byte liegt das Zusatzbyte hinter dem Zeitstempel.
                    val b4 = payload.getOrNull(4)?.toInt()?.and(0xFF)
                    val b5 = payload.getOrNull(5)?.toInt()?.and(0xFF)
                    val b6 = payload.getOrNull(6)?.toInt()?.and(0xFF)
                    log(
                        "nicht entschlüsselbar: payload=${payload.size} B " +
                            "data[4]=0x%02X data[5]=0x%02X data[6]=0x%02X".format(b4, b5, b6)
                    )
                    return@forEach
                }

                sightings += FindMySighting(
                    record = namesById[report.id].orEmpty(),
                    publishedAtEpochMs = clear.publishedAtEpochMs,
                    latitude = clear.latitude,
                    longitude = clear.longitude,
                    accuracyMeters = clear.horizontalAccuracyMeters,
                    confidence = clear.confidence,
                    step = key.index,
                    extended = clear.extended
                )
            }
        }

        log(
            "HTTP $httpStatus · $primaryTotal primary + $secondaryTotal secondary in " +
                "${deviceSets.size} Eintrag/Einträgen · $received Report(s), " +
                "${sightings.size} entschlüsselt"
        )

        val newest = sightings.maxByOrNull { it.publishedAtEpochMs }
        if (newest == null) {
            log("kein Report im Fenster - bei $hours h durchaus normal, wenn er in iPhone-Nähe war")
            return@withContext FindMyRefreshResult.NO_SIGHTINGS
        }
        log(
            "neuester: ${iso.format(Date(newest.publishedAtEpochMs))} · " +
                "${"%.6f".format(Locale.US, newest.latitude)}, " +
                "${"%.6f".format(Locale.US, newest.longitude)} · " +
                "±${newest.accuracyMeters} m · confidence ${newest.confidence} · " +
                "${newest.record}, step ${newest.step}" +
                if (newest.extended) " · 89-Byte" else ""
        )

        // **Fuer die Anzeige sichern.** Der Bericht oben verschwindet mit dem Log; der
        // Standort soll einen Neustart ueberleben, ohne dass neu abgerufen werden muss.
        // Merged with earlier sightings, so a component without a new report keeps its last location.
        val saved = runCatching {
            locationVault.save(serialise(hours, mergeSightings(storedSightings(), sightings)))
        }
            .onSuccess { log("Standort gesichert (" + FindMyKeyVault.LOCATION_PATH + ")") }
            .onFailure { log("Standort nicht sicherbar: " + it.javaClass.simpleName) }
        if (saved.isSuccess) FindMyRefreshResult.UPDATED else FindMyRefreshResult.FAILED
    }

    private fun storedSightings(): List<FindMySighting> = runCatching {
        val reports = JSONObject(locationVault.load() ?: return emptyList()).getJSONArray("reports")
        (0 until reports.length()).map { reports.getJSONObject(it) }.map {
            FindMySighting(
                record = it.optString("record"),
                publishedAtEpochMs = it.getLong("publishedAt"),
                latitude = it.getDouble("latitude"),
                longitude = it.getDouble("longitude"),
                accuracyMeters = it.optInt("accuracy"),
                confidence = it.optInt("confidence"),
                step = it.optInt("step", -1),
                extended = it.optBoolean("extended")
            )
        }
    }.getOrDefault(emptyList())

    /** Die gefundenen Punkte als JSON - neueste zuerst. */
    private fun serialise(hours: Long, sightings: List<FindMySighting>): String {
        val array = org.json.JSONArray()
        sightings.forEach { sighting ->
            array.put(
                JSONObject()
                    .put("publishedAt", sighting.publishedAtEpochMs)
                    .put("latitude", sighting.latitude)
                    .put("longitude", sighting.longitude)
                    .put("accuracy", sighting.accuracyMeters)
                    .put("confidence", sighting.confidence)
                    // Welcher Record es war, getrennt vom Ratchet-Schritt: die Anzeige gruppiert
                    // danach (Case / links / rechts), der Schritt ist nur Diagnose.
                    .put("record", sighting.record)
                    .put("step", sighting.step)
                    .put("extended", sighting.extended)
            )
        }
        return JSONObject()
            .put("fetchedAt", System.currentTimeMillis())
            .put("hours", hours)
            .put("reports", array)
            .toString()
    }

    private fun idOf(key: BeaconRatchet.DerivedKey): String =
        Base64.encodeToString(key.idHash, Base64.NO_WRAP)

    /** Namen aus der Ablage lesen, weil [BeaconKeyMaterial] selbst keinen traegt. */
    private fun materials(payload: String): List<Pair<BeaconKeyMaterial, String>> {
        val parsed = FindMyKeyImport.parse(payload)
        if (parsed.isEmpty()) return emptyList()
        val records = runCatching {
            val array = JSONObject(payload).optJSONArray("beacons")
            (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }
        }.getOrDefault(emptyList())

        // Die Reihenfolge von Material und Records ist dieselbe: der Import verwirft nur
        // Records ohne Schluesselmaterial, und solche gibt es in der Ablage nicht.
        return parsed.mapIndexed { index, material ->
            val name = records.getOrNull(index)?.optString("name").orEmpty()
            material to name.ifEmpty { "#" + index }
        }
    }

    /**
     * Holt einen frischen Anisette-Satz - oder meldet, warum es keinen gibt.
     *
     * <p>Der fruehere `getOrNull()`-Weg war die Ursache eines 401: ein Fehler beim Emulator
     * wurde zu einer leeren Map, und der Request ging ohne `X-Apple-I-MD` hinaus. Ein
     * fehlender Header ist kein Zustand, den man stillschweigend weiterreichen darf.
     */
    private fun anisetteHeaders(
        source: AnisetteHeaders?,
        log: (String) -> Unit
    ): Map<String, String>? {
        if (source == null) {
            log("No Anisette source - Apple answers 401 without its headers")
            return null
        }
        val json = runCatching { source.headersJson(false, "") }
            .onFailure {
                log("Anisette headers failed: ${it.javaClass.simpleName}: ${it.message}")
            }
            .getOrNull()
        if (json.isNullOrBlank()) {
            log("Anisette headers empty - request aborted")
            return null
        }
        val map = runCatching {
            val object0 = JSONObject(json)
            object0.keys().asSequence().associateWith { object0.optString(it) }
        }.getOrNull()
        if (map.isNullOrEmpty()) {
            log("Anisette headers unreadable - request aborted")
            return null
        }
        log(
            "Anisette: ${map.size} Header (MD len=${map["X-Apple-I-MD"]?.length ?: 0}, " +
                "MD-M len=${map["X-Apple-I-MD-M"]?.length ?: 0})"
        )
        return map
    }

    private companion object {
        const val MAX_IDS_PER_REQUEST = 256
        const val PRIMARY_STEP_MS = 15L * 60_000L
        const val SECONDARY_STEP_MS = 24L * 60L * 60_000L
    }
}
