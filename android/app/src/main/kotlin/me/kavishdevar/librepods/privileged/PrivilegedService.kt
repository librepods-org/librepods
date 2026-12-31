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

    override fun setMediaActive(address: String, active: Boolean): Boolean {
        checkCaller()
        return bluetooth.setMediaActive(address, active)
    }

    private val player by lazy { EarPlayback(bluetooth.context) }

    override fun pausePlayer(address: String): Boolean {
        checkCaller()
        return bluetooth.isMediaActive(address) && player.pause(address)
    }

    override fun resumePlayer(address: String): Boolean {
        checkCaller()
        return bluetooth.isMediaActive(address) && player.resume(address)
    }

    override fun requestConnection(address: String, connect: Boolean): Boolean {
        checkCaller()
        return bluetooth.requestConnection(address, connect)
    }

    override fun watchCall(active: Boolean) {
        checkCaller()
        bluetooth.watchCall(active)
    }

    override fun recoverHeadset(address: String, directLoss: Boolean): String {
        checkCaller()
        return bluetooth.recoverHeadset(address, directLoss)
    }

    override fun audioStatus(address: String): String {
        checkCaller()
        return bluetooth.audioStatus(address)
    }

    private fun controls(address: String, enabled: Boolean? = null): Int {
        checkCaller()
        val uri = ListeningSlice.uri(address)
        return bluetooth.controls(address, uri.toString().toByteArray(), enabled)
    }

    override fun getControls(address: String) = controls(address)

    override fun setControls(address: String, enabled: Boolean) =
        controls(address, enabled) == if (enabled) 1 else 0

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
