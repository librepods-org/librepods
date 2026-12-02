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
     * The AirPods think the wearer fell asleep ("Pause media when falling asleep", opcode 0x57).
     * They leave pausing to the host. The payload looks constant (`07 00 02 00 00 64 64 00 00`
     * on AirPods Pro 2 per CAPod), so it's kept only for logs.
     */
    data class SleepDetected(
        val payloadHex: String
    ): AppleEvent

    data class MicrophoneFrameEvent(
        val frame: MicrophoneFrame
    )
}
