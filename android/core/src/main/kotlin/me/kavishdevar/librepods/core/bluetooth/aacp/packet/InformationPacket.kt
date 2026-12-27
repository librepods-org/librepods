package me.kavishdevar.librepods.core.bluetooth.aacp.packet

import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.PacketDestination

data class InformationPacket(
    val metadata: AppleMetadata,
    override val payload: ByteArray
): AACPPacket {
    override val destination: PacketDestination = PacketDestination.HOST

    override val type: AACPPacketType = AACPPacketType.MESSAGE
    override val service: Byte = 0x04

    override val opcode = MessageOpcode.INFORMATION

    companion object {
        fun parse(
            packet: ByteArray,
        ): InformationPacket? {
            if (packet.size < 11) return null
            val payload = packet.copyOfRange(6, packet.size)

            // 02, little-endian length, 04 00. The length includes 04 00.
            val length = (payload[1].toInt() and 0xFF) or ((payload[2].toInt() and 0xFF) shl 8)
            if (length > payload.size - 3) return null

            // Empty fields still occupy a slot. Binary data follows the last string.
            val strings = mutableListOf<String>()
            var start = 5
            for (index in start until 3 + length) {
                if (payload[index] != 0x00.toByte()) continue
                strings.add(payload.decodeToString(start, index))
                if (strings.size == 11) break
                start = index + 1
            }
            if (strings.size < 2 || strings[0].isBlank() || strings[1].isBlank()) return null

            val model = AirPodsModel.fromModelNumber(strings[1])

            return InformationPacket(
                metadata = AppleMetadata(
                    name = strings[0],
                    model = model,
                    modelName = AirPodsSpecs.getSpec(model).displayName,
                    modelNumber = strings[1],
                    manufacturer = strings.getOrNull(2) ?: "",
                    serialNumber = strings.getOrNull(3) ?: "",
                    leftSerialNumber = strings.getOrNull(8) ?: "",
                    rightSerialNumber = strings.getOrNull(9) ?: "",
                    version1 = strings.getOrNull(4) ?: "",
                    version2 = strings.getOrNull(5) ?: "",
                    version3 = strings.getOrNull(10) ?: "",
                    hardwareRevision = strings.getOrNull(6) ?: "",
                    updaterIdentifier = strings.getOrNull(7) ?: ""
                ),
                payload = payload
            )
        }
    }
}

