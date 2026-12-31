package me.kavishdevar.librepods.core.bluetooth.aacp.packet

import android.util.Log
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.devices.ComponentStatus
import me.kavishdevar.librepods.core.devices.DeviceComponent
import me.kavishdevar.librepods.core.devices.DeviceComponentState
import me.kavishdevar.librepods.core.devices.PacketDestination

private const val TAG = "EarDetectionResponsePacket"

data class EarDetectionResponsePacket(
    val componentStates: Set<DeviceComponentState>,
    val isLeftPrimary: Boolean,
    val rawPayload: ByteArray = ByteArray(0)
): AACPPacket {
    override val destination: PacketDestination = PacketDestination.HOST

    override val type: AACPPacketType = AACPPacketType.MESSAGE
    override val service: Byte = 0x04

    override val opcode = MessageOpcode.EAR_DETECTION

    override val payload: ByteArray
        get() {
            if (rawPayload.isNotEmpty()) return rawPayload
            val headset = componentStates.firstOrNull { it.component == DeviceComponent.HEADSET }
            if (headset != null) {
                return byteArrayOf(headset.status.toAirPodsByte(), ComponentStatus.DISCONNECTED.toAirPodsByte())
            }
            val left = componentStates.firstOrNull { it.component == DeviceComponent.LEFT }?.status ?: ComponentStatus.DISCONNECTED
            val right = componentStates.firstOrNull { it.component == DeviceComponent.RIGHT }?.status ?: ComponentStatus.DISCONNECTED
            return byteArrayOf(left.toAirPodsByte(), right.toAirPodsByte()).let {
                if (isLeftPrimary) it else it.reversedArray()
            }
        }

    companion object {
        fun parse(
            packet: ByteArray,
            isLeftPrimary: Boolean,
            isOverEar: Boolean = false
        ): EarDetectionResponsePacket {
            val payload = packet.copyOfRange(6, packet.size)
            Log.d(
                TAG,
                "parsing Ear Detection Response: ${packet.joinToString(" ") { "%02X".format(it) }}"
            )

            if (payload.isEmpty()) {
                return EarDetectionResponsePacket(emptySet(), isLeftPrimary, payload)
            }

            val primaryStatus = ComponentStatus.fromAirPodsByte(payload[0])
            val secondaryStatus = if (payload.size >= 2) {
                ComponentStatus.fromAirPodsByte(payload[1])
            } else {
                ComponentStatus.DISCONNECTED
            }

            val componentStates = mutableSetOf<DeviceComponentState>()

            if (isOverEar || payload.size == 1) {
                val headsetStatus = if (primaryStatus == ComponentStatus.DISCONNECTED && secondaryStatus != ComponentStatus.DISCONNECTED) {
                    secondaryStatus
                } else {
                    primaryStatus
                }
                componentStates.add(DeviceComponentState(DeviceComponent.HEADSET, headsetStatus))
            } else if (isLeftPrimary) {
                componentStates.addAll(
                    listOf(
                        DeviceComponentState(DeviceComponent.LEFT, primaryStatus),
                        DeviceComponentState(DeviceComponent.RIGHT, secondaryStatus)
                    )
                )
            } else {
                componentStates.addAll(
                    listOf(
                        DeviceComponentState(DeviceComponent.LEFT, secondaryStatus),
                        DeviceComponentState(DeviceComponent.RIGHT, primaryStatus)
                    )
                )
            }

            Log.i(TAG, "parsed Ear Detection Response: $componentStates")

            return EarDetectionResponsePacket(componentStates, isLeftPrimary, payload)
        }
    }
}
