package me.kavishdevar.librepods.privileged

import android.app.ActivityManager
import android.app.ActivityThread
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothFrameworkInitializer
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.AttributionSource
import android.content.Context
import android.media.AudioManager
import android.media.MediaFrameworkPlatformInitializer
import android.media.MediaServiceManager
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
        if (MediaFrameworkPlatformInitializer.getMediaServiceManager() == null) {
            MediaFrameworkPlatformInitializer.setMediaServiceManager(MediaServiceManager())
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

    fun setMetadata(address: String, key: Int, value: ByteArray): Boolean {
        val device = adapter.getRemoteDevice(address)
        if (device.bondState != BluetoothDevice.BOND_BONDED) return false
        return device.getMetadata(key)?.contentEquals(value) == true || device.setMetadata(key, value)
    }

    // Leave Fast Pair fields alone. Only manage this app's enhanced Settings link.
    @Synchronized
    fun controls(address: String, expected: ByteArray, enable: Boolean? = null): Int {
        val device = adapter.getRemoteDevice(address)
        if (device.bondState != BluetoothDevice.BOND_BONDED || !device.isConnected) return -1
        val key = BluetoothDevice.METADATA_ENHANCED_SETTINGS_UI_URI
        fun read(): Int {
            val value = device.getMetadata(key)
            return when {
                value == null && device.getMetadata(BluetoothDevice.METADATA_MAIN_ICON) == null -> -1
                value == null || value.isEmpty() -> 0
                value.contentEquals(expected) -> 1
                else -> -1
            }
        }
        val before = read()
        if (enable == null || before < 0 || (before == 1) == enable) return before
        if (!device.setMetadata(key, if (enable) expected else byteArrayOf())) return -1
        return read()
    }

    // A profile broadcast alone cannot distinguish a lost link from Settings > Disconnect.
    private data class Loss(val device: BluetoothDevice, val reason: Int, val time: Long)
    @Volatile private var lastLoss: Loss? = null

    private val callback by lazy {
        object : BluetoothAdapter.BluetoothConnectionCallback() {
            override fun onDeviceConnected(device: BluetoothDevice) {
                if (lastLoss?.device == device) lastLoss = null
            }

            override fun onDeviceDisconnected(device: BluetoothDevice, reason: Int) {
                lastLoss = Loss(device, reason, android.os.SystemClock.elapsedRealtime())
            }
        }
    }

    @Synchronized
    fun watchCall(active: Boolean) {
        lastLoss = null
        try {
            if (active) {
                profiles // Prepare the headset proxy before a possible loss.
                adapter.registerBluetoothConnectionCallback(context.mainExecutor, callback)
            } else {
                adapter.unregisterBluetoothConnectionCallback(callback)
            }
        } catch (_: LinkageError) {
            android.util.Log.w("LabAudio", "Bluetooth disconnect reasons unavailable")
        }
    }

    private fun inCall() = when (context.getSystemService(AudioManager::class.java)?.mode) {
        AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_RINGTONE -> true
        else -> false
    }

    fun recoverHeadset(address: String, directLoss: Boolean): String {
        val device = adapter.getRemoteDevice(address)
        if (!adapter.isEnabled || !inCall() || device.bondState != BluetoothDevice.BOND_BONDED) return "inactive"
        val loss = lastLoss?.takeIf { it.device == device }
        val reason = loss?.reason
        val headset = profiles[BluetoothProfile.HEADSET] as? BluetoothHeadset ?: return "no proxy"
        if (headset.getConnectionPolicy(device) != BluetoothProfile.CONNECTION_POLICY_ALLOWED ||
            headset.getConnectionState(device) != BluetoothProfile.STATE_DISCONNECTED ||
            headset.connectedDevices.isNotEmpty()) return "profile disabled or busy"
        val recover = when (reason) {
            null -> directLoss && isMediaActive(address)
            BluetoothStatusCodes.ERROR_DISCONNECT_REASON_REMOTE_REQUEST,
            BluetoothStatusCodes.ERROR_DISCONNECT_REASON_REMOTE,
            BluetoothStatusCodes.ERROR_DISCONNECT_REASON_TIMEOUT,
            BluetoothStatusCodes.ERROR_DISCONNECT_REASON_RESOURCE_LIMIT_REACHED ->
                android.os.SystemClock.elapsedRealtime() - loss.time in 0L..3_000L
            else -> false
        }
        if (!recover) return "skip reason=$reason"
        return "reason=$reason requested=${headset.connect(device)}"
    }

    fun requestConnection(address: String, connect: Boolean): Boolean {
        val device = adapter.getRemoteDevice(address)
        if (device.bondState != BluetoothDevice.BOND_BONDED) return false
        val result = if (connect) device.connect() else device.disconnect()
        return result == BluetoothStatusCodes.SUCCESS
    }

    fun isMediaActive(address: String): Boolean =
        adapter.getActiveDevices(BluetoothProfile.A2DP).filterNotNull().singleOrNull() == adapter.getRemoteDevice(address)

    // Share the proxies between audio diagnostics and call recovery.
    private val profiles by lazy {
        val connected = java.util.concurrent.ConcurrentHashMap<Int, BluetoothProfile>()
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                connected[profile] = proxy
            }

            override fun onServiceDisconnected(profile: Int) {
                connected.remove(profile)
            }
        }
        adapter.getProfileProxy(context, listener, BluetoothProfile.A2DP)
        adapter.getProfileProxy(context, listener, BluetoothProfile.HEADSET)
        connected
    }

    fun audioStatus(address: String): String {
        val device = adapter.getRemoteDevice(address)
        fun status(profile: Int) = when (profiles[profile]?.getConnectionState(device)) {
            BluetoothProfile.STATE_CONNECTED -> "✓"
            BluetoothProfile.STATE_DISCONNECTED -> "–"
            null -> "?"
            else -> "…"
        }
        val a2dp = profiles[BluetoothProfile.A2DP] as? BluetoothA2dp
        val state = "A2DP ${status(BluetoothProfile.A2DP)}   HFP ${status(BluetoothProfile.HEADSET)}"
        if (a2dp?.getConnectionState(device) != BluetoothProfile.STATE_CONNECTED) return state
        val codec = a2dp.getCodecStatus(device)?.codecConfig ?: return state
        val hz = when (codec.sampleRate) {
            BluetoothCodecConfig.SAMPLE_RATE_44100 -> 44100
            BluetoothCodecConfig.SAMPLE_RATE_48000 -> 48000
            BluetoothCodecConfig.SAMPLE_RATE_88200 -> 88200
            BluetoothCodecConfig.SAMPLE_RATE_96000 -> 96000
            else -> null
        }
        return "$state · ${BluetoothCodecConfig.getCodecName(codec.codecType)}" + (hz?.let { " · $it Hz" } ?: "")
    }

    fun setMediaActive(address: String, active: Boolean): Boolean {
        val device = adapter.getRemoteDevice(address)
        if (device.bondState != BluetoothDevice.BOND_BONDED || !device.isConnected) return false
        // Android may also clear an LE or hearing-aid route when switching A2DP.
        if (adapter.getActiveDevices(BluetoothProfile.LE_AUDIO).filterNotNull().isNotEmpty() ||
            adapter.getActiveDevices(BluetoothProfile.HEARING_AID).filterNotNull().isNotEmpty()) return false
        val current = adapter.getActiveDevices(BluetoothProfile.A2DP).filterNotNull()
        return if (active) {
            current.isEmpty() && adapter.setActiveDevice(device, BluetoothAdapter.ACTIVE_DEVICE_AUDIO)
        } else {
            current.singleOrNull() == device && adapter.removeActiveDevice(BluetoothAdapter.ACTIVE_DEVICE_AUDIO)
        }
    }
}
