package me.kavishdevar.librepods.core.data.audio

import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class MicrophoneFrame(
    val timestamp: UInt,
    val accessUnit: ByteArray
) {
    companion object {
        fun parsePacket(packet: ByteArray): List<MicrophoneFrame> {
            require(packet.size >= 8) { "Microphone packet too short" }
            require(packet[4] == MessageOpcode.MICROPHONE_STREAM.value) { "Not a microphone packet" }

            // START and STOP replies do not contain the audio header.
            if (packet[6] != 0x01.toByte() || packet[7] != 0x00.toByte()) return emptyList()
            require(packet.size >= 22) { "Microphone audio header too short" }

            val frames = mutableListOf<MicrophoneFrame>()

            var offset = 22

            while (offset + 5 <= packet.size) {
                val timestamp = ByteBuffer
                    .wrap(packet, offset, 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .int
                    .toUInt()

                val length = packet[offset + 4].toUByte().toInt()

                val start = offset + 5
                val end = start + length

                if (end > packet.size) {
                    break
                }

                frames += MicrophoneFrame(
                    timestamp = timestamp,
                    accessUnit = packet.copyOfRange(start, end)
                )

                offset = end
            }

            return frames
        }
    }
}
