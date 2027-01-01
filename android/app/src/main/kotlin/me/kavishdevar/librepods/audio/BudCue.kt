package me.kavishdevar.librepods.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.privileged.MediaRoute
import me.kavishdevar.librepods.privileged.PrivilegedClient
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.FinderPolicy
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.ConnectionState

internal class BudCue(private val context: Context, private val device: AppleDevice) {
    private val audio = context.getSystemService(AudioManager::class.java)

    private fun blocked(): Int? {
        val state = device.state.value
        return when {
            device.connectionState.value != ConnectionState.CONNECTED || !state.owns -> R.string.cue_connection
            state.microphoneState.isActive || state.recordingState.isRecording ||
                audio.mode != AudioManager.MODE_NORMAL -> R.string.cue_busy
            !FinderPolicy.canPlay(state.componentState, state.earReportTime, SystemClock.elapsedRealtime()) ->
                R.string.cue_sensors
            else -> null
        }
    }

    private fun stereo() = Settings.System.getInt(context.contentResolver, "master_mono", 0) == 0 &&
        Settings.System.getFloat(context.contentResolver, "master_balance", 0f) == 0f

    suspend fun play(left: Boolean, percent: Int): Int? {
        blocked()?.let { return it }
        if (!stereo()) return R.string.cue_mono
        if (audio.isMusicActive) return R.string.cue_busy
        val media = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        fun output() = audio.getAudioDevicesForAttributes(media).singleOrNull()
        fun target() = output()?.takeIf {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP &&
                it.address.equals(device.macAddress.value, ignoreCase = true)
        }
        target()?.let { return stream(it, media, left, percent) }
        if (output()?.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return R.string.cue_route
        val service = PrivilegedClient.service.value ?: return R.string.cue_inactive
        val session = device.connectionNumber.value
        val route = MediaRoute(context)
        if (!route.switch(service, device, true)) return R.string.cue_inactive
        try {
            val active = withTimeoutOrNull(3000) {
                while (target() == null) delay(50)
                delay(500)
                target()
            } ?: return R.string.cue_inactive
            return stream(active, media, left, percent)
        } finally {
            withContext(NonCancellable) {
                withTimeoutOrNull(800) {
                    while (audio.isMusicActive) delay(50)
                }
                // Reinsertion may have reclaimed the output while the cue stopped.
                val state = device.state.value
                if (FinderPolicy.canReleaseCue(state.componentState, state.owns,
                        session == device.connectionNumber.value) && target() != null) {
                    route.switch(service, device, false)
                }
            }
        }
    }

    private suspend fun stream(target: AudioDeviceInfo, media: AudioAttributes, left: Boolean, percent: Int): Int? {
        blocked()?.let { return it }
        if (audio.isMusicActive) return R.string.cue_busy
        val format = AudioFormat.Builder().setSampleRate(48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        fun selected() = audio.getAudioDevicesForAttributes(media).singleOrNull()?.id == target.id
        val stream = AudioManager.STREAM_MUSIC
        var original: Int? = null
        var level = 0
        val track = AudioTrack.Builder().setAudioFormat(format)
            .setAudioAttributes(media)
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        try {
            if (!track.setPreferredDevice(target)) return R.string.cue_route
            fun routed(): Boolean {
                val output = if (Build.VERSION.SDK_INT >= 36) track.routedDevices.singleOrNull()
                    else track.routedDevice
                return output?.id == target.id && stereo()
            }
            track.play()
            val block = ShortArray(960)
            val deadline = SystemClock.elapsedRealtime() + 13000
            repeat(40 + CueSamples.BLOCKS) { index ->
                blocked()?.let { return it }
                if (index >= 40) {
                    if (!routed()) return R.string.cue_route
                    if (index == 40) {
                        if (!selected()) return R.string.cue_route
                        require(percent == 60 || percent == 80 || percent == 100)
                        if (audio.isVolumeFixed || audio.isStreamMute(stream)) return R.string.cue_volume
                        val before = audio.getStreamVolume(stream)
                        level = audio.getStreamMaxVolume(stream) * percent / 100
                        if (before != level) {
                            original = before
                            audio.setStreamVolume(stream, level, 0)
                        }
                    }
                    if (index % 10 == 0) {
                        if (!selected()) return R.string.cue_route
                        if (audio.getStreamVolume(stream) != level) return R.string.cue_volume
                    }
                    CueSamples.fill(block, left, index - 40)
                }
                // A2DP may still be starting. A short write is backpressure, not a failed route.
                var offset = 0
                while (offset < block.size) {
                    if (SystemClock.elapsedRealtime() >= deadline) return R.string.cue_write
                    val n = track.write(block, offset, block.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    if (n < 0) return R.string.cue_write
                    offset += n
                    if (offset < block.size) {
                        delay(5)
                        blocked()?.let { return it }
                        if (index >= 40 && !routed()) return R.string.cue_route
                    }
                }
                // Keep a small lead without queuing a whole pulse after a sensor change.
                while (index >= 40 && (index + 1) * 480 - track.playbackHeadPosition > 2400) {
                    if (SystemClock.elapsedRealtime() >= deadline) return R.string.cue_write
                    delay(5)
                    blocked()?.let { return it }
                    if (index >= 40 && !routed()) return R.string.cue_route
                }
            }
            while (track.playbackHeadPosition < (40 + CueSamples.BLOCKS) * 480) {
                if (SystemClock.elapsedRealtime() >= deadline) return R.string.cue_write
                delay(10)
                blocked()?.let { return it }
                if (!routed()) return R.string.cue_route
            }
            return null
        } finally {
            try {
                track.pause()
                track.flush()
            } finally {
                track.release()
                // Never write the previous Bluetooth level to a replacement output.
                original?.let { before ->
                    if (selected() && audio.getStreamVolume(stream) == level)
                        audio.setStreamVolume(stream, before, 0)
                }
            }
        }
    }
}
