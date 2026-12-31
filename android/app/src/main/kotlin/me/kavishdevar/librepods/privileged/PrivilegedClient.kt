package me.kavishdevar.librepods.privileged

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.Device
import rikka.shizuku.Shizuku

object PrivilegedClient : ServiceConnection {
    private const val TAG = "PrivilegedClient"
    private const val REQUEST = 878
    private const val AUTO_CONNECT = "shizuku_bluetooth"
    private lateinit var preferences: SharedPreferences
    private val current = MutableStateFlow<ILibrePodsPrivilegedService?>(null)
    val service = current.asStateFlow()

    @Volatile var manualAction = 0L
        private set

    // Called only for explicit taps. Never take over an automatic reconnect.
    suspend fun manualConnection(device: Device<*, *, *>, connect: Boolean) {
        manualAction = android.os.SystemClock.elapsedRealtime()
        fun send() = request { it.requestConnection(device.macAddress.value, connect) } == true
        when {
            connect -> (device as? AppleDevice)?.connectManually(if (service.value != null) ::send else null)
            device is AppleDevice && service.value != null && !device.hasBluetoothAssociation() -> {
                if (send()) device.disconnect(disconnectBluetooth = false)
            }
            else -> device.disconnect()
        }
    }

    internal inline fun <T> request(block: (ILibrePodsPrivilegedService) -> T): T? {
        val remote = service.value ?: return null
        return try {
            block(remote)
        } catch (_: RemoteException) {
            null
        } catch (e: RuntimeException) {
            Log.w(TAG, "Bluetooth request failed", e)
            null
        }
    }

    private var args: Shizuku.UserServiceArgs? = null
    private var binding = false
    private val available = Shizuku.OnBinderReceivedListener { connect(false) }
    private val permission = Shizuku.OnRequestPermissionResultListener { request, result ->
        if (request == REQUEST && result == PackageManager.PERMISSION_GRANTED) connect(false)
    }

    fun start(context: Context) {
        preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        args = Shizuku.UserServiceArgs(ComponentName(context, PrivilegedService::class.java))
            .daemon(false)
            .processNameSuffix("bluetooth")
        Shizuku.addRequestPermissionResultListener(permission)
        Shizuku.addBinderReceivedListenerSticky(available)
    }

    fun stop() {
        Shizuku.removeBinderReceivedListener(available)
        Shizuku.removeRequestPermissionResultListener(permission)
        disconnect()
        args = null
    }

    fun setEnabled(enabled: Boolean): Boolean {
        if (args == null) return false
        preferences.edit().putBoolean(AUTO_CONNECT, enabled).apply()
        if (enabled) return connect(true)
        disconnect()
        return true
    }

    @Synchronized
    private fun connect(requestPermission: Boolean): Boolean {
        val options = args ?: return false
        if (binding || current.value != null) return true
        if (!preferences.getBoolean(AUTO_CONNECT, true) || !Shizuku.pingBinder()) return false
        return try {
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                if (requestPermission) Shizuku.requestPermission(REQUEST)
                return requestPermission
            }
            if (Shizuku.getUid() != Process.SHELL_UID) return false
            binding = true
            Shizuku.bindUserService(options, this)
            true
        } catch (e: RuntimeException) {
            binding = false
            Log.w(TAG, "Shizuku unavailable", e)
            false
        }
    }

    @Synchronized
    fun attach(binder: IBinder, fromShizuku: Boolean = false): Boolean {
        if (args == null || binding != fromShizuku || current.value != null) return false
        val remote = ILibrePodsPrivilegedService.Stub.asInterface(binder)
        return try {
            binder.linkToDeath({
                synchronized(this) {
                    if (current.compareAndSet(remote, null)) binding = false
                }
            }, 0)
            current.value = remote
            binder.isBinderAlive.also { if (!it) current.compareAndSet(remote, null) }
        } catch (_: RemoteException) {
            false
        }
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (binding && !attach(binder, fromShizuku = true) && current.value == null) binding = false
    }

    @Synchronized
    override fun onServiceDisconnected(name: ComponentName) {
        if (!binding) return
        binding = false
        current.value = null
    }

    @Synchronized
    private fun disconnect() {
        val remote = current.value
        current.value = null
        try {
            if (binding) {
                binding = false
                args?.let { Shizuku.unbindUserService(it, this, true) }
            } else {
                remote?.destroy()
            }
        } catch (_: RemoteException) {
            // The ADB process exits before returning from destroy().
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not unbind Bluetooth service", e)
        }
    }
}
