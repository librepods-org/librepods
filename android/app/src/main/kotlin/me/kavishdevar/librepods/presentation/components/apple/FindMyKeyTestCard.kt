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

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.findmy.BeaconRatchet
import me.kavishdevar.librepods.core.findmy.FindMyKeyImport
import me.kavishdevar.librepods.debug.FindMyKeyTester
import me.kavishdevar.librepods.debug.CaseLocationFetcher
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import org.json.JSONObject
import me.kavishdevar.librepods.debug.FindMyKeyVault
import me.kavishdevar.librepods.findmy.FindMyPython
import me.kavishdevar.librepods.findmy.macadi.MacAdiAnisetteTest
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList

/**
 * Debug-Karte für das Find-My-Ratchet.
 *
 * Importiert den PC-Export als Copy-Paste (JSON/Plist, mehrere Records) und vergleicht die
 * abgeleiteten Schlüssel live gegen die Advertisements des Geräts – im Separated-Modus über
 * `0x004C`/`12 19`, im Near-Owner-Modus über die DULT-MAC.
 */
@Composable
fun FindMyKeyTestCard(backdrop: Backdrop = rememberLayerBackdrop()) {
    val context = LocalContext.current
    val tester = remember(context) { FindMyKeyTester(context) }
    val vault = remember(context) { FindMyKeyVault(context) }
    val accountVault = remember(context) { FindMyKeyVault.forAccount(context) }
    val locationVault = remember(context) { FindMyKeyVault.forLocation(context) }
    val importer = remember(context) { PythonFindMyCloudImporter(context) }
    // Der zuletzt gefundene Punkt, aus der Ablage geladen - ueberlebt den Neustart.
    var lastLocation by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(locationVault) {
        lastLocation = withContext(Dispatchers.IO) { readStoredLocation(locationVault) }
    }
    val logLines by tester.log.collectAsState()
    var exportText by remember { mutableStateOf("") }
    val logScroll = rememberScrollState()
    val scope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        onDispose { tester.stop() }
    }

    StyledList(
        title = "Find My Key-Test (Debug)",
        description = "Fügt den Export des PC-Tools ein (d₀, sharedSecret, optional " +
            "secondarySharedSecret/secureLocationsSharedSecret, pairingDate/alignmentDate) und " +
            "prüft die abgeleiteten Schlüssel live gegen die BLE-Advertisements."
    ) {
        item { _, _ ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = exportText,
                    onValueChange = { exportText = it },
                    label = { Text("Export einfügen (JSON, Plist oder Log-Zeile)") },
                    placeholder = { Text("{ \"privateKey\": \"…\", \"sharedSecret\": \"…\" }") },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    StyledButton(
                        onClick = { tester.importFrom(exportText) },
                        backdrop = backdrop,
                        materialButtonStyle = MaterialButtonStyle.Filled,
                        surfaceColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "Importieren",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            textAlign = TextAlign.Center
                        )
                    }

                    StyledButton(
                        onClick = { tester.scanAndCompare() },
                        backdrop = backdrop,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "Scan & vergleichen",
                            style = MaterialTheme.typography.labelLarge,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                // Keys aus der verschluesselten Ablage - ohne Passwort-Eingabe, ohne erneuten
                // iCloud-Login. Das ist der Weg, den der Nutzer im Alltag geht.
                StyledButton(
                    onClick = {
                        scope.launch {
                            val report = withContext(Dispatchers.IO) {
                                runCatching {
                                    val payload = vault.load()
                                        ?: return@runCatching "keine Ablage vorhanden"
                                    val materials = FindMyKeyImport.parse(payload)
                                    if (materials.isEmpty()) {
                                        "Ablage vorhanden, aber kein verwertbarer Datensatz"
                                    } else {
                                        tester.setMaterials(materials)
                                        "aus Ablage geladen: ${materials.size} Datensatz/Datensaetze " +
                                            "(${FindMyKeyVault.RELATIVE_PATH})"
                                    }
                                }.getOrElse { "FEHLER: ${it.javaClass.simpleName}: ${it.message}" }
                            }
                            tester.appendReport("Keys aus Ablage", report)
                        }
                    },
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Keys aus Ablage laden",
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center
                    )
                }

                // Der zuletzte gefundene Standort - ohne Abruf, direkt aus der Ablage.
                Text(
                    text = lastLocation ?: "Noch kein Standort gesichert.",
                    style = MaterialTheme.typography.bodyMedium
                )

                // Standort aus Apples Netzwerk. Zwei Fenster, weil ein enges Fenster legitim
                // leer bleibt, solange das Case beim eigenen iPhone ist.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    listOf(24L to "24 h", 168L to "7 T").forEach { (hours, label) ->
                        StyledButton(
                            onClick = {
                                tester.appendReport("Standort ($label) abrufen …", "")
                                scope.launch {
                                    runCatching {
                                        CaseLocationFetcher(
                                            context,
                                            vault,
                                            accountVault,
                                            locationVault,
                                            FindMyPython.anisette(),
                                            // 401 heisst nicht zwangslaeufig "neu anmelden":
                                            // solange die Sitzung lebt, erneuert sie sich selbst.
                                            refreshToken = {
                                                val body = importer.refreshTokens()
                                                val json = runCatching { JSONObject(body) }.getOrNull()
                                                if (json?.optBoolean("ok") == true &&
                                                    json.optBoolean("hasToken")
                                                ) {
                                                    accountVault.save(body)
                                                    body
                                                } else {
                                                    tester.appendReport(
                                                        "Token-Erneuerung",
                                                        json?.optString("message")
                                                            ?: "nicht möglich"
                                                    )
                                                    null
                                                }
                                            }
                                        ).run(hours) { line ->
                                            tester.appendReport("Standort $label", line)
                                        }
                                        withContext(Dispatchers.IO) {
                                            readStoredLocation(locationVault)
                                        }
                                    }.onSuccess { newest ->
                                        if (newest != null) lastLocation = newest
                                    }.onFailure {
                                        tester.appendReport(
                                            "Standort $label",
                                            "FEHLER: ${it.javaClass.simpleName}: ${it.message}"
                                        )
                                    }
                                }
                            },
                            backdrop = backdrop,
                            surfaceColor = MaterialTheme.colorScheme.secondaryContainer,
                            materialButtonStyle = MaterialButtonStyle.Filled,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "Case-Standort\n$label",
                                style = MaterialTheme.typography.labelMedium,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                // Der emulierte Mac: vier Nachweise ohne Apple-ID-Login. Blockiert beim ersten
                // Mal 10-30 s (CoreADI-Download, Provisioning, erster Unicorn-Lauf).
                StyledButton(
                    onClick = {
                        tester.appendReport("Anisette-Test (:macadi) gestartet …", "")
                        scope.launch {
                            val report = withContext(Dispatchers.IO) {
                                runCatching {
                                    MacAdiAnisetteTest.run(context) +
                                        "4) Bridge (bridge_selftest)\n" +
                                        FindMyPython.runSmokeTest(context)
                                }.getOrElse {
                                    "FEHLER: ${it.javaClass.simpleName}: ${it.message}"
                                }
                            }
                            tester.appendReport("Anisette-Test (:macadi)", report)
                        }
                    },
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Anisette-Test (:macadi)",
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center
                    )
                }

                // CPython-Smoke-Test: prueft auf dem Geraet, ob CPython und alle nativen
                // Wheels laden. Der Start blockiert (Assets entpacken), deshalb auf IO.
                StyledButton(
                    onClick = {
                        tester.appendReport("Python-Smoke-Test gestartet …", "")
                        scope.launch {
                            val report = withContext(Dispatchers.IO) {
                                runCatching { FindMyPython.runSmokeTest(context) }
                                    .getOrElse {
                                        "FEHLER beim Python-Start: ${it.javaClass.simpleName}: ${it.message}"
                                    }
                            }
                            tester.appendReport("Python-Smoke-Test", report)
                        }
                    },
                    backdrop = backdrop,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Python-Smoke-Test",
                        style = MaterialTheme.typography.labelLarge,
                        textAlign = TextAlign.Center
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    StyledButton(onClick = { tester.clear() }, backdrop = backdrop) {
                        Text(text = "Log leeren", style = MaterialTheme.typography.labelSmall)
                    }
                }

                val logText = if (logLines.isEmpty()) {
                    "Noch keine Logs. Erst importieren, dann scannen."
                } else {
                    logLines.joinToString("\n")
                }

                SelectionContainer {
                    Text(
                        text = logText,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                            .padding(8.dp)
                            .verticalScroll(logScroll)
                    )
                }
            }
        }
    }
}

/**
 * Liest den zuletzt gesicherten Standort aus der Ablage - als fertige Zeile fuer die Karte.
 *
 * Der Punkt ueberlebt damit einen Neustart, ohne dass neu abgerufen werden muss; ein Abruf
 * ohne Fremdsichtung laesst den alten Eintrag stehen, statt ihn zu loeschen.
 */
private fun readStoredLocation(vault: FindMyKeyVault): String? {
    val payload = vault.load() ?: return null
    val json = runCatching { JSONObject(payload) }.getOrNull() ?: return null
    val reports = json.optJSONArray("reports") ?: return null
    val newest = reports.optJSONObject(0) ?: return null

    val publishedAt = newest.optLong("publishedAt")
    val source = newest.optString("source")
    val fetchedAt = json.optLong("fetchedAt")

    return buildString {
        append("%.6f, %.6f".format(Locale.US, newest.optDouble("latitude"), newest.optDouble("longitude")))
        append(" · ±").append(newest.optInt("accuracy")).append(" m")
        append(" · confidence ").append(newest.optInt("confidence"))
        if (source.isNotEmpty()) append(" · ").append(source)
        append('\n').append(relativeTime(publishedAt))
        if (fetchedAt > 0) append(" · gesichert ").append(STAMP.format(Date(fetchedAt)))
        append(" · ").append(reports.length()).append(" Punkt(e)")
    }
}

private val STAMP = SimpleDateFormat("dd.MM. HH:mm", Locale.US)

private fun relativeTime(epochMs: Long): String {
    val minutes = (System.currentTimeMillis() - epochMs) / 60_000
    return when {
        minutes < 1 -> "gerade eben"
        minutes < 60 -> "vor $minutes min"
        minutes < 48 * 60 -> "vor ${minutes / 60} h"
        else -> "vor ${minutes / (24 * 60)} Tagen"
    }
}
