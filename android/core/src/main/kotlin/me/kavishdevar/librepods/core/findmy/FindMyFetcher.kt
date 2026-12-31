/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/

package me.kavishdevar.librepods.core.findmy

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * Ein Location Report, so wie Apple ihn liefert — noch **verschlüsselt**.
 *
 * Die Koordinaten stecken im [payloadBase64] und lassen sich nur mit dem privaten
 * Beacon-Schlüssel `dᵢ` des passenden Zeitfensters entschlüsseln. Deshalb ist dieser
 * Datentyp bewusst roh: er beweist, dass der Abruf funktioniert, und trennt das Netzwerk-
 * Problem von der Krypto.
 */
data class RawLocationReport(
    val id: String,
    val publishedAtEpochMs: Long,
    val statusCode: Int,
    val payloadBase64: String
)

/**
 * Ergebnis eines Abrufs.
 *
 * @param httpStatus 200 = Token gültig und Anfrage verarbeitet. 401 = Token abgelehnt
 *   (typisch, wenn die Anisette-Machine-ID nicht zur Client-Plattform passt). 0 = die
 *   Anfrage hat das Netzwerk nie erreicht.
 * @param error Nur gesetzt, wenn gar keine Antwort ausgewertet werden konnte.
 */
data class FindMyFetchResult(
    val httpStatus: Int,
    val reports: List<RawLocationReport> = emptyList(),
    val error: String? = null,
    /**
     * Was die Antwort **strukturell** enthielt - Laenge, Schluessel, Anzahl Eintraege.
     *
     * Ohne das ist „0 Reports" nicht von „Parser sucht am falschen Schluessel" zu
     * unterscheiden: beides sieht im Bericht gleich aus.
     */
    val summary: String? = null
) {
    val isSuccess: Boolean get() = httpStatus == 200 && error == null
}

/**
 * Ruft Location Reports aus Apples Find-My-Backend ab.
 *
 * Der Ablauf, soweit öffentlich dokumentiert und in OpenHaystack/FindMy.py belegt:
 *
 * ```text
 * POST https://gateway.icloud.com/acsnservice/fetch
 * Authorization: Basic base64("<dsid>:<searchPartyToken>")
 * Body: {"search": [{"startDate": <ms>, "endDate": <ms>,
 *                   "ids": ["<base64(SHA256(publicKey.X||Y))>", …]}]}
 * ```
 *
 * Wichtig: die Kennung ist `SHA256(Pᵢ.X)[0:28]` – ausschließlich die X-Koordinate, gekürzt
 * auf 28 Byte. Aus dem 28-Byte-Beacon auf der Luft lässt sie sich nicht bilden, der volle
 * Punkt ist nötig. Deshalb liefert [BeaconKeySource] `d₀`/`SK₀`, nicht den Beacon.
 *
 * Der Abruf allein genügt nicht: ohne `dᵢ` bleibt der Payload unlesbar. Diese Klasse macht
 * deshalb genau einen Schritt — und meldet ehrlich, was das Backend geantwortet hat.
 */
object FindMyFetcher {

    private const val TAG = "FindMyFetcher"
    /**
     * Die **v2**-Schnittstelle, nicht `acsnservice/fetch`.
     *
     * <p>Der alte Pfad nimmt `{"search": [{"ids": …}]}` entgegen und antwortet mit HTTP 200 und
     * leerem `results` - ein Erfolg, der nichts bedeutet. Die Referenz (FindMy.py,
     * `_ENDPOINT_REPORTS_FETCH`) spricht diese URL an und schickt `primaryIds`/`secondaryIds`
     * getrennt, weil der Server beide Ratchets unterschiedlich behandelt.
     */
    private const val ENDPOINT = "https://gateway.icloud.com/findmyservice/v2/fetch"

    /** Apples eigener Client-Name; ohne ihn behandelt der Dienst die Anfrage anders. */
    private const val CLIENT_BUNDLE = "com.apple.icloud.searchpartyuseragent"

    /** Bei 200 mit leerem Body (FindMy.py #185). */
    private const val MAX_ATTEMPTS = 5

    /**
     * @param authorizationHeader vollständiger `Authorization`-Wert, also
     *   `Basic <base64(dsid:searchPartyToken)>`. Wird manuell übergeben, solange es keinen
     *   Anisette-Login gibt.
     * @param idHashes je Eintrag `SHA256(Pᵢ.X)[0:28]` des rotierten Public Keys
     *   (siehe [BeaconRatchet.DerivedKey.idHash]).
     */
    /**
     * Die Kennungen **eines** Geraets.
     *
     * <p>Ein Eintrag pro Geraet, nicht alle in einem: die Referenz schickt
     * `for device_keys in devices` und legt je Eintrag `primaryIds`/`secondaryIds` **eines**
     * Zubehoers ab. Case, linker und rechter Bud sind dort drei Eintraege.
     */
    data class DeviceKeySet(
        val primary: List<ByteArray>,
        val secondary: List<ByteArray>
    )

    fun fetch(
        authorizationHeader: String,
        /** Ein Eintrag je Zubehoer (Case, links, rechts). */
        devices: List<DeviceKeySet>,
        startDateEpochMs: Long,
        endDateEpochMs: Long,
        timeoutMs: Int = 20_000,
        /**
         * Zusaetzliche Header - die Anisette-Werte (`X-Apple-I-MD`, `X-Mme-Device-Id`, …).
         *
         * Ohne sie antwortet `acsnservice` mit 401/403: das `Basic`-Auth allein identifiziert
         * nur das Konto, nicht die Maschine, die fragt.
         */
        extraHeaders: Map<String, String> = emptyMap()
    ): FindMyFetchResult {
        if (authorizationHeader.isBlank()) {
            return FindMyFetchResult(0, error = "Authorization missing")
        }
        val all = devices.flatMap { it.primary + it.secondary }
        if (all.isEmpty()) return FindMyFetchResult(0, error = "no key hashes given")
        if (all.any { it.size != BeaconRatchet.ID_HASH_BYTES }) {
            return FindMyFetchResult(
                0,
                error = "every Find My ID must be ${BeaconRatchet.ID_HASH_BYTES} bytes long"
            )
        }
        if (startDateEpochMs > endDateEpochMs) {
            return FindMyFetchResult(0, error = "invalid time window")
        }

        fun encode(values: List<ByteArray>) = JSONArray().apply {
            values.forEach { put(Base64.getEncoder().encodeToString(it)) }
        }

        val fetchEntries = JSONArray()
        devices.forEach { device ->
            fetchEntries.put(
                JSONObject().apply {
                    put("ownedDeviceIds", JSONArray())
                    put("keyType", 1)
                    put("startDate", startDateEpochMs)
                    put("startDateSecondary", startDateEpochMs)
                    put("endDate", endDateEpochMs)
                    put("primaryIds", encode(device.primary))
                    put("secondaryIds", encode(device.secondary))
                }
            )
        }
        val body = JSONObject()
            .put(
                "clientContext",
                JSONObject()
                    .put("clientBundleIdentifier", CLIENT_BUNDLE)
                    .put("policy", "foregroundClient")
            )
            .put("fetch", fetchEntries)
            .toString()

        for (attempt in 1..MAX_ATTEMPTS) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Authorization", authorizationHeader)
                    extraHeaders.forEach { (name, value) ->
                        if (value.isNotBlank()) setRequestProperty(name, value)
                    }
                }
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                val status = connection.responseCode
                val stream =
                    if (status in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.let {
                    BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
                }.orEmpty()

                if (status !in 200..299) {
                    Log.w(TAG, "fetch: HTTP $status – ${text.take(200)}")
                    return FindMyFetchResult(status, error = "HTTP $status: ${text.take(200)}")
                }

                // **Apple antwortet gelegentlich mit 200 und leerem Body.** Das ist kein
                // „keine Reports", sondern ein bekannter Serverfehler (FindMy.py #185); die
                // Referenz versucht es bis zu fuenfmal mit steigender Wartezeit.
                if (text.isBlank()) {
                    if (attempt < MAX_ATTEMPTS) {
                        Log.w(TAG, "fetch: 200 mit leerem Body, Versuch $attempt")
                        Thread.sleep(2_000L * attempt)
                        continue
                    }
                    return FindMyFetchResult(status, error = "200 with empty body (5 attempts)")
                }

                return FindMyFetchResult(
                    status,
                    reports = parse(text),
                    summary = describe(text)
                )
            } catch (t: Throwable) {
                Log.e(TAG, "fetch fehlgeschlagen", t)
                return FindMyFetchResult(0, error = "${t.javaClass.simpleName}: ${t.message}")
            } finally {
                connection?.disconnect()
            }
        }
        return FindMyFetchResult(0, error = "unreachable")
    }

    /**
     * Liest `results[]` aus der Antwort.
     *
     * `statusCode` 0 bedeutet „Report vorhanden"; alles andere sind Fehler pro Eintrag und
     * werden mitgeliefert, statt sie stillschweigend zu verwerfen.
     */
    /** Kurzbeschreibung der Antwort fuer den Bericht - ohne Nutzlast, ohne Geheimnisse. */
    private fun describe(json: String): String {
        if (json.isBlank()) return "leer"
        return runCatching {
            val root = JSONObject(json)
            val keys = root.keys().asSequence().toList()
            val locations = root.optJSONObject("acsnLocations")
            val entries = locations?.optJSONArray("locationPayload")
            var payloads = 0
            if (entries != null) {
                for (i in 0 until entries.length()) {
                    val entry = entries.optJSONObject(i) ?: continue
                    payloads += entry.optJSONArray("locationInfo")?.length()
                        ?: if (entry.optString("payload").isNotEmpty()) 1 else 0
                }
            }
            "len=${json.length} keys=$keys acsnLocations=${locations != null} " +
                "status=${locations?.optString("statusCode")} " +
                "ids=${entries?.length() ?: -1} payloads=$payloads"
        }.getOrElse { "len=${json.length} nicht lesbar: ${it.javaClass.simpleName}" }
    }

    private fun parse(json: String): List<RawLocationReport> {
        if (json.isBlank()) return emptyList()
        return try {
            val root = JSONObject(json)
            // Die v2-Antwort traegt ihre Ergebnisse unter `acsnLocations`, und deren
            // `statusCode` ist ein **String**. Ein anderer Wert als "200" heisst: der Dienst
            // hat die Anfrage verstanden und abgelehnt - das gehoert ins Log, nicht in ein
            // stilles „keine Reports".
            val locations = root.optJSONObject("acsnLocations") ?: run {
                Log.w(TAG, "Antwort ohne acsnLocations: ${json.take(160)}")
                return emptyList()
            }
            val status = locations.optString("statusCode")
            if (status.isNotEmpty() && status != "200") {
                Log.w(TAG, "acsnLocations.statusCode=$status")
                return emptyList()
            }
            val results = locations.optJSONArray("locationPayload") ?: return emptyList()
            buildList {
                // **Ein Eintrag je Kennung, mit einer Liste von Payloads darunter.**
                // Die v2-Antwort sieht so aus:
                //   {"id": "<b64 hashed key>", "locationInfo": ["<b64>", "<b64>", …]}
                // Ein Feld `payload` gibt es hier nicht - wer es erwartet, bekommt einen
                // leeren String und damit "0 B" zu entschluesseln.
                for (i in 0 until results.length()) {
                    val entry = results.optJSONObject(i) ?: continue
                    val id = entry.optString("id")
                    if (id.isEmpty()) continue

                    val infos = entry.optJSONArray("locationInfo")
                    if (infos != null) {
                        for (index in 0 until infos.length()) {
                            val payload = infos.optString(index)
                            if (payload.isNotEmpty()) {
                                add(
                                    RawLocationReport(
                                        id = id,
                                        publishedAtEpochMs = 0L,
                                        statusCode = 0,
                                        payloadBase64 = payload
                                    )
                                )
                            }
                        }
                    } else {
                        // Aeltere Form mit einem einzelnen Feld - bleibt als Rueckfallweg.
                        val single = entry.optString("payload")
                        if (single.isNotEmpty()) {
                            add(
                                RawLocationReport(
                                    id = id,
                                    publishedAtEpochMs = entry.optLong("datePublished"),
                                    statusCode = entry.optInt("statusCode"),
                                    payloadBase64 = single
                                )
                            )
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Antwort nicht lesbar", t)
            emptyList()
        }
    }
}
