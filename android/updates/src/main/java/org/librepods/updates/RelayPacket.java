package org.librepods.updates;

import java.nio.ByteBuffer;

public final class RelayPacket {
    public static final String PATH = "/relay/live/v1";
    public static final int START = 1, SAMPLE = 2, STOP = 3, PING = 4;
    public static final long LINK_TIMEOUT = 60000, SENSOR_TIMEOUT = 120000, MAX_SKEW = 30000;
    public final int op, bpm;
    public final long session, time;
    public final boolean rename;

    public RelayPacket(int op, long session, long time, int bpm, boolean rename) {
        if (session == 0 || op < START || op > PING || time <= 0 ||
            (op == SAMPLE ? bpm < 1 || bpm > 255 : bpm != 0))
            throw new IllegalArgumentException("Invalid relay frame");
        this.op = op;
        this.session = session;
        this.time = time;
        this.bpm = bpm;
        this.rename = rename;
    }
    public byte[] encode() {
        return ByteBuffer.allocate(19).put((byte)op).putLong(session).putLong(time)
            .put((byte)bpm).put((byte)(rename ? 1 : 0)).array();
    }
    public static RelayPacket decode(byte[] bytes) {
        if (bytes == null || bytes.length != 19) throw new IllegalArgumentException();
        ByteBuffer b = ByteBuffer.wrap(bytes);
        return new RelayPacket(b.get(),b.getLong(),b.getLong(),b.get() & 255,b.get() == 1);
    }
    public boolean fresh(long now) { return time >= now-5000 && time <= now+3000; }
    // Only a new session checks the clocks. A late packet in a running session is not clock skew.
    public boolean clockRejected(long current,long now) {
        return op == START && session != current && Math.abs(now-time) > MAX_SKEW;
    }
    // Watch clock minus phone clock. The smallest value seen has the least delivery delay in it.
    public long offset(long previous,long now) { return Math.min(previous, now-time); }
    // Shift the tracked offset when the watch wall clock steps relative to monotonic elapsed time.
    public static long adjustOffsetForClockJump(long previousOffset,long wallDelta,long elapsedDelta) {
        if (previousOffset == Long.MAX_VALUE) return previousOffset;
        long clockJump = wallDelta - elapsedDelta;
        return Math.abs(clockJump) > 2000 ? previousOffset + clockJump : previousOffset;
    }
    public boolean validSample(long id,long previous,long now) {
        return op == SAMPLE && session == id && time > previous && fresh(now);
    }
    public byte[] measurement() {
        if (op != SAMPLE) throw new IllegalStateException();
        return new byte[]{0,(byte)bpm};
    }
}
