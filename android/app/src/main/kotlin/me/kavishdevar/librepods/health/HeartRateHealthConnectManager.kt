package me.kavishdevar.librepods.health

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.repository.HeartRateRepository
import me.kavishdevar.librepods.services.HeartRateBatch
import me.kavishdevar.librepods.services.HeartRateBatcher
import java.time.Instant
import java.time.ZoneOffset
import kotlin.time.Instant as KotlinInstant

data class ActiveWorkout(
    val startTimeMillis: Long,
    val activityType: Int,
    val deviceAddress: String,
    val endTimeMillis: Long? = null,
)

private const val TAG = "HeartRateHealthConnect"
private const val BATCH_INTERVAL_MILLIS = 30_000L

class HeartRateHealthConnectManager(
    context: Context,
    private val healthConnectClient: HealthConnectClient?,
    private val heartRateRepository: HeartRateRepository,
) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences("health_connect_workout", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val batcher = HeartRateBatcher()
    private val _activeWorkout = MutableStateFlow(readWorkout())
    val activeWorkout = _activeWorkout.asStateFlow()
    private var missingHeartRatePermissionLogged = false

    init {
        scope.launch {
            try {
                recoverWorkoutSamples()
            } catch (e: Exception) {
                Log.e(TAG, "Could not recover local samples for the active workout", e)
            }
            while (true) {
                delay(BATCH_INTERVAL_MILLIS)
                mutex.withLock {
                    flushClosedBatchesLocked(System.currentTimeMillis())
                    completeWorkoutIfStoppedLocked()
                }
            }
        }
    }

    fun startWorkout(device: AppleDevice, activityType: Int): Boolean {
        if (_activeWorkout.value != null) {
            Log.w(TAG, "Cannot start a workout while another workout is active")
            return false
        }
        if (device.connectionState.value != ConnectionState.CONNECTED ||
            device.metadata.value.version3.isBlank() ||
            device.state.value.componentState.none { it.status == ComponentStatus.IN_EAR }
        ) {
            Log.w(TAG, "Cannot start workout before the connected AirPods are initialized and in-ear")
            return false
        }

        if (healthConnectClient == null ||
            !hasPermission(HeartRateRecord::class.java) ||
            !hasPermission(ExerciseSessionRecord::class.java)
        ) {
            Log.w(TAG, "Health Connect heart-rate and exercise write permissions are required")
            return false
        }

        if (device.state.value.hrmState == BuddyState.INACTIVE && !device.startHr()) {
            Log.w(TAG, "Could not start heart-rate sensing for workout")
            return false
        }

        val workout = ActiveWorkout(
            startTimeMillis = System.currentTimeMillis(),
            activityType = activityType,
            deviceAddress = device.macAddress.value,
        )
        if (!persistWorkout(workout)) {
            device.stopHr()
            Log.e(TAG, "Could not persist workout start; canceled workout start")
            return false
        }
        _activeWorkout.value = workout
        Log.i(TAG, "Started workout type=$activityType for ${device.macAddress.toRedactedString()}")
        return true
    }

    fun onHeartRateSample(deviceAddress: String, sample: HeartRateSample) {
        scope.launch {
            mutex.withLock {
                try {
                    heartRateRepository.insert(sample)
                } catch (e: Exception) {
                    Log.e(TAG, "Could not persist local heart-rate sample", e)
                }
                if (healthConnectClient == null) {
                    if (!missingHeartRatePermissionLogged) {
                        Log.w(TAG, "Health Connect client unavailable; heart-rate samples remain local only")
                        missingHeartRatePermissionLogged = true
                    }
                    return@withLock
                }
                if (!hasPermission(HeartRateRecord::class.java)) {
                    if (!missingHeartRatePermissionLogged) {
                        Log.w(TAG, "WRITE_HEART_RATE permission missing; heart-rate samples remain local only")
                        missingHeartRatePermissionLogged = true
                    }
                    return@withLock
                }
                missingHeartRatePermissionLogged = false
                batcher.add(deviceAddress, sample)
                flushClosedBatchesLocked(System.currentTimeMillis())
            }
        }
    }

    suspend fun stopWorkout(deviceAddress: String): Boolean = mutex.withLock {
        val workout = _activeWorkout.value ?: return@withLock false
        if (workout.deviceAddress != deviceAddress || workout.endTimeMillis != null) {
            return@withLock false
        }

        val stoppedWorkout = workout.copy(endTimeMillis = System.currentTimeMillis())
        if (!persistWorkout(stoppedWorkout)) {
            Log.e(TAG, "Could not persist workout stop time; retaining active workout")
            return@withLock false
        }
        _activeWorkout.value = stoppedWorkout
        completeWorkoutIfStoppedLocked()
    }

    suspend fun flushAll() = mutex.withLock {
        flushAllBatchesLocked()
        completeWorkoutIfStoppedLocked()
    }

    private suspend fun recoverWorkoutSamples() {
        val workout = _activeWorkout.value ?: return
        val endMillis = workout.endTimeMillis ?: System.currentTimeMillis()
        val samples = heartRateRepository.get(
            KotlinInstant.fromEpochMilliseconds(workout.startTimeMillis),
            KotlinInstant.fromEpochMilliseconds(endMillis),
        )
        mutex.withLock {
            samples.forEach {
                batcher.add(workout.deviceAddress, it)
            }
            Log.i(TAG, "Recovered ${samples.size} local heart-rate samples for workout")
            if (workout.endTimeMillis != null) {
                flushAllBatchesLocked()
                completeWorkoutIfStoppedLocked()
            }
        }
    }

    private suspend fun flushClosedBatchesLocked(nowMillis: Long) {
        writeBatchesLocked(batcher.drainClosedBuckets(nowMillis))
    }

    private suspend fun flushAllBatchesLocked(): Boolean =
        writeBatchesLocked(batcher.drainAll())

    private suspend fun writeBatchesLocked(batches: List<HeartRateBatch>): Boolean {
        if (batches.isEmpty()) return true
        val client = healthConnectClient
        if (client == null) {
            batches.forEach(::restoreBatch)
            Log.w(TAG, "Health Connect client unavailable; retaining ${batches.size} HR batches")
            return false
        }
        if (!hasPermission(HeartRateRecord::class.java)) {
            batches.forEach(::restoreBatch)
            Log.w(TAG, "WRITE_HEART_RATE permission missing; retaining ${batches.size} HR batches")
            return false
        }

        val records = batches.mapNotNull(::toHeartRateRecord)
        return try {
            if (records.isNotEmpty()) client.insertRecords(records)
            true
        } catch (e: Exception) {
            batches.forEach(::restoreBatch)
            Log.e(TAG, "Health Connect batch insert failed; retained ${batches.size} HR batches", e)
            false
        }
    }

    private suspend fun completeWorkoutIfStoppedLocked(): Boolean {
        val workout = _activeWorkout.value ?: return true
        val endMillis = workout.endTimeMillis ?: return true
        if (!flushAllBatchesLocked()) return false

        val client = healthConnectClient
        if (client == null || !hasPermission(ExerciseSessionRecord::class.java)) {
            Log.w(TAG, "Cannot write stopped workout: Health Connect client or WRITE_EXERCISE permission unavailable")
            return false
        }

        val start = Instant.ofEpochMilli(workout.startTimeMillis)
        val end = Instant.ofEpochMilli(maxOf(endMillis, workout.startTimeMillis))
        val zoneOffset = ZoneOffset.systemDefault().rules.getOffset(start)
        val record = ExerciseSessionRecord(
            startTime = start,
            startZoneOffset = zoneOffset,
            endTime = end,
            endZoneOffset = ZoneOffset.systemDefault().rules.getOffset(end),
            exerciseType = workout.activityType,
            metadata = Metadata.activelyRecorded(
                device = Device(type = Device.TYPE_PHONE),
                clientRecordId = workoutClientRecordId(workout),
            ),
        )
        return try {
            client.insertRecords(listOf(record))
            clearWorkout()
            Log.i(TAG, "Wrote Health Connect workout session ${workoutClientRecordId(workout)}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Health Connect workout insert failed; will retry", e)
            false
        }
    }

    private fun toHeartRateRecord(batch: HeartRateBatch): HeartRateRecord? {
        val samples = batch.samples.sortedBy { it.timestamp }
        if (samples.isEmpty()) return null
        val converted = samples.map { sample ->
            HeartRateRecord.Sample(
                time = sample.timestamp.toJavaInstant(),
                beatsPerMinute = sample.bpm.toLong(),
            )
        }
        val start = converted.first().time
        val end = converted.last().time
        val offset = ZoneOffset.systemDefault().rules.getOffset(start)
        val deviceId = batch.deviceAddress.replace(":", "").lowercase()
        return HeartRateRecord(
            startTime = start,
            startZoneOffset = offset,
            endTime = end,
            endZoneOffset = ZoneOffset.systemDefault().rules.getOffset(end),
            samples = converted,
            metadata = Metadata.autoRecorded(
                device = Device(type = Device.TYPE_HEARABLE),
                clientRecordId = "librepods-hr-$deviceId-${batch.bucketStartMillis}",
                clientRecordVersion = samples.size.toLong(),
            ),
        )
    }

    private fun restoreBatch(batch: HeartRateBatch) {
        batcher.restore(batch)
    }

    private fun hasPermission(recordType: Class<out androidx.health.connect.client.records.Record>): Boolean =
        appContext.checkSelfPermission(
            HealthPermission.getWritePermission(recordType.kotlin)
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun persistWorkout(workout: ActiveWorkout): Boolean {
        val persisted = preferences.edit()
            .putLong("start_time", workout.startTimeMillis)
            .putInt("activity_type", workout.activityType)
            .putString("device_address", workout.deviceAddress)
            .apply {
                if (workout.endTimeMillis == null) remove("end_time")
                else putLong("end_time", workout.endTimeMillis)
            }
            .commit()
        if (!persisted) Log.e(TAG, "SharedPreferences failed to persist workout state")
        return persisted
    }

    private fun readWorkout(): ActiveWorkout? {
        if (!preferences.contains("start_time")) return null
        return ActiveWorkout(
            startTimeMillis = preferences.getLong("start_time", 0L),
            activityType = preferences.getInt("activity_type", ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT),
            deviceAddress = preferences.getString("device_address", null) ?: return null,
            endTimeMillis = if (preferences.contains("end_time")) preferences.getLong("end_time", 0L) else null,
        )
    }

    private fun clearWorkout() {
        val cleared = preferences.edit().remove("start_time").remove("activity_type")
            .remove("device_address").remove("end_time").commit()
        if (!cleared) {
            Log.e(TAG, "Could not clear completed workout state; Health Connect client ID prevents duplicate sessions")
        }
        _activeWorkout.value = null
    }

    private fun workoutClientRecordId(workout: ActiveWorkout): String =
        "librepods-workout-${workout.deviceAddress.replace(":", "").lowercase()}-${workout.startTimeMillis}"

    private fun KotlinInstant.toJavaInstant(): Instant =
        Instant.ofEpochMilli(toEpochMilliseconds())
}
