package me.kavishdevar.librepods.services

import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ext.SdkExtensions
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.data.heartrate.HeartRateAlertGate
import me.kavishdevar.librepods.core.data.heartrate.HeartRateBatcher
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.repository.HeartRateRepository
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant

/** Stores, alerts on and exports the readings of one device. */
internal class HeartRateHandler(
    private val context: Context,
    private val scope: CoroutineScope,
    private val repository: HeartRateRepository,
    private val healthConnect: HealthConnectClient?,
) {
    private val alertGate = HeartRateAlertGate()
    private val batch = HeartRateBatcher()
    private var idleFlush: Job? = null
    private var interval: Duration = 1.seconds

    fun onSample(sample: HeartRateSample, interval: Duration, alertEnabled: Boolean, threshold: Int) {
        this.interval = interval
        val high = alertGate.shouldAlert(sample.timestamp.toEpochMilliseconds(), sample.bpm, threshold)
        updateAlert(sample.bpm, high && alertEnabled)
        scope.launch(Dispatchers.IO) {
            try {
                repository.insert(sample)
            } catch (e: Exception) {
                Log.e(TAG, "Error saving heart rate sample", e)
            }
        }
        write(batch.add(sample))
        idleFlush?.cancel()
        idleFlush = scope.launch {
            delay(10.seconds)
            write(batch.drain())
        }
    }

    /** Writes whatever is still waiting. */
    fun flush() = write(batch.drain())

    private fun updateAlert(bpm: Int, alert: Boolean) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (!alert) {
            if (notifications.activeNotifications.any { it.id == ALERT_ID }) notifications.cancel(ALERT_ID)
            return
        }
        val notification = NotificationCompat.Builder(context, "hrm_alert")
            .setSmallIcon(R.drawable.ic_pulse_alert)
            .setContentTitle(context.getString(R.string.high_heart_rate))
            .setContentText(context.getString(R.string.high_heart_rate_notification_text, bpm))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(10_000)
            .build()
        notifications.notify(ALERT_ID, notification)
    }

    private fun write(samples: List<HeartRateSample>) {
        if (samples.isEmpty()) return
        val step = interval
        // Its own scope, so the last batch is still written while the service stops.
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) < 7) return@launch
                val permission = HealthPermission.getWritePermission(HeartRateRecord::class)
                if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return@launch
                val client = healthConnect ?: return@launch
                val first = samples.first().timestamp
                val last = samples.last().timestamp
                val rules = ZoneOffset.systemDefault().rules
                val record = HeartRateRecord(
                    startTime = (first - step).toJavaInstant(),
                    endTime = last.toJavaInstant(),
                    startZoneOffset = rules.getOffset(first.toJavaInstant()),
                    endZoneOffset = rules.getOffset(last.toJavaInstant()),
                    samples = samples.map {
                        HeartRateRecord.Sample(time = it.timestamp.toJavaInstant(), beatsPerMinute = it.bpm.toLong())
                    },
                    metadata = Metadata.autoRecorded(device = Device(type = Device.TYPE_HEARABLE))
                )
                client.insertRecords(listOf(record))
            } catch (e: Exception) {
                Log.e(TAG, "Error inserting heart rate record", e)
            }
        }
    }

    private companion object {
        const val TAG = "HeartRateHandler"
        const val ALERT_ID = 999
    }
}
