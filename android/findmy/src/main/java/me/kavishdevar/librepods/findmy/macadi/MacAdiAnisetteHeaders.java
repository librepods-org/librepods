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

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import me.kavishdevar.librepods.findmy.AnisetteHeaders;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * Anisette-Header aus dem emulierten Mac, angeschlossen an die Naht {@link AnisetteHeaders}.
 *
 * <p>Lebenszyklus bewusst in dieser Reihenfolge, weil Apple's ADI-Bibliothek ihren Zustand
 * erwartet:
 * <ol>
 *   <li>CoreADI besorgen ({@link MacCoreAdiFetcher}) - beim ersten Mal ein Range-Request auf
 *       iTunes 12.8.3, danach liegt sie geprueft in {@link MacAdiPaths#coreAdiFile}</li>
 *   <li>Emulator oeffnen ({@link RemoteMacAdi}) und die Dateien aus
 *       {@link MacAdiPaths#storeDir} hineinspielen - sonst ist es ein <em>neuer</em> Mac</li>
 *   <li>Beim ersten Mal provisionieren ({@link MacProvisioning}), danach den Store
 *       zurueckschreiben</li>
 *   <li>Header abrufen und den Store erneut sichern</li>
 * </ol>
 *
 * <p><b>Warum das Provisioning einen eigenen Lock hat.</b> Zwei gleichzeitige Anfragen auf einer
 * noch unprovisionierten Identitaet wuerden beide einen Handshake starten; Apple vergibt eine
 * Device-ID aber nur einmal (zweiter Versuch: HTTP 433 / -29002). Der Lock deckt den gesamten
 * Ablauf ab, und die Provisionierung wird nach dem Betreten erneut geprueft - der zweite
 * Aufrufer findet dann bereits einen provisionierten Mac vor.
 */
public final class MacAdiAnisetteHeaders implements AnisetteHeaders {

    private static final String TAG = "MacAdiAnisette";

    /** Ein Snapshot gilt kurz: aufeinanderfolgende Abfragen eines Requests sehen dieselben Werte. */
    private static final long SNAPSHOT_TTL_MS = 1500L;

    /** Nur ein Provisioning gleichzeitig - prozessweit, nicht pro Instanz. */
    private static final Object PROVISION_LOCK = new Object();

    private final Context context;
    private final Object lock = new Object();

    private RemoteMacAdi adi;
    private MacIdentity identity;
    private Map<String, String> snapshot;
    private long snapshotAt;
    private boolean rebindTried;

    public MacAdiAnisetteHeaders(final Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public String headersJson(final boolean withClientInfo, final String serial) {
        try {
            return toJson(snapshot(false));
        } catch (final MacAdi.NotProvisionedException e) {
            throw new IllegalStateException("ADI not provisioned: " + e.getMessage(), e);
        } catch (final IOException e) {
            throw new IllegalStateException("CoreADI: " + e.getMessage(), e);
        } catch (final MacCoreAdiFetcher.FetchException e) {
            throw new IllegalStateException("CoreADI: " + e.getMessage(), e);
        }
    }

    /**
     * Ein vollstaendiger Header-Satz.
     *
     * @param bypassCache fuer den Geraetetest: erzwingt einen echten Unicorn-Durchlauf, damit
     *                    zwei Aufrufe wirklich zwei Laeufe sind und nicht zweimal der Cache
     */
    public Map<String, String> snapshot(final boolean bypassCache)
            throws IOException, MacAdi.NotProvisionedException,
            MacCoreAdiFetcher.FetchException {
        synchronized (this.lock) {
            final long now = System.currentTimeMillis();
            if (!bypassCache && this.snapshot != null && now - this.snapshotAt < SNAPSHOT_TTL_MS) {
                return this.snapshot;
            }

            final Map<String, String> fresh = generate();
            this.snapshot = fresh;
            this.snapshotAt = now;
            return fresh;
        }
    }

    private Map<String, String> generate()
            throws IOException, MacAdi.NotProvisionedException,
            MacCoreAdiFetcher.FetchException {
        RemoteMacAdi opened = ensureOpen();

        final MacAdi.Headers generated;
        try {
            generated = opened.headers(MacAdi.ANONYMOUS_DS_ID);
        } catch (final MacAdi.EmulatorDiedException died) {
            opened = rebindAfterDeath(died);
            final MacAdi.Headers afterRebind = opened.headers(MacAdi.ANONYMOUS_DS_ID);
            saveStore(opened);
            return headersFrom(afterRebind);
        } catch (final MacAdi.NotProvisionedException notYet) {
            provision(opened);
            final MacAdi.Headers afterProvision = opened.headers(MacAdi.ANONYMOUS_DS_ID);
            saveStore(opened);
            return headersFrom(afterProvision);
        }

        // Erst sichern, dann weitergeben: der naechste Prozessstart baut darauf auf, und ein
        // Absturz nach dieser Zeile darf die Provisionierung nicht verlieren.
        saveStore(opened);
        return headersFrom(generated);
    }

    /**
     * Oeffnet den Emulator, spielt den gespeicherten Store hinein und laedt die Identitaet.
     *
     * <p>Der erste Aufruf kann 10-30 s dauern: CoreADI herunterladen, Prozess starten,
     * provisionieren. Deshalb ausschliesslich auf einem Hintergrund-Thread aufrufen.
     */
    private RemoteMacAdi ensureOpen() throws IOException, MacCoreAdiFetcher.FetchException {
        synchronized (this.lock) {
            if (this.adi != null && !this.adi.isGone()) {
                return this.adi;
            }
            if (this.adi != null) {
                this.adi.close();
                this.adi = null;
            }

            final File library = MacAdiPaths.coreAdiFile(this.context);
            // Laedt/holt CoreADI, prueft beide SHA-256-Pins und schreibt die Datei.
            Log.i(TAG, "CoreADI: ensure (" + library + ")");
            MacCoreAdiFetcher.ensure(library);
            Log.i(TAG, "CoreADI: present, " + library.length() + " B");

            Log.i(TAG, "opening the emulator process");
            final RemoteMacAdi opened = RemoteMacAdi.open(this.context, library);
            Log.i(TAG, "emulator process bound");

            // Der Store gehoert VOR den ersten Header-Aufruf hinein - sonst haelt die
            // Bibliothek die Maschine fuer unprovisioniert und Apple sieht einen neuen Mac.
            final File storeDir = MacAdiPaths.storeDir(this.context);
            final File[] stored = storeDir.listFiles();
            if (stored != null) {
                for (final File file : stored) {
                    if (file.isFile() && !file.getName().endsWith(".partial")) {
                        opened.storePut(file.getName(), MacCoreAdiFetcher.readFile(file));
                    }
                }
            }

            final MacIdentity loaded = ensureIdentity();
            opened.setHostUuid(hexToBytes(loaded.hostUuid()));

            this.adi = opened;
            this.identity = loaded;
            return opened;
        }
    }

    /**
     * Laedt (oder erzeugt) die Geraeteidentitaet - ohne den Emulator zu oeffnen.
     *
     * <p>Der Login fragt sie <em>vor</em> dem ersten Header-Abruf ab ({@code identityJson}), weil
     * {@code uid}/{@code devid} in den Account gehoeren. Wuerde sie erst beim Oeffnen geladen,
     * bekaeme der erste Login {@code null} und FindMy.py erfAende eine zufaellige UUID.
     */
    private MacIdentity ensureIdentity() throws IOException {
        synchronized (this.lock) {
            if (this.identity == null) {
                MacIdentity loaded = MacIdentity.load(MacAdiPaths.identityDir(this.context));
                if (loaded == null) {
                    loaded = MacIdentity.generate();
                    loaded.save(MacAdiPaths.identityDir(this.context));
                }
                this.identity = loaded;
            }
            return this.identity;
        }
    }

    /** Provisioniert genau einmal, auch wenn mehrere Threads gleichzeitig anklopfen. */
    private void provision(final RemoteMacAdi opened)
            throws IOException, MacAdi.NotProvisionedException {
        synchronized (PROVISION_LOCK) {
            try {
                // Ein anderer Thread war schneller.
                opened.headers(MacAdi.ANONYMOUS_DS_ID);
                return;
            } catch (final MacAdi.NotProvisionedException expected) {
                // Genau der Fall, den dieser Zweig behandelt.
            }

            try {
                new MacProvisioning(this.identity, opened).provision();
            } catch (final AdiProvisioning.ProvisioningException e) {
                // Apple's ADI-Codes (-80009 "MID is invalid", -29002 "already provisioned")
                // gehoeren in die Meldung: sie unterscheiden einen Emulatorfehler von einem
                // Identitaetsproblem, und nur letzteres erfordert einen neuen Mac.
                throw new IllegalStateException("provisioning failed: " + e.getMessage(), e);
            }

            saveStore(opened);
        }
    }

    /** Schreibt die Store-Dateien atomar zurueck - ohne das ist der Zustand nach Neustart weg. */
    private void saveStore(final MacAdi adi) throws IOException {
        final File storeDir = MacAdiPaths.storeDir(this.context);
        for (final Map.Entry<String, byte[]> entry : adi.storeFiles().entrySet()) {
            final File target = new File(storeDir, entry.getKey());
            final File partial = new File(storeDir, entry.getKey() + ".partial");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(partial)) {
                out.write(entry.getValue());
                out.getFD().sync();
            }
            if (!FileReplace.moveOver(partial, target)) {
                throw new IOException("could not replace " + target);
            }
        }
    }

    /** Einmaliger Rebind nach einem Emulator-Absturz; ein zweiter Versuch lohnt nicht. */
    private RemoteMacAdi rebindAfterDeath(final RuntimeException died)
            throws IOException, MacCoreAdiFetcher.FetchException {
        Log.w(TAG, "the emulated Mac died during a call", died);
        if (this.rebindTried) {
            throw new IllegalStateException(
                    "the emulated Mac died twice; not retrying", died);
        }
        this.rebindTried = true;
        synchronized (this.lock) {
            if (this.adi != null) {
                this.adi.close();
                this.adi = null;
            }
        }
        return ensureOpen();
    }

    private Map<String, String> headersFrom(final MacAdi.Headers generated) {
        final Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Apple-I-MD", Base64.encodeToString(generated.oneTimePassword, Base64.NO_WRAP));
        headers.put("X-Apple-I-MD-M", Base64.encodeToString(generated.machineId, Base64.NO_WRAP));
        headers.put("X-Apple-I-MD-RINFO", Long.toString(generated.routing));

        if (this.identity != null) {
            headers.put("X-Mme-Device-Id", this.identity.deviceId());
            headers.put("X-Apple-I-MD-LU", Base64.encodeToString(
                    this.identity.localUserUuid().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    Base64.NO_WRAP));
            headers.put("X-Apple-I-SRL-NO", this.identity.serial());
        }

        // Die drei Zeit-/Orts-Header gehoeren zu jeder Anfrage; ohne sie antwortet Apple
        // unerwartet, und sie muessen zueinander passen (deshalb im selben Snapshot).
        headers.put("X-Apple-I-Client-Time", isoNow());
        headers.put("X-Apple-I-TimeZone", TimeZone.getDefault().getID());
        headers.put("X-Apple-Locale", Locale.getDefault().toLanguageTag());
        headers.put("X-MMe-Client-Info", MacIdentity.CLIENT_INFO);
        return headers;
    }

    private static String toJson(final Map<String, String> headers) {
        final JSONObject json = new JSONObject();
        try {
            for (final Map.Entry<String, String> entry : headers.entrySet()) {
                json.put(entry.getKey(), entry.getValue());
            }
        } catch (final JSONException e) {
            throw new IllegalStateException("could not build the header map", e);
        }
        return json.toString();
    }

    private static String isoNow() {
        final SimpleDateFormat format =
                new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date());
    }

    private static byte[] hexToBytes(final String hex) {
        final int length = hex.length() / 2;
        final byte[] out = new byte[length];
        for (int i = 0; i < length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /**
     * Die Identitaet des provisionierten Macs, damit der Login dieselbe Maschine behauptet.
     *
     * <p>Ohne das setzt FindMy.py Client-Info, User-Agent und Serie aus seinen eigenen
     * Voreinstellungen ({@code 0FINDMYPY001}) - eine andere Maschine als die, deren OTP hier
     * erzeugt wird. Apple quittiert das beim {@code init}-Schritt mit {@code ec=-22410}.
     */
    @Override
    public String identityJson() {
        MacIdentity current = this.identity;
        if (current == null) {
            try {
                current = ensureIdentity();
            } catch (final IOException e) {
                Log.w(TAG, "could not load the device identity", e);
            }
        }
        final JSONObject json = new JSONObject();
        try {
            json.put("serial", current != null ? current.serial() : "0PENTAGV0000");
            // **Die IDs der Maschine.** Ohne sie erfindet FindMy.py eine zufaellige Device-UUID
            // - und ein Account, der andere IDs neben unserer X-Apple-I-MD-M sendet, ist eine
            // Form, die kein echter Mac erzeugt. Apple lehnt das beim init-Schritt ab.
            if (current != null) {
                json.put("uid", current.localUserUuid());
                json.put("devid", current.deviceId());
            }
            json.put("deviceName", "MacBook Pro");
            json.put("model", MacIdentity.MODEL);
            json.put("osName", MacIdentity.OS_NAME);
            json.put("osVersion", MacIdentity.OS_VERSION);
            json.put("osBuild", MacIdentity.OS_BUILD);
            json.put("cfnetwork", MacIdentity.CFNETWORK);
            // Der Login meldet einen anderen Darwin-Stand als das Provisioning; beides steht
            // in MacIdentity, und der Unterschied ist Absicht (siehe dort).
            json.put("darwin", MacIdentity.LOGIN_DARWIN);
        } catch (final JSONException e) {
            return null;
        }
        return json.toString();
    }

    /** Gibt den Prozess des emulierten Macs frei. */
    public void close() {
        synchronized (this.lock) {
            if (this.adi != null) {
                this.adi.close();
                this.adi = null;
            }
            this.snapshot = null;
        }
    }
}
