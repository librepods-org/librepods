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

package me.kavishdevar.librepods.core.bluetooth.att

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.devices.Device
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

enum class ATTHandle(val value: Int) {
    TRANSPARENCY(0x18),
    LOUD_SOUND_REDUCTION(0x1B),
    HEARING_AID(0x2A)
}

private const val ATT_PSM = 0x1F

private const val OP_ERROR_RSP: Byte = 0x01
private const val OP_READ_REQ: Byte = 0x0A
private const val OP_READ_RSP: Byte = 0x0B
private const val OP_WRITE_REQ: Byte = 0x12
private const val OP_WRITE_RSP: Byte = 0x13
private const val OP_HANDLE_VALUE_NTF: Byte = 0x1B
private const val OP_HANDLE_VALUE_IND: Byte = 0x1D
private const val OP_HANDLE_VALUE_CFM: Byte = 0x1E

private const val LOCAL_MTU = 512
private const val ERR_INVALID_HANDLE: Byte = 0x01
private const val ERR_REQUEST_NOT_SUPPORTED: Byte = 0x06
private const val ERR_ATTRIBUTE_NOT_FOUND: Byte = 0x0A

private const val RESPONSE_TIMEOUT_MS = 2000L

/** Lets the stack finish tearing down our own channel before the PSM is registered again. */
private const val RELISTEN_DELAY_MS = 300L

/**
 * ATT client for the AirPods' GATT database over BR/EDR (PSM 0x1F).
 *
 * AirPods firmware 9A348 and later (measured on AirPods Pro 3, 9B47) wants to be the side that
 * opens the ATT bearer (librepods-org/librepods#782):
 *
 * - If the host opens a bearer and keeps it, the AirPods end the whole ACL link about 35 s
 *   later, whether or not the bearer is used.
 * - Once the host has opened a bearer and closed it again, the AirPods open one towards the
 *   host 25-40 s later. If the host refuses it ("PSM not supported"), they retry a few times
 *   and then end the link (HCI reason 0x13).
 * - A bearer opened by the AirPods can stay open indefinitely, and serves our requests like
 *   any other.
 *
 * So our own bearer is only ever opened for the duration of a request, and in between we listen
 * on the ATT PSM and use the bearer the AirPods open. Nothing happens until [start] is called.
 */
@SuppressLint("MissingPermission")
class ATTManager(
    private val device: Device<*, *, *>
) {
    private val macParts = device.macAddress.value.split(":")
    private val TAG = "ATTManager[${macParts[0]}:${macParts[1]}:${macParts[2]}]"

    private val responseQueues = ConcurrentHashMap<Byte, LinkedBlockingQueue<ByteArray>>()

    /** Serialises ATT transactions and guards the fields below. */
    private val lock = Any()

    /** Bumped by [start] and [stop] so threads of an earlier session can tell they are stale. */
    private var session = 0
    private var started = false
    private var bearer: BluetoothSocket? = null
    private var server: BluetoothServerSocket? = null

    /** Makes ATT available for the connected device. Requires the Apple vendor ID hook. */
    fun start() = synchronized(lock) {
        tearDown()
        session++
        started = true
        Log.d(TAG, "ATT started")
    }

    fun stop() = synchronized(lock) {
        session++
        started = false
        tearDown()
        Log.d(TAG, "ATT stopped")
    }

    suspend fun readCharacteristic(handle: ATTHandle): ByteArray? = withContext(Dispatchers.IO) {
        transact(byteArrayOf(OP_READ_REQ, handle.value.toByte(), 0x00), OP_READ_RSP)
            ?.let { it.copyOfRange(1, it.size) }
    }

    suspend fun writeCharacteristic(handle: ATTHandle, data: ByteArray): Boolean = withContext(Dispatchers.IO) {
        transact(byteArrayOf(OP_WRITE_REQ, handle.value.toByte(), 0x00) + data, OP_WRITE_RSP) != null
    }

    private fun transact(pdu: ByteArray, responseOpcode: Byte): ByteArray? = withBearer { socket ->
        try {
            responseQueues.remove(responseOpcode)
            responseQueues.remove(OP_ERROR_RSP)
            send(socket, pdu)
            Log.d(TAG, "sent ${pdu.toHexString()}")
            val response = waitForResponse(responseOpcode)
            if (response == null) Log.w(TAG, "no response (0x${"%02X".format(responseOpcode)}) to ${pdu.toHexString()}")
            response
        } catch (e: Exception) {
            Log.e(TAG, "ATT request failed: ${e.message}")
            null
        }
    }

    /**
     * Runs [block] on the bearer the AirPods opened or, when there is none, on one of our own that
     * only lives for the duration of [block]. Returns null when ATT is unavailable.
     */
    private fun <T> withBearer(block: (BluetoothSocket) -> T?): T? = synchronized(lock) {
        if (!started) return null
        bearer?.let { return block(it) }

        // Closing a socket of ours unregisters the PSM, listener included, so the listener has
        // to be set up again afterwards rather than kept across.
        stopListening()
        val session = session
        val own = try {
            device.createSocket(ParcelUuid.fromString("00000000-0000-0000-0000-000000000000"), ATT_PSM)
                .also { it.connect() }
        } catch (e: Exception) {
            Log.e(TAG, "could not open ATT bearer: ${e.message}")
            startListening(session)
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
            startListening(session)
        }
    }

    /** Callers must hold [lock]. */
    private fun startListening(session: Int) {
        if (!started || this.session != session) return
        val server = try {
            // BluetoothAdapter#listenUsingInsecureL2capOn(int) is on the hidden API blocklist.
            HiddenApiBypass.invoke(
                BluetoothAdapter::class.java, device.bluetoothAdapter, "listenUsingInsecureL2capOn", ATT_PSM
            ) as BluetoothServerSocket
        } catch (t: Throwable) {
            Log.e(TAG, "cannot listen on the ATT PSM: $t")
            return
        }
        this.server = server
        Thread { acceptLoop(session, server) }.apply { name = "ATT-Accept"; isDaemon = true; start() }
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
        responseQueues.clear()
    }

    private fun acceptLoop(session: Int, server: BluetoothServerSocket) {
        while (true) {
            val peer = try {
                server.accept()
            } catch (_: Exception) {
                return // the server socket was closed
            }
            val adopted = synchronized(lock) {
                if (this.session != session || this.server !== server) {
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
            } catch (_: Exception) {
                break
            }
            if (len == -1) break
            if (len == 0) continue
            val data = buffer.copyOfRange(0, len)
            val opcode = data[0]
            Log.d(TAG, "received ${data.toHexString()}")

            val reply = respondToPeer(data)
            if (reply != null) {
                try {
                    send(socket, reply)
                } catch (e: Exception) {
                    Log.w(TAG, "could not reply to peer: ${e.message}")
                }
            } else if (opcode != OP_HANDLE_VALUE_NTF) {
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
     * Returns the PDU to send back, or null if [pdu] is not a request.
     */
    private fun respondToPeer(pdu: ByteArray): ByteArray? {
        val opcode = pdu[0]
        fun handleAt(offset: Int): Int =
            if (pdu.size >= offset + 2) (pdu[offset].toInt() and 0xFF) or ((pdu[offset + 1].toInt() and 0xFF) shl 8) else 0
        fun error(handle: Int, code: Byte) =
            byteArrayOf(OP_ERROR_RSP, opcode, (handle and 0xFF).toByte(), (handle shr 8).toByte(), code)

        return when (opcode.toInt() and 0xFF) {
            0x02 -> byteArrayOf(0x03, (LOCAL_MTU and 0xFF).toByte(), (LOCAL_MTU shr 8).toByte()) // Exchange MTU
            0x04, 0x06, 0x08, 0x10 -> error(handleAt(1), ERR_ATTRIBUTE_NOT_FOUND) // discovery
            0x0A, 0x0C, 0x12, 0x16 -> error(handleAt(1), ERR_INVALID_HANDLE) // read / write of a handle
            0x0E, 0x18, 0x20 -> error(0, ERR_REQUEST_NOT_SUPPORTED)
            OP_HANDLE_VALUE_IND.toInt() -> byteArrayOf(OP_HANDLE_VALUE_CFM)
            else -> null
        }
    }

    /** Waits for [opcode], or for an error response, which ends the transaction too. */
    private fun waitForResponse(opcode: Byte): ByteArray? {
        val deadline = System.currentTimeMillis() + RESPONSE_TIMEOUT_MS
        val queue = responseQueues.computeIfAbsent(opcode) { LinkedBlockingQueue() }
        val errors = responseQueues.computeIfAbsent(OP_ERROR_RSP) { LinkedBlockingQueue() }
        while (System.currentTimeMillis() < deadline) {
            queue.poll(50, TimeUnit.MILLISECONDS)?.let { return it }
            errors.poll()?.let {
                Log.w(TAG, "error response: ${it.toHexString()}")
                return null
            }
        }
        return null
    }
}
