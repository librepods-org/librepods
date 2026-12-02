package me.kavishdevar.librepods.services

import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Feeds decoded 48 kHz mono PCM16 into the hi-res mic's injector track without dropping any of it.
 *
 * The track only buffers ~120 ms and the AirPods deliver AUs in bursts, so writing straight into it
 * (non-blocking) threw away ~4 000 samples per recording, which sounded robotic (2026-12-02 19:12).
 * Instead the decoder hands PCM to this queue, and a writer thread does blocking writes at the track's
 * pace. Playback starts once [targetMs] is queued. Blocking writes keep the track itself nearly full, so only
 * our own queue shows clock drift: the playback rate is nudged (at most ±1 %) toward a smoothed queue level of
 * [queueTargetMs], so the AirPods' clock neither drains nor overfills it. (Controlling on queue + track made the
 * target unreachable; the rate sat at +1 % and recordings ran 1 % fast.) Capping the track fill instead stalled
 * the track and dropped recorders back to the phone mic (2026-12-02 20:21).
 */
class HiResInjector(
    private val track: AudioTrack,
    private val sampleRate: Int,
    private val targetMs: Int = 100,
    private val queueTargetMs: Int = 40,
    private val onPlaying: () -> Unit = {},
) {
    private companion object {
        const val TAG = "HiResMic"
        const val GAP_FILL_MS = 150L
        const val MAX_QUEUE_MS = 400
        const val ADJUST_EVERY_MS = 100L
    }

    private val q = LinkedBlockingQueue<ByteArray>()
    private val queuedFrames = AtomicLong()
    private val target = sampleRate.toLong() * targetMs / 1000
    private val queueTarget = sampleRate.toLong() * queueTargetMs / 1000
    @Volatile private var running = true
    @Volatile var playing = false; private set
    @Volatile var rate = sampleRate; private set
    @Volatile var trimmedFrames = 0L; private set
    @Volatile private var written = 0L
    @Volatile private var headBase = 0L
    private val thread = Thread(::loop, "HiResMicOut").apply { start() }

    fun offer(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        q.offer(pcm)
        queuedFrames.addAndGet(pcm.size / 2L)
    }

    /** Frames waiting in the queue plus frames written to the track and not yet played. */
    fun bufferedFrames(): Long = queuedFrames.get() + trackBuffered()

    fun bufferedMs(): Long = bufferedFrames() * 1000 / sampleRate

    fun queuedMs(): Long = queuedFrames.get() * 1000 / sampleRate

    fun stop() {
        running = false
        thread.join(500)
    }

    private fun trackBuffered(): Long =
        if (!playing) written else written - ((track.playbackHeadPosition.toLong() and 0xFFFFFFFFL) - headBase)

    private fun take(timeoutMs: Long): ByteArray? =
        q.poll(timeoutMs, TimeUnit.MILLISECONDS)?.also { queuedFrames.addAndGet(-it.size / 2L) }

    private fun writeAll(b: ByteArray) {
        var off = 0
        while (off < b.size && running) {
            val n = track.write(b, off, b.size - off, AudioTrack.WRITE_BLOCKING)
            if (n <= 0) break
            off += n
            written += n / 2
        }
    }

    private fun loop() {
        val silence = ByteArray(sampleRate / 100 * 2) // 10 ms
        var lastData = SystemClock.elapsedRealtime()
        var lastAdjust = 0L
        var smoothed = queueTarget.toDouble()
        try {
            while (running) {
                if (!playing) {
                    if (queuedFrames.get() < target) { Thread.sleep(5); continue }
                    // Prefill the track (it can't take more than its capacity before play()), then start.
                    val prefill = minOf(target, track.bufferCapacityInFrames / 2L)
                    while (written < prefill) {
                        val b = take(0) ?: break
                        writeAll(b)
                    }
                    headBase = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    track.play()
                    playing = true
                    lastData = SystemClock.elapsedRealtime()
                    onPlaying()
                    continue
                }
                val b = take(10)
                val now = SystemClock.elapsedRealtime()
                if (b != null) {
                    writeAll(b)
                    lastData = now
                } else if (now - lastData >= GAP_FILL_MS) {
                    // Real outage: keep the track (and so the submix input) alive with silence.
                    writeAll(silence)
                }
                // After a long stall the AirPods can deliver a backlog; don't let latency pile up.
                if (queuedFrames.get() > sampleRate.toLong() * MAX_QUEUE_MS / 1000) {
                    while (queuedFrames.get() > queueTarget) {
                        val d = take(0) ?: break
                        trimmedFrames += d.size / 2
                    }
                    Log.w(TAG, "injector queue over ${MAX_QUEUE_MS} ms; trimmed to ${queueTargetMs} ms (total trimmed $trimmedFrames)")
                }
                if (now - lastAdjust >= ADJUST_EVERY_MS) {
                    lastAdjust = now
                    smoothed += 0.05 * (queuedFrames.get() - smoothed)
                    val err = ((smoothed - queueTarget) / queueTarget).coerceIn(-1.0, 1.0)
                    val newRate = (sampleRate * (1 + 0.01 * err)).toInt()
                    if (newRate != rate) {
                        rate = newRate
                        runCatching { track.playbackRate = newRate }
                    }
                }
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            Log.e(TAG, "injector failed", t)
        }
    }
}
