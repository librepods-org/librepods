package org.librepods.relay;

final class Signal {
    static byte[] measurement(long elapsedMs) {
        // Flags 0: 8-bit BPM, no optional fields. Alternate every ten seconds.
        return new byte[]{0, (byte)(80 + 40 * ((elapsedMs / 10000) % 2))};
    }
}
