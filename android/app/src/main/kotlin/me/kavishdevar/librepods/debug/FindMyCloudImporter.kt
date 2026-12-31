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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.findmy.AnisetteHeaders
import me.kavishdevar.librepods.findmy.FindMyPython

/**
 * Die Grenze zur iCloud-Escrow.
 *
 * Bewusst nur JSON-Strings und Primitive: keine `PyObject`-Instanzen, kein `AppleAccount`,
 * keine 2FA-Methode wandert nach Kotlin. Die laufende Sitzung lebt in Python und wird von
 * [resetSession] verworfen.
 *
 * Jede Methode liefert ein JSON-Objekt:
 * ```
 * { "ok": true,  ... }
 * { "ok": false, "code": "<code>", "message": "<ohne Secrets>" }
 * ```
 */
interface FindMyCloudImporter {

    /** Meldet an. `status` ist `authenticated`, `needs_2fa` (mit Methodenliste) oder ein Fehler. */
    suspend fun login(appleId: String, password: String): String

    /** Löst den Trusted-Device-Prompt bzw. die SMS für die gewählte Methode aus. */
    suspend fun request2fa(methodIndex: Int): String

    /** Prüft den Code; liefert `dsid`, `searchPartyToken` und die Escrow-Geräte. */
    suspend fun submit2fa(methodIndex: Int, code: String): String

    /** Entschlüsselt den BeaconStore mit dem iPhone-Passcode. Ausgabe passt zu [FindMyKeyImport]. */
    suspend fun exportBeacons(devicePasscode: String, escrowRecordId: String? = null): String

    /** Verwirft Sitzung und Account. */
    suspend fun resetSession(): String
}

/**
 * Implementierung über die eingebettete Python-Brücke (`librepods_findmy_bridge`).
 *
 * Alle Aufrufe laufen auf [Dispatchers.IO]: der erste Python-Start entpackt die
 * Chaquopy-Assets, und jeder Netzaufruf blockiert.
 */
class PythonFindMyCloudImporter(
    private val context: Context,
    /**
     * Nur fuer Tests: eine abweichende Anisette-Quelle.
     *
     * Im Normalbetrieb bleibt das `null` - `FindMyPython.ensureStarted` registriert zentral
     * `MacAdiAnisetteHeaders`, und ein zweiter Satz Dummy-Header waere genau der Fehler, den
     * die zentrale Registrierung verhindern soll.
     */
    private val anisette: AnisetteHeaders? = null
) : FindMyCloudImporter {

    private suspend fun call(function: String, vararg args: Any?): String =
        withContext(Dispatchers.IO) {
            runCatching {
                // Identitaet und Caches gehoeren ins App-Storage, nicht ins Benutzerprofil.
                FindMyPython.setStorageDir(context, context.filesDir.absolutePath + "/findmy")
                anisette?.let { FindMyPython.setAnisetteHeaderSource(context, it) }
                FindMyPython.callJson(context, function, *args)
            }.getOrElse { error ->
                // Schon der CPython-Start oder der Modulimport ist gescheitert.
                """{"ok":false,"code":"bridge_failure","message":"${error.javaClass.simpleName}: ${error.message}"}"""
            }
        }

    override suspend fun login(appleId: String, password: String): String =
        call("login", appleId, password)

    override suspend fun request2fa(methodIndex: Int): String =
        call("request_2fa", methodIndex)

    override suspend fun submit2fa(methodIndex: Int, code: String): String =
        call("submit_2fa", methodIndex, code)

    override suspend fun exportBeacons(devicePasscode: String, escrowRecordId: String?): String =
        call("export_beacons", devicePasscode, escrowRecordId)

    override suspend fun resetSession(): String = call("reset_session")

    /**
     * `dsid` + `searchPartyToken` + Export-Zustand - **nur zum Verschlüsseln**.
     *
     * Der Rückgabewert enthält echte Credentials und darf weder geloggt noch angezeigt werden.
     */
    suspend fun accountSnapshot(): String = call("account_snapshot")

    /**
     * Erneuert den `searchPartyToken` ohne Passwort und 2FA - geht nur, solange die Sitzung
     * in diesem App-Lauf lebt. Der Rueckgabewert enthaelt echte Credentials: speichern, nicht zeigen.
     */
    suspend fun refreshTokens(): String = call("refresh_tokens")
}

/**
 * Die frueher hier stehenden Dummy-Header.
 *
 * Bewusst entfernt statt umbenannt: seit `FindMyPython.ensureStarted` zentral
 * `MacAdiAnisetteHeaders` registriert, darf es keinen zweiten, stillen Platzhalter mehr geben,
 * der versehentlich wieder aktiv wird. Wer fuer einen Test feste Header braucht, uebergibt
 * sie explizit an [PythonFindMyCloudImporter].
 */
