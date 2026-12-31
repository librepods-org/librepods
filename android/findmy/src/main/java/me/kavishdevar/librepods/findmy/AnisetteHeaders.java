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

package me.kavishdevar.librepods.findmy;

/**
 * Quelle fuer Anisette-Header, wie Python sie braucht.
 *
 * <p>Die Naht fuer {@code :macadi}: Python ruft diese Methode synchron auf, waehrend der
 * Aufruf auf einem Hintergrund-Thread laeuft. Spaeter beantwortet der emulierte Mac sie,
 * bis dahin kann eine Testimplementierung feste Header liefern.
 */
public interface AnisetteHeaders {

    /**
     * Die Identitaet der Maschine, die die Header erzeugt - als JSON, oder {@code null}.
     *
     * <p><b>Warum das ueber die Header hinausgeht.</b> Der Login-Client (FindMy.py) setzt
     * Client-Info, User-Agent und Seriennummer aus einer eigenen {@code DeviceIdentity}, nicht
     * aus der Header-Map. Bleibt sie auf ihren Voreinstellungen, behauptet der Login eine
     * <em>andere</em> Maschine als die, deren OTP in den Headern steckt - und Apple lehnt den
     * Sign-in beim ersten Schritt ab, bevor es das Passwort ueberhaupt ansieht.
     *
     * <p>Erwartete Felder: {@code serial}, {@code model}, {@code osName}, {@code osVersion},
     * {@code osBuild}, {@code cfnetwork}, {@code darwin}.
     */
    default String identityJson() {
        return null;
    }


    /**
     * @param withClientInfo ob zusaetzlich {@code X-MMe-Client-Info} erwartet wird
     * @param serial         gewuenschte {@code X-Apple-I-SRL-NO}, leer wenn egal
     * @return JSON-Objekt mit Header-Namen auf Header-Werte
     */
    String headersJson(boolean withClientInfo, String serial);
}
