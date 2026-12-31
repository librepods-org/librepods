package me.kavishdevar.librepods.core.findmy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FindMyReplayPayloadTest {

    @Test
    fun parsesTheBundledIpadShapeWithoutACommitTail() {
        val phase4a = framed(logicalBlock(size = 276, header = byteArrayOf(0x00, 0x01, 0x27)))
        val phase4b = framed(logicalBlock(size = 1619, header = byteArrayOf(0x02, 0x01, 0x04)))

        val parsed = FindMyReplayPayload.parse(phase4a + phase4b)

        assertEquals(ReplayCaptureProfile.IPAD, parsed.profile)
        assertEquals(278, parsed.phase4aFramed.size)
        assertEquals(1626, parsed.phase4bFramed.size)
        assertNull(parsed.commitTail)
        assertEquals(listOf(244, 34), FindMyReplayPayload.fragment(parsed.phase4aFramed).map { it.size })
        assertEquals(listOf(244, 244, 244, 244, 244, 244, 162), FindMyReplayPayload.fragment(parsed.phase4bFramed).map { it.size })
    }

    @Test
    fun separatesTheIphoneCommitTailFromPhase4b() {
        val phase4a = framed(logicalBlock(size = 276, header = byteArrayOf(0x00, 0x01, 0xF6.toByte())))
        val phase4b = framed(logicalBlock(size = 1619, header = byteArrayOf(0x02, 0x01, 0x04)))

        val parsed = FindMyReplayPayload.parse(phase4a + phase4b + FindMyReplayPayload.COMMIT_TAIL)

        assertEquals(ReplayCaptureProfile.IPHONE, parsed.profile)
        assertArrayEquals(FindMyReplayPayload.COMMIT_TAIL, parsed.commitTail)
        assertEquals(1626, parsed.phase4bFramed.size)
    }

    @Test
    fun rejectsPayloadWithoutThePhase4bMarker() {
        try {
            FindMyReplayPayload.parse(ByteArray(300))
        } catch (_: IllegalArgumentException) {
            return
        }
        throw AssertionError("Expected an invalid payload to be rejected")
    }

    @Test
    fun preservesTheLastShortAttValue() {
        val block = ByteArray(1626) { it.toByte() }
        val fragments = FindMyReplayPayload.fragment(block)

        assertEquals(7, fragments.size)
        assertEquals(162, fragments.last().size)
        assertNotNull(fragments.firstOrNull())
    }

    private fun logicalBlock(size: Int, header: ByteArray): ByteArray =
        ByteArray(size).also { block ->
            header.copyInto(block)
        }

    private fun framed(logical: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        var offset = 0
        while (offset < logical.size) {
            val payloadSize = minOf(243, logical.size - offset)
            out += if (offset + payloadSize == logical.size) 0x01 else 0x00
            for (index in 0 until payloadSize) {
                out += logical[offset + index]
            }
            offset += payloadSize
        }
        return out.toByteArray()
    }
}
