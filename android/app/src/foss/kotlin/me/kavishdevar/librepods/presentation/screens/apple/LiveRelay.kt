package me.kavishdevar.librepods.presentation.screens.apple

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock.elapsedRealtime
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledToggle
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
    val status = MutableStateFlow("")
    val running = MutableStateFlow(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    @Synchronized fun stop() { job?.cancel() }

    private class NoNearbyWatch : Exception()

    private fun notifyEnded(context: Context, reason: String) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel("relay",context.getString(R.string.relay_title),NotificationManager.IMPORTANCE_HIGH))
        notifications.notify(57221,Notification.Builder(context,"relay")
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(R.string.relay_ended))
            .setContentText(reason)
            .setStyle(Notification.BigTextStyle().bigText(reason))
            .setAutoCancel(true)
            .build())
    }

    @Synchronized fun begin(context: Context, device: AppleDevice, rename: Boolean) {
        if (running.value) return
        running.value = true
        status.value = context.getString(R.string.relay_connecting)
        job = scope.launch {
            val id = Random.nextLong(1,Long.MAX_VALUE)
            var peer: String? = null
            var contactedWatch = false
            var ownsHr = false
            var end = context.getString(R.string.relay_stopped)
            var problem = context.getString(R.string.relay_watch_unavailable)
            fun send(op: Int, time: Long = System.currentTimeMillis(), bpm: Int = 0): String {
                if (peer == null) {
                    val nodes = Tasks.await(Wearable.getNodeClient(context).connectedNodes,4,TimeUnit.SECONDS)
                    peer = nodes.singleOrNull { it.isNearby }?.id ?: throw NoNearbyWatch()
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
                var ready = false
                if (device.state.value.hrmState == BuddyState.INACTIVE) {
                    ownsHr = device.startHr()
                    if (!ownsHr) { end = context.getString(R.string.relay_no_monitoring); return@launch }
                }
                while (isActive) {
                    val now = elapsedRealtime()
                    if (now - started >= 4*3600000L) { end = context.getString(R.string.relay_time_limit); break }
                    if (now - lastReply >= LINK_TIMEOUT) { end = problem; break }
                    val sample = device.state.value.currentHeartRate
                    val stamp = sample?.timestamp?.toEpochMilliseconds() ?: 0L
                    val fresh = sample != null && sample.bpm in 1..255 && stamp > previous &&
                        System.currentTimeMillis()-stamp in 0L..3000L
                    // Check for recovery before timing out, even while reconnecting to the watch.
                    if (fresh) readings.observe(stamp,checkNotNull(sample).bpm,now)
                    if (readings.expired(now)) {
                        end = context.getString(if (readings.received()) R.string.relay_gap_timeout
                            else R.string.relay_no_readings)
                        break
                    }
                    if (device.connectionState.value == ConnectionState.CONNECTED) {
                        val inactive = device.state.value.hrmState == BuddyState.INACTIVE
                        val retry = readings.retry(now, ownsHr && !inactive && !device.settings.value.hrmAlertEnabled)
                        if (retry != Readings.Retry.NONE && device.state.value.currentHeartRate == sample) {
                            if (retry == Readings.Retry.RESTART && runCatching { device.stopHr() }.getOrDefault(false)) {
                                delay(250)
                            }
                            ensureActive()
                            if (runCatching { device.startHr() }.getOrDefault(false) && inactive) ownsHr = true
                        }
                    }
                    if (ready && !fresh && now < nextPing) { delay(220); continue }
                    try {
                        val sendingSample = ready && fresh
                        val reply = when {
                            !ready -> send(START)
                            fresh -> send(SAMPLE,stamp,checkNotNull(sample).bpm)
                            else -> send(PING)
                        }
                        if (sendingSample && reply != "ARM" && reply != "RETRY") previous = stamp
                        contactedWatch = true
                        lastReply = elapsedRealtime()
                        problem = context.getString(R.string.relay_watch_unavailable)
                        nextPing = lastReply + 3000
                        when {
                            reply.startsWith("END ") -> { end = reply.drop(4); break }
                            reply == "ARM" -> {
                                ready = false
                                status.value = context.getString(R.string.relay_start_on_watch)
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
                        peer = null
                        if (e is NoNearbyWatch) problem = context.getString(R.string.relay_one_watch)
                        status.value = context.getString(
                            if (e is NoNearbyWatch) R.string.relay_one_watch else R.string.relay_reconnecting)
                        ready = false
                        delay(1800)
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (e: Exception) { end = context.getString(R.string.relay_start_failed) }
            finally {
                status.value = context.getString(R.string.relay_stopping)
                // Leave monitoring on if the heart rate alert still needs it.
                if (ownsHr && !device.settings.value.hrmAlertEnabled) runCatching { device.stopHr() }
                if (contactedWatch && runCatching { send(STOP) }.isFailure)
                    end += " • " + context.getString(R.string.relay_stop_unconfirmed)
                status.value = end
                running.value = false
                // You are probably in Strava by now, so say why the relay went away.
                // Not after Stop, pressed on either device.
                if (isActive && end != "Watch stopped") notifyEnded(context,end)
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
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Column(Modifier.padding(16.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.relay_title),style = MaterialTheme.typography.titleMedium)
                Text(status.ifEmpty { stringResource(R.string.relay_intro) })
                Text(stringResource(R.string.relay_privacy),style = MaterialTheme.typography.bodySmall)
            }
        }
        if (!running) {
            StyledToggle(
                label = stringResource(R.string.relay_rename),
                description = stringResource(R.string.relay_rename_description),
                checked = rename,
                onCheckedChange = {
                    rename = it
                    prefs.edit().putBoolean("name",it).apply()
                }
            )
        }
        StyledButton(
            onClick = { if (running) LiveRelay.stop() else LiveRelay.begin(context,device,rename) },
            modifier = Modifier.fillMaxWidth(),
            materialButtonStyle = MaterialButtonStyle.Filled
        ) {
            Text(stringResource(if (running) R.string.relay_stop else R.string.relay_start))
        }
        TextButton(onClick = {
            context.startActivity(Intent()
                .setClassName(context, "org.librepods.updates.UpdateActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        },modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.relay_setup))
        }
    }
}
