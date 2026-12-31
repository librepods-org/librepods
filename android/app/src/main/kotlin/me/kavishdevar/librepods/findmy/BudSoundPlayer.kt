/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.findmy

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.services.LibrePodsService
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

enum class BudSoundTarget(val label: String) {
    LEFT("Left AirPod"),
    RIGHT("Right AirPod"),
    BOTH("Both AirPods")
}

data class BudSoundState(
    val activeTarget: BudSoundTarget? = null,
    val isPlaying: Boolean = false,
    val rampProgress: Float = 0f,
    val leftInEar: Boolean = false,
    val rightInEar: Boolean = false,
    val bluetoothAudioConnected: Boolean = false,
    val monoAudioEnabled: Boolean = false,
    val warningMessage: String? = null,
    val statusMessage: String? = null
) {
    fun isTargetBlockedByInEar(target: BudSoundTarget): Boolean = when (target) {
        BudSoundTarget.LEFT -> leftInEar
        BudSoundTarget.RIGHT -> rightInEar
        BudSoundTarget.BOTH -> leftInEar || rightInEar
    }
}

/**
 * Plays a high-visibility synthesized stereo search chime directly to connected AirPods
 * over Bluetooth A2DP with strict hearing-safety guardrails:
 * - Stereo panning per earbud (Left / Right / Both)
 * - Bluetooth audio output verification (never blasts the phone speaker)
 * - Android Accessibility Mono-Audio detection warning
 * - Pre-start AND live in-ear detection auto-stop via AAP component state
 * - Gradual 4-second volume ramp-up with guaranteed original volume restoration
 */
class BudSoundPlayer(context: Context) {

    companion object {
        private const val TAG = "BudSoundPlayer"
        private const val SAMPLE_RATE = 44_100
        private const val CHIRP_PERIOD_MS = 900
        private const val RAMP_DURATION_MS = 2_600L
        private const val RAMP_STEPS = 12
        private const val START_VOLUME_FRACTION = 0.35f
        private const val MAX_VOLUME_FRACTION = 0.85f
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _state = MutableStateFlow(BudSoundState())
    val state: StateFlow<BudSoundState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var monitorJob: Job? = null
    private var playbackJob: Job? = null
    private var rampJob: Job? = null
    private var audioTrack: AudioTrack? = null
    private var focusRequest: AudioFocusRequest? = null

    @Volatile
    private var savedVolume: Int? = null
    @Volatile
    private var savedMute: Boolean = false
    @Volatile
    private var currentTarget: BudSoundTarget? = null

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (_state.value.isPlaying) {
                    Log.i(TAG, "AudioFocus lost ($change) – stopping bud sound and restoring volume")
                    stop(reason = "Playback stopped because another app took audio focus.")
                }
            }
        }
    }

    /** Starts lightweight live monitoring of ear-detection, A2DP output & mono-audio settings. */
    fun startMonitoring() {
        if (monitorJob?.isActive == true) return
        refreshEnvironmentState()
        monitorJob = scope.launch {
            while (isActive) {
                refreshEnvironmentState()
                val playingTarget = currentTarget
                if (playingTarget != null) {
                    val env = _state.value
                    if (env.isTargetBlockedByInEar(playingTarget)) {
                        Log.w(TAG, "In-ear detected while playing $playingTarget – emergency stop!")
                        stop(
                            reason = "Stopped automatically: ${inEarDescription(playingTarget)} detected in ear."
                        )
                    } else if (!env.bluetoothAudioConnected) {
                        Log.w(TAG, "Bluetooth audio disconnected while playing – emergency stop!")
                        stop(
                            reason = "Stopped automatically: AirPods Bluetooth audio disconnected."
                        )
                    }
                }
                delay(200L)
            }
        }
    }

    fun stopMonitoring() {
        stop(reason = null)
        monitorJob?.cancel()
        monitorJob = null
    }

    fun refreshEnvironmentState() {
        val device = activeAppleDevice()
        val components = device?.state?.value?.componentState.orEmpty()
        val leftInEar = components.any {
            it.component == DeviceComponent.LEFT && it.status == ComponentStatus.IN_EAR
        }
        val rightInEar = components.any {
            it.component == DeviceComponent.RIGHT && it.status == ComponentStatus.IN_EAR
        }
        val btAudioConnected = isBluetoothAudioOutputConnected()
        val monoEnabled = isSystemMonoAudioEnabled()

        _state.value = _state.value.copy(
            leftInEar = leftInEar,
            rightInEar = rightInEar,
            bluetoothAudioConnected = btAudioConnected,
            monoAudioEnabled = monoEnabled
        )
    }

    fun toggle(target: BudSoundTarget) {
        if (_state.value.isPlaying && _state.value.activeTarget == target) {
            stop(reason = "Sound stopped.")
        } else {
            play(target)
        }
    }

    fun play(target: BudSoundTarget) {
        refreshEnvironmentState()
        val env = _state.value

        // 1. Mandatory In-Ear Safety Gate
        if (env.isTargetBlockedByInEar(target)) {
            _state.value = env.copy(
                warningMessage = "${inEarDescription(target)} is currently in your ear. " +
                    "Remove it before playing a sound to protect your hearing.",
                statusMessage = null
            )
            return
        }

        // 2. Mandatory Bluetooth Audio Routing Gate (never play on phone speaker)
        if (!env.bluetoothAudioConnected) {
            _state.value = env.copy(
                warningMessage = "AirPods are not connected as Bluetooth audio output. " +
                    "Connect them first so the sound does not play on the phone speaker.",
                statusMessage = null
            )
            return
        }

        // Stop any previous playback first (restoring volume cleanly before capturing baseline)
        if (currentTarget != null || playbackJob?.isActive == true) {
            stopInternal(restoreVolume = true)
        }

        // 3. Mono-Audio advisory for single-bud panning
        val monoWarning = if (env.monoAudioEnabled && target != BudSoundTarget.BOTH) {
            "Android Mono Audio is enabled in Accessibility settings – sound may play in both earbuds."
        } else {
            null
        }

        // 4. Request Audio Focus
        if (!requestAudioFocus()) {
            _state.value = _state.value.copy(
                warningMessage = "Could not obtain audio focus to play search sound.",
                statusMessage = null
            )
            return
        }

        // 5. Capture original STREAM_MUSIC volume & set gentle initial level
        val am = audioManager
        if (am != null) {
            val currentVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val isMuted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.isStreamMute(AudioManager.STREAM_MUSIC)
            } else {
                false
            }
            savedVolume = currentVol
            savedMute = isMuted

            if (isMuted) {
                runCatching {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                }
            }
            val startVol = (maxVol * START_VOLUME_FRACTION).roundToInt().coerceIn(1, maxVol)
            val initialVol = min(currentVol.coerceAtLeast(1), startVol)
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, initialVol, 0) }
        }

        currentTarget = target
        _state.value = _state.value.copy(
            activeTarget = target,
            isPlaying = true,
            rampProgress = 0f,
            warningMessage = monoWarning,
            statusMessage = "Playing on ${target.label} (ramping volume…)"
        )

        // Ensure live ear-detection monitor is running
        startMonitoring()

        // 6. Start PCM synthesizer thread + volume ramp-up coroutine
        startAudioTrackLoop(target)
        startVolumeRamp(target)
    }

    fun stop(reason: String? = null) {
        stopInternal(restoreVolume = true)
        _state.value = _state.value.copy(
            activeTarget = null,
            isPlaying = false,
            rampProgress = 0f,
            statusMessage = reason,
            warningMessage = if (reason != null && reason.startsWith("Stopped automatically")) {
                reason
            } else {
                _state.value.warningMessage
            }
        )
    }

    fun release() {
        stopMonitoring()
        scope.cancel()
    }

    private fun stopInternal(restoreVolume: Boolean) {
        currentTarget = null
        rampJob?.cancel()
        rampJob = null
        playbackJob?.cancel()
        playbackJob = null

        val track = audioTrack
        audioTrack = null
        if (track != null) {
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                    track.stop()
                }
            }
            runCatching { track.release() }
        }

        abandonAudioFocus()

        if (restoreVolume) {
            restoreSavedVolume()
        }
    }

    private fun startVolumeRamp(target: BudSoundTarget) {
        rampJob?.cancel()
        rampJob = scope.launch {
            val am = audioManager ?: return@launch
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val startVol = (maxVol * START_VOLUME_FRACTION).roundToInt().coerceIn(1, maxVol)
            val endVol = (maxVol * MAX_VOLUME_FRACTION).roundToInt().coerceIn(startVol, maxVol)
            val stepDelay = RAMP_DURATION_MS / RAMP_STEPS

            for (step in 1..RAMP_STEPS) {
                delay(stepDelay)
                if (!isActive || currentTarget != target) return@launch
                val fraction = step.toFloat() / RAMP_STEPS.toFloat()
                val desiredVol = (startVol + (endVol - startVol) * fraction)
                    .roundToInt()
                    .coerceIn(1, maxVol)
                runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, desiredVol, 0) }
                _state.value = _state.value.copy(
                    rampProgress = fraction,
                    statusMessage = if (step < RAMP_STEPS) {
                        "Playing on ${target.label} (ramping volume…)"
                    } else {
                        "Playing on ${target.label}"
                    }
                )
            }
        }
    }

    private fun startAudioTrackLoop(target: BudSoundTarget) {
        val pcmChunk = synthesizeSearchChirpPcm(target)
        val minBufBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val bufferSize = maxOf(minBufBytes * 2, SAMPLE_RATE / 2 * 4)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()

        if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track?.release() }
            stopInternal(restoreVolume = true)
            _state.value = _state.value.copy(
                activeTarget = null,
                isPlaying = false,
                warningMessage = "Could not initialize AudioTrack for earbud sound."
            )
            return
        }

        // Prefer routing explicitly to connected Bluetooth A2DP / BLE headset device
        preferredBluetoothOutputDevice()?.let { btOut ->
            runCatching { track.preferredDevice = btOut }
        }

        audioTrack = track
        playbackJob = scope.launch(Dispatchers.IO) {
            try {
                track.play()
                var cycleIndex = 0
                while (isActive && currentTarget == target) {
                    // Apply a soft digital ramp over the first 3 chirp cycles (~2.7s) in addition to stream volume
                    val digitalGain = when (cycleIndex) {
                        0 -> 0.40f
                        1 -> 0.65f
                        2 -> 0.85f
                        else -> 1.0f
                    }
                    val scaled = if (digitalGain < 0.99f) {
                        ShortArray(pcmChunk.size) { i ->
                            (pcmChunk[i] * digitalGain).roundToInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                .toShort()
                        }
                    } else {
                        pcmChunk
                    }
                    var offset = 0
                    val block = 2048
                    while (offset < scaled.size && isActive && currentTarget == target) {
                        val toWrite = min(block, scaled.size - offset)
                        val written = track.write(scaled, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                        if (written < 0) break
                        offset += written
                    }
                    cycleIndex++
                }
            } catch (_: CancellationException) {
                // Normal stop
            } catch (t: Throwable) {
                Log.w(TAG, "AudioTrack write error", t)
            } finally {
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                        track.flush()
                        track.stop()
                    }
                }
                runCatching { track.release() }
                if (audioTrack === track) {
                    audioTrack = null
                }
            }
        }
    }

    /**
     * Synthesizes a 900 ms stereo PCM chirp pattern:
     * two bright rising pings (2.7 kHz -> 3.6 kHz, 120 ms each, 70 ms gap) + harmonic overtone,
     * followed by silence, panned strictly to the selected stereo channel(s).
     */
    private fun synthesizeSearchChirpPcm(target: BudSoundTarget): ShortArray {
        val totalFrames = (SAMPLE_RATE * CHIRP_PERIOD_MS) / 1000
        val out = ShortArray(totalFrames * 2) // interleaved L, R
        val leftGain = if (target == BudSoundTarget.LEFT || target == BudSoundTarget.BOTH) 1.0 else 0.0
        val rightGain = if (target == BudSoundTarget.RIGHT || target == BudSoundTarget.BOTH) 1.0 else 0.0

        val ping1Start = 0
        val ping1Len = (SAMPLE_RATE * 130) / 1000
        val ping2Start = (SAMPLE_RATE * 200) / 1000
        val ping2Len = (SAMPLE_RATE * 160) / 1000

        var phase1 = 0.0
        var phase2 = 0.0

        for (i in 0 until totalFrames) {
            val sample: Double = when {
                i in ping1Start until (ping1Start + ping1Len) -> {
                    val t = (i - ping1Start).toDouble() / ping1Len.toDouble()
                    val freq = 2750.0 + 750.0 * t
                    val env = envelope(t)
                    phase1 += 2.0 * PI * freq / SAMPLE_RATE
                    phase2 += 2.0 * PI * (freq * 1.5) / SAMPLE_RATE
                    env * (0.78 * sin(phase1) + 0.22 * sin(phase2))
                }
                i in ping2Start until (ping2Start + ping2Len) -> {
                    val t = (i - ping2Start).toDouble() / ping2Len.toDouble()
                    val freq = 3150.0 + 850.0 * t
                    val env = envelope(t)
                    phase1 += 2.0 * PI * freq / SAMPLE_RATE
                    phase2 += 2.0 * PI * (freq * 1.25) / SAMPLE_RATE
                    env * (0.80 * sin(phase1) + 0.20 * sin(phase2))
                }
                else -> {
                    phase1 = 0.0
                    phase2 = 0.0
                    0.0
                }
            }

            val pcmL = (sample * leftGain * 29_000.0)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
            val pcmR = (sample * rightGain * 29_000.0)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()

            out[i * 2] = pcmL
            out[i * 2 + 1] = pcmR
        }
        return out
    }

    private fun envelope(t: Double): Double {
        val attack = 0.08
        val release = 0.20
        return when {
            t < attack -> t / attack
            t > 1.0 - release -> ((1.0 - t) / release).coerceAtLeast(0.0)
            else -> 1.0
        }
    }

    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
            focusRequest = req
            am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                focusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            runCatching { am.abandonAudioFocus(focusChangeListener) }
        }
    }

    private fun restoreSavedVolume() {
        val am = audioManager ?: return
        val prevVol = savedVolume ?: return
        savedVolume = null
        val prevMute = savedMute
        savedMute = false
        runCatching {
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, prevVol.coerceIn(0, maxVol), 0)
            if (prevMute) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            }
        }
    }

    private fun preferredBluetoothOutputDevice(): AudioDeviceInfo? {
        val am = audioManager ?: return null
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val activeMac = activeAppleDevice()?.macAddress?.value
        val btTypes = buildSet {
            add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(AudioDeviceInfo.TYPE_BLE_HEADSET)
                add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
            }
        }
        val candidates = outputs.filter { it.type in btTypes }
        if (!activeMac.isNullOrBlank()) {
            candidates.firstOrNull { it.address.equals(activeMac, ignoreCase = true) }?.let {
                return it
            }
        }
        return candidates.firstOrNull()
    }

    private fun isBluetoothAudioOutputConnected(): Boolean {
        return preferredBluetoothOutputDevice() != null
    }

    private fun isSystemMonoAudioEnabled(): Boolean {
        val cr = appContext.contentResolver
        val sysVal = runCatching { Settings.System.getInt(cr, "master_mono", 0) }.getOrDefault(0)
        if (sysVal == 1) return true
        val secVal = runCatching { Settings.Secure.getInt(cr, "master_mono", 0) }.getOrDefault(0)
        return secVal == 1
    }

    private fun activeAppleDevice(): AppleDevice? {
        val list = LibrePodsService.instance?.devices?.value?.values
            ?.filterIsInstance<AppleDevice>()
            ?: return null
        return list.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
            ?: list.firstOrNull()
    }

    private fun inEarDescription(target: BudSoundTarget): String {
        val env = _state.value
        return when (target) {
            BudSoundTarget.LEFT -> "Left AirPod"
            BudSoundTarget.RIGHT -> "Right AirPod"
            BudSoundTarget.BOTH -> when {
                env.leftInEar && env.rightInEar -> "Both AirPods"
                env.leftInEar -> "Left AirPod"
                env.rightInEar -> "Right AirPod"
                else -> "An AirPod"
            }
        }
    }
}
