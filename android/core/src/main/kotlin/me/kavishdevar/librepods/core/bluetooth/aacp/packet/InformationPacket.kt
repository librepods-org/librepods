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
            if (packet.size < 6) return null
            val payload = packet.copyOfRange(6, packet.size)

            var index = 0
            while (index < payload.size && payload[index] != 0x00.toByte()) index++

            val strings = mutableListOf<String>()
            while (index < payload.size) {
                // skip 0x00 bytes
                while (index < payload.size && payload[index] == 0x00.toByte()) index++
                if (index >= payload.size) break
                val start = index
                // find next 0x00 byte
                while (index < payload.size && payload[index] != 0x00.toByte()) index++
                val str = payload.sliceArray(start until index).decodeToString()
                strings.add(str)
            }

            // The first field precedes the accessory name and model number.
            if (strings.size < 3) return null
            strings.removeAt(0)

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

