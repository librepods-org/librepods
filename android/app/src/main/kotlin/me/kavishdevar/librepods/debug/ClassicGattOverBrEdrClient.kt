package me.kavishdevar.librepods.debug

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import me.kavishdevar.librepods.core.bluetooth.createBluetoothSocket
import java.util.UUID

/**
 * Small diagnostic ATT client for GATT-over-BR/EDR.
 *
 * ATT is carried on the fixed BR/EDR L2CAP PSM 0x001F. This is deliberately
 * separate from AACP (0x1001) and from the legacy case-sound channel (0x100D).
 * The client only discovers the database; it never writes the pairing control
 * point or sends an unauthenticated sound command.
 */
class ClassicGattOverBrEdrClient(
    private val adapter: BluetoothAdapter,
    private val device: BluetoothDevice,
    private val report: (String) -> Unit
) {
    companion object {
        const val ATT_PSM = 0x001F
        private val ATT_UUID = ParcelUuid.fromString("00000000-0000-0000-0000-000000000000")
        private val FD44 = UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb")
        private val FD44_CHARS = setOf(
            UUID.fromString("4f860001-943b-49ef-bed4-2f730304427a"),
            UUID.fromString("4f860002-943b-49ef-bed4-2f730304427a"),
            UUID.fromString("4f860003-943b-49ef-bed4-2f730304427a"),
            UUID.fromString("4f860004-943b-49ef-bed4-2f730304427a"),
            UUID.fromString("4f860005-943b-49ef-bed4-2f730304427a")
        )
        private const val READ_BY_GROUP_TYPE_REQ = 0x10
        private const val READ_BY_GROUP_TYPE_RSP = 0x11
        private const val READ_BY_TYPE_REQ = 0x08
        private const val READ_BY_TYPE_RSP = 0x09
        private const val ERROR_RSP = 0x01
        private const val PRIMARY_SERVICE = 0x2800
        private const val CHARACTERISTIC = 0x2803
    }

    private data class Service(val start: Int, val end: Int, val uuid: UUID)
    private data class Characteristic(val declaration: Int, val value: Int, val uuid: UUID)

    @SuppressLint("MissingPermission")
    fun discover(): String {
        var socket: BluetoothSocket? = null
        return try {
            report("Classic GATT: opening L2CAP PSM 0x001F")
            socket = createBluetoothSocket(adapter, device, ATT_UUID, ATT_PSM)
            socket.connect()

            val services = discoverServices(socket)
            report("Classic GATT: ${services.size} primary services discovered")
            services.forEach { report("service 0x${it.start.toString(16)}..0x${it.end.toString(16)} ${it.uuid}") }

            val chars = discoverCharacteristics(socket)
            var fd44Found = false
            chars.forEach { characteristic ->
                val owner = services.lastOrNull { it.start <= characteristic.declaration }
                if (owner?.uuid == FD44 || characteristic.uuid in FD44_CHARS) {
                    fd44Found = true
                    report(
                        "FD44 char ${characteristic.uuid} value=0x${characteristic.value.toString(16)} " +
                            "decl=0x${characteristic.declaration.toString(16)}"
                    )
                }
            }
            if (fd44Found) {
                "Classic GATT ready: FD44 discovered; sound still requires fresh Char1 attestation"
            } else {
                "Classic GATT connected, but FD44 was not found"
            }
        } catch (t: Throwable) {
            val message = "Classic GATT failed: ${t.javaClass.simpleName}: ${t.message ?: "unknown"}"
            report(message)
            message
        } finally {
            runCatching { socket?.close() }
            report("Classic GATT: PSM 0x001F closed")
        }
    }

    private fun discoverServices(socket: BluetoothSocket): List<Service> {
        val result = mutableListOf<Service>()
        var start = 1
        while (start != 0) {
            val response = exchange(socket, byteArrayOf(
                READ_BY_GROUP_TYPE_REQ.toByte(),
                start.toByte(), (start shr 8).toByte(),
                0xFF.toByte(), 0xFF.toByte(),
                PRIMARY_SERVICE.toByte(), (PRIMARY_SERVICE shr 8).toByte()
            ))
            if (response.isEmpty() || (response[0].toInt() and 0xFF) != READ_BY_GROUP_TYPE_RSP) {
                if (response.firstOrNull()?.toInt()?.and(0xFF) == ERROR_RSP) break
                throw IllegalStateException("unexpected service discovery response")
            }
            val recordLength = response[1].toInt() and 0xFF
            var offset = 2
            var lastEnd = 0
            while (offset + recordLength <= response.size) {
                val recordStart = u16(response, offset)
                val recordEnd = u16(response, offset + 2)
                val uuid = uuidFrom(response, offset + 4, recordLength - 4)
                result += Service(recordStart, recordEnd, uuid)
                lastEnd = recordEnd
                offset += recordLength
            }
            if (lastEnd >= 0xFFFF || lastEnd == 0) break
            start = lastEnd + 1
        }
        return result
    }

    private fun discoverCharacteristics(socket: BluetoothSocket): List<Characteristic> {
        val result = mutableListOf<Characteristic>()
        var start = 1
        while (start != 0) {
            val response = exchange(socket, byteArrayOf(
                READ_BY_TYPE_REQ.toByte(),
                start.toByte(), (start shr 8).toByte(),
                0xFF.toByte(), 0xFF.toByte(),
                CHARACTERISTIC.toByte(), (CHARACTERISTIC shr 8).toByte()
            ))
            if (response.isEmpty() || (response[0].toInt() and 0xFF) != READ_BY_TYPE_RSP) {
                if (response.firstOrNull()?.toInt()?.and(0xFF) == ERROR_RSP) break
                throw IllegalStateException("unexpected characteristic discovery response")
            }
            val recordLength = response[1].toInt() and 0xFF
            var offset = 2
            var lastDeclaration = 0
            while (offset + recordLength <= response.size) {
                val declaration = u16(response, offset)
                val valueHandle = u16(response, offset + 3)
                val uuid = uuidFrom(response, offset + 5, recordLength - 5)
                result += Characteristic(declaration, valueHandle, uuid)
                lastDeclaration = declaration
                offset += recordLength
            }
            if (lastDeclaration >= 0xFFFF || lastDeclaration == 0) break
            start = lastDeclaration + 1
        }
        return result
    }

    private fun exchange(socket: BluetoothSocket, request: ByteArray): ByteArray {
        socket.outputStream.write(request)
        socket.outputStream.flush()
        val buffer = ByteArray(517)
        val count = socket.inputStream.read(buffer)
        if (count <= 0) throw IllegalStateException("empty ATT response")
        return buffer.copyOf(count)
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun uuidFrom(bytes: ByteArray, offset: Int, length: Int): UUID {
        if (length == 2) {
            val short = u16(bytes, offset).toString(16).padStart(4, '0')
            return UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
        }
        if (length != 16) throw IllegalStateException("unsupported ATT UUID length=$length")
        val value = bytes.copyOfRange(offset, offset + length).reversedArray()
        val hex = value.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return UUID.fromString(
            "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
                "${hex.substring(16, 20)}-${hex.substring(20)}"
        )
    }
}
