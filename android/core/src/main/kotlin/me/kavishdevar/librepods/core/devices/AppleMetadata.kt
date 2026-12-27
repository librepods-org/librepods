package me.kavishdevar.librepods.core.devices

import kotlinx.serialization.Serializable
import me.kavishdevar.librepods.core.data.apple.DeviceColor

@Serializable
data class AppleMetadata(
    override val name: String = "",

    val model: AirPodsModel = AirPodsModel.UNKNOWN,
    val modelName: String = "",
    val modelNumber: String = "",
    val manufacturer: String = "",

    val serialNumber: String = "",
    val leftSerialNumber: String = "",
    val rightSerialNumber: String = "",

    val version1: String = "",
    val version2: String = "",
    val version3: String = "",

    val hardwareRevision: String = "",
    val updaterIdentifier: String = "",

    val color: DeviceColor = DeviceColor.Unknown
): DeviceMetadata {
    // Version 3 is a decimal representation of the packed build number.
    private val packedVersion: Int?
        get() = version3.toIntOrNull()?.takeIf { it >= 0x100000 }

    val firmwareMajor: Int?
        get() = packedVersion?.ushr(20)

    val firmwareBuild: String?
        get() {
            val value = packedVersion ?: return null
            if (value and 0xf != 0) return null
            val letter = 'A' + (value shr 16 and 0xf)
            return "${value ushr 20}$letter${value shr 4 and 0xfff}"
        }

    override val iconName: String
        get() = AirPodsSpecs.getSpec(model).genericIconName
}
