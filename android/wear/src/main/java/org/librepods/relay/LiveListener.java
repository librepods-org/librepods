package org.librepods.relay;

import android.content.Context;
import android.content.Intent;
import android.os.*;
import com.google.android.gms.tasks.*;
import org.librepods.updates.WatchDelivery;
import org.librepods.updates.RelayPacket;
import static org.librepods.updates.RelayPacket.*;
import java.nio.charset.StandardCharsets;

// All session state is confined to the main looper, including the BLE callbacks.
public final class LiveListener extends WatchDelivery {
    private static final Handler main = new Handler(Looper.getMainLooper());
    static long session, lastContact, lastReading, previous, stopped, offset, lastWall, lastElapsed;
    static String owner;
    // Why the last session ended. The phone asks after the service is already gone.
    static String stopReason = "Watch stopped";
    static boolean rename, starting;
    static Probe service;

    @Override public Task<byte[]> onRequest(String node, String path, byte[] bytes) {
        if (!PATH.equals(path)) return super.onRequest(node,path,bytes);
        TaskCompletionSource<byte[]> answer = new TaskCompletionSource<>();
        Context app = getApplicationContext();
        main.post(() -> {
            String reply;
            try { reply = receive(app,node,decode(bytes)); }
            catch (RuntimeException e) { reply = "END Watch error. Open LibrePods Relay."; }
            answer.setResult(reply.getBytes(StandardCharsets.UTF_8));
        });
        return answer.getTask();
    }

    static boolean pending() {
        return session != 0 && SystemClock.elapsedRealtime()-lastContact < LINK_TIMEOUT;
    }
    static void clear() {
        if (session != 0) stopped = session;
        session = 0;
        owner = null;
        starting = false;
    }
    static void stop(Context c) {
        stopReason = "Watch stopped";
        clear();
        c.stopService(new Intent(c,Probe.class));
    }
    static boolean launch(Context c) {
        if (!pending()) return false;
        if (starting || service != null) return true;
        if (c.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != 0 ||
            c.checkSelfPermission(android.Manifest.permission.BLUETOOTH_ADVERTISE) != 0) return false;
        try {
            starting = true;
            // Time spent waiting for the user to tap Start is not a sensor outage.
            lastReading = SystemClock.elapsedRealtime();
            c.startForegroundService(new Intent(c,Probe.class));
            return true;
        } catch (RuntimeException denied) {
            starting = false;
            return false;
        }
    }
    static String receive(Context c,String node,RelayPacket packet) {
        long now = SystemClock.elapsedRealtime();
        long wallNow = System.currentTimeMillis();
        if (packet.session == stopped) return "END " + stopReason;
        if (packet.op == STOP) {
            if (packet.session == session && node.equals(owner)) stop(c);
            return "END Stopped";
        }
        if (packet.clockRejected(session,wallNow)) return "END Check phone and watch clocks";
        boolean newSession = packet.op == START && session != packet.session;
        if (newSession) {
            if (pending() || service != null) return "END Watch busy. Stop the previous relay.";
            session = packet.session;
            stopReason = "Watch stopped";
            owner = node;
            rename = packet.rename;
            previous = 0;
            offset = Long.MAX_VALUE;
            lastReading = now;
            lastWall = wallNow;
            lastElapsed = now;
        }
        if (packet.session != session || !node.equals(owner)) return "RETRY";
        lastContact = now;
        if (!newSession) {
            offset = adjustOffsetForClockJump(offset, wallNow - lastWall, now - lastElapsed);
        }
        lastWall = wallNow;
        lastElapsed = now;
        offset = packet.offset(offset,wallNow);
        if (service == null) {
            if (packet.op != START) return "RETRY";
            return launch(c) ? "Starting watch…" : "ARM";
        }
        if (packet.validSample(session,previous,wallNow-offset)) {
            previous = packet.time;
            lastReading = now;
            service.forward(packet);
        }
        return service.describe();
    }
}
