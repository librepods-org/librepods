package me.kavishdevar.librepods.presentation.screens.apple

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import me.kavishdevar.librepods.core.data.heartrate.HeartComparison
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.repository.HeartRateRepository
import kotlin.time.Instant

internal data class History(val air: Map<Long, Int>, val earlier: Long?)

internal suspend fun HeartRateRepository.history(before: Long): History {
    val end = latestBefore(Instant.fromEpochMilliseconds(before)) ?: return History(emptyMap(), null)
    val samples = HeartComparison.latestSession(get(
        Instant.fromEpochMilliseconds(end - HeartComparison.WINDOW + 1),
        Instant.fromEpochMilliseconds(end + 1)
    ))
    val first = samples.firstOrNull()?.timestamp ?: return History(emptyMap(), null)
    return History(HeartComparison.seconds(samples),
        if (latestBefore(first) != null) first.toEpochMilliseconds() else null)
}

internal suspend fun HealthConnectClient.fitbitSeconds(start: Long, end: Long): Map<Long, Int> {
    // Read only this source, even if LibrePods also writes to Health Connect.
    val origin = DataOrigin(HeartComparison.FITBIT)
    val samples = mutableListOf<HeartRateSample>()
    val range = TimeRangeFilter.between(java.time.Instant.ofEpochSecond(start - 1),
        java.time.Instant.ofEpochSecond(end + 1))
    var token: String? = null
    do {
        val page = readRecords(ReadRecordsRequest(
            recordType = HeartRateRecord::class,
            timeRangeFilter = range,
            dataOriginFilter = setOf(origin),
            pageToken = token
        ))
        for (record in page.records) {
            if (record.metadata.dataOrigin.packageName != HeartComparison.FITBIT) continue
            for (s in record.samples) {
                val ms = s.time.toEpochMilli()
                if ((ms + 500) / 1000 in start..end) {
                    samples.add(HeartRateSample(s.beatsPerMinute.toInt(), Instant.fromEpochMilliseconds(ms)))
                }
            }
        }
        val next = page.pageToken
        check(next.isNullOrEmpty() || next != token)
        token = next
    } while (!token.isNullOrEmpty())
    return HeartComparison.seconds(samples)
}
