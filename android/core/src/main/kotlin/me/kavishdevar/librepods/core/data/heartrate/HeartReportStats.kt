package me.kavishdevar.librepods.core.data.heartrate

/** Connection-local counters. Field meanings are unverified, so they never gate BPM. */
data class HeartReportStats(
    val accepted: Int = 0,
    val statusRejected: Int = 0,
    val zero: Int = 0,
    val malformed: Int = 0,
    val sameBpmRun: Int = 0,
    val maxSameBpmRun: Int = 0,
    val matchingPackets: Int = 0,
    val byte2: Int? = null,
    val byte3: Int? = null,
    val below128: Int = 0,
    val repeatedByte3: Int = 0,
    private val fingerprint: Int? = null
) {
    // Preserve the original 18-byte decoder. Byte 1 is unsigned even above 127.
    fun read(payload: ByteArray, previousBpm: Int?): Pair<HeartReportStats, Int?> {
        if (payload.size != 18) return copy(malformed = malformed + 1) to null
        if (payload[17].toInt() != 0) return copy(statusRejected = statusRejected + 1) to null
        val bpm = payload[1].toInt() and 255
        if (bpm == 0) return copy(zero = zero + 1) to null

        val field2 = payload[2].toInt() and 255
        val field3 = payload[3].toInt() and 255
        val hash = payload.contentHashCode()
        val run = if (previousBpm == bpm) sameBpmRun + 1 else 1
        return copy(
            accepted = accepted + 1,
            sameBpmRun = run,
            maxSameBpmRun = maxOf(run, maxSameBpmRun),
            matchingPackets = matchingPackets + if (previousBpm != null && fingerprint == hash) 1 else 0,
            byte2 = field2,
            byte3 = field3,
            below128 = below128 + if (field2 < 128) 1 else 0,
            repeatedByte3 = repeatedByte3 + if (previousBpm != null && byte3 == field3) 1 else 0,
            fingerprint = hash
        ) to bpm
    }
}
