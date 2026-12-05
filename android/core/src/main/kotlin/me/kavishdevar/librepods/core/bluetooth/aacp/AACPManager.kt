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

package me.kavishdevar.librepods.core.bluetooth.aacp

import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacketType
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AudioSourcePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.BatteryInfoPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.BudRolePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.ConnectedDevicesPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.ControlCommandPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.CustomEqPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.EarDetectionResponsePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.InformationPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.MagicKeyResponsePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RTBuddyPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RenamePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.StemPressPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorServiceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AppleEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.types.Capability
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CapabilityEntry
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ConnectOpcode
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommand
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.CustomEq
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MagicKeyType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.bluetooth.aacp.types.SensorDataWxBuddyPayload
import me.kavishdevar.librepods.core.bluetooth.aacp.types.SleepState
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.audio.MicrophoneFrame
import me.kavishdevar.librepods.core.data.heartrate.HeartRateSample
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.BatterySource
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.utils.HeadTracking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How long the AirPods may stay silent on a freshly connected channel before it counts as dead. */
private val SILENT_LINK_TIMEOUT = 10.seconds

/** Reconnects for a silent channel within [SILENT_RECONNECT_WINDOW_MS] before giving up. */
private const val MAX_SILENT_RECONNECTS = 2
private const val SILENT_RECONNECT_WINDOW_MS = 5 * 60_000L

class AACPManager(private val device: AppleDevice) {
    private val macParts = device.macAddress.value.split(":")
    private val TAG = "AACPManager[${macParts[0]}:${macParts[1]}:${macParts[2]}]"

    @Volatile
    private var socket: BluetoothSocket? = null
    private val connectionLock = Any()

    // Held for the whole of connect(). Two callers racing through it each opened an L2CAP
    // channel; the AirPods answer only on the first, and connect() then closed that one and
    // kept the second, which stayed open but silent (2026-12-03 10:04).
    private val connectGate = Any()

    /** The socket the AirPods last sent anything on; the silent-link check compares against it. */
    @Volatile
    private var answeredSocket: BluetoothSocket? = null

    /** Reconnects made because the AirPods sent nothing; reset once they answer. */
    @Volatile
    private var silentReconnects = 0

    @Volatile
    private var lastSilentReconnectAt = 0L

    private var readerJob: Job? = null
    private var initJob: Job? = null

    fun isConnected(): Boolean = socket?.isConnected == true

    private val rtBuddyManager = RTBuddyManager(::sendPacket)

    private val sensorFrames = SensorFrames()

    @Volatile
    private var heartRateSession: HeartRateSession? = null

    private fun createHeartRateSession(expected: BluetoothSocket) = HeartRateSession(
        sendSetting = { service, report, value, logType ->
            socket === expected && rtBuddyManager.sendServiceSetting(service, report, value, logType)
        },
        requestAllDescriptors = { socket === expected && rtBuddyManager.requestAllDescriptors() },
        sendRaw = { bytes -> writeRaw(expected, bytes) },
        isCurrent = { socket === expected && expected.isConnected },
        interval = { device.state.value.heartRateInterval },
        onHeartRate = { report ->
            device.updateState {
                it.copy(currentHeartRate = HeartRateSample(bpm = report.bpm, timestamp = Clock.System.now()))
            }
        },
        onState = { state ->
            device.updateState {
                it.copy(
                    hrmState = state,
                    currentHeartRate = if (state == BuddyState.INACTIVE) null else it.currentHeartRate
                )
            }
        },
    )

    /** Writes bytes as-is, for frames such as service connects that have no typed packet yet. */
    private fun writeRaw(expected: BluetoothSocket, bytes: ByteArray): Boolean {
        if (socket !== expected || !expected.isConnected) return false
        return try {
            Log.d(TAG, "Sending raw: ${bytes.joinToString(" ") { "%02X".format(it) }}")
            expected.outputStream.write(bytes)
            expected.outputStream.flush()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error sending raw packet: ${e.message}")
            false
        }
    }

    fun setHeartRateEnabled(enabled: Boolean): Boolean = heartRateSession?.setEnabled(enabled) ?: false

    private suspend fun sendDelayedInitPackets(expected: BluetoothSocket) {
        while (socket === expected && !expected.isConnected) {
            Log.i(TAG, "waiting for connection...")
            delay(500.milliseconds)
        }
        if (socket !== expected || !expected.isConnected) return

        Log.i(TAG, "initializing connection")

        connectService4()
        delay(200.milliseconds)
        if (socket !== expected || !expected.isConnected) return
        sendSourceFeatureCapabilities()
        delay(200.milliseconds)
        if (socket !== expected || !expected.isConnected) return
        sendNotificationRequest()
        delay(200.milliseconds)
        if (socket !== expected || !expected.isConnected) return
        sendCountryCode()
        delay(200.milliseconds)
        if (socket !== expected || !expected.isConnected) return
        sendRequestMagicKeys((MagicKeyType.IRK.value + MagicKeyType.ENC_KEY.value).toByte())
        delay(200.milliseconds)
        if (socket !== expected || !expected.isConnected) return
        heartRateSession?.requestDescriptors()
    }

    fun connect(): Boolean = synchronized(connectGate) { connectLocked() }

    private fun connectLocked(): Boolean {
        if (socket?.isConnected == true) {
            Log.i(TAG, "Already connected")
            return true
        }
        val newSocket = try {
            device.createSocket(ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a"), 4097)
        } catch (e: Exception) {
            Log.e(TAG, "failed to create socket", e)
            return false
        }

        try {
            Log.i(TAG, "connecting...")
            newSocket.connect()
        } catch (e: Exception) {
            Log.e(TAG, "failed to connect", e)
            runCatching { newSocket.close() }
            return false
        }

        if (!newSocket.isConnected) {
            Log.w(TAG, "socket not connected after connect()")
            runCatching { newSocket.close() }
            return false
        }

        Log.i(TAG, "connected!")

        synchronized(connectionLock) {
            // Cancel any jobs and close any socket left over from a previous session.
            initJob?.cancel()
            readerJob?.cancel()
            val previousSocket = socket
            socket = newSocket
            if (previousSocket != null && previousSocket !== newSocket) {
                runCatching { previousSocket.close() }
            }

            sensorFrames.reset()
            heartRateSession?.close()
            heartRateSession = createHeartRateSession(newSocket)

            initJob = CoroutineScope(Dispatchers.IO).launch {
                sendDelayedInitPackets(newSocket)
                delay(3.seconds) // just android stuff ig
                sendDelayedInitPackets(newSocket)
            }

            readerJob = CoroutineScope(Dispatchers.IO).launch {
                Log.i(TAG, "starting to read data...")

                try {
                    while (socket === newSocket && newSocket.isConnected) {
                        // Sensor descriptor announcements are larger than 1 KiB.
                        val buffer = ByteArray(65_535)

                        val bytesRead = try {
                            newSocket.inputStream.read(buffer)
                        } catch (e: IOException) {
                            // A failed read on a Bluetooth socket is terminal. Retrying it spins
                            // this coroutine at 100% CPU and floods the log, because the loop
                            // condition below stays true until *we* close the socket.
                            Log.i(TAG, "read failed, treating as disconnected: ${e.message}")
                            break
                        }

                        if (bytesRead == -1) {
                            // EOF: the peer tore the channel down (e.g. the AirPods were taken
                            // by another device). read() returns -1 immediately and forever from
                            // here on, so the loop must exit rather than log and continue.
                            Log.i(TAG, "socket closed by peer (bytesRead = -1)")
                            break
                        }
                        if (bytesRead > 0) {
                            if (answeredSocket !== newSocket) {
                                answeredSocket = newSocket
                                silentReconnects = 0
                            }
                            val data = buffer.copyOfRange(0, bytesRead)
                            try {
                                processPacket(data)
                            } catch (e: Exception) {
                                // A bad packet should not take the connection down.
                                Log.e(TAG, "Error processing received packet: ${e.message}")
                                e.printStackTrace()
                            }
                        }
                    }
                } finally {
                    Log.i(TAG, "stopped reading data")
                    handleUnexpectedDisconnect(newSocket)
                }
            }

            CoroutineScope(Dispatchers.IO).launch { watchForSilentLink(newSocket) }
        }
        return true
    }

    /**
     * The AirPods answer the handshake within a second. If a channel stays open but they never
     * send anything on it, they are not using it: ear detection, battery and Smart Routing are
     * all dead while the socket still looks connected, and nothing would ever reconnect it.
     * Close it and connect again, a couple of times at most.
     */
    private suspend fun watchForSilentLink(expected: BluetoothSocket) {
        delay(SILENT_LINK_TIMEOUT)
        if (socket !== expected || !expected.isConnected || answeredSocket === expected) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSilentReconnectAt > SILENT_RECONNECT_WINDOW_MS) silentReconnects = 0
        if (silentReconnects >= MAX_SILENT_RECONNECTS) {
            Log.w(TAG, "AirPods sent nothing ${SILENT_LINK_TIMEOUT} after connecting; giving up after $silentReconnects reconnects")
            return
        }
        silentReconnects++
        lastSilentReconnectAt = now
        Log.w(TAG, "AirPods sent nothing ${SILENT_LINK_TIMEOUT} after connecting; reconnecting ($silentReconnects/$MAX_SILENT_RECONNECTS)")
        device.closeAacp()
        delay(1.seconds)
        if (socket != null) return // something else connected meanwhile
        device.connect()
    }

    private fun handleUnexpectedDisconnect(closedSocket: BluetoothSocket) {
        val wasCurrent = synchronized(connectionLock) {
            if (socket !== closedSocket) {
                false
            } else {
                socket = null
                initJob?.cancel()
                initJob = null
                readerJob = null
                heartRateSession?.close()
                heartRateSession = null
                sensorFrames.reset()
                true
            }
        }
        if (wasCurrent) {
            runCatching { closedSocket.close() }
            device.onAacpSocketClosed()
        }
    }

    fun sendRawPacket(data: ByteArray): Boolean {
        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.fromByte(data[4]),
            payload = data.copyOfRange(6, data.size),
            type = AACPPacketType.fromByte(data[0]),
            service = data[2]
        )
        return sendPacket(packet)
    }

    fun sendPacket(packet: AACPPacket): Boolean {
        try {
            Log.d(TAG, "Sending packet: ${packet.rawPacket.joinToString(" ") { "%02X".format(it) }}")

            val socket = this.socket ?: run {
                Log.e(TAG, "Can't send packet: Socket is null")
                return false
            }

            if (socket.isConnected) {
                socket.outputStream?.write(packet.rawPacket)
                socket.outputStream?.flush()

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + packet
                    )
                }

                return true
            } else {
                Log.d(TAG, "Can't send packet: Socket not initialized or connected")
                return false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending packet: ${e.message}")
            return false
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    fun processPacket(packet: ByteArray) {
        // RTBuddy sensor records can span reads; reassemble them before the header check below.
        for (frame in sensorFrames.feed(packet)) handleSensorFrame(frame)
        if (!packet.toHexString().startsWith("04000400")) {
            Log.w(
                TAG, "Received packet does not start with expected header: ${
                    packet.joinToString(" ") {
                        "%02X".format(it)
                    }
                }")
            return
        }
        if (packet.size < 6) {
            Log.w(
                TAG, "Received packet too short: ${packet.joinToString(" ") { "%02X".format(it) }}"
            )
            return
        }
//        Log.d(TAG, "received packet: ${packet.toHexString()}")
        val opcode = packet[4]
        when (MessageOpcode.fromByte(opcode)) {
            MessageOpcode.BUD_ROLE -> {
                val packet = BudRolePacket.parse(packet)

                device.updateState {
                    it.copy(
                        primaryComponent = packet.primary,
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }
            MessageOpcode.CAPABILITIES -> {
                val payload = packet.copyOfRange(6, packet.size)
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.CAPABILITIES,
                    payload = payload
                )

                device.updateState {
                    it.copy(
                        capabilities = parseCapabilitiesResponse(packet.rawPacket),
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }

            MessageOpcode.BATTERY_INFO -> {
                val batteryPacket = BatteryInfoPacket.parse(packet)
                val cacheDisconnectedComponentBattery =
                    device.settings.value.cacheDisconnectedComponentBattery

                device.updateState { state ->
                    val previous = state.battery.associateBy { it.component }

                    val updates = batteryPacket.batteries.associate { battery ->
                        val existing = previous[battery.component]

                        battery.component to if (
                            cacheDisconnectedComponentBattery &&
                            battery.status == BatteryStatus.DISCONNECTED &&
                            existing != null &&
                            battery.source == BatterySource.AACP
                        ) {
                            battery.copy(level = existing.level)
                        } else {
                            battery
                        }
                    }

                    val merged = if (cacheDisconnectedComponentBattery) {
                        (state.battery.filterNot { it.component in updates } + updates.values).toSet()
                    } else {
                        updates.values.toSet()
                    }

                    state.copy(
                        battery = merged,
                        aacpPackets = state.aacpPackets + batteryPacket
                    )
                }
            }

            MessageOpcode.CONTROL_COMMAND -> {
                val controlCommandPacket = ControlCommandPacket.parse(packet)
                val controlCommand = controlCommandPacket.controlCommand

                Log.i(TAG, "Received control command: ${controlCommand.identifier}, value: ${controlCommand.value.toHexString()}")

                device.updateState {
                    it.copy(
                        controlStates = it.controlStates.toMutableMap().apply {
                            put(controlCommand.identifier, controlCommand.value)
                        }
                    )
                }

                if (controlCommand.identifier == ControlCommandIdentifier.OWNS_CONNECTION) {
                    val owns = controlCommand.value[0] == 0x01.toByte()
                    device.updateState {
                        it.copy(
                            owns = owns
                        )
                    }
                    Log.i(TAG, "Owns connection: $owns")
                }

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + controlCommandPacket
                    )
                }
            }

            MessageOpcode.EAR_DETECTION -> {
                val earDetectionResponsePacket = EarDetectionResponsePacket.parse(packet, device.state.value.primaryComponent == DeviceComponent.LEFT)

                device.updateState {
                    it.copy(
                        componentState = earDetectionResponsePacket.componentStates,
                        aacpPackets = it.aacpPackets + earDetectionResponsePacket
                    )
                }
            }

            MessageOpcode.CONVERSATION_AWARENESS -> {
                val payload = packet.copyOfRange(6, packet.size)
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.CONVERSATION_AWARENESS,
                    payload = packet.copyOfRange(6, packet.size)
                )
                device.updateState {
                    it.copy(
                        conversationAwarenessState = payload.getOrElse(3, {0}).toInt(),
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }

            MessageOpcode.BUDDY_COMMAND -> {
                // SensorDataWX records are reassembled and handled by handleSensorFrame().
            }

            MessageOpcode.MAGIC_KEYS_RESPONSE -> {
                val packet = MagicKeyResponsePacket.parse(packet)

                device.updateState {
                    it.copy(magicKeys = packet.magicKeys)
                }

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }

            MessageOpcode.STEM_PRESS -> {
                val packet = StemPressPacket.parse(packet)

                CoroutineScope(Dispatchers.IO).launch {
                    device.emitEvent(
                        AppleEvent.StemPress(
                            pressType = packet.stemPressType,
                            bud = packet.stemPressBud
                        )
                    )
                }

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }

            MessageOpcode.SLEEP_DETECTION_UPDATE -> {
                val payload = packet.copyOfRange(6, packet.size)
                val payloadHex = payload.joinToString(" ") { "%02X".format(it) }
                val sleepState = SleepState.fromPayload(payload)
                Log.i(TAG, "Sleep detection update: $payloadHex ($sleepState)")

                CoroutineScope(Dispatchers.IO).launch {
                    device.emitEvent(AppleEvent.SleepDetected(payloadHex, sleepState))
                }

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + AACPPacket.createUnknownPacket(
                            opcode = MessageOpcode.SLEEP_DETECTION_UPDATE,
                            payload = payload
                        )
                    )
                }
            }

            MessageOpcode.AUDIO_SOURCE -> {
                try {
                    val packet = AudioSourcePacket.parse(packet)
                    Log.i(TAG, "Audio source: mac=${packet.audioSource.mac.toRedactedString()}, type=${packet.audioSource.type}")

                    device.updateState {
                        it.copy(
                            audioSource = packet.audioSource,
                            aacpPackets = it.aacpPackets + packet
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing audio source response: ${e.message}")
                }
            }

            MessageOpcode.CONNECTED_DEVICES -> {
                if (packet.size < 9) return
                try {
                    val packet = ConnectedDevicesPacket.parse(packet)
                    val existingTypes = device.state.value.connectedDevices
                        .mapNotNull { cd -> cd.type?.let { cd.macAddress.value to it } }
                        .toMap()
                    packet.connectedDevices.forEach { cd ->
                        if (cd.type == null) cd.type = existingTypes[cd.macAddress.value]
                    }
                    Log.i(TAG, "Connected devices (${packet.connectedDevices.size}): ${packet.connectedDevices.joinToString { "${it.macAddress.toRedactedString()}(type=${it.type})" }}")

                    device.updateState {
                        it.copy (
                            connectedDevices = packet.connectedDevices,
                            aacpPackets = it.aacpPackets + packet
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing connected devices response: ${e.message}")
                }
            }

            MessageOpcode.SMART_ROUTING_RESPONSE -> {
                if (packet.size < 12) return
                val packetString = packet.decodeToString()
                val sender =
                    packet.sliceArray(6..11).reversedArray().joinToString(":") { "%02X".format(it) }

                // if (connectedDevices.find { it.mac == sender }?.type == null && packetString.contains("btName")) {
                //     val nameStartIndex = packetString.indexOf("btName") + 8
                //     val nameEndIndex = if (packetString.contains("other")) (packetString.indexOf("otherDevice") - 1) else (packetString.indexOf("nearbyAudio") - 1)
                //     val name = packet.sliceArray(nameStartIndex..nameEndIndex).decodeToString()
                //     connectedDevices.find { it.mac == sender }?.type = name
                //     Log.d(TAG, "Device $sender is named $name")
                // } // doesn't work, it's different for Mac and iPad. just hardcoding for now
                if ("iPad" in packetString) {
                    device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type = "iPad"
                } else if ("Mac" in packetString) {
                    device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type = "Mac"
                } else if ("iPhone" in packetString) { // not sure if this is it - don't have an iphone
                    device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type = "iPhone"
                } else if ("Linux" in packetString) {
                    device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type = "Linux"
                } else if ("Android" in packetString) {
                    device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type = "Android"
                }
                Log.i(TAG, "Smart Routing Response from $sender: $packetString, type: ${device.state.value.connectedDevices.find { it.macAddress.value == sender }?.type}")
                if (packetString.contains("SetOwnershipToFalse")) {
                    CoroutineScope(Dispatchers.IO).launch {
                        device.emitEvent(
                            AppleEvent.OwnershipToFalseRequest(
                                sender = sender,
                                reverseTapped = packetString.contains("ReverseBannerTapped")
                            )
                        )
                    }
                }
                if (packetString.contains("ShowNearbyUI")) {
                    CoroutineScope(Dispatchers.IO).launch {
                        device.emitEvent(
                            AppleEvent.ShowNearbyUi(
                                sender = sender
                            )
                        )
                    }
                }

                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.SMART_ROUTING_RESPONSE,
                    payload = packet.copyOfRange(6, packet.size)
                )

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }

            MessageOpcode.HEADPHONE_ACCOMMODATION -> {
                if (packet.size != 140) {
                    Log.w(
                        TAG,
                        "Received HEADPHONE_ACCOMMODATION packet of unexpected size: ${packet.size}, expected 140"
                    )
                    return
                }
                if (packet[6] != 0x84.toByte()) {
                    Log.w(
                        TAG,
                        "Received HEADPHONE_ACCOMMODATION packet with unexpected identifier: ${packet[6].toHexString()}, expected 0x84"
                    )
                    return
                }

                val eqOnMedia = (packet[10] == 0x01.toByte())
                val eqOnPhone = (packet[11] == 0x01.toByte())
                // there are 4 eqs. i am not sure what those are for, maybe all 4 listening modes, or maybe phone+media left+right, but then there shouldn't be another flag for phone/media visible. just directly the EQ... weird.
                // the EQs are little endian floats
                val eq1 = ByteBuffer.wrap(packet, 12, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 44, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 76, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                ByteBuffer.wrap(packet, 108, 32).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()

                // for now, taking just the first EQ
                val eqData = FloatArray(8) { i -> eq1.get(i) }

                Log.d(
                    TAG,
                    "EQ Data set to: ${eqData.toList()}, eqOnPhone: $eqOnPhone, eqOnMedia: $eqOnMedia"
                )

                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.HEADPHONE_ACCOMMODATION,
                    payload = packet.copyOfRange(6, packet.size)
                )

                device.updateState {
                    it.copy(
                        headphoneAccommodation = eqData,
                        headphoneAccommodationEnabledForMedia = eqOnMedia,
                        headphoneAccommodationEnabledForPhone = eqOnPhone,
                        aacpPackets = it.aacpPackets + packet
                    )
                }
            }

            MessageOpcode.INFORMATION -> {
                val informationPacket = InformationPacket.parse(packet)

                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + informationPacket
                    )
                }
                device.updateMetadata { informationPacket.metadata }
            }

            MessageOpcode.CUSTOM_EQ -> {
                try {
                    val customEqPacket = CustomEqPacket.parse(packet)

                    val customEq = customEqPacket.customEq

                    device.updateState {
                        it.copy(
                            customEq = customEq,
                            aacpPackets = it.aacpPackets + customEqPacket
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse custom EQ packet", e)
                }
            }

            MessageOpcode.MICROPHONE_STREAM -> {
                try {
                    // Emit in arrival order: one coroutine per frame on Dispatchers.IO let frames overtake
                    // each other (~5-9 % out of order), which garbled AAC-ELD's overlap and sounded robotic.
                    MicrophoneFrame.parsePacket(packet).forEach { frame ->
                        device.emitMicrophoneFrame(frame)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse microphoneState packet", e)
                }
            }

            MessageOpcode.MAC_ADDRESS -> {
                try {
                    val macAddress = packet.copyOfRange(6, 12).reversedArray().joinToString(":") { "%02X".format(it) }
                    val extra1 = packet[12]
                    val extra2 = packet[13]
                    Log.i(TAG, "Received MAC address packet: $macAddress, extra1: ${extra1.toHexString()}, extra2: ${extra2.toHexString()}")
                    device.updateState {
                        it.copy(
                            aacpPackets = it.aacpPackets + AACPPacket.createUnknownPacket(
                                opcode = MessageOpcode.MAC_ADDRESS,
                                payload = packet.copyOfRange(6, packet.size)
                            )
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse MAC address packet", e)
                }
            }

            else -> {
                val packet = AACPPacket.createUnknownPacket(
                    opcode = MessageOpcode.fromByte(opcode),
                    payload = packet.copyOfRange(6, packet.size)
                )
                device.updateState {
                    it.copy(
                        aacpPackets = it.aacpPackets + packet
                    )
                }
                Log.d(TAG, "Unhandled messageOpcode received: 0x${opcode.toHexString()}")
            }
        }
    }

    fun sendControlCommand(identifier: Byte, value: ByteArray): Boolean {
        val controlCommand = ControlCommand(ControlCommandIdentifier.fromByte(identifier) ?: return false, value)

        val packet = ControlCommandPacket.create(controlCommand)

        device.updateState {
            it.copy(
                controlStates = it.controlStates.toMutableMap().apply {
                    put(ControlCommandIdentifier.fromByte(identifier) ?: return false, value)
                }
            )
        }

        return sendPacket(packet)
    }

    fun sendControlCommand(identifier: Byte, value: Byte): Boolean = sendControlCommand(identifier, byteArrayOf(value))
    fun sendControlCommand(identifier: Byte, value: Boolean): Boolean = sendControlCommand(identifier, if (value) byteArrayOf(0x01) else byteArrayOf(0x02))
    fun sendControlCommand(identifier: Byte, value: Int): Boolean = sendControlCommand(identifier, byteArrayOf(value.toByte()))

    fun sendRequestMagicKeys(type: Byte): Boolean {
        Log.d(TAG, "Requesting proximity keys of type: ${type.toString(16)}")

        val payload = byteArrayOf(type, 0x00)

        val packet = AACPPacket.createUnknownPacket(
            MessageOpcode.MAGIC_KEYS_REQUEST,
            payload
        )

        return sendPacket(packet)
    }

    fun sendNotificationRequest(): Boolean {
        // note to self #1: third byte is 0xfd when ear detection is disabled
        // note to self #2: this can be sent any time, not just at the start of the aacp connection
        val payload = byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val packet = AACPPacket.createUnknownPacket(
            MessageOpcode.REQUEST_NOTIFICATIONS,
            payload
        )

        return sendPacket(packet)
    }

    // todo: implement adaptive volume
    fun sendSourceFeatureCapabilities(): Boolean {
        val payload = byteArrayOf(0xd7.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SOURCE_FEATURE_CAPABILITIES,
            payload
        )
        return sendPacket(packet)
    }

    fun connectService4(): Boolean {
        val payload = byteArrayOf(0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        val packet = AACPPacket.createUnknownPacket(
            type = AACPPacketType.CONNECT,
            opcode = ConnectOpcode.SOMETHING,
            payload = payload,
        )

        return sendPacket(packet)
    }

    fun setSensorServiceReportInterval(sensorServiceType: SensorServiceType, interval: Duration): Boolean = rtBuddyManager.setSensorServiceReportInterval(sensorServiceType, interval)

    fun sendRename(name: String): Boolean {
        val packet = RenamePacket.create(name)

        device.updateMetadata {
            it.copy(
                name = name
            )
        }

        return sendPacket(packet)
    }

    fun sendMediaInformationNewDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) || targetMacAddress.length != 17 || !targetMacAddress.matches(
                Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
            )
        ) {
            Log.w(
                TAG,
                "Invalid MAC address format, got: selfMacAddress=$selfMacAddress, targetMacAddress=$targetMacAddress"
            )
            return false
        }

        Log.d(TAG, "SELFMAC: ${selfMacAddress}, TARGETMAC: $targetMacAddress")
        Log.d(TAG, "Sending Media Information packet to $targetMacAddress")

        val buffer = ByteBuffer.allocate(116)

        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x6C, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte(), 0x4A))
        buffer.put("playingApp".toByteArray())
        buffer.put(0x42)
        buffer.put("NA".toByteArray())
        buffer.put(0x52)
        buffer.put("hostStreamingState".toByteArray())
        buffer.put(0x42)
        buffer.put("NO".toByteArray())
        buffer.put(0x49)
        buffer.put("btAddress".toByteArray())
        buffer.put(0x51)
        buffer.put(selfMacAddress.toByteArray())
        buffer.put(0x46)
        buffer.put("btName".toByteArray())
        buffer.put(0x47)
        buffer.put("Android".toByteArray())
        buffer.put(0x58)
        buffer.put("otherDevice".toByteArray())
        buffer.put("AudioCategory".toByteArray())
        buffer.put(byteArrayOf(0x30, 0x64))

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendHijackRequest(selfMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            Log.w(TAG, "Invalid MAC address format, got: selfMacAddress=$selfMacAddress")
            return false
        }
        var success = false
        for (connectedDevice in device.state.value.connectedDevices) {
            if (connectedDevice.macAddress.value != selfMacAddress) {
                Log.d(TAG, "Sending Hijack Request packet to ${connectedDevice.macAddress}")
                success = sendPacket(createHijackRequestPacket(connectedDevice.macAddress.value)) || success
            }
        }
        return success
    }

    fun createHijackRequestPacket(targetMacAddress: String): AACPPacket {
        val buffer = ByteBuffer.allocate(106)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x62, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte()))
        buffer.put(0x4A)
        buffer.put("localscore".toByteArray())
        buffer.put(byteArrayOf(0x30, 0x64))
        buffer.put(0x46)
        buffer.put("reason".toByteArray())
        buffer.put(0x48)
        buffer.put("Hijackv2".toByteArray())
        buffer.put(0x51)
        buffer.put("audioRoutingScore".toByteArray())
        buffer.put(byteArrayOf(0x31, 0x2D, 0x01, 0x5F))
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x4B)
        buffer.put("remotescore".toByteArray())
        buffer.put(0xA5.toByte())

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return packet
    }

    fun sendMediaInformataion(selfMacAddress: String, streamingState: Boolean = false): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.d(TAG, "Invalid MAC address format, got: selfMacAddress=$selfMacAddress")
            return false
        }
        Log.d(TAG, "SELFMAC: $selfMacAddress")
        val targetMac = device.state.value.connectedDevices.find { it.macAddress.value != selfMacAddress }?.macAddress
        if (targetMac == null) {
            Log.w(TAG, "Cannot send Media Information packet: No connected device found")
            return false
        }
        Log.d(TAG, "Sending Media Information packet to $targetMac")

        val stateStr = if (streamingState) "YES" else "NO"
        val extra = if (streamingState) 1 else 0
        val buffer = ByteBuffer.allocate(138 + extra)
        buffer.put(
            targetMac.value.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(
            byteArrayOf(
                (0x82 + extra).toByte(), // related to the length
                0x00
            )
        )
        buffer.put(byteArrayOf(0x01, 0xE5.toByte(), 0x4A)) // unknown, constant
        buffer.put("PlayingApp".toByteArray())
        buffer.put(byteArrayOf(0x56)) // 'V', seems like an identifier or a separator
        buffer.put("com.google.ios.youtube".toByteArray()) // package name, hardcoding for now, aforementioned reason
        buffer.put(byteArrayOf(0x52)) // 'R'
        buffer.put("HostStreamingState".toByteArray())
        buffer.put(byteArrayOf((0x40 + stateStr.length).toByte())) // 'B' (2) for NO, 'C' (3) for YES
        buffer.put(stateStr.toByteArray()) // streaming state
        buffer.put(0x49) // 'I'
        buffer.put("btAddress".toByteArray()) // self MAC
        buffer.put(0x51) // 'Q'
        buffer.put(selfMacAddress.toByteArray()) // self MAC
        buffer.put("btName".toByteArray()) // self name
        buffer.put(0x47) // 'D'
        buffer.put("Android".toByteArray()) // if set to iPad, shows "Moved to iPad", but most likely we're running on a phone. setting to anything else of the same length will show iPhone instead.
        buffer.put(0x58) // 'X'
        buffer.put("otherDevice".toByteArray())
        buffer.put("AudioCategory".toByteArray())
        buffer.put(byteArrayOf(0x31, 0x2D, 0x01))

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendSmartRoutingShowUI(selfMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.w(TAG, "Invalid MAC address format, got: selfMacAddress=$selfMacAddress")
            return false
        }

        val targetMac = device.state.value.connectedDevices.find { it.macAddress.value != selfMacAddress }?.macAddress
        if (targetMac == null) {
            Log.w(TAG, "Cannot send Smart Routing Show UI packet: No connected device found")
            return false
        }
        Log.d(TAG, "Sending Smart Routing Show UI packet to $targetMac")

        val buffer = ByteBuffer.allocate(134)
        buffer.put(
            targetMac.value.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x7E, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE6.toByte(), 0x5B))
        buffer.put("SmartRoutingKeyShowNearbyUI".toByteArray())
        buffer.put(0x01) // separator?
        buffer.put(0x4A)
        buffer.put("localscore".toByteArray())
        buffer.put(0x31, 0x2D)
        buffer.put(0x01)
        buffer.put(0x46)
        buffer.put("reasonHhijackv2".toByteArray())
        buffer.put(0x51.toByte())
        buffer.put("audioRoutingScore".toByteArray())
        buffer.put(0xA2.toByte())
        buffer.put(0x5F)
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x4B)
        buffer.put("remotescore".toByteArray())
        buffer.put(0xA2.toByte())

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendHijackReversed(selfMacAddress: String): Boolean {
        var success = false
        for (connectedDevice in device.state.value.connectedDevices) {
            if (connectedDevice.macAddress.value != selfMacAddress) {
                Log.d(TAG, "Sending Hijack Reversed packet to ${connectedDevice.macAddress}")
                success = sendPacket(createHijackReversedPacket(connectedDevice.macAddress.value)) || success
            }
        }
        return success
    }

    fun createHijackReversedPacket(targetMacAddress: String): AACPPacket {
        val buffer = ByteBuffer.allocate(97)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x59, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE3.toByte()))
        buffer.put(0x5F)
        buffer.put("audioRoutingSetOwnershipToFalse".toByteArray())
        buffer.put(0x01)
        buffer.put(0x59)
        buffer.put("audioRoutingShowReverseUI".toByteArray())
        buffer.put(0x01)
        buffer.put(0x46)
        buffer.put("reason".toByteArray())
        buffer.put(0x53)
        buffer.put("ReverseBannerTapped".toByteArray())

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return packet
    }

    fun sendAddTiPiDevice(selfMacAddress: String, targetMacAddress: String): Boolean {
        if (selfMacAddress.length != 17 || !selfMacAddress.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) || targetMacAddress.length != 17 || !targetMacAddress.matches(
                Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
            )
        ) {
            // throw IllegalArgumentException("MAC address must be 6 bytes")
            Log.w(
                TAG,
                "Invalid MAC address format, got: selfMacAddress=$selfMacAddress, targetMacAddress=$targetMacAddress"
            )
            return false
        }
        Log.d(TAG, "Sending Add TiPi Device packet to $targetMacAddress")

        val buffer = ByteBuffer.allocate(90)
        buffer.put(
            targetMacAddress.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()
        )
        buffer.put(byteArrayOf(0x52, 0x00))
        buffer.put(byteArrayOf(0x01, 0xE5.toByte()))
        buffer.put(0x48) // 'H'
        buffer.put("idleTime".toByteArray())
        buffer.put(byteArrayOf(0x08, 0x47))
        buffer.put("newTipi".toByteArray())
        buffer.put(byteArrayOf(0x01, 0x49))
        buffer.put("btAddress".toByteArray())
        buffer.put(0x51)
        buffer.put(selfMacAddress.toByteArray())
        buffer.put(0x46)
        buffer.put("btName".toByteArray())
        buffer.put(0x47)
        buffer.put("Android".toByteArray())
        buffer.put(0x50)
        buffer.put("nearbyAudioScore".toByteArray())
        buffer.put(byteArrayOf(0x0E))

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SMART_ROUTING,
            payload = buffer.array()
        )

        return sendPacket(packet)
    }

    fun sendRawGesturesConfig(
        singlePressCustomized: Boolean = false,
        doublePressCustomized: Boolean = false,
        triplePressCustomized: Boolean = false,
        longPressCustomized: Boolean = false
    ): Boolean {
        val value = (
            (if (singlePressCustomized) 0x01 else 0) or
            (if (doublePressCustomized) 0x02 else 0) or
            (if (triplePressCustomized) 0x04 else 0) or
            (if (longPressCustomized) 0x08 else 0)
        ).toByte()

        return sendControlCommand(
            ControlCommandIdentifier.RAW_GESTURES_CONFIG.value, value
        )
    }

    fun sendPhoneMediaEQ(eq: FloatArray, phone: Byte = 0x02.toByte(), media: Byte = 0x02.toByte()) {
        if (eq.size != 8) throw IllegalArgumentException("EQ must be 8 floats")
        val header = byteArrayOf(
            0x84.toByte(),
            0x00.toByte(),
            0x02.toByte(),
            0x02.toByte(),
            phone,
            media
        )
        val buffer = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        for (block in 0..3) {
            for (i in 0..7) {
                buffer.putFloat(eq[i])
            }
        }

        val payload = header + buffer.array()

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.HEADPHONE_ACCOMMODATION,
            payload = payload
        )

        sendPacket(packet)

        device.updateState {
            it.copy(
                headphoneAccommodation = eq.copyOf(),
                headphoneAccommodationEnabledForMedia = media == 0x01.toByte(),
                headphoneAccommodationEnabledForPhone = phone == 0x01.toByte()
            )
        }
    }

    fun sendCountryCode() {
        val payload = byteArrayOf(
            0x00, 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(),
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.SET_COUNTRY_CODE,
            payload = payload
        )

        sendPacket(packet)
    }

    fun disconnect() {
        val activeSocket = synchronized(connectionLock) {
            readerJob?.cancel()
            readerJob = null
            initJob?.cancel()
            initJob = null
            val current = socket
            socket = null
            heartRateSession?.close()
            heartRateSession = null
            sensorFrames.reset()
            current
        }
        try {
            activeSocket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing socket", e)
        }
        Log.i(TAG, "disconnected")
        device.updateState {
            it.copy(
                battery = it.battery.map { battery ->
                    battery.copy(
                        status = BatteryStatus.DISCONNECTED
                    )
                }.toSet(),
                connectedDevices = emptyList(),
                controlStates = emptyMap(),
                aacpPackets = emptyList(),
                headTrackingState = BuddyState.INACTIVE,
                hrmState = BuddyState.INACTIVE,
                currentHeartRate = null
            )
        }
    }

    fun setCustomEq(customEq: CustomEq): Boolean {
        device.updateState {
            it.copy(
                customEq = customEq
            )
        }

        val payload = customEq.toAACPPayload()

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.CUSTOM_EQ,
            payload = payload
        )

        return sendPacket(packet)
    }

    /** [codec]: AMP codec ID; iOS sends 130 (0x82), or 257 when the accessory supports it (untested). */
    fun requestMicrophoneStream(codec: Int = 0x82): Boolean {
        val payload = byteArrayOf(
            0x00, 0x00,
            0x09, 0x00, // length
            0x00, 0x01,
            codec.toByte(), (codec shr 8).toByte(),
            0x00, 0x00,
            0x04, 0x96.toByte(),
            0x00
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.MICROPHONE_STREAM,
            payload = payload
        )

        return sendPacket(packet)
    }

    fun endMicrophoneStream(): Boolean {
        val payload = byteArrayOf(
            0x00, 0x00,
            0x02, 0x00, // length
            0x03, 0x01
        )

        val packet = AACPPacket.createUnknownPacket(
            opcode = MessageOpcode.MICROPHONE_STREAM,
            payload = payload
        )

        return sendPacket(packet)
    }

    fun parseCapabilitiesResponse(packet: ByteArray): Set<CapabilityEntry> {
        require(packet.size >= 7) { "Packet too short" }
        require(packet[4] == MessageOpcode.CAPABILITIES.value) {
            "Not a capabilities packet"
        }

        var offset = 6
        val capabilityCount = packet[offset++].toInt() and 0xFF

        val capabilities = mutableSetOf<CapabilityEntry>()

        repeat(capabilityCount) {
            if (offset >= packet.size) {
                throw IllegalArgumentException("Unexpected end of packet")
            }

            val capabilityId = packet[offset++]
            val capability = Capability.fromByte(capabilityId)
                ?: throw IllegalArgumentException(
                    "Unknown capability 0x%02X".format(capabilityId.toInt() and 0xFF)
                )

            if (offset + capability.valueSize > packet.size) {
                throw IllegalArgumentException("Truncated packet")
            }

            capabilities += CapabilityEntry(
                capability,
                packet.copyOfRange(offset, offset + capability.valueSize)
            )

            offset += capability.valueSize
        }

        for (capability in capabilities) {
            Log.d(
                TAG,
                "Capability: ${capability.capability.name} - ${capability.value.joinToString(" ")}"
            )
        }

        return capabilities
    }

    private fun handleSensorFrame(frame: ByteArray) {
        val packet = try {
            RTBuddyPacket.parse(frame)
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring malformed RTBuddy record: ${e.message}")
            return
        }
        rtBuddyManager.handlePacket(packet)
        val data = (packet.rtBuddyPayload as? SensorDataWxBuddyPayload)?.data ?: return
        handleSensorData(data)
        heartRateSession?.receive(data)
    }

    private fun handleSensorData(data: SensorDataWX) {
        if (data.hasCommand()) {
            when (data.command.service) {
                SensorServiceType.ACTIVITY,
                SensorServiceType.CMA,
                SensorServiceType.DEVMOTION6 -> {
                    val payload = data.command.payload.toByteArray()
                    if (!HeadTracking.updateFromPayload(payload)) {
                        Log.d(TAG, "Ignoring invalid motion report: ${payload.toHexString()}")
                        return
                    }

                    if (device.state.value.headTrackingState != BuddyState.ACTIVE) {
                        device.updateState {
                            it.copy(headTrackingState = BuddyState.ACTIVE)
                        }
                    }
                }

                SensorServiceType.HEARTRATE,
                SensorServiceType.HEARTRATEv2,
                SensorServiceType.HEARTRATE_COMMAND -> {
                    // Decoded and validated by HeartRateSession.
                }

                else -> {
                    val payload = data.command.payload.toByteArray()
                    Log.d(
                        TAG,
                        "Unhandled sensor command service: ${data.command.service}, payload: ${payload.toHexString()}"
                    )
                }
            }
        }
    }
}
