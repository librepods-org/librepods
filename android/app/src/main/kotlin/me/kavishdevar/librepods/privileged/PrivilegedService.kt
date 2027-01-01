package me.kavishdevar.librepods.privileged

import android.content.Context
import android.os.Binder
import android.os.Looper
import android.os.Process
import androidx.annotation.Keep
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.utils.BluetoothMetadata as Keys
import kotlin.system.exitProcess

/** Shared by the ADB launcher and Shizuku's UserService. No global service registration. */
@Keep
class PrivilegedService private constructor(
    private val app: Context,
    private val bluetooth: ShellBluetooth,
) : ILibrePodsPrivilegedService.Stub() {
    constructor(app: Context) : this(app, ShellBluetooth())

    private fun checkCaller() {
        check(Binder.getCallingUid() == app.applicationInfo.uid)
    }

    override fun setMetadata(address: String, key: Int, value: String): Boolean {
        checkCaller()
        val valid = when (key) {
            Keys.METADATA_MAIN_ICON,
            Keys.METADATA_UNTETHERED_LEFT_ICON,
            Keys.METADATA_UNTETHERED_RIGHT_ICON,
            Keys.METADATA_UNTETHERED_CASE_ICON -> value.startsWith("content://${app.packageName}.bluetooth/img_airpods_")
            Keys.METADATA_IS_UNTETHERED_HEADSET,
            Keys.METADATA_MAIN_CHARGING,
            Keys.METADATA_UNTETHERED_LEFT_CHARGING,
            Keys.METADATA_UNTETHERED_RIGHT_CHARGING,
            Keys.METADATA_UNTETHERED_CASE_CHARGING -> value.toBooleanStrictOrNull() != null
            Keys.METADATA_MAIN_BATTERY,
            Keys.METADATA_UNTETHERED_LEFT_BATTERY,
            Keys.METADATA_UNTETHERED_RIGHT_BATTERY,
            Keys.METADATA_UNTETHERED_CASE_BATTERY -> value.toIntOrNull() in 0..100
            else -> false
        }
        return valid && bluetooth.setMetadata(address, key, value.toByteArray())
    }

    // Restrict the remote key to an unlocked foreground camera. Never try a second key.
    override fun cameraShutter(): Boolean {
        checkCaller()
        val identity = Binder.clearCallingIdentity()
        return try {
            sendShutter()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun sendShutter(): Boolean {
        // A cold shell process can fail the first framework cache lookup on Android 17.
        // Retry only discovery, never the shutter key.
        val supported = try {
            bluetooth.foregroundCamera()
        } catch (e: IllegalStateException) {
            if (e.message != "ApplicationSharedMemory not initialized") throw e
            android.util.Log.d("LabShutter", "Retrying camera check")
            bluetooth.foregroundCamera()
        } catch (_: LinkageError) {
            return false
        }
        if (!supported) return false
        val key = ProcessBuilder("/system/bin/input", "keyevent", "KEYCODE_VOLUME_DOWN").start()
        if (!key.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) {
            key.destroy()
        }
        return true // Consume the gesture even if the camera ignored it.
    }

    override fun destroy() {
        if (Binder.getCallingUid() != Process.SHELL_UID) checkCaller()
        exitProcess(0)
    }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            require(args.singleOrNull() == BuildConfig.APPLICATION_ID)
            Looper.prepareMainLooper()
            val shell = ShellBluetooth()
            val app = shell.context.createPackageContext(BuildConfig.APPLICATION_ID, 0)
            val client = shell.attach(app.packageName, PrivilegedService(app, shell))
                ?: error("Start LibrePods first and disconnect any existing Bluetooth service")
            client.linkToDeath({ exitProcess(0) }, 0)
            println("LibrePods Bluetooth service connected")
            Looper.loop()
        }
    }
}
