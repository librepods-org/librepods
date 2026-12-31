package me.kavishdevar.librepods.core.data.apple

enum class AccessoryState {
    Disconnected,
    Idle,
    Music,
    Call,
    Ringing,
    HangingUp,
    Unknown;

    companion object {
        fun fromProximity(byte: Byte): AccessoryState {
            // AirPods Max 2 (A3454) encodes dual-connected states with +0x04 offset:
            // single: 0x04=Idle, 0x05=Music, 0x06=Call, 0x07=Ringing
            // dual:   0x08=Idle, 0x09=Music, 0x0A=Call, 0x0B=Ringing
            return when (byte.toInt() and 0xFF) {
                0x00 -> Disconnected
                0x04, 0x08 -> Idle
                0x05, 0x09 -> Music
                0x06, 0x0A -> Call
                0x07, 0x0B -> Ringing
                else -> Unknown
            }
        }
    }
}
