package me.kavishdevar.librepods.privileged

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.Device

/** Switch the media output without disconnecting A2DP or renegotiating its volume. */
internal class MediaRoute(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private var released: Pair<MacAddress, Int>? = null
    private val handoff = context.getSharedPreferences("ear_route", Context.MODE_PRIVATE)

    @Synchronized
    fun forget(address: MacAddress) {
        if (released?.first == address) released = null
        if (handoff.contains(address.value)) handoff.edit().remove(address.value).apply()
    }

    // Only fall back to profile disconnection when the optional service isn't running.
    @Synchronized
    fun release(device: Device<*, *, *>): Boolean {
        val service = PrivilegedClient.service.value ?: return false
        if (switch(service, device, false)) {
            released = device.macAddress to device.connectionNumber.value
            handoff.edit().clear().putLong(device.macAddress.value, System.currentTimeMillis()).apply()
        }
        return true
    }

    // null means this connection never handed its output to the phone.
    @Synchronized
    fun restore(device: Device<*, *, *>): Boolean? {
        val address = device.macAddress
        // An app update can leave the A2DP link intact while the output is still on the phone.
        if (released == null) {
            val age = System.currentTimeMillis() - handoff.getLong(address.value, 0)
            if (age !in 0L..minOf(SystemClock.elapsedRealtime(), 300_000L)) return null
        } else if (released != (address to device.connectionNumber.value)) return null
        forget(address)
        val service = PrivilegedClient.service.value ?: return false
        return switch(service, device, true)
    }

    private fun switch(service: ILibrePodsPrivilegedService, device: Device<*, *, *>, active: Boolean): Boolean {
        return try {
            if (device.connectionState.value != ConnectionState.CONNECTED ||
                audio.mode != AudioManager.MODE_NORMAL || audio.isMusicActive) return false
            val address = device.macAddress.value
            val output = audio.getAudioDevicesForAttributes(media).singleOrNull() ?: return false
            val sameDevice = output.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                output.address.equals(address, ignoreCase = true)
            if (active) {
                if (sameDevice) return true
                if (output.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return false
            } else if (!sameDevice) return false
            service.setMediaActive(address, active)
        } catch (_: RemoteException) {
            false
        } catch (e: RuntimeException) {
            Log.w("MediaRoute", "Could not switch media output", e)
            false
        }
    }
}
