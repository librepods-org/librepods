package me.kavishdevar.librepods.core.bluetooth.aacp.types

import me.kavishdevar.librepods.core.data.StemPressBud
import me.kavishdevar.librepods.core.data.StemPressType
import me.kavishdevar.librepods.core.data.audio.MicrophoneFrame

sealed interface AppleEvent {
    data class StemPress(
        val pressType: StemPressType,
        val bud: StemPressBud
    ): AppleEvent

    data class ShowNearbyUi(
        val sender: String
    ): AppleEvent

    data class OwnershipToFalseRequest(
        val sender: String,
        val reverseTapped: Boolean
    ): AppleEvent

    /**
     * A sleep detection report (opcode 0x57, "Pause media when falling asleep"). The AirPods send it
     * on every change, awake or not, and leave pausing to the host. Payload as seen on AirPods Pro 3
     * (2026-12-04/05): `07 00 02 SS ?? LL RR ?? FL`, where `SS` is the [SleepState], `LL RR` the battery of
     * the worn pods (`FF` = not worn), and `FL` mostly has bit 0x40 set at night. The `??` bytes are unknown.
     */
    data class SleepDetected(
        val payloadHex: String,
        val state: SleepState
    ): AppleEvent

    data class MicrophoneFrameEvent(
        val frame: MicrophoneFrame
    )
}

enum class SleepState {
    /** Sent when a pod goes in or out, before the AirPods know the state. */
    NONE,
    ASLEEP,
    AWAKE,
    UNKNOWN;

    companion object {
        /** [payload] starts after the 6-byte AACP header (`07 00 02 SS …`). */
        fun fromPayload(payload: ByteArray): SleepState = when (payload.getOrNull(3)?.toInt()) {
            0x00 -> NONE
            0x01 -> ASLEEP
            0x02 -> AWAKE
            else -> UNKNOWN
        }
    }
}
