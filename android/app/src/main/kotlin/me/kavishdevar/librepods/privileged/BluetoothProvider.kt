package me.kavishdevar.librepods.privileged

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.FileNotFoundException
import java.io.IOException

/** Android Settings needs a stable URI for each public product image. */
class BluetoothProvider : ContentProvider() {
    private val lifetime = Binder()

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != "connect" || Binder.getCallingUid() != Process.SHELL_UID) return null
        val service = extras?.getBinder("service") ?: return null
        if (!PrivilegedClient.attach(service)) return null
        return Bundle().apply { putBinder("client", lifetime) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.pathSegments.singleOrNull()
        if (mode != "r" || name == null || !name.matches(Regex("img_airpods_[a-z0-9_]+"))) {
            throw FileNotFoundException()
        }
        val context = requireNotNull(context)
        val id = context.resources.getIdentifier(name, "drawable", context.packageName)
        if (id == 0) throw FileNotFoundException()
        return openPipeHelper<Unit>(uri, "image/png", null, null) { pipe, _, _, _, _ ->
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe).use { output ->
                    // Settings stretches each icon to a square. Keep the product proportions.
                    val image = BitmapFactory.decodeResource(context.resources, id) ?: return@use
                    val size = maxOf(image.width, image.height)
                    val icon = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                    Canvas(icon).drawBitmap(image, (size - image.width) / 2f, (size - image.height) / 2f, null)
                    icon.compress(Bitmap.CompressFormat.PNG, 100, output)
                }
            } catch (_: IOException) {
                // Settings may close the pipe as soon as the user leaves the screen.
            }
        }
    }

    override fun getType(uri: Uri) = "image/png"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?) = 0
}
