package me.kavishdevar.librepods.privileged

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

internal object HeadReport {
    private const val NAME = "#AndroidHeadTracker#1.0"
    private fun packet(size: Int, type: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).putInt(type)

    fun create(address: String): ByteArray {
        val descriptor = buildReportDescriptor()
        val out = packet(4376, 11)
        out.put(NAME.toByteArray())
        out.position(196)
        out.put(("bt:" + address.replace(":", "")).toByteArray())
        out.position(260)
        out.putShort(descriptor.size.toShort()).putShort(6).putInt(0x1234).putInt(0x5678)
        out.putInt(0x100).putInt(0).put(descriptor)
        return out.array()
    }

    fun reply(input: ByteBuffer, address: String, state: Byte): ByteArray? {
        val type = input.getInt(0)
        if (type != 9 && type != 13) return null
        val id = input.getInt(4)
        val number = input.get(8).toInt()
        val feature = input.get(9).toInt() == 0
        if (type == 13) return packet(10, 14).putInt(id).putShort(if (feature && number == 1) 0 else 5).array()
        val data = when {
            feature && number == 1 -> byteArrayOf(1, state)
            feature && number == 2 -> byteArrayOf(2) + NAME.toByteArray() + ByteArray(8) +
                "BT".toByteArray() + address.split(':').map { it.toInt(16).toByte() }.toByteArray()
            else -> byteArrayOf()
        }
        return packet(12 + data.size, 10).putInt(id).putShort(if (data.isEmpty()) 5 else 0)
            .putShort(data.size.toShort()).put(data).array()
    }

    fun rotation(q: FloatArray): FloatArray {
        val norm = sqrt(q[0]*q[0] + q[1]*q[1] + q[2]*q[2])
        val scale = if (norm < 1e-6f) 0f else 2f * atan2(norm, abs(q[3])) / norm * if (q[3] < 0) -1 else 1
        return FloatArray(6) { if (it < 3) q[it] * scale else 0f }
    }

    fun pose(values: FloatArray): ByteArray {
        val out = packet(20, 12).putShort(14).put(1)
        for (i in 0..5) {
            val range = if (i < 3) PI else 32.0
            out.putShort((values[i] * 32767 / range).coerceIn(-32767.0, 32767.0).roundToInt().toShort())
        }
        return out.put(0).array()
    }

    // O-Pose sensor descriptor, adapted by the Find My fork. See head_tracker_licenses.txt.
    private fun buildReportDescriptor(): ByteArray = byteArrayOf(
        0x05, 0x20, 0x09, 0xE1.toByte(), 0xA1.toByte(), 0x01, 0x85.toByte(), 0x02, 0x0A, 0x08, 0x03, 0x15,
        0x00, 0x25, 0x7F, 0x75, 0x08, 0x95.toByte(), 0x17, 0xB1.toByte(), 0x03, 0x0A, 0x02, 0x03,
        0x15, 0x80.toByte(), 0x25, 0x7F, 0x75, 0x08, 0x95.toByte(), 0x10, 0xB1.toByte(), 0x03, 0x85.toByte(), 0x01,
        0x0A, 0x16, 0x03, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95.toByte(), 0x01, 0xA1.toByte(),
        0x02, 0x0A, 0x40, 0x08, 0x0A, 0x41, 0x08, 0xB1.toByte(), 0x00, 0xC0.toByte(), 0x0A, 0x19,
        0x03, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95.toByte(), 0x01, 0xA1.toByte(), 0x02, 0x0A,
        0x55, 0x08, 0x0A, 0x51, 0x08, 0xB1.toByte(), 0x00, 0xC0.toByte(), 0x0A, 0x0E, 0x03, 0x15,
        0x00, 0x25, 0x3F, 0x35, 0x0A, 0x45, 0x64, 0x75, 0x06, 0x95.toByte(), 0x01, 0x66,
        0x01, 0x10, 0x55, 0x0D, 0xB1.toByte(), 0x02, 0x0A, 0x44, 0x05, 0x16, 0x01, 0x80.toByte(),
        0x26, 0xFF.toByte(), 0x7F, 0x37, 0x60, 0x4F, 0x46, 0xED.toByte(), 0x47, 0xA1.toByte(), 0xB0.toByte(), 0xB9.toByte(),
        0x12, 0x55, 0x08, 0x75, 0x10, 0x95.toByte(), 0x03, 0x81.toByte(), 0x02, 0x0A, 0x45, 0x05,
        0x16, 0x01, 0x80.toByte(), 0x26, 0xFF.toByte(), 0x7F, 0x35, 0xE0.toByte(), 0x45, 0x20, 0x55, 0x00,
        0x75, 0x10, 0x95.toByte(), 0x03, 0x81.toByte(), 0x02, 0x0A, 0x46, 0x05, 0x15, 0x00, 0x25,
        0x7F, 0x35, 0x00, 0x45, 0x00, 0x55, 0x00, 0x75, 0x08, 0x95.toByte(), 0x01, 0x81.toByte(),
        0x02, 0xC0.toByte()
    )
}
