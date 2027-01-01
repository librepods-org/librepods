package me.kavishdevar.librepods.presentation.screens.apple

import android.media.*
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun normalizeVoice(input: ShortArray, rate: Int): ShortArray {
    val peak = input.maxOf { abs(it.toInt()) }
    require(peak > 0)
    val gain = 2400f / peak
    return ShortArray((input.size.toLong() * 48000 / rate).toInt()) { i ->
        val pos = i.toDouble() * rate / 48000
        val j = pos.toInt()
        val next = input[minOf(j + 1, input.lastIndex)]
        ((input[j] + (next - input[j]) * (pos - j)) * gain).roundToInt().toShort()
    }
}

internal fun centerBlock(block: Int, samples: ShortArray, voice: ShortArray) {
    for (i in 0 until 960) samples[6 * i + 2] = voice.getOrNull(block * 960 + i) ?: 0
}

internal suspend fun playCenter(audio: AudioManager, address: String, spatialized: Boolean, voice: ShortArray) {
    val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
        .setSpatializationBehavior(if (spatialized) AudioAttributes.SPATIALIZATION_BEHAVIOR_AUTO
            else AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
        .build()
    val format = AudioFormat.Builder().setSampleRate(48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1).build()
    val spatial = audio.spatializer
    check(!audio.isMusicActive && spatial.isEnabled && spatial.isHeadTrackerAvailable)
    if (spatialized) check(spatial.canBeSpatialized(attrs, format))
    fun selected() = audio.getAudioDevicesForAttributes(attrs).singleOrNull()?.let {
        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && it.address.equals(address, true)
    } == true && audio.mode == AudioManager.MODE_NORMAL
    check(selected())
    val track = AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(format).build()
    try {
        track.play()
        val block = ShortArray(960 * 6)
        val start = SystemClock.elapsedRealtime()
        val blocks = 20 + (voice.size + 959) / 960
        repeat(blocks) { index ->
            if (index % 5 == 0) check(selected() && spatial.isHeadTrackerAvailable)
            if (index >= 20) centerBlock(index - 20, block, voice)
            var offset = 0
            while (offset < block.size) {
                check(SystemClock.elapsedRealtime() - start < 18000)
                val n = track.write(block, offset, block.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                check(n >= 0)
                offset += n
                if (offset < block.size) delay(5)
            }
        }
        while (track.playbackHeadPosition < blocks * 960) {
            check(selected() && SystemClock.elapsedRealtime() - start < 18000)
            delay(20)
        }
    } finally {
        track.release()
    }
}
