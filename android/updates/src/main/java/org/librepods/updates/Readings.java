package org.librepods.updates;

// Tracks when AirPods readings arrive, whether or not the watch can take them yet.
public final class Readings {
    public enum Retry { NONE, REQUEST, RESTART }
    private long seen, at, nextRetry;
    private boolean received, requested;

    public static boolean expired(boolean received, long quiet) {
        return quiet >= (received ? 600_000L : RelayPacket.SENSOR_TIMEOUT);
    }
    public boolean received() { return received; }
    public boolean expired(long now) { return expired(received, quietFor(now)); }

    // Re-request after six seconds. Only cycle a sensor the relay controls.
    public Retry retry(long now, boolean exclusive) {
        long quiet = quietFor(now);
        if (quiet < 6000 || now < nextRetry || expired(now)) return Retry.NONE;
        if (!requested) {
            requested = true;
            nextRetry = now + 14000;
            return Retry.REQUEST;
        }
        nextRetry = now + (quiet < 60000 ? 20000 : 60000);
        return exclusive ? Retry.RESTART : Retry.REQUEST;
    }
    public Readings(long seen, long now) {
        this.seen = seen;
        this.at = now;
    }
    public void observe(long stamp, int bpm, long now) {
        if (bpm < 1 || bpm > 255 || stamp <= seen) return;
        received = true;
        requested = false;
        nextRetry = 0;
        seen = stamp;
        at = now;
    }
    public long quietFor(long now) { return now - at; }
}
