package me.kavishdevar.librepods.repository

import android.content.Context
import android.os.Environment
import android.os.FileObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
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

    suspend fun delete(recording: Recording): Boolean = withContext(Dispatchers.IO) {
        val file = recording.file
        file.parentFile == recordingsDir && file.extension == "wav" && file.isFile && file.delete()
    }

    val savedRecordings = callbackFlow {
        val events = FileObserver.MOVED_TO or FileObserver.MOVED_FROM or FileObserver.DELETE
        val observer = object : FileObserver(recordingsDir, events) {
            override fun onEvent(event: Int, path: String?) {
                if (path?.endsWith(".wav") == true) trySend(Unit)
            }
        }
        observer.startWatching()
        trySend(Unit)
        awaitClose { observer.stopWatching() }
    }.conflate()
        .map { recordings() }
        .flowOn(Dispatchers.IO)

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
