package me.kavishdevar.librepods.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.location.Location
import android.location.LocationRequest
import android.location.LocationListener
import android.location.LocationManager
import android.os.IBinder
import android.os.SystemClock
import android.util.AtomicFile
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import org.json.JSONObject

internal class LastSeenService : Service(), LocationListener, ServiceConnection {
    companion object {
        var session = -1L
            private set
        private val active = MutableStateFlow<MacAddress?>(null)
        val tracking = active.asStateFlow()

        private val storage = Mutex()
        private val revision = MutableStateFlow(0)
        val updates = revision.asStateFlow()

        private fun point(context: Context, mac: MacAddress) =
            AtomicFile(context.noBackupFilesDir.resolve("last-${mac.value.replace(":", "")}"))

        suspend fun read(context: Context, mac: MacAddress) = withContext(Dispatchers.IO) {
            storage.withLock {
                runCatching { JSONObject(point(context, mac).readFully().decodeToString()) }.getOrNull()
            }
        }

        suspend fun clear(context: Context, mac: MacAddress) = withContext(Dispatchers.IO) {
            storage.withLock {
                if (active.value != mac) point(context, mac).delete()
                revision.value++
            }
        }
    }

    private var latest: JSONObject? = null
    private var started = 0L
    private var lastFix = 0L
    private lateinit var provider: String
    private var acquiring = true
    private var precise = false
    private val scope = MainScope()
    private val locations by lazy { getSystemService(LocationManager::class.java) }
    private var bound = false
    private var wifi = -1
    private val networks by lazy { getSystemService(android.net.ConnectivityManager::class.java) }
    private val network = object : android.net.ConnectivityManager.NetworkCallback(android.net.ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
        override fun onCapabilitiesChanged(n: android.net.Network, caps: android.net.NetworkCapabilities) {
            wifi = (caps.transportInfo as? android.net.wifi.WifiInfo)?.networkId ?: -1
        }
        override fun onLost(n: android.net.Network) { wifi = -1 }
    }
    private var target: AppleDevice? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val address = intent?.getStringExtra("address")
        if (address == null) {
            stopSelf()
        } else if (active.value == null) {
            active.value = MacAddress(address)
            runCatching {
                val title = getString(R.string.save_phone_position)
                val channel = NotificationChannel("last_seen", title, NotificationManager.IMPORTANCE_LOW)
                getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
                val stop = PendingIntent.getService(this, 0, Intent(this, javaClass), PendingIntent.FLAG_IMMUTABLE)
                startForeground(4171, Notification.Builder(this, channel.id)
                    .setSmallIcon(R.drawable.ic_airpods)
                    .setContentTitle(title)
                    .setContentText(getString(R.string.until_disconnect))
                    .setOngoing(true)
                    .addAction(Notification.Action.Builder(null, getString(R.string.stop_local), stop).build())
                    .build())
                bound = bindService(Intent(this, LibrePodsService::class.java), this, 0)
                check(bound)
            }.onFailure { unavailable() }
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        val service = (binder as LibrePodsService.LocalBinder).getService()
        val mac = active.value ?: return
        val device = service.devices.value[mac] as? AppleDevice ?: return unavailable()
        if (device.connectionState.value != ConnectionState.CONNECTED) return unavailable()
        target = device
        started = SystemClock.elapsedRealtime()
        session = started
        precise = SeparationAlerts.enabled(this, mac)
        if (precise) runCatching {
            networks.registerDefaultNetworkCallback(network, android.os.Handler(mainLooper))
        }
        scope.launch {
            device.connectionState.first { it != ConnectionState.CONNECTED }
            latest?.let { save(mac, it.put("end", System.currentTimeMillis()).toString()) }
            stopSelf()
        }
        scope.launch {
            service.devices.first { it[mac] !== device }
            stopSelf()
        }
        runCatching {
            provider = listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER,
                LocationManager.GPS_PROVIDER).first { locations.isProviderEnabled(it) }
            // The first delivery can predate this session. A distance filter would
            // then suppress the first fresh fix while the phone is stationary.
            val request = LocationRequest.Builder(5000L).setDurationMillis(30_000L)
            if (precise) request.setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
            locations.requestLocationUpdates(provider, request.build(), mainExecutor, this)
            scope.launch {
                kotlinx.coroutines.delay(30_000)
                if (lastFix == 0L) unavailable() else trackNormally()
            }
        }.onFailure { unavailable() }
    }

    private fun trackNormally() {
        if (!acquiring) return
        acquiring = false
        runCatching {
            locations.requestLocationUpdates(provider, 60_000L, 20f, mainExecutor, this)
        }.onFailure { unavailable() }
    }

    private fun unavailable() {
        Toast.makeText(this, R.string.position_unavailable, Toast.LENGTH_SHORT).show()
        stopSelf()
    }

    override fun onLocationChanged(location: Location) {
        val device = target ?: return
        if (device.connectionState.value != ConnectionState.CONNECTED || !location.hasAccuracy()) return
        if (!validPoint(started, lastFix, location.elapsedRealtimeMillis, SystemClock.elapsedRealtime(),
                location.accuracy, location.latitude, location.longitude)) return
        if (!precise || location.accuracy <= 50f) trackNormally()
        lastFix = location.elapsedRealtimeMillis
        val fix = JSONObject().put("time", location.time).put("accuracy", kotlin.math.ceil(location.accuracy).toInt())
            .put("elapsed", lastFix).put("session", started).put("wifi", wifi)
            .put("lat", location.latitude).put("lon", location.longitude)
        latest = fix
        val data = fix.toString()
        scope.launch { save(device.macAddress, data) }
    }

    private suspend fun save(mac: MacAddress, data: String) {
        try {
            storage.withLock {
                withContext(Dispatchers.IO) {
                    val file = point(this@LastSeenService, mac)
                    val stream = file.startWrite()
                    try {
                        stream.write(data.toByteArray())
                        file.finishWrite(stream)
                        revision.value++
                    } catch (e: java.io.IOException) {
                        file.failWrite(stream)
                        throw e
                    }
                }
            }
        } catch (_: java.io.IOException) {
            unavailable()
        }
    }

    override fun onProviderDisabled(provider: String) = unavailable()
    override fun onServiceDisconnected(name: ComponentName) = stopSelf()

    override fun onDestroy() {
        runCatching { networks.unregisterNetworkCallback(network) }
        if (target?.connectionState?.value == ConnectionState.CONNECTED) session = -1L
        target = null
        scope.cancel()
        if (lastFix != 0L || started != 0L) runCatching { locations.removeUpdates(this) }
        if (bound) unbindService(this)
        active.value = null
        super.onDestroy()
    }
}


internal fun validPoint(start: Long, last: Long, time: Long, now: Long, accuracy: Float, lat: Double, lon: Double) =
    time >= start && time > last && now - time in 0L..60_000L &&
        accuracy in 0f..2000f && lat in -90.0..90.0 && lon in -180.0..180.0
