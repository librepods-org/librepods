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
        return run(c,false);
    }
    static String run(Context c, boolean openInstaller) {
        try {
            List<Node> devices = Tasks.await(Wearable.getNodeClient(c).getConnectedNodes(),5,TimeUnit.SECONDS);
            if (devices.isEmpty()) return "No watch connected. Check your Pixel Watch connection.";
            for (Node node : devices) {
                try {
                    byte[] reply = Tasks.await(Wearable.getMessageClient(c)
                        .sendRequest(node.getId(),PATH,new byte[0]),8,TimeUnit.SECONDS);
                    if (reply == null || reply.length != 16) continue;
                    ByteBuffer data = ByteBuffer.wrap(reply);
                    long installed = data.getLong(), ready = data.getLong();
                    long queued = Packages.prefs(c).getLong("sent",0);
                    if (openInstaller && ReleasePolicy.canOpenInstaller(installed,ready,queued)) {
                        try {
                            android.content.Intent screen = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("librepodsrelay://watch/updates"))
                                .addCategory(android.content.Intent.CATEGORY_BROWSABLE);
                            new androidx.wear.remote.interactions.RemoteActivityHelper(c,c.getMainExecutor())
                                .startRemoteActivity(screen,node.getId()).get(10,TimeUnit.SECONDS);
                            return "Update " + ready + " verified. Tap Install on the watch to confirm.";
                        } catch (Exception unavailable) {
                            return "Update verified. Open LibrePods Relay → Updates → Install on your watch.";
                        }
                    }
                    if (openInstaller && queued > installed && queued > ready)
                        return "Watch version " + installed + " • Still waiting for delivery. Retry in a moment.";
                    return ReleasePolicy.status(Packages.installed(c),installed,ready);
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException ignored) {}
            }
            return "Watch connected but no app reply. Open LibrePods Relay on the watch and retry.";
        } catch (Exception ex) {
            return "Watch check unavailable. Check Google Play services and retry.";
        }
    }
}
