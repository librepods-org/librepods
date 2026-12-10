package me.kavishdevar.librepods.core.data.apple

enum class AccessoryState {
    Disconnected,
    Idle,
    Music,
    Call,
    Ringing,
    Unknown;

    // Byte 10 of Apple's proximity pairing status payload:
    //   0x00      = not connected to any host
    //   bits 3..2 = number of connected hosts (1 for 0x04..0x07, 2 for 0x08..0x0B)
    //   bits 1..0 = audio state (0 idle, 1 music, 2 call, 3 ringing)
    companion object {
        fun fromProximity(byte: Byte): AccessoryState {
            val value = byte.toInt() and 0xFF
            if (value == 0x00) return Disconnected
            if (sourceCountFromProximity(byte) == 0) return Unknown
            return when (value and 0x03) {
                0 -> Idle
                1 -> Music
                2 -> Call
                else -> Ringing
            }
        }

        /** How many hosts the accessory is connected to, from the same byte. */
        fun sourceCountFromProximity(byte: Byte): Int {
            val value = byte.toInt() and 0xFF
            return if (value > 0x0F) 0 else (value shr 2) and 0x03
        }
    }
}
