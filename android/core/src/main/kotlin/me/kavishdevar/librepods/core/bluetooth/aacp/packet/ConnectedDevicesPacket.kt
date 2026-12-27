package me.kavishdevar.librepods.core.bluetooth.aacp.packet

import me.kavishdevar.librepods.core.bluetooth.aacp.types.ConnectedDevice
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.PacketDestination

data class ConnectedDevicesPacket(
    val connectedDevices: List<ConnectedDevice>,
    override val payload: ByteArray,
): AACPPacket {
    override val destination: PacketDestination = PacketDestination.HOST

    override val type: AACPPacketType = AACPPacketType.MESSAGE
    override val service: Byte = 0x04

    override val opcode = MessageOpcode.CONNECTED_DEVICES

    companion object {
        fun parse(
            packet: ByteArray,
            previous: List<ConnectedDevice> = emptyList(),
        ): ConnectedDevicesPacket {
            if (packet.size < 9) {
                throw IllegalArgumentException("Data array too short to parse Connected Devices Response")
            }

            val payload = packet.copyOfRange(6, packet.size)

            val deviceCount = payload[2].toUByte().toInt()
            require(payload.size >= 3 + deviceCount * 8) { "Incomplete connected device list" }
            val devices = mutableListOf<ConnectedDevice>()

            var offset = 3

            for (i in 0 until deviceCount) {
                val macAddress = MacAddress(payload.sliceArray(offset until offset + 6).toHexString(HexFormat{ upperCase = true }).chunked(2).joinToString(":"))

                val info1 = payload[offset + 6]
                val info2 = payload[offset + 7]

                val existingDevice = previous.find { it.macAddress == macAddress }
                devices.add(ConnectedDevice(macAddress, info1, info2, existingDevice?.type))
                offset += 8
            }

            return ConnectedDevicesPacket(devices, payload)
        }
    }
}
