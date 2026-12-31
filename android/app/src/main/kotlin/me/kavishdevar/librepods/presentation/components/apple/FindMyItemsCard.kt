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

package me.kavishdevar.librepods.presentation.components.apple

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.debug.CaseLocationFetcher
import me.kavishdevar.librepods.debug.FindMyAutoRefresh
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import me.kavishdevar.librepods.findmy.FindMyPython
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Standort der drei AirPods-Teile: Case, linker und rechter Bud.
 *
 * <p><b>Keine Karte im Sinne einer Kartendarstellung.</b> Das Projekt hat keine Karten-SDK-
 * Abhaengigkeit, und eine einzubauen waere eine eigene Entscheidung (Konto, Kacheln, Groesse).
 * Diese Karte zeigt das, was Apple liefert: pro Teil den letzten bekannten Punkt mit Zeit und
 * Genauigkeit. Ein Tipp auf eine Zeile oeffnet den Punkt in der Karten-App des Geraets.
 *
 * <p><b>Die Daten kommen aus der Ablage, nicht aus dem Netz.</b> Angezeigt wird der zuletzt
 * abgerufene Stand; „Aktualisieren" holt neu. Das ist bewusst getrennt: ein Abruf ohne
 * Fremdsichtung liefert nichts Neues, und die Anzeige soll dann nicht leer werden.
 */
@Composable
fun FindMyItemsCard(backdrop: Backdrop = rememberLayerBackdrop()) {
    val context = LocalContext.current
    val keys = remember(context) { FindMyKeyVault(context) }
    val account = remember(context) { FindMyKeyVault.forAccount(context) }
    val locations = remember(context) { FindMyKeyVault.forLocation(context) }
    val importer = remember(context) { PythonFindMyCloudImporter(context) }
    val scope = rememberCoroutineScope()

    var items by remember { mutableStateOf<List<FindMyItem>>(emptyList()) }
    var hasKeys by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var autoEnabled by remember { mutableStateOf(FindMyAutoRefresh.isEnabled(context)) }
    var autoInfo by remember { mutableStateOf(FindMyAutoRefresh.lastRun(context)) }

    suspend fun reload() {
        val snapshot = withContext(Dispatchers.IO) { readItems(keys, locations) }
        items = snapshot.first
        hasKeys = snapshot.second
        autoInfo = FindMyAutoRefresh.lastRun(context)
        autoEnabled = FindMyAutoRefresh.isEnabled(context)
    }

    LaunchedEffect(keys, locations) { reload() }

    StyledList(
        title = "Find My",
        description = "Zuletzt bekannter Standort von Case, linkem und rechtem AirPod. " +
            "Die Punkte stammen von fremden Apple-Geräten, die die AirPods gesehen haben."
    ) {
        item { _, _ ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!hasKeys) {
                    Text(
                        text = "Noch keine Schlüssel. In den Einstellungen unter " +
                            "„iCloud-Import (Debug)" + "\u201C anmelden und die Beacons abrufen.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    return@item
                }

                items.forEach { item ->
                    FindMyItemRow(
                        item = item,
                        onClick = { item.open(context) }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StyledButton(
                        onClick = {
                            scope.launch {
                                busy = true
                                status = "Aktualisiere …"
                                val report = runCatching {
                                    val lines = StringBuilder()
                                    CaseLocationFetcher(
                                        context,
                                        keys,
                                        account,
                                        locations,
                                        FindMyPython.anisette(),
                                        refreshToken = {
                                            val body = importer.refreshTokens()
                                            val json = runCatching { JSONObject(body) }.getOrNull()
                                            if (json?.optBoolean("ok") == true &&
                                                json.optBoolean("hasToken")
                                            ) {
                                                account.save(body)
                                                body
                                            } else {
                                                null
                                            }
                                        }
                                    ).run(24) { line -> lines.append(line).append('\n') }
                                    lines.toString()
                                }
                                status = summarize(report.getOrNull() ?: report.exceptionOrNull()?.message)
                                reload()
                                busy = false
                            }
                        },
                        backdrop = backdrop,
                        surfaceColor = MaterialTheme.colorScheme.primary,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        enabled = !busy,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = if (busy) "Läuft …" else "Aktualisieren",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                status?.let {
                    Text(text = it, style = MaterialTheme.typography.bodySmall)
                }

                // Automatik: WorkManager ruft alle 15 Minuten ab, auch wenn die App zu ist.
                // `Switch` statt `styledToggle`, weil das hier eine Karte und kein
                // Einstellungs-Eintrag ist - und der Schalter direkt neben seinem Text steht.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Automatisch aktualisieren",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = autoInfo?.let { "alle 15 min · zuletzt $it" }
                                ?: "alle 15 min · noch nicht gelaufen",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = autoEnabled,
                        onCheckedChange = { enabled ->
                            autoEnabled = enabled
                            FindMyAutoRefresh.setEnabled(context, enabled)
                            autoInfo = FindMyAutoRefresh.lastRun(context)
                        }
                    )
                }
            }
        }
    }
}

/** Eine Zeile: Name, letzter Punkt, Zeit. Tippen oeffnet die Karten-App. */
@Composable
private fun FindMyItemRow(item: FindMyItem, onClick: () -> Unit) {
    val point = item.latest
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .clickable(enabled = point != null, onClick = onClick)
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(item.label, style = MaterialTheme.typography.titleSmall)
            Text(
                text = point?.let { ago(it.publishedAtEpochMs) } ?: "unbekannt",
                style = MaterialTheme.typography.labelMedium
            )
        }
        if (point == null) {
            Text(
                text = "noch keine Sichtung gesichert",
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            Text(
                text = "%.6f, %.6f · ±%d m · confidence %d".format(
                    Locale.US, point.latitude, point.longitude, point.accuracy, point.confidence
                ),
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = SimpleDateFormat("dd.MM. HH:mm", Locale.US)
                    .format(Date(point.publishedAtEpochMs)),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

internal data class FindMyPoint(
    val publishedAtEpochMs: Long,
    val latitude: Double,
    val longitude: Double,
    val accuracy: Int,
    val confidence: Int,
    val sourceLabel: String = "iCloud"
)

internal data class FindMyItem(val label: String, val record: String, val latest: FindMyPoint?) {
    fun open(context: android.content.Context) {
        val point = latest ?: return
        val uri = Uri.parse(
            "geo:${point.latitude},${point.longitude}?q=" +
                "${point.latitude},${point.longitude}(${Uri.encode(label)})"
        )
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
    }
}

/** Die drei Teile in fester Reihenfolge, auch wenn ein Record (noch) fehlt. */
private val RECORD_ORDER = listOf(
    "Case" to "Charging Case",
    "left" to "Left AirPod",
    "right" to "Right AirPod"
)

/**
 * Liest die Ablage und gruppiert die Punkte je Record.
 *
 * @return die Zeilen und ob ueberhaupt Schluessel vorliegen
 */
internal fun readItems(keys: FindMyKeyVault, locations: FindMyKeyVault): Pair<List<FindMyItem>, Boolean> {
    val keysPayload = keys.load()
    val present = runCatching {
        val array = JSONObject(keysPayload!!).optJSONArray("beacons")
        (0 until (array?.length() ?: 0)).mapNotNull {
            array?.optJSONObject(it)?.optString("name")
        }.filter { it.isNotEmpty() }.toSet()
    }.getOrDefault(emptySet())

    val byRecord = runCatching {
        val payload = locations.load() ?: return@runCatching emptyMap<String, FindMyPoint>()
        val reports = JSONObject(payload).optJSONArray("reports") ?: return@runCatching emptyMap()
        buildMap {
            for (index in 0 until reports.length()) {
                val report = reports.optJSONObject(index) ?: continue
                val record = report.optString("record")
                if (record.isEmpty() || containsKey(record)) continue   // neueste zuerst
                put(
                    record,
                    FindMyPoint(
                        publishedAtEpochMs = report.optLong("publishedAt"),
                        latitude = report.optDouble("latitude"),
                        longitude = report.optDouble("longitude"),
                        accuracy = report.optInt("accuracy"),
                        confidence = report.optInt("confidence")
                    )
                )
            }
        }
    }.getOrDefault(emptyMap())

    val items = RECORD_ORDER.map { (record, label) ->
        FindMyItem(
            label = label,
            record = record,
            latest = byRecord[record].takeIf { present.contains(record) || byRecord.containsKey(record) }
        )
    }
    return items to (keysPayload != null && present.isNotEmpty())
}

internal fun ago(epochMs: Long): String {
    val minutes = (System.currentTimeMillis() - epochMs) / 60_000
    return when {
        minutes < 1 -> "Just now"
        minutes < 60 -> "${minutes}m ago"
        minutes < 48 * 60 -> "${minutes / 60}h ago"
        else -> "${minutes / (24 * 60)}d ago"
    }
}

internal fun summarize(report: String?): String? {
    if (report.isNullOrBlank()) return null
    val lines = report.lines().filter { it.isNotBlank() }
    val newest = lines.firstOrNull { it.startsWith("neuester:") }
    if (newest != null) return newest.replaceFirst("neuester:", "Latest:")
    val none = lines.firstOrNull { it.contains("kein Report im Fenster") }
    if (none != null) return "No sightings in the last 24h."
    val http = lines.firstOrNull { it.startsWith("HTTP") }
    return http ?: lines.lastOrNull()
}
