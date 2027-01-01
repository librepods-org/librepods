@file:Suppress("DEPRECATION")

package me.kavishdevar.librepods.privileged

import android.app.Activity
import android.app.PendingIntent
import android.app.slice.Slice
import android.app.slice.SliceManager
import android.app.slice.SliceProvider
import android.app.slice.SliceSpec
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.data.app.LibrePodsIntents
import me.kavishdevar.librepods.services.LibrePodsService
import me.kavishdevar.librepods.services.listeningModeResources
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/** Optional Android Bluetooth details panel. Binding must not perform I/O. */
class ListeningSlice : SliceProvider() {
    override fun onCreate() = true

    override fun onSlicePinned(sliceUri: Uri) { pinned.add(sliceUri) }
    override fun onSliceUnpinned(sliceUri: Uri) { pinned.remove(sliceUri) }

    override fun onBindSlice(sliceUri: Uri, supportedSpecs: Set<SliceSpec>): Slice? {
        val app = context ?: return null
        if (callingPackage != SETTINGS || PrivilegedClient.service.value == null) return null
        val modes = LibrePodsService.listeningModes.value.singleOrNull {
            uri(it.address.value).path == sliceUri.path
        } ?: return null
        val list = Slice.Builder(sliceUri, SliceSpec("androidx.slice.LIST", 1))
        list.addLong(-1L, null, listOf("ttl"))
        for (mode in modes.available) {
            val (text, image) = listeningModeResources(mode)
            val label = (if (mode == modes.current) "✓ " else "") + app.getString(text)
            val intent = Intent(app, ListeningModeActivity::class.java).apply {
                action = LibrePodsIntents.ACTION_SET_ANC_MODE
                identifier = "settings/${sliceUri.lastPathSegment}/$mode"
                putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, modes.address.value)
                putExtra(LibrePodsIntents.Extras.ANC_MODE, mode)
            }
            val change = PendingIntent.getActivity(app, mode, intent, PendingIntent.FLAG_IMMUTABLE)
            val row = Slice.Builder(list).addHints(listOf(Slice.HINT_LIST_ITEM))
                .addText(label, null, listOf(Slice.HINT_TITLE))
            val action = Slice.Builder(row).addHints(listOf(Slice.HINT_TITLE, Slice.HINT_SHORTCUT))
                .addIcon(Icon.createWithResource(app, image), null, emptyList())
                .addText(label, null, listOf(Slice.HINT_TITLE))
            list.addSubSlice(row.addAction(change, action.build(), null).build(), null)
        }
        return list.build()
    }

    companion object {
        private const val SETTINGS = "com.android.settings"
        private val pinned = CopyOnWriteArraySet<Uri>()

        internal fun uri(address: String): Uri {
            val id = UUID.nameUUIDFromBytes(address.uppercase().toByteArray())
            return Uri.parse("content://${BuildConfig.APPLICATION_ID}.listening/$id")
        }

        internal fun refresh(context: Context) {
            for (uri in pinned) context.contentResolver.notifyChange(uri, null, 0)
        }

        internal fun setEnabled(context: Context, address: String, enabled: Boolean): Boolean {
            val manager = context.getSystemService(SliceManager::class.java) ?: return false
            val uri = uri(address)
            if (enabled) manager.grantSlicePermission(SETTINGS, uri)
            val changed = PrivilegedClient.request { it.setControls(address, enabled) } == true
            if ((enabled && !changed) || (!enabled && changed)) manager.revokeSlicePermission(SETTINGS, uri)
            return changed
        }
    }
}

// Android Settings turns each Slice action into an activity preference.
class ListeningModeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == LibrePodsIntents.ACTION_SET_ANC_MODE && PrivilegedClient.service.value != null) {
            startForegroundService(Intent(this, LibrePodsService::class.java).apply {
                action = LibrePodsIntents.ACTION_SET_ANC_MODE
                putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, intent.getStringExtra(LibrePodsIntents.Extras.MAC_ADDRESS))
                putExtra(LibrePodsIntents.Extras.ANC_MODE, intent.getIntExtra(LibrePodsIntents.Extras.ANC_MODE, -1))
            })
        }
        finish()
    }
}
