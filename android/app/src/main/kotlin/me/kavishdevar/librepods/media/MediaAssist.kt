// SPDX-License-Identifier: GPL-3.0-or-later
package me.kavishdevar.librepods.media

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.AudioEffect
import android.os.Handler
import android.os.HandlerThread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class MediaStatus { OFF, WAITING, WRONG_ROUTE, SUSPENDED, ACTIVE, UNAVAILABLE, STORE_FAILED }

internal data class MediaState(
    val curve: MediaCurve = MediaCurve.flat,
    val status: MediaStatus = MediaStatus.OFF,
    val saved: Boolean = false
)

internal object MediaPolicy {
    fun standby(enabled: Boolean, routeMatches: Boolean, interrupted: Boolean, playing: Boolean,
                hasSession: Boolean): MediaStatus? = when {
        !enabled -> MediaStatus.OFF
        !routeMatches -> MediaStatus.WRONG_ROUTE
        interrupted -> MediaStatus.SUSPENDED
        !playing -> MediaStatus.WAITING
        !hasSession -> MediaStatus.UNAVAILABLE
        else -> null
    }
}

/** One service-owned worker serializes storage, route changes and audio effects. */
@SuppressLint("MissingPermission")
internal class MediaAssist(private val context: Context) {
    private val thread = HandlerThread("MediaAssist").apply { start() }
    private val handler = Handler(thread.looper)
    private val audio = requireNotNull(context.getSystemService(AudioManager::class.java))
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private val engine = MediaEngine()
    private val store = CurveStore(context)
    private val profiles = MutableStateFlow<Map<String, MediaState>>(emptyMap())
    val state = profiles.asStateFlow()
    private val sessions = mutableSetOf<Int>()
    private val dirty = mutableSetOf<String>()
    private val check = Runnable { evaluate() }
    private val persist = Runnable { save() }
    @Volatile private var closed = false

    private val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) = evaluate()
    }
    private val outputs = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = evaluate()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }) engine.stop()
            evaluate()
        }
    }
    private val mode = AudioManager.OnModeChangedListener { evaluate() }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
            if (closed || id <= 0) return
            when (intent.action) {
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> sessions.remove(id)
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                    val kind = intent.getIntExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
                    if (kind != AudioEffect.CONTENT_TYPE_MUSIC && kind != AudioEffect.CONTENT_TYPE_MOVIE) return
                    if (sessions.size < 8) sessions.add(id)
                }
                else -> return
            }
            evaluate()
        }
    }

    init {
        audio.registerAudioPlaybackCallback(playback, handler)
        audio.registerAudioDeviceCallback(outputs, handler)
        audio.addOnModeChangedListener({ handler.post(it) }, mode)
        val filter = IntentFilter(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION).apply {
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        context.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED)
    }

    fun devices(addresses: Set<String>) {
        handler.post {
            if (closed) return@post
            save()
            profiles.value = addresses.associateWith { address ->
                profiles.value[address] ?: try {
                    val loaded = store.load(address)
                    MediaState(loaded ?: MediaCurve.flat, saved = loaded != null)
                } catch (_: Exception) {
                    MediaState(status = MediaStatus.STORE_FAILED)
                }
            }
            evaluate()
        }
    }

    private fun save() {
        handler.removeCallbacks(persist)
        for (address in dirty) {
            val current = profiles.value[address] ?: continue
            try {
                store.save(address, current.curve)
            } catch (_: Exception) {
                engine.stop()
                profiles.value += address to current.copy(
                    curve = current.curve.enable(false), status = MediaStatus.STORE_FAILED)
            }
        }
        dirty.clear()
    }

    fun edit(address: String, immediate: Boolean = false, change: (MediaCurve) -> MediaCurve) {
        handler.post {
            val current = profiles.value[address] ?: return@post
            if (closed || current.status == MediaStatus.STORE_FAILED) return@post
            profiles.value += address to current.copy(curve = change(current.curve), saved = true)
            dirty.add(address)
            handler.removeCallbacks(persist)
            handler.removeCallbacks(check)
            if (immediate) {
                save()
                evaluate()
            } else {
                handler.postDelayed(persist, 250)
                handler.postDelayed(check, 45)
            }
        }
    }

    fun delete(address: String) {
        handler.post {
            if (closed || address !in profiles.value) return@post
            dirty.remove(address)
            val next = try {
                store.delete(address)
                MediaState()
            } catch (_: Exception) {
                MediaState(status = MediaStatus.STORE_FAILED)
            }
            profiles.value += address to next
            evaluate()
        }
    }

    // Reject mirrored, speaker and unknown routes. A device name is not an identity.
    private fun route(): String? {
        val output = audio.getAudioDevicesForAttributes(attributes).singleOrNull() ?: return null
        if (!output.isSink || output.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return null
        return profiles.value.keys.singleOrNull { it.equals(output.address, ignoreCase = true) }
            ?: audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .singleOrNull { it.id == output.id && it.type == output.type }?.address
    }

    private fun evaluate() {
        handler.removeCallbacks(check)
        if (closed) return
        val current = profiles.value
        if (current.values.none { it.curve.enabled }) {
            engine.stop()
            profiles.value = current.mapValues { (_, item) ->
                if (item.status == MediaStatus.STORE_FAILED) item else item.copy(status = MediaStatus.OFF)
            }
            return
        }
        var delayMs = 2500L
        try {
            val address = route()
            val interrupted = audio.mode != AudioManager.MODE_NORMAL ||
                audio.activePlaybackConfigurations.any {
                    val usage = it.audioAttributes.usage
                    usage != AudioAttributes.USAGE_MEDIA && usage != AudioAttributes.USAGE_UNKNOWN
                }
            val playing = audio.isMusicActive
            if (playing) delayMs = 750L
            var active = false
            profiles.value = current.mapValues { (key, item) ->
                if (item.status == MediaStatus.STORE_FAILED) return@mapValues item
                val standby = MediaPolicy.standby(item.curve.enabled, key.equals(address, true),
                    interrupted, playing, sessions.isNotEmpty())
                val status = standby ?: engine.process(item.curve, sessions)
                if (status == MediaStatus.ACTIVE) active = true
                item.copy(status = status)
            }
            if (!active) engine.stop()
        } catch (_: Exception) {
            engine.stop()
            profiles.value = current.mapValues { (_, item) ->
                if (item.curve.enabled) item.copy(status = MediaStatus.UNAVAILABLE) else item
            }
        }
        handler.postDelayed(check, delayMs)
    }

    fun close() {
        closed = true
        context.unregisterReceiver(receiver)
        audio.unregisterAudioDeviceCallback(outputs)
        audio.unregisterAudioPlaybackCallback(playback)
        audio.removeOnModeChangedListener(mode)
        handler.post {
            engine.stop()
            save()
            handler.removeCallbacksAndMessages(null)
            thread.quitSafely()
        }
    }
}
