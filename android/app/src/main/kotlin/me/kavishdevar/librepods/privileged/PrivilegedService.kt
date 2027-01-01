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

    private var tracker: HeadSensor? = null
    private var routeChecked = 0L

    @Synchronized
    override fun startTracker(address: String): Boolean {
        checkCaller()
        if (Process.myUid() != Process.SHELL_UID || !bluetooth.isMediaActive(address)) return false
        tracker?.close()
        tracker = HeadSensor(address).takeIf { it.start() }
        return tracker != null
    }

    @Synchronized
    override fun updateTracker(address: String, pose: FloatArray): Boolean {
        checkCaller()
        val sensor = tracker?.takeIf { it.address == address } ?: return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - routeChecked >= 500) {
            if (!bluetooth.isMediaActive(address)) return false
            routeChecked = now
        }
        return sensor.update(pose)
    }

    @Synchronized
    override fun stopTracker(address: String) {
        checkCaller()
        if (tracker?.address == address) {
            tracker?.close()
            tracker = null
        }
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
