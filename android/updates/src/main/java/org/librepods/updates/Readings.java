package org.librepods.updates;

// Tracks when AirPods readings arrive, whether or not the watch can take them yet.
public final class Readings {
    private long seen, at;
    public Readings(long seen, long now) {
        this.seen = seen;
        this.at = now;
    }
    public void observe(long stamp, int bpm, long now) {
        if (bpm < 1 || bpm > 255 || stamp <= seen) return;
        seen = stamp;
        at = now;
    }
    public long quietFor(long now) { return now - at; }
}
