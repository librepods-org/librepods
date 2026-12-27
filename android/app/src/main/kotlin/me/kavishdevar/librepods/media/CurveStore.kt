// SPDX-License-Identifier: GPL-3.0-or-later
package me.kavishdevar.librepods.media

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Device-bound, private local storage excluded from Android backup. No raw audiograms. */
internal class CurveStore(context: Context) {
    private val root = context.noBackupFilesDir
    private val alias = context.packageName + ".mediaTone.v1"
    private val keys by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    private fun file(address: String): AtomicFile {
        require(address.isNotBlank())
        val name = MessageDigest.getInstance("SHA-256").digest(address.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return AtomicFile(File(root, "tone-$name"))
    }

    private fun key(): SecretKey {
        (keys.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(
            alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return gen.generateKey()
    }

    fun load(address: String): MediaCurve? {
        val source = file(address)
        if (!source.baseFile.exists()) return null
        val packet = source.readFully()
        val size = packet.size - 12 - 16
        require(size == MediaCurve.ENCODED_SIZE)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, packet, 0, 12))
        cipher.updateAAD(address.toByteArray())
        return requireNotNull(MediaCurve.decode(cipher.doFinal(packet, 12, packet.size - 12)))
    }

    fun save(address: String, curve: MediaCurve) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(address.toByteArray())
        val packet = cipher.iv + cipher.doFinal(curve.encode())
        val target = file(address)
        val stream = target.startWrite()
        try {
            stream.write(packet)
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
    }

    fun delete(address: String) {
        val target = file(address)
        target.delete()
        check(!target.baseFile.exists())
    }
}
