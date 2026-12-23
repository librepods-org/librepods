package me.kavishdevar.librepods.presentation.screens.apple

import android.content.Context
import android.content.Intent
import android.os.SystemClock.elapsedRealtime
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Wearable
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import org.librepods.updates.Readings
import org.librepods.updates.RelayPacket
import org.librepods.updates.RelayPacket.*
import kotlin.random.Random

// The existing LibrePods foreground service owns the AirPods connection.
// Keep a session alive across screen changes, but never across a process restart.
internal object LiveRelay {
    val status = MutableStateFlow("Share live BPM with a nearby Bluetooth heart rate app.")
    val running = MutableStateFlow(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    @Synchronized fun stop() { job?.cancel() }

    @Synchronized fun begin(context: Context, device: AppleDevice, rename: Boolean) {
        if (running.value) return
        running.value = true
        status.value = "Connecting to watch…"
        job = scope.launch {
            val id = Random.nextLong(1,Long.MAX_VALUE)
            var peer: String? = null
            var ownsHr = false
            var end = "Stopped"
            fun send(op: Int, time: Long = System.currentTimeMillis(), bpm: Int = 0): String {
                if (peer == null) {
                    val nodes = Tasks.await(Wearable.getNodeClient(context).connectedNodes,4,TimeUnit.SECONDS)
                    peer = nodes.singleOrNull { it.isNearby }?.id ?: error("Connect one nearby watch")
                }
                val frame = RelayPacket(op,id,time,bpm,rename)
                return Tasks.await(Wearable.getMessageClient(context).sendRequest(
                    checkNotNull(peer),PATH,frame.encode()),4,TimeUnit.SECONDS).decodeToString()
            }
            try {
                val started = elapsedRealtime()
                var lastReply = started
                var previous = device.state.value.currentHeartRate?.timestamp?.toEpochMilliseconds() ?: 0L
                val readings = Readings(previous,started)
                var nextPing = 0L
                var nextSensorRetry = started + 15000L
                var ready = false
                if (device.state.value.hrmState == BuddyState.INACTIVE) {
                    ownsHr = device.startHr()
                    if (!ownsHr) { end = "Could not start AirPods monitoring"; return@launch }
                }
                while (isActive) {
                    val now = elapsedRealtime()
                    if (now - started >= 4*3600000L) { end = "Four-hour limit reached"; break }
                    if (now - lastReply >= LINK_TIMEOUT) { end = "Watch unavailable. Check both app versions."; break }
                    if (readings.quietFor(now) >= SENSOR_TIMEOUT) { end = "No fresh AirPods readings for two minutes"; break }
                    if (now >= nextSensorRetry && readings.quietFor(now) >= 15000L &&
                        device.connectionState.value == ConnectionState.CONNECTED) {
                        nextSensorRetry = now + 15000L
                        val inactive = device.state.value.hrmState == BuddyState.INACTIVE
                        if (runCatching { device.startHr() }.getOrDefault(false) && inactive) ownsHr = true
                    }
                    val sample = device.state.value.currentHeartRate
                    val stamp = sample?.timestamp?.toEpochMilliseconds() ?: 0L
                    // Count readings as they arrive, even while the watch cannot take them yet.
                    if (sample != null) readings.observe(stamp,sample.bpm,now)
                    val fresh = sample != null && sample.bpm in 1..255 && stamp > previous &&
                        System.currentTimeMillis()-stamp in 0L..3000L
                    if (ready && !fresh && now < nextPing) { delay(220); continue }
                    try {
                        val reply = when {
                            !ready -> send(START)
                            fresh -> {
                                previous = stamp
                                send(SAMPLE,stamp,checkNotNull(sample).bpm)
                            }
                            else -> send(PING)
                        }
                        lastReply = elapsedRealtime()
                        nextPing = lastReply + 3000
                        when {
                            reply.startsWith("END ") -> { end = reply.drop(4); break }
                            reply == "ARM" -> {
                                ready = false
                                status.value = "Open LibrePods Relay on the watch and tap Start relay."
                                delay(2000)
                            }
                            reply == "RETRY" -> { ready = false; delay(1000) }
                            else -> {
                                ready = true
                                status.value = reply
                                delay(180)
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (e: Exception) {
                        status.value = "Reconnecting… Check that the updated watch is nearby."
                        ready = false
                        delay(1800)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { end = "Could not start relay. Reconnect your AirPods." }
            finally {
                status.value = "Stopping…"
                // Leave monitoring on if the heart rate alert still needs it.
                if (ownsHr && !device.settings.value.hrmAlertEnabled) runCatching { device.stopHr() }
                if (peer != null && runCatching { send(STOP) }.isFailure)
                    end += " • Stop unconfirmed. Watch times out after 60 seconds."
                status.value = end
                running.value = false
            }
        }
    }
}

@Composable
internal fun RelayControl(device: AppleDevice) {
    val context = LocalContext.current.applicationContext
    val running by LiveRelay.running.collectAsState()
    val status by LiveRelay.status.collectAsState()
    val prefs = remember { context.getSharedPreferences("relayOptions",Context.MODE_PRIVATE) }
    var rename by remember { mutableStateOf(prefs.getBoolean("name",true)) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("AirPods Pro 3 • Watch relay",style = MaterialTheme.typography.titleMedium)
            Text(status)
            if (!running) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Temporarily name watch Bluetooth “AirPods Pro 3”",Modifier.weight(1f))
                    Switch(checked = rename, onCheckedChange = {
                        rename = it
                        prefs.edit().putBoolean("name",it).apply()
                    })
                }
                Text("Nearby apps may receive your BPM. Stop the relay after your workout.",
                    style = MaterialTheme.typography.bodySmall)
            }
            Button(onClick = {
                if (running) LiveRelay.stop() else LiveRelay.begin(context,device,rename)
            },modifier = Modifier.fillMaxWidth()) {
                Text(if (running) "Stop relay" else "Start relay")
            }
            TextButton(onClick = {
                context.startActivity(Intent()
                    .setClassName(context, "org.librepods.updates.UpdateActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            },modifier = Modifier.fillMaxWidth()) {
                Text("Watch setup and updates")
            }
        }
    }
}
