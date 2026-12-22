package org.librepods.updates;

import android.content.Context;
import com.google.android.gms.tasks.Tasks;
import com.google.android.gms.wearable.Node;
import com.google.android.gms.wearable.Wearable;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class WatchCheck {
    static final String PATH = "/relay/status";
    static byte[] reply(Context c) {
        long installed = Packages.installed(c);
        long ready = Packages.prefs(c).getLong("ready",0);
        if (ready <= installed || !Packages.file(c,true).exists()) ready = 0;
        return ByteBuffer.allocate(16).putLong(installed).putLong(ready).array();
    }

    static String run(Context c) {
        try {
            List<Node> devices = Tasks.await(Wearable.getNodeClient(c).getConnectedNodes(),5,TimeUnit.SECONDS);
            if (devices.isEmpty()) return "No watch connected. Check your Pixel Watch connection.";
            for (Node node : devices) {
                try {
                    byte[] reply = Tasks.await(Wearable.getMessageClient(c)
                        .sendRequest(node.getId(),PATH,new byte[0]),8,TimeUnit.SECONDS);
                    if (reply == null || reply.length != 16) continue;
                    ByteBuffer data = ByteBuffer.wrap(reply);
                    return ReleasePolicy.status(Packages.installed(c),data.getLong(),data.getLong());
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException ignored) {}
            }
            return "Watch connected but no app reply. Open LibrePods HR Test on the watch and retry.";
        } catch (Exception ex) {
            return "Watch check unavailable. Check Google Play services and retry.";
        }
    }
}
