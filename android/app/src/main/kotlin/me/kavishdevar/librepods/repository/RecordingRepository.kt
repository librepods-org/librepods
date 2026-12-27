package me.kavishdevar.librepods.repository

import android.content.Context
import android.os.Environment
import me.kavishdevar.librepods.core.data.recording.Recording
import java.io.File
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

class RecordingRepository(
    context: Context
) {
    private val recordingsDir = context.getExternalFilesDir(Environment.DIRECTORY_RECORDINGS)?: File(
        context.getExternalFilesDir(null),
        "Recordings"
    )

    fun createRecording(): Recording {
        val now = Clock.System.now()

        val uuid = Uuid.random()

        val file = File(
            recordingsDir,
            "${uuid}_${now.toEpochMilliseconds()}.wav"
        )

        return Recording(
            uuid = uuid,
            file = file,
            createdAt = now
        )
    }

    fun recordings(): List<Recording> =
        recordingsDir
            .listFiles { f -> f.extension == "wav" && f.isFile }
            ?.sortedByDescending(File::lastModified)
            ?.mapNotNull {
                Recording(
                    uuid = Uuid.parseOrNull(it.name.substringBefore('_')) ?: return@mapNotNull null,
                    file = it,
                    createdAt = Instant.fromEpochMilliseconds(it.lastModified())
                )
            }
            ?: emptyList()
}
