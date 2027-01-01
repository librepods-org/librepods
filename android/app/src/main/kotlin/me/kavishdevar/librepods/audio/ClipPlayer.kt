package me.kavishdevar.librepods.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import me.kavishdevar.librepods.R
import java.io.File

internal class ClipPlayer(private val context: Context, private val target: String) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(media)
        .setOnAudioFocusChangeListener { if (it < 0) stop() }
        .build()
    private var player: MediaPlayer? = null
    var playing by mutableStateOf<File?>(null)
        private set

    private fun AudioDeviceInfo.matches() = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
        target.equals(address, ignoreCase = true)

    fun stop() {
        val current = player ?: return
        player = null
        playing = null
        current.release()
        audio.abandonAudioFocusRequest(focus)
    }

    private fun failed() {
        stop()
        Toast.makeText(context, R.string.clip_failed, Toast.LENGTH_SHORT).show()
    }

    fun toggle(file: File) {
        val same = playing == file
        stop()
        if (same) return
        runCatching {
            check(file.extension.equals("wav", true) && file.length() > 44)
            val output = audio.getAudioDevicesForAttributes(media).singleOrNull() ?: return failed()
            check(output.matches() && audio.mode == AudioManager.MODE_NORMAL)
            val clip = MediaPlayer()
            player = clip
            playing = file
            clip.setAudioAttributes(media)
            check(clip.setPreferredDevice(output))
            clip.setVolume(0f, 0f)
            clip.setOnCompletionListener { if (player === clip) stop() }
            clip.setOnErrorListener { _, _, _ ->
                if (player === clip) failed()
                true
            }
            clip.addOnRoutingChangedListener({ route ->
                if (player === clip) {
                    if (route.routedDevice?.matches() == true) clip.setVolume(1f, 1f) else stop()
                }
            }, null)
            clip.setOnPreparedListener {
                if (player === clip) runCatching {
                    check(audio.mode == AudioManager.MODE_NORMAL)
                    check(audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                    clip.start()
                    if (clip.routedDevice?.matches() == true) clip.setVolume(1f, 1f)
                }.onFailure { failed() }
            }
            clip.setDataSource(file.path)
            clip.prepareAsync()
        }.onFailure { failed() }
    }
}
