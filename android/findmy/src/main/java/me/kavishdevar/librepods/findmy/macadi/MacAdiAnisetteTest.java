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

package me.kavishdevar.librepods.findmy.macadi;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.util.List;
import java.util.Map;

/**
 * Der Geraetetest fuer den emulierten Mac - ohne Apple-ID-Login.
 *
 * <p>Vier Nachweise, jeder einzeln protokolliert, damit ein Fehlschlag die Stelle nennt:
 * <ol>
 *   <li>Prozessisolation: der Dienst laeuft in {@code :macadi} mit eigener PID</li>
 *   <li>CoreADI und Provisioning-Zustand liegen unter {@code filesDir/findmy/adi/}</li>
 *   <li>zwei <em>echte</em> Header-Abwaise (Cache umgangen) liefern dieselbe Maschine</li>
 *   <li>die Bridge sieht diese Header (macht der Aufrufer ueber {@code bridge_selftest})</li>
 * </ol>
 *
 * <p><b>Header-Werte werden gekuerzt ausgegeben</b> - Laenge plus Anfang und Ende. Ein
 * vollstaendiges {@code X-Apple-I-MD} im Log ist ein Einmalcode, der in einem Screenshot
 * landet; die Laenge und die Uebereinstimmung zweier Laeufe beweisen dasselbe.
 */
public final class MacAdiAnisetteTest {

    private static final String TAG = "MacAdiAnisetteTest";

    private MacAdiAnisetteTest() {
    }

    /** Blockierend (Download, Provisioning, Unicorn) - nur auf einem Hintergrund-Thread. */
    public static String run(final Context context) {
        Log.i(TAG, "run() started");
        final StringBuilder report = new StringBuilder();

        // --- Nachweis 3 zuerst: er startet den Dienst und provisioniert beim ersten Mal -----
        MacAdiAnisetteHeaders anisette = null;
        boolean borrowedFromBridge = false;
        Map<String, String> first = null;
        Map<String, String> second = null;
        try {
            // **Die zentrale Instanz benutzen, keine eigene.** Der Dienst haelt genau einen
            // Emulator-Handle; schliesst ein zweiter Client ihn, steht der erste ohne da
            // ("the emulated Mac has not been opened").
            final me.kavishdevar.librepods.findmy.AnisetteHeaders central =
                    me.kavishdevar.librepods.findmy.FindMyPython.anisette();
            if (central instanceof MacAdiAnisetteHeaders) {
                anisette = (MacAdiAnisetteHeaders) central;
                borrowedFromBridge = true;
            } else {
                anisette = new MacAdiAnisetteHeaders(context);
            }

            Log.i(TAG, "first snapshot: begin");
            final long startFirst = System.currentTimeMillis();
            first = anisette.snapshot(true);
            Log.i(TAG, "first snapshot: done in "
                    + (System.currentTimeMillis() - startFirst) + " ms");
            final long firstMs = System.currentTimeMillis() - startFirst;

            final long startSecond = System.currentTimeMillis();
            second = anisette.snapshot(true);
            final long secondMs = System.currentTimeMillis() - startSecond;

            final String md1 = first.get("X-Apple-I-MD");
            final String md2 = second.get("X-Apple-I-MD");
            final String machine1 = first.get("X-Apple-I-MD-M");
            final String machine2 = second.get("X-Apple-I-MD-M");

            final boolean sameMachine = machine1 != null && machine1.equals(machine2);
            report.append("3) zwei echte Header-Durchlaeufe (Cache umgangen)\n");
            report.append("   Lauf 1: ").append(firstMs).append(" ms   Lauf 2: ")
                    .append(secondMs).append(" ms\n");
            // Fuer die Rotation zaehlt ein Hash, nicht Kopf/Ende: Base64 eines 28-Byte-OTP hat
            // oft einen stabilen Anfang, sodass zwei verschiedene Codes gleich aussehen.
            report.append("   X-Apple-I-MD     1: ").append(shorten(md1))
                    .append("  sha8=").append(sha8(md1)).append('\n');
            report.append("   X-Apple-I-MD     2: ").append(shorten(md2))
                    .append("  sha8=").append(sha8(md2)).append('\n');
            report.append("   X-Apple-I-MD-M   1: ").append(shorten(machine1)).append('\n');
            report.append("   X-Apple-I-MD-M   2: ").append(shorten(machine2)).append('\n');
            report.append("   MD-M gleich: ").append(sameMachine ? "ja" : "NEIN").append('\n');
            report.append("   RINFO=").append(first.get("X-Apple-I-MD-RINFO"))
                    .append("  LU=").append(shorten(first.get("X-Apple-I-MD-LU")))
                    .append("  deviceId=").append(shorten(first.get("X-Mme-Device-Id")))
                    .append('\n');
            report.append("   ClientInfo=").append(first.get("X-MMe-Client-Info")).append('\n');
            report.append("   ").append(sameMachine && notEmpty(md1) && notEmpty(machine1)
                    ? "OK" : "FAIL").append('\n');
        } catch (final RuntimeException | java.io.IOException
                | MacCoreAdiFetcher.FetchException e) {
            Log.e(TAG, "header runs failed", e);
            report.append("3) zwei echte Header-Durchlaeufe: FAIL ")
                    .append(e.getClass().getSimpleName()).append(": ").append(e.getMessage())
                    .append('\n');
        }

        // --- Nachweis 1: eigener Prozess ---------------------------------------------------
        report.append("1) Prozessisolation\n");
        final int appPid = Process.myPid();
        final int servicePid = servicePid(context);
        report.append("   App-PID=").append(appPid).append("  :macadi-PID=").append(servicePid)
                .append('\n');
        report.append("   ").append(servicePid > 0 && servicePid != appPid ? "OK" : "FAIL")
                .append('\n');

        // --- Nachweis 2: CoreADI und Zustand ----------------------------------------------
        report.append("2) CoreADI und Provisioning-Zustand unter ")
                .append(MacAdiPaths.RELATIVE_DIR).append('\n');
        final File library = MacAdiPaths.coreAdiFile(context);
        boolean hashOk = false;
        String hashDetail = "fehlt";
        if (library.isFile()) {
            try {
                final String actual = MacCoreAdiFetcher.sha256(MacCoreAdiFetcher.readFile(library));
                hashOk = actual.equals(MacCoreAdi.BUILD_SHA256);
                hashDetail = shorten(actual) + (hashOk ? " (Pin ok)" : " (Pin FALSCH)");
            } catch (final java.io.IOException e) {
                hashDetail = e.getClass().getSimpleName();
            }
        }
        final File identity = MacAdiPaths.identityFile(context);
        final File storeDir = MacAdiPaths.storeDir(context);
        final String[] stored = storeDir.list();
        final int storeCount = stored == null ? 0 : stored.length;

        report.append("   CoreADI: ").append(library.isFile() ? library.length() + " B" : "fehlt")
                .append("  SHA-256=").append(hashDetail).append('\n');
        report.append("   identity.json: ").append(identity.isFile() ? identity.length() + " B" : "fehlt")
                .append("   store/: ").append(storeCount).append(" Datei(en)\n");
        report.append("   ").append(library.isFile() && hashOk && identity.isFile() && storeCount > 0
                ? "OK" : "FAIL").append('\n');

        // Nur schliessen, was dieser Test selbst geoeffnet hat.
        if (anisette != null && !borrowedFromBridge) {
            anisette.close();
        }

        // Nachweis 4: die Python-Bruecke muss dieselben Header sehen. `run_smoke_test` enthaelt
        // `bridge_selftest`, und dessen Pruefung "registrierte Anisette-Quelle (live)" schlaegt
        // fehl, wenn dort noch Platzhalter stehen.
        report.append("4) Bridge (bridge_selftest gegen die registrierte Quelle)\n");
        try {
            final String smoke = me.kavishdevar.librepods.findmy.FindMyPython
                    .runSmokeTest(context);
            boolean any = false;
            for (final String line : smoke.split("\n")) {
                final String trimmed = line.trim();
                if (trimmed.startsWith("OK   registrierte")
                        || trimmed.startsWith("FAIL registrierte")
                        || trimmed.startsWith("OK   BridgeAnisette")
                        || trimmed.startsWith("FAIL BridgeAnisette")) {
                    report.append("   ").append(trimmed).append('\n');
                    any = true;
                }
            }
            if (!any) {
                report.append("   FAIL: keine Bridge-Zeilen im Bericht\n");
            }
        } catch (final Throwable e) {
            Log.e(TAG, "bridge check failed", e);
            report.append("   FAIL ").append(e.getClass().getSimpleName()).append(": ")
                    .append(e.getMessage()).append('\n');
        }
        //
        // Zusaetzlich zeilenweise ins Log: der Bericht steht im Debug-Screen unterhalb des
        // sichtbaren Bereichs, und bei einem Fehlschlag ist genau er die Diagnose.
        for (final String line : report.toString().split("\n")) {
            Log.i(TAG, line);
        }
        return report.toString();
    }

    /** PID des Dienstes ueber die eigene Prozessliste - keine Fremd-App-Abfrage noetig. */
    private static int servicePid(final Context context) {
        final ActivityManager manager =
                (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) return 0;
        final List<ActivityManager.RunningServiceInfo> running =
                manager.getRunningServices(Integer.MAX_VALUE);
        if (running == null) return 0;
        for (final ActivityManager.RunningServiceInfo info : running) {
            if (MacAdiService.class.getName().equals(info.service.getClassName())) {
                return info.pid;
            }
        }
        return 0;
    }

    private static boolean notEmpty(final String value) {
        return value != null && !value.isEmpty();
    }

    /**
     * Erste acht Hex-Zeichen von SHA-256 eines Werts.
     *
     * <p>Damit laesst sich ein <em>Wechsel</em> belegen, ohne den Wert zu zeigen - und genau das
     * ist die Frage beim OTP: rotiert er ueber die Minute, oder steht die Uhr im Emulator?
     */
    private static String sha8(final String value) {
        if (value == null) return "-";
        try {
            final byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            final StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (final Exception e) {
            return "?";
        }
    }

    /** Laenge plus Anfang und Ende - genug fuer einen Screenshot, ohne den Wert zu zeigen. */
    private static String shorten(final String value) {
        if (value == null) return "null";
        if (value.length() <= 10) return "len=" + value.length() + " " + value;
        return "len=" + value.length() + " "
                + value.substring(0, 4) + "…" + value.substring(value.length() - 4);
    }
}
