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

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

private const val TAG = "ATTManager"

private const val ATT_PSM = 0x1F

private const val OP_HANDLE_VALUE_NTF = 0x1B.toByte()
private const val OP_HANDLE_VALUE_IND = 0x1D.toByte()
private const val OP_HANDLE_VALUE_CFM = 0x1E.toByte()
private const val LOCAL_MTU = 512
private const val ERR_INVALID_HANDLE = 0x01.toByte()
private const val ERR_REQUEST_NOT_SUPPORTED = 0x06.toByte()
private const val ERR_ATTRIBUTE_NOT_FOUND = 0x0A.toByte()

/** Lets the stack finish tearing down our own channel before the PSM is registered again. */
private const val RELISTEN_DELAY_MS = 300L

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
 * AirPods firmware 9A348 and later (measured on AirPods Pro 3, 9B47) wants to be the side that
 * opens the ATT bearer:
 *
 * - If the host opens a bearer and keeps it, the AirPods end the whole ACL link about 35 s
 *   later, whether or not the bearer is used.
 * - Once the host has opened a bearer and closed it again, the AirPods open one towards the
 *   host 25-40 s later. If the host refuses it, they retry a few times and then end the link.
 * - A bearer opened by the AirPods can stay open indefinitely, and serves our requests like
 *   any other.
 *
 * So our own bearer is only ever opened for the duration of a request, and in between we
 * listen on the ATT PSM and use the bearer the AirPods open.
 */
@SuppressLint("MissingPermission")
class ATTManagerv2 {
    val characteristicList = ConcurrentHashMap<ATTHandles, ByteArray>()

    private val responseQueues = ConcurrentHashMap<Byte, LinkedBlockingQueue<ByteArray>>()
    private val subscriptions = ConcurrentHashMap.newKeySet<ATTCCCDHandles>()

    private class Link(val adapter: BluetoothAdapter, val open: () -> BluetoothSocket)

    /** Serialises ATT transactions and guards the fields below. */
    private val lock = Any()
    private var link: Link? = null
    private var bearer: BluetoothSocket? = null
    private var server: BluetoothServerSocket? = null

    @Volatile
    private var onNotificationReceived: ((handle: Byte, value: ByteArray) -> Unit)? = null

    /**
     * Makes ATT available for the connected AirPods and reads the initial values. [open] must
     * return a new, unconnected socket for the AirPods' ATT PSM.
     */
    fun connected(adapter: BluetoothAdapter, open: () -> BluetoothSocket) {
        synchronized(lock) {
            tearDown()
            link = Link(adapter, open)
        }
        Thread {
            withBearer { ATTHandles.entries.forEach { readCharacteristic(it) } }
        }.apply { name = "ATT-Init"; isDaemon = true; start() }
    }

    fun disconnected() {
        synchronized(lock) {
            link = null
            tearDown()
        }
        characteristicList.clear()
        Log.d(TAG, "ATT disconnected")
    }

    fun setOnNotificationReceived(listener: ((handle: Byte, value: ByteArray) -> Unit)?) {
        onNotificationReceived = listener
    }

    fun enableNotification(handle: ATTCCCDHandles) {
        subscriptions.add(handle)
        writeCharacteristic(handle.value.toByte(), byteArrayOf(0x01))
    }

    fun getCharacteristic(handle: ATTHandles): ByteArray? {
        val storedValue = characteristicList[handle]
        return if (storedValue?.isNotEmpty() != true) {
            readCharacteristic(handle)
        } else storedValue
    }

    fun readCharacteristic(handle: ATTHandles, timeoutMillis: Long = 2000): ByteArray? {
        return withBearer { socket ->
            try {
                val pdu = byteArrayOf(0x0A, handle.value.toByte(), 0x00)
                send(socket, pdu)
                Log.d(TAG, "sending read request: ${pdu.joinToString(" ") { String.format("%02X", it) }}")

                val resp = waitForResponse(0x0B, timeoutMillis) ?: run {
                    Log.e(TAG, "Timeout waiting for Read Response (0x0B) for handle ${handle.value}")
                    return@withBearer null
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
        withBearer { socket ->
            try {
                val pdu = byteArrayOf(0x12, handle, 0x00) + data // 0x00 for LE
                send(socket, pdu)
                Log.d(TAG, "sending write request: ${pdu.joinToString(" ") { String.format("%02X", it) }}")

                val resp = waitForResponse(0x13, timeoutMillis) ?: run {
                    Log.e(TAG, "timeout waiting for response (0x13) for handle ${String.format("%02X", handle)}")
                    return@withBearer
                }

                Log.d(TAG, "write respose: ${resp.joinToString(" ") { String.format("%02X", it) }}")
            } catch (e: Exception) {
                Log.e(TAG, "error writing characteristic: ${e.message}")
            }
        }
    }

    /**
     * Runs [block] on the bearer the AirPods opened or, when there is none, on one of our own
     * that only lives for the duration of [block]. Returns null when ATT is unavailable.
     */
    private fun <T> withBearer(block: (BluetoothSocket) -> T): T? = synchronized(lock) {
        val link = link ?: return null
        bearer?.let { return block(it) }

        // Closing a socket of ours unregisters the PSM, listener included, so the listener has
        // to be set up again afterwards rather than kept across.
        stopListening()
        val own = try {
            link.open().also { it.connect() }
        } catch (e: Exception) {
            Log.e(TAG, "could not open ATT bearer: ${e.message}")
            startListening(link)
            return null
        }
        Log.d(TAG, "opened own ATT bearer")
        bearer = own
        responseQueues.clear()
        Thread { runReaderLoop(own) }.apply { name = "ATT-Reader"; isDaemon = true; start() }
        try {
            block(own)
        } finally {
            bearer = null
            close(own)
            Log.d(TAG, "closed own ATT bearer")
            try {
                Thread.sleep(RELISTEN_DELAY_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (this.link === link) startListening(link)
        }
    }

    /** Callers must hold [lock]. */
    private fun startListening(link: Link) {
        val server = try {
            // BluetoothAdapter#listenUsingInsecureL2capOn(int) is on the hidden API blocklist.
            HiddenApiBypass.invoke(
                BluetoothAdapter::class.java, link.adapter, "listenUsingInsecureL2capOn", ATT_PSM
            ) as BluetoothServerSocket
        } catch (t: Throwable) {
            Log.e(TAG, "cannot listen on the ATT PSM: $t")
            return
        }
        this.server = server
        Thread { acceptLoop(link, server) }.apply { name = "ATT-Accept"; isDaemon = true; start() }
    }

    /** Callers must hold [lock]. */
    private fun stopListening() {
        val server = server ?: return
        this.server = null
        try {
            server.close()
        } catch (e: Exception) {
            Log.w(TAG, "error closing server socket: ${e.message}")
        }
    }

    /** Callers must hold [lock]. */
    private fun tearDown() {
        stopListening()
        bearer?.let { close(it) }
        bearer = null
    }

    private fun acceptLoop(link: Link, server: BluetoothServerSocket) {
        while (true) {
            val peer = try {
                server.accept()
            } catch (e: Exception) {
                return // the server socket was closed
            }
            val adopted = synchronized(lock) {
                if (this.link !== link || this.server !== server) {
                    false
                } else {
                    bearer = peer
                    responseQueues.clear()
                    true
                }
            }
            if (!adopted) {
                close(peer)
                return
            }
            Log.d(TAG, "ATT bearer opened by the AirPods")
            Thread {
                subscriptions.forEach { writeCharacteristic(it.value.toByte(), byteArrayOf(0x01)) }
            }.apply { name = "ATT-Subscribe"; isDaemon = true; start() }

            runReaderLoop(peer)

            synchronized(lock) { if (bearer === peer) bearer = null }
            close(peer)
            Log.d(TAG, "ATT bearer from the AirPods closed")
        }
    }

    private fun close(socket: BluetoothSocket) {
        try {
            socket.close()
        } catch (e: Exception) {
            Log.w(TAG, "error closing socket: ${e.message}")
        }
    }

    private fun send(socket: BluetoothSocket, pdu: ByteArray) {
        val output = socket.outputStream
        synchronized(output) {
            output.write(pdu)
            output.flush()
        }
    }

    /** Returns when [socket] is closed, by either side. */
    private fun runReaderLoop(socket: BluetoothSocket) {
        val buffer = ByteArray(1024)

        while (true) {
            val len = try {
                socket.inputStream.read(buffer)
            } catch (e: Exception) {
                break
            }
            if (len == -1) break
            val data = buffer.copyOfRange(0, len)
            if (data.isEmpty()) continue

            val opcode = data[0]
            Log.d(TAG, "pdu received ${data.joinToString(" ") { String.format("%02X", it) }}")

            val reply = respondToPeer(data)
            if (reply != null) {
                try {
                    send(socket, reply)
                } catch (e: Exception) {
                    Log.w(TAG, "could not reply to peer: ${e.message}")
                }
            }

            if (opcode == OP_HANDLE_VALUE_NTF || opcode == OP_HANDLE_VALUE_IND) {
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
            } else if (reply == null) {
                responseQueues.computeIfAbsent(opcode) { LinkedBlockingQueue() }.offer(data)
            }
        }
        Log.d(TAG, "reader stopped")
    }

    /**
     * ATT is symmetric, so the AirPods may send requests of their own on the bearer. We serve no
     * attributes, but a request that is never answered stalls the peer for the 30 s ATT
     * transaction timeout, so each one gets the appropriate "nothing here" answer.
     *
     * Returns the PDU to send back, or null if [pdu] does not need a reply.
     */
    private fun respondToPeer(pdu: ByteArray): ByteArray? {
        val opcode = pdu[0]
        fun handleAt(offset: Int): Int =
            if (pdu.size >= offset + 2) (pdu[offset].toInt() and 0xFF) or ((pdu[offset + 1].toInt() and 0xFF) shl 8) else 0
        fun error(handle: Int, code: Byte) =
            byteArrayOf(0x01, opcode, (handle and 0xFF).toByte(), (handle shr 8).toByte(), code)

        return when (opcode.toInt() and 0xFF) {
            0x02 -> byteArrayOf(0x03, (LOCAL_MTU and 0xFF).toByte(), (LOCAL_MTU shr 8).toByte()) // Exchange MTU
            0x04, 0x06, 0x08, 0x10 -> error(handleAt(1), ERR_ATTRIBUTE_NOT_FOUND) // discovery
            0x0A, 0x0C, 0x12, 0x16 -> error(handleAt(1), ERR_INVALID_HANDLE) // read / write of a handle
            0x0E, 0x18, 0x20 -> error(0, ERR_REQUEST_NOT_SUPPORTED)
            0x1D -> byteArrayOf(OP_HANDLE_VALUE_CFM) // Handle Value Indication
            else -> null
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
