package me.kavishdevar.librepods.services

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.AlertPolicy
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.presentation.activities.MainActivity

internal class SeparationAlerts(private val context: Context, private val scope: CoroutineScope) {
    companion object {
        const val CHANNEL = "separation_alerts"
        private const val ID = 57

        fun enabled(context: Context, mac: MacAddress) =
            context.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE).getBoolean(mac.value, false)

        fun setEnabled(context: Context, mac: MacAddress, enabled: Boolean) {
            context.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE).edit().putBoolean(mac.value, enabled).apply()
            if (!enabled) context.getSystemService(NotificationManager::class.java).cancel(mac.value, ID)
        }
    }

    private val requested = mutableMapOf<MacAddress, Long>()
    private val pending = mutableMapOf<MacAddress, Job>()
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun disconnectRequested(mac: MacAddress) {
        if (enabled(context, mac)) requested[mac] = SystemClock.elapsedRealtime()
    }

    fun reconnect(mac: MacAddress) {
        requested.remove(mac)
        pending.remove(mac)?.cancel()
        if (enabled(context, mac)) manager.cancel(mac.value, ID)
    }

    fun reset() {
        pending.values.forEach { it.cancel() }
        pending.clear()
        requested.clear()
    }

    @SuppressLint("MissingPermission")
    fun lost(device: AppleDevice, stillAway: (Long) -> Boolean) {
        val mac = device.macAddress
        if (!enabled(context, mac) || mac in pending || SafePlaces.muted(mac)) return
        val state = device.state.value
        val lostAt = SystemClock.elapsedRealtime()
        val manual = requested[mac] ?: 0L
        if (!AlertPolicy.canAlert(state.componentState, state.owns, manual, lostAt)) return
        pending[mac] = scope.launch(Dispatchers.Main) {
            val safe = SafePlaces.inside(context, mac, lostAt)
            delay(60_000)
            pending.remove(mac)
            if (safe || SafePlaces.muted(mac) || !enabled(context, mac) || device.connectionState.value != ConnectionState.DISCONNECTED ||
                !device.state.value.owns || !stillAway(lostAt) || !manager.areNotificationsEnabled()) return@launch
            manager.createNotificationChannel(NotificationChannel(CHANNEL,
                context.getString(R.string.find_alert), NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE)
            val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_airpods)
                .setContentTitle(device.metadata.value.name)
                .setContentText(context.getString(R.string.find_lost))
                .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build()
            try {
                manager.notify(mac.value, ID, notification)
            } catch (_: SecurityException) {
                // Notifications were disabled during the grace period.
            }
        }
    }
}
