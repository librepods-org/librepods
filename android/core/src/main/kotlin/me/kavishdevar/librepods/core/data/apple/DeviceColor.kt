package me.kavishdevar.librepods.core.data.apple

import kotlinx.serialization.Serializable

@Serializable
enum class DeviceColor {
    White,
    Black,
    Red,
    Blue,
    Pink,
    Gray,
    Silver,
    Gold,
    RoseGold,
    SpaceGray,
    DarkBlue,
    LightBlue,
    Yellow,
    Midnight,
    Starlight,
    Orange,
    Purple,
    Green,
    SkyBlue,
    Unknown;

    companion object {
        private const val MODEL_AIRPODS_MAX_LIGHTNING = 0x0A20
        private const val MODEL_AIRPODS_MAX_USBC = 0x1F20
        private const val MODEL_AIRPODS_MAX_2 = 0x2D20

        fun fromProximity(byte: Byte, modelId: Int = 0): DeviceColor {
            val code = byte.toInt() and 0xFF
            return when (modelId) {
                // Only map hardware-verified codes for USB-C / Max 2 so unmapped finishes
                // fall back cleanly to the model default (Purple for Max 2) instead of wrong colors.
                MODEL_AIRPODS_MAX_USBC, MODEL_AIRPODS_MAX_2 -> when (code) {
                    0x12 -> Midnight
                    0x16 -> Purple
                    else -> Unknown
                }

                MODEL_AIRPODS_MAX_LIGHTNING -> when (code) {
                    0x00 -> Silver
                    0x02 -> Pink
                    0x03 -> SkyBlue
                    0x0F -> SpaceGray
                    0x11 -> Green
                    else -> Unknown
                }

                else -> fromStandardCode(code)
            }
        }

        private fun fromStandardCode(code: Int): DeviceColor {
            return when (code) {
                0x00 -> White
                0x01 -> Black
                0x02 -> Red
                0x03 -> Blue
                0x04 -> Pink
                0x05 -> Gray
                0x06 -> Silver
                0x07 -> Gold
                0x08 -> RoseGold
                0x09 -> SpaceGray
                0x0A -> DarkBlue
                0x0B -> LightBlue
                0x0C -> Yellow
                0x0D -> Green
                0x0E -> Purple
                0x0F -> Orange
                0x12 -> Midnight
                0x13 -> Starlight
                else -> Unknown
            }
        }
    }
}
