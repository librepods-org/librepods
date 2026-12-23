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

import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import android.util.Log
import me.kavishdevar.librepods.core.devices.Device

enum class ATTHandle(val value: Int) {
    TRANSPARENCY(0x18),
    LOUD_SOUND_REDUCTION(0x1B),
    HEARING_AID(0x2A)
}

class ATTManager(
    private val device: Device<*, *, *>,
    // ATT over classic Bluetooth is only usable with the vendor ID hook.
    private val allowed: () -> Boolean,
) {
    private val macParts = device.macAddress.value.split(":")
    private val TAG = "ATTManager[${macParts[0]}:${macParts[1]}:${macParts[2]}]"
    private val mutex = Mutex()

    suspend fun readCharacteristic(handle: ATTHandle): ByteArray? =
        exchange(byteArrayOf(0x0A, handle.value.toByte(), 0x00), 0x0B)?.let { it.copyOfRange(1, it.size) }

    suspend fun writeCharacteristic(handle: ATTHandle, data: ByteArray): Boolean =
        exchange(byteArrayOf(0x12, handle.value.toByte(), 0x00) + data, 0x13) != null

    // One short-lived connection per request: holding ATT open makes AirPods disconnect.
    private suspend fun exchange(request: ByteArray, expected: Int): ByteArray? {
        if (!allowed()) return null
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                var socket: BluetoothSocket? = null
                // Blocking socket calls ignore cancellation; closing the socket ends them.
                val watchdog = launch {
                    delay(3000)
                    runCatching { socket?.close() }
                }
                try {
                    val open = device.createSocket(ParcelUuid.fromString("00000000-0000-0000-0000-000000000000"), 31)
                    socket = open
                    open.connect()
                    open.outputStream.write(request)
                    open.outputStream.flush()
                    val buffer = ByteArray(1024)
                    var response: ByteArray? = null
                    // Skip notifications that arrive ahead of the reply.
                    for (attempt in 0 until 8) {
                        val read = open.inputStream.read(buffer)
                        if (read <= 0 || buffer[0].toInt() == 0x01) break
                        if (buffer[0].toInt() == expected) {
                            response = buffer.copyOfRange(0, read)
                            break
                        }
                    }
                    response
                } catch (e: Exception) {
                    Log.e(TAG, "ATT request failed: ${e.message}")
                    null
                } finally {
                    watchdog.cancel()
                    runCatching { socket?.close() }
                }
            }
        }
    }
}
