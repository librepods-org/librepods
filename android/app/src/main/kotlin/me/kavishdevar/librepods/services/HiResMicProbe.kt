package me.kavishdevar.librepods.services

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.devices.AppleDevice
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Research prototype (branch research/hires-mic, not for release).
 *
 * 1. Starts the AACP 0x58 mic stream via upstream's AppleDevice.requestMicrophoneStream() and
 *    dumps each AAC-ELD access unit to cacheDir/hires_aus.bin ([u16 LE length][AU] records).
 * 2. Decodes the AAC-ELD access units with MediaCodec and writes PCM to cacheDir/hires.pcm.
 * 3. Optionally injects that PCM into other apps' microphone recordings through a dynamic
 *    AudioPolicy (AudioMix with ROUTE_FLAG_LOOP_BACK + capture-preset rules,
 *    AudioPolicy.createAudioTrackSource), which needs MODIFY_AUDIO_ROUTING.
 */
class HiResMicProbe(private val context: Context) {
    companion object {
        private const val TAG = "HiResMicProbe"
        // AudioSpecificConfig used by linux-rust: AOT 39 (ELD), mono, 480-sample frames.
        private val ELD_ASC = bytes(0xF8, 0xE6, 0x30, 0x00)
        private const val RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET = 2
        private const val ROUTE_FLAG_LOOP_BACK = 2

        private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    }

    private val queue = LinkedBlockingQueue<ByteArray>(1024)
    @Volatile private var running = false
    private var worker: Thread? = null
    private var device: AppleDevice? = null
    private var collectJob: Job? = null
    private var policy: Any? = null
    private var track: AudioTrack? = null
    @Volatile private var gain = 1.0
    @Volatile private var agc: Agc? = null

    @Synchronized
    fun start(device: AppleDevice, inject: Boolean, injectRate: Int, ascRate: Int, gainDb: Double = 0.0, useAgc: Boolean = true) {
        stop()
        gain = Math.pow(10.0, gainDb / 20.0)
        agc = if (useAgc) Agc() else null
        this.device = device
        queue.clear()
        running = true
        collectJob = CoroutineScope(Dispatchers.Default).launch {
            device.microphoneFrames.collect { frame ->
                if (!queue.offer(frame.accessUnit)) Log.w(TAG, "queue full, dropping AU")
            }
        }
        if (inject) {
            track = registerInjector(injectRate)
            val pstn = runCatching {
                AudioManager::class.java.getMethod("isPstnCallAudioInterceptable")
                    .invoke(context.getSystemService(AudioManager::class.java))
            }.getOrElse { "error: $it" }
            Log.i(TAG, "isPstnCallAudioInterceptable=$pstn")
        }
        worker = Thread({ decodeLoop(ascRate) }, "HiResMicProbe").also { it.start() }
        val sent = device.requestMicrophoneStream()
        Log.i(TAG, "START sent=$sent inject=$inject injectRate=$injectRate ascRate=$ascRate gainDb=$gainDb agc=$useAgc")
    }

    @Synchronized
    fun stop() {
        if (!running && policy == null) return
        device?.let {
            it.endMicrophoneStream(resetA2dp = false)
            Log.i(TAG, "STOP sent")
            A2dpStreamRestart.afterMicStop(context, CoroutineScope(Dispatchers.Default))
        }
        collectJob?.cancel()
        collectJob = null
        running = false
        worker?.join(2000)
        worker = null
        unregisterInjector()
        device = null
    }

    private fun decodeLoop(ascRate: Int) {
        val dir = context.cacheDir
        val auOut = BufferedOutputStream(FileOutputStream(File(dir, "hires_aus.bin")))
        val pcmOut = BufferedOutputStream(FileOutputStream(File(dir, "hires.pcm")))
        val agcOut = BufferedOutputStream(FileOutputStream(File(dir, "hires_agc.pcm")))
        val meter = LevelMeter()
        var codec: MediaCodec? = null
        try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, ascRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectELD)
                setByteBuffer("csd-0", ByteBuffer.wrap(ELD_ASC))
                setInteger(MediaFormat.KEY_IS_ADTS, 0)
            }
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            Log.i(TAG, "decoder: ${codec.name}")
            codec.configure(fmt, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var pts = 0L
            var aus = 0; var auBytes = 0L; var pcmBytes = 0L; var dropped = 0
            var lastLog = System.currentTimeMillis()
            val firstSdus = ArrayList<String>()

            fun drain() {
                while (true) {
                    val o = codec.dequeueOutputBuffer(info, 0)
                    when {
                        o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                            Log.i(TAG, "decoder output format: ${codec.outputFormat}")
                        o >= 0 -> {
                            val buf = codec.getOutputBuffer(o)!!
                            val pcm = ByteArray(info.size)
                            buf.position(info.offset); buf.get(pcm)
                            codec.releaseOutputBuffer(o, false)
                            pcmOut.write(pcm)
                            pcmBytes += pcm.size
                            meter.add(pcm)
                            val a = agc
                            val out = pcm.copyOf()
                            if (a != null) {
                                a.process(out)
                                agcOut.write(out)
                            } else if (gain != 1.0) {
                                val g = gain
                                for (k in 0 until out.size / 2) {
                                    val v = ((out[2 * k].toInt() and 0xFF) or (out[2 * k + 1].toInt() shl 8)) * g
                                    val c = v.coerceIn(-32768.0, 32767.0).toInt()
                                    out[2 * k] = c.toByte(); out[2 * k + 1] = (c shr 8).toByte()
                                }
                            }
                            track?.write(out, 0, out.size, AudioTrack.WRITE_NON_BLOCKING)
                        }
                        else -> return
                    }
                }
            }

            while (running) {
                val au = queue.poll(200, TimeUnit.MILLISECONDS)
                if (au != null) {
                    if (firstSdus.size < 3) firstSdus += au.take(32).joinToString(" ") { "%02X".format(it) }
                    auOut.write(au.size and 0xFF); auOut.write(au.size shr 8); auOut.write(au)
                    val i = codec.dequeueInputBuffer(20_000)
                    if (i >= 0) {
                        codec.getInputBuffer(i)!!.apply { clear(); put(au) }
                        codec.queueInputBuffer(i, 0, au.size, pts, 0)
                        pts += 7_500
                        aus++; auBytes += au.size
                    } else dropped++
                }
                drain()
                val now = System.currentTimeMillis()
                if (now - lastLog >= 1000) {
                    if (firstSdus.isNotEmpty()) { firstSdus.forEach { Log.i(TAG, "AU head: $it") }; firstSdus.clear(); firstSdus += "" }
                    Log.i(TAG, "stats: aus=$aus auBytes=$auBytes pcmBytes=$pcmBytes droppedAUs=$dropped")
                    Log.i(TAG, "level: ${meter.report()} agcGain=${agc?.let { "%.1f dB".format(it.gainDb) } ?: "off"}")
                    lastLog = now
                }
            }
            Log.i(TAG, "final: aus=$aus auBytes=$auBytes pcmBytes=$pcmBytes droppedAUs=$dropped")
        } catch (t: Throwable) {
            Log.e(TAG, "decode loop failed", t)
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { auOut.close(); pcmOut.close(); agcOut.close() }
        }
    }

    private fun registerInjector(rate: Int): AudioTrack? {
        try {
            val am = context.getSystemService(AudioManager::class.java)
            val ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
            val mixCls = Class.forName("android.media.audiopolicy.AudioMix")
            val mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
            val policyCls = Class.forName("android.media.audiopolicy.AudioPolicy")
            val policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
            val setCapturePreset = AudioAttributes.Builder::class.java.getMethod("setCapturePreset", Int::class.javaPrimitiveType)

            val rb = ruleBuilderCls.getConstructor().newInstance()
            val addMixRule = ruleBuilderCls.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
            for (preset in intArrayOf(
                MediaRecorder.AudioSource.DEFAULT, MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.UNPROCESSED
            )) {
                val ab = AudioAttributes.Builder()
                setCapturePreset.invoke(ab, preset)
                addMixRule.invoke(rb, RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET, ab.build())
            }
            val rule = ruleBuilderCls.getMethod("build").invoke(rb)

            val format = AudioFormat.Builder()
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            val mb = mixBuilderCls.getConstructor(ruleCls).newInstance(rule)
            mixBuilderCls.getMethod("setFormat", AudioFormat::class.java).invoke(mb, format)
            mixBuilderCls.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mb, ROUTE_FLAG_LOOP_BACK)
            val mix = mixBuilderCls.getMethod("build").invoke(mb)

            val pb = policyBuilderCls.getConstructor(Context::class.java).newInstance(context)
            policyBuilderCls.getMethod("addMix", mixCls).invoke(pb, mix)
            val p = policyBuilderCls.getMethod("build").invoke(pb)
            val res = AudioManager::class.java.getMethod("registerAudioPolicy", policyCls).invoke(am, p) as Int
            Log.i(TAG, "registerAudioPolicy result=$res (0 = SUCCESS)")
            if (res != 0) return null
            policy = p
            val t = policyCls.getMethod("createAudioTrackSource", mixCls).invoke(p, mix) as AudioTrack?
            Log.i(TAG, "createAudioTrackSource -> $t state=${t?.state} rate=${t?.sampleRate}")
            t?.play()
            return t
        } catch (t: Throwable) {
            Log.e(TAG, "registerInjector failed", t)
            return null
        }
    }

    private fun unregisterInjector() {
        runCatching { track?.stop(); track?.release() }
        track = null
        val p = policy ?: return
        runCatching {
            val am = context.getSystemService(AudioManager::class.java)
            AudioManager::class.java.getMethod("unregisterAudioPolicy", Class.forName("android.media.audiopolicy.AudioPolicy"))
                .invoke(am, p)
            Log.i(TAG, "audio policy unregistered")
        }.onFailure { Log.e(TAG, "unregister failed", it) }
        policy = null
    }

    /**
     * Injects a 1 kHz tone for [seconds] and, meanwhile, records 2 s from the MIC source to
     * check whether a recorder receives the injected audio instead of the real microphone.
     */
    @SuppressLint("MissingPermission")
    fun injectToneSelfTest(seconds: Int = 6, rate: Int = 48_000) {
        Thread({
            val t = registerInjector(rate) ?: return@Thread
            val writer = Thread {
                val frame = ShortArray(rate / 100)
                var phase = 0.0
                val step = 2 * PI * 1000.0 / rate
                val end = System.currentTimeMillis() + seconds * 1000L
                while (System.currentTimeMillis() < end) {
                    for (i in frame.indices) { frame[i] = (sin(phase) * 12000).toInt().toShort(); phase += step }
                    t.write(frame, 0, frame.size)
                }
            }.also { it.start() }
            try {
                Thread.sleep(1000)
                val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4)
                Log.i(TAG, "self-test recorder state=${rec.state} routed=${rec.routedDevice?.type}")
                rec.startRecording()
                val samples = ShortArray(rate * 2)
                var n = 0
                while (n < samples.size) { val r = rec.read(samples, n, samples.size - n); if (r <= 0) break; n += r }
                Log.i(TAG, "self-test recorder routedDevice type=${rec.routedDevice?.type} name=${rec.routedDevice?.productName} addr=${rec.routedDevice?.address}")
                rec.stop(); rec.release()
                // Goertzel at 1 kHz vs total energy
                val w = 2 * PI * 1000.0 / rate
                val c = 2 * cos(w)
                var s1 = 0.0; var s2 = 0.0; var total = 0.0
                for (i in 0 until n) { val x = samples[i].toDouble(); val s0 = x + c * s1 - s2; s2 = s1; s1 = s0; total += x * x }
                val tone = s1 * s1 + s2 * s2 - c * s1 * s2
                val ratio = if (total > 0) tone / (total * n / 2.0) else 0.0
                val rms = if (n > 0) sqrt(total / n) else 0.0
                Log.i(TAG, "self-test: samples=$n rms=${"%.1f".format(rms)} 1kHzEnergyShare=${"%.3f".format(ratio)} (≈1.0 = recorder got the injected tone)")
            } catch (e: Throwable) {
                Log.e(TAG, "self-test failed", e)
            } finally {
                writer.join()
                unregisterInjector()
            }
        }, "HiResToneTest").start()
    }
}

/** Per-second input level: RMS and peak in dBFS of the raw decoded stream. */
internal class LevelMeter {
    private var sum = 0.0
    private var n = 0L
    private var peak = 0
    fun add(pcm: ByteArray) {
        for (k in 0 until pcm.size / 2) {
            val v = (pcm[2 * k].toInt() and 0xFF) or (pcm[2 * k + 1].toInt() shl 8)
            sum += v.toDouble() * v; n++
            val a = kotlin.math.abs(v); if (a > peak) peak = a
        }
    }
    fun report(): String {
        val rms = if (n > 0) 10 * kotlin.math.log10(sum / n / (32768.0 * 32768.0) + 1e-12) else -120.0
        val pk = 20 * kotlin.math.log10(peak / 32768.0 + 1e-9)
        sum = 0.0; n = 0; peak = 0
        return "inRms=${"%.1f".format(rms)} inPeak=${"%.1f".format(pk)} dBFS"
    }
}

/**
 * Block AGC for the hi-res mic (one block = one decoded AU, 480 samples / 7.5 ms).
 * Speech arrives at ~-44 dBFS (95th pct of 20 ms RMS), so it needs ~+20-30 dB.
 * Envelope: fast attack, slow release. Gain falls fast and rises slowly, holds while the
 * input is below the gate (no pumping up of the noise floor), ramps linearly within a block,
 * and a soft knee above -2 dBFS keeps peaks from clipping.
 */
internal class Agc {
    companion object {
        const val TARGET_DB = -24.0
        const val MAX_GAIN_DB = 30.0
        const val GATE_DB = -62.0
        const val KNEE = 0.8
    }
    var gainDb = 18.0
        private set
    private var envDb = -90.0

    fun process(pcm: ByteArray) {
        val n = pcm.size / 2
        if (n == 0) return
        var sum = 0.0
        for (k in 0 until n) {
            val v = (pcm[2 * k].toInt() and 0xFF) or (pcm[2 * k + 1].toInt() shl 8)
            sum += v.toDouble() * v
        }
        val rmsDb = 10 * kotlin.math.log10(sum / n / (32768.0 * 32768.0) + 1e-12)
        envDb += (rmsDb - envDb) * (if (rmsDb > envDb) 0.3 else 0.02)
        val desired = if (envDb < GATE_DB) gainDb else (TARGET_DB - envDb).coerceIn(0.0, MAX_GAIN_DB)
        val newGain = gainDb + (desired - gainDb) * (if (desired < gainDb) 0.5 else 0.05)
        val g0 = Math.pow(10.0, gainDb / 20.0)
        val g1 = Math.pow(10.0, newGain / 20.0)
        for (k in 0 until n) {
            val v = (pcm[2 * k].toInt() and 0xFF) or (pcm[2 * k + 1].toInt() shl 8)
            val g = g0 + (g1 - g0) * k / n
            var y = v / 32768.0 * g
            val ay = kotlin.math.abs(y)
            if (ay > KNEE) y = kotlin.math.sign(y) * (KNEE + (1 - KNEE) * kotlin.math.tanh((ay - KNEE) / (1 - KNEE)))
            val c = (y * 32767.0).toInt().coerceIn(-32768, 32767)
            pcm[2 * k] = c.toByte(); pcm[2 * k + 1] = (c shr 8).toByte()
        }
        gainDb = newGain
    }
}
