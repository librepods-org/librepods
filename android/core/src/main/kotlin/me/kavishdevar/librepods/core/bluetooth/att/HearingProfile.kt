// SPDX-License-Identifier: GPL-3.0-or-later
package me.kavishdevar.librepods.core.bluetooth.att

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.os.ParcelUuid
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.bluetooth.att.types.parseHearingAidSettingsResponse
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState

/** The known 104-byte layout contains two non-contiguous eight-band arrays. */
internal class HearingProfile private constructor(val bytes: ByteArray, val thresholds: List<Float>) {
    val stored get() = bytes[1].toInt() == 2

    companion object {
        fun decode(bytes: ByteArray): HearingProfile? {
            if (bytes.size != 104 || bytes[0].toInt() != 2 || bytes[3].toInt() != 0 ||
                bytes[1].toInt() !in listOf(0, 2) || bytes[2].toInt() !in listOf(0x60, 0x64)
            ) return null
            val parsed = parseHearingAidSettingsResponse(bytes) ?: return null
            val values = (parsed.leftEQ + parsed.rightEQ).toList()
            if (values.any { !it.isFinite() || it !in -20f..120f }) return null
            return HearingProfile(bytes.copyOf(), values)
        }
    }
}

/** One request at a time on a dedicated, short-lived ATT channel. */
internal class ProfileChannel(
    private val input: InputStream,
    private val output: OutputStream,
    private val connected: () -> Boolean
) {
    suspend fun read(): HearingProfile? {
        val request = byteArrayOf(0x0a, ATTHandle.HEARING_AID.value.toByte(), 0)
        return exchange(request, 0x0b)?.let(HearingProfile::decode)
    }

    suspend fun exchange(request: ByteArray, expected: Int): ByteArray? {
        currentCoroutineContext().ensureActive()
        if (!connected()) return null
        output.write(request)
        output.flush()
        val frame = ByteArray(1024)
        while (connected()) {
            currentCoroutineContext().ensureActive()
            val count = input.read(frame)
            if (count <= 0 || !connected()) return null
            val op = frame[0].toInt() and 0xff
            when {
                op == expected -> return frame.copyOfRange(1, count)
                op == 0x02 && count == 3 -> output.write(byteArrayOf(0x03, 0, 2)) // Exchange MTU
                op == 0x1b -> continue // notification
                op == 0x1d -> output.write(byteArrayOf(0x1e)) // confirm indication
                op in listOf(0x04, 0x06, 0x08, 0x10) && count >= 3 ->
                    output.write(byteArrayOf(1, frame[0], frame[1], frame[2], 0x0a))
                else -> return null // ATT error, truncated or unexpected response
            }
            output.flush()
        }
        return null
    }
}

// Do not race two screens, queue a write across a reconnect or enable background polling.
private val profileInUse = Mutex()

@SuppressLint("MissingPermission")
internal suspend fun <T> AppleDevice.withHearingProfile(
    block: suspend ProfileChannel.() -> T?
): T? {
    if (!profileInUse.tryLock()) return null
    val session = connectionNumber.value
    fun connected() = connectionNumber.value == session &&
        connectionState.value == ConnectionState.CONNECTED
    try {
        return withTimeoutOrNull(12_000L) {
            withContext(Dispatchers.IO) {
                if (!connected() || bluetoothDevice.bondState != BluetoothDevice.BOND_BONDED)
                    return@withContext null
                val socket = createSocket(ParcelUuid.fromString("00000000-0000-0000-0000-000000000000"), 31)
                coroutineScope {
                    // Closing the socket unblocks connect/read even if the peer never replies.
                    val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                        try { awaitCancellation() } finally {
                            try { socket.close() } catch (_: IOException) {}
                        }
                    }
                    try {
                        socket.connect()
                        val channel = ProfileChannel(socket.inputStream, socket.outputStream, ::connected)
                        channel.block().takeIf { connected() }
                    } finally {
                        closer.cancel()
                    }
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Socket creation also uses platform-dependent Bluetooth constructors.
        return null
    } finally {
        profileInUse.unlock()
    }
}

suspend fun AppleDevice.readHearingThresholds(): List<Float>? = withHearingProfile {
    read()?.takeIf { it.stored }?.thresholds
}
