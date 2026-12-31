/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors
*/

package me.kavishdevar.librepods.core.findmy

enum class EnrollmentTraceDirection {
    OUTBOUND,
    INBOUND
}

data class EnrollmentTracePacket(
    val direction: EnrollmentTraceDirection,
    val characteristic: String,
    val valueBytes: Int
)

data class EnrollmentTraceSummary(
    val outboundValueSizes: List<Int>,
    val inboundValueSizes: List<Int>
) {
    val outboundBytes: Int get() = outboundValueSizes.sum()
    val inboundBytes: Int get() = inboundValueSizes.sum()

    /**
     * Full pairing-dialog shape observed in the supplied Apple-device traces:
     * outbound 4a (244 + 34), then outbound 4b (244 x 6 + 162);
     * inbound 4a response (244 x 7 + 54), then the 193-byte status response.
     */
    val matchesReferencePairingShape: Boolean
        get() = outboundValueSizes ==
            listOf(244, 34, 244, 244, 244, 244, 244, 244, 162) &&
            inboundValueSizes ==
            listOf(244, 244, 244, 244, 244, 244, 244, 54, 193)
}

object FindMyEnrollmentTrace {
    private const val PRIMARY_CHARACTERISTIC = "4f860001"

    fun summarize(packets: Iterable<EnrollmentTracePacket>): EnrollmentTraceSummary {
        val primary = packets.filter { it.characteristic == PRIMARY_CHARACTERISTIC }
        return EnrollmentTraceSummary(
            outboundValueSizes = primary
                .filter { it.direction == EnrollmentTraceDirection.OUTBOUND }
                .map { it.valueBytes },
            inboundValueSizes = primary
                .filter { it.direction == EnrollmentTraceDirection.INBOUND }
                .map { it.valueBytes }
        )
    }
}
