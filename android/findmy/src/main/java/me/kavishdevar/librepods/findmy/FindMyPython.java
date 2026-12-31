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

import android.content.Context;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

/**
 * Bruecke zum eingebetteten CPython.
 *
 * Java statt Kotlin, weil das Modul bewusst schlank bleibt: der Chaquopy-Stack bringt
 * genug mit, eine zusaetzliche Kotlin-Toolchain waere nur ein weiterer Pfad, der brechen
 * kann.
 *
 * <p>{@link #runSmokeTest(Context)} blockiert (Chaquopy entpackt beim ersten Start die
 * Python-Assets), deshalb ausschliesslich aus einem Hintergrund-Thread aufrufen.
 */
public final class FindMyPython {

    private static final String BRIDGE_MODULE = "librepods_findmy_bridge";

    /**
     * Die Anisette-Quelle, zentral und einmalig.
     *
     * <p>Sie wird beim ersten Start registriert, nicht erst wenn jemand eine Anmeldung
     * beginnt - so ist der Platzhalter mit den Dummy-Headern nirgends mehr im Weg.
     */
    private static volatile AnisetteHeaders anisette;

    private FindMyPython() {
    }

    /** Startet CPython, falls noch nicht geschehen. Idempotent und threadsicher. */
    public static synchronized void ensureStarted(Context context) {
        if (!Python.isStarted()) {
            Python.start(new AndroidPlatform(context.getApplicationContext()));
        }
        if (anisette == null) {
            // Erst hier, nicht in einem Konstruktor: die Klasse zieht den Emulator-Pfad mit.
            anisette = new me.kavishdevar.librepods.findmy.macadi.MacAdiAnisetteHeaders(context);
            registerAnisette(context, anisette);
        }
    }

    /** Die aktive Anisette-Quelle (null, solange {@link #ensureStarted} nicht lief). */
    public static AnisetteHeaders anisette() {
        return anisette;
    }

    private static void registerAnisette(Context context, AnisetteHeaders source) {
        PyObject module = Python.getInstance().getModule(BRIDGE_MODULE);
        module.callAttr("set_header_source", PyObject.fromJava(source));
    }

    public static boolean isStarted() {
        return Python.isStarted();
    }

    /**
     * Fuehrt {@code run_smoke_test()} aus und liefert den mehrzeiligen Statusbericht.
     *
     * <p>Blockierend. Die Python-Seite faengt jeden Einzelfehler ab, hier kommt also
     * normalerweise immer ein Bericht zurueck - eine Ausnahme bedeutet, dass schon der
     * Modulimport oder der CPython-Start gescheitert ist.
     */
    public static String runSmokeTest(Context context) {
        ensureStarted(context);
        PyObject module = Python.getInstance().getModule(BRIDGE_MODULE);
        return module.callAttr("run_smoke_test").toString();
    }

    /**
     * Ruft eine JSON-Einstiegsfunktion der Bridge auf und liefert deren JSON-Antwort.
     *
     * <p>Blockierend - immer aus einem Hintergrund-Thread aufrufen. Die Python-Seite faengt
     * jeden Fehler und antwortet mit {@code {"ok": false, "code": ...}}; eine Ausnahme
     * hier bedeutet, dass schon der Modulimport oder CPython selbst gescheitert ist.
     */
    public static String callJson(Context context, String function, Object... args) {
        ensureStarted(context);
        PyObject module = Python.getInstance().getModule(BRIDGE_MODULE);
        return module.callAttr(function, args).toString();
    }

    /**
     * Registriert die Anisette-Quelle. {@code null} entfernt sie wieder.
     *
     * <p>Python ruft {@link AnisetteHeaders#headersJson(boolean, String)} synchron auf; die
     * Registrierung ist die Naht, an die spaeter {@code :macadi} haengt.
     */
    /**
     * Setzt das App-Storage-Verzeichnis fuer die Geraeteidentitaet.
     *
     * <p>Auf dem Desktop leitet `exporter.device` seine Pfade aus dem Benutzerprofil ab; auf
     * Android gibt es kein sinnvolles Zuhause, deshalb wird jeder Pfad hierher geleitet.
     * Blockierend, im Hintergrund-Thread aufrufen.
     */
    public static void setStorageDir(Context context, String path) {
        ensureStarted(context);
        PyObject module = Python.getInstance().getModule(BRIDGE_MODULE);
        module.callAttr("set_storage_dir", path);
    }

    public static void setAnisetteHeaderSource(Context context, AnisetteHeaders source) {
        ensureStarted(context);
        PyObject module = Python.getInstance().getModule(BRIDGE_MODULE);
        if (source == null) {
            // fromJava(null) ergibt Python-None.
            module.callAttr("set_header_source", PyObject.fromJava(null));
        } else {
            module.callAttr("set_header_source", PyObject.fromJava(source));
        }
    }
}
