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
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Die Beacon-Schlüssel, verschlüsselt auf dem Gerät.
 *
 * <p><b>Warum überhaupt ablegen.</b> Der Login gegen iCloud ist der teure und heikle Teil
 * (Anisette-Maschine, zweiter Faktor, Geräte-Passcode). Die daraus gewonnenen Schlüssel sind
 * dagegen reine Daten – und ohne sie müsste jeder Start den ganzen Weg erneut gehen.
 *
 * <p><b>Wie.</b> AES-256/GCM mit einem Schlüssel, der den Prozess nie verlässt: er liegt im
 * Android-Keystore, erzeugt beim ersten Speichern, und ist weder exportierbar noch im Backup.
 * Die Datei enthält nur `Version ‖ IV ‖ Ciphertext+Tag`.
 *
 * <p><b>Wo.</b> `filesDir/findmy/secrets/` – bewusst außerhalb von `noBackupFilesDir`, damit die
 * Backup-Regeln die Stelle benennen können, die sie ausschließen (ein `noBackupFilesDir` wäre
 * zwar auch nicht gesichert, aber die Absicht wäre dann unsichtbar).
 *
 * <p><b>Was nicht hier liegt.</b> Kein Passwort, kein 2FA-Code, kein Geräte-Passcode und kein
 * `searchPartyToken`. Die Ablage enthält nur, was `FindMyKeyImport` parst.
 */
class FindMyKeyVault(
    context: Context,
    relativePath: String = RELATIVE_PATH,
    private val keyAlias: String = KEY_ALIAS
) {

    private val appContext = context.applicationContext
    private val file = File(appContext.filesDir, relativePath)

    /** Schreibt [payload] verschlüsselt. Ersetzt eine vorhandene Ablage. */
    fun save(payload: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(payload.toByteArray(Charsets.UTF_8))

        val target = file
        target.parentFile?.mkdirs()
        val partial = File(target.parentFile, target.name + ".partial")
        partial.writeBytes(byteArrayOf(VERSION) + iv + encrypted)
        if (!partial.renameTo(target)) {
            target.delete()
            if (!partial.renameTo(target)) {
                throw IllegalStateException("could not write $target")
            }
        }
    }

    /** Liest die Ablage, oder `null`, wenn es keine gibt. */
    fun load(): String? {
        if (!file.isFile) return null
        return try {
            val bytes = file.readBytes()
            if (bytes.size <= 1 + IV_BYTES || bytes[0] != VERSION) {
                Log.w(TAG, "the vault is not in the expected format")
                return null
            }
            val iv = bytes.copyOfRange(1, 1 + IV_BYTES)
            val encrypted = bytes.copyOfRange(1 + IV_BYTES, bytes.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (e: Exception) {
            // Ein Keystore-Schlüssel, der weg ist (Werksreset, neues Gerät), macht die Datei
            // unlesbar - das ist ein erwarteter Zustand und kein Grund abzustürzen.
            Log.w(TAG, "could not read the vault", e)
            null
        }
    }

    /** Löscht die Ablage und den zugehörigen Schlüssel. */
    fun clear() {
        file.delete()
        try {
            val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (store.containsAlias(keyAlias)) store.deleteEntry(keyAlias)
        } catch (e: Exception) {
            Log.w(TAG, "could not delete the vault key", e)
        }
    }

    /** Ob eine Ablage existiert (ohne sie zu entschlüsseln). */
    fun exists(): Boolean = file.isFile

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                // Kein Nutzer-Auth-Zwang: die Schlüssel werden im Hintergrund gebraucht, und
                // ein Dialog beim Start wäre für „Find My" unbrauchbar.
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val TAG = "FindMyKeyVault"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "librepods-findmy-beacons"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private const val IV_BYTES = 12
        private const val VERSION = 1.toByte()

        /** Muss mit dem Ausschluss in den Backup-Regeln übereinstimmen. */
        const val RELATIVE_PATH = "findmy/secrets/beacons.enc"

        /** Der Account-Snapshot: `dsid`, `searchPartyToken` und der Export-Zustand. */
        const val ACCOUNT_PATH = "findmy/secrets/account.enc"

        /** Ablage fuer den Account - eigener Schluessel, eigene Datei. */
        fun forAccount(context: Context): FindMyKeyVault =
            FindMyKeyVault(context, ACCOUNT_PATH, "librepods-findmy-account")

        /** Der zuletzt gefundene Standort, damit er einen Neustart ueberlebt. */
        const val LOCATION_PATH = "findmy/secrets/location.enc"

        fun forLocation(context: Context): FindMyKeyVault =
            FindMyKeyVault(context, LOCATION_PATH, "librepods-findmy-location")
    }
}
