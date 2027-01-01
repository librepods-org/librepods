package me.kavishdevar.librepods.privileged

import android.app.ActivityManager
import android.app.ActivityThread
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothFrameworkInitializer
import android.bluetooth.BluetoothManager
import android.content.AttributionSource
import android.content.Context
import android.os.Binder
import android.os.BluetoothServiceManager
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.UserHandle

/** These platform calls are only made in a user-authorized Android shell process. */
class ShellBluetooth {
    val context: Context
    private val adapter: BluetoothAdapter

    init {
        check(Process.myUid() == Process.SHELL_UID)
        // app_process skips ActivityThread.main(), including Bluetooth module setup.
        if (BluetoothFrameworkInitializer.getBluetoothServiceManager() == null) {
            BluetoothFrameworkInitializer.setBluetoothServiceManager(BluetoothServiceManager())
        }
        val thread = ActivityThread.currentActivityThread() ?: ActivityThread.systemMain()
        val system: Context = thread.systemContext
        context = system.createPackageContext("com.android.shell", 0)
        adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
    }

    // Use the shell's external-provider API. There is no application thread in app_process.
    fun attach(packageName: String, service: IBinder): IBinder? {
        val authority = "$packageName.bluetooth"
        val manager = ActivityManager.getService()
        val user = UserHandle.myUserId()
        val token = Binder()
        val holder = manager.getContentProviderExternal(authority, user, token, packageName) ?: return null
        try {
            val caller = AttributionSource(Process.myUid(), "com.android.shell", null)
            val extras = Bundle().apply { putBinder("service", service) }
            return holder.provider.call(caller, authority, "connect", null, extras)?.getBinder("client")
        } finally {
            manager.removeContentProviderExternalAsUser(authority, token, user)
        }
    }

    fun foregroundCamera(): Boolean {
        if (context.getSystemService(android.media.AudioManager::class.java)?.mode != android.media.AudioManager.MODE_NORMAL || android.view.WindowManagerGlobal.getWindowManagerService()?.isKeyguardLocked != false) return false
        val tasks = android.app.ActivityTaskManager.getInstance()
        fun top() = tasks.getTasks(1).firstOrNull()?.topActivity
        val current = top() ?: return false
        val camera = android.content.Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            .setPackage(current.packageName)
        val matches = ActivityThread.getPackageManager()
            .queryIntentActivities(camera, null, 0L, UserHandle.myUserId())
        return matches.list.isNotEmpty() && top() == current
    }

    fun setMetadata(address: String, key: Int, value: ByteArray): Boolean {
        val device = adapter.getRemoteDevice(address)
        if (device.bondState != BluetoothDevice.BOND_BONDED) return false
        return device.getMetadata(key)?.contentEquals(value) == true || device.setMetadata(key, value)
    }
}
