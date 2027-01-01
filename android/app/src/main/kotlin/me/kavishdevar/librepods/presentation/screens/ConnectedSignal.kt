package me.kavishdevar.librepods.presentation.screens

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothDevice
import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.NearbySignal

@Composable
internal fun TrendLabel(direction: Int) {
    Text(stringResource(when {
        direction > 0 -> R.string.find_stronger
        direction < 0 -> R.string.find_weaker
        else -> R.string.cue_trend
    }))
}

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
@Composable
internal fun BudSignal(device: AppleDevice, connected: Boolean, advert: NearbySignal?) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var live by remember(device, connected) { mutableStateOf<NearbySignal?>(null) }
    val latest by rememberUpdatedState(advert)
    LaunchedEffect(device, connected, owner) {
        if (!connected) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Use an existing LE link only. Do not reconnect or discover services.
            val peer = device.bluetoothDevice
            val manager = context.getSystemService(BluetoothManager::class.java)
            val replies = Channel<Int>(Channel.CONFLATED)
            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, state: Int) {
                    if (status != 0 || state == BluetoothProfile.STATE_DISCONNECTED) replies.close()
                    else if (state == BluetoothProfile.STATE_CONNECTED) replies.trySend(0)
                }

                override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
                    if (status == 0 && rssi in -127..-1) replies.trySend(rssi) else replies.close()
                }
            }
            var client: BluetoothGatt? = null
            try {
                while (latest?.isFresh(SystemClock.elapsedRealtimeNanos()) == true) delay(1500)
                if (peer !in manager.getConnectedDevices(BluetoothProfile.GATT)) return@repeatOnLifecycle
                val gatt = peer.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                    ?: return@repeatOnLifecycle
                client = gatt
                suspend fun reply() = withTimeoutOrNull(4000) { replies.receiveCatching().getOrNull() }
                if (reply() != 0) return@repeatOnLifecycle
                while (gatt.readRemoteRssi()) {
                    val dbm = reply() ?: break
                    val now = SystemClock.elapsedRealtimeNanos()
                    live = NearbySignal.sample(live, dbm, now, now)
                    delay(1500)
                }
            } catch (_: SecurityException) {
                // Keep showing advertisements if Bluetooth access changes.
            } finally {
                live = null
                replies.close()
                runCatching { client?.close() }
            }
        }
    }
    val sample = live ?: advert
    val trend = remember(device, live != null) { SignalTrend() }
    val direction = remember(sample, trend) {
        sample?.let { trend.update(it.dbm, it.time / 1_000_000) } ?: 0
    }
    Text(if (sample == null) stringResource(R.string.no_buds_signal)
        else stringResource(if (live == null) R.string.buds_signal else R.string.find_link, sample.dbm))
    if (sample != null) SignalGauge(sample.dbm, direction)
}
