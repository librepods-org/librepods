package me.kavishdevar.librepods.audio

import android.media.MediaCodec
import android.media.MediaCodec.BufferInfo
import android.media.MediaCodecInfo
import android.media.MediaFormat
import java.nio.ByteBuffer

class EldDecoder(private val onPcm: (ByteArray) -> Unit) : AutoCloseable {
    companion object {
        // The AAC configuration uses 48 kHz, but the AirPods send 480 samples every 7.5 ms.
        const val SAMPLE_RATE = 64_000
        private val ASC = byteArrayOf(0xF8.toByte(), 0xE6.toByte(), 0x30, 0x00)
        private const val TIMEOUT_US = 10_000L
    }

    private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val info = BufferInfo()
    private var presentationTimeUs = 0L

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 1)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectELD)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(ASC))
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    private fun inputBuffer(): Int {
        // A busy codec may need us to release output before it accepts the same unit.
        repeat(50) {
            val index = codec.dequeueInputBuffer(TIMEOUT_US)
            if (index >= 0) return index
            drain(false)
        }
        error("AAC decoder input stalled")
    }

    fun decode(accessUnit: ByteArray) {
        if (accessUnit.isEmpty()) return
        val index = inputBuffer()
        checkNotNull(codec.getInputBuffer(index)).apply {
            clear()
            put(accessUnit)
        }
        codec.queueInputBuffer(index, 0, accessUnit.size, presentationTimeUs, 0)
        presentationTimeUs += 7_500L
        drain(false)
    }

    private fun drain(finishing: Boolean) {
        var retries = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (finishing) TIMEOUT_US else 0L)
            when {
                index >= 0 -> {
                    val pcm = try {
                        if (info.size == 0) null else {
                            val buffer = checkNotNull(codec.getOutputBuffer(index))
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            ByteArray(info.size).also { buffer.get(it) }
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (pcm != null) onPcm(pcm)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!finishing) return
                    check(++retries < 50) { "AAC decoder did not finish" }
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    check(format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1)
                    check(format.getInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
                        == android.media.AudioFormat.ENCODING_PCM_16BIT)
                }
            }
        }
    }

    fun finish() {
        if (presentationTimeUs == 0L) return
        codec.queueInputBuffer(inputBuffer(), 0, 0, presentationTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        drain(true)
    }

    override fun close() {
        codec.release()
    }
}
