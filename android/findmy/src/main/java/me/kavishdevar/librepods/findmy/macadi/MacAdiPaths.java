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

import java.io.File;

/**
 * Wo der emulierte Mac seinen Zustand ablegt: <em>eine</em> Quelle fuer alle Pfade.
 *
 * <p><b>Warum eine eigene Klasse.</b> Im Hauptprozess und im isolierten Prozess
 * {@code :macadi} zeigt {@link Context#getFilesDir()} auf dasselbe Verzeichnis. Solange beide
 * Seiten ihre Pfade hier ableiten, koennen sie nicht auseinanderlaufen - und genau das waere
 * teuer: ein Emulator, der seinen {@code store/} nicht wiederfindet, ist ein <em>neuer</em> Mac,
 * und Apple provisioniert eine Device-ID nur einmal (Antwort 433 / -29002).
 *
 * <p><b>Was hier liegt.</b> Entsprechend der OpenTagViewer-Auslegung:
 * <ul>
 *   <li>{@link #coreAdiFile} - Apple's CoreADI, einmalig von Apple geladen und per SHA-256 geprueft</li>
 *   <li>{@link #identityFile} - {@code identity.json}: Device-ID, Seriennummer, Route</li>
 *   <li>{@link #storeDir} - {@code store/}: der ADI-Store ({@code adi.pb} und per-User-Blobs)</li>
 *   <li>{@link #provisioningDir} - der Pfad, den {@code ADISetProvisioningPath} bekommt</li>
 * </ul>
 *
 * <p><b>Auto-Backup.</b> Dieses Verzeichnis ist in {@code :app} in {@code backup_rules.xml} und
 * {@code data_extraction_rules.xml} ausgeschlossen - ein Restore darf die provisionierte
 * Identitaet nicht duplizieren. Wer den Ordner umbenennt, muss beide Regeldateien mitziehen.
 */
public final class MacAdiPaths {

    /** Relativ zu {@code filesDir}; die Backup-Regeln nennen genau diesen Pfad. */
    public static final String RELATIVE_DIR = "findmy/adi";

    private static final String CORE_ADI_NAME = "libCoreADI.so";
    private static final String IDENTITY_NAME = "identity.json";
    private static final String STORE_NAME = "store";

    private MacAdiPaths() {
    }

    /** Das Basisverzeichnis; wird angelegt, falls es fehlt. */
    public static File dir(final Context context) {
        final File dir = new File(context.getFilesDir(), RELATIVE_DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IllegalStateException("cannot create " + dir);
        }
        return dir;
    }

    /** Apple's macOS-CoreADI, wie {@link MacCoreAdiFetcher} sie ablegt. */
    public static File coreAdiFile(final Context context) {
        return new File(dir(context), CORE_ADI_NAME);
    }

    /** {@code identity.json} neben dem {@code store/}. */
    public static File identityFile(final Context context) {
        return new File(dir(context), IDENTITY_NAME);
    }

    /**
     * Das Verzeichnis fuer {@code MacIdentity} - es bekommt ein Verzeichnis, nicht eine Datei,
     * und legt {@code identity.json} selbst darin ab.
     */
    public static File identityDir(final Context context) {
        return dir(context);
    }

    /** Der ADI-Store. */
    public static File storeDir(final Context context) {
        final File store = new File(dir(context), STORE_NAME);
        if (!store.isDirectory() && !store.mkdirs()) {
            throw new IllegalStateException("cannot create " + store);
        }
        return store;
    }

    /**
     * Der Pfad fuer {@code ADISetProvisioningPath}.
     *
     * <p>Die ADI-Bibliothek schreibt dort ihren eigenen Zustand - in OpenTagViewer als
     * {@code files/adi-provisioning-state} geloggt. Bewusst im selben Verzeichnis wie der Store,
     * damit der Backup-Ausschluss beides erwischt.
     */
    public static File provisioningDir(final Context context) {
        return dir(context);
    }
}
