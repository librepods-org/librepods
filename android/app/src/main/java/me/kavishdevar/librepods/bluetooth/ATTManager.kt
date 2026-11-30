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

package me.kavishdevar.librepods.bluetooth

import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private const val TAG = "ATTManager"

private const val OP_HANDLE_VALUE_NTF = 0x1B.toByte()
private const val OP_HANDLE_VALUE_IND = 0x1D.toByte()
private const val OP_HANDLE_VALUE_CFM = 0x1E.toByte()

/** How long the bearer stays open after the last request, so that a burst of requests shares it. */
private const val IDLE_CLOSE_MS = 3_000L

/** A bearer older than this is replaced before the next request instead of being reused. */
private const val MAX_SESSION_MS = 10_000L

enum class ATTHandles(val value: Int) {
    TRANSPARENCY(0x18),
    LOUD_SOUND_REDUCTION(0x1B),
    HEARING_AID(0x2A)
}

enum class ATTCCCDHandles(val value: Int) {
    TRANSPARENCY(ATTHandles.TRANSPARENCY.value + 1),
    //    LOUD_SOUND_REDUCTION(ATTHandles.LOUD_SOUND_REDUCTION.value + 1), // doesn't work
    HEARING_AID(ATTHandles.HEARING_AID.value + 1)
}

/**
 * ATT client for the AirPods' GATT database over BR/EDR (PSM 0x1F).
 *
 * The bearer is opened on demand and closed again once it has been idle for [IDLE_CLOSE_MS].
 * AirPods firmware 9A348 and later (measured on AirPods Pro 3, 9B47) ends the whole ACL link
 * about 35 s after a host opens this channel and leaves it open. The timer is not reset by
 * traffic on the channel, but closing the channel cancels it. Holding the channel open for the
 * lifetime of the connection is therefore what made the AirPods disconnect every ~35 s.
 *
 * Notifications are only delivered while the bearer happens to be open.
 */
class ATTManagerv2 {
    val characteristicList = ConcurrentHashMap<ATTHandles, ByteArray>()

    private val responseQueues = ConcurrentHashMap<Byte, LinkedBlockingQueue<ByteArray>>()

    private val sessionLock = Any()
    private var openBearer: (() -> BluetoothSocket)? = null
    private var socket: BluetoothSocket? = null
    private var sessionStartedAt = 0L
    private var idleClose: ScheduledFuture<*>? = null
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ATT-Session").apply { isDaemon = true }
    }

    @Volatile
    private var onNotificationReceived: ((handle: Byte, value: ByteArray) -> Unit)? = null

    /**
     * Makes ATT available: [open] must return a new, unconnected socket for the ATT PSM of the
     * connected AirPods. Nothing is opened until the first request.
     */
    fun connected(open: () -> BluetoothSocket) {
        synchronized(sessionLock) {
            closeSession()
            openBearer = open
        }
    }

    fun disconnected() {
        synchronized(sessionLock) {
            openBearer = null
            closeSession()
        }
        characteristicList.clear()
        Log.d(TAG, "ATT disconnected")
    }

    fun setOnNotificationReceived(listener: ((handle: Byte, value: ByteArray) -> Unit)?) {
        onNotificationReceived = listener
    }

    fun enableNotification(handle: ATTCCCDHandles) {
        writeCharacteristic(handle.value.toByte(), byteArrayOf(0x01))
    }

    fun getCharacteristic(handle: ATTHandles): ByteArray? {
        val storedValue = characteristicList[handle]
        return if (storedValue?.isNotEmpty() != true) {
            readCharacteristic(handle)
        } else storedValue
    }

    fun readCharacteristic(handle: ATTHandles, timeoutMillis: Long = 2000): ByteArray? {
        return withSession { socket ->
            try {
                val pdu = byteArrayOf(0x0A, handle.value.toByte(), 0x00)
                send(socket, pdu)
                Log.d(TAG, "sending read request: ${pdu.joinToString(" ") { String.format("%02X", it) }}")

                val resp = waitForResponse(0x0B, timeoutMillis) ?: run {
                    Log.e(TAG, "Timeout waiting for Read Response (0x0B) for handle ${handle.value}")
                    return@withSession null
                }

                Log.d(TAG, "read response: ${resp.joinToString(" ") { String.format("%02X", it) }}")
                val value = resp.copyOfRange(1, resp.size)
                characteristicList[handle] = value
                value
            } catch (e: Exception) {
                Log.e(TAG, "error reading characteristic: ${e.message}")
                null
            }
        }
    }

    fun writeCharacteristic(handle: ATTHandles, data: ByteArray, timeoutMillis: Long = 2000) {
        characteristicList[handle] = data
        writeCharacteristic(handle.value.toByte(), data, timeoutMillis)
    }

    fun writeCharacteristic(handle: Byte, data: ByteArray, timeoutMillis: Long = 2000) {
        withSession { socket ->
            try {
                val pdu = byteArrayOf(0x12, handle, 0x00) + data // 0x00 for LE
                send(socket, pdu)
                Log.d(TAG, "sending write request: ${pdu.joinToString(" ") { String.format("%02X", it) }}")

                val resp = waitForResponse(0x13, timeoutMillis) ?: run {
                    Log.e(TAG, "timeout waiting for response (0x13) for handle ${String.format("%02X", handle)}")
                    return@withSession
                }

                Log.d(TAG, "write respose: ${resp.joinToString(" ") { String.format("%02X", it) }}")
            } catch (e: Exception) {
                Log.e(TAG, "error writing characteristic: ${e.message}")
            }
        }
    }

    /**
     * Runs [block] with an open bearer, opening one if needed, and schedules the bearer to be
     * closed once idle. Requests are serialised, as ATT allows one transaction at a time anyway.
     * Returns null when ATT is unavailable or the bearer could not be opened.
     */
    private fun <T> withSession(block: (BluetoothSocket) -> T): T? = synchronized(sessionLock) {
        val open = openBearer ?: return null
        idleClose?.cancel(false)

        var current = socket
        val expired = SystemClock.elapsedRealtime() - sessionStartedAt > MAX_SESSION_MS
        if (current == null || !current.isConnected || expired) {
            closeSession()
            current = try {
                open().also { it.connect() }
            } catch (e: Exception) {
                Log.e(TAG, "could not open ATT bearer: ${e.message}")
                return null
            }
            socket = current
            sessionStartedAt = SystemClock.elapsedRealtime()
            responseQueues.clear()
            startReader(current)
            Log.d(TAG, "ATT bearer opened")
        }

        try {
            block(current)
        } finally {
            idleClose = scheduler.schedule({
                synchronized(sessionLock) { closeSession() }
            }, IDLE_CLOSE_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** Callers must hold [sessionLock]. */
    private fun closeSession() {
        idleClose?.cancel(false)
        idleClose = null
        val current = socket ?: return
        socket = null
        try {
            current.close()
        } catch (e: Exception) {
            Log.w(TAG, "error closing socket: ${e.message}")
        }
        Log.d(TAG, "ATT bearer closed")
    }

    private fun send(socket: BluetoothSocket, pdu: ByteArray) {
        val output = socket.outputStream
        synchronized(output) {
            output.write(pdu)
            output.flush()
        }
    }

    private fun startReader(socket: BluetoothSocket) {
        Thread {
            try {
                runReaderLoop(socket)
            } catch (t: Throwable) {
                Log.e(TAG, "reader thread crashed: ${t.message}", t)
            } finally {
                Log.d(TAG, "reader thread stopped")
            }
        }.also { it.name = "ATT-Reader"; it.isDaemon = true; it.start() }
    }

    private fun runReaderLoop(socket: BluetoothSocket) {
        val input = socket.inputStream
        val buffer = ByteArray(512)

        while (true) {
            val len = try {
                input.read(buffer)
            } catch (e: Exception) {
                // closing the bearer is how a session normally ends
                Log.d(TAG, "ATT input stream closed: ${e.message}")
                break
            }
            if (len == -1) {
                Log.d(TAG, "ATT input stream ended")
                break
            }
            val data = buffer.copyOfRange(0, len)
            if (data.isEmpty()) continue

            val opcode = data[0]
            Log.d(TAG, "pdu received ${data.joinToString(" ") { String.format("%02X", it) }}")

            if (opcode != OP_HANDLE_VALUE_NTF && opcode != OP_HANDLE_VALUE_IND) {
                responseQueues.computeIfAbsent(opcode) { LinkedBlockingQueue() }.offer(data)
                continue
            }

            if (opcode == OP_HANDLE_VALUE_IND) {
                try {
                    send(socket, byteArrayOf(OP_HANDLE_VALUE_CFM))
                } catch (e: Exception) {
                    Log.w(TAG, "could not confirm indication: ${e.message}")
                }
            }
            if (data.size >= 3) {
                val handle = data[1]
                val value = if (data.size > 3) data.copyOfRange(3, data.size) else ByteArray(0)
                Log.d(TAG, "notification/indication handle=0x${String.format("%02X", handle)} value=${value.toHexString()}")
                try {
                    onNotificationReceived?.invoke(handle, value)
                } catch (t: Throwable) {
                    Log.e(TAG, "onNotificationReceived threw: ${t.message}", t)
                }
            } else {
                Log.w(TAG, "notification PDU too short: ${data.joinToString(" ") { String.format("%02X", it) }}")
            }
        }
    }

    private fun waitForResponse(opcode: Byte, timeoutMillis: Long): ByteArray? {
        val queue = responseQueues.computeIfAbsent(opcode) { LinkedBlockingQueue() }
        return try {
            queue.poll(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}
